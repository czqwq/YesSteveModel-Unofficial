package com.fox.ysmu.perf;

import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.google.gson.GsonBuilder;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/** Offline JDK-only streaming analysis of accepted capture windows; never expands the whole recording. */
public final class PerformanceRecordingReport {
    // Must match PerformanceDebugProbe.SCENES. Never accept a partially recorded model.
    private static final List<String> SCENES = List.of("third_idle", "third_walk", "first_idle", "inventory", "catalog");
    private static long clientThreadId;

    private static final class Stats {
        long executionSamples, clientSamples, ysmuSamples, engineSamples;
        long allocationSamples, estimatedAllocationBytes, foldAllocationBytes, frames;
        long gcCount, gcPauseNanos, longestGcPauseNanos;
        final Map<String, Long> leafMethods = new TreeMap<>(), modMethods = new TreeMap<>();
        final Map<String, Long> allocationClasses = new TreeMap<>(), foldAllocationClasses = new TreeMap<>();
        final Map<String, Long> allocationMethods = new TreeMap<>(), threads = new TreeMap<>();
        final Map<String, Long> allModMethods = new TreeMap<>(), allAllocationModMethods = new TreeMap<>();

        void add(RecordedEvent event) {
            String type = event.getEventType().getName();
            if (type.equals("jdk.GarbageCollection")) {
                gcCount++;
                gcPauseNanos += event.getDuration("sumOfPauses").toNanos();
                longestGcPauseNanos = Math.max(longestGcPauseNanos, event.getDuration("longestPause").toNanos());
                return;
            }
            RecordedThread thread = event.getThread(type.equals("jdk.ExecutionSample") ? "sampledThread" : "eventThread");
            String threadName = thread == null ? "<none>" : thread.getJavaName();
            if (type.equals("jdk.ExecutionSample")) {
                executionSamples++;
                increment(threads, threadName, 1);
            }
            List<RecordedFrame> stack = event.getStackTrace() == null ? List.of() : event.getStackTrace().getFrames();
            String firstMod = null;
            boolean ysmu = false, engine = false, fold = false;
            for (RecordedFrame frame : stack) {
                String owner = frame.getMethod().getType().getName().replace('/', '.');
                String method = owner + "#" + frame.getMethod().getName();
                boolean ours = owner.startsWith("com.fox.ysmu.") || owner.startsWith("software.bernie.geckolib3.")
                    || owner.startsWith("com.eliotlash.");
                if (ours && firstMod == null) firstMod = method;
                ysmu |= ours;
                engine |= owner.startsWith("software.bernie.geckolib3.");
                fold |= method.equals("software.bernie.geckolib3.core.controller.AnimationController#foldChannel");
            }
            if (firstMod != null) {
                if (type.equals("jdk.ExecutionSample")) increment(allModMethods, firstMod, 1);
                else increment(allAllocationModMethods, firstMod, event.getLong("weight"));
            }
            // JFR can retain the pre-rename RFB-Main name. Match the thread id identified from Minecraft's stack.
            if (thread == null || thread.getJavaThreadId() != clientThreadId) return;
            if (type.equals("jdk.ExecutionSample")) {
                clientSamples++;
                if (ysmu) ysmuSamples++;
                if (engine) engineSamples++;
                if (!stack.isEmpty()) {
                    RecordedFrame leaf = stack.get(0);
                    increment(leafMethods, leaf.getMethod().getType().getName().replace('/', '.')
                        + "#" + leaf.getMethod().getName(), 1);
                }
                if (firstMod != null) increment(modMethods, firstMod, 1);
            } else if (type.equals("jdk.ObjectAllocationSample")) {
                allocationSamples++;
                long weight = event.getLong("weight");
                estimatedAllocationBytes += weight;
                String allocated = event.getClass("objectClass").getName().replace('/', '.');
                increment(allocationClasses, allocated, weight);
                if (firstMod != null) increment(allocationMethods, firstMod, weight);
                if (fold) {
                    foldAllocationBytes += weight;
                    increment(foldAllocationClasses, allocated, weight);
                }
            }
        }

