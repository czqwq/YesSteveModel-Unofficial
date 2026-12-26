package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import javax.annotation.Nullable;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogRootKind;
import com.fox.ysmu.model.catalog.ModelScanReport;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.nativebridge.NativeCacheCoordinator;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.ysmu;

/**
 * One owner per physical root. Upstream ModelStorageInfra.java:50-70,181-222 and CacheMaintenance.java:27-117.
 * The legacy instance index retains its atomic sidecar and NIO gate. Shared roots use the catalog's transaction
 * and the two SQLite registrations in modules/storage/src/coordinator.cc:20-151.
 */
public final class CacheMaintenance implements AutoCloseable {

    static final long INTERVAL = Duration.ofHours(72)
        .getSeconds();
    private static final int MAGIC = 0x59434d01;
    private static final int STATE_SIZE = Integer.BYTES + 2 * Long.BYTES;
    private static volatile CacheMaintenance process;

    private final Path root;
    private final Path state;
    private final Clock clock;
    private final Object rootKey;
    private final FileChannel gate;
    private final NativeCacheIndex catalog;
    private final NativeCacheCoordinator coordination;
    private final ReentrantReadWriteLock files = new ReentrantReadWriteLock(true);
    private volatile boolean closing;
    private final ExecutorService writes = Executors.newSingleThreadExecutor(action -> {
        var thread = new Thread(action, "YSMU cache maintenance");
        thread.setDaemon(true);
        return thread;
    });
    private FileLock consumer;
    private long startupRevision = -1;
    private boolean attempted;

    public static synchronized void initialize() {
        if (process != null) return;
        try (var binding = StorageTrace.use(ResourceTrace.current())) {
            var owner = new CacheMaintenance(ServerModelManager.CACHE, Clock.systemUTC());
            process = owner;
            // This cache belongs to the physical process, including successive integrated server sessions.
            Runtime.getRuntime()
                .addShutdownHook(new Thread(owner::close, "YSMU cache shutdown"));
        } catch (IOException | RuntimeException failure) {
            ysmu.LOG.warn("Instance cache maintenance unavailable", failure);
        }
    }

    CacheMaintenance(Path directory, Clock clock) throws IOException {
        this(directory, clock, null, null);
    }

    CacheMaintenance(Path directory, Clock clock, NativeCacheIndex catalog, NativeCacheCoordinator coordination)
        throws IOException {
        this.catalog = catalog;
        this.coordination = coordination;
        this.clock = clock;
        root = directory.toAbsolutePath()
            .normalize();
        if (coordination == null) Files.createDirectories(root);
        rootKey = verifyDirectory(root);
        state = root.resolve("maintenance");
        gate = coordination == null ? openGate() : null;
        try {
            startupRevision = readState().revision();
        } catch (IOException | RuntimeException failure) {
            // Keep the process registration. A failed initial read can never authorize deletion in this process.
            ysmu.LOG.warn("No startup snapshot for cache maintenance", failure);
        }
    }

