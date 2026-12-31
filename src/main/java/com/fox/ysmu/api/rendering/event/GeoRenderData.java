package com.fox.ysmu.api.rendering.event;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import javax.annotation.Nullable;

import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.ResourceLocation;

import org.joml.Matrix4f;

import com.fox.ysmu.client.render.AppliedModelRegistry;

import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.geo.PhysicsRenderRoot;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.model.provider.data.EntityModelData;
import software.bernie.geckolib3.geo.RiderPose;
import software.bernie.geckolib3.geo.YsmRenderType;
import software.bernie.geckolib3.geo.render.built.GeoLocator;

/**
 * Draw-scoped portion of YSM 9f11443 geckolib3/geo/GeoRenderData.java:7-12,30-41.
 * The 1.7.10 event owns a live, shared skeleton. Resolve locator poses after any listener edits.
 */
public final class GeoRenderData {

    /** GeoRenderData.java:14-41. Identity tokens are compared by reference. */
    public final Object owner;
    public final Object installation;
    public final Object physicsSample;
    public final PhysicsRenderRoot physicsRoot;
    public final EntityModelData animationData;
    public final GeoModelState modelState;
    /** Texture chosen for this body draw, including any renderer override. */
    @Nullable
    public final ResourceLocation texture;
    public final boolean renderLayersFirst;
    public final RenderContext ctx;
    public final float widthScale;
    public final float heightScale;
    public final float partialTicks;

    GeoRenderData(DrawBones draw, float width, float height, float partialTicks, @Nullable YsmRenderType type,
        boolean renderLayersFirst, RenderContext ctx, EntityLivingBase target, GeoModel model,
        AnimationEvent<?> predicate) {
        this.owner = target;
        this.installation = target == null || predicate == null ? null : AppliedModelRegistry.installed(target, model);
        this.physicsSample = predicate == null ? null : predicate.physicsSample();
        this.physicsRoot = predicate != null && ctx.observesWorldPhysics() ? predicate.physicsRoot() : null;
        var extra = predicate == null ? null : predicate.getExtraData();
        this.animationData = extra != null && !extra.isEmpty() && extra.get(0) instanceof EntityModelData data
            ? data : null;
        this.modelState = new GeoModelState(draw, type != null && type.isBlend());
        this.texture = type == null ? null : type.getTexture();
        this.renderLayersFirst = renderLayersFirst;
        this.ctx = ctx;
        this.widthScale = width;
        this.heightScale = height;
        this.partialTicks = partialTicks;
    }

    /** YSM geckolib3/geo/animated/GeoModelState.java:78-102,121-205, using the event's JOML pose. */
    public static final class GeoModelState {

        private final DrawBones draw;

        private final boolean translucent;

        private GeoModelState(DrawBones draw, boolean translucent) {
            this.draw = draw;
            this.translucent = translucent;
        }

        /** GeoModelState.java:108-110. The fixed-function renderer carries this choice in YsmRenderType. */
        public boolean hasTranslucentVertices() {
            draw.checkOpen();
            return translucent;
        }

        public boolean isValid() {
            return draw.isOpen();
        }

        /** Model-space seat before the rider's yaw and mounting offset. */
        @Nullable
        public Matrix4f passengerPose(int seat) {
            return RiderPose.locatorPose(
                draw.model()
                    .passengerBone(seat));
        }

        public int locatorGroupSize(GeoLocator locator) {
            return activePoses(locator).size();
        }

        /**
         * Supply the event's pose or poseStack matrix. Each callback receives the original matrix
         * composed with one active locator, in model order. The matrix is restored on return or throw.
         */
        public void visitLocatorGroup(GeoLocator locator, Matrix4f pose, Consumer<Matrix4f> visitor) {
            visit(activePoses(locator), pose, visitor);
        }

        /** An empty group runs the default transform and then the visitor once, in the same scope. */
        public void visitLocatorGroupOrDefault(GeoLocator locator, Matrix4f pose, Consumer<Matrix4f> visitor,
            Consumer<Matrix4f> applyDefaultPose) {
            List<Matrix4f> active = activePoses(locator);
            if (!active.isEmpty()) {
                visit(active, pose, visitor);
                return;
            }
            Matrix4f original = new Matrix4f(pose);
            try {
                applyDefaultPose.accept(pose);
                visitor.accept(pose);
            } finally {
                pose.set(original);
            }
        }

        // The native renderer publishes all active poses together. Capture the group's current
        // matrices before invoking user code so a callback cannot move a subsequent locator.
        private List<Matrix4f> activePoses(GeoLocator locator) {
            var model = draw.model();
            if (model.locatorType() != locator.type()) throw new IllegalArgumentException("locator type mismatch");
            var group = model.locatorGroup(locator);
            List<Matrix4f> poses = new ArrayList<>(group.size());
            for (var bone : group) {
                Matrix4f pose = RiderPose.locatorPose(bone);
                if (pose != null) poses.add(pose);
            }
            return poses;
        }

        private static void visit(List<Matrix4f> active, Matrix4f pose, Consumer<Matrix4f> visitor) {
            if (active.isEmpty()) return;
            Matrix4f original = new Matrix4f(pose);
            try {
                for (Matrix4f locator : active) {
                    original.mul(locator, pose);
                    visitor.accept(pose);
                }
            } finally {
                pose.set(original);
            }
        }
    }
}
