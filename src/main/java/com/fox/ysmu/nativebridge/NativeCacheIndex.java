package com.fox.ysmu.nativebridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.function.Function;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.diagnostics.StorageTrace.Event;
import com.fox.ysmu.util.DirectoryAccess.ObservedDirectory;

/**
 * Optional, additive ABI 3 interface. NativeCacheCatalog, NativeCacheRemote and NativeBakeIndex have separate
 * owners upstream (AtomicSharedCache.java:142-158). On 1.7 their exact keys denote opaque whole files.
 */
public final class NativeCacheIndex implements AutoCloseable {

    private static final String MODULE = "cache_index";
    private static final String CHUNK = "chunk";
    // Earlier ABI 3 libraries can have the index without either of these additive JNI entries.
    private static volatile boolean chunkLookupUnavailable;
    private static volatile boolean chunkPublishUnavailable;
    // StorageResult.java:18 and storage/result.h:33.
    public static final int MAXIMUM_ROWS = 64;

    /** The optional ABI extension is absent. A storage access failure is a separate IOException. */
    public static final class UnavailableException extends IOException {

        private static final long serialVersionUID = 1L;

        UnavailableException(Throwable cause) {
            super("Native cache indexes unavailable in this library", cause);
        }
    }

    public enum Role {
        CATALOG,
        REMOTE,
        BAKE
    }

    public enum ReferenceState {
        REFERENCED,
        UNREFERENCED,
        UNKNOWN
    }

    public record BakeObject(Location location, String container, String scope, String version) {}

    public record Conversion(String expected, Location location, String container) {}

    public record Location(String instance, long size, String digest) {

        // A page may contain 64 descriptors. Compile the shared wire grammar once for all of them.
        private static final Pattern DESCRIPTOR = Pattern.compile("([0-9a-f]{32}):([1-9][0-9]{0,9}):([0-9a-f]{64})");

        public static Location parse(String wire) throws IOException {
            if (wire == null || wire.length() > 108) throw new IOException("Invalid cache index location");
            var descriptor = DESCRIPTOR.matcher(wire);
            if (!descriptor.matches()) throw new IOException("Invalid cache index location");
            long size = Long.parseLong(descriptor.group(2));
            if (size > Integer.MAX_VALUE) throw new IOException("Invalid cache object size");
            return new Location(descriptor.group(1), size, descriptor.group(3));
        }

        private String wire() {
            return instance + ":" + size + ":" + digest;
        }
    }

    private final ObservedDirectory root;
    private final Role role;
    private final String database;
    private StorageTrace.Origin openTrace;
    private long handle;
    private boolean closed;

    public NativeCacheIndex(ObservedDirectory root, Role role) throws IOException {
        this(root, role, false);
    }

    // AtomicSharedCache.java:142-151. Only a business operation or initial reference setup
    // may create a missing remote authority. Startup maintenance must use openExisting.
    public static NativeCacheIndex deferredRemote(ObservedDirectory root) throws IOException {
        return new NativeCacheIndex(root, Role.REMOTE, true);
    }

    private NativeCacheIndex(ObservedDirectory root, Role role, boolean deferred) throws IOException {
        this.root = root;
        this.role = role;
        database = role.name()
            .toLowerCase(Locale.ROOT);
        if (!deferred) open(false);
    }

    public synchronized void requireExisting() throws IOException {
        if (closed) throw new IOException("Closed cache index");
        if (handle == 0) open(true);
    }

    private void open(boolean existing) throws IOException {
        openTrace = StorageTrace.capture();
        // StorageWire.java:92-126. ABI 3 returns a handle, without a schema creation flag.
        try {
            root.verify();
            if (!NativeLoader.moduleUsable(MODULE)) throw new UnavailableException(null);
            String path = root.label()
                .toString();
            handle = existing ? openExistingNative(path, role.ordinal()) : openNative(path, role.ordinal());
            if (handle == 0) throw new IOException("Missing cache index owner");
            root.verify();
        } catch (LinkageError missing) {
            traceOpen(" outcome=delivery_failed");
            close();
            throw unavailable(missing);
        } catch (IOException | RuntimeException | Error failure) {
            traceOpen(" outcome=failed");
            // A missing authority is a failed observation. A subsequent business write may still open it.
            if (handle != 0) close();
            if (failure instanceof IllegalStateException)
                throw new IOException("Cannot open " + role + " cache index", failure);
            throw failure;
        }
        traceOpen("");
    }

