package com.fox.ysmu.data.selection;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.gui.overlay.DebugAnimationScreen;
import com.fox.ysmu.client.roaming.ClientRoamingKeys;
import com.fox.ysmu.diagnostics.SyncTrace;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.util.ModelIdUtil;

/**
 * Upstream capability/PendingRemoteReplay.java:14-111 and RemoteSyncBudget.java:8-31 (9f11443).
 * Each selected producer retains at most 64 syncs; the connection retains at most 4096. The 1.7.10
 * renderer shares animatables, so the real player EEP and model installation identify the consumer.
 */
public final class PendingRemoteReplay {

    private static final int PER_SELECTION = 64;
    private static final int PER_CONNECTION = 4096;
    private static final Map<Integer, Queue> BY_ENTITY = new HashMap<>();
    private static Object connection;
    private static WorldClient world;
    private static int pending;
    private static long dropped;

    /** PendingRemoteReplay.java:51-60,116-158. Coalesce only adjacent state changes after an event. */
    private static final class State implements Runnable {

        private final BiConsumer<Map<String, Double>, Boolean> apply;
        private final Map<String, Double> values = new LinkedHashMap<>();
        private boolean full;

        State(BiConsumer<Map<String, Double>, Boolean> apply) {
            this.apply = apply;
        }

        void merge(Map<String, Double> patch, boolean replace) {
            if (replace) {
                values.clear();
                full = true;
            }
            values.putAll(patch);
        }

        @Override
        public void run() {
            apply.accept(values, full);
        }
    }

    static final class Queue {

        final EntityPlayer owner;
        final long intent;
        final ResourceLocation model;
        final TraceContext trace;
        final ArrayDeque<Runnable> events = new ArrayDeque<>();
        int syncs;

        // ClientRoamingSession.java:245-262. An already installed model does not count as waiting for a tick.
        boolean offer(int connectionPending, boolean installed, Runnable event) {
            if (syncs >= PER_SELECTION || connectionPending >= PER_CONNECTION) {
                record(SyncTrace.Stage.DROP, 1, "budget");
                return false;
            }
            sync(event);
            record(SyncTrace.Stage.ACCEPT, 1, "accepted");
            if (!installed) record(SyncTrace.Stage.WAIT, 1, "matching-installation");
            return true;
        }

        void sync(Runnable event) {
            events.addLast(event);
            syncs++;
        }

        void drain(BooleanSupplier current) {
            while (!events.isEmpty()) {
                if (!current.getAsBoolean()) {
                    discard("selection-or-installation-retired");
                    return;
                }
                Runnable event = events.removeFirst();
                if (!(event instanceof State)) {
                    syncs--;
                    record(SyncTrace.Stage.DELIVER, 1, "replay");
                }
                event.run();
            }
        }

        void discard(String reason) {
            record(SyncTrace.Stage.DROP, syncs, reason);
            syncs = 0;
            events.clear();
        }

        private void record(SyncTrace.Stage stage, int count, String reason) {
            if (count != 0)
                SyncTrace.remote(trace, stage, count, owner == null ? -1 : owner.getEntityId(), intent, reason);
        }

        boolean installed() {
            return ClientRoamingKeys.isKnown(model) && ClientModelManager.isModelReady(ModelIdUtil.getMainId(model));
        }

        boolean selected(int entityId) {
            if (world == null || world.getEntityByID(entityId) != owner) return false;
            var info = ExtendedModelInfo.get(owner);
            return info != null && info.getSelectionIntent() == intent && model.equals(info.getModelId());
        }

        void state(Map<String, Double> values, boolean full, BiConsumer<Map<String, Double>, Boolean> apply) {
            if (events.peekLast() instanceof State tail) {
                tail.merge(values, full);
            } else {
                State state = new State(apply);
                state.merge(values, full);
                events.addLast(state);
            }
        }

        Queue(EntityPlayer owner, long intent, ResourceLocation model) {
            this(owner, intent, model, null);
        }

        Queue(EntityPlayer owner, long intent, ResourceLocation model, @Nullable TraceContext trace) {
            this.owner = owner;
            this.intent = intent;
            this.model = model;
            this.trace = trace;
        }
    }

    private PendingRemoteReplay() {}

    public static void enqueue(int entityId, long intent, ResourceLocation model, Runnable event) {
        enqueue(entityId, intent, model, (subject, trace) -> event.run());
    }

