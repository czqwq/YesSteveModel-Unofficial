package com.fox.ysmu.nativebridge;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.annotation.Nullable;

import com.fox.ysmu.nativebridge.NativeCacheIndex.Location;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.nativebridge.NativeCacheIndex.UnavailableException;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.DirectoryAccess.ObservedDirectory;
import com.fox.ysmu.ysmu;

/** All mutable startup state stays in this factory; consumers see only a completed layout. */
public final class AssetDirectoryProbe {

    // ProcessAssetPaths.java:6-19 and ModelRuntime.java:23-45. A rebuilt owner must reuse the whole
    // completed selection, including a local-only result. The injected discover() factory stays independent.
    private static GlobalRoots processRoots;

    @Nullable
    public static Path modelsRoot(Path game, Map<String, String> environment) {
        return selectRoots(game, environment).modelsRoot();
    }

    /**
     * Returns the completed global layout after the existing startup probes have passed.
     *
     * <p>
     * Upstream AssetPaths.java:95-107 selects the global model root and the separate global player-preference
     * directory from one accepted root. An older YSMU ABI 3 library may only support single-producer preference
     * updates. Keep the model and cache roots in that case, but leave the preference owner on its instance root.
     */
    public static synchronized GlobalRoots globalRoots(Path game, Map<String, String> environment) {
        if (processRoots == null) processRoots = selectRoots(game, environment);
        return processRoots;
    }

    private static GlobalRoots selectRoots(Path game, Map<String, String> environment) {
        // ModelRuntime.java:65-85. An explicit YSM_HOME bypasses the platform query altogether.
        environment = Map.copyOf(environment);
        var platform = environment.containsKey("YSM_HOME") ? AssetDirectoryPlatform.Kind.UNSUPPORTED
            : AssetDirectoryPlatform.current();
        AssetDirectoryPlatform.MacDirectories mac = null;
        if (platform == AssetDirectoryPlatform.Kind.MACOS) {
            try {
                mac = AssetDirectoryPlatform.queryMacDirectories();
            } catch (RuntimeException | LinkageError unavailable) {
                ysmu.LOG.error("Global model directory query failed", unavailable);
            }
        }
        var result = discover(game, environment, platform, mac);
        for (var diagnostic : result.diagnostics()) {
            ysmu.LOG.error(
                "Global model directory {} failed at {}: {}",
                diagnostic.operation(),
                diagnostic.path(),
                diagnostic.message());
        }
        return result.roots();
    }

    // AssetPaths.java:130-143. Keep the same observations that passed admission for later database access.
    public record GlobalRoots(@Nullable Path dataRoot, @Nullable Path modelsRoot,
        @Nullable ObservedDirectory preferencesGuard, @Nullable ObservedDirectory cacheGuard) {

        @Nullable
        public Path preferencesRoot() {
            return preferencesGuard == null ? null : preferencesGuard.label();
        }

        @Nullable
        public Path cacheRoot() {
            return cacheGuard == null ? null : cacheGuard.label();
        }
    }

    record Result(GlobalRoots roots, List<Diagnostic> diagnostics) {

        @Nullable
        Path modelsRoot() {
            return roots.modelsRoot();
        }
    }

    record Diagnostic(String operation, Path path, String message) {}

    private AssetDirectoryProbe() {}

    private enum Operation {
        SELECT,
        LOCATION,
        CREATE,
        LIST,
        WRITE,
        READ,
        DELETE,
        ATOMIC_REPLACE,
        LOCK,
        IDENTITY
    }