    private void traceOpen(String outcome) {
        if (openTrace != null && openTrace.enabled())
            openTrace.direct("db_open database=" + database + " path=global" + outcome);
    }

    private static UnavailableException unavailable(LinkageError missing) {
        NativeLoader.onModuleFailure(MODULE, missing);
        return new UnavailableException(missing);
    }

    @FunctionalInterface
    private interface Operation<T> {

        T run(long handle) throws IOException;
    }

    // NativeBusinessObject.java:131-187. Report the operation's fixed name and role, never its business
    // keys, file paths or SQLite messages. Only confirmed writes can count as commits. The 1.7 JNI
    // bridge does not carry transaction phases, so an exception cannot prove rollback.
    private void report(Event event, String action) {
        var trace = StorageTrace.capture();
        if (trace != null) trace.reportDatabase(event, database, action, "global", null);
    }

    private <T> T call(String action, boolean mutation, Operation<T> operation, Function<T, Event> outcome)
        throws IOException {
        if (closed) {
            report(Event.DB_REJECTED, action);
            throw new IOException("Closed cache index");
        }
        if (handle == 0) open(false);
        try {
            root.verify();
        } catch (IOException | SecurityException failure) {
            report(Event.DB_FAILED, action);
            throw failure;
        }
        final T result;
        try {
            result = operation.run(handle);
        } catch (LinkageError missing) {
            report(Event.DB_DELIVERY, action);
            throw unavailable(missing);
        } catch (IllegalStateException failure) {
            // SQLite contention, invalid content and failed transactions are local to this operation.
            report(Event.DB_FAILED, action);
            if (mutation) report(Event.DB_UNKNOWN, action);
            throw new IOException("Native cache index operation failed", failure);
        } catch (IOException invalidReply) {
            report(Event.DB_DELIVERY, action);
            if (mutation) report(Event.DB_UNKNOWN, action);
            throw invalidReply;
        }
        report(outcome.apply(result), action);
        return result;
    }

    private void write(String action, LongConsumer operation) throws IOException {
        call(action, true, id -> {
            operation.accept(id);
            return null;
        }, ignored -> Event.DB_COMMIT);
    }

    public synchronized Location lookup(String scope, String key, String version) throws IOException {
        return call("lookup", false, id -> {
            String wire = lookupNative(id, scope, key, version);
            return wire == null ? null : Location.parse(wire);
        }, location -> location == null ? Event.DB_MISSING : Event.DB_FOUND);
    }

    private void checkChunks(String version, int count) throws IOException {
        if (role != Role.REMOTE) throw new IOException("Chunk pages require a remote cache index");
        checkBatch(count);
        if (version == null || version.isEmpty()) throw new IOException("Missing chunk version");
    }

    /**
     * StorageIndex.java:121-133 and RemoteModelStore.java:575-607. One remote snapshot preserves request order,
     * including repeated keys and a null slot for each miss. Only a missing ABI 3 export permits per-key reads.
     */
    public synchronized List<Location> lookupChunks(String version, List<String> keys) throws IOException {
        int count = keys.size();
        checkChunks(version, count);
        String[] page = keys.toArray(new String[0]);
        if (page.length != count) throw new IOException("Chunk lookup page changed");
        for (String key : page) {
            if (key == null || key.isEmpty()) throw new IOException("Missing chunk key");
        }
        if (!chunkLookupUnavailable) {
            List<Location> result = call("lookupChunks", false, id -> {
                String[] rows;
                try {
                    rows = lookupChunksNative(id, version, page);
                } catch (UnsatisfiedLinkError absent) {
                    chunkLookupUnavailable = true;
                    return null;
                }
                if (rows == null || rows.length != count) throw new IOException("Incomplete chunk lookup page");
                var locations = new ArrayList<Location>(count);
                for (String row : rows) locations.add("".equals(row) ? null : Location.parse(row));
                return Collections.unmodifiableList(locations);
            }, rows -> rows == null ? Event.DB_DELIVERY : Event.DB_FOUND);
            if (result != null) return result;
        }
        var locations = new ArrayList<Location>(count);
        for (String key : page) locations.add(lookup(CHUNK, key, version));
        return Collections.unmodifiableList(locations);
    }