    public static void enqueue(int entityId, long intent, ResourceLocation model,
        BiConsumer<EntityPlayer, TraceContext> event) {
        observeConnection();
        if (connection == null || world == null || intent <= 0 || model == null) return;
        // ClientPlayerStateOwner.java:161-182 rejects retired selections before touching the active queue.
        if (!(world.getEntityByID(entityId) instanceof EntityPlayer subject)) return;
        var info = ExtendedModelInfo.get(subject);
        if (info == null || info.getSelectionIntent() != intent || !model.equals(info.getModelId())) {
            SyncTrace.remote(
                DebugAnimationScreen.syncTrace(subject),
                SyncTrace.Stage.DROP,
                1,
                entityId,
                intent,
                "selection-or-intent");
            return;
        }
        Queue queue = BY_ENTITY.get(entityId);
        if (queue == null || queue.owner != subject || queue.intent != intent || !queue.model.equals(model)) {
            if (queue != null) {
                pending -= queue.syncs;
                queue.discard("selection-replaced");
            }
            queue = new Queue(subject, intent, model, DebugAnimationScreen.syncTrace(subject));
            BY_ENTITY.put(entityId, queue);
        }
        var trace = queue.trace;
        if (queue.offer(pending, queue.installed(), () -> event.accept(subject, trace))) pending++;
        else dropped++;
    }

    /** Keep state after @sync in the same FIFO, without counting state batches against the sync event budget. */
    public static boolean deferState(EntityPlayer player, int key, long intent, Map<String, Double> values,
        boolean full, BiConsumer<Map<String, Double>, Boolean> apply) {
        observeConnection();
        Queue queue = BY_ENTITY.get(player.getEntityId());
        if (queue == null || queue.owner != player || queue.intent != intent) return false;
        // The selection can arrive before its model payload. Preserve event order using the committed intent.
        if (ClientRoamingKeys.isKnown(queue.model) && ClientRoamingKeys.keyFor(queue.model) != key) return false;
        ExtendedModelInfo info = ExtendedModelInfo.get(player);
        if (info == null || info.getSelectionIntent() != queue.intent || !queue.model.equals(info.getModelId()))
            return false;
        queue.state(values, full, apply);
        return true;
    }

    public static void tick() {
        observeConnection();
        Minecraft mc = Minecraft.getMinecraft();
        if (connection == null || mc.theWorld == null) {
            return;
        }
        List<Runnable> ready = new ArrayList<>();
        Iterator<Map.Entry<Integer, Queue>> queues = BY_ENTITY.entrySet()
            .iterator();
        while (queues.hasNext()) {
            Map.Entry<Integer, Queue> entry = queues.next();
            int entityId = entry.getKey();
            Queue queue = entry.getValue();
            if (!queue.selected(entityId)) {
                pending -= queue.syncs;
                queue.discard("selection-replaced");
                queues.remove();
                continue;
            }
            if (!queue.installed()) continue;
            queues.remove();
            pending -= queue.syncs;
            // ClientRoamingSession.java:282-310. A callback can retire the remaining inputs in this FIFO.
            ready.add(
                () -> queue.drain(
                    () -> world == mc.theWorld && connection == mc.getNetHandler()
                        && queue.owner != mc.thePlayer
                        && queue.selected(entityId)
                        && queue.installed()));
        }
        for (Runnable event : ready) {
            event.run();
        }
    }

    private static void observeConnection() {
        Minecraft mc = Minecraft.getMinecraft();
        Object current = mc.getNetHandler();
        if (current != connection) {
            clearPending();
            dropped = 0;
            connection = current;
            world = mc.theWorld;
        } else if (world != mc.theWorld) {
            // Upstream ClientPlayerStateOwner releases entity-owned replay inputs when its ClientLevel changes.
            // 1.7.10 keeps the network handler across dimension respawns, so WorldClient is the matching lifetime.
            clearPending();
            world = mc.theWorld;
        }
    }

    private static void clearPending() {
        for (var queue : BY_ENTITY.values()) queue.discard("selection-retired");
        BY_ENTITY.clear();
        pending = 0;
    }

    public static int pendingSyncs() {
        return pending;
    }

    public static long droppedSyncs() {
        return dropped;
    }
}