    static Result discover(Path game, Map<String, String> environment, AssetDirectoryPlatform.Kind platform,
        AssetDirectoryPlatform.MacDirectories mac) {
        var diagnostics = new ArrayList<Diagnostic>();
        var gameRoot = game.toAbsolutePath()
            .normalize();
        var candidates = new ArrayList<Candidate>();
        try {
            if (environment.containsKey("YSM_HOME")) {
                var data = absolute(environment.get("YSM_HOME"), "YSM_HOME");
                candidates.add(new Candidate(data, data.resolve("cache")));
            } else {
                switch (platform) {
                    case WINDOWS -> {
                        var data = absolute(environment.get("LOCALAPPDATA"), "LOCALAPPDATA").resolve("ysm");
                        candidates.add(new Candidate(data, data.resolve("cache")));
                    }
                    case LINUX -> {
                        var data = absolute(environment.get("XDG_DATA_HOME"), "XDG_DATA_HOME").resolve("ysm");
                        var cache = absolute(environment.get("XDG_CACHE_HOME"), "XDG_CACHE_HOME").resolve("ysm/cache");
                        candidates.add(new Candidate(data, cache));
                    }
                    case ANDROID -> {
                        try {
                            var data = absolute(environment.get("HOME"), "HOME").resolve("ysm");
                            candidates.add(new Candidate(data, data.resolve("cache")));
                        } catch (IllegalArgumentException invalid) {
                            diagnostics.add(new Diagnostic("SELECT", null, invalid.getMessage()));
                        }
                        var data = gameRoot.resolve("../../ysm")
                            .normalize();
                        if (data.getParent() != null && data.getParent()
                            .getFileName() != null
                            && data.getParent()
                                .getFileName()
                                .toString()
                                .equals(".minecraft")) {
                            candidates.add(new Candidate(data, data.resolve("cache")));
                        } else {
                            // Record this only if the first candidate does not succeed.
                            candidates.add(new Candidate(null, null));
                        }
                    }
                    case MACOS -> {
                        if (mac == null) throw new IllegalArgumentException("macOS directory query unavailable");
                        var data = absolute(mac.applicationSupport(), "Application Support").resolve("ysm");
                        var cache = mac.caches() == null ? data.resolve("cache")
                            : absolute(mac.caches(), "Caches").resolve("ysm/cache");
                        candidates.add(new Candidate(data, cache));
                    }
                    case UNSUPPORTED -> throw new IllegalArgumentException("Unsupported directory platform");
                }
            }
        } catch (RuntimeException error) {
            diagnostics.add(new Diagnostic("SELECT", null, error.getMessage()));
        }
        for (var candidate : candidates) {
            if (candidate.data == null) {
                diagnostics
                    .add(new Diagnostic("SELECT", null, "Android second candidate is not directly below .minecraft"));
                continue;
            }
            try {
                var global = probe(candidate, gameRoot, diagnostics);
                return new Result(global, List.copyOf(diagnostics));
            } catch (ProbeFailure error) {
                diagnostics.add(
                    new Diagnostic(
                        error.operation.name(),
                        error.path,
                        error.getCause()
                            .toString()));
            }
        }
        return new Result(new GlobalRoots(null, null, null, null), List.copyOf(diagnostics));
    }

