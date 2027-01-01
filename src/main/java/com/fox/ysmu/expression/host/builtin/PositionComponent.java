package com.fox.ysmu.expression.host.builtin;

import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.MathHelper;
import net.minecraft.util.Vec3;

import com.fox.ysmu.client.entity.AnimatableEntity;
import com.fox.ysmu.expression.host.EntityComponent;
import com.fox.ysmu.expression.host.SubjectSample;

import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.geo.GeoReplacedEntityRenderer;
import software.bernie.geckolib3.model.provider.data.EntityModelData;

/**
 * PositionComponent.java:14-80,108-152. Keeps the last successful time-domain sample for this entity owner.
 * Observations borrow the current interpolated position without advancing the motion history.
 */
public final class PositionComponent implements EntityComponent<Entity> {

    private final AnimatableEntity<?> owner;
    private final Entity subject;
    private final SubjectSample.Draft sample;
    private Vec3 position;
    private Vec3 delta = Vec3.createVectorHelper(0, 0, 0);
    private float sampleTime;
    private float span;
    private float lastYaw;
    private float yawSpeed;

    public PositionComponent(AnimatableEntity<?> owner) {
        this.owner = owner;
        this.subject = owner.getEntity();
        this.sample = owner.subjectSampleDraft();
    }

    @Override
    public void beginEval(AnimationEvent<?> event) {
        writeSample(interpolated(event.getPartialTick()), event.getPartialTick());
    }

    @Override
    public void tick(int previousTick, int currentTick) {
        // PlayerStateTracker.java:159-174. Only a local player has fresh per-frame yaw.
        if (subject instanceof EntityPlayerSP) {
            yawSpeed = currentTick > previousTick ? (subject.rotationYaw - lastYaw) * 20 / (currentTick - previousTick)
                : 0;
            lastYaw = subject.rotationYaw;
        }
    }

    @Override
    public void update(float previousTime, float currentTime, float partialTicks) {
        if (position != null && previousTime == currentTime) return;
        var current = interpolated(partialTicks);
        span = position == null ? 0 : Math.max(0, currentTime - sampleTime);
        delta = span == 0 ? Vec3.createVectorHelper(0, 0, 0)
            : Vec3.createVectorHelper(
                current.xCoord - position.xCoord,
                current.yCoord - position.yCoord,
                current.zCoord - position.zCoord);
        position = current;
        sampleTime = currentTime;
        writeSample(current, partialTicks);
    }

    private Vec3 interpolated(float partial) {
        return Vec3.createVectorHelper(
            subject.prevPosX + partial * (subject.posX - subject.prevPosX),
            subject.prevPosY + partial * (subject.posY - subject.prevPosY),
            subject.prevPosZ + partial * (subject.posZ - subject.prevPosZ));
    }

    private void writeSample(Vec3 current, float partial) {
        double x = delta.xCoord, y = delta.yCoord, z = delta.zCoord;
        double horizontal = Math.sqrt(x * x + z * z);
        float inputX = 0, inputZ = 0;
        if (horizontal >= 1.0E-4) {
            float angle = (float) Math.toDegrees(Math.atan2(z, x));
            float yaw = 90 - MathHelper.wrapAngleTo180_float(-eyeYaw(partial));
            float relative = (float) Math.toRadians(MathHelper.wrapAngleTo180_float(angle - yaw));
            inputX = MathHelper.sin(relative);
            inputZ = MathHelper.cos(relative);
        }
        sample.position(
            (float) current.xCoord,
            (float) current.yCoord,
            (float) current.zCoord,
            (float) x,
            (float) y,
            (float) z,
            span,
            span == 0 ? 0 : 20 * (float) horizontal / span,
            span == 0 ? 0 : 20 * (float) y / span,
            inputX,
            inputZ);
    }

    public float renderTickDelta() {
        return span;
    }

    private float eyeYaw(float partial) {
        return subject.prevRotationYaw + partial * (subject.rotationYaw - subject.prevRotationYaw);
    }

    /**
     * EntityBuiltins.java:26-38 and EntityAnimation.java:205-254. Body yaw is computed by the same
     * sitting-aware method as the 1.7 render event. A missing head input stays missing.
     */
    public void captureOrientationAndControl(AnimationEvent<?> event) {
        float partial = event.getPartialTick();
        EntityLivingBase living = subject instanceof EntityLivingBase actor ? actor : null;
        var data = !event.getExtraData()
            .isEmpty()
            && event.getExtraData()
                .get(0) instanceof EntityModelData value ? value : null;
        double remainder = living == null ? 0
            : (event.getAnimationTick() + Math.abs(
                living.getUniqueID()
                    .getLeastSignificantBits())
                % 10) % 90;
        sample.closeEyes(living != null && (living.isPlayerSleeping() || 85 < remainder && remainder < 90));
        float pitch = subject.prevRotationPitch + partial * (subject.rotationPitch - subject.prevRotationPitch);
        float yaw = subject instanceof EntityPlayerSP ? yawSpeed : 20 * (subject.rotationYaw - subject.prevRotationYaw);
        float body = living == null ? 0
            : GeoReplacedEntityRenderer.bodyYaw(living, partial, data != null && data.isSitting);
        sample.pitch(pitch, pitch);
        sample.orientation(
            MathHelper.wrapAngleTo180_float(body),
            data == null ? Float.NaN : data.netHeadYaw,
            data == null ? Float.NaN : data.headPitch,
            eyeYaw(partial),
            yaw);
        sample.control(
            living == null ? null
                : ControllerPredicateBuiltins.classify(living, owner.isFakePlayer(), event.getLimbSwingAmount()));
    }
}
