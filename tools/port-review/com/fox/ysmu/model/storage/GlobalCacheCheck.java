package com.fox.ysmu.model.storage;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;

import com.fox.ysmu.client.model.GlobalBakeCheck;
import com.fox.ysmu.diagnostics.ResourceTraceCheck;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.preview.GlobalPreviewCheck;
import com.fox.ysmu.model.resource.mxc.RemoteModelStoreCheck;
import com.fox.ysmu.model.storage.CacheMaintenance.Status;
import com.fox.ysmu.nativebridge.AssetDirectoryCheck;
import com.fox.ysmu.nativebridge.NativeCacheCoordinator;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Conversion;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Location;
import com.fox.ysmu.nativebridge.NativeCacheIndex.ReferenceState;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.nativebridge.NativePlayerData;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.DirectoryAccess.ObservedDirectory;
import com.fox.ysmu.util.ThreadTools;

/**
 * AtomicSharedCache.java:142-158,206-241 and CacheRootCoordinator.java:89-120,188-224. Run the actual JNI
 * owners in two independent game directories. No user cache, extracted native or singleton survives a check.
 * The default run requires the new library. Pass --legacy for an ABI 3 fixture without cache indexes or
 * --previous-chunks for one with the indexes but without chunk pages. Both run in fresh JVMs.
 */
public final class GlobalCacheCheck {