    private static Path absolute(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " is empty or unset");
        return absolute(Path.of(value), name);
    }

    private static Path absolute(Path value, String name) {
        if (value == null || !value.isAbsolute()) throw new IllegalArgumentException(name + " must be absolute");
        return value.normalize();
    }

    private static GlobalRoots probe(Candidate candidate, Path game, List<Diagnostic> diagnostics) throws ProbeFailure {
        var models = candidate.data.resolve("model");
        var preferences = candidate.data.resolve("data");
        var roots = List.of(candidate.data, models, preferences, candidate.cache);
        var observedRoots = new LinkedHashMap<Path, ObservedDirectory>();
        for (var root : roots) {
            run(Operation.LOCATION, root, () -> {
                var realGame = DirectoryAccess.prospectiveRealPath(game);
                if (root.startsWith(game) || DirectoryAccess.prospectiveRealPath(root)
                    .startsWith(realGame)) {
                    throw new IOException("Global directory is inside the game directory: " + root);
                }
            });
        }
        run(
            Operation.LOCATION,
            preferences,
            () -> checkPreferencesLocation(
                DirectoryAccess.prospectiveRealPath(preferences),
                DirectoryAccess.prospectiveRealPath(candidate.data),
                DirectoryAccess.prospectiveRealPath(models)));
        // AssetDirectoryProbe.java:196-201 and StorageProbe.java:16-30 require two SQLite connections.
        // The 1.7 bridge is optional. When it is already known to be unavailable, reject the same LOCK
        // probe before creating user directories. Optional cache indexes and PATCH have separate probes.
        if (!NativeLoader.moduleUsable("storage")) throw new ProbeFailure(
            Operation.LOCK,
            candidate.cache,
            new IOException("Native SQLite storage unavailable"));
        for (var root : roots) {
            final ObservedDirectory observed;
            try {
                observed = DirectoryAccess.ensureDirectory(root);
            } catch (IOException | RuntimeException error) {
                throw new ProbeFailure(Operation.CREATE, root, error);
            }
            run(Operation.LOCATION, root, () -> {
                if (observed.label()
                    .startsWith(DirectoryAccess.prospectiveRealPath(game))) {
                    throw new IOException("Global directory moved inside the game directory: " + root);
                }
                if (root.equals(preferences)) checkPreferencesLocation(
                    observed.label(),
                    observedRoots.get(candidate.data)
                        .label(),
                    observedRoots.get(models)
                        .label());
            });
            observedRoots.put(root, observed);
            probeDirectory(root, observed, diagnostics);
        }
        var cache = observedRoots.get(candidate.cache);
        var preferenceDirectory = observedRoots.get(preferences);
        probeSharedStorage(cache, diagnostics);
        // On XDG and macOS the preference and cache directories may be on different filesystems. The 1.7
        // storage bridge requires SQLite WAL for preferences even when the cache index is on a separate volume.
        boolean sharePreferences = probeSqlite(preferenceDirectory, false);
        for (var observed : observedRoots.entrySet()) {
            run(
                Operation.IDENTITY,
                observed.getKey(),
                () -> DirectoryAccess.verifyLocation(observed.getKey(), observed.getValue()));
        }
        // AssetDirectoryProbe.java:145-150 and CacheDirectoryGuardTest.java:107-135 retain the configured
        // data label and the observed storage targets. The 1.7 ScanTree reads its root with NOFOLLOW_LINKS,
        // so pass the admitted directory itself when the model folder is a link.
        return new GlobalRoots(
            candidate.data,
            observedRoots.get(models)
                .label(),
            sharePreferences ? preferenceDirectory : null,
            cache);
    }

    private static void checkPreferencesLocation(Path preferences, Path global, Path models) throws IOException {
        if (preferences.equals(global) || preferences.startsWith(models))
            throw new IOException("Preference directory aliases the global root or model sources: " + preferences);
    }

    private static void probeDirectory(Path logical, ObservedDirectory directory, List<Diagnostic> diagnostics)
        throws ProbeFailure {
        run(Operation.LIST, logical, directory::names);
        var file = new OwnedProbe(logical.resolve(".ysm-probe-" + UUID.randomUUID()));
        var bytes = UUID.randomUUID()
            .toString()
            .getBytes(StandardCharsets.UTF_8);
        ProbeFailure failure = null;
        try {
            create(directory, file, bytes);
        } catch (ProbeFailure error) {
            failure = error;
        } finally {
            failure = delete(directory, file, failure, diagnostics);
        }
        if (failure != null) throw failure;
    }

    private static void probeSharedStorage(ObservedDirectory directory, List<Diagnostic> diagnostics)
        throws ProbeFailure {
        var prefix = ".ysm-probe-" + UUID.randomUUID();
        var target = new OwnedProbe(
            directory.label()
                .resolve(prefix + "-target"));
        var staging = new OwnedProbe(
            directory.label()
                .resolve(prefix + "-staging"));
        ProbeFailure failure = null;
        var oldBytes = new byte[] { 1, 2, 3 };
        var newBytes = new byte[] { 4, 5, 6, 7 };
        try {
            create(directory, target, oldBytes);
            create(directory, staging, newBytes);
            run(Operation.ATOMIC_REPLACE, target.path, () -> {
                directory.replace(staging.name(), staging.identity, target.name(), target.identity);
                target.identity = staging.identity;
                staging.identity = null;
            });
            run(Operation.READ, target.path, () -> {
                try (var channel = directory.openOwnedRead(target.name(), target.identity)) {
                    check(channel, newBytes);
                }
            });
            probeSqlite(directory, true);
        } catch (ProbeFailure error) {
            failure = error;
        } finally {
            failure = delete(directory, target, failure, diagnostics);
            failure = delete(directory, staging, failure, diagnostics);
        }
        if (failure != null) throw failure;
    }

    // AssetDirectoryProbe.java:196-201, StorageProbe.java:15-30,67-79. Exercise SQLite with two real
    // connections in a private disposable directory. Never open a business database during path selection.
    private static boolean probeSqlite(ObservedDirectory directory, boolean cache) throws ProbeFailure {
        try {
            directory.verify();
            var probe = Files.createTempDirectory(directory.label(), ".sqlite-probe-");
            var temporary = DirectoryAccess.ensureDirectory(probe);
            if (!probe.equals(temporary.label())) throw new IOException("SQLite probe directory moved");
            try (var cleanup = new SqliteProbeDirectory(temporary);
                var writer = new NativePlayerData(probe, true);
                var reader = new NativePlayerData(probe, true)) {
                var player = new UUID(0, 0).toString();
                // PlayerPreferences.encodeRoaming: an empty v1 snapshot, FILL preserves a pre-existing value.
                byte[] empty = new byte[] { 1, 0 };
                writer.put(player, 0, "default", empty, 0, true);
                if (!Arrays.equals(empty, reader.read(player, 0, "default")))
                    throw new IOException("SQLite probe did not read the committed preference");
                if (!cache) return probeSharedPreferences(writer, reader, player);
                probeIndexes(temporary);
                return true;
            } catch (LinkageError unavailable) {
                throw new IOException("SQLite storage bridge unavailable", unavailable);
            }
        } catch (IOException | RuntimeException error) {
            throw new ProbeFailure(Operation.LOCK, directory.label(), error);
        }
    }

    // PlayerPreferences.java:138-170 and modules/storage/src/player_data.cc:490-523. Shared scopes require
    // transactional PATCH and a recoverable donor. The older ABI 3 read/put fallback only serializes one JVM.
    // Exercise these optional capabilities solely in the disposable preference database, never in the cache.
    private static boolean probeSharedPreferences(NativePlayerData writer, NativePlayerData reader, String player) {
        String donor = "probe/model@1.0.0";
        // PlayerPreferences.encodeRoaming stores a v1 count followed by length-prefixed names and float bits.
        byte[] first = { 1, 1, 1, 'a', 0, 0, 0, 0 };
        byte[] second = { 1, 1, 1, 'b', 0, 0, 0, 0 };
        byte[] merged = { 1, 2, 1, 'a', 0, 0, 0, 0, 1, 'b', 0, 0, 0, 0 };
        try {
            writer.put(player, 0, donor, first, 0, true);
            if (!writer.tryPatch(player, donor, second, 1)) {
                ysmu.LOG.info("Native library lacks atomic roaming updates, retaining instance preferences");
                return false;
            }
            if (reader.pageRoaming(player, "probe/model@", "probe/modelA")
                .equals(List.of(donor)) && Arrays.equals(merged, reader.read(player, 0, donor))
                && Arrays.equals(merged, writer.put(player, 0, donor, first, 2, true))) return true;
            ysmu.LOG.warn("Shared preference probe returned inconsistent data, retaining instance preferences");
        } catch (RuntimeException | LinkageError failure) {
            ysmu.LOG.warn("Shared preference probe failed, retaining instance preferences", failure);
        }
        return false;
    }

    // StorageProbe.java:20-63. The 1.7 cache index and coordination exports are optional ABI 3 additions.
    // Their absence does not determine preference capabilities. An actual SQLite failure rejects this candidate.
    private static void probeIndexes(ObservedDirectory temporary) throws IOException {
        try (var consumer = new NativeCacheCoordinator(temporary);
            var catalog = new NativeCacheIndex(temporary, Role.CATALOG);
            var remote = new NativeCacheIndex(temporary, Role.REMOTE);
            var bake = new NativeCacheIndex(temporary, Role.BAKE)) {
            if (catalog.maintenance(-2, -1, false) == null)
                throw new IOException("SQLite probe did not read catalog maintenance");
            var location = new Location("0".repeat(32), 1, "0".repeat(64));
            for (var index : List.of(remote, bake)) {
                index.publish("probe", "probe", "probe", location);
                if (!location.equals(index.lookup("probe", "probe", "probe")))
                    throw new IOException("SQLite probe did not read the published cache location");
            }
            // CachePruner.java:97-101. A build with only part of the additive ABI must fall back
            // here, before choosing shared file caches. Opening a business index is too late.
            try (var existing = NativeCacheIndex.deferredRemote(temporary)) {
                existing.requireExisting();
                if (!location.equals(existing.lookup("probe", "probe", "probe")))
                    throw new IOException("SQLite probe did not reopen the remote cache index");
            }
            if (!consumer.beginCleanup()) throw new IOException("SQLite probe could not acquire exclusive cleanup");
            try {
                catalog.finishScan("probe", "");
            } finally {
                consumer.endCleanup();
            }
        } catch (UnavailableException oldLibrary) {
            // NativeCacheIndex disables the missing optional module for this process.
        }
    }

    private record SqliteProbeDirectory(ObservedDirectory directory) implements AutoCloseable {

        @Override
        public void close() throws IOException {
            for (var name : directory.names()) {
                // Use the same observed-file checks as the atomic replacement probe. A directory or
                // link unexpectedly substituted for a database is never followed during cleanup.
                directory.delete(name, directory.fileIdentity(name));
            }
            directory.verify();
            Files.delete(directory.label());
        }
    }

    private static void create(ObservedDirectory parent, OwnedProbe file, byte[] bytes) throws ProbeFailure {
        try (var created = parent.createFile(file.name())) {
            file.identity = created.identity();
            run(Operation.WRITE, file.path, () -> write(created.channel(), bytes));
            run(Operation.READ, file.path, () -> check(created.channel(), bytes));
        } catch (IOException | RuntimeException error) {
            throw new ProbeFailure(Operation.CREATE, file.path, error);
        }
    }

    private static ProbeFailure delete(ObservedDirectory parent, OwnedProbe file, ProbeFailure failure,
        List<Diagnostic> diagnostics) {
        if (file.identity != null) {
            try {
                run(Operation.DELETE, file.path, () -> parent.delete(file.name(), file.identity));
            } catch (ProbeFailure cleanup) {
                diagnostics.add(
                    new Diagnostic(
                        "DELETE",
                        file.path,
                        cleanup.getCause()
                            .toString()));
                if (failure == null) return cleanup;
            }
        }
        return failure;
    }

    private static void write(FileChannel channel, byte[] bytes) throws IOException {
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
        channel.force(true);
    }

    private static void check(FileChannel channel, byte[] expected) throws IOException {
        if (channel.size() != expected.length) throw new IOException("Probe size mismatch");
        channel.position(0);
        var buffer = ByteBuffer.allocate(expected.length);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) throw new IOException("Probe ended early");
        }
        if (!Arrays.equals(expected, buffer.array())) throw new IOException("Probe content mismatch");
    }

    private static void run(Operation operation, Path path, IoOperation action) throws ProbeFailure {
        try {
            action.run();
        } catch (IOException | RuntimeException error) {
            throw new ProbeFailure(operation, path, error);
        }
    }

    private record Candidate(Path data, Path cache) {}

    private static final class OwnedProbe {

        private final Path path;
        private Object identity;

        private OwnedProbe(Path path) {
            this.path = path;
        }

        private String name() {
            return path.getFileName()
                .toString();
        }
    }

    @FunctionalInterface
    private interface IoOperation {

        void run() throws IOException;
    }

    private static final class ProbeFailure extends Exception {

        private final Operation operation;
        private final Path path;

        ProbeFailure(Operation operation, Path path, Throwable cause) {
            super(cause);
            this.operation = operation;
            this.path = path;
        }
    }
}
