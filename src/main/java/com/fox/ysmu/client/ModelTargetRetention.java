package com.fox.ysmu.client;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

import javax.annotation.Nullable;

import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;

import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.util.ModelIdUtil;

/**
 * ModelRenderTargetCache.java:131-156,416-469,587-617. A binding represents one consumer, including
 * pending demand. The 1.7 loader publishes a whole model at once, so the lease covers all of its parts.
 * Only the client tick may remove engine resources. Closing a binding merely queues an unused target.
 */
public final class ModelTargetRetention {

    static final ModelTargetRetention INSTANCE = new ModelTargetRetention();

    ModelTargetRetention() {}

    private final Map<ResourceLocation, Entry> targets = new HashMap<>();
    private final Map<ResourceLocation, Entry> unused = new LinkedHashMap<>(16, 0.75F, true);
    private final Map<Entity, Binding> requests = new IdentityHashMap<>();

    private static final class Entry {

        final ResourceLocation id;
        final ResourceLocation mainId;
        int consumers;
        boolean published;

        Entry(ResourceLocation id) {
            this.id = id;
            this.mainId = ModelIdUtil.getMainId(id);
        }
    }

    /** Reusable by GUI objects across refreshes and by an entity until its requested target changes. */
    public static final class Binding implements AutoCloseable {

        private final ModelTargetRetention owner;
        private Entry current;
        private boolean delivered;

        public Binding() {
            this(INSTANCE);
        }

        Binding(ModelTargetRetention owner) {
            this.owner = owner;
        }

        /** Avoid re-creating the parent id every frame for already bound body models. */
        public void bindMain(ResourceLocation mainId) {
            synchronized (owner) {
                if (current != null && current.mainId.equals(mainId) && owner.targets.get(current.id) == current)
                    return;
                bind(ModelIdUtil.getParentModelId(mainId));
            }
        }

        public void bind(@Nullable ResourceLocation modelId) {
            synchronized (owner) {
                if (current != null) {
                    if (current.id.equals(modelId) && owner.targets.get(modelId) == current) return;
                    owner.release(current);
                    current = null;
                }
                if (modelId != null) {
                    current = owner.targets.computeIfAbsent(modelId, Entry::new);
                    delivered = false;
                    current.consumers++;
                    owner.unused.remove(modelId);
                }
            }
        }

        /**
         * ModelRenderTargetCache.java:735-768 and EntityModelDemand.java:360-376. A ready lease records
         * its first successful installation. Probes, pending requests and fallback draws cannot consume it.
         */
        public void recordDelivery(ResourceLocation drawn) {
            synchronized (owner) {
                if (delivered || current == null
                    || !current.published
                    || !(current.id.equals(drawn) || current.mainId.equals(drawn))
                    || owner.targets.get(current.id) != current
                    || !ClientModelManager.isModelReady(current.id)) return;
                delivered = true;
                var container = ClientModelManager.remoteContainer(current.id);
                if (container != null) GlobalCache.recordUsage(container);
            }
        }

        @Override
        public void close() {
            bind(null);
        }
    }

    /** The requested model and the still-applied model may differ while the replacement is loading. */
    public static void request(Entity entity, @Nullable ResourceLocation modelId) {
        synchronized (INSTANCE) {
            if (modelId == null) {
                Binding previous = INSTANCE.requests.remove(entity);
                if (previous != null) previous.close();
            } else {
                INSTANCE.requests.computeIfAbsent(entity, ignored -> new Binding())
                    .bind(modelId);
            }
        }
    }

    public static void requestMain(Entity entity, @Nullable ResourceLocation mainId) {
        synchronized (INSTANCE) {
            if (mainId == null) request(entity, null);
            else INSTANCE.requests.computeIfAbsent(entity, ignored -> new Binding())
                .bindMain(mainId);
        }
    }

    /** First-person and sub-entity draws use their requested binding directly. */
    public static void recordDelivery(Entity entity, ResourceLocation drawn) {
        synchronized (INSTANCE) {
            var binding = INSTANCE.requests.get(entity);
            if (binding != null) binding.recordDelivery(drawn);
        }
    }

    synchronized void releaseRemovedEntities(@Nullable World world) {
        requests.entrySet()
            .removeIf(request -> {
                Entity entity = request.getKey();
                if (world != null && !entity.isDead
                    && entity.worldObj == world
                    && world.getEntityByID(entity.getEntityId()) == entity) return false;
                request.getValue()
                    .close();
                return true;
            });
    }

    private void release(Entry entry) {
        if (--entry.consumers != 0 || targets.get(entry.id) != entry) return;
        if (entry.published) unused.put(entry.id, entry);
        else targets.remove(entry.id);
    }

    synchronized void publish(ResourceLocation modelId) {
        Entry entry = targets.computeIfAbsent(modelId, Entry::new);
        entry.published = true;
        if (entry.consumers == 0) unused.put(modelId, entry);
    }

    synchronized void retire(ResourceLocation modelId) {
        targets.remove(modelId);
        unused.remove(modelId);
    }

    synchronized void clear() {
        targets.clear();
        unused.clear();
        requests.clear();
    }

    synchronized boolean inUse(ResourceLocation modelId) {
        Entry entry = targets.get(modelId);
        return entry != null && entry.consumers > 0;
    }

    /** A terminal geometry publication may still be installing animations. Leave that bundle intact until ready. */
    synchronized void evictUnused(int limit, Predicate<ResourceLocation> ready, Consumer<ResourceLocation> release) {
        if (limit < 0) throw new IllegalStateException("Unused model target limit cannot be negative");
        if (unused.size() <= limit) return;
        // Pending animation work does not count towards the ready budget and cannot block newer targets.
        int count = 0;
        for (ResourceLocation id : unused.keySet()) {
            if (ready.test(id)) count++;
        }
        var iterator = unused.entrySet()
            .iterator();
        while (count > limit && iterator.hasNext()) {
            var eldest = iterator.next();
            ResourceLocation id = eldest.getKey();
            if (!ready.test(id)) continue;
            Entry entry = eldest.getValue();
            iterator.remove();
            if (targets.remove(id, entry)) release.accept(id);
            count--;
        }
    }
}
