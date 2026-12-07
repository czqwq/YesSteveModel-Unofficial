package com.fox.ysmu.model.format;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import com.fox.ysmu.ysmu;

/**
 * Discover first, then process in the existing scanner order. Upstream ReloadableModelCatalog.java:422-458.
 * Static scanners need a worker-local collector on 1.7.10; without one their public entry points still run directly.
 */
public final class ModelScanWork {
    public record Counts(int processed, int total, int reused) {}

    private record Task(Path source, Runnable action) {}

    private static final ThreadLocal<ModelScanWork> CURRENT = new ThreadLocal<>();
    private final List<Task> tasks = new ArrayList<>();
    private final Map<Path, Integer> remaining = new HashMap<>();
    private final Set<Path> reused = new HashSet<>();
    private Path currentSource;
    private boolean discovering = true;

    private ModelScanWork() {}

    public static void submit(Path source, Runnable action) {
        ModelScanWork work = CURRENT.get();
        if (work == null || !work.discovering) {
            action.run();
            return;
        }
        Path key = source == null ? null : source.toAbsolutePath().normalize();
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
            for (Task task : work.tasks) {
                work.currentSource = task.source();
                try {
                    task.action().run();
                } catch (Exception | LinkageError failure) {
                    // The original cache step isolates malformed sources; processing after discovery keeps that rule.
                    ysmu.LOG.warn("Failed to process model source {}; continuing scan", task.source(), failure);
                }
                if (task.source() != null && work.remaining.merge(task.source(), -1, Integer::sum) == 0) processed++;
                observer.accept(new Counts(processed, total, work.reused.size()));
            }
        } finally {
            CURRENT.remove();
        }
    }
}
