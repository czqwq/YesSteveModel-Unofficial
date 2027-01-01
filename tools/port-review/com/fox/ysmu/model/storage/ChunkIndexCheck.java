package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Location;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.util.DirectoryAccess;

/** GlobalCacheCheck provides a fresh JVM and an isolated SQLite root for each ABI 3 library. */
final class ChunkIndexCheck {

    private static final String VERSION = GlobalCache.FORMAT;

    private ChunkIndexCheck() {}

    // StorageIndex.java:121-143 and RemoteModelStore.java:593-600. Request order includes misses and aliases.
    static void run(Path base, boolean previous) throws IOException {
        descriptors();
        var root = DirectoryAccess.ensureDirectory(base.resolve("chunk-index"));
        var items = new LinkedHashMap<String, Location>();
        for (int i = 1; i <= 64; i++) items.put("chunk-" + i, location(i));
        var keys = List.copyOf(items.keySet());
        var values = List.copyOf(items.values());
        var tooMany = new LinkedHashMap<>(items);
        tooMany.put("chunk-65", location(65));
        for (var role : List.of(Role.CATALOG, Role.BAKE)) {
            try (var index = new NativeCacheIndex(root, role)) {
                reject(() -> index.lookupChunks(VERSION, keys));
                reject(() -> index.publishChunks(VERSION, items));
            }
        }
        var index = NativeCacheIndex.deferredRemote(root);
        try (index) {
            reject(() -> index.lookupChunks(VERSION, List.of()));
            reject(() -> index.publishChunks(VERSION, Map.of()));
            reject(() -> index.lookupChunks(VERSION, List.copyOf(tooMany.keySet())));
            reject(() -> index.publishChunks(VERSION, tooMany));
            reject(() -> index.lookupChunks("", keys));
            reject(() -> index.publishChunks("", items));
            reject(() -> index.lookupChunks(VERSION, List.of("")));
            reject(() -> index.publishChunks(VERSION, Map.of("", location(1))));
            check(index.lookupChunks(VERSION, keys).equals(Collections.nCopies(64, null)),
                "oversized page left no partial publication");
            index.publishChunks(VERSION, items);
            check(index.lookupChunks(VERSION, keys).equals(values), "64 ordered locations");
            check(index.lookupChunks(VERSION, List.of("absent", "chunk-64", "chunk-1", "chunk-64", "absent"))
                .equals(Arrays.asList(null, location(64), location(1), location(64), null)),
                "ordered hits, repeated keys and miss slots");
            check(index.lookupChunks("other-version", List.of("chunk-1")).get(0) == null,
                "lookup requires the exact chunk version");
            check(location(1).equals(index.lookup(GlobalCache.REMOTE_CHUNK, "chunk-1", VERSION)),
                "ordinary lookup sees a batch publication");
            index.publish(GlobalCache.REMOTE_MODEL, "chunk-1", VERSION, location(66));
            index.publish(GlobalCache.REMOTE_CHUNK, "chunk-65", VERSION, location(65));
            check(index.lookupChunks(VERSION, List.of("chunk-65", "chunk-1")).equals(List.of(location(65), location(1))),
                "chunk pages read ordinary publications and isolate other remote scopes");

            var invalid = reject(() -> index.lookupChunks(VERSION, List.of("chunk-1", "x".repeat(4097))));
            nativeFailure(invalid, previous ? "lookupNative" : "lookupChunksNative");
            try (var peer = new NativeCacheIndex(root, Role.REMOTE)) {
                collision(index, peer, previous);
            }
            index.publishChunks("next", Map.of("chunk-1", location(68)));
            check(index.lookup(GlobalCache.REMOTE_CHUNK, "chunk-1", VERSION) == null
                && location(66).equals(index.lookup(GlobalCache.REMOTE_MODEL, "chunk-1", VERSION)),
                "one-row replacement retires only the prior chunk version");
        }
        reject(() -> index.lookupChunks(VERSION, keys));
        reject(() -> index.publishChunks(VERSION, items));
        check(NativeLoader.moduleUsable("cache_index"), "chunk operations left the cache module enabled");
        try (var reopened = new NativeCacheIndex(root, Role.REMOTE)) {
            check(reopened.lookupChunks("next", List.of("chunk-1")).equals(List.of(location(68)))
                && reopened.lookupChunks(VERSION, keys.subList(1, 64)).equals(values.subList(1, 64)),
                "chunk pages survive reopening after a transaction failure");
        }
        System.out.println("CHUNK_INDEX_RESULT mode=" + (previous ? "single-row" : "batch")
            + " page=64 bounds=pass order=pass collision=pass reopen=pass");
    }

    // cache_remote.cc:112-125. Row two collides with an instance in the database, not another input row.
    // A replay through the single-row ABI would visibly change row one after the native rollback.
    private static void collision(NativeCacheIndex index, NativeCacheIndex peer, boolean previous) throws IOException {
        String method = previous ? "publishNative" : "publishChunksNative";
        nativeFailure(reject(() -> index.publishChunks(VERSION, Map.of("chunk-1", location(2)))), method);
        check(peer.lookupChunks(VERSION, List.of("chunk-1")).equals(List.of(location(1))) && peer.retired().isEmpty(),
            "single-row rejection retains the old live location");
        var page = new LinkedHashMap<String, Location>();
        page.put("chunk-1", location(67));
        page.put("chunk-2", location(3));
        nativeFailure(reject(() -> index.publishChunks(VERSION, page)), method);
        check(peer.lookupChunks(VERSION, List.of("chunk-1", "chunk-2", "chunk-3"))
            .equals(List.of(location(previous ? 67 : 1), location(2), location(3))),
            previous ? "previous single-row commits preserved" : "whole page rolled back without a retry");
        if (previous) check(Location.parse(peer.retired()).equals(location(1)), "only the committed row was retired");
        else check(peer.retired().isEmpty(), "failed batch retired no file");
    }

    private static void descriptors() throws IOException {
        String instance = "a".repeat(32);
        String digest = "f".repeat(64);
        String largest = instance + ":" + Integer.MAX_VALUE + ":" + digest;
        check(Location.parse(largest).equals(new Location(instance, Integer.MAX_VALUE, digest)),
            "maximum descriptor size");
        for (String size : List.of("", "0", "01", "-1", "2147483648", "1:2"))
            reject(() -> Location.parse(instance + ":" + size + ":" + digest));
        reject(() -> Location.parse("G" + instance.substring(1) + ":1:" + digest));
        reject(() -> Location.parse(instance + ":1:" + digest.substring(1) + "\n"));
    }

    private static Location location(int id) {
        return new Location(String.format(Locale.ROOT, "%032x", id), id, String.format(Locale.ROOT, "%064x", id));
    }

    @FunctionalInterface
    private interface Request {
        void run() throws IOException;
    }

    private static IOException reject(Request request) throws IOException {
        try {
            request.run();
            throw new AssertionError("Invalid chunk index request succeeded");
        } catch (NativeCacheIndex.UnavailableException disabled) {
            throw disabled;
        } catch (IOException expected) {
            return expected;
        }
    }

    // Inspect the JNI exception itself so a silent fallback cannot pass as a native batch on the current DLL.
    private static void nativeFailure(IOException failure, String method) {
        if (!(failure.getCause() instanceof IllegalStateException cause)
            || Arrays.stream(cause.getStackTrace()).noneMatch(frame -> frame.isNativeMethod()
                && frame.getClassName().equals(NativeCacheIndex.class.getName()) && frame.getMethodName().equals(method)))
            throw new AssertionError("Expected failure from " + method, failure);
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
