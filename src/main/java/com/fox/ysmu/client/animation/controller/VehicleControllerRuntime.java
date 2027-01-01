package com.fox.ysmu.client.animation.controller;

import java.util.List;

import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.ActiveAnimation;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.Frame;

/** VehicleControllerCollection.java:28-45. Coded and authored branches share one ordered list of slots. */
public final class VehicleControllerRuntime {

    private VehicleControllerRuntime() {}

    public static final class VehicleState {

        final boolean inWater;
        final boolean onGround;
        final boolean hasRide;
        final boolean moving;

        public VehicleState(boolean inWater, boolean onGround, boolean hasRide, boolean moving) {
            this.inWater = inWater;
            this.onGround = onGround;
            this.hasRide = hasRide;
            this.moving = moving;
        }

        public static VehicleState of(Entity entity) {
            double speed = Math.sqrt(entity.motionX * entity.motionX + entity.motionZ * entity.motionZ);
            return new VehicleState(entity.isInWater(), entity.onGround, entity.riddenByEntity != null, speed > 0.05D);
        }
    }

    public static List<ActiveAnimation> getActiveAnimationEntries(int entityId, ResourceLocation animId,
        double ageInTicks, VehicleState state) {
        try (Frame frame = ProjectileControllerRuntime
            .begin(entityId, animId, ClientModelManager.animationStoreFor(animId), ageInTicks)) {
            return getActiveAnimationEntries(frame, state);
        }
    }

    public static List<ActiveAnimation> getActiveAnimationEntries(Frame frame, VehicleState state) {
        frame.parallel("vehicle", "pre_parallel");
        frame.slot("vehicle.pre_main", null, false);
        frame.slot("vehicle.main", state.inWater ? "water" : state.onGround ? "ground" : "fly", false);
        frame.slot("vehicle.move", state.moving ? "forward" : "idle", false);
        // VehicleOriginController.java:57-69 requires one of two 1.20-specific aircraft providers.
        frame.slot("vehicle.ride", state.hasRide ? "has_ride" : "not_ride", false);
        frame.slot("vehicle.post_main", null, false);
        frame.parallel("vehicle", "parallel");
        return frame.poses;
    }

    public static void cleanupEntity(int entityId) {
        ProjectileControllerRuntime.cleanupEntity(entityId);
    }

    public static void clear() {
        ProjectileControllerRuntime.clear();
    }
}
