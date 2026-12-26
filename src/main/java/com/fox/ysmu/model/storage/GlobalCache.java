package com.fox.ysmu.model.storage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import javax.annotation.Nullable;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.Tags;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.format.AssetLoadException;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.format.MxcCatalogSource;
import com.fox.ysmu.model.format.MxcCatalogSource.Production;
import com.fox.ysmu.model.storage.StorageFile.Target;
import com.fox.ysmu.nativebridge.NativeCacheCoordinator;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.nativebridge.NativeCacheIndex.BakeObject;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Conversion;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Location;
import com.fox.ysmu.nativebridge.NativeCacheIndex.ReferenceState;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.DirectoryAccess.ObservedDirectory;
import com.fox.ysmu.ysmu;

/**
 * ModelStorageInfra.java:36-85,142-165 and AtomicSharedCache.java:142-158,206-241. YSMU keeps its instance
 * files as working copies for lazy audio, model and animation readers. A SQLite transaction makes a complete
 * immutable file discoverable by other processes. The 1.7 payloads have their own namespace and schemas.
 */
public final class GlobalCache implements AutoCloseable {

    public static final String REMOTE_MODEL = "remote";
    public static final String REMOTE_CHUNK = "chunk";
    public static final String LEGACY_MODEL = "legacy";
    public static final String REMOTE_PREVIEW = "preview";
    public static final String CATALOG_PREVIEW = "preview";
    public static final String GEOMETRY = "geometry";
    public static final String ANIMATION = "animation";
    public static final String FORMAT = "1";
    public static final int GEOMETRY_FORMAT = 1;
    public static final int ANIMATION_FORMAT = 1;
    public static final String GEOMETRY_VERSION = "v" + GEOMETRY_FORMAT + "-" + Tags.VERSION;
    public static final String ANIMATION_VERSION = "a" + ANIMATION_FORMAT + "-" + Tags.VERSION;

    private static volatile GlobalCache process;
    private final EnumMap<Role, NativeCacheIndex> indexes = new EnumMap<>(Role.class);
    private final EnumMap<Role, ObservedDirectory> pools = new EnumMap<>(Role.class);
    // CacheRootCoordinator.java:159-177. A bake may be reopened from its installed model during this process.
    private final Set<Location> retainedBakes = ConcurrentHashMap.newKeySet();
    private final CacheMaintenance maintenance;
    private final DerivedStorageWork derivedWork = new DerivedStorageWork();
    private final RemoteUsageBuffer usage;
    private final ObservedDirectory root;
    private final Clock clock;

    public static synchronized void initialize(ObservedDirectory guard) {
        if (guard == null || process != null) return;
        try (var binding = StorageTrace.use(ResourceTrace.current())) {
            var owner = new GlobalCache(guard);
            try {
                Runtime.getRuntime()
                    .addShutdownHook(new Thread(owner::close, "YSMU global cache shutdown"));
            } catch (RuntimeException | Error failure) {
                owner.close();
                throw failure;
            }
            process = owner;
            ysmu.LOG.info("Global SQLite cache enabled at {}", owner.root.label());
        } catch (NativeCacheIndex.UnavailableException unavailable) {
            ysmu.LOG.info("Native shared indexes unavailable, retaining instance file caches");
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            ysmu.LOG.warn("Global cache unavailable, retaining instance file caches", unavailable);
        }
    }

    GlobalCache(ObservedDirectory guard) throws IOException {
        this(guard, Clock.systemUTC());
    }

    GlobalCache(ObservedDirectory guard, Clock clock) throws IOException {
        this.clock = clock;
        root = child(guard, "ysmu");
        // CacheRootCoordinator.java:89-120. No pool or business database opens before registration.
        var registration = new NativeCacheCoordinator(root);
        CacheMaintenance owner = null;
        try {
            indexes.put(Role.CATALOG, new NativeCacheIndex(root, Role.CATALOG));
            // CacheMaintenance.java:49-51,105-112. Freeze the startup revision before opening
            // other stores or initializing references. A concurrent reset belongs to the next start.
            owner = new CacheMaintenance(root.label(), clock, indexes.get(Role.CATALOG), registration);
            indexes.put(Role.REMOTE, NativeCacheIndex.deferredRemote(root));
            // CachePruner.java:64-79. Only the absence of the bake database under exclusive admission
            // establishes coverage. A surviving (even empty) bake index cannot vouch for a rebuilt catalog.
            if (Files.notExists(
                root.label()
                    .resolve("bake-c1.sqlite"),
                LinkOption.NOFOLLOW_LINKS) && registration.beginCleanup()) {
                try {
                    root.verify();
                    if (Files.notExists(
                        root.label()
                            .resolve("bake-c1.sqlite"),
                        LinkOption.NOFOLLOW_LINKS)) {
                        indexes.get(Role.CATALOG)
                            .setReferencesComplete(true);
                        indexes.get(Role.REMOTE)
                            .setReferencesComplete(true);
                    }
                } finally {
                    registration.endCleanup();
                }
            }
            indexes.put(Role.BAKE, new NativeCacheIndex(root, Role.BAKE));
            pools.put(Role.CATALOG, child(root, "converted"));
            pools.put(Role.REMOTE, child(root, "remote"));
            pools.put(Role.BAKE, child(root, "bake"));
            maintenance = owner;
            usage = new RemoteUsageBuffer(indexes.get(Role.REMOTE));
        } catch (IOException | RuntimeException | Error failure) {
            try {
                indexes.values()
                    .forEach(NativeCacheIndex::close);
            } finally {
                if (owner != null) owner.close();
                else registration.close();
            }
            throw failure;
        }
    }

