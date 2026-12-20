package com.fox.ysmu.client.animation.molang;

import java.util.ArrayDeque;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import javax.annotation.Nullable;

import com.fox.ysmu.diagnostics.SyncTrace;
import com.fox.ysmu.diagnostics.TraceContext;

/** PlayerEventBuffer.java:68-105. Recursive sync handlers append to the same bounded delivery queue. */
final class PlayerEventBuffer {

    private static final int MAX_LOCAL_SYNCS = 64;
    private final ArrayDeque<Delivery> deliveries = new ArrayDeque<>();
    private int accepted;
    private boolean draining;

    void enqueue(double[] values, @Nullable TraceContext trace) {
        SyncTrace.event(trace, SyncTrace.Stage.TRIGGER, 1);
        if (accepted == MAX_LOCAL_SYNCS) {
            SyncTrace.event(trace, SyncTrace.Stage.LOCAL_DROP, 1);
            return;
        }
        deliveries.addLast(new Delivery(values, trace));
        accepted++;
    }

    void finish(boolean successful, BooleanSupplier installed, BiConsumer<double[], TraceContext> dispatch,
        Consumer<double[]> send) {
        if (accepted == 0 || draining) return;
        draining = true;
        try {
            if (!successful) return;
            Delivery next;
            while (installed.getAsBoolean() && (next = deliveries.pollFirst()) != null) {
                SyncTrace.event(next.trace, SyncTrace.Stage.LOCAL_DELIVER, 1);
                dispatch.accept(next.values, next.trace);
                if (installed.getAsBoolean()) send.accept(next.values);
            }
        } finally {
            draining = false;
            accepted = 0;
            Delivery dropped;
            while ((dropped = deliveries.pollFirst()) != null)
                SyncTrace.event(dropped.trace, SyncTrace.Stage.LOCAL_DROP, 1);
        }
    }

    private record Delivery(double[] values, @Nullable TraceContext trace) {}
}
