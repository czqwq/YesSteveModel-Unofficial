package com.fox.ysmu.model.format;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.ysmu;

/**
 * Discover first, then process with bounded workers. Upstream ReloadableModelCatalog.java:347-355,433-458.
 * Scanner completion tasks are barriers: modern registration must precede this port's legacy fallback.
 * Static scanners need a worker-local collector on 1.7.10; without one their public entry points still run directly.
 */
public final class ModelScanWork {

    public record Counts(int processed, int total, int reused) {}

    private record Task(Path source, Runnable action) {}

    private static final ThreadLocal<ModelScanWork> CURRENT = new ThreadLocal<>();
    private final List<Task> tasks = new ArrayList<>();
    private final Map<Path, Integer> remaining = new HashMap<>();
    private final Set<Path> reused;
    private Path currentSource;
    private boolean discovering = true;

    private ModelScanWork() {
        this(ConcurrentHashMap.newKeySet());
    }

    private ModelScanWork(Set<Path> reused) {
        this.reused = reused;
    }

    public static void submit(Path source, Runnable action) {
        ModelScanWork work = CURRENT.get();
        if (work == null || !work.discovering) {
            action.run();
            return;
        }
        Path key = source == null ? null
            : source.toAbsolutePath()
                .normalize();
        work.tasks.add(new Task(key, action));
        if (key != null) work.remaining.merge(key, 1, Integer::sum);
    }

    public static void reused() {
        ModelScanWork work = CURRENT.get();
        if (work != null && work.currentSource != null) work.reused.add(work.currentSource);
    }

    public static void execute(Runnable discover, Consumer<Counts> observer) {
        if (CURRENT.get() != null) throw new IllegalStateException("Nested model discovery");
        ModelScanWork work = new ModelScanWork();
        CURRENT.set(work);
        try {
            discover.run();
            work.discovering = false;
            int total = work.remaining.size();
            int processed = 0;
            observer.accept(new Counts(0, total, 0));
            int cpuWorkers = Math.max(
                2,
                Math.min(
                    8,
                    Runtime.getRuntime()
                        .availableProcessors() * 3
                        / 4));
            // Legacy JSON export is specific to this port. Limit concurrent decoded graphs on small heaps.
            int memoryWorkers = (int) Math.max(
                1,
                Runtime.getRuntime()
                    .maxMemory() / (512L * 1024 * 1024));
            int workerCount = Math.min(Config.MODEL_SCAN_WORKERS, Math.min(cpuWorkers, memoryWorkers));
            ExecutorService executor = Executors.newFixedThreadPool(workerCount, action -> {
                Thread thread = new Thread(action, "YSMU catalog scan");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            });
            long started = System.nanoTime();
            CompletionService<Task> completion = new ExecutorCompletionService<>(executor);
            try {
                for (int begin = 0; begin < work.tasks.size();) {
                    Task first = work.tasks.get(begin);
                    if (first.source() == null) {
                        run(first);
                        begin++;
                        continue;
                    }
                    int end = begin;
                    int count = 0;
                    while (end < work.tasks.size() && work.tasks.get(end)
                        .source() != null) {
                        Task task = work.tasks.get(end++);
                        Runnable wrapped = ServerModelManager.modelScanWorker(() -> {
                            ModelScanWork child = new ModelScanWork(work.reused);
                            child.discovering = false;
                            child.currentSource = task.source();
                            CURRENT.set(child);
                            try {
                                run(task);
                            } finally {
                                CURRENT.remove();
                            }
                        });
                        completion.submit(wrapped, task);
                        count++;
                    }
                    // 评审 13：按完成顺序报告进度。任务仍先全部提交，组屏障仍等整组结束；只是慢包不再挡住
                    // 已完成的快包进度反馈。
                    for (int i = 0; i < count; i++) {
                        Task task = awaitNext(completion);
                        if (work.remaining.merge(task.source(), -1, Integer::sum) == 0) processed++;
                        observer.accept(new Counts(processed, total, work.reused.size()));
                    }
                    begin = end;
                }
            } finally {
                executor.shutdown();
                boolean interrupted = false;
                while (!executor.isTerminated()) {
                    try {
                        executor.awaitTermination(1, TimeUnit.SECONDS);
                    } catch (InterruptedException failure) {
                        interrupted = true;
                    }
                }
                if (interrupted) Thread.currentThread()
                    .interrupt();
            }
            ysmu.LOG.info(
                "[YSMU-SCAN] sources={} workers={} reused={} elapsedMs={}",
                total,
                workerCount,
                work.reused.size(),
                (System.nanoTime() - started) / 1_000_000L);
        } finally {
            CURRENT.remove();
        }
    }

    private static void run(Task task) {
        long started = System.nanoTime();
        try {
            task.action()
                .run();
        } catch (Exception | LinkageError failure) {
            ysmu.LOG.warn("Failed to process model source {}; continuing scan", task.source(), failure);
        } finally {
            long millis = (System.nanoTime() - started) / 1_000_000L;
            if (task.source() != null && millis >= 1000)
                ysmu.LOG.info("[YSMU-SCAN] source={} elapsedMs={}", task.source(), millis);
        }
    }

    private static Task awaitNext(CompletionService<Task> completion) {
        try {
            Future<Task> task = completion.take();
            return task.get();
        } catch (InterruptedException failure) {
            Thread.currentThread()
                .interrupt();
            throw new IllegalStateException("Interrupted model scan", failure);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Error error) throw error;
            throw new IllegalStateException("Model scan worker failed", failure.getCause());
        }
    }
}