    private static ObservedDirectory child(ObservedDirectory parent, String name) throws IOException {
        parent.verify();
        var path = parent.label()
            .resolve(name);
        try {
            Files.createDirectory(path);
        } catch (FileAlreadyExistsException exists) {
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw exists;
        }
        var child = DirectoryAccess.ensureDirectory(path);
        parent.verify();
        if (!path.equals(child.label())) throw new IOException("Shared cache subdirectory changed");
        return child;
    }

    CacheMaintenance maintenance() {
        return maintenance;
    }

    public static boolean enabled() {
        var owner = process;
        return owner != null && owner.maintenance.active();
    }

    // ModelStorageInfra.java:28,38-45,289 and AtomicSharedCache.java:124-126. Bakes and verified
    // downloads use a single bounded writer. Its lifetime does not depend on a connection.
    @Nullable
    public static DerivedStorageWork derivedWork() {
        var owner = process;
        return owner != null && owner.maintenance.active() ? owner.derivedWork : null;
    }

    public static void recordUsage(String container) {
        var owner = process;
        if (owner != null && owner.maintenance.active()) owner.usage.record(
            container,
            owner.clock.instant()
                .getEpochSecond());
    }

    public static void tick(long now) {
        var owner = process;
        if (owner != null && owner.maintenance.active()) owner.usage.tick(now);
    }

    public static boolean contains(Role role, String scope, String key, String version) {
        return verifiedCopy(role, scope, key, version, null);
    }

    /** A row is a candidate. Only complete, verified files qualify for reuse or for a maintenance inventory. */
    public static boolean verifiedCopy(Role role, String scope, String key, String version, Path source) {
        return verifiedCopy(role, scope, key, version, source, null);
    }

    // ConvertedSourceIndexStore.java:155-193. A complete inventory requires the production held by
    // this snapshot. Two matching copies of a newer object cannot authorize this scope's cleanup.
    public static boolean verifiedManagedCopy(String scope, String version, Path source, Production production) {
        return verifiedCopy(Role.CATALOG, scope, production.fileId(), version, source, production);
    }

    private static boolean verifiedCopy(Role role, String scope, String key, String version, Path source,
        @Nullable Production production) {
        var owner = process;
        if (owner == null) return false;
        try {
            return owner.maintenance.access(() -> {
                Location entry = owner.indexes.get(role)
                    .lookup(scope, key, version);
                if (entry == null || production != null && !matches(entry, production)
                    || !owner.transfer(role, entry, null, null)) return false;
                if (production != null) return MxcCatalogSource.restore(source, production)
                    .readProduction(input -> matches(input, entry));
                if (source == null) return true;
                try (var file = openSource(source)) {
                    return matches(file.stream(), entry);
                }
            });
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.debug("Shared {} entry verification failed", role, failure);
            return false;
        }
    }

    private static boolean matches(SeekableByteChannel input, Location entry) throws IOException {
        return input.size() == entry.size() && entry.digest()
            .equals(copy(input, null, null, entry.size()));
    }

    public static boolean restore(Role role, String scope, String key, String version, Path target, long limit) {
        var owner = process;
        if (owner == null) return false;
        try {
            return owner.materialize(role, scope, key, version, target, limit);
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.debug("Could not restore {} from the shared cache", role, failure);
            return false;
        }
    }

    // ConvertedSourceIndexStore.java:70-80. Bind the 1.7 working copy to this production's
    // descriptor in the same lookup that supplies the file for the verified transfer.
    public static boolean restoreManaged(String scope, String version, Path target, Production production) {
        var owner = process;
        if (owner == null) return false;
        try {
            production.validate();
            if (!production.fileId()
                .equals(
                    target.getFileName()
                        .toString()))
                return false;
            return owner.materialize(
                Role.CATALOG,
                scope,
                production.fileId(),
                version,
                target,
                production.fileSize(),
                production);
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.debug("Could not restore a managed file from the shared catalog", failure);
            return false;
        }
    }

    private static boolean matches(Location entry, Production production) {
        return entry.size() == production.fileSize() && entry.digest()
            .equals(production.fileDigest());
    }

    // ServerResourceRuntime.java:143-157,301. A failed transfer read must remain distinct from a miss.
    public static byte[] readForTransfer(Role role, String scope, String key, String version, int limit)
        throws IOException {
        var owner = process;
        if (owner == null) throw new ClosedChannelException();
        return owner.readBytes(role, scope, key, version, limit);
    }

    public static byte[] read(Role role, String scope, String key, String version, int limit) {
        if (process == null) return null;
        try {
            return readForTransfer(role, scope, key, version, limit);
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.debug("Failed to read shared {} entry", role, failure);
            return null;
        }
    }

