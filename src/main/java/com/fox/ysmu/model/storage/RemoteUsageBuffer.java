package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.ysmu;

/**
 * RemoteUsageBuffer.java:13-90 and StorageResult.java:18. Record the newest delivery per remote container.
 * The port uses synchronous JNI, so one worker owns the admitted page until its SQLite transaction finishes.
 */
final class RemoteUsageBuffer implements AutoCloseable {

    private static final int MAXIMUM_KEYS = 512;
    private static final int BATCH_SIZE = NativeCacheIndex.MAXIMUM_ROWS;
    private static final long PERIOD_NANOS = TimeUnit.SECONDS.toNanos(1);

    private record Usage(long utcSeconds, StorageTrace.Origin trace) {}

    private final NativeCacheIndex index;
    private final Map<String, Usage> pending = new LinkedHashMap<>();
    private final ExecutorService writes = Executors.newSingleThreadExecutor(action -> {
        var thread = new Thread(action, "YSMU remote usage");
        thread.setDaemon(true);
        return thread;
    });
    private boolean batchInFlight;
    private boolean closed;
    private long lastBatch;

    RemoteUsageBuffer(NativeCacheIndex index) {
        this.index = Objects.requireNonNull(index);
    }

    synchronized void record(String container, long utcSeconds) {
        if (utcSeconds < 0) throw new IllegalArgumentException("Negative UTC seconds");
        Objects.requireNonNull(container);
        var previous = pending.get(container);
        if (!closed && (previous == null ? pending.size() < MAXIMUM_KEYS : utcSeconds > previous.utcSeconds())) {
            var trace = StorageTrace.current();
            pending.put(container, new Usage(utcSeconds, trace == null ? null : new StorageTrace.Origin(trace, true)));
        }
    }

    synchronized void tick(long now) {
        if (closed || batchInFlight
            || pending.isEmpty()
            || (pending.size() < BATCH_SIZE && now - lastBatch < PERIOD_NANOS)) return;
        var batch = new LinkedHashMap<String, Long>(BATCH_SIZE);
        var entries = pending.entrySet()
            .iterator();
        StorageTrace.Origin origin = null;
        while (entries.hasNext() && batch.size() < BATCH_SIZE) {
            var entry = entries.next();
            var value = entry.getValue();
            if (batch.isEmpty()) origin = value.trace();
            batch.put(entry.getKey(), value.utcSeconds());
            entries.remove();
        }
        lastBatch = now;
        batchInFlight = true;
        var trace = origin;
        try {
            writes.execute(() -> persist(batch, trace));
        } catch (RuntimeException | Error failure) {
            batchInFlight = false;
            throw failure;
        }
    }

    private void persist(Map<String, Long> batch, StorageTrace.Origin trace) {
        // A single transaction has a single trace owner even if the keys came from different requests.
        try (var ignored = StorageTrace.bind(trace)) {
            index.maxUsage(batch);
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.warn("Remote usage batch failed", failure);
        } finally {
            synchronized (this) {
                batchInFlight = false;
            }
        }
    }

    @Override
    public void close() {
        // ModelStorageInfra.java:286-302 closes the buffer, then drains the database before releasing registration.
        synchronized (this) {
            closed = true;
            pending.clear();
            writes.shutdown();
        }
        boolean interrupted = false;
        while (!writes.isTerminated()) {
            try {
                writes.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException cancelled) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread()
            .interrupt();
    }
}
