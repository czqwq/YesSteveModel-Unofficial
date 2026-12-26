package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.storage.DerivedStorageWork.CommitGate;
import com.fox.ysmu.model.storage.DerivedStorageWork.Outcome;
import com.fox.ysmu.model.storage.DerivedStorageWork.Snapshot;
import com.fox.ysmu.model.storage.DerivedStorageWork.Work;

/** dev-1.20 DerivedStorageWorkTest.java:14-132,172-255. Exercise the queue independently of file and JNI setup. */
public final class DerivedStorageWorkCheck {

    private static int checks;

    private DerivedStorageWorkCheck() {}

    public static void main(String[] args) throws Exception {
        startup();
        capacityAndTrace();
        cancellation();
        shutdown(false);
        shutdown(true);
        outcomes();
        System.out.println("DERIVED_STORAGE_WORK_RESULT pass=" + checks + " fail=0");
    }

    private static void startup() throws Exception {
        var attempts = new AtomicInteger();
        var failure = new IllegalThreadStateException("rejected worker");
        try (var queue = new DerivedStorageWork(1, task -> switch (attempts.getAndIncrement()) {
            case 0 -> throw failure;
            case 1 -> rejectedThread(task, failure);
            default -> new Thread(task);
        })) {
            var inputs = new QueuedInput();
            check(attempts.get() == 0, "lazy worker");
            for (int i = 0; i < 2; i++) {
                try {
                    queue.submit(inputs);
                    throw new AssertionError("startup failure hidden");
                } catch (IllegalThreadStateException expected) {
                    check(expected == failure, "startup failure propagated");
                }
                check(queue.snapshot().equals(new Snapshot(0, 0, 0, 0, 0, false)), "admission rolled back");
                check(inputs.discards.get() == 0, "caller retains rejected input");
            }
            var job = queue.submit(gate -> gate.commit(() -> {}));
            queue.awaitIdle();
            check(job.outcome() == Outcome.SUCCEEDED && attempts.get() == 3, "new submission recovers");
        }
        var rejected = new DerivedStorageWork(1, task -> rejectedThread(task, failure));
        try {
            rejected.submit(new QueuedInput());
            throw new AssertionError("rejected start accepted");
        } catch (IllegalThreadStateException expected) {
            check(expected == failure, "start rejected before immediate close");
        }
        CompletableFuture.runAsync(rejected::close).get(5, TimeUnit.SECONDS);
        check(rejected.snapshot().equals(new Snapshot(0, 0, 0, 0, 0, true)), "no unstarted worker to join");
    }

    private static Thread rejectedThread(Runnable task, RuntimeException failure) {
        return new Thread(task) {
            @Override
            public synchronized void start() {
                throw failure;
            }
        };
    }

