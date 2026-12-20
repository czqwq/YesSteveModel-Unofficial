package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.roaming.ModelRoamingLimits;
import com.fox.ysmu.nativebridge.NativePlayerData;

/**
 * UUID-scoped preferences. Upstream PlayerPreferences.java:109-222 and PreferenceValidation.java:8-27.
 * The port keeps its existing config/ysmu root; one ordered I/O owner replaces DatabaseWork's host service.
 * Completions describe storage only: the client owner decides whether a result still belongs to its connection.
 */
public final class PlayerPreferences implements AutoCloseable {

    private static final PlayerPreferences INSTANCE = new PlayerPreferences(Path.of("config", "ysmu", "data"));
    private final Path root;
    private final ExecutorService work = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "YSMU-Preferences");
        thread.setDaemon(true);
        return thread;
    });
    private NativePlayerData database;
    private boolean closed;
    private PendingPatch queuedPatch;

    // StorageWriteBuffer.java:218-247,272-312 merges pending patches within a write window.
    // 1.7 has one local producer, and uses the existing FIFO worker for the persistence boundary.
    private static final class PendingPatch {

        private final UUID player;
        private final String identity;
        private final Map<String, Double> changes = new LinkedHashMap<>();
        private CompletableFuture<Void> result;

        private PendingPatch(UUID player, String identity) {
            this.player = player;
            this.identity = identity;
        }
    }

    public record LocalSelection(String identity, String model, String texture, String location) {}

    public PlayerPreferences(Path root) {
        this.root = root.toAbsolutePath()
            .normalize();
    }

    public static PlayerPreferences get() {
        return INSTANCE;
    }

    private NativePlayerData database() {
        if (database == null) {
            try {
                // Upstream CacheDirectoryGuard.open(root) ensures the fixed storage directory before opening native
                // storage; NativePlayerData intentionally creates only the database file inside that directory.
                Files.createDirectories(root);
                database = new NativePlayerData(root);
            } catch (IOException failure) {
                throw new IllegalStateException("Could not create player preference storage directory", failure);
            }
        }
        return database;
    }

    private synchronized <T> CompletableFuture<T> submit(Supplier<T> operation) {
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Preferences closed"));
        queuedPatch = null;
        var trace = ResourceTrace.client();
        return CompletableFuture.supplyAsync(() -> {
            try (var binding = StorageTrace.batch(trace)) {
                return operation.get();
            }
        }, work);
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

    public CompletableFuture<LocalSelection> readSelection(UUID player) {
        return submit(() -> {
            byte[] value = read(player, 2, "");
            if (value == null) return null;
            ByteBuffer bytes = ByteBuffer.wrap(value);
            version(bytes);
            String identity = shortText(bytes), texture = shortText(bytes);
            String address = bytes.hasRemaining() ? text(bytes, bytes.getInt()) : "";
            end(bytes);
            return new LocalSelection(identity, address, texture, address);
        });
    }

    public CompletableFuture<Void> writeSelection(UUID player, LocalSelection selection) {
        byte[] identity = utf8(selection.identity()), texture = utf8(selection.texture());
        String address = selection.location() == null || selection.location()
            .isEmpty() ? selection.model() : selection.location();
        byte[] location = utf8(address);
        if (identity.length > 65535 || texture.length > 256 || location.length > 4096)
            throw new IllegalArgumentException("Invalid local selection");
        byte[] value = ByteBuffer.allocate(9 + identity.length + texture.length + location.length)
            .put((byte) 1)
            .putShort((short) identity.length)
            .put(identity)
            .putShort((short) texture.length)
            .put(texture)
            .putInt(location.length)
            .put(location)
            .array();
        return submit(() -> {
            put(player, 2, "", value, false);
            return null;
        });
    }

    public CompletableFuture<Boolean> readFavourite(UUID player, String identity) {
        return submit(() -> favourite(read(player, 1, identity)));
    }

    public CompletableFuture<Void> writeFavourite(UUID player, String identity, boolean value) {
        return submit(() -> {
            put(player, 1, identity, new byte[] { (byte) (value ? 1 : 0) }, false);
            return null;
        });
    }

    public CompletableFuture<Set<String>> readFavourites(UUID player) {
        return submit(() -> {
            Set<String> result = new LinkedHashSet<>();
            for (Map.Entry<String, byte[]> row : all(player, 1).entrySet())
                if (favourite(row.getValue())) result.add(row.getKey());
            return Collections.unmodifiableSet(result);
        });
    }

    public CompletableFuture<String> readTexture(UUID player, String identity) {
        return submit(() -> {
            byte[] value = read(player, 3, identity);
            return value == null ? null : text(ByteBuffer.wrap(value), value.length);
        });
    }

    public CompletableFuture<Void> writeTexture(UUID player, String identity, String texture) {
        byte[] bytes = utf8(texture);
        if (texture.isBlank() || bytes.length > 256 || texture.indexOf(0) >= 0)
            throw new IllegalArgumentException("Invalid texture preference");
        return submit(() -> {
            put(player, 3, identity, bytes, false);
            return null;
        });
    }

    public CompletableFuture<Map<String, Double>> readRoaming(UUID player, String identity, Set<String> allowed) {
        Set<String> fields = Set.copyOf(allowed);
        return submit(() -> {
            byte[] value = read(player, 0, identity);
            return value == null ? null : layout(decodeRoaming(value), fields);
        });
    }

    public CompletableFuture<Map<String, Double>> restoreRoaming(UUID player, String identity, Set<String> allowed) {
        Set<String> fields = Set.copyOf(allowed);
        return submit(() -> {
            byte[] existing = read(player, 0, identity);
            if (existing != null) return layout(decodeRoaming(existing), fields);
            Map<String, Double> restored = Map.of();
            ModelId target = parse(identity), donor = null;
            byte[] value = null;
            if (target != null && target.version()
                .isPresent()) {
                for (Map.Entry<String, byte[]> row : all(player, 0).entrySet()) {
                    ModelId candidate = parse(row.getKey());
                    if (candidate == null || candidate.version()
                        .isEmpty()
                        || !candidate.family()
                            .equals(target.family())
                        || candidate.version()
                            .get()
                            .compareTo(
                                target.version()
                                    .get())
                            >= 0)
                        continue;
                    int order = donor == null ? 1
                        : candidate.version()
                            .get()
                            .compareTo(
                                donor.version()
                                    .get());
                    if (order > 0 || order == 0 && candidate.toString()
                        .compareTo(donor.toString()) > 0) {
                        donor = candidate;
                        value = row.getValue();
                    }
                }
                // PlayerPreferences.java:138-166 selects the newest lower version, then the unversioned family.
                if (donor == null) value = read(
                    player,
                    0,
                    target.family()
                        .orElseThrow());
                if (value != null) restored = layout(decodeRoaming(value), fields);
            }
            return layout(decodeRoaming(put(player, 0, identity, encodeRoaming(restored), true)), fields);
        });
    }

    public CompletableFuture<Void> writeRoaming(UUID player, String identity, Map<String, Double> values) {
        byte[] snapshot = encodeRoaming(values);
        return submit(() -> {
            put(player, 0, identity, snapshot, false);
            return null;
        });
    }

    /** PlayerPreferenceSession.java:209-220 writes a patch, preserving fields outside this installation's layout. */
    public synchronized CompletableFuture<Void> patchRoaming(UUID player, String identity,
        Map<String, Double> changes) {
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Preferences closed"));
        if (queuedPatch != null && queuedPatch.player.equals(player) && queuedPatch.identity.equals(identity)) {
            queuedPatch.changes.putAll(changes);
            return queuedPatch.result;
        }
        var pending = new PendingPatch(player, identity);
        pending.changes.putAll(changes);
        pending.result = submit(() -> {
            synchronized (PlayerPreferences.this) {
                if (queuedPatch == pending) queuedPatch = null;
            }
            byte[] existing = read(player, 0, identity);
            Map<String, Double> merged = new LinkedHashMap<>();
            if (existing != null) merged.putAll(decodeRoaming(existing));
            merged.putAll(pending.changes);
            put(player, 0, identity, encodeRoaming(merged), false);
            return null;
        });
        queuedPatch = pending;
        return pending.result;
    }

    private Map<String, byte[]> all(UUID player, int kind) {
        Map<String, byte[]> result = new LinkedHashMap<>();
        String after = "";
        while (true) {
            Map<String, byte[]> page = database().page(player.toString(), kind, after);
            if (page.isEmpty()) return result;
            for (Map.Entry<String, byte[]> row : page.entrySet()) {
                if (row.getKey()
                    .compareTo(after) <= 0) throw new IllegalStateException("Non-progressing preference page");
                result.put(row.getKey(), row.getValue());
                after = row.getKey();
            }
        }
    }

    private static ModelId parse(String value) {
        try {
            return ModelId.parse(value);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static Map<String, Double> layout(Map<String, Double> values, Set<String> allowed) {
        // NamedRoamingSnapshot.retain:32-49. A removed field does not invalidate the other stored values.
        if (allowed.containsAll(values.keySet())) return values;
        Map<String, Double> kept = new LinkedHashMap<>(values);
        kept.keySet()
            .retainAll(allowed);
        return Collections.unmodifiableMap(kept);
    }

    private static byte[] encodeRoaming(Map<String, Double> values) {
        if (values.size() > ModelRoamingLimits.MAX_LOCAL_VARIABLES)
            throw new IllegalArgumentException("Too many roaming fields");
        // Preserve the deployed v1 row for 0..128 entries. Wider, local-only snapshots need a 16-bit count.
        boolean wide = values.size() > ModelRoamingLimits.MAX_VARIABLES_PER_MODEL;
        ByteBuffer bytes = ByteBuffer.allocate((wide ? 3 : 2) + values.size() * 37);
        if (wide) bytes.put((byte) 2)
            .putShort((short) values.size());
        else bytes.put((byte) 1)
            .put((byte) values.size());
        for (Map.Entry<String, Double> entry : new TreeMap<>(values).entrySet()) {
            byte[] name = utf8(entry.getKey());
            float value = entry.getValue()
                .floatValue();
            if (name.length == 0 || name.length > 32
                || entry.getKey()
                    .indexOf(0) >= 0
                || !Float.isFinite(value)) throw new IllegalArgumentException("Invalid roaming value");
            bytes.put((byte) name.length)
                .put(name)
                .putFloat(value);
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

    private static String shortText(ByteBuffer bytes) {
        return text(bytes, Short.toUnsignedInt(bytes.getShort()));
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

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        work.execute(() -> { if (database != null) database.close(); });
        work.shutdown();
    }
}
