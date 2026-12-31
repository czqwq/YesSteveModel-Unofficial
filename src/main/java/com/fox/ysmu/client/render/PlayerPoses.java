package com.fox.ysmu.client.render;

import java.lang.ref.WeakReference;
import java.util.EnumMap;
import java.util.Set;
import java.util.function.Supplier;

import javax.annotation.Nullable;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;

import com.fox.ysmu.api.rendering.BonePoseView;

import software.bernie.geckolib3.core.processor.IBone;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * Upstream PlayerPoseSource.java:23-34 and PlayerPoses.java:183-234. The shared 1.7 renderer
 * keeps the pre-offset bones in the owning animation session in place of native geometry.
 * This lets an animation skip a tick without picking up a different player's shared skeleton.
 */
public final class PlayerPoses {

    private Slots slots;

    public enum Source {

        WORLD(RenderContext.NONE),
        INVENTORY(RenderContext.inventoryPass()),
        PAPER_DOLL(RenderContext.paperDollPass()),
        SHADOW(RenderContext.SHADOW);

        public final RenderContext context;

        Source(RenderContext context) {
            this.context = context;
        }
    }

    public static Source select(RenderContext pass, boolean localFirstPerson, boolean extra, boolean shadow) {
        if (pass.offScreen() || pass.firstPersonMod()) return null;
        if (pass.inventory()) return Source.INVENTORY;
        if (pass.paperDoll()) return extra ? Source.PAPER_DOLL : Source.WORLD;
        if (pass.irisShadow()) return localFirstPerson && shadow ? Source.SHADOW : Source.WORLD;
        return pass.level() ? Source.WORLD : null;
    }

    public Slots slots(EntityPlayer player, GeoModel model, ResourceLocation texture) {
        if (slots == null || !slots.matches(player, model, texture)) {
            clear();
            slots = new Slots(player, model, texture);
        }
        return slots;
    }

    /** EntityRenderOutputs.java:50-62. A read must never create or replace a player's installation. */
    @Nullable
    public BonePoseView previousModelState(EntityPlayer player, GeoModel model, ResourceLocation texture) {
        var current = installed(player, model, texture);
        return current == null ? null : current.previousModelState();
    }

    @Nullable
    public Slots installed(EntityPlayer player, GeoModel model, ResourceLocation texture) {
        return slots != null && slots.matches(player, model, texture) ? slots : null;
    }

    /** Offscreen preparation can avoid borrowing the shared model entirely on a skipped frame. */
    public boolean needsWorldSample(EntityPlayer player, GeoModel model, ResourceLocation texture, float partialTick) {
        return slots == null || !slots.matches(player, model, texture)
            || slots.rate.request(player, partialTick)
            || !slots.outputs.containsKey(Source.WORLD)
            || PlayerPhysicsSession.landed(player, partialTick);
    }

    public void countRender(EntityPlayer player) {
        if (slots != null && slots.player.get() == player) slots.rate.countRender();
    }

    public void releaseUnloaded(World world) {
        if (slots == null) return;
        var player = slots.player.get();
        if (world == null || player == null
            || player.worldObj != world
            || player.isDead
            || world.getEntityByID(player.getEntityId()) != player) clear();
    }

    public void releaseGeometry(Set<IBone> bones) {
        if (slots == null) return;
        for (var root : slots.model.topLevelBones) {
            if (bones.contains(root)) {
                clear();
                return;
            }
        }
    }

    public void clear() {
        if (slots != null) slots.release();
        slots = null;
    }

    public record Head(float pitch, float yaw) {}

    private record Output(ModelPoseSnapshot pose, Head head, long frame) {}

    public static final class Slots {

        private final WeakReference<EntityPlayer> player;
        private final GeoModel model;
        private final ResourceLocation texture;
        private final EnumMap<Source, Output> outputs = new EnumMap<>(Source.class);
        private final AnimationFrameRate rate = new AnimationFrameRate();
        private WorldPose world;

        private Slots(EntityPlayer player, GeoModel model, ResourceLocation texture) {
            this.player = new WeakReference<>(player);
            this.model = model;
            this.texture = texture;
        }

        private boolean matches(EntityPlayer player, GeoModel model, ResourceLocation texture) {
            return this.player.get() == player && this.model == model && this.texture.equals(texture);
        }

        /**
         * EntityAnimation.java:184-197,345-356 and PlayerPoses.java:82-94. An observation may
         * evaluate a separate source without consuming a pending world tick.
         */
        public Head begin(Source source, RenderContext pass, EntityPlayer player, float partialTick,
            Supplier<Head> angles) {
            boolean pending = rate.request(player, partialTick);
            boolean main = source == Source.WORLD;
            boolean landing = main && PlayerPhysicsSession.landed(player, partialTick);
            if (!landing && (!main || !pending)) {
                if (main) return restoreWorld(pass, angles, PlayerPhysicsSession.frameId());
                Head sameFrame = reuse(source);
                if (sameFrame != null) return sameFrame;
            }
            // EntityAnimation.java:352. A fresh evaluation also starts with its own uncoded bones.
            // Other owners may have overwritten channels this animation leaves untouched.
            Output previous = outputs.get(source);
            if (previous != null) previous.pose.apply();
            return null;
        }

        public Head reuse(Source source) {
            Output output = outputs.get(source);
            if (output == null || output.frame != PlayerPhysicsSession.frameId()) return null;
            output.pose.apply();
            return output.head;
        }

        /**
         * Upstream client/entity/PlayerPoseSource.java:23-34 shares the world pose by default.
         * CustomHumanoidEntity.java:56-105 adds the draw event's angles to the uncoded bones.
         * The 1.7 HUD mirrors yaw in RenderUtil.renderPlayerEntity, so its angles are draw-local
         * even when the world pose was sampled this frame.
         */
        Head restoreWorld(RenderContext pass, Supplier<Head> angles, long frame) {
            Output previous = outputs.get(Source.WORLD);
            if (previous == null) return null;
            previous.pose.apply();
            if (pass.paperDoll()) return angles.get();
            if (previous.frame == frame) return previous.head;
            Head head = angles.get();
            outputs.put(Source.WORLD, new Output(previous.pose, head, frame));
            return head;
        }

        public void publish(Source source, Head head) {
            if (source == Source.WORLD || rate.initial()) rate.ticked();
            if (source == Source.INVENTORY) return;
            Output old = outputs
                .put(source, new Output(ModelPoseSnapshot.capture(model), head, PlayerPhysicsSession.frameId()));
            if (old != null) old.pose.release();
        }

        /**
         * PlayerPoses.java:204-221. The restore snapshot precedes code offsets and physics. The completed
         * output includes both. A shared 1.7 HUD borrows WORLD with draw-local mirrored angles (restoreWorld).
         */
        public void complete(Source source, RenderContext pass) {
            if (source != Source.WORLD || pass.paperDoll()) return;
            if (world == null) world = new WorldPose(model);
            world.extract();
        }

        @Nullable
        public BonePoseView previousModelState() {
            return world == null ? null : world.borrow();
        }

        /** ModelBuiltins.java:77-108. No complete WORLD output yet means a zero pivot. */
        public double bonePivot(String name, char axis) {
            return world == null ? 0 : world.bonePivot(name, axis);
        }

        private void release() {
            if (world != null) world.invalidate();
            world = null;
            for (Output output : outputs.values()) output.pose.release();
            outputs.clear();
        }
    }
}