        Map<String, Object> report() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("execution_samples_all_threads", executionSamples);
            result.put("client_execution_samples", clientSamples);
            result.put("client_ysmu_inclusive_samples", ysmuSamples);
            result.put("client_engine_inclusive_samples", engineSamples);
            result.put("client_allocation_samples", allocationSamples);
            result.put("client_estimated_allocation_bytes", estimatedAllocationBytes);
            result.put("measured_frames", frames);
            result.put("estimated_bytes_per_frame", frames == 0 ? null : estimatedAllocationBytes / (double) frames);
            result.put("fold_channel_estimated_allocation_bytes", foldAllocationBytes);
            result.put("gc_count", gcCount);
            result.put("gc_pause_ms", gcPauseNanos / 1e6);
            result.put("longest_gc_pause_ms", longestGcPauseNanos / 1e6);
            result.put("top_client_leaf_methods", top(leafMethods));
            result.put("top_client_mod_methods", top(modMethods));
            result.put("top_client_allocation_classes", top(allocationClasses));
            result.put("top_client_allocation_mod_methods", top(allocationMethods));
            result.put("top_all_thread_mod_methods", top(allModMethods));
            result.put("top_all_thread_allocation_mod_methods", top(allAllocationModMethods));
            result.put("fold_channel_allocation_classes", top(foldAllocationClasses));
            result.put("execution_threads", top(threads));
            return result;
        }
    }

    private record Window(String label, String model, String scene, long start, long end, Stats stats) {
        String name() { return model + "/" + scene; }
    }

    private record Range(Window window, Instant start, Instant end) {}

    public static void main(String[] args) throws Exception {
        int models = args.length > 3 ? Integer.parseInt(args[3]) : 3;
        if (models < 1) throw new IllegalArgumentException("Expected a positive performance model count");
        int expected = Math.multiplyExact(models, SCENES.size());
        List<Window> windows = new ArrayList<>();
        Stats aggregate = new Stats(), startup = new Stats();
        List<String> lines = Files.readAllLines(Path.of(args[1]), StandardCharsets.UTF_8);
        String currentModel = null;
        long previousEnd = 0;
        for (String line : lines.subList(1, lines.size())) {
            if (line.isBlank()) continue;
            String[] row = line.split("\t");
            int scene = windows.size() % SCENES.size();
            if (row.length != 13 || !row[0].equals("model" + windows.size() / SCENES.size())
                || !row[2].equals(SCENES.get(scene)) || row[1].isBlank()) {
                throw new IllegalArgumentException("Unexpected performance row: " + line);
            }
            if (scene == 0) currentModel = row[1];
            long start = Long.parseLong(row[3]), end = Long.parseLong(row[4]);
            Stats stats = new Stats();
            stats.frames = Long.parseLong(row[5]);
            if (!row[1].equals(currentModel) || stats.frames < 60 || start <= previousEnd || end <= start) {
                throw new IllegalArgumentException("Invalid capture window: " + line);
            }
            previousEnd = end;
            aggregate.frames += stats.frames;
            windows.add(new Window(row[0], row[1], row[2], start, end, stats));
        }
        if (windows.size() != expected) {
            throw new IllegalArgumentException("Expected all " + expected + " accepted windows, got " + windows.size());
        }
        Map<String, Object> timing = new LinkedHashMap<>();
        List<Range> ranges = align(Path.of(args[0]), windows, timing);
        Instant firstWindow = ranges.get(0).start;
        long events = 0;
        String cpu = "unknown";
        try (RecordingFile recording = new RecordingFile(Path.of(args[0]))) {
            while (recording.hasMoreEvents()) {
                RecordedEvent event = recording.readEvent();
                events++;
                String type = event.getEventType().getName();
                if (type.equals("jdk.CPUInformation")) cpu = event.getString("description").split("\n")[0];
                if (!type.equals("jdk.ExecutionSample") && !type.equals("jdk.ObjectAllocationSample")
                    && !type.equals("jdk.GarbageCollection")) continue;
                Instant time = event.getStartTime();
                if (time.isBefore(firstWindow)) startup.add(event);
                for (Range range : ranges) {
                    if (!time.isBefore(range.start) && time.isBefore(range.end)) {
                        range.window.stats.add(event);
                        aggregate.add(event);
                        break;
                    }
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("recording", args[0]);
        result.put("events_read", events);
        result.put("cpu", cpu);
        result.put("client_thread_id", clientThreadId);
        result.put("window_timing", timing);
        if (aggregate.clientSamples < 60) throw new IllegalStateException("Insufficient identified client samples");
        result.put("interpretation", "Execution samples are statistical on-CPU observations, not elapsed-time shares. "
            + "Allocation weights are statistical estimates, not exact bytes. Startup ends at the first measurement window; "
            + "it includes initial world setup/warmup. GC pause sums use JFR sumOfPauses, not concurrent collection duration.");
        result.put("startup", startup.report());
        result.put("measured_windows", aggregate.report());
        Map<String, Object> perWindow = new LinkedHashMap<>();
        for (Window window : windows) perWindow.put(window.name(), window.stats.report());
        result.put("scenes", perWindow);
        try (Writer out = Files.newBufferedWriter(Path.of(args[2]), StandardCharsets.UTF_8)) {
            new GsonBuilder().setPrettyPrinting().create().toJson(result, out);
        }
        System.out.println("JFR_REPORT windows=" + windows.size() + " events=" + events
            + " time_base=" + timing.get("time_base") + " output=" + args[2]);
    }

    // RecordingFile can return events from separate thread buffers out of order. Keep only the 2N
    // markers during the client-thread discovery pass and use their JFR instants for event membership.
    private static List<Range> align(Path path, List<Window> windows, Map<String, Object> timing) throws Exception {
        List<RecordedEvent> marks = new ArrayList<>();
        int expected = Math.multiplyExact(windows.size(), 2);
        boolean required = false;
        clientThreadId = -1;
        try (RecordingFile recording = new RecordingFile(path)) {
            while (recording.hasMoreEvents()) {
                RecordedEvent event = recording.readEvent();
                String type = event.getEventType().getName();
                if (type.equals(PerformanceWindowEvent.NAME)) {
                    if (marks.size() == expected) throw new IllegalStateException("Extra JFR window boundary");
                    marks.add(event);
                }
                if (type.equals("jdk.InitialSystemProperty") && "ysmu.captureJfrMarkers".equals(event.getString("key"))
                    && Boolean.parseBoolean(event.getString("value"))) required = true;
                if (clientThreadId >= 0 || !type.equals("jdk.ExecutionSample") || event.getStackTrace() == null) continue;
                for (RecordedFrame frame : event.getStackTrace().getFrames()) {
                    if (frame.getMethod().getType().getName().replace('/', '.').equals("net.minecraft.client.Minecraft")
                        && frame.getMethod().getName().equals("runGameLoop")) {
                        clientThreadId = event.getThread("sampledThread").getJavaThreadId();
                        break;
                    }
                }
            }
            if (marks.isEmpty() && !required) required = recording.readEventTypes().stream()
                .anyMatch(type -> type.getName().equals(PerformanceWindowEvent.NAME));
        }
        if (clientThreadId < 0) throw new IllegalStateException("No sampled Minecraft render thread found");
        timing.put("marker_count", marks.size());
        timing.put("expected_marker_count", expected);
        List<Range> ranges = new ArrayList<>();
        if (marks.isEmpty() && !required) {
            timing.put("time_base", "legacy_tsv_epoch_ms");
            timing.put("validation", "No JFR markers. Clock offset unknown. Legacy inclusive millisecond boundaries.");
            System.err.println("WARNING: legacy JFR without window markers. Wall-clock alignment is unverified.");
            for (Window w : windows) {
                ranges.add(new Range(w, Instant.ofEpochMilli(w.start), Instant.ofEpochMilli(w.end).plusMillis(1)));
            }
            return ranges;
        }
        if (marks.size() != expected) {
            throw new IllegalStateException("Expected " + expected + " JFR window boundaries, got " + marks.size());
        }
        marks.sort(Comparator.comparing(RecordedEvent::getStartTime));
        List<Map<String, Object>> offsets = new ArrayList<>();
        double maximum = 0;
        for (int i = 0; i < marks.size(); i++) {
            RecordedEvent mark = marks.get(i);
            Window w = windows.get(i / 2);
            boolean start = i % 2 == 0;
            if (!w.label.equals(mark.getString("label")) || !w.model.equals(mark.getString("model"))
                || !w.scene.equals(mark.getString("scene")) || mark.getBoolean("start") != start
                || mark.getLong("epoch_ms") != (start ? w.start : w.end)
                || mark.getThread() == null || mark.getThread().getJavaThreadId() != clientThreadId
                || i > 0 && !mark.getStartTime().isAfter(marks.get(i - 1).getStartTime())) {
                throw new IllegalStateException("Mismatched JFR boundary " + i + " for " + w.label + "/" + w.name());
            }
            if (start) continue;
            Instant from = marks.get(i - 1).getStartTime(), to = mark.getStartTime();
            ranges.add(new Range(w, from, to));
            double beginOffset = Duration.between(Instant.ofEpochMilli(w.start), from).toNanos() / 1e6;
            double endOffset = Duration.between(Instant.ofEpochMilli(w.end), to).toNanos() / 1e6;
            maximum = Math.max(maximum, Math.max(Math.abs(beginOffset), Math.abs(endOffset)));
            offsets.add(Map.of("label", w.label, "window", w.name(), "start_offset_ms", beginOffset,
                "end_offset_ms", endOffset, "wall_duration_ms", w.end - w.start,
                "jfr_duration_ms", Duration.between(from, to).toNanos() / 1e6));
        }
        timing.put("time_base", "jfr_window_markers");
        timing.put("validation", "Every ordered client-thread start/end matches the TSV label, model, scene and epoch_ms. "
            + "Event starts use [start, end). Offsets are JFR minus wall time. JFR GC durations remain unscaled.");
        timing.put("max_abs_offset_ms", maximum);
        timing.put("windows", offsets);
        return ranges;
    }

    private static void increment(Map<String, Long> counts, String name, long amount) {
        counts.merge(name, amount, Long::sum);
    }

    private static Map<String, Long> top(Map<String, Long> counts) {
        Map<String, Long> result = new LinkedHashMap<>();
        counts.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()))
            .limit(20).forEach(entry -> result.put(entry.getKey(), entry.getValue()));
        return result;
    }
}
