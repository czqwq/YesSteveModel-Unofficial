package software.bernie.geckolib3.geo;

import javax.annotation.Nullable;

import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;

/** YSM PhysicsRenderRoot.java:12-60. In 1.7 the detached rider pose is a seat matrix. */
public record PhysicsRenderRoot(double x, double y, double z, float offsetX, float offsetY, float offsetZ, float qx,
    float qy, float qz, float qw, @Nullable Matrix4f riderPose, @Nullable Quaternionfc localRotation) {

    public PhysicsRenderRoot {
        riderPose = riderPose == null ? null : new Matrix4f(riderPose);
        localRotation = localRotation == null ? null : new Quaternionf(localRotation);
    }

    public PhysicsRenderRoot(double x, double y, double z, float offsetX, float offsetY, float offsetZ, float qx,
        float qy, float qz, float qw, Matrix4f riderPose) {
        this(x, y, z, offsetX, offsetY, offsetZ, qx, qy, qz, qw, riderPose, null);
    }

    public Matrix4f riderPose() {
        return riderPose == null ? null : new Matrix4f(riderPose);
    }

    public Quaternionfc localRotation() {
        return localRotation == null ? null : new Quaternionf(localRotation);
    }

    public static PhysicsRenderRoot inventory(float bodyYaw) {
        var q = new Quaternionf().rotationY((float) Math.toRadians(180 - bodyYaw));
        return new PhysicsRenderRoot(0, 0, 0, 0, 0, 0, q.x, q.y, q.z, q.w, null);
    }

    public double distanceSquared(PhysicsRenderRoot other) {
        double dx = x - other.x;
        double dy = y - other.y;
        double dz = z - other.z;
        return dx * dx + dy * dy + dz * dz;
    }
}
