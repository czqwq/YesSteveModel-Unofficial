package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.concurrent.ThreadFactory;

import javax.annotation.Nullable;

import com.fox.ysmu.diagnostics.StorageTrace;

/**
 * Port of dev-1.20 model/storage/DerivedStorageWork.java:10-285. A cancelled operation keeps its inputs and its
 * place in the limit until it returns. Work must never close this owner or wait for the owner thread.
 */
public final class DerivedStorageWork implements AutoCloseable {

    public static final int DEFAULT_MAXIMUM_JOBS = 16;

    private final int maximumJobs;
    private final ThreadFactory threadFactory;
    private final ArrayDeque<Job> pending;
    private Thread worker;
    private Job running;
    private boolean closed;
    private int jobs;
    private long succeeded;
    private long failed;
    private long cancelled;
    private long shutdown;

    public DerivedStorageWork() {
        this(DEFAULT_MAXIMUM_JOBS);
    }

    public DerivedStorageWork(int maximumJobs) {
        this(maximumJobs, task -> new Thread(task, "YSMU Derived Storage"));
    }

    DerivedStorageWork(int maximumJobs, ThreadFactory threadFactory) {
        if (maximumJobs <= 0) throw new IllegalArgumentException("Derived storage job limit must be positive");
        this.maximumJobs = maximumJobs;
        this.threadFactory = Objects.requireNonNull(threadFactory);
        pending = new ArrayDeque<>(maximumJobs);
    }

    /** A full or closed queue returns null. The caller retains its inputs on rejection or worker startup failure. */
    public synchronized @Nullable Job submit(Work work) {
        Objects.requireNonNull(work, "work");
        if (closed || jobs == maximumJobs) return null;
        Thread starting = null;
        if (worker == null) {
            starting = threadFactory.newThread(this::run);
            // DerivedStorageWork.java:73-75 uses native BELOW_NORMAL. Match YSMU's Java preview worker policy.
            starting.setPriority(Thread.NORM_PRIORITY - 1);
            starting.setDaemon(true);
        }
        var job = new Job(work);
        pending.addLast(job);
        jobs++;
        if (starting != null) {
            worker = starting;
            try {
                starting.start();
            } catch (RuntimeException | Error failure) {
                worker = null;
                pending.removeLast();
                release(job);
                throw failure;
            }
        }
        return job;
    }

    private void run() {
        boolean drained = false;
        try {
            while (true) {
                final Job job;
                synchronized (this) {
                    job = pending.pollFirst();
                    if (job == null) {
                        worker = null;
                        drained = true;
                        notifyAll();
                        return;
                    }
                    running = job;
                }
                try (var binding = StorageTrace.bind(job.trace)) {
                    job.work.run(replacement -> commit(job, replacement));
                } catch (IOException | RuntimeException failure) {
                    synchronized (this) {
                        if (job.outcome == null) {
                            job.failure = failure;
                            finish(job, Outcome.FAILED);
                        }
                    }
                } finally {
                    synchronized (this) {
                        if (job.outcome == null) finish(job, Outcome.FAILED);
                        running = null;
                        release(job);
                    }
                    Thread.interrupted();
                }
            }
        } finally {
            if (!drained) {
                synchronized (this) {
                    seal();
                    worker = null;
                    notifyAll();
                }
            }
        }
    }

    private void commit(Job job, Replacement replacement) throws IOException {
        synchronized (this) {
            if (job.outcome != null || closed || job.committing)
                throw new IOException("Derived storage commit capability has retired");
            job.committing = true;
        }
        // The claimed replacement wins cancellation. Keep its I/O outside the admission monitor.
        boolean committed = false;
        try {
            replacement.run();
            committed = true;
        } finally {
            synchronized (this) {
                job.committing = false;
                if (committed) finish(job, Outcome.SUCCEEDED);
                if (closed) Thread.currentThread()
                    .interrupt();
            }
        }
    }

    private void finish(Job job, Outcome outcome) {
        job.outcome = outcome;
        switch (outcome) {
            case SUCCEEDED -> succeeded++;
            case FAILED -> failed++;
            case CANCELLED -> cancelled++;
            case SHUTDOWN -> shutdown++;
        }
    }

    private void release(Job job) {
        job.work = null;
        jobs--;
        notifyAll();
    }

    private void discard(Job job) {
        try {
            job.work.discarded();
        } catch (RuntimeException failure) {
            // GlobalCache closes its 1.7 indexes after this owner. A bad cleanup must not strand those handles.
            job.failure = failure;
        } finally {
            release(job);
        }
    }

    private void seal() {
        closed = true;
        while (!pending.isEmpty()) {
            var job = pending.removeFirst();
            finish(job, Outcome.SHUTDOWN);
            discard(job);
        }
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(jobs, succeeded, failed, cancelled, shutdown, closed);
    }

    /** Process owners and verification only. Resource preparation never waits for optional persistence. */
    public synchronized void awaitIdle() throws InterruptedException {
        while (jobs != 0) wait();
    }

    @Override
    public void close() {
        boolean interrupted = false;
        synchronized (this) {
            seal();
            if (running != null && running.outcome == null && !running.committing) finish(running, Outcome.SHUTDOWN);
            if (worker != null && (running == null || !running.committing)) worker.interrupt();
            while (worker != null) {
                try {
                    wait();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) Thread.currentThread()
            .interrupt();
    }

    public enum Outcome {
        SUCCEEDED,
        FAILED,
        CANCELLED,
        SHUTDOWN
    }

    public record Snapshot(int jobs, long succeeded, long failed, long cancelled, long shutdown, boolean closed) {}

    // AtomicSharedCache.java:370-378. YSMU's GlobalCache owns file replacement, so the queue exposes the two callbacks.
    @FunctionalInterface
    public interface CommitGate {

        void commit(Replacement replacement) throws IOException;
    }

    @FunctionalInterface
    public interface Replacement {

        void run() throws IOException;
    }

    @FunctionalInterface
    public interface Work {

        /** Prepare and validate the output first. Only the final atomic replacement belongs inside the gate. */
        void run(CommitGate gate) throws IOException;

        /** Releases queued inputs that will never enter run. Must not block or re-enter the owner. */
        default void discarded() {}
    }

    public final class Job {

        private final StorageTrace.Origin trace = StorageTrace.capture();
        private Work work;
        private boolean committing;
        private Outcome outcome;
        private Throwable failure;

        private Job(Work work) {
            this.work = work;
        }

        public @Nullable Outcome outcome() {
            synchronized (DerivedStorageWork.this) {
                return outcome;
            }
        }

        public @Nullable Throwable failure() {
            synchronized (DerivedStorageWork.this) {
                return failure;
            }
        }

        public boolean cancel() {
            synchronized (DerivedStorageWork.this) {
                if (outcome != null || committing) return false;
                finish(this, Outcome.CANCELLED);
                if (pending.remove(this)) discard(this);
                else worker.interrupt();
                return true;
            }
        }
    }
}