    private static final String KEY = "a".repeat(32);
    private static final String REMOVED = "b".repeat(32);
    private static final String SCOPE = "d".repeat(64);
    private static final String UNOBSERVED = "e".repeat(64);
    private static final String MODEL = "author/model";
    private static final UUID PLAYER = new UUID(0, 9);
    private static final long NOW = 2_000_000;
    private static final int SIZE = 2 * 65536 + 23;
    private static int passed;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            runIsolated("current", null);
            return;
        }
        if (args.length != 2) throw new IllegalArgumentException(
            "Expected no arguments, --legacy <library> or --previous-chunks <absolute library path>");
        if (args[0].equals("--legacy") || args[0].equals("--previous-chunks")) {
            Path library = Path.of(args[1]);
            if (args[0].equals("--previous-chunks") && !library.isAbsolute())
                throw new IllegalArgumentException("Expected an absolute path to the previous ABI 3 library");
            runIsolated(args[0].substring(2), library.toRealPath());
            return;
        }
        Path base = Path.of(args[1]).toRealPath();
        if (!Path.of("").toRealPath().equals(base.resolve(args[0]))
            || !Files.isRegularFile(base.resolve("runtime.jar")))
            throw new IllegalArgumentException("Worker requires an isolated test directory");
        var root = DirectoryAccess.ensureDirectory(base.resolve("shared cache"));
        NativeLoader.ensureLoaded();
        check(NativeLoader.isAvailable() && NativeLoader.ABI_VERSION == 3, NativeLoader.status());
        try {
            switch (args[0]) {
                case "legacy" -> legacy(root);
                case "legacy-index" -> legacyIndex(root);
                case "previous-chunks" -> {
                    ChunkIndexCheck.run(base, true);
                    GlobalCache.initialize(root);
                    check(GlobalCache.enabled(), "previous ABI 3 retains the global cache after chunk fallback");
                    RemoteModelStoreCheck.runShared(root.label());
                }
                case "peer" -> peer(base, root);
                case "preferences-exit" -> pendingPreferences(base);
                case "current" -> {
                    ChunkIndexCheck.run(base, false);
                    preferenceShutdown(base);
                    PreferenceOverlayCheck.run(base);
                    interruptedAdmission(DirectoryAccess.ensureDirectory(base.resolve("coordination")));
                    share(base, root);
                    maintenance(root);
                    resetWhileOpening(base);
                    bakeReferences(base);
                    corruption(root);
                    GlobalPreviewCheck.run(root);
                    RemoteModelStoreCheck.runShared(root.label());
                    GlobalBakeCheck.checkGlobal();
                    RemoteUsageCheck.run(root);
                }
                default -> throw new IllegalArgumentException(args[0]);
            }
        } finally {
            ThreadTools.THREAD_POOL.shutdownNow();
        }
        System.out.println("GLOBAL_CACHE_RESULT mode=" + args[0] + " pass=" + passed + " fail=0");
    }

    // Keep the Gradle-provided runtime classpath, even when it exceeds the Windows command line limit.
    // Each child extracts into its own working directory. The launcher can delete both after DLL unload.
    private static void runIsolated(String mode, Path fixtureLibrary) throws Exception {
        Path base = Files.createTempDirectory(Files.createDirectories(Path.of("build")), "global-cache-")
            .toRealPath();
        try {
            var paths = new StringJoiner(" ");
            if (fixtureLibrary != null) {
                String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
                String platform = os.startsWith("windows") ? "windows" : os.startsWith("linux") ? "linux" : "macos";
                String arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
                String cpu = arch.equals("aarch64") || arch.equals("arm64") ? "aarch64" : "x86_64";
                Path fixture = base.resolve("fixture");
                Path folder = Files.createDirectories(fixture.resolve("assets/ysmu/native/" + platform + "-" + cpu));
                Files.copy(fixtureLibrary, folder.resolve(System.mapLibraryName("ysmu_native")));
                paths.add(fixture.toUri().toASCIIString());
            }
            for (String entry : System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator))) {
                paths.add(Path.of(entry).toAbsolutePath().toUri().toASCIIString());
            }
            var manifest = new Manifest();
            manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
            manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, paths.toString());
            try (var jar = new JarOutputStream(Files.newOutputStream(base.resolve("runtime.jar")), manifest)) {
                // This jar only forwards the classpath.
            }
            // Coordinator and index share a failure flag. Test both missing exports on a fresh module.
            if (mode.equals("legacy")) await(start(base, "legacy-index"), 60);
            await(start(base, mode), 240);
            if (fixtureLibrary != null) {
                try (var extracted = Files.walk(base.resolve(mode).resolve("config/ysmu/native"))) {
                    Path library = extracted.filter(path -> path.getFileName().toString()
                        .equals(System.mapLibraryName("ysmu_native"))).findFirst().orElseThrow();
                    check(Files.mismatch(fixtureLibrary, library) == -1, "loaded requested ABI 3 fixture");
                }
            }
        } finally {
            try (var paths = Files.walk(base)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static Process start(Path base, String mode) throws IOException {
        Path java = Path.of(System.getProperty("java.home"), "bin", File.separatorChar == '\\' ? "java.exe" : "java");
        return new ProcessBuilder(java.toString(), "-Xmx384m", "-cp", base.resolve("runtime.jar").toString(),
            GlobalCacheCheck.class.getName(), mode, base.toString())
            .directory(Files.createDirectory(base.resolve(mode)).toFile())
            .redirectOutput(ProcessBuilder.Redirect.INHERIT)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start();
    }

    private static void await(Process child, long seconds) throws InterruptedException {
        try {
            if (!child.waitFor(seconds, TimeUnit.SECONDS)) throw new AssertionError("Cache JVM timed out");
            if (child.exitValue() != 0) throw new AssertionError("Cache JVM exited with " + child.exitValue());
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    private static void legacy(ObservedDirectory root) throws IOException {
        Path home = Files.createDirectory(root.label().resolve("legacy-home"));
        Path sharedPreferences = Files.createDirectory(home.resolve("data"));
        Path existing = sharedPreferences.resolve("preferences-c2.sqlite");
        byte[] marker = { 7, 3, 5, 1 };
        Files.write(existing, marker);
        var roots = ServerModelManager.initializeModelRoots(Path.of(""), Map.of("YSM_HOME", home.toString()));
        check(Files.isSameFile(ServerModelManager.defaultModelsRoot(), home.resolve("model"))
            && Files.isSameFile(roots.cacheRoot(), home.resolve("cache")) && roots.preferencesGuard() == null,
            "old ABI retains the global model and cache roots but isolates preference updates");
        GlobalCache.initialize(roots.cacheGuard());
        check(!GlobalCache.enabled() && !NativeLoader.moduleUsable("cache_index"), "old ABI disables cache index");
        GlobalPreviewCheck.runFallback();
        check(!GlobalCache.publishBytes(Role.CATALOG, SCOPE, KEY, "1", new byte[] { 1 })
            && GlobalCache.read(Role.CATALOG, SCOPE, KEY, "1", SIZE) == null, "old ABI keeps ordinary cache misses");
        check(NativeLoader.moduleUsable("storage"), "old ABI keeps preference module");
        check(!AssetDirectoryCheck.atomicPatchSupported(root.label()), "old ABI lacks atomic patch");
        Path preferences = ServerModelManager.FOLDER.resolve("data");
        try (var store = PlayerPreferences.get()) {
            store.writeFavourite(PLAYER, MODEL, true).join();
            check(Files.isRegularFile(preferences.resolve("preferences-c2.sqlite")),
                "old ABI process owner opens the instance preference database");
            store.patchRoaming(PLAYER, MODEL, Map.of("first", 1.0)).join();
            store.patchRoaming(PLAYER, MODEL, Map.of("second", 2.0)).join();
            check(store.readFavourite(PLAYER, MODEL).join(), "old ABI persists favourites");
            check(store.readRoaming(PLAYER, MODEL, Set.of("first", "second")).join()
                .equals(Map.of("first", 1.0, "second", 2.0)), "old ABI sequential patches preserve fields");
            store.writeRoaming(PLAYER, MODEL + "@1.0.0", Map.of("first", 3.0)).join();
            check(store.restoreRoaming(PLAYER, MODEL + "@1.1.0", Set.of("first")).join()
                .equals(Map.of("first", 3.0)), "old ABI restores an instance donor using whole-row pagination");
        }
        try (var files = Files.list(sharedPreferences)) {
            check(Arrays.equals(marker, Files.readAllBytes(existing)) && files.toList().equals(List.of(existing)),
                "old ABI leaves existing shared preferences untouched and removes only its private probe");
        }
    }

    private static void legacyIndex(ObservedDirectory root) throws IOException {
        try (var index = new NativeCacheIndex(root, Role.CATALOG)) {
            throw new AssertionError("Unexpected cache index in the legacy fixture");
        } catch (NativeCacheIndex.UnavailableException missing) {
            check(missing.getCause() instanceof UnsatisfiedLinkError && !NativeLoader.moduleUsable("cache_index")
                && NativeLoader.moduleUsable("storage"), "missing index JNI disables only cache features");
        }
    }

    private static String scope(Role role) {
        return switch (role) {
            case CATALOG -> SCOPE;
            case REMOTE -> GlobalCache.REMOTE_MODEL;
            case BAKE -> GlobalCache.GEOMETRY;
        };
    }

    private static String version(Role role) {
        return switch (role) {
            case CATALOG -> ModelIndexCache.GLOBAL_SCHEMA;
            case REMOTE -> GlobalCache.FORMAT;
            case BAKE -> GlobalCache.GEOMETRY_VERSION;
        };
    }

    private static byte[] payload(Role role, int generation) {
        byte[] bytes = new byte[SIZE];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i + role.ordinal() * 7 + generation);
        return bytes;
    }

    private static GlobalCache open(ObservedDirectory root, long seconds) throws IOException {
        return new GlobalCache(root, Clock.fixed(Instant.ofEpochSecond(seconds), ZoneOffset.UTC));
    }

    private static void awaitPeer(Process peer, Path signal) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (peer.isAlive() && Files.notExists(signal) && System.nanoTime() < deadline) Thread.sleep(25);
        check(peer.isAlive() && Files.exists(signal), "live peer reached " + signal.getFileName());
    }

    // player_data.cc:490-523. Two independent database connections append disjoint fields on the same row.
    private static Map<String, Double> fields(String prefix) {
        Map<String, Double> fields = new LinkedHashMap<>();
        for (int i = 0; i < 16; i++) fields.put(prefix + i, (double) i);
        return fields;
    }

    private static void patch(PlayerPreferences store, String prefix) {
        fields(prefix).forEach((key, value) -> store.patchRoaming(PLAYER, MODEL, Map.of(key, value)).join());
    }

    // StorageWriteBuffer.java:501-528. Keep the FIFO blocked until JVM shutdown actually begins.
    // Holding the monitor until the callback is attached makes it run on the patch worker.
    private static void pendingPreferences(Path base) throws IOException {
        PlayerPreferences.configureGlobalRoot(DirectoryAccess.ensureDirectory(base.resolve("exit-data")));
        var store = PlayerPreferences.get();
        var shutdown = new CompletableFuture<Void>();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> shutdown.complete(null)));
        synchronized (store) {
            store.patchRoaming(PLAYER, MODEL, Map.of("first", 1.0)).thenRun(shutdown::join);
            store.writeFavourite(PLAYER, MODEL, true);
            var pending = store.patchRoaming(PLAYER, MODEL, Map.of("second", 2.0));
            check(pending == store.patchRoaming(PLAYER, MODEL, Map.of("last", 3.0)) && !pending.isDone(),
                "process exit with accepted, coalesced writes pending");
        }
        // Return normally, without waiting for any writes or explicitly closing the process owner.
    }

    private static void preferenceShutdown(Path base) throws Exception {
        await(start(base, "preferences-exit"), 60);
        Path data = base.resolve("exit-data");
        var store = new PlayerPreferences(data);
        try {
            var expected = Map.of("first", 1.0, "second", 2.0, "last", 3.0);
            check(store.readFavourite(PLAYER, MODEL).join()
                && expected.equals(store.readRoaming(PLAYER, MODEL, expected.keySet()).join()),
                "reopen after JVM exit retains queued favourite and both roaming patches");
            CompletableFuture<Boolean> refused;
            synchronized (store) {
                refused = store.patchRoaming(PLAYER, MODEL, Map.of("worker", 4.0)).thenApply(unused -> {
                    try {
                        store.close();
                        return false;
                    } catch (IllegalStateException expectedFailure) {
                        return true;
                    }
                });
            }
            check(refused.get(5, TimeUnit.SECONDS), "worker cannot wait for itself during close");
            var last = concurrentClose(store);
            check(last.isDone() && !last.isCompletedExceptionally()
                && store.writeFavourite(PLAYER, MODEL, false).isCompletedExceptionally()
                && store.patchRoaming(PLAYER, MODEL, Map.of("explicit", 6.0)).isCompletedExceptionally(),
                "close drains accepted writes and seals regular and patch submissions");
        } finally {
            store.close();
        }
        try (var reopened = new PlayerPreferences(data)) {
            var expected = Map.of("worker", 4.0, "explicit", 5.0);
            check(reopened.readFavourite(PLAYER, MODEL).join()
                && expected.equals(reopened.readRoaming(PLAYER, MODEL, expected.keySet()).join()),
                "repeated close preserves the last accepted write");
        }
    }

    // DatabaseWork.java:171-215. Both callers wait outside the owner monitor, even when interrupted.
    // Keep the worker in a completion callback until the close attempts have a pending patch to drain.
    private static CompletableFuture<Void> concurrentClose(PlayerPreferences store) throws Exception {
        var release = new CompletableFuture<Void>();
        var started = new CountDownLatch(2);
        var closers = new ArrayList<FutureTask<Boolean>>();
        CompletableFuture<Void> last;
        try {
            synchronized (store) {
                store.patchRoaming(PLAYER, MODEL, Map.of("worker", 4.0)).thenRun(release::join);
                // A read ends the coalescing window so the final patch has its own pending result.
                store.readFavourite(PLAYER, MODEL);
                last = store.patchRoaming(PLAYER, MODEL, Map.of("explicit", 5.0));
            }
            for (boolean interrupted : List.of(false, true)) {
                var close = new FutureTask<>(() -> {
                    if (interrupted) Thread.currentThread().interrupt();
                    started.countDown();
                    store.close();
                    return last.isDone() && Thread.currentThread().isInterrupted() == interrupted;
                });
                closers.add(close);
                var thread = new Thread(close, "YSMU test preference close");
                thread.setDaemon(true);
                thread.start();
            }
            check(started.await(5, TimeUnit.SECONDS), "both external preference closers started");
            for (var close : closers) {
                try {
                    close.get(100, TimeUnit.MILLISECONDS);
                    throw new AssertionError("Close returned before the blocked write was delivered");
                } catch (TimeoutException blocked) {
                    check(!last.isDone(), "close waits for the blocked preference FIFO");
                }
            }
        } finally {
            release.complete(null);
        }
        for (var close : closers) {
            check(close.get(5, TimeUnit.SECONDS), "concurrent close drains the FIFO and preserves interrupt status");
        }
        return last;
    }

    // CacheRootCoordinator.java:89-120. A competing opener waits for admission but is still cancellable.
    private static void interruptedAdmission(ObservedDirectory root) throws Exception {
        try (var owner = new NativeCacheCoordinator(root)) {
            check(owner.beginCleanup(), "isolated coordinator holds exclusive window");
            var started = new CountDownLatch(1);
            var waiting = new FutureTask<>(() -> {
                started.countDown();
                try (var peer = new NativeCacheCoordinator(root)) {
                    return false;
                } catch (InterruptedIOException cancelled) {
                    return Thread.currentThread().isInterrupted();
                }
            });
            var thread = new Thread(waiting, "YSMU test cache admission");
            thread.setDaemon(true);
            thread.start();
            try {
                check(started.await(5, TimeUnit.SECONDS), "admission contender started");
                waiting.get(100, TimeUnit.MILLISECONDS);
                throw new AssertionError("Peer entered during cleanup");
            } catch (TimeoutException blocked) {
                thread.interrupt();
                check(waiting.get(5, TimeUnit.SECONDS), "registration contention honours thread cancellation");
            } finally {
                thread.interrupt();
                owner.endCleanup();
            }
            check(owner.beginCleanup(), "cancelled peer released admission");
            owner.endCleanup();
        }
    }

    private static void share(Path base, ObservedDirectory root) throws Exception {
        Path preferences = Files.createDirectory(base.resolve("data"));
        Path working = Files.createDirectory(Path.of("working"));
        try (var owner = open(root, NOW); var store = new PlayerPreferences(preferences)) {
            try (var api = new NativePlayerData(preferences, true)) {
                check(api.tryPatch(PLAYER.toString(), MODEL, new byte[] { 1, 0 }, 0), "current ABI atomic patch");
            }
            store.writeFavourite(PLAYER, MODEL, true).join();
            store.patchRoaming(PLAYER, MODEL, Map.of("first", 1.0)).join();
            for (Role role : Role.values()) {
                String scope = scope(role), version = version(role);
                var source = Files.write(Path.of(role.name()), payload(role, 1));
                owner.install(role, scope, KEY, version, source);
                check(owner.readBytes(role, scope, KEY, version, SIZE - 1) == null, role + " bounded read");
                check(owner.readBytes(role, scope, KEY, "different", SIZE) == null
                    && owner.readBytes(role, "different", KEY, version, SIZE) == null
                    && owner.readBytes(role, scope, REMOVED, version, SIZE) == null, role + " identity isolation");
                Path target = working.resolve(role.name());
                check(owner.materialize(role, scope, KEY, version, target, SIZE)
                    && Files.mismatch(source, target) == -1, role + " complete working copy");
                Files.writeString(target, "newer");
                check(!owner.materialize(role, scope, KEY, version, target, SIZE)
                    && Files.readString(target).equals("newer"), role + " preserves existing target");
            }
            Path file = Path.of(Role.CATALOG.name());
            owner.install(Role.CATALOG, SCOPE, REMOVED, ModelIndexCache.GLOBAL_SCHEMA, file);
            owner.install(Role.CATALOG, UNOBSERVED, REMOVED, ModelIndexCache.GLOBAL_SCHEMA, file);
            owner.install(Role.CATALOG, UNOBSERVED, KEY, "old", file);
            owner.install(Role.CATALOG, "sources", UNOBSERVED, "old", file);
            owner.install(Role.BAKE, GlobalCache.GEOMETRY, KEY, "old", file);
            owner.install(Role.BAKE, GlobalCache.ANIMATION, KEY, "old", file);
            owner.install(Role.BAKE, GlobalCache.GEOMETRY, REMOVED, "old", file);
            owner.install(Role.BAKE, GlobalCache.ANIMATION, KEY, GlobalCache.ANIMATION_VERSION, file);
            check(oldBake(owner), "parallel bake versions");
            Process peer = start(base, "peer");
            try (AutoCloseable exit = () -> await(peer, 60); var release = peer.getOutputStream()) {
                awaitPeer(peer, base.resolve("reader-open"));
                release.write(1);
                release.flush();
                patch(store, "owner");
                awaitPeer(peer, base.resolve("ready"));
                for (Role role : Role.values()) {
                    check(Arrays.equals(owner.readBytes(role, scope(role), KEY, version(role), SIZE), payload(role, 2)),
                        role + " sees peer replacement without reopening");
                }
                var expected = fields("owner");
                expected.putAll(fields("peer"));
                expected.put("first", 1.0);
                check(store.readRoaming(PLAYER, MODEL, expected.keySet()).join().equals(expected),
                    "concurrent cross-process preference patches preserve every field");
                usage(root);
                check(owner.maintenance().attempt(true, GlobalCacheCheck::unexpected).status() == Status.PEER_PRESENT,
                    "live JVM blocks cleanup");
                release.write(1);
            }
        }
        for (Role role : Role.values()) {
            String name = role.name().toLowerCase(Locale.ROOT) + "-c1.sqlite";
            try (var in = Files.newInputStream(root.label().resolve("ysmu").resolve(name))) {
                var header = in.readNBytes(20);
                int format = role == Role.BAKE ? 1 : 2;
                check(header.length == 20 && new String(header, 0, 16, StandardCharsets.US_ASCII)
                    .equals("SQLite format 3\0") && header[18] == format && header[19] == format,
                    name + (format == 1 ? " rollback journal" : " WAL"));
            }
        }
    }

    private static void peer(Path base, ObservedDirectory root) throws IOException {
        GlobalCache.initialize(root);
        check(GlobalCache.enabled(), "peer acquired same root");
        try (var store = new PlayerPreferences(base.resolve("data"))) {
            check(store.readFavourite(PLAYER, MODEL).join(), "peer reads favourite");
            Files.createFile(base.resolve("reader-open"));
            check(System.in.read() == 1, "both preference connections ready");
            patch(store, "peer");
        }
        for (Role role : Role.values()) {
            check(Arrays.equals(GlobalCache.read(role, scope(role), KEY, version(role), SIZE), payload(role, 1)),
                role + " peer reads first generation");
            check(GlobalCache.publishBytes(role, scope(role), KEY, version(role), payload(role, 2)),
                role + " peer publishes second generation");
        }
        var storage = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
        try (var index = new NativeCacheIndex(storage, Role.REMOTE)) {
            check(index.readUsage(SCOPE) == -1, "unknown remote usage");
            index.maxUsage(Map.of(SCOPE, NOW, UNOBSERVED, NOW));
        }
        Files.createFile(base.resolve("ready"));
        check(System.in.read() == 1, "peer registration held until released");
    }

    // NativeCacheRemote.java:146-163. One monotonic, atomic batch even when another process writes first.
    private static void usage(ObservedDirectory root) throws IOException {
        var storage = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
        try (var index = new NativeCacheIndex(storage, Role.REMOTE)) {
            index.maxUsage(Map.of(SCOPE, NOW - 1, UNOBSERVED, NOW + 1));
            check(index.readUsage(SCOPE) == NOW && index.readUsage(UNOBSERVED) == NOW + 1,
                "remote usage merges peer timestamps by maximum");
            var invalid = new LinkedHashMap<String, Long>();
            invalid.put(SCOPE, NOW + 2);
            invalid.put(UNOBSERVED, -1L);
            try {
                index.maxUsage(invalid);
                throw new AssertionError("Invalid usage batch accepted");
            } catch (IOException | IllegalArgumentException expected) {
                check(index.readUsage(SCOPE) == NOW, "failed usage batch rolls back first row");
            }
        }
    }

    private static int unexpected() {
        throw new AssertionError("Ineligible maintenance performed cleanup");
    }

    private static boolean oldBake(GlobalCache cache) throws IOException {
        return cache.readBytes(Role.BAKE, GlobalCache.GEOMETRY, KEY, "old", SIZE) != null
            && cache.readBytes(Role.BAKE, GlobalCache.ANIMATION, KEY, "old", SIZE) != null;
    }

    // CacheMaintenance.java:49-111 and CachePruner.java:111-196. Each open captures a fresh startup revision.
    private static void maintenance(ObservedDirectory root) throws IOException {
        Path unknown = Files.writeString(root.label().resolve("ysmu/converted").resolve("c".repeat(32)), "unowned");
        try (var owner = open(root, NOW)) {
            var storage = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
            Path replaced;
            try (var catalog = new NativeCacheIndex(storage, Role.CATALOG)) {
                var previous = Location.parse(catalog.retired().lines().findFirst().orElseThrow());
                replaced = storage.label().resolve("converted").resolve(previous.instance());
                Files.write(replaced, payload(Role.CATALOG, 4));
            }
            var result = owner.maintenance().attempt(true, all -> {
                check(!all, "ordinary maintenance");
                return owner.reclaim(SCOPE, Set.of(KEY), all);
            });
            check(result.status() == Status.RECORDED && result.removed() > 0, "exclusive after peer shutdown");
            check(Arrays.equals(Files.readAllBytes(replaced), payload(Role.CATALOG, 4)),
                "replaced file no longer belongs to the retired publication");
            check(owner.readBytes(Role.CATALOG, SCOPE, REMOVED, ModelIndexCache.GLOBAL_SCHEMA, SIZE) == null
                && owner.readBytes(Role.CATALOG, UNOBSERVED, REMOVED, ModelIndexCache.GLOBAL_SCHEMA, SIZE) != null,
                "prune only the fully observed scope");
            check(oldBake(owner) && owner.readBytes(Role.CATALOG, UNOBSERVED, KEY, "old", SIZE) != null
                && Files.readString(unknown).equals("unowned"), "retain other schemas and unknowns");
            check(owner.maintenance().attempt(true, GlobalCacheCheck::unexpected).status() == Status.ALREADY_ATTEMPTED,
                "only one attempt per startup");
        }
        try (var owner = open(root, NOW + 72 * 3600 - 1)) {
            check(owner.maintenance().attempt(true, GlobalCacheCheck::unexpected).status() == Status.NOT_DUE,
                "SQLite interval before 72 hours");
        }
        try (var owner = open(root, NOW + 72 * 3600)) {
            check(owner.maintenance().attempt(true, () -> 0).status() == Status.RECORDED, "due exactly 72 hours later");
        }
        try (var owner = open(root, NOW)) {
            owner.maintenance().reset(true).join();
            owner.maintenance().reset(false).join();
            check(owner.maintenance().attempt(true, GlobalCacheCheck::unexpected).status()
                == Status.RESET_AFTER_STARTUP, "reset during discovery waits for next startup");
        }
        try (var owner = open(root, NOW)) {
            check(owner.maintenance().attempt(false, GlobalCacheCheck::unexpected).status()
                == Status.INCOMPLETE_OBSERVATION, "incomplete startup leaves reset pending");
        }
        try (var owner = open(root, NOW)) {
            var failure = new IOException("Injected cache I/O failure");
            try {
                owner.maintenance().attempt(true, all -> {
                    check(all, "ordinary reset cannot clear pending all");
                    throw failure;
                });
                throw new AssertionError("Failed cleanup recorded as successful");
            } catch (IOException expected) {
                check(expected == failure, "propagate I/O failure and release cleanup window");
            }
        }
        try (var owner = open(root, NOW)) {
            try {
                owner.maintenance().attempt(true, all -> {
                    check(all, "failed cleanup keeps pending all");
                    Thread.currentThread().interrupt();
                    return 0;
                });
                throw new AssertionError("Interrupted cleanup recorded as successful");
            } catch (InterruptedIOException expected) {
                check(Thread.interrupted() && owner.maintenance().active(),
                    "interrupted cleanup restores shared registration and preserves interrupt");
            }
            check(oldBake(owner), "same consumer can still read after cancelled cleanup");
        }
        try (var owner = open(root, NOW)) {
            var result = owner.maintenance().attempt(true, all -> {
                check(all, "cancelled cleanup keeps pending all");
                owner.maintenance().reset(false).join();
                return 0;
            });
            check(result.status() == Status.COMPLETION_SUPERSEDED, "late reset wins over in-flight completion");
        }
        try (var owner = open(root, NOW)) {
            check(owner.readBytes(Role.BAKE, GlobalCache.GEOMETRY, REMOVED, "old", SIZE) != null,
                "read an obsolete bake before a full prune");
            var result = owner.maintenance().attempt(true, all -> {
                check(all, "superseded cleanup retains pending all");
                return owner.reclaim(SCOPE, Set.of(KEY), all);
            });
            check(result.status() == Status.RECORDED, "accepted global all completed");
            check(owner.readBytes(Role.CATALOG, UNOBSERVED, KEY, "old", SIZE) == null
                && owner.readBytes(Role.CATALOG, UNOBSERVED, REMOVED, ModelIndexCache.GLOBAL_SCHEMA, SIZE) != null
                && owner.readBytes(Role.CATALOG, "sources", UNOBSERVED, "old", SIZE) != null,
                "global all retires obsolete converted objects but keeps source snapshots");
            check(owner.readBytes(Role.BAKE, GlobalCache.GEOMETRY, KEY, "old", SIZE) == null
                && owner.readBytes(Role.BAKE, GlobalCache.ANIMATION, KEY, "old", SIZE) == null,
                "global all retires both obsolete bake types");
            check(owner.readBytes(Role.BAKE, GlobalCache.GEOMETRY, REMOVED, "old", SIZE) != null,
                "global all spares an obsolete bake already read by this process");
            check(owner.readBytes(Role.BAKE, GlobalCache.ANIMATION, KEY, GlobalCache.ANIMATION_VERSION, SIZE) != null,
                "current animation input retained");
            for (Role role : Role.values()) {
                check(Arrays.equals(owner.readBytes(role, scope(role), KEY, version(role), SIZE), payload(role, 2)),
                    role + " current replacement survives cleanup");
            }
            owner.maintenance().reset(false).join();
        }
        try (var owner = open(root, NOW)) {
            var result = owner.maintenance().attempt(true, all -> {
                check(!all, "recorded completion consumes pending all");
                return 0;
            });
            check(result.status() == Status.RECORDED, "fresh ordinary reset completes");
            owner.maintenance().reset(true).join();
        }
        try (var owner = open(root, NOW)) {
            pruneReferences(owner);
            check(owner.readBytes(Role.BAKE, GlobalCache.GEOMETRY, REMOVED, "old", SIZE) == null,
                "the next full prune reclaims a previously retained obsolete bake");
        }
    }

    // CacheMaintenance.java:49-51,105-112. Insert a peer command after opening the catalog but
    // before startup finishes. The constructor must not include that command in the initial snapshot.
    private static void resetWhileOpening(Path base) throws IOException {
        var root = DirectoryAccess.ensureDirectory(base.resolve("startup-revision"));
        try (var peer = open(root, NOW)) {
            var storage = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
            try (var commands = new NativeCacheIndex(storage, Role.CATALOG);
                var trace = ResourceTraceCheck.whenBakeOpens(() -> {
                    try {
                        commands.maintenance(-1, -1, true);
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                });
                var started = open(root, NOW)) {
                check(commands.maintenance(-2, -1, false).equals("1:-1:1"), "peer reset between index opens");
                check(started.maintenance().attempt(true, GlobalCacheCheck::unexpected).status()
                    == Status.RESET_AFTER_STARTUP, "this startup cannot consume a concurrent reset");
            }
        }
        try (var next = open(root, NOW)) {
            check(next.maintenance().attempt(true, all -> {
                check(all, "next startup sees the pending all request");
                return 0;
            }).status() == Status.RECORDED, "next startup may complete the reset");
        }
    }

    // CachePrunerTest.java:134-147. Even a full prune needs its remote authority before touching
    // either pool. A subsequent real download can re-establish that database for the next startup.
    private static void missingAuthority(Path base, Path source) throws IOException {
        var root = DirectoryAccess.ensureDirectory(base.resolve("missing-remote"));
        var remote = root.label().resolve("ysmu/remote-c1.sqlite");
        try (var owner = open(root, NOW)) {
            owner.install(Role.CATALOG, SCOPE, KEY, "old", source);
            owner.install(Role.BAKE, GlobalCache.GEOMETRY, KEY, "old", source);
            owner.maintenance().reset(true).join();
        }
        Files.delete(remote);
        try (var owner = open(root, NOW)) {
            check(Files.notExists(remote), "an existing bake prevents initialization of lost coverage");
            try {
                owner.maintenance().attempt(true, all -> {
                    check(all, "pending cross-version cleanup reached observation");
                    return owner.reclaim(SCOPE, Set.of(), all);
                });
                throw new AssertionError("Cleanup ignored a missing remote index");
            } catch (IOException expected) {
                check(Files.notExists(remote), "cleanup never manufactures its own authority");
            }
            check(owner.readBytes(Role.CATALOG, SCOPE, KEY, "old", SIZE) != null
                && owner.readBytes(Role.BAKE, GlobalCache.GEOMETRY, KEY, "old", SIZE) != null,
                "failed observation leaves converted and bake files intact");
            owner.install(Role.REMOTE, GlobalCache.REMOTE_MODEL, KEY, GlobalCache.FORMAT, source);
            check(Files.isRegularFile(remote), "a real download can open the missing remote index");
        }
        try (var owner = open(root, NOW)) {
            var result = owner.maintenance().attempt(true, all -> {
                check(all, "failed observation preserves the reset");
                return owner.reclaim(SCOPE, Set.of(), all);
            });
            check(result.status() == Status.RECORDED && result.removed() == 2,
                "only a complete observation can clear both obsolete objects");
        }
    }

    private record BakedGeometry(String key, String container) {

        void install(GlobalCache owner, Path source) throws IOException {
            owner.install(Role.BAKE, GlobalCache.GEOMETRY, key, GlobalCache.GEOMETRY_VERSION, source, container);
        }

        boolean present(GlobalCache owner) throws IOException {
            return owner.readBytes(Role.BAKE, GlobalCache.GEOMETRY, key, GlobalCache.GEOMETRY_VERSION, SIZE) != null;
        }
    }

    private static void pruneReferences(GlobalCache owner) throws IOException {
        pruneReferences(owner, SCOPE, Set.of(KEY));
    }

    private static void pruneReferences(GlobalCache owner, String scope, Set<String> names) throws IOException {
        var result = owner.maintenance().attempt(true, all -> owner.reclaim(scope, names, all));
        check(result.status() == Status.RECORDED, "reference maintenance completed");
    }

    private static void setCoverage(ObservedDirectory storage, boolean local, boolean downloaded) throws IOException {
        try (var registration = new NativeCacheCoordinator(storage)) {
            check(registration.beginCleanup(), "exclusive window for persisted coverage fixture");
            try (var catalog = new NativeCacheIndex(storage, Role.CATALOG);
                var remote = new NativeCacheIndex(storage, Role.REMOTE)) {
                catalog.setReferencesComplete(local);
                remote.setReferencesComplete(downloaded);
            } finally {
                registration.endCleanup();
            }
        }
    }

    // CachePruner.java:64-79,111-196,232-246. A current bake can be discarded only when both authorities
    // know it is unreferenced. A live process can also retain the exact object it published or read.
    private static void bakeReferences(Path base) throws IOException {
        var root = DirectoryAccess.ensureDirectory(base.resolve("bake-references"));
        Path source = Files.writeString(base.resolve("bake-payload"), "reference fixture");
        missingAuthority(base, source);
        var local = new BakedGeometry("1".repeat(64), "l:" + KEY);
        var lost = new BakedGeometry("2".repeat(64), "l:" + REMOVED);
        var unseen = new BakedGeometry("3".repeat(64), "l:" + "c".repeat(32));
        var remote = new BakedGeometry("4".repeat(64), "o:1:2");
        var orphan = new BakedGeometry("5".repeat(64), "o:3:4");
        var read = new BakedGeometry("6".repeat(64), "o:5:6");
        var published = new BakedGeometry("7".repeat(64), "o:7:8");
        var unreferenced = new ArrayList<BakedGeometry>();
        for (int i = 1; i <= NativeCacheIndex.MAXIMUM_ROWS + 1; i++) {
            String key = String.format(Locale.ROOT, "%064x", i);
            unreferenced.add(new BakedGeometry(key, "o:f:" + Integer.toHexString(i)));
        }
        // CachePruner.java:102-106 and cache_catalog.cc:476-483. Establish the other scope's coverage
        // before relying on negative answers in the current scope.
        try (var owner = open(root, NOW - CacheMaintenance.INTERVAL)) {
            owner.install(Role.CATALOG, UNOBSERVED, "c".repeat(32), ModelIndexCache.GLOBAL_SCHEMA, source,
                unseen.container());
            pruneReferences(owner, UNOBSERVED, Set.of("c".repeat(32)));
            owner.install(Role.CATALOG, SCOPE, KEY, ModelIndexCache.GLOBAL_SCHEMA, source, local.container());
            owner.install(Role.CATALOG, SCOPE, REMOVED, ModelIndexCache.GLOBAL_SCHEMA, source, lost.container());
            owner.install(Role.REMOTE, GlobalCache.REMOTE_MODEL, String.format(Locale.ROOT, "%016x%016x", 1, 2),
                GlobalCache.FORMAT, source, remote.container());
            for (var entry : List.of(local, lost, unseen, remote, orphan, read)) entry.install(owner, source);
            for (var entry : unreferenced) entry.install(owner, source);
        }
        try (var owner = open(root, NOW)) {
            var storage = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
            Path orphanFile;
            try (var index = new NativeCacheIndex(storage, Role.BAKE)) {
                var location = index.lookup(GlobalCache.GEOMETRY, orphan.key(), GlobalCache.GEOMETRY_VERSION);
                orphanFile = storage.label().resolve("bake").resolve(location.instance());
            }
            check(read.present(owner), "read current bake before cleanup");
            published.install(owner, source);
            pruneReferences(owner);
            check(local.present(owner) && remote.present(owner) && unseen.present(owner),
                "converted, remote and unobserved scopes each protect their own bake");
            check(!orphan.present(owner) && Files.notExists(orphanFile), "new root reclaims unreferenced bake");
            int survivors = 0;
            for (var entry : unreferenced) if (entry.present(owner)) survivors++;
            check(survivors == 0, "reference lookup, revocation and cleanup extend beyond a full page");
            check(read.present(owner) && published.present(owner), "reader and publisher retain exact objects");
            check(owner.readBytes(Role.CATALOG, SCOPE, REMOVED, ModelIndexCache.GLOBAL_SCHEMA, SIZE) == null,
                "fully observed scope retires its missing conversion");
            // ConvertedSourceIndexStore.java:155-193. finishScan drops source facts before bake reclamation.
            check(!lost.present(owner), "last source removed in this scan releases its bake immediately");
        }
        try (var owner = open(root, NOW + CacheMaintenance.INTERVAL)) {
            pruneReferences(owner);
            check(!read.present(owner) && !published.present(owner), "process retention expires on restart");
            check(local.present(owner) && remote.present(owner) && unseen.present(owner),
                "other references survive repeated startups");
        }

        var unknown = DirectoryAccess.ensureDirectory(base.resolve("bake-existing"));
        var storage = DirectoryAccess.ensureDirectory(unknown.label().resolve("ysmu"));
        try (var existing = new NativeCacheIndex(storage, Role.BAKE)) {
            check(existing.retired().isEmpty(), "empty bake database already exists before first registration");
        }
        try (var owner = open(unknown, NOW)) {
            orphan.install(owner, source);
            // Both authorities exist, but neither can prove the history of the pre-existing bake.
            owner.install(Role.REMOTE, GlobalCache.REMOTE_MODEL, KEY, GlobalCache.FORMAT, source);
        }
        try (var owner = open(unknown, NOW)) {
            pruneReferences(owner, SCOPE, Set.of());
            check(orphan.present(owner), "existing empty bake index cannot prove complete references");
        }
        long later = NOW;
        for (var authority : List.of(Role.CATALOG, Role.REMOTE)) {
            later += CacheMaintenance.INTERVAL;
            setCoverage(storage, authority == Role.CATALOG, authority == Role.REMOTE);
            try (var owner = open(unknown, later)) {
                pruneReferences(owner, SCOPE, Set.of());
                check(orphan.present(owner), authority + " alone cannot establish unreferenced status");
            }
        }
        setCoverage(storage, true, true);
        try (var owner = open(unknown, later + CacheMaintenance.INTERVAL)) {
            pruneReferences(owner, SCOPE, Set.of());
            check(!orphan.present(owner), "both persisted reference proofs permit cleanup");
        }
        convertedSourceReferences(base, source);
        interruptedSourceCleanup(base, source);
        replacedBakeReferences(base, source);
    }

    // CachePrunerTest.java:34-63, cache_queries.cc:134-145,244-265. The source remains authoritative
    // after conversion revocation. Only reconciliation of that source's own scope can remove it.
    private static void convertedSourceReferences(Path base, Path source) throws IOException {
        var root = DirectoryAccess.ensureDirectory(base.resolve("bake-source-references"));
        var missing = new BakedGeometry("1".repeat(64), "l:" + KEY);
        var obsolete = new BakedGeometry("2".repeat(64), "l:" + REMOVED);
        var orphan = new BakedGeometry("3".repeat(64), "o:3:4");
        var containers = List.of(missing.container(), obsolete.container());
        try (var owner = open(root, NOW)) {
            owner.install(Role.CATALOG, UNOBSERVED, KEY, ModelIndexCache.GLOBAL_SCHEMA, source, missing.container());
            owner.install(Role.CATALOG, UNOBSERVED, REMOVED, "old", source, obsolete.container());
            for (var entry : List.of(missing, obsolete, orphan)) entry.install(owner, source);
        }
        var storage = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
        long later = NOW;
        try (var owner = open(root, later); var catalog = new NativeCacheIndex(storage, Role.CATALOG)) {
            pruneReferences(owner, SCOPE, Set.of());
            check(catalog.referencesMany(List.of(orphan.container())).equals(List.of(ReferenceState.UNKNOWN))
                && orphan.present(owner), "a newly published scope without a complete scan makes misses unknown");
        }
        later += CacheMaintenance.INTERVAL;
        try (var owner = open(root, later)) {
            pruneReferences(owner, UNOBSERVED, Set.of(KEY, REMOVED));
            check(!orphan.present(owner) && missing.present(owner) && obsolete.present(owner),
                "observing the last incomplete scope permits only confirmed unreferenced bakes to expire");
            owner.maintenance().reset(true).join();
        }
        later += CacheMaintenance.INTERVAL;
        try (var owner = open(root, later); var catalog = new NativeCacheIndex(storage, Role.CATALOG)) {
            var original = catalog.lookup(UNOBSERVED, KEY, ModelIndexCache.GLOBAL_SCHEMA);
            var old = catalog.lookup(UNOBSERVED, REMOVED, "old");
            Path pool = storage.label().resolve("converted");
            Files.delete(pool.resolve(original.instance()));
            check(owner.readBytes(Role.CATALOG, UNOBSERVED, KEY, ModelIndexCache.GLOBAL_SCHEMA, SIZE) == null
                && catalog.lookup(UNOBSERVED, KEY, ModelIndexCache.GLOBAL_SCHEMA) == null,
                "a missing converted file retires its exact location");
            pruneReferences(owner, SCOPE, Set.of());
            check(catalog.lookup(UNOBSERVED, REMOVED, "old") == null && Files.notExists(pool.resolve(old.instance())),
                "full maintenance retires obsolete converted files in other scopes");
            check(catalog.referencesMany(containers)
                .equals(List.of(ReferenceState.REFERENCED, ReferenceState.REFERENCED))
                && missing.present(owner) && obsolete.present(owner),
                "retiring a missing or obsolete file preserves its unobserved source and current bake");
        }
        later += CacheMaintenance.INTERVAL;
        try (var owner = open(root, later)) {
            pruneReferences(owner, SCOPE, Set.of());
            check(missing.present(owner) && obsolete.present(owner),
                "source references survive a restart and cleanup after their converted files have been forgotten");
        }
        later += CacheMaintenance.INTERVAL;
        try (var owner = open(root, later); var catalog = new NativeCacheIndex(storage, Role.CATALOG)) {
            pruneReferences(owner, UNOBSERVED, Set.of());
            check(catalog.referencesMany(containers)
                .equals(List.of(ReferenceState.UNREFERENCED, ReferenceState.UNREFERENCED))
                && !missing.present(owner) && !obsolete.present(owner),
                "complete observation of the original scope drops deleted sources and both bakes in one pass");
        }
    }

    // ReloadableModelCatalog.java:485-511. An ordinary reload after an interrupted cleanup must
    // reattach every verified source before a later owner in a different scope can prune bakes.
    private static void interruptedSourceCleanup(Path base, Path source) throws IOException {
        var root = DirectoryAccess.ensureDirectory(base.resolve("bake-interrupted"));
        var restored = new BakedGeometry("1".repeat(64), "l:" + KEY);
        var removed = new BakedGeometry("2".repeat(64), "l:" + REMOVED);
        String version = ModelIndexCache.GLOBAL_SCHEMA;
        try (var owner = open(root, NOW)) {
            owner.install(Role.CATALOG, UNOBSERVED, KEY, version, source, restored.container());
            owner.install(Role.CATALOG, UNOBSERVED, REMOVED, version, source, removed.container());
            owner.install(Role.CATALOG, "sources", UNOBSERVED, version, source);
            restored.install(owner, source);
            removed.install(owner, source);
        }
        var storage = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
        try (var owner = open(root, NOW); var catalog = new NativeCacheIndex(storage, Role.CATALOG)) {
            var failure = new IOException("injected cleanup interruption");
            try {
                owner.maintenance().attempt(true, all -> {
                    catalog.finishScan(UNOBSERVED, "");
                    throw failure;
                });
                throw new AssertionError("expected interrupted cleanup");
            } catch (IOException expected) {
                if (expected != failure) throw expected;
            }
            var snapshot = catalog.lookup("sources", UNOBSERVED, version);
            var conversion = catalog.lookup(UNOBSERVED, KEY, version);
            var observations = Map.of(KEY, new Conversion(conversion.instance(), conversion, restored.container()));
            check(catalog.publishSnapshot(UNOBSERVED, version, snapshot.instance(), snapshot, observations)
                && owner.maintenance().attempt(true, GlobalCacheCheck::unexpected).status() == Status.ALREADY_ATTEMPTED,
                "ordinary reload repairs references without a second maintenance attempt");
        }
        try (var owner = open(root, NOW + CacheMaintenance.INTERVAL)) {
            pruneReferences(owner, SCOPE, Set.of());
            check(restored.present(owner) && !removed.present(owner),
                "a later startup in another scope preserves only the reattached bake");
        }
    }

    // bake_index.cc:165-205,209-218 and CachePruner.java:153-162. Replacing an exact key changes
    // reusability. The old production still belongs to the pool and may be retained by an earlier reader.
    private static void replacedBakeReferences(Path base, Path source) throws IOException {
        var root = DirectoryAccess.ensureDirectory(base.resolve("bake-replaced"));
        var entry = new BakedGeometry("1".repeat(64), "o:5:6");
        Path replacement = Files.writeString(base.resolve("bake-replacement"), "peer production");
        try (var writer = open(root, NOW)) {
            entry.install(writer, source);
        }
        var storage = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
        Path pool = storage.label().resolve("bake");
        Path first;
        Path second;
        try (var owner = open(root, NOW); var bake = new NativeCacheIndex(storage, Role.BAKE)) {
            var original = bake.lookup(GlobalCache.GEOMETRY, entry.key(), GlobalCache.GEOMETRY_VERSION);
            first = pool.resolve(original.instance());
            check(entry.present(owner), "reader retains the original bake before a peer replaces it");
            try (var peer = open(root, NOW)) {
                entry.install(peer, replacement);
            }
            var current = bake.lookup(GlobalCache.GEOMETRY, entry.key(), GlobalCache.GEOMETRY_VERSION);
            second = pool.resolve(current.instance());
            check(!first.equals(second) && !bake.retireExact(original)
                && Arrays.equals(owner.readBytes(Role.BAKE, GlobalCache.GEOMETRY, entry.key(),
                    GlobalCache.GEOMETRY_VERSION, SIZE), Files.readAllBytes(replacement)),
                "stale exact retirement cannot affect a newer bake under the same key");
            pruneReferences(owner, SCOPE, Set.of());
            check(Files.mismatch(source, first) == -1 && Files.mismatch(replacement, second) == -1,
                "both exact objects retained by this reader survive cleanup after the peer leaves");
        }
        setCoverage(storage, true, false);
        try (var owner = open(root, NOW + CacheMaintenance.INTERVAL)) {
            pruneReferences(owner, SCOPE, Set.of());
            check(Files.exists(first) && Files.exists(second),
                "incomplete authority preserves superseded bakes as well as current ones after restart");
        }
        setCoverage(storage, true, true);
        try (var owner = open(root, NOW + 2 * CacheMaintenance.INTERVAL)) {
            pruneReferences(owner, SCOPE, Set.of());
            check(Files.notExists(first) && Files.notExists(second) && !entry.present(owner),
                "a later complete scan reclaims both unreferenced productions after reader shutdown");
        }
    }

    private static void corruption(ObservedDirectory root) throws IOException {
        GlobalCache.initialize(root);
        check(GlobalCache.enabled(), "public process cache started");
        var cache = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
        Path source = Files.write(Path.of("source"), payload(Role.CATALOG, 2));
        Path target = Path.of("restored");
        String version = ModelIndexCache.GLOBAL_SCHEMA;
        try (var index = new NativeCacheIndex(cache, Role.CATALOG)) {
            var original = index.lookup(SCOPE, KEY, version);
            check(GlobalCache.verifiedCopy(Role.CATALOG, SCOPE, KEY, version, source),
                "verified local and shared copy");
            Files.write(source, payload(Role.CATALOG, 3));
            check(!GlobalCache.verifiedCopy(Role.CATALOG, SCOPE, KEY, version, source)
                && GlobalCache.contains(Role.CATALOG, SCOPE, KEY, version),
                "different local bytes do not retire good data");
            Path file = cache.label().resolve("converted").resolve(original.instance());
            Files.write(file, payload(Role.CATALOG, 4));
            check(!GlobalCache.restore(Role.CATALOG, SCOPE, KEY, version, target, SIZE) && Files.notExists(target),
                "same-size corruption never becomes a working copy");
            check(!GlobalCache.contains(Role.CATALOG, SCOPE, KEY, version), "corruption is not a cache hit");
            check(GlobalCache.publish(Role.CATALOG, SCOPE, KEY, version, source), "repair corrupt entry");
            var repaired = index.lookup(SCOPE, KEY, version);
            check(!repaired.instance().equals(original.instance()) && !index.retireExact(original)
                && GlobalCache.verifiedCopy(Role.CATALOG, SCOPE, KEY, version, source),
                "stale rejection spares repair");
            Files.delete(cache.label().resolve("converted").resolve(repaired.instance()));
            check(!GlobalCache.contains(Role.CATALOG, SCOPE, KEY, version), "missing object is not a cache hit");
            check(GlobalCache.publish(Role.CATALOG, SCOPE, KEY, version, source)
                && GlobalCache.restore(Role.CATALOG, SCOPE, KEY, version, target, SIZE)
                && Files.mismatch(source, target) == -1, "republication heals missing entry");
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