    private static void capacityAndTrace() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        var observed = new AtomicReference<StorageTrace.Origin>();
        var next = new AtomicInteger(1);
        try (var queue = new DerivedStorageWork()) {
            try {
                StorageTrace.Origin origin;
                try (var binding = StorageTrace.batch(ResourceTrace.current())) {
                    origin = StorageTrace.capture();
                    queue.submit(gate -> {
                        worker.set(Thread.currentThread());
                        observed.set(StorageTrace.capture());
                        entered.countDown();
                        hold(release);
                        gate.commit(() -> {});
                    });
                }
                check(entered.await(5, TimeUnit.SECONDS), "first job started");
                check(observed.get() == origin && origin.batch(), "submission trace preserved");
                check(worker.get().isDaemon() && worker.get().getPriority() < Thread.NORM_PRIORITY, "worker policy");
                for (int i = 1; i < 16; i++) {
                    int sequence = i;
                    check(queue.submit(gate -> {
                        if (Thread.currentThread() != worker.get() || StorageTrace.capture() != null
                            || next.getAndIncrement() != sequence) throw new IOException("worker, trace or order");
                        gate.commit(() -> {});
                    }) != null, "admitted queued job " + sequence);
                }
                var rejected = new QueuedInput();
                check(queue.snapshot().jobs() == 16 && queue.submit(rejected) == null, "sixteen includes active work");
                check(rejected.discards.get() == 0, "full queue leaves rejected input with caller");
            } finally {
                release.countDown();
            }
            queue.awaitIdle();
            check(queue.snapshot().equals(new Snapshot(0, 16, 0, 0, 0, false)), "single FIFO worker, no stale trace");
            worker.get().join(5000);
            check(!worker.get().isAlive(), "worker exits when drained");
            var restarted = queue.submit(gate -> gate.commit(() -> {}));
            queue.awaitIdle();
            check(restarted.outcome() == Outcome.SUCCEEDED, "next submission starts another worker");
        }
    }

    private static void cancellation() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var effects = new AtomicInteger();
        var input = new QueuedInput();
        try (var queue = new DerivedStorageWork(2)) {
            try {
                var active = queue.submit(gate -> {
                    entered.countDown();
                    hold(release);
                    gate.commit(effects::incrementAndGet);
                });
                check(entered.await(5, TimeUnit.SECONDS), "active borrow started");
                var queued = queue.submit(input);
                check(active.cancel() && !active.cancel(), "cancel active once");
                check(queue.snapshot().jobs() == 2 && queue.submit(input) == null, "active input still borrowed");
                check(queued.cancel() && !queued.cancel() && input.discards.get() == 1, "discard queued input once");
                check(queue.snapshot().jobs() == 1, "only queued capacity released");
                check(queue.submit(gate -> {
                    if (Thread.currentThread().isInterrupted()) throw new IOException("stale interrupt");
                    gate.commit(() -> {});
                }) != null, "queued slot reusable");
            } finally {
                release.countDown();
            }
            queue.awaitIdle();
            check(effects.get() == 0, "cancelled gate cannot publish");
            check(queue.snapshot().equals(new Snapshot(0, 1, 0, 2, 0, false)), "cancelled jobs released");
        }
    }

    private static void shutdown(boolean claimed) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var input = new QueuedInput();
        var interrupted = new AtomicBoolean();
        var effects = new AtomicInteger();
        var queue = new DerivedStorageWork(3);
        CompletableFuture<Boolean> closing;
        try {
            var first = queue.submit(gate -> {
                if (!claimed) {
                    entered.countDown();
                    hold(release);
                    interrupted.set(Thread.currentThread().isInterrupted());
                }
                gate.commit(() -> {
                    if (claimed) {
                        entered.countDown();
                        hold(release);
                        interrupted.set(Thread.currentThread().isInterrupted());
                    }
                    effects.incrementAndGet();
                });
            });
            check(entered.await(5, TimeUnit.SECONDS), "blocked at the requested side of commit");
            var cleanup = new IllegalStateException("failed input cleanup");
            var broken = CompletableFuture.supplyAsync(() -> queue.submit(new QueuedInput() {
                @Override
                public void discarded() {
                    throw cleanup;
                }
            })).get(5, TimeUnit.SECONDS);
            check(broken != null, "admission independent of active I/O");
            var second = queue.submit(input);
            if (claimed) check(!first.cancel(), "claimed replacement wins cancellation");
            closing = CompletableFuture.supplyAsync(() -> {
                Thread.currentThread().interrupt();
                queue.close();
                return Thread.interrupted();
            });
            check(input.discarded.await(5, TimeUnit.SECONDS), "shutdown discards pending input");
            check(broken.failure() == cleanup && broken.outcome() == Outcome.SHUTDOWN, "bad cleanup isolated");
            check(queue.snapshot().closed() && queue.submit(input) == null, "admission sealed");
            check(!closing.isDone() && queue.snapshot().jobs() == 1, "shutdown waits for active input");
            check(second.outcome() == Outcome.SHUTDOWN && input.discards.get() == 1, "queued shutdown once");
            check(first.outcome() == (claimed ? null : Outcome.SHUTDOWN), "only claimed replacement can finish");
        } finally {
            release.countDown();
        }
        check(closing.get(5, TimeUnit.SECONDS), "close restores the caller's interrupt");
        queue.close();
        check(interrupted.get() == !claimed, "shutdown interrupts only before commit");
        check(effects.get() == (claimed ? 1 : 0), "only claimed replacement published");
        check(queue.snapshot().equals(new Snapshot(0, claimed ? 1 : 0, 0, 0, claimed ? 2 : 3, true)), "closed idle");
    }

    private static void outcomes() throws Exception {
        var failure = new IOException("failed replacement");
        try (var queue = new DerivedStorageWork()) {
            var failed = queue.submit(gate -> gate.commit(() -> { throw failure; }));
            var retired = new AtomicReference<CommitGate>();
            var skipped = queue.submit(retired::set);
            var committed = queue.submit(gate -> {
                gate.commit(() -> {});
                throw new IllegalStateException("failed cleanup after publication");
            });
            queue.awaitIdle();
            check(failed.outcome() == Outcome.FAILED && failed.failure() == failure, "failure recorded");
            check(skipped.outcome() == Outcome.FAILED, "no commit means failure");
            try {
                retired.get().commit(() -> { throw new AssertionError("retired gate published"); });
                throw new AssertionError("retired gate accepted");
            } catch (IOException expected) {
                check(skipped.failure() == null, "late commit cannot rewrite a terminal outcome");
            }
            check(committed.outcome() == Outcome.SUCCEEDED && !committed.cancel(), "success survives cleanup");
            check(queue.snapshot().equals(new Snapshot(0, 1, 2, 0, 0, false)), "each outcome counted once");
        }
    }

    private static class QueuedInput implements Work {

        private final CountDownLatch discarded = new CountDownLatch(1);
        private final AtomicInteger discards = new AtomicInteger();

        @Override
        public void run(CommitGate gate) {
            throw new AssertionError("rejected or discarded input executed");
        }

        @Override
        public void discarded() {
            discards.incrementAndGet();
            discarded.countDown();
        }
    }

    /** Simulate a native borrow that finishes after interruption. Bound the wait even on a broken implementation. */
    private static void hold(CountDownLatch latch) throws IOException {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    if (!latch.await(15, TimeUnit.SECONDS)) throw new IOException("release timed out");
                    return;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
    }
}
