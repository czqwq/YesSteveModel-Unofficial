package com.fox.ysmu.client.animation.molang;

import java.util.ArrayList;
import java.util.List;

import com.fox.ysmu.diagnostics.TraceContext;

public final class PlayerEventBufferCheck {
    public static void run() {
        run(null);
    }

    public static void run(TraceContext trace) {
        var buffer = new PlayerEventBuffer();
        List<Integer> output = new ArrayList<>();
        buffer.enqueue(new double[] { 1 }, trace);
        buffer.enqueue(new double[] { 2 }, trace);
        buffer.finish(true, () -> true, (values, context) -> {
            if (context != trace) throw new AssertionError("event context lost");
            output.add((int) values[0]);
            if (values[0] == 1) buffer.enqueue(new double[] { 3 }, context);
            buffer.finish(true, () -> true, (v, t) -> { throw new AssertionError("nested drain"); }, v -> {});
        }, v -> output.add(-(int) v[0]));
        if (!output.equals(List.of(1, -1, 2, -2, 3, -3))) throw new AssertionError(output);

        output.clear();
        buffer.enqueue(new double[0], trace);
        buffer.finish(true, () -> true, (v, context) -> {
            if (output.size() >= 64) throw new AssertionError("unbounded recursive sync");
            output.add(1);
            buffer.enqueue(v, context);
        }, v -> {});
        if (output.size() != 64) throw new AssertionError("budget");
        output.clear();
        buffer.enqueue(new double[0], trace);
        buffer.finish(false, () -> true, (v, t) -> output.add(1), v -> output.add(2));
        buffer.enqueue(new double[0], trace);
        buffer.enqueue(new double[0], trace);
        buffer.finish(true, output::isEmpty, (v, t) -> output.add(3), v -> output.add(4));
        if (!output.equals(List.of(3))) throw new AssertionError("retired producer " + output);
        buffer.finish(true, () -> true, (v, t) -> output.add(5), v -> output.add(6));
        if (output.size() != 1) throw new AssertionError("pending sync after retirement");

        var failure = new IllegalArgumentException("dispatch failed");
        buffer.enqueue(new double[0], trace);
        buffer.enqueue(new double[0], trace);
        buffer.enqueue(new double[0], trace == null ? null : trace.withGui());
        try {
            buffer.finish(true, () -> true, (v, t) -> { throw failure; }, v -> output.add(7));
            throw new AssertionError("lost dispatch failure");
        } catch (IllegalArgumentException ex) {
            if (ex != failure) throw ex;
        }
        buffer.enqueue(new double[0], trace);
        buffer.finish(true, () -> true, (v, t) -> output.add(8), v -> output.add(9));
        if (!output.equals(List.of(3, 8, 9))) throw new AssertionError("failed drain retained entries " + output);
    }
}
