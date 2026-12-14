package com.fox.ysmu.data.selection;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.util.ModelIdUtil;

/**
 * Upstream capability/PendingRemoteReplay.java:19-105 and RemoteSyncBudget.java:8-31 (81509d78).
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

    private static final class Queue {

        final long intent;
        final ResourceLocation model;
        final ArrayDeque<Runnable> events = new ArrayDeque<>();

        Queue(long intent, ResourceLocation model) {
            this.intent = intent;
            this.model = model;
        }
    }

    private PendingRemoteReplay() {}

    public static void enqueue(int entityId, long intent, ResourceLocation model, Runnable event) {
        observeConnection();
        if (connection == null || intent < 0 || model == null) {
            return;
        }
        Queue queue = BY_ENTITY.get(entityId);
        if (queue == null || queue.intent != intent || !queue.model.equals(model)) {
            if (queue != null) {
                pending -= queue.events.size();
            }
            queue = new Queue(intent, model);
            BY_ENTITY.put(entityId, queue);
        }
        if (queue.events.size() >= PER_SELECTION || pending >= PER_CONNECTION) {
            dropped++;
            return;
        }
        queue.events.addLast(event);
        pending++;
    }

    public static void tick() {
        observeConnection();
        Minecraft mc = Minecraft.getMinecraft();
        if (connection == null || mc.theWorld == null) {
            return;
        }
        java.util.List<Runnable> ready = new java.util.ArrayList<>();
        Iterator<Map.Entry<Integer, Queue>> queues = BY_ENTITY.entrySet()
            .iterator();
        while (queues.hasNext()) {
            Map.Entry<Integer, Queue> entry = queues.next();
            Entity entity = mc.theWorld.getEntityByID(entry.getKey());
            Queue queue = entry.getValue();
            if (!(entity instanceof EntityPlayer player)) {
                continue;
            }
            ExtendedModelInfo info = ExtendedModelInfo.get(player);
            if (info == null) {
                continue;
            }
            if (info.getSelectionIntent() != queue.intent || !queue.model.equals(info.getModelId())) {
                pending -= queue.events.size();
                queues.remove();
                continue;
            }
            if (!ClientModelManager.isModelReady(ModelIdUtil.getMainId(queue.model))) {
                continue;
            }
            queues.remove();
            pending -= queue.events.size();
            while (!queue.events.isEmpty()) {
                ready.add(queue.events.removeFirst());
            }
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
