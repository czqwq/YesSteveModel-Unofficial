package software.bernie.geckolib3.geo;

import javax.annotation.Nullable;

import org.joml.Matrix4f;

import software.bernie.geckolib3.geo.render.built.GeoBone;

/** YSM 9f11443 RiderPose.java:24-31, GeoModelState.java:121-132. Detached model-space seat. */
public final class RiderPose {

    private RiderPose() {}

    @Nullable
    public static Matrix4f capture(@Nullable GeoBone seat, float yaw, double offset) {
        Matrix4f pose = locatorPose(seat);
        if (pose == null) return null;
        float angle = (float) Math.toRadians(180 - yaw);
        pose.rotateLocalY(angle)
            .rotateY(-angle)
            .translate(0, (float) offset, 0);
        return pose.isFinite() ? pose : null;
    }

    /**
     * GeoModelState.java:77-90,164-189. The GL layers share the event's activity test, including non-finite
     * ancestor transforms. Re-evaluate the live pose after listeners run, never cache it on shared geometry.
     */
    public static boolean isActiveLocator(@Nullable GeoBone bone) {
        return locatorPose(bone) != null;
    }

    /** GeoModelState.java:121-132,164-189. A seat is an active locator with a separate rider correction. */
    @Nullable
    public static Matrix4f locatorPose(@Nullable GeoBone bone) {
        if (bone == null || bone.areCubesHidden()) return null;
        Matrix4f pose = new Matrix4f();
        if (!append(pose, bone)) return null;
        pose.translate(bone.getPivotX() / 16, bone.getPivotY() / 16, bone.getPivotZ() / 16);
        return pose.isFinite() ? pose : null;
    }

    // Native model_state_impl.inc:162-167,185-190,203-225 skips collapsed subtrees and children of hidden parents.
    // The Java backend stores local components only. Compose in MatrixStack.transformBone order.
    private static boolean append(Matrix4f pose, GeoBone bone) {
        if (bone.getScaleX() == 0 || bone.getScaleY() == 0 || bone.getScaleZ() == 0) return false;
        if (bone.parent != null && (bone.parent.areChildrenHidden() || !append(pose, bone.parent))) return false;
        float x = bone.getPivotX() / 16;
        float y = bone.getPivotY() / 16;
        float z = bone.getPivotZ() / 16;
        pose.translate(-bone.getPositionX() / 16, bone.getPositionY() / 16, bone.getPositionZ() / 16)
            .translate(x, y, z)
            .rotateZYX(bone.getRotationZ(), bone.getRotationY(), bone.getRotationX())
            .scale(bone.getScaleX(), bone.getScaleY(), bone.getScaleZ())
            .translate(-x, -y, -z);
        return true;
    }
}
