package com.fox.ysmu.model;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * One scan at a time; only the owner thread publishes the completed candidate.
 * Upstream: ReloadableModelCatalog.java:180-199 (BUSY admission), :255-278 (owner publication).
 * The port uses DeferredWork for the owner-thread handoff because its catalog has no owner tick of its own.
 */
public final class CatalogReload<T> {

    private final Executor worker;
    private final Consumer<Runnable> ownerQueue;
    private final AtomicReference<Job> active = new AtomicReference<>();

    private static final class Job {

        final Consumer<Runnable> owner;
        volatile Runnable completion;

        Job(Consumer<Runnable> owner) {
            this.owner = owner;
        }
    }

    public CatalogReload(Executor worker, Consumer<Runnable> ownerQueue) {
        this.worker = worker;
        this.ownerQueue = ownerQueue;
    }

    public boolean start(Supplier<T> prepare, Consumer<T> publish, Consumer<Throwable> failed) {
        return start(() -> {}, prepare, publish, failed);
    }

    public boolean start(Runnable admitted, Supplier<T> prepare, Consumer<T> publish, Consumer<Throwable> failed) {
        return start(admitted, prepare, publish, failed, ownerQueue);
    }

    /** The integrated server and the local scanner share one catalog and its busy gate, but drain different queues. */
    boolean start(Runnable admitted, Supplier<T> prepare, Consumer<T> publish, Consumer<Throwable> failed,
        Consumer<Runnable> owner) {
        Job job = new Job(owner);
        if (!active.compareAndSet(null, job)) {
            return false;
        }
        try {
            admitted.run();
            worker.execute(() -> {
                T candidate;
                try {
                    candidate = prepare.get();
                } catch (Throwable failure) {
                    finish(job, () -> failed.accept(failure));
                    return;
                }
                finish(job, () -> publish.accept(candidate));
            });
        } catch (RuntimeException failure) {
            finish(job, () -> failed.accept(failure));
        }
        return true;
    }

    private void finish(Job job, Runnable completion) {
        if (active.get() != job) {
            return;
        }
        job.completion = completion;
        if (active.get() != job) {
            job.completion = null;
            return;
        }
        job.owner.accept(() -> {
            Runnable action = job.completion;
            job.completion = null;
            if (active.get() != job || action == null) {
                return;
            }
            try {
                action.run();
            } finally {
                active.compareAndSet(job, null);
            }
        });
    }

    /** A stopped server must never publish a queued result into the next integrated server. */
    public void cancel() {
        Job job = active.getAndSet(null);
        if (job != null) {
            // A queued owner callback must not retain a stopped world's sender/candidate until the next world.
            job.completion = null;
        }
    }
}
