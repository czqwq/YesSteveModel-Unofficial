package com.fox.ysmu.perf;

import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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

    private record Window(String name, long start, long end, Stats stats) {}

    public static void main(String[] args) throws Exception {
        clientThreadId = findClientThread(Path.of(args[0]));
        List<Window> windows = new ArrayList<>();
        Stats aggregate = new Stats(), startup = new Stats();
        List<String> lines = Files.readAllLines(Path.of(args[1]), StandardCharsets.UTF_8);
        for (String line : lines.subList(1, lines.size())) {
            if (line.isBlank()) continue;
            String[] row = line.split("\t");
            Stats stats = new Stats();
            stats.frames = Long.parseLong(row[5]);
            aggregate.frames += stats.frames;
            windows.add(new Window(row[1] + "/" + row[2], Long.parseLong(row[3]), Long.parseLong(row[4]), stats));
        }
        if (windows.size() != 15) throw new IllegalArgumentException("Expected all 15 accepted windows, got " + windows.size());
        long firstWindow = windows.stream().mapToLong(Window::start).min().orElseThrow();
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
                long time = event.getStartTime().toEpochMilli();
                if (time < firstWindow) startup.add(event);
                for (Window window : windows) {
                    if (time >= window.start && time <= window.end) {
                        window.stats.add(event);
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
        if (aggregate.clientSamples < 60) throw new IllegalStateException("Insufficient identified client samples");
        result.put("interpretation", "Execution samples are statistical on-CPU observations, not elapsed-time shares. "
            + "Allocation weights are statistical estimates, not exact bytes. Startup ends at the first measurement window; "
            + "it includes initial world setup/warmup. GC pause sums use JFR sumOfPauses, not concurrent collection duration.");
        result.put("startup", startup.report());
        result.put("measured_windows", aggregate.report());
        Map<String, Object> perWindow = new LinkedHashMap<>();
        for (Window window : windows) perWindow.put(window.name, window.stats.report());
        result.put("scenes", perWindow);
        try (Writer out = Files.newBufferedWriter(Path.of(args[2]), StandardCharsets.UTF_8)) {
            new GsonBuilder().setPrettyPrinting().create().toJson(result, out);
        }
        System.out.println("JFR_REPORT windows=" + windows.size() + " events=" + events + " output=" + args[2]);
    }

    private static long findClientThread(Path path) throws Exception {
        try (RecordingFile recording = new RecordingFile(path)) {
            while (recording.hasMoreEvents()) {
                RecordedEvent event = recording.readEvent();
                if (!event.getEventType().getName().equals("jdk.ExecutionSample") || event.getStackTrace() == null) continue;
                for (RecordedFrame frame : event.getStackTrace().getFrames()) {
                    if (frame.getMethod().getType().getName().replace('/', '.').equals("net.minecraft.client.Minecraft")
                        && frame.getMethod().getName().equals("runGameLoop")) {
                        return event.getThread("sampledThread").getJavaThreadId();
                    }
                }
            }
        }
        throw new IllegalStateException("No sampled Minecraft render thread found");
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
