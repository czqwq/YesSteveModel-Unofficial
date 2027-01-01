package com.fox.ysmu.perf;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parser/formatter for the fixed lines produced by {@code ServerModelManager.scanPhaseReport(boolean)}.
 * <p>
 * Production only emits the measurements; this class lives in the port-review source set because it is benchmark
 * presentation, not game code. The accepted shapes are:
 *
 * <pre>
 * timing totalMs=... prepareCatalogMs=... ...
 * counts sources=... models=... ...
 * phase createDirs 1              (only with the detailed report)
 * </pre>
 *
 * Keys are stable and values contain no whitespace, so a benchmark script can split on spaces and {@code =}.
 */
public final class ScanPhaseProfile {

    /** Default table rows: the phases that explain a cold/hot difference without printing the full detail. */
    private static final String[] SUMMARY_PHASES = { "total", "prepareCatalog", "scan", "publish", "prune",
        "clearCaches", "builtinExtract", "builtinVerify", "rebuild", "indexBegin", "scanWork", "discovery", "capture",
        "processing", "indexCommit", "taskMax" };

    private final Map<String, String> timing = new LinkedHashMap<>();
    private final Map<String, String> counts = new LinkedHashMap<>();
    private final Map<String, Long> phases = new LinkedHashMap<>();

    private ScanPhaseProfile() {}

    public static ScanPhaseProfile parse(String report) {
        ScanPhaseProfile profile = new ScanPhaseProfile();
        if (report == null || report.isEmpty()) {
            return profile;
        }
        for (String line : report.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("timing ")) {
                profile.parseValues(line.substring(7), profile.timing, true);
            } else if (line.startsWith("counts ")) {
                profile.parseValues(line.substring(7), profile.counts, false);
            } else if (line.startsWith("phase ")) {
                String[] parts = line.substring(6)
                    .split(" ");
                if (parts.length == 2) {
                    try {
                        profile.phases.put(parts[0], Long.parseLong(parts[1]));
                    } catch (NumberFormatException ignored) {
                        // A malformed line is skipped: the benchmark summary is still useful.
                    }
                }
            }
        }
        return profile;
    }

    private void parseValues(String values, Map<String, String> target, boolean timingValues) {
        for (String field : values.split(" ")) {
            int separator = field.indexOf('=');
            if (separator <= 0) {
                continue;
            }
            String key = field.substring(0, separator);
            String value = field.substring(separator + 1);
            target.put(key, value);
            if (!timingValues) {
                continue;
            }
            // Mirror the millisecond timing fields into the phase map so the table can use one lookup shape.
            if (key.endsWith("Ms") && key.length() > 2) {
                try {
                    phases.put(key.substring(0, key.length() - 2), Long.parseLong(value));
                } catch (NumberFormatException ignored) {
                    // Keep the raw timing value; only the table loses this row.
                }
            }
        }
    }

    /** Prints the summary lines and, when requested, every phase row with the benchmark run label. */
    public static void print(String run, String report, boolean detailed) {
        ScanPhaseProfile profile = parse(report);
        if (profile.timing.isEmpty() && profile.counts.isEmpty()) {
            return;
        }
        System.out.println("SCAN_PHASES " + run + " timing " + join(profile.timing));
        System.out.println("SCAN_PHASES " + run + " counts " + join(profile.counts));
        if (!detailed) {
            return;
        }
        for (Map.Entry<String, Long> phase : profile.phases.entrySet()) {
            System.out.println("SCAN_PHASE " + run + " " + phase.getKey() + " " + phase.getValue());
        }
    }

    /** Prints a cold/hot comparison table. Detailed mode includes every phase, default mode the summary rows. */
    public static void printTable(ScanPhaseProfile cold, ScanPhaseProfile hot, boolean detailed) {
        List<String> keys = new ArrayList<>();
        if (detailed) {
            keys.addAll(cold.phases.keySet());
            for (String key : hot.phases.keySet()) {
                if (!keys.contains(key)) {
                    keys.add(key);
                }
            }
        }
        for (String key : SUMMARY_PHASES) {
            if (!keys.contains(key)) {
                keys.add(key);
            }
        }
        for (String key : keys) {
            Long coldValue = cold.value(key);
            Long hotValue = hot.value(key);
            if (coldValue == null && hotValue == null) {
                continue;
            }
            long coldMs = coldValue == null ? 0L : coldValue;
            long hotMs = hotValue == null ? 0L : hotValue;
            System.out.println(
                "SCAN_PHASE_TABLE phase=" + key
                    + " coldMs=" + coldMs
                    + " hotMs=" + hotMs
                    + " deltaMs=" + (hotMs - coldMs));
        }
    }

    private Long value(String key) {
        Long phase = phases.get(key);
        if (phase != null) {
            return phase;
        }
        String count = counts.get(key + "Ms");
        if (count == null && "taskMax".equals(key)) {
            count = counts.get("taskMaxMs");
        }
        if (count == null) {
            return null;
        }
        try {
            return Long.parseLong(count);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String join(Map<String, String> values) {
        StringBuilder text = new StringBuilder(256);
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (text.length() > 0) {
                text.append(' ');
            }
            text.append(entry.getKey())
                .append('=')
                .append(entry.getValue());
        }
        return text.toString();
    }
}
