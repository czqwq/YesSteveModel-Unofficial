package com.fox.ysmu.data;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import javax.annotation.Nullable;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.projectile.EntityArrow;
import net.minecraft.entity.projectile.EntityFireball;
import net.minecraft.entity.projectile.EntityFishHook;
import net.minecraft.entity.projectile.EntityThrowable;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.network.RuntimePermissionPublication.WorldUse;
import com.fox.ysmu.util.IProjectileModelArrow;

/**
 * EntityModelInfoCapability.java:25-54,73-111. An assignment lives with its exact entity instance.
 * The client and the integrated server must never share a mutable entry via the numeric entity id.
 */
public final class VehicleModelStates {

    private VehicleModelStates() {}

    public interface Host {

        @Nullable
        State ysmu$getAssignment();

        void ysmu$setAssignment(@Nullable State value);
    }

    public static final class State {

        private final EntityModelSnapshot snapshot;
        private final UUID ownerId;
        private Map<String, Double> roaming;
        private final WorldUse use;

        public State(EntityModelSnapshot snapshot, @Nullable UUID ownerId) {
            this(snapshot, ownerId, new WorldUse());
        }

        private State(EntityModelSnapshot snapshot, @Nullable UUID ownerId, WorldUse use) {
            this.snapshot = snapshot;
            this.ownerId = ownerId;
            this.roaming = snapshot.roaming();
            this.use = use;
        }

        public EntityModelSnapshot snapshot() {
            return snapshot;
        }

        public ResourceLocation getModelId() {
            return snapshot.resource();
        }

        @Nullable
        public UUID getOwnerId() {
            return ownerId;
        }

        public Map<String, Double> roaming() {
            return roaming;
        }

        /**
         * VehicleAnimatableCapability.java:51-63 merges the matching passenger's exports into this selection.
         * Dismounting ends projection, while the last values remain with the vehicle.
         */
        public void adoptRoamingChanges(UUID passenger, Map<String, Double> values) {
            if (ownerId == null || !ownerId.equals(passenger)
                || values == roaming
                || values.isEmpty()
                || roaming.entrySet()
                    .containsAll(values.entrySet()))
                return;
            var merged = new LinkedHashMap<>(roaming);
            merged.putAll(values);
            roaming = Collections.unmodifiableMap(merged);
        }

        public WorldUse use() {
            return use;
        }
    }

    @Nullable
    public static State get(Entity entity) {
        return entity instanceof Host host ? host.ysmu$getAssignment() : null;
    }

    public static void assign(Entity entity, @Nullable EntityModelSnapshot snapshot, @Nullable UUID owner) {
        if (!(entity instanceof Host host) || entity instanceof EntityPlayer) return;
        var previous = host.ysmu$getAssignment();
        // ProjectileAnimatableCapability.java:29-37 and VehicleAnimatableCapability.java:33-41.
        // Another FULL for the same selection replaces the values without losing its installed use.
        State next = snapshot == null ? null
            : previous != null && snapshot.samePublication(previous.snapshot) ? new State(snapshot, owner, previous.use)
                : new State(snapshot, owner);
        host.ysmu$setAssignment(next);
        if (entity instanceof IProjectileModelArrow arrow && entity.worldObj != null && !entity.worldObj.isRemote)
            arrow.ysmu$setProjectileModelId(snapshot == null ? "" : snapshot.model());
    }

    /** EntityRenderDispatcherMixin.java:32-44. 1.7 has no common Projectile base class carrying an owner. */
    public static boolean isProjectile(Entity entity) {
        return entity instanceof EntityArrow || entity instanceof EntityThrowable
            || entity instanceof EntityFireball
            || entity instanceof EntityFishHook;
    }

    private static String tag(Entity entity) {
        return isProjectile(entity) ? "ysmu_projectile" : "ysmu_vehicle";
    }

    public static void write(Entity entity, NBTTagCompound parent) {
        State state = get(entity);
        if (state == null || entity.worldObj == null || entity.worldObj.isRemote) return;
        var data = new NBTTagCompound();
        state.snapshot.write(data);
        if (state.ownerId != null) {
            data.setLong("owner_most", state.ownerId.getMostSignificantBits());
            data.setLong("owner_least", state.ownerId.getLeastSignificantBits());
        }
        parent.setTag(tag(entity), data);
    }

    public static void read(Entity entity, NBTTagCompound parent) {
        if (entity.worldObj == null || entity.worldObj.isRemote || entity instanceof EntityPlayer) return;
        String key = tag(entity);
        if (!parent.hasKey(key, 10) && get(entity) == null) return;
        var data = parent.getCompoundTag(key);
        UUID owner = data.hasKey("owner_most", 4) && data.hasKey("owner_least", 4)
            ? new UUID(data.getLong("owner_most"), data.getLong("owner_least"))
            : null;
        assign(entity, EntityModelSnapshot.read(data), owner);
    }
}