    /**
     * StorageIndex.java:135-143, RemoteChunkWrites.java:130-148 and cache_remote.cc:99-125. Publish one staged
     * page in one transaction. Never replay a failed transaction through the older single-row ABI.
     * UnavailableException means no publication was delivered. Other I/O failures can follow a commit,
     * including the earlier rows of a legacy write, so their files must remain available.
     */
    public synchronized void publishChunks(String version, Map<String, Location> items) throws IOException {
        int count = items.size();
        checkChunks(version, count);
        String[] keys = new String[count];
        Location[] values = new Location[count];
        int index = 0;
        for (var entry : items.entrySet()) {
            if (index >= count) throw new IOException("Chunk publication page changed");
            String key = entry.getKey();
            if (key == null || key.isEmpty()) throw new IOException("Missing chunk key");
            keys[index] = key;
            Location value = entry.getValue();
            if (value == null) throw new IOException("Missing chunk location");
            values[index++] = value;
        }
        if (index != count) throw new IOException("Chunk publication page changed");
        if (!chunkPublishUnavailable) {
            String[] locations = new String[count];
            for (int i = 0; i < count; i++) locations[i] = values[i].wire();
            boolean published = call("publishChunks", true, id -> {
                try {
                    publishChunksNative(id, version, keys, locations);
                    return true;
                } catch (UnsatisfiedLinkError absent) {
                    chunkPublishUnavailable = true;
                    return false;
                }
            }, committed -> committed ? Event.DB_COMMIT : Event.DB_DELIVERY);
            if (published) return;
        }
        for (int i = 0; i < count; i++) {
            try {
                publish(CHUNK, keys[i], version, values[i]);
            } catch (UnavailableException missing) {
                // The caller may discard every staged file only if no earlier row could have committed.
                if (i == 0) throw missing;
                throw new IOException("Partial cache publication through the single-row ABI", missing);
            }
        }
    }

    public synchronized void publish(String scope, String key, String version, Location location) throws IOException {
        publish(scope, key, version, location, "");
    }

    /** cache_remote.cc:142-145. A source and its container become visible in the same commit. */
    public synchronized void publish(String scope, String key, String version, Location location, String container)
        throws IOException {
        write("publish", id -> {
            if (container.isEmpty()) {
                publishNative(id, scope, key, version, location.instance(), location.size(), location.digest());
            } else {
                publishWithContainerNative(
                    id,
                    scope,
                    key,
                    version,
                    location.instance(),
                    location.size(),
                    location.digest(),
                    container);
            }
        });
    }

    /** cache_catalog.cc:284-328. A peer replacing the snapshot or a verified conversion rejects the entire write. */
    public synchronized boolean publishSnapshot(String scope, String version, String expected, Location snapshot,
        Map<String, Conversion> conversions) throws IOException {
        var observed = new StringJoiner("\n");
        for (var entry : conversions.entrySet()) {
            String name = entry.getKey();
            Conversion conversion = entry.getValue();
            Location location = conversion.location();
            if (name.indexOf('\n') >= 0 || conversion.expected()
                .indexOf('\n') >= 0
                || location.instance()
                    .indexOf('\n') >= 0
                || location.digest()
                    .indexOf('\n') >= 0
                || conversion.container()
                    .indexOf('\n') >= 0
                || conversion.container()
                    .indexOf('\r') >= 0)
                throw new IOException("Invalid conversion record");
            observed.add(
                name + ":"
                    + conversion.expected()
                    + ":"
                    + location.instance()
                    + ":"
                    + location.size()
                    + ":"
                    + location.digest()
                    + ":"
                    + conversion.container());
        }
        return call(
            "publishSnapshot",
            true,
            id -> publishSnapshotNative(
                id,
                scope,
                version,
                expected,
                snapshot.instance(),
                snapshot.size(),
                snapshot.digest(),
                observed.toString()),
            committed -> committed ? Event.DB_COMMIT : Event.DB_REJECTED);
    }