    private FileChannel openGate() throws IOException {
        var channel = FileChannel.open(
            root.resolve("maintenance.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS);
        try {
            // CacheRootCoordinator.java:89-120,188-224. Byte 0 serializes admission, byte 1 counts processes.
            try (var admission = channel.lock(0, 1, false)) {
                consumer = channel.lock(1, 1, true);
                if (!consumer.isShared()) throw new IOException("Cache registration needs shared locks");
            }
            return channel;
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    public static int finishStartupScan(boolean published, ModelScanReport report, Map<String, ServerModelInfo> models,
        Map<String, OpenYsmSyncInfo> syncModels) throws IOException {
        return finishStartupScan(published, null, report, models, syncModels);
    }

    public static int finishStartupScan(boolean published,
        @Nullable ModelIndexCache.GlobalPublication globalPublication, ModelScanReport report,
        Map<String, ServerModelInfo> models, Map<String, OpenYsmSyncInfo> syncModels) throws IOException {
        return finishStartupScan(published, globalPublication, report, models.values(), syncModels.values());
    }

    public static int finishStartupScan(boolean published,
        @Nullable ModelIndexCache.GlobalPublication globalPublication, ModelScanReport report,
        Collection<ServerModelInfo> models, Collection<OpenYsmSyncInfo> syncModels) throws IOException {
        var owner = process;
        // ModelStorageInfra.java:181-198. A worker's ACCESS failure affects only the region it observed.
        for (var issue : report.errors()) {
            if (issue.diagnostic()
                .kind() != ModelScanReport.Kind.ACCESS) continue;
            if (issue.root() == CatalogRootKind.GLOBAL) globalPublication = null;
            else published = false;
        }
        int global = GlobalCache.finishStartupScan(globalPublication);
        if (owner == null) return global;
        var result = owner.attempt(published, () -> {
            Path server = owner.root.resolve("server");
            verifyDirectory(server);
            return ModelIndexCache.pruneRetiredCaches(server, models, syncModels);
        });
        ysmu.LOG.info("Instance cache startup maintenance {} removed={}", result.status(), result.removed());
        return result.removed() + global;
    }

    /** ModelStorageInfra.java:207-222. Only a configured global root would persist the extra all flag. */
    public static CompletableFuture<Void> pruneNext(boolean all) {
        var owner = process;
        return owner == null ? CompletableFuture.failedFuture(new IOException("Instance cache unavailable"))
            : owner.reset();
    }

    CompletableFuture<Void> reset() {
        return reset(false);
    }

    CompletableFuture<Void> reset(boolean all) {
        if (closing) return CompletableFuture.failedFuture(new ClosedChannelException());
        var origin = StorageTrace.capture();
        return CompletableFuture.runAsync(() -> {
            try (var binding = StorageTrace.bind(origin)) {
                if (catalog != null) {
                    if (!coordination.active()) throw new ClosedChannelException();
                    catalog.maintenance(-1, -1, all);
                } else update(-1, -1);
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }, writes);
    }

    enum Status {
        RECORDED,
        NOT_DUE,
        RESET_AFTER_STARTUP,
        COMPLETION_SUPERSEDED,
        PEER_PRESENT,
        INCOMPLETE_OBSERVATION,
        NO_STARTUP_SNAPSHOT,
        ALREADY_ATTEMPTED
    }

    record Result(Status status, int removed) {

        Result(Status status) {
            this(status, 0);
        }
    }

    @FunctionalInterface
    interface Pruner {

        int reclaim() throws IOException;
    }

    @FunctionalInterface
    interface QualifiedPruner {

        int reclaim(boolean all) throws IOException;
    }

    @FunctionalInterface
    interface Access<T> {

        T run() throws IOException;
    }

    boolean active() {
        return !closing && (coordination != null ? coordination.active() : gate.isOpen());
    }

    // CacheRootCoordinator.java:136-162,188-240. Only ordinary file work takes a read lock.
    // A reset never enters this gate and can supersede an in-flight prune.
    <T> T access(Access<T> operation) throws IOException {
        Lock read = files.readLock();
        acquire(read);
        try {
            if (!active()) throw new ClosedChannelException();
            return operation.run();
        } finally {
            read.unlock();
        }
    }

    private static void acquire(Lock lock) throws InterruptedIOException {
        try {
            lock.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread()
                .interrupt();
            throw new InterruptedIOException("Cache file access interrupted");
        }
    }

    void requireCleanup() {
        if (!files.isWriteLockedByCurrentThread() || coordination == null)
            throw new IllegalStateException("Shared cache cleanup window is not held");
    }

    Result attempt(boolean complete, Pruner pruner) throws IOException {
        return attempt(complete, ignored -> pruner.reclaim());
    }

    Result attempt(boolean complete, QualifiedPruner pruner) throws IOException {
        synchronized (this) {
            if (attempted) return new Result(Status.ALREADY_ATTEMPTED);
            attempted = true;
        }
        if (startupRevision < 0) return new Result(Status.NO_STARTUP_SNAPSHOT);
        if (!complete) return new Result(Status.INCOMPLETE_OBSERVATION);
        if (files.getReadHoldCount() != 0 || files.isWriteLockedByCurrentThread())
            throw new IllegalStateException("Cache cleanup cannot upgrade or nest");
        Lock write = files.writeLock();
        acquire(write);
        try {
            if (!active()) throw new ClosedChannelException();
            Status status = eligibility(readState());
            if (status != null) return new Result(status);
            if (coordination == null) return attemptInstance(pruner);
            checkInterrupted();
            if (!coordination.beginCleanup()) return new Result(Status.PEER_PRESENT);
            // Restore protection even after cancellation. A failed restore seals the native owner.
            try (Window cleanup = coordination::endCleanup) {
                return accepted(pruner);
            }
        } finally {
            write.unlock();
        }
    }

    private interface Window extends AutoCloseable {

        @Override
        void close() throws IOException;
    }

    private Result attemptInstance(QualifiedPruner pruner) throws IOException {
        checkInterrupted();
        try (FileLock admission = gate.tryLock(0, 1, false)) {
            if (admission == null) return new Result(Status.PEER_PRESENT);
            consumer.release();
            try (FileLock exclusive = gate.tryLock(1, 1, false)) {
                if (exclusive == null) return new Result(Status.PEER_PRESENT);
                return accepted(pruner);
            } finally {
                boolean interrupted = Thread.interrupted();
                try {
                    consumer = gate.lock(1, 1, true);
                    if (!consumer.isShared()) throw new IOException("Could not restore shared cache registration");
                } finally {
                    if (interrupted) Thread.currentThread()
                        .interrupt();
                }
            }
        } catch (OverlappingFileLockException peer) {
            return new Result(Status.PEER_PRESENT);
        }
    }

    private Result accepted(QualifiedPruner pruner) throws IOException {
        State accepted = readState();
        Status status = eligibility(accepted);
        if (status != null) return new Result(status);
        checkInterrupted();
        int removed = pruner.reclaim(catalog == null || accepted.all());
        checkInterrupted();
        boolean committed = update(
            accepted.revision(),
            clock.instant()
                .getEpochSecond());
        return new Result(committed ? Status.RECORDED : Status.COMPLETION_SUPERSEDED, removed);
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread()
            .isInterrupted()) throw new InterruptedIOException("Cache maintenance cancelled");
    }

    private Status eligibility(State current) {
        if (current.revision() != startupRevision) return Status.RESET_AFTER_STARTUP;
        long now = clock.instant()
            .getEpochSecond();
        long last = current.lastSuccess();
        if (now < 0 || last >= 0 && (now < last || now - last < INTERVAL)) return Status.NOT_DUE;
        return null;
    }

    private record State(long revision, long lastSuccess, boolean all) {

        State(long revision, long lastSuccess) {
            this(revision, lastSuccess, false);
        }
    }

    private static Object verifyDirectory(Path directory) throws IOException {
        var info = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!info.isDirectory() || info.isSymbolicLink()
            || info.isOther()
            || !directory.toRealPath()
                .equals(directory))
            throw new IOException("Invalid cache directory");
        return info.fileKey();
    }

    private synchronized State readState() throws IOException {
        if (catalog != null) {
            String[] state = catalog.maintenance(-2, -1, false)
                .split(":", -1);
            if (state.length != 3 || !state[2].matches("[01]")) throw new IOException("Invalid global cache state");
            return new State(Long.parseLong(state[0]), Long.parseLong(state[1]), state[2].equals("1"));
        }
        try (var transaction = gate.lock(2, 1, false)) {
            return readUnderLock();
        }
    }

    private State readUnderLock() throws IOException {
        if (!Objects.equals(rootKey, verifyDirectory(root))) throw new IOException("Cache root changed");
        var data = ByteBuffer.allocate(STATE_SIZE);
        try (var file = StorageFile.open(
            "cache",
            StorageFile.Target.MAINTENANCE,
            () -> FileChannel.open(state, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            var input = file.stream();
            if (input.size() != STATE_SIZE) throw new IOException("Invalid cache maintenance state size");
            while (data.hasRemaining())
                if (input.read(data) < 0) throw new IOException("Truncated cache maintenance state");
        } catch (NoSuchFileException absent) {
            return new State(0, -1);
        }
        data.flip();
        if (data.getInt() != MAGIC) throw new IOException("Invalid cache maintenance header");
        var current = new State(data.getLong(), data.getLong());
        if (current.revision() < 0 || current.lastSuccess() < -1)
            throw new IOException("Invalid cache maintenance state");
        return current;
    }

    /** State revision and UTC date change in one transaction. A later reset wins over an in-flight prune. */
    private synchronized boolean update(long expected, long completedAt) throws IOException {
        if (catalog != null) return "1".equals(catalog.maintenance(expected, completedAt, false));
        try (var transaction = gate.lock(2, 1, false)) {
            long revision = readUnderLock().revision();
            if (expected >= 0 && revision != expected) return false;
            if (expected < 0) revision = Math.incrementExact(revision);
            else if (completedAt < 0) throw new IOException("Invalid cache maintenance date");
            ByteBuffer data = ByteBuffer.allocate(STATE_SIZE)
                .putInt(MAGIC)
                .putLong(revision)
                .putLong(completedAt);
            data.flip();
            Path temp = Files.createTempFile(root, "maintenance-", ".tmp");
            try {
                try (var file = StorageFile.open(
                    "staging",
                    StorageFile.Target.MAINTENANCE,
                    () -> FileChannel.open(temp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
                    var out = file.stream();
                    while (data.hasRemaining()) out.write(data);
                    out.force(true);
                }
                Files.move(temp, state, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return true;
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    @Override
    public void close() {
        close(() -> {});
    }

    // ModelStorageInfra.java:278-306. Seal admission, drain accepted database jobs and close all indexes
    // before relinquishing the process registration. No cancelled wait can release a live owner's lock.
    void close(Runnable closeData) {
        closing = true;
        writes.shutdown();
        boolean interrupted = false;
        while (!writes.isTerminated()) {
            try {
                writes.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        Lock write = files.writeLock();
        write.lock();
        try {
            try {
                closeData.run();
            } finally {
                if (coordination != null) coordination.close();
                else gate.close();
            }
        } catch (IOException failure) {
            ysmu.LOG.warn("Cache registration release failed", failure);
        } finally {
            write.unlock();
            if (interrupted) Thread.currentThread()
                .interrupt();
        }
    }
}
