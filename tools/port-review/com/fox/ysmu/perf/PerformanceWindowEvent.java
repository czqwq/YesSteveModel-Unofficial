package com.fox.ysmu.perf;

import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timestamp;

/** Isolated runClient25 helper. Only the returned wall timestamp is written to the capture TSV. */
@Name(PerformanceWindowEvent.NAME)
@Enabled(true)
@StackTrace(false)
public final class PerformanceWindowEvent extends Event {
    static final String NAME = "ysmu.PerformanceWindowBoundary";

    public String label;
    public String model;
    public String scene;
    public boolean start;
    @Timestamp(Timestamp.MILLISECONDS_SINCE_EPOCH)
    public long epoch_ms;

    public static long mark(String label, String model, String scene, boolean start) {
        var event = new PerformanceWindowEvent();
        if (!event.isEnabled()) throw new IllegalStateException("JFR performance window markers are disabled");
        event.label = label;
        event.model = model;
        event.scene = scene;
        event.start = start;
        event.epoch_ms = System.currentTimeMillis();
        event.commit();
        return event.epoch_ms;
    }
}