    /** CachePruner.java:65-79. Only the cleanup owner can establish coverage before the first bake index. */
    public synchronized void setReferencesComplete(boolean complete) throws IOException {
        write("setReferencesComplete", id -> setReferencesCompleteNative(id, complete));
    }

    private static void checkBatch(int size) throws IOException {
        if (size < 1 || size > MAXIMUM_ROWS) throw new IOException("Invalid cache index batch size");
    }

    /** cache_queries.cc:238-272. A miss remains unknown until this index has complete coverage. */
    public synchronized List<ReferenceState> referencesMany(List<String> containers) throws IOException {
        checkBatch(containers.size());
        var keys = containers.toArray(new String[0]);
        return call(
            "referencesMany",
            false,
            id -> decodeReferences(referencesManyNative(id, keys), keys.length),
            ignored -> Event.DB_FOUND);
    }

    private static List<ReferenceState> decodeReferences(byte[] values, int count) throws IOException {
        if (values == null || values.length != count) throw new IOException("Incomplete reference result");
        var result = new ArrayList<ReferenceState>(values.length);
        for (byte value : values) {
            result.add(switch (value) {
                case 0 -> ReferenceState.UNKNOWN;
                case 1 -> ReferenceState.REFERENCED;
                case 2 -> ReferenceState.UNREFERENCED;
                default -> throw new IOException("Invalid reference state");
            });
        }
        return List.copyOf(result);
    }

    /**
     * CachePruner.java:153-162,213-224. Pass an empty cursor initially, then the last location's instance.
     * An empty container has no reference evidence. It still participates in explicit version cleanup.
     */
    public synchronized List<BakeObject> pageBakes(String afterInstance) throws IOException {
        // bake_index.cc:209-218 returns FOUND even for the final empty page.
        return call(
            "pageObjects",
            false,
            id -> decodeBakes(pageBakesNative(id, afterInstance), afterInstance),
            ignored -> Event.DB_FOUND);
    }

    private static List<BakeObject> decodeBakes(String[] fields, String afterInstance) throws IOException {
        if (fields == null || fields.length % 4 != 0 || fields.length > 4 * MAXIMUM_ROWS)
            throw new IOException("Invalid bake page size");
        var result = new ArrayList<BakeObject>(fields.length / 4);
        String cursor = afterInstance;
        for (int i = 0; i < fields.length; i += 4) {
            Location location = Location.parse(fields[i]);
            String container = fields[i + 1];
            String scope = fields[i + 2];
            String version = fields[i + 3];
            if (location.instance()
                .compareTo(cursor) <= 0 || container == null
                || scope == null
                || version == null) throw new IOException("Invalid bake page entry");
            result.add(new BakeObject(location, container, scope, version));
            cursor = location.instance();
        }
        return List.copyOf(result);
    }

    /** cache_queries.cc:125-149. A stale location rejects the whole page before any physical deletion. */
    public synchronized void revokePage(List<Location> locations) throws IOException {
        checkBatch(locations.size());
        String[] page = new String[locations.size()];
        for (int i = 0; i < page.length; i++) page[i] = locations.get(i)
            .wire();
        write("revokePage", id -> revokePageNative(id, page));
    }

    /** A concurrent replacement under the same business key must survive a failed reader. */
    public synchronized boolean retireExact(Location entry) throws IOException {
        return call(
            "retireExact",
            true,
            id -> retireExactNative(id, entry.instance(), entry.size(), entry.digest()),
            changed -> changed ? Event.DB_COMMIT : Event.DB_REJECTED);
    }

    public synchronized String maintenance(long revision, long completed, boolean all) throws IOException {
        // CacheMaintenance.java:81-90 and cache_index.rs:777-805. Only completion returns the
        // affected row count. A stale revision must not be reported as a successful completion.
        Operation<String> request = id -> maintenanceNative(id, revision, completed, all);
        if (revision == -2) return call("readMaintenance", false, request, ignored -> Event.DB_FOUND);
        if (revision == -1) return call("resetMaintenance", true, request, ignored -> Event.DB_COMMIT);
        return call(
            "completeMaintenance",
            true,
            request,
            changed -> "1".equals(changed) ? Event.DB_COMMIT : Event.DB_REJECTED);
    }

