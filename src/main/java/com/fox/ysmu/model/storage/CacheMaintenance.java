package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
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
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.ModelScanReport;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.ysmu;

/**
 * One instance cache shared by the client and integrated server. Upstream ModelStorageInfra.java:50-70,181-222
 * and CacheMaintenance.java:27-117. The port's local model index is a file, so an atomic sidecar and NIO file
 * locks implement the maintenance transaction and process registration without a native cache database.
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
        this.clock = clock;
        root = directory.toAbsolutePath()
            .normalize();
        Files.createDirectories(root);
        rootKey = verifyDirectory(root);
        state = root.resolve("maintenance");
        gate = FileChannel.open(
            root.resolve("maintenance.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS);
        try {
            // CacheRootCoordinator.java:89-120,188-224. Byte 0 serializes admission, byte 1 counts processes.
            try (var admission = gate.lock(0, 1, false)) {
                consumer = gate.lock(1, 1, true);
                if (!consumer.isShared()) throw new IOException("Cache registration needs shared locks");
            }
        } catch (IOException | RuntimeException failure) {
            gate.close();
            throw failure;
        }
        try {
            startupRevision = readState().revision();
        } catch (IOException | RuntimeException failure) {
            // Keep the process registration. A failed initial read can never authorize deletion in this process.
            ysmu.LOG.warn("No startup snapshot for cache maintenance", failure);
        }
    }

    public static int finishStartupScan(boolean published, ModelScanReport report, Map<String, ServerModelInfo> models,
        Map<String, OpenYsmSyncInfo> syncModels) throws IOException {
        var owner = process;
        if (owner == null) return 0;
        // A 1.7 access failure may have been collected by a worker and represented only in the scan report.
        boolean complete = published && report.errors()
            .stream()
            .noneMatch(
                issue -> issue.diagnostic()
                    .kind() == ModelScanReport.Kind.ACCESS);
        var result = owner.attempt(complete, () -> {
            Path server = owner.root.resolve("server");
            verifyDirectory(server);
            return ModelIndexCache.pruneRetiredCaches(server, models, syncModels);
        });
        ysmu.LOG.info("Instance cache startup maintenance {} removed={}", result.status(), result.removed());
        return result.removed();
    }

    /** ModelStorageInfra.java:207-222. Only a configured global root would persist the extra all flag. */
    public static CompletableFuture<Void> pruneNext(boolean all) {
        var owner = process;
        return owner == null ? CompletableFuture.failedFuture(new IOException("Instance cache unavailable"))
            : owner.reset();
    }

    CompletableFuture<Void> reset() {
        var origin = StorageTrace.capture();
        return CompletableFuture.runAsync(() -> {
            try (var binding = StorageTrace.bind(origin)) {
                update(-1, -1);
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

    Result attempt(boolean complete, Pruner pruner) throws IOException {
        synchronized (this) {
            if (attempted) return new Result(Status.ALREADY_ATTEMPTED);
            attempted = true;
        }
        if (startupRevision < 0) return new Result(Status.NO_STARTUP_SNAPSHOT);
        if (!complete) return new Result(Status.INCOMPLETE_OBSERVATION);
        Status status = eligibility(readState());
        if (status != null) return new Result(status);
        try (FileLock admission = gate.tryLock(0, 1, false)) {
            if (admission == null) return new Result(Status.PEER_PRESENT);
            consumer.release();
            try (FileLock exclusive = gate.tryLock(1, 1, false)) {
                if (exclusive == null) return new Result(Status.PEER_PRESENT);
                State accepted = readState();
                status = eligibility(accepted);
                if (status != null) return new Result(status);
                checkInterrupted();
                int removed = pruner.reclaim();
                checkInterrupted();
                boolean committed = update(
                    accepted.revision(),
                    clock.instant()
                        .getEpochSecond());
                return new Result(committed ? Status.RECORDED : Status.COMPLETION_SUPERSEDED, removed);
            } finally {
                consumer = gate.lock(1, 1, true);
            }
        } catch (OverlappingFileLockException peer) {
            return new Result(Status.PEER_PRESENT);
        }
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

    private record State(long revision, long lastSuccess) {}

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
        writes.shutdown();
        try {
            while (!writes.awaitTermination(1, TimeUnit.SECONDS)) {
                // Accepted resets are owned by storage beyond the command sender's lifetime.
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread()
                .interrupt();
        } finally {
            try {
                gate.close();
            } catch (IOException failure) {
                ysmu.LOG.warn("Cache registration release failed", failure);
            }
        }
    }
}