    /**
     * StorageIndex.java:121-133 and RemoteModelStore.java:575-607. Look up a single page in
     * request order. Keep the 1.7 access lock through file validation so maintenance cannot
     * remove an observed location between the query and its read.
     */
    public static Map<String, byte[]> readChunkPage(Map<String, Integer> sizes, BooleanSupplier cancelled) {
        var owner = process;
        if (owner == null || sizes.isEmpty()) return Map.of();
        if (sizes.size() > NativeCacheIndex.MAXIMUM_ROWS) throw new IllegalArgumentException("Oversized chunk page");
        var keys = List.copyOf(sizes.keySet());
        var found = new LinkedHashMap<String, byte[]>();
        try {
            owner.maintenance.access(() -> {
                var files = owner.indexes.get(Role.REMOTE)
                    .lookupChunks(FORMAT, keys);
                for (int i = 0; i < keys.size(); i++) {
                    if (cancelled.getAsBoolean() || Thread.currentThread()
                        .isInterrupted()) throw new CancellationException("Remote chunk read cancelled");
                    var key = keys.get(i);
                    var entry = files.get(i);
                    if (entry == null || entry.size() != sizes.get(key)) continue;
                    byte[] data = new byte[(int) entry.size()];
                    try {
                        if (owner.transfer(Role.REMOTE, entry, null, data)) found.put(key, data);
                    } catch (IOException | RuntimeException | LinkageError failure) {
                        // RemoteModelContent.java:119-138. Recover just this member, including broken files.
                        ysmu.LOG.debug("Failed to read a shared remote chunk", failure);
                    }
                }
                return null;
            });
        } catch (CancellationException cancelledPage) {
            throw cancelledPage;
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.debug("Failed to look up remote chunks", failure);
        }
        return found;
    }

    byte[] readBytes(Role role, String scope, String key, String version, int limit) throws IOException {
        return maintenance.access(() -> {
            Location entry = indexes.get(role)
                .lookup(scope, key, version);
            if (entry == null || entry.size() > limit) return null;
            byte[] result = new byte[(int) entry.size()];
            // PreviewStore.java:142-178. The index owns the digest of the encoded image. A mismatched
            // image is a miss. Keep its file and observation until a fresh publication replaces them.
            if (role == Role.CATALOG && CATALOG_PREVIEW.equals(scope)
                || role == Role.REMOTE && REMOTE_PREVIEW.equals(scope)) {
                if (readVerified(role, entry, null, result)) return result;
                ResourceTrace.error(
                    ResourceTrace.current(),
                    "preview_cache_read",
                    "preview",
                    AssetLoadException.content("Preview digest mismatch or empty file"));
                return null;
            }
            return transfer(role, entry, null, result) ? result : null;
        });
    }

