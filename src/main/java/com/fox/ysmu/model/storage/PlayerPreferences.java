package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import javax.annotation.Nullable;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelPath;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.model.roaming.ModelRoamingLimits;
import com.fox.ysmu.nativebridge.NativePlayerData;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.DirectoryAccess.ObservedDirectory;
import com.fox.ysmu.ysmu;

/**
 * UUID-scoped SQLite preferences. Upstream AssetPaths.java:95-107 selects a global preferences directory when the
 * global layout passes startup probes; this port keeps its per-instance directory when that layout is unavailable.
 * One ordered I/O owner replaces DatabaseWork's host service.
 * Completions describe storage only: the client owner decides whether a result still belongs to its connection.
 */
public final class PlayerPreferences implements AutoCloseable {

    private static final int MAXIMUM_LOCATION_BYTES = 1024 * 1024;
    // StorageWriteBuffer.java:29-30,202-216,475-493. In-flight operations and failed keys have separate budgets.
    private static final int MAXIMUM_IN_FLIGHT = 256;
    private static final int MAXIMUM_OVERLAY_KEYS = 256;
    private static final Path LOCAL_ROOT = Path.of("config", "ysmu", "data");
    private static PlayerPreferences instance;
    private final Path root;
    private final boolean global;
    private ObservedDirectory guard;
    private volatile Thread worker;
    private final ExecutorService work = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "YSMU-Preferences");
        thread.setDaemon(true);
        worker = thread;
        return thread;
    });
    private NativePlayerData database;
    private CompletableFuture<Void> closing;
    private int operations;
    private PendingPatch queuedPatch;
    // The 1.7 FIFO completes each earlier physical attempt before starting a read. Only its worker touches this map.
    private final Map<Key, FailedValue> failedValues = new LinkedHashMap<>();

    private record Key(UUID player, int kind, String identity) {

        private void validate() {
            // PlayerPreferences.java:109-125,210-235,282-290 and StorageWriteBuffer.java:34-46. The 1.7 API
            // receives strings. Restore must never FILL a malformed ID into the family's next donor page.
            if (player == null || identity == null || (kind == 2) != identity.isEmpty())
                throw new IllegalArgumentException("Invalid preference key");
            if (kind == 0) PublishedModelId.parse(identity);
            else if (kind != 2) ModelId.parse(identity);
        }
    }

    // A replacement may be an explicit empty roaming row. A patch alone always reads the other fields from SQLite.
    private record FailedValue(@Nullable byte[] replacement, Map<String, Double> changes) {}

    // StorageWriteBuffer.java:218-247,272-312 merges pending patches within a write window.
    // 1.7 has one local producer, and uses the existing FIFO worker for the persistence boundary.
    private static final class PendingPatch {

        private final Key key;
        private final Map<String, Double> changes = new LinkedHashMap<>();
        private CompletableFuture<Void> result;
        private int admissions = 1;

        private PendingPatch(Key key) {
            this.key = key;
        }
    }

    public record LocalSelection(String identity, String model, String texture, String location) {}

    public PlayerPreferences(Path root) {
        this(root, null);
    }

    private PlayerPreferences(Path root, @Nullable ObservedDirectory observed) {
        this.root = root.toAbsolutePath()
            .normalize();
        guard = observed;
        global = observed != null;
    }

    public static synchronized PlayerPreferences get() {
        if (instance == null) configureGlobalRoot(null);
        return instance;
    }

    /** ModelStorageInfra.java:81-85. Fix the process owner before submitting any work to its FIFO. */
    public static synchronized void configureGlobalRoot(@Nullable ObservedDirectory observed) {
        Path root = observed == null ? LOCAL_ROOT.toAbsolutePath()
            .normalize() : observed.label();
        if (instance == null) {
            // 1.7 shares this owner across connections. Only the process owns its final drain.
            var owner = new PlayerPreferences(root, observed);
            Runtime.getRuntime()
                .addShutdownHook(new Thread(owner::close, "YSMU preferences shutdown"));
            instance = owner;
        } else if (!instance.root.equals(root) || instance.global != (observed != null))
            throw new IllegalStateException("Player preference root changed after startup");
    }

    // PlayerPreferences.java:47-60,73-82. Verify the startup observation at open and before each operation.
    // Only the storage worker touches guard and database. No caller waits on directory I/O in submit().
    private NativePlayerData database() {
        try {
            if (guard == null) guard = DirectoryAccess.ensureDirectory(root);
            guard.verify();
            if (database == null) database = new NativePlayerData(guard.label(), global);
            return database;
        } catch (IOException | SecurityException failure) {
            throw new IllegalStateException("Could not verify player preference storage directory", failure);
        }
    }

    private <T> CompletableFuture<T> submit(Supplier<T> operation) {
        return submit(operation, false);
    }

    private synchronized <T> CompletableFuture<T> submit(Supplier<T> operation, boolean write) {
        if (closing != null) return CompletableFuture.failedFuture(new IllegalStateException("Preferences closed"));
        if (operations >= MAXIMUM_IN_FLIGHT) return full();
        queuedPatch = null;
        var trace = ResourceTrace.client();
        var result = new CompletableFuture<T>();
        // StorageWriteBuffer.java:438-447. A cancelled read or restore can still be skipped before its attempt,
        // while cancelling a write receipt cannot undo acceptance. Both paths release their slots.
        CompletableFuture.<T>supplyAsync(() -> {
            try (var binding = StorageTrace.batch(trace)) {
                if (!write && result.isCancelled()) return null;
                return operation.get();
            } finally {
                synchronized (PlayerPreferences.this) {
                    operations--;
                }
            }
        }, work)
            .whenComplete((value, failure) -> {
                if (failure == null) result.complete(value);
                else result.completeExceptionally(failure);
            });
        operations++;
        return result;
    }

    private static <T> CompletableFuture<T> full() {
        return CompletableFuture.failedFuture(new IllegalStateException("Preference queue full"));
    }

    private byte[] read(UUID player, int kind, String identity) {
        return database().read(player.toString(), kind, identity);
    }

    private byte[] put(UUID player, int kind, String identity, byte[] bytes, boolean first) {
        return database().put(
            player.toString(),
            kind,
            identity,
            bytes,
            Instant.now()
                .getEpochSecond(),
            first);
    }

    // PlayerPreferences.java:228-303. A full replacement can satisfy a point read even while storage is unavailable.
    private byte[] visible(Key key) {
        key.validate();
        var failed = failedValues.get(key);
        return failed != null && failed.replacement != null ? failed.replacement
            : read(key.player, key.kind, key.identity);
    }

    private void retain(Key key, FailedValue value) {
        failedValues.put(key, value);
        if (failedValues.size() > MAXIMUM_OVERLAY_KEYS) failedValues.remove(
            failedValues.keySet()
                .iterator()
                .next());
    }

    private CompletableFuture<Void> replace(Key key, byte[] value) {
        return replace(key, value, false);
    }

    private CompletableFuture<Void> replace(Key key, byte[] value, boolean clear) {
        try {
            key.validate();
        } catch (IllegalArgumentException invalid) {
            return CompletableFuture.failedFuture(invalid);
        }
        return submit(() -> {
            try {
                // player_data.cc:330-352,516-518. Only CLEAR may discard unreadable roaming fields.
                // Older ABI 3 builds only check the envelope. New builds recheck inside the write transaction.
                if (key.kind == 0 && !clear) {
                    var previous = read(key.player, key.kind, key.identity);
                    if (previous != null) decodeRoaming(previous);
                }
                // NativePlayerData.java:110-128 inspects the actual old row, including when a failed value masks it.
                if (key.kind == 2) selection(read(key.player, key.kind, key.identity));
                if (key.kind == 3) texture(read(key.player, key.kind, key.identity));
                put(key.player, key.kind, key.identity, value, false);
            } catch (RuntimeException | Error failure) {
                retain(key, new FailedValue(value, Map.of()));
                throw failure;
            }
            failedValues.remove(key);
            return null;
        }, true);
    }

    public CompletableFuture<LocalSelection> readSelection(UUID player) {
        return submit(() -> selection(visible(new Key(player, 2, ""))));
    }

    // PlayerPreferences.java:90-104,260-279. Legacy v1 values may lack an address or carry a 1.7 resource ID.
    private static LocalSelection selection(byte[] value) {
        if (value == null) return null;
        ByteBuffer bytes = ByteBuffer.wrap(value);
        version(bytes);
        String identity = shortText(bytes, 65535), texture = shortText(bytes, 256);
        int length = bytes.hasRemaining() ? bytes.getInt() : 0;
        if (length > MAXIMUM_LOCATION_BYTES) throw new IllegalArgumentException("Invalid selection address");
        String address = text(bytes, length);
        end(bytes);
        validateSelection(identity, texture, address, true);
        return new LocalSelection(identity, address, texture, address);
    }

    // NativePlayerData.java:109-129,232-244 and PlayerPreferences.java:90-104. A malformed previous
    // identity or address must fail both the read and the preflight before writing another selection.
    private static void validateSelection(String identity, String texture, String address, boolean stored) {
        var published = PublishedModelId.parse(identity);
        if (texture.indexOf(0) >= 0 || published.isIntrinsicDefault() && (!texture.isEmpty() || !address.isEmpty()))
            throw new IllegalArgumentException("Invalid local selection");
        // The 1.7 envelope represents a missing address either by an absent suffix or by zero bytes.
        if (address.isEmpty()) return;
        if (stored && address.startsWith(ysmu.MODID + ":")) {
            // 1e06d0c ClientSelectionOwner.java:406-410 and 029e265 PlayerPreferences.java:129-130 stored
            // the internal resource name when there was no catalog position. Never promote it to a position.
            new ModelPath(address.substring(ysmu.MODID.length() + 1));
        } else {
            CatalogLocation.parse(address);
        }
    }

    public CompletableFuture<Void> writeSelection(UUID player, LocalSelection selection) {
        // NativePlayerData.java:224-228. A missing catalog address stays absent.
        String address = selection.location() == null ? "" : selection.location();
        byte[] identity = utf8(selection.identity()), texture = utf8(selection.texture());
        byte[] location = utf8(address);
        if (identity.length > 65535 || texture.length > 256 || location.length > MAXIMUM_LOCATION_BYTES)
            throw new IllegalArgumentException("Invalid local selection");
        validateSelection(selection.identity(), selection.texture(), address, false);
        byte[] value = ByteBuffer.allocate(9 + identity.length + texture.length + location.length)
            .put((byte) 1)
            .putShort((short) identity.length)
            .put(identity)
            .putShort((short) texture.length)
            .put(texture)
            .putInt(location.length)
            .put(location)
            .array();
        return replace(new Key(player, 2, ""), value);
    }

    public CompletableFuture<Boolean> readFavourite(UUID player, String identity) {
        return submit(() -> favourite(visible(new Key(player, 1, identity))));
    }

    public CompletableFuture<Void> writeFavourite(UUID player, String identity, boolean value) {
        return replace(new Key(player, 1, identity), new byte[] { (byte) (value ? 1 : 0) });
    }

    public CompletableFuture<Set<String>> readFavourites(UUID player) {
        return submit(() -> {
            Set<String> result = new TreeSet<>();
            String after = "";
            while (true) {
                var page = database().page(player.toString(), 1, after);
                if (page.isEmpty()) break;
                for (var row : page.entrySet()) {
                    if (row.getKey()
                        .compareTo(after) <= 0) throw new IllegalStateException("Non-progressing preference page");
                    // NativePlayerData.java:285-297 validates the entire page, including deselected rows.
                    after = ModelId.parse(row.getKey())
                        .toString();
                    if (favourite(row.getValue())) result.add(after);
                }
            }
            // PlayerPreferences.java:242-256. Include new keys and false overrides after reading the physical pages.
            failedValues.forEach((key, value) -> {
                if (key.kind != 1 || !key.player.equals(player)) return;
                if (favourite(value.replacement)) result.add(key.identity);
                else result.remove(key.identity);
            });
            return Collections.unmodifiableSet(result);
        });
    }

    public CompletableFuture<String> readTexture(UUID player, String identity) {
        return submit(() -> texture(visible(new Key(player, 3, identity))));
    }

    private static String texture(byte[] value) {
        if (value == null) return null;
        if (value.length > 256) throw new IllegalArgumentException("Invalid stored texture length");
        String texture = text(ByteBuffer.wrap(value), value.length);
        if (texture.isBlank() || texture.indexOf(0) >= 0) throw new IllegalArgumentException("Invalid stored texture");
        return texture;
    }

    public CompletableFuture<Void> writeTexture(UUID player, String identity, String texture) {
        byte[] bytes = utf8(texture);
        if (texture.isBlank() || bytes.length > 256 || texture.indexOf(0) >= 0)
            throw new IllegalArgumentException("Invalid texture preference");
        return replace(new Key(player, 3, identity), bytes);
    }

    public CompletableFuture<Map<String, Double>> readRoaming(UUID player, String identity, Set<String> allowed) {
        Set<String> fields = Set.copyOf(allowed);
        return submit(() -> {
            var value = readScope(new Key(player, 0, identity));
            return value == null ? null : layout(value, fields);
        });
    }

    // PlayerPreferences.java:181-189. A failed patch over a missing row establishes a scope. A failed
    // read is never a missing row. An explicit replacement, including a clear, needs no database read.
    @Nullable
    private Map<String, Double> readScope(Key key) {
        var failed = failedValues.get(key);
        byte[] raw = visible(key);
        var base = raw == null ? null : decodeRoaming(raw);
        if (failed == null) return base;
        if (failed.changes.isEmpty()) return base == null ? Map.of() : base;
        var merged = new LinkedHashMap<String, Double>();
        if (base != null) merged.putAll(base);
        merged.putAll(failed.changes);
        return Collections.unmodifiableMap(merged);
    }

    public CompletableFuture<Map<String, Double>> restoreRoaming(UUID player, String identity, Set<String> allowed) {
        Set<String> fields = Set.copyOf(allowed);
        return submit(() -> {
            var existing = readScope(new Key(player, 0, identity));
            if (existing != null) return layout(existing, fields);
            Map<String, Double> restored = Map.of();
            ModelId target = ordinaryModel(identity);
            if (target != null && target.version()
                .isPresent()) {
                var value = readDonor(player, target);
                if (value != null) restored = layout(value, fields);
            }
            // FILL is a restore, never a replacement intent. Failure cannot fabricate a visible target row.
            return layout(decodeRoaming(put(player, 0, identity, encodeRoaming(restored), true)), fields);
        });
    }

    // PlayerPreferences.java:138-170,306-315. SQLite BINARY orders 'A' immediately after '@'.
    // Compare IDs first, then read the winning donor. Only the unversioned fallback may be absent.
    @Nullable
    private Map<String, Double> readDonor(UUID player, ModelId target) {
        String family = target.family()
            .orElseThrow();
        String after = family + "@", before = family + "A";
        ModelId best = null;
        while (true) {
            var page = database().pageRoaming(player.toString(), after, before);
            if (page.isEmpty()) break;
            for (String id : page) {
                if (id.compareTo(after) <= 0 || id.compareTo(before) >= 0)
                    throw new IllegalStateException("Invalid roaming preference page");
                after = id;
                best = betterDonor(best, ModelId.parse(id), target);
            }
        }
        // PlayerPreferences.java:155-161. A failed first write has no SQLite key to discover in the pages.
        for (var key : failedValues.keySet()) {
            if (key.kind == 0 && key.player.equals(player))
                best = betterDonor(best, ordinaryModel(key.identity), target);
        }
        var value = readScope(new Key(player, 0, best == null ? family : best.toString()));
        if (best != null && value == null) throw new IllegalStateException("Missing selected roaming donor");
        return value;
    }

    @Nullable
    private static ModelId betterDonor(@Nullable ModelId best, @Nullable ModelId candidate, ModelId target) {
        if (candidate == null || !candidate.family()
            .equals(target.family())
            || candidate.version()
                .isEmpty())
            return best;
        var version = candidate.version()
            .orElseThrow();
        if (version.compareTo(
            target.version()
                .orElseThrow())
            >= 0) return best;
        int order = best == null ? 1
            : version.compareTo(
                best.version()
                    .orElseThrow());
        return order > 0 || order == 0 && candidate.compareTo(best) > 0 ? candidate : best;
    }

    public CompletableFuture<Void> writeRoaming(UUID player, String identity, Map<String, Double> values) {
        // PlayerPreferences.java:210-225. The 1.7 selection and reset owners express CLEAR as an empty map.
        var key = new Key(player, 0, identity);
        if (values.isEmpty()) return replace(key, encodeRoaming(Map.of()), true);
        return replace(key, encodeRoaming(values));
    }

    /** PlayerPreferenceSession.java:209-220 writes a patch, preserving fields outside this installation's layout. */
    public synchronized CompletableFuture<Void> patchRoaming(UUID player, String identity,
        Map<String, Double> changes) {
        if (closing != null) return CompletableFuture.failedFuture(new IllegalStateException("Preferences closed"));
        if (operations >= MAXIMUM_IN_FLIGHT) return full();
        var key = new Key(player, 0, identity);
        boolean merge = queuedPatch != null && !queuedPatch.result.isDone() && queuedPatch.key.equals(key);
        // StorageWriteBuffer.java:240-247, PreferenceValidation.java:9-22. Validate before coalescing,
        // so an invalid delta cannot discard a valid write already in the worker's queue.
        int fields = merge ? queuedPatch.changes.size() : 0;
        try {
            key.validate();
            for (var entry : changes.entrySet()) {
                roamingName(entry);
                if (!merge || !queuedPatch.changes.containsKey(entry.getKey())) fields++;
                if (fields > ModelRoamingLimits.MAX_LOCAL_VARIABLES)
                    throw new IllegalArgumentException("Too many roaming fields");
            }
        } catch (IllegalArgumentException invalid) {
            return CompletableFuture.failedFuture(invalid);
        }
        if (merge) {
            queuedPatch.changes.putAll(changes);
            queuedPatch.admissions++;
            operations++;
            return queuedPatch.result;
        }
        var pending = new PendingPatch(key);
        pending.changes.putAll(changes);
        pending.result = submit(() -> {
            synchronized (PlayerPreferences.this) {
                if (queuedPatch == pending) queuedPatch = null;
                // Coalescing supersedes the earlier operations, leaving one physical attempt.
                operations -= pending.admissions - 1;
            }
            try {
                persistPatch(key, pending.changes);
            } catch (RuntimeException | Error failure) {
                afterPatch(key, pending.changes, false);
                throw failure;
            }
            afterPatch(key, pending.changes, true);
            return null;
        }, true);
        queuedPatch = pending;
        return pending.result;
    }

    private void persistPatch(Key key, Map<String, Double> changes) {
        // Never retry an old failed value as part of a new write. The legacy ABI fallback also reads the
        // physical row directly. Only the newer ABI can merge it atomically with another instance's writes.
        if (database().tryPatch(
            key.player.toString(),
            key.identity,
            encodeRoaming(changes),
            Instant.now()
                .getEpochSecond()))
            return;
        byte[] existing = read(key.player, key.kind, key.identity);
        Map<String, Double> merged = new LinkedHashMap<>();
        if (existing != null) merged.putAll(decodeRoaming(existing));
        merged.putAll(changes);
        put(key.player, key.kind, key.identity, encodeRoaming(merged), false);
    }

    // StorageWriteBuffer.java:218-232,335-352,484-492. A committed patch retires only its own names.
    // A prior failed full replacement remains authoritative locally, with all subsequent patches applied.
    private void afterPatch(Key key, Map<String, Double> changes, boolean committed) {
        var failed = failedValues.get(key);
        if (committed && failed == null) return;
        byte[] replacement = failed == null ? null : failed.replacement;
        var dirty = new LinkedHashMap<String, Double>();
        if (failed != null) dirty.putAll(failed.changes);
        if (committed && replacement == null) {
            dirty.keySet()
                .removeAll(changes.keySet());
            if (dirty.isEmpty()) {
                failedValues.remove(key);
                return;
            }
        } else {
            changes.forEach((name, value) -> dirty.put(name, (double) value.floatValue()));
        }
        retain(key, new FailedValue(replacement, dirty));
    }

    // PlayerPreferences.java:138-160,174-179. Only the intrinsic role lacks an ordinary model identity.
    @Nullable
    private static ModelId ordinaryModel(String value) {
        return PublishedModelId.parse(value) instanceof PublishedModelId.Model model ? model.hash() : null;
    }

    private static Map<String, Double> layout(Map<String, Double> values, Set<String> allowed) {
        // NamedRoamingSnapshot.retain:32-49. A removed field does not invalidate the other stored values.
        if (allowed.containsAll(values.keySet())) return values;
        Map<String, Double> kept = new LinkedHashMap<>(values);
        kept.keySet()
            .retainAll(allowed);
        return Collections.unmodifiableMap(kept);
    }

    private static byte[] roamingName(Map.Entry<String, Double> entry) {
        String key = entry.getKey();
        Double value = entry.getValue();
        if (key == null || key.isEmpty()
            || key.length() > ModelRoamingLimits.MAX_SUFFIX_BYTES
            || key.indexOf(0) >= 0
            || value == null
            || !Float.isFinite(value.floatValue())) throw new IllegalArgumentException("Invalid roaming field");
        byte[] name = utf8(key);
        if (name.length > ModelRoamingLimits.MAX_SUFFIX_BYTES)
            throw new IllegalArgumentException("Invalid roaming name");
        return name;
    }

    private static byte[] encodeRoaming(Map<String, Double> source) {
        if (source.size() > ModelRoamingLimits.MAX_LOCAL_VARIABLES)
            throw new IllegalArgumentException("Too many roaming fields");
        // NamedRoamingSnapshot.java:9-13. Count and fields must come from the same stable snapshot.
        var values = new TreeMap<>(source);
        if (values.size() > ModelRoamingLimits.MAX_LOCAL_VARIABLES)
            throw new IllegalArgumentException("Too many roaming fields");
        // Preserve the deployed v1 row for 0..128 entries. Wider, local-only snapshots need a 16-bit count.
        boolean wide = values.size() > ModelRoamingLimits.MAX_VARIABLES_PER_MODEL;
        ByteBuffer bytes = ByteBuffer.allocate((wide ? 3 : 2) + values.size() * 37);
        if (wide) bytes.put((byte) 2)
            .putShort((short) values.size());
        else bytes.put((byte) 1)
            .put((byte) values.size());
        for (Map.Entry<String, Double> entry : values.entrySet()) {
            byte[] name = roamingName(entry);
            bytes.put((byte) name.length)
                .put(name)
                .putFloat(
                    entry.getValue()
                        .floatValue());
        }
        return Arrays.copyOf(bytes.array(), bytes.position());
    }

    private static Map<String, Double> decodeRoaming(byte[] value) {
        ByteBuffer bytes = ByteBuffer.wrap(value);
        int format = Byte.toUnsignedInt(bytes.get());
        if (format != 1 && format != 2) throw new IllegalArgumentException("Unknown roaming preference format");
        int count = format == 1 ? Byte.toUnsignedInt(bytes.get()) : Short.toUnsignedInt(bytes.getShort());
        if (count > (format == 1 ? ModelRoamingLimits.MAX_VARIABLES_PER_MODEL : ModelRoamingLimits.MAX_LOCAL_VARIABLES))
            throw new IllegalArgumentException("Too many roaming fields");
        Map<String, Double> result = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            int size = Byte.toUnsignedInt(bytes.get());
            if (size == 0 || size > 32) throw new IllegalArgumentException("Invalid roaming name");
            String name = text(bytes, size);
            float number = bytes.getFloat();
            if (name.indexOf(0) >= 0 || !Float.isFinite(number) || result.put(name, (double) number) != null)
                throw new IllegalArgumentException("Invalid roaming field");
        }
        end(bytes);
        return Collections.unmodifiableMap(result);
    }

    private static boolean favourite(byte[] bytes) {
        if (bytes == null) return false;
        if (bytes.length != 1 || bytes[0] < 0 || bytes[0] > 1)
            throw new IllegalArgumentException("Invalid favourite preference");
        return bytes[0] != 0;
    }

    private static byte[] utf8(String value) {
        try {
            ByteBuffer bytes = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(value));
            byte[] out = new byte[bytes.remaining()];
            bytes.get(out);
            return out;
        } catch (Exception failure) {
            throw new IllegalArgumentException("Invalid preference UTF-8", failure);
        }
    }

    private static String shortText(ByteBuffer bytes, int limit) {
        int length = Short.toUnsignedInt(bytes.getShort());
        if (length > limit) throw new IllegalArgumentException("Invalid preference field length");
        return text(bytes, length);
    }

    private static String text(ByteBuffer bytes, int count) {
        if (count < 0 || count > bytes.remaining())
            throw new IllegalArgumentException("Invalid preference text length");
        ByteBuffer part = bytes.slice();
        part.limit(count);
        bytes.position(bytes.position() + count);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .decode(part)
                .toString();
        } catch (Exception failure) {
            throw new IllegalArgumentException("Invalid preference UTF-8", failure);
        }
    }

    private static void version(ByteBuffer bytes) {
        if (bytes.get() != 1) throw new IllegalArgumentException("Unknown preference format");
    }

    private static void end(ByteBuffer bytes) {
        if (bytes.hasRemaining()) throw new IllegalArgumentException("Trailing preference data");
    }

    // ModelStorageInfra.java:285-302, StorageWriteBuffer.java:501-528 and DatabaseWork.java:171-215.
    // The last FIFO entry releases the database after every accepted write. A pending patch needs this
    // monitor to take its snapshot, so all external closers wait for the same entry outside the lock.
    @Override
    public void close() {
        CompletableFuture<Void> drain;
        synchronized (this) {
            if (Thread.currentThread() == worker)
                throw new IllegalStateException("Preference worker cannot close itself");
            if (closing == null) {
                closing = worker == null ? CompletableFuture.completedFuture(null) : CompletableFuture.runAsync(() -> {
                    failedValues.clear();
                    if (database != null) database.close();
                }, work);
                work.shutdown();
            }
            drain = closing;
        }
        drain.join();
    }
}