    /** ConvertedSourceIndexStore.java:155-193. Only a fully observed scope can drop absent sources. */
    public synchronized void finishScan(String scope, String names) throws IOException {
        write("finishScan", id -> finishScanNative(id, scope, names));
    }

    public synchronized void retireMissing(String scope, String names) throws IOException {
        write("retireMissing", id -> retireMissingNative(id, scope, names));
    }

    public synchronized void retireOtherVersions(String scope, String version) throws IOException {
        write("retireOtherVersions", id -> retireVersionNative(id, scope, version));
    }

    public synchronized void retireConvertedVersions(String version) throws IOException {
        write("retireConvertedVersions", id -> retireConvertedVersionsNative(id, version));
    }

    public synchronized String retired() throws IOException {
        return call("retired", false, NativeCacheIndex::retiredNative, ignored -> Event.DB_FOUND);
    }

    public synchronized void forget(String instance) throws IOException {
        write("forget", id -> forgetNative(id, instance));
    }

    /** CachePruner.java:166-183. Forget the page only after all of its files have been removed. */
    public synchronized void forgetPage(String instances) throws IOException {
        write("forgetPage", id -> forgetPageNative(id, instances));
    }

    /** NativeCacheRemote.java:146-163. One bounded transaction stores the latest use of each container. */
    public synchronized void maxUsage(Map<String, Long> rows) throws IOException {
        int size = rows.size();
        checkBatch(size);
        String[] containers = new String[size];
        long[] times = new long[size];
        int index = 0;
        for (var entry : rows.entrySet()) {
            if (index >= size) throw new IOException("Remote usage batch changed");
            containers[index] = Objects.requireNonNull(entry.getKey());
            times[index++] = Objects.requireNonNull(entry.getValue());
        }
        if (index != size) throw new IOException("Remote usage batch changed");
        write("maxUsage", id -> maxUsageNative(id, containers, times));
    }

    /** Returns -1 if this container has no recorded use. */
    public synchronized long readUsage(String container) throws IOException {
        return call(
            "readUsage",
            false,
            id -> readUsageNative(id, container),
            seconds -> seconds < 0 ? Event.DB_MISSING : Event.DB_FOUND);
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (handle != 0) {
            try {
                closeNative(handle);
                if (openTrace != null && openTrace.enabled())
                    openTrace.direct("db_handle_close database=" + database + " path=global");
            } catch (LinkageError | IllegalStateException failure) {
                NativeLoader.onModuleFailure(MODULE, failure);
            } finally {
                handle = 0;
            }
        }
    }

    private static native long openNative(String root, int role);

    private static native long openExistingNative(String root, int role);

    private static native void closeNative(long handle);

    private static native String lookupNative(long handle, String scope, String key, String version);

    private static native String[] lookupChunksNative(long handle, String version, String[] keys);

    private static native void publishChunksNative(long handle, String version, String[] keys, String[] locations);

    private static native void publishNative(long handle, String scope, String key, String version, String instance,
        long size, String digest);

    private static native void publishWithContainerNative(long handle, String scope, String key, String version,
        String instance, long size, String digest, String container);

    private static native boolean publishSnapshotNative(long handle, String scope, String version, String expected,
        String instance, long size, String digest, String conversions);

    private static native void setReferencesCompleteNative(long handle, boolean complete);

    private static native byte[] referencesManyNative(long handle, String[] containers);

    private static native String[] pageBakesNative(long handle, String afterInstance);

    private static native void revokePageNative(long handle, String[] locations);

    private static native boolean retireExactNative(long handle, String instance, long size, String digest);

    private static native String maintenanceNative(long handle, long expected, long completed, boolean all);

    private static native void finishScanNative(long handle, String scope, String names);

    private static native void retireMissingNative(long handle, String scope, String names);

    private static native void retireVersionNative(long handle, String scope, String version);

    private static native void retireConvertedVersionsNative(long handle, String version);

    private static native String retiredNative(long handle);

    private static native void forgetNative(long handle, String instance);

    private static native void forgetPageNative(long handle, String instances);

    private static native void maxUsageNative(long handle, String[] containers, long[] times);

    private static native long readUsageNative(long handle, String container);
}
