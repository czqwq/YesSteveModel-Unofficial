package com.fox.ysmu.data.selection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.diagnostics.TraceContext;

/** Drive the same FIFO as S2CMolangSync using an explicit installation lifetime. */
public final class RemoteSyncTraceCheck {

    private RemoteSyncTraceCheck() {}

    public static void run(TraceContext trace) {
        var model = new ResourceLocation("ysmu", "sync");
        var queue = new PendingRemoteReplay.Queue(null, 42, model, trace);
        var replay = new ArrayList<String>();
        queue.offer(0, false, () -> replay.add("first"));
        queue.state(Map.of("a", 1.0), false, (patch, full) -> replay.add(patch.toString()));
        queue.state(Map.of("a", 2.0), false, (patch, full) -> replay.add("duplicate"));
        queue.offer(1, true, () -> replay.add("second"));
        queue.drain(() -> true);
        if (!replay.equals(List.of("first", "{a=2.0}", "second")) || queue.syncs != 0)
            throw new AssertionError("replay order " + replay);

        queue.offer(0, true, () -> replay.add("retire"));
        queue.state(Map.of("a", 3.0), false, (patch, full) -> replay.add("retired-state"));
        queue.offer(1, true, () -> replay.add("retired-sync"));
        queue.drain(() -> replay.size() < 4);
        if (replay.size() != 4 || queue.syncs != 0 || !queue.events.isEmpty())
            throw new AssertionError("retired installation " + replay);

        Runnable unused = () -> { throw new AssertionError("retired sync"); };
        if (queue.offer(4096, true, unused)) throw new AssertionError("connection budget");
        for (int i = 0; i < 64; i++) {
            if (!queue.offer(i, true, unused)) throw new AssertionError("early rejection " + i);
        }
        if (queue.offer(64, true, unused)) throw new AssertionError("selection budget");
        queue.discard("selection-retired");
        queue.discard("selection-retired");
        if (queue.syncs != 0 || !queue.events.isEmpty()) throw new AssertionError("discard");
    }
}
