package com.fox.ysmu.model;

import java.util.Locale;

/** Immutable scan observation; upstream CatalogScanProgress.java:3-11 preserves unknown totals during discovery. */
public record ReloadProgress(Mode mode, Phase phase, int processed, int total, int reused, int loaded,
    long elapsedMillis) {

    public enum Mode {

        FULL,
        FAST;

        public static Mode parse(String value) {
            return valueOf(value.toUpperCase(Locale.ROOT));
        }

        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum Phase {
        IDLE,
        VALIDATING,
        DISCOVERING,
        PROCESSING,
        FINALIZING,
        COMPLETE,
        FAILED,
        CANCELLED
    }

    public boolean active() {
        return phase == Phase.VALIDATING || phase == Phase.DISCOVERING
            || phase == Phase.PROCESSING
            || phase == Phase.FINALIZING;
    }

    public String phaseKey() {
        return "message.yes_steve_model.model.reload.phase." + phase.name()
            .toLowerCase(Locale.ROOT);
    }
}