    // AtomicSharedCache.java:64-81,206-241. Every reported open/close belongs to a real file handle.
    // Do not expose paths or business keys on the diagnostics overlay.
    private static StorageFile<FileChannel> openSource(Path path) throws IOException {
        return StorageFile.open(
            "cache",
            Target.CACHE,
            () -> FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
    }

    // ContentStorageBinding.java:17-29. A lost or corrupt object revokes only the observed instance.
    // Access errors and caller limits never retire a healthy object, including a newer concurrent publication.
    private boolean transfer(Role role, Location entry, WritableByteChannel out, byte[] result) throws IOException {
        if (readVerifiedIfPresent(role, entry, out, result)) return true;
        indexes.get(role)
            .retireExact(entry);
        return false;
    }

    private boolean readVerifiedIfPresent(Role role, Location entry, WritableByteChannel out, byte[] result)
        throws IOException {
        try {
            return readVerified(role, entry, out, result);
        } catch (NoSuchFileException missing) {
            var pool = pools.get(role);
            pool.verify();
            // A working-copy destination can fail too. Only a missing source revokes this row.
            if (!Files.notExists(
                pool.label()
                    .resolve(entry.instance()),
                LinkOption.NOFOLLOW_LINKS)) throw missing;
        }
        return false;
    }

    private boolean readVerified(Role role, Location entry, WritableByteChannel out, byte[] result) throws IOException {
        var pool = pools.get(role);
        Object identity = pool.fileIdentity(entry.instance());
        try (var file = StorageFile.open("cache", Target.CACHE, () -> pool.openOwnedRead(entry.instance(), identity))) {
            var input = file.stream();
            if (input.size() != entry.size() || !entry.digest()
                .equals(copy(input, out, result, entry.size()))
                || !identity.equals(pool.fileIdentity(entry.instance()))) return false;
            if (role == Role.BAKE) retainedBakes.add(entry);
            return true;
        }
    }

    boolean materialize(Role role, String scope, String key, String version, Path target, long limit)
        throws IOException {
        return materialize(role, scope, key, version, target, limit, null);
    }

    private boolean materialize(Role role, String scope, String key, String version, Path target, long limit,
        @Nullable Production production) throws IOException {
        return maintenance.access(() -> {
            Location entry = indexes.get(role)
                .lookup(scope, key, version);
            if (entry == null || entry.size() > limit || production != null && !matches(entry, production))
                return false;
            Path destination = target.toAbsolutePath()
                .normalize();
            Path folder = destination.getParent();
            if (folder == null || !folder.equals(DirectoryAccess.prospectiveRealPath(folder))
                || Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) return false;
            var parent = DirectoryAccess.ensureDirectory(folder);
            if (!folder.equals(parent.label())) throw new IOException("Working cache directory changed");
            var candidate = StorageFile
                .open("staging", Target.CACHE, () -> parent.createFile("ysmu-" + UUID.randomUUID() + ".tmp"));
            var staging = candidate.stream();
            boolean moved = false;
            try {
                try (candidate) {
                    if (!transfer(role, entry, staging.channel(), null)) return false;
                    staging.channel()
                        .force(true);
                }
                if (!staging.identity()
                    .equals(parent.fileIdentity(staging.name())))
                    throw new IOException("Working cache candidate changed");
                // Same-directory publication without REPLACE_EXISTING. ATOMIC_MOVE may overwrite a peer's file.
                Files.move(staging.path(), destination);
                moved = true;
                return true;
            } catch (FileAlreadyExistsException wonByPeer) {
                return false;
            } finally {
                if (!moved) parent.delete(staging.name(), staging.identity());
            }
        });
    }

    public static boolean publish(Role role, String scope, String key, String version, Path source) {
        return publish(role, scope, key, version, source, "");
    }

    public static boolean publish(Role role, String scope, String key, String version, Path source, String container) {
        var owner = process;
        if (owner == null) return false;
        try {
            owner.install(role, scope, key, version, source, container);
            return true;
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.debug("Could not publish {} to the shared cache", role, failure);
            return false;
        }
    }

    public record Snapshot(@Nullable Location location, @Nullable byte[] bytes) {}

    public record CatalogSource(Path file, String container, @Nullable Predicate<byte[]> valid,
        @Nullable Production production) {

        public CatalogSource {
            if ((valid == null) == (production == null)) throw new IllegalArgumentException("Invalid catalog verifier");
        }

        public CatalogSource(Path file, String container, Predicate<byte[]> valid) {
            this(file, container, valid, null);
        }

        public static CatalogSource managed(Path file, String container, Production production) {
            return new CatalogSource(file, container, null, production);
        }
    }

    // ConvertedSourceIndexStore.java:70-91. The 1.7 adapter stores the scope in one immutable file.
    // Even a forced rebuild (limit zero) must observe the location it intends to replace.
    public static Snapshot readSnapshot(String scope, String version, int limit) throws IOException {
        var owner = process;
        if (owner == null) throw new ClosedChannelException();
        return owner.maintenance.access(() -> {
            Location entry = owner.indexes.get(Role.CATALOG)
                .lookup("sources", scope, version);
            if (entry == null || entry.size() > limit) return new Snapshot(entry, null);
            byte[] bytes = new byte[(int) entry.size()];
            return owner.transfer(Role.CATALOG, entry, null, bytes) ? new Snapshot(entry, bytes)
                : new Snapshot(null, null);
        });
    }

    // ReloadableModelCatalog.java:485-511 and cache_catalog.cc:284-328. A verified hit still replaces
    // the scope's references. Write its snapshot row and references in the same SQLite transaction.
    public static boolean publishSnapshot(String scope, String version, @Nullable Location previous, byte[] bytes,
        Map<String, CatalogSource> sources, BooleanSupplier stillCurrent) {
        var owner = process;
        if (owner == null) return false;
        try {
            return owner.maintenance
                .access(() -> owner.commitSnapshot(scope, version, previous, bytes, sources, stillCurrent));
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.debug("Failed to publish shared catalog snapshot", failure);
            return false;
        }
    }

    private boolean commitSnapshot(String scope, String version, @Nullable Location previous, byte[] bytes,
        Map<String, CatalogSource> sources, BooleanSupplier stillCurrent) throws IOException {
        sources = new LinkedHashMap<>(sources);
        var candidates = new ArrayList<Staged>();
        try {
            var conversions = new LinkedHashMap<String, Conversion>();
            for (var entry : sources.entrySet()) {
                var conversion = prepareConversion(scope, version, entry.getKey(), entry.getValue(), candidates);
                conversions.put(entry.getKey(), conversion);
            }
            String expected = previous == null ? "" : previous.instance();
            Location snapshot = null;
            // ConvertedSourceIndexStore.java:107-125. Even a damaged object stays in the expected
            // set. The 1.7 SQLite transaction retires it only if the entire replacement succeeds.
            if (previous != null && previous.size() == bytes.length
                && previous.digest()
                    .equals(digest(bytes))
                && readVerifiedIfPresent(Role.CATALOG, previous, null, null)) snapshot = previous;
            if (snapshot == null) {
                try (var input = Channels.newChannel(new ByteArrayInputStream(bytes))) {
                    var staged = writeStaging(Role.CATALOG, "sources", scope, version, input, bytes.length);
                    candidates.add(staged);
                    snapshot = staged.entry;
                }
            }
            if (!stillCurrent.getAsBoolean()) return false;
            // AtomicSharedCache.java:270-279 and ConvertedContainerAdmission.java:36-50. Unlike
            // upstream, 1.7 closes each file before the inventory gate. FileIdentity.java:5-10
            // allows a missing file key on Windows. Do the one full readback after the gate so
            // a replacement cannot be published merely because it too is a regular file.
            for (var candidate : candidates) {
                var source = candidate.entry == snapshot ? null : sources.get(candidate.key);
                candidate.verifyContent(source == null ? null : source.valid());
            }
            for (var candidate : candidates) candidate.verifyCandidate();
            if (Thread.currentThread()
                .isInterrupted()) return false;
            // Only a definite rejection or an absent JNI symbol permits disposing the staged files.
            candidates.forEach(candidate -> candidate.consumed = true);
            try {
                boolean committed = indexes.get(Role.CATALOG)
                    .publishSnapshot(scope, version, expected, snapshot, conversions);
                if (!committed) candidates.forEach(candidate -> candidate.consumed = false);
                return committed;
            } catch (NativeCacheIndex.UnavailableException missing) {
                candidates.forEach(candidate -> candidate.consumed = false);
                throw missing;
            }
        } finally {
            releaseCandidates(candidates);
        }
    }

    private void releaseCandidates(List<Staged> candidates) {
        for (var candidate : candidates) releaseCandidate(candidate);
    }

    private void releaseCandidate(Staged candidate) {
        try {
            // This batch already holds maintenance access. Do not reacquire its interruptible
            // lock when cancelling an observed scan (ReloadableModelCatalog.java:485-489).
            if (candidate.consumed) return;
            // As in deletePage, a replacement is outside this batch's cleanup authority.
            if (candidate.role == Role.CATALOG && !readVerifiedIfPresent(candidate.role, candidate.entry, null, null))
                return;
            pools.get(candidate.role)
                .delete(candidate.entry.instance(), candidate.identity);
        } catch (IOException | RuntimeException failure) {
            ysmu.LOG.debug("Could not release staged {} file", candidate.role, failure);
        }
    }

    // ConvertedSourceIndexStore.java:107-125. Close each candidate before opening the next one.
    // No conversion becomes discoverable before the entire publication is verified and accepted.
    private Conversion prepareConversion(String scope, String version, String key, CatalogSource source,
        List<Staged> candidates) throws IOException {
        Location previous = indexes.get(Role.CATALOG)
            .lookup(scope, key, version);
        String expected = previous == null ? "" : previous.instance();
        // ManagedContainer.java:198-213. Check the working copy's prefix, identities and length.
        // The extra 1.7 shared copy still needs a full read against both its own index and the
        // digest recorded when the managed production was verified, even on a hot reload.
        Production production = source.production();
        if (production != null) {
            if (!key.equals(production.fileId())) throw new IOException("Wrong managed catalog key");
            var managed = MxcCatalogSource.restore(source.file(), production);
            if (previous != null && matches(previous, production)
                && readVerifiedIfPresent(Role.CATALOG, previous, null, null))
                return new Conversion(expected, previous, source.container());
            return managed.readProduction(input -> {
                var staged = writeStaging(Role.CATALOG, scope, key, version, input, production.fileSize());
                // Keep cleanup ownership even if the source's final file identity check fails.
                candidates.add(staged);
                if (!matches(staged.entry, production)) throw new IOException("Managed catalog file digest changed");
                return new Conversion(expected, staged.entry, source.container());
            });
        }
        boolean verified = previous != null && readVerifiedIfPresent(Role.CATALOG, previous, null, null);
        try (var file = openSource(source.file())) {
            var input = file.stream();
            long size = input.size();
            if (verified && previous.size() == size) {
                if (previous.digest()
                    .equals(copy(input, null, null, size)))
                    return new Conversion(expected, previous, source.container());
                input.position(0);
            }
            var staged = writeStaging(Role.CATALOG, scope, key, version, input, size);
            candidates.add(staged);
            return new Conversion(expected, staged.entry, source.container());
        }
    }

    /**
     * RemoteChunkWrites.java:125-149 and StorageIndex.java:135-144. Stage and verify the whole page
     * before the single commit. Each file is closed before the next one opens on the 1.7 host.
     */
    public static void publishChunkPage(Map<String, byte[]> chunks, DerivedStorageWork.CommitGate gate)
        throws IOException {
        var owner = process;
        if (owner == null) throw new ClosedChannelException();
        if (chunks.isEmpty() || chunks.size() > NativeCacheIndex.MAXIMUM_ROWS)
            throw new IOException("Invalid chunk page size");
        owner.maintenance.access(() -> {
            var files = new ArrayList<Staged>(chunks.size());
            var entries = new LinkedHashMap<String, Location>();
            try {
                for (var item : chunks.entrySet()) {
                    if (Thread.currentThread()
                        .isInterrupted()) throw new InterruptedIOException("Chunk staging cancelled");
                    byte[] data = item.getValue();
                    if (item.getKey() == null || item.getKey()
                        .isEmpty() || data == null || data.length == 0)
                        throw new IOException("Invalid chunk page member");
                    try (var input = Channels.newChannel(new ByteArrayInputStream(data))) {
                        var file = owner.stage(Role.REMOTE, REMOTE_CHUNK, item.getKey(), FORMAT, input, data.length);
                        files.add(file);
                        entries.put(item.getKey(), file.entry);
                    }
                }
                gate.commit(() -> {
                    // AtomicSharedCache.java:270-279 publishes the files inside the gate. Here the
                    // files already have unique names, so confirm their identities at that same point.
                    for (var file : files) file.verifyCandidate();
                    // A delivery error may arrive after COMMIT. Never unlink a possibly live object.
                    files.forEach(file -> file.consumed = true);
                    try {
                        owner.indexes.get(Role.REMOTE)
                            .publishChunks(FORMAT, entries);
                    } catch (NativeCacheIndex.UnavailableException missing) {
                        // Missing entry points before any row was delivered are a definite rejection.
                        files.forEach(file -> file.consumed = false);
                        throw missing;
                    }
                });
                return null;
            } finally {
                owner.releaseCandidates(files);
            }
        });
    }

    public static boolean publishBytes(Role role, String scope, String key, String version, byte[] bytes) {
        return publishBytes(role, scope, key, version, bytes, "");
    }

    public static boolean publishBytes(Role role, String scope, String key, String version, byte[] bytes,
        String container) {
        var owner = process;
        if (owner == null) return false;
        try {
            owner.publishContent(role, scope, key, version, bytes, container, DerivedStorageWork.Replacement::run);
            return true;
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.debug("Failed to store shared {} entry", role, failure);
            return false;
        }
    }

    // BakedModelCache.java:67-88 and AnimationInputStore.java:100-121. An abandoned writer can
    // finish staging and validation, but cannot publish its file once the commit gate is retired.
    public static void publishBake(String scope, String key, String version, byte[] bytes, String container,
        DerivedStorageWork.CommitGate gate) throws IOException {
        var owner = process;
        if (owner == null) throw new ClosedChannelException();
        owner.publishContent(Role.BAKE, scope, key, version, bytes, container, gate);
    }

    private void publishContent(Role role, String scope, String key, String version, byte[] bytes, String container,
        DerivedStorageWork.CommitGate gate) throws IOException {
        maintenance.access(() -> {
            Location existing = indexes.get(role)
                .lookup(scope, key, version);
            if (existing != null && existing.size() == bytes.length
                && existing.digest()
                    .equals(digest(bytes))
                && transfer(role, existing, null, null)) {
                // The verified location already exists. Complete the job without replacing that instance.
                gate.commit(() -> {});
                return null;
            }
            try (var input = Channels.newChannel(new ByteArrayInputStream(bytes))) {
                var staged = stage(role, scope, key, version, input, bytes.length);
                try {
                    gate.commit(() -> staged.commitUnderAccess(container));
                } finally {
                    // This access is already pinned. An interrupted worker cannot reacquire its lock.
                    releaseCandidate(staged);
                }
            }
            return null;
        });
    }

    void install(Role role, String scope, String key, String version, Path source) throws IOException {
        install(role, scope, key, version, source, "");
    }

    void install(Role role, String scope, String key, String version, Path source, String container)
        throws IOException {
        maintenance.access(() -> {
            try (var file = openSource(source)) {
                var input = file.stream();
                Location existing = indexes.get(role)
                    .lookup(scope, key, version);
                long size = input.size();
                if (existing != null && existing.size() == size) {
                    if (existing.digest()
                        .equals(copy(input, null, null, size)) && transfer(role, existing, null, null)) return null;
                    input.position(0);
                }
                install(role, scope, key, version, input, size, container);
                return null;
            }
        });
    }

    private void install(Role role, String scope, String key, String version, ReadableByteChannel input, long size,
        String container) throws IOException {
        try (var staged = stage(role, scope, key, version, input, size)) {
            staged.commitUnderAccess(container);
        }
    }

    /** PreviewStore.java:318-356. Stage a verified candidate on a worker before entering the caller's commit gate. */
    public static Staged stageBytes(Role role, String scope, String key, String version, byte[] bytes)
        throws IOException {
        var owner = process;
        if (owner == null) throw new ClosedChannelException();
        try (var input = Channels.newChannel(new ByteArrayInputStream(bytes))) {
            return owner.maintenance.access(() -> owner.stage(role, scope, key, version, input, bytes.length));
        }
    }

    private Staged stage(Role role, String scope, String key, String version, ReadableByteChannel input, long size)
        throws IOException {
        var staged = writeStaging(role, scope, key, version, input, size);
        try {
            staged.verifyContent(null);
            return staged;
        } catch (IOException | RuntimeException | Error failure) {
            releaseCandidate(staged);
            throw failure;
        }
    }

    private Staged writeStaging(Role role, String scope, String key, String version, ReadableByteChannel input,
        long size) throws IOException {
        if (size <= 0 || size > Integer.MAX_VALUE) throw new IOException("Invalid shared cache size");
        var pool = pools.get(role);
        String instance = UUID.randomUUID()
            .toString()
            .replace("-", "");
        var staging = StorageFile.open("staging", Target.CACHE, () -> pool.createFile(instance));
        var file = staging.stream();
        try {
            String digest;
            try (staging) {
                digest = copy(input, file.channel(), null, size);
                file.channel()
                    .force(true);
            }
            Location entry = new Location(instance, size, digest);
            return new Staged(role, scope, key, version, entry, file.identity());
        } catch (IOException | RuntimeException | Error failure) {
            try {
                pool.delete(instance, file.identity());
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** A candidate has no index row until the owner commits it. Cleanup never enumerates unowned paths. */
    public final class Staged implements AutoCloseable {

        private final Role role;
        private final String scope;
        private final String key;
        private final String version;
        private final Location entry;
        private final Object identity;
        private boolean consumed;

        private Staged(Role role, String scope, String key, String version, Location entry, Object identity) {
            this.role = role;
            this.scope = scope;
            this.key = key;
            this.version = version;
            this.entry = entry;
            this.identity = identity;
        }

        public synchronized void commit() throws IOException {
            maintenance.access(() -> {
                commitUnderAccess("");
                return null;
            });
        }

        private void verifyContent(@Nullable Predicate<byte[]> valid) throws IOException {
            if (consumed) throw new ClosedChannelException();
            var pool = pools.get(role);
            try (var verified = StorageFile
                .open("cache", Target.CACHE, () -> pool.openOwnedRead(entry.instance(), identity))) {
                var check = verified.stream();
                byte[] payload = valid == null ? null : new byte[(int) entry.size()];
                if (check.size() != entry.size() || !entry.digest()
                    .equals(copy(check, null, payload, entry.size())) || valid != null && !valid.test(payload))
                    throw new IOException("Shared cache write verification failed");
            }
        }

        private void verifyCandidate() throws IOException {
            if (consumed) throw new ClosedChannelException();
            if (!identity.equals(
                pools.get(role)
                    .fileIdentity(entry.instance())))
                throw new IOException("Shared cache candidate changed");
        }

        private void commitUnderAccess(String container) throws IOException {
            verifyCandidate();
            // Delivery can fail after COMMIT. Never delete a candidate whose publication result is uncertain.
            consumed = true;
            try {
                indexes.get(role)
                    .publish(scope, key, version, entry, container);
            } catch (NativeCacheIndex.UnavailableException missing) {
                consumed = false;
                throw missing;
            }
            if (role == Role.BAKE) retainedBakes.add(entry);
        }

        @Override
        public synchronized void close() throws IOException {
            if (consumed) return;
            consumed = true;
            if (maintenance.active()) maintenance.access(() -> {
                pools.get(role)
                    .delete(entry.instance(), identity);
                return null;
            });
        }
    }

    // PreviewStore.java:174-178,325-351 and BakedModelCache.java:252. One BLAKE3-256 of the
    // stored bytes works for streaming transfers and for byte-array publications alike.
    private static String digest(byte[] bytes) {
        return HexFormat.of()
            .formatHex(ModelHashing.blake3(bytes));
    }

    private static String copy(ReadableByteChannel input, WritableByteChannel out, byte[] result, long expected)
        throws IOException {
        // RemoteModelStore.java:695-718,744-757. Fill the exact destination when materializing
        // a cache hit. Bound each 1.7 heap-buffer read so the JDK's direct scratch space stays small.
        if (expected <= 0 || result != null && result.length != expected)
            throw new IOException("Invalid shared cache read size");
        // ModelHashing.java:17-33. Where we already materialize an exact array, verify that owned
        // result directly. Stream-only transfers keep the original bounded incremental hash.
        var digest = result == null ? Blake3.initHash() : null;
        var buffer = result == null ? ByteBuffer.allocate((int) Math.min(expected, 64 * 1024))
            : ByteBuffer.wrap(result);
        long remaining = expected;
        while (remaining > 0) {
            int offset = result == null ? 0 : (int) (expected - remaining);
            buffer.clear();
            buffer.position(offset);
            buffer.limit(offset + (int) Math.min(remaining, 64 * 1024));
            int count = input.read(buffer);
            if (count <= 0) throw new IOException("Truncated shared cache file");
            remaining -= count;
            if (digest != null) digest.update(buffer.array(), offset, count);
            if (out != null) {
                buffer.flip();
                buffer.position(offset);
                while (buffer.hasRemaining()) {
                    if (out.write(buffer) <= 0) throw new IOException("Short shared cache write");
                }
            }
        }
        buffer.clear();
        buffer.limit(1);
        if (input.read(buffer) != -1) throw new IOException("Shared cache changed during read");
        if (result != null) return digest(result);
        return HexFormat.of()
            .formatHex(digest.doFinalize(32));
    }

    public static CompletableFuture<Void> pruneNext(boolean all) {
        var owner = process;
        return owner == null ? CompletableFuture.failedFuture(new IOException("Global cache unavailable"))
            : owner.maintenance.reset(all);
    }

    static int finishStartupScan(@Nullable ModelIndexCache.GlobalPublication publication) {
        var owner = process;
        if (owner == null) return 0;
        try {
            var result = owner.maintenance.attempt(publication != null, all -> {
                var inventory = ModelIndexCache.globalInventory(publication);
                return owner.reclaim(inventory.scope(), inventory.names(), all);
            });
            ysmu.LOG.info("Global cache startup maintenance {} removed={}", result.status(), result.removed());
            return result.removed();
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.warn("Global cache startup maintenance unavailable", failure);
            return 0;
        }
    }

    // CachePruner.java:111-196,232-246. Unknown references cannot authorize deleting current bake data.
    // The remote authority is consulted, but its live downloads never expire through this maintenance pass.
    int reclaim(String scope, Set<String> names, boolean all) throws IOException {
        maintenance.requireCleanup();
        // CachePruner.java:56-61,97-101,249-253. Neither pool can be pruned if an authority is absent,
        // even for an explicit prune-next all. Do not initialize a missing index during observation.
        indexes.get(Role.REMOTE)
            .requireExisting();
        for (var index : indexes.values()) index.retired();
        var catalog = indexes.get(Role.CATALOG);
        var bake = indexes.get(Role.BAKE);
        var remote = indexes.get(Role.REMOTE);
        // CachePruner.java:97-123 and ConvertedSourceIndexStore.java:155-193. Reconcile source facts
        // before asking about bakes. Do not revoke any file until both authorities have answered.
        var probe = List.of("0".repeat(64));
        catalog.referencesMany(probe);
        remote.referencesMany(probe);
        String observed = String.join("\n", names);
        catalog.finishScan(scope, observed);
        var expired = expiredBakes(catalog, remote, bake, all);
        catalog.retireMissing(scope, observed);
        if (all) catalog.retireConvertedVersions(ModelIndexCache.GLOBAL_SCHEMA);
        int removed = 0;
        for (Role role : List.of(Role.CATALOG, Role.REMOTE)) {
            String page;
            while (!(page = indexes.get(role)
                .retired()).isEmpty()) {
                var locations = new ArrayList<Location>();
                for (String row : page.split("\n")) locations.add(Location.parse(row));
                removed += deletePage(role, locations);
            }
        }
        // bake_index.cc:209-218. A superseded bake is still an owned production. It must pass the
        // same retention and reference tests as a reusable object, even after a failed cleanup.
        for (int start = 0; start < expired.size(); start += NativeCacheIndex.MAXIMUM_ROWS) {
            if (Thread.currentThread()
                .isInterrupted()) throw new InterruptedIOException("Cleanup interrupted");
            var page = expired.subList(start, Math.min(start + NativeCacheIndex.MAXIMUM_ROWS, expired.size()));
            bake.revokePage(page);
            removed += deletePage(Role.BAKE, page);
        }
        return removed;
    }

    private int deletePage(Role role, List<Location> locations) throws IOException {
        var pool = pools.get(role);
        var forgotten = new StringJoiner("\n");
        int removed = 0;
        for (Location entry : locations) {
            if (Thread.currentThread()
                .isInterrupted()) throw new InterruptedIOException("Cleanup interrupted");
            try {
                Object identity = pool.fileIdentity(entry.instance());
                boolean owned;
                try (var file = StorageFile
                    .open("cache", Target.CACHE, () -> pool.openOwnedRead(entry.instance(), identity))) {
                    var input = file.stream();
                    owned = input.size() == entry.size() && entry.digest()
                        .equals(copy(input, null, null, entry.size()));
                }
                // A replaced file no longer belongs to the retired publication. Leave it untouched.
                if (owned) {
                    pool.delete(entry.instance(), identity);
                    removed++;
                }
            } catch (NoSuchFileException absent) {
                pool.verify();
            }
            forgotten.add(entry.instance());
        }
        // Failed pages retain all ownership facts for the next eligible process.
        indexes.get(role)
            .forgetPage(forgotten.toString());
        return removed;
    }

    // CachePruner.java:126-161,232-246. Consult every authority before revoking any object. Unobserved
    // scopes retain their source facts. Empty container ids do not grant deletion authority.
    private List<Location> expiredBakes(NativeCacheIndex catalog, NativeCacheIndex remote, NativeCacheIndex bake,
        boolean all) throws IOException {
        var expired = new ArrayList<Location>();
        String cursor = "";
        while (true) {
            if (Thread.currentThread()
                .isInterrupted()) throw new InterruptedIOException("Cleanup interrupted");
            var page = bake.pageBakes(cursor);
            if (page.isEmpty()) return expired;
            var candidates = new ArrayList<BakeObject>();
            for (var item : page) {
                cursor = item.location()
                    .instance();
                if (retainedBakes.contains(item.location())) continue;
                boolean obsolete = switch (item.scope()) {
                    case GEOMETRY -> !GEOMETRY_VERSION.equals(item.version());
                    case ANIMATION -> !ANIMATION_VERSION.equals(item.version());
                    default -> false;
                };
                if (all && obsolete) expired.add(item.location());
                else if (!item.container()
                    .isEmpty()) candidates.add(item);
            }
            if (candidates.isEmpty()) continue;
            var keys = candidates.stream()
                .map(BakeObject::container)
                .toList();
            var converted = catalog.referencesMany(keys);
            var downloaded = remote.referencesMany(keys);
            for (int i = 0; i < candidates.size(); i++) {
                if (converted.get(i) == ReferenceState.UNREFERENCED && downloaded.get(i) == ReferenceState.UNREFERENCED)
                    expired.add(
                        candidates.get(i)
                            .location());
            }
        }
    }

    @Override
    public void close() {
        // DerivedStorageWork.java:198-223. Let a committing page finish before closing its index
        // or taking the exclusive maintenance lock required by the 1.7 cache owner.
        derivedWork.close();
        maintenance.close(() -> {
            try {
                usage.close();
            } finally {
                indexes.values()
                    .forEach(NativeCacheIndex::close);
            }
        });
    }
}
