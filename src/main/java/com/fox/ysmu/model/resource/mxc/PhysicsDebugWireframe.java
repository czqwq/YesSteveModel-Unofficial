package com.fox.ysmu.model.resource.mxc;

import java.nio.FloatBuffer;

import net.minecraft.util.MathHelper;

import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import com.fox.ysmu.model.resource.mxc.PhysicsDebug.Layer;
import com.fox.ysmu.model.resource.mxc.PhysicsDebug.Selection;
import com.fox.ysmu.model.resource.mxc.PhysicsDebug.View;
import com.fox.ysmu.model.resource.mxc.PhysicsWire.PhysicsJointProto;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.Body;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.ContactState;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.DisableReason;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.DistanceJoint;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.Joint;

public final class PhysicsDebugWireframe {

    private static final int NONE = 0;
    private static final int SPHERE = 1;
    private static final int BOX = 2;
    private static final int CAPSULE = 3;
    private static final int SEGMENTS = 24;
    private static final float LIMIT_LENGTH = 0.26f;
    private static final int JOINT_COLOR = 0xFFFFFFDC;
    private static final int LIMIT_COLOR = 0xFFE0ADFF;
    private static final int TARGET_COLOR = 0xFF4CEFE7;
    private static final int DISABLED_COLOR = 0xFF9F8CAA;
    private static final int SELECTED_COLOR = 0xFFFFEE53;
    private static final int SECOND_COLOR = 0xFFFF69D5;
    private static final int TOUCHING_COLOR = 0xFFFF5435;
    private static final int SPECULATIVE_COLOR = 0xFF9DACFF;
    private static final int STRETCH_COLOR = 0xFFFF8844;
    private static final int COMPRESS_COLOR = 0xFF44CCFF;

    private PhysicsDebugWireframe() {}

    public static void render(View view) {
        var snapshot = view.snapshot();
        if (snapshot == null) return;
        var lines = new Lines();
        var layer = view.layer();
        var selection = view.selection();
        if (layer == Layer.ALL || layer == Layer.BODIES) {
            for (int i = 0; i < snapshot.bodyCount(); i++) lines.body(snapshot.body(i));
        }
        if (layer == Layer.ALL || layer == Layer.JOINTS || layer == Layer.LIMITS) {
            for (int i = 0; i < snapshot.jointCount(); i++) {
                var joint = snapshot.joint(i);
                boolean selected = switch (selection.kind()) {
                    case ALL -> false;
                    case NODE -> joint.bodyA() == selection.first() || joint.bodyB() == selection.first();
                    case PAIR -> connects(joint, selection.first(), selection.second());
                    case CONSTRAINT -> i == selection.first();
                };
                if (layer == Layer.ALL || layer == Layer.JOINTS)
                    lines.joint(joint, snapshot.body(joint.bodyA()), snapshot.body(joint.bodyB()), selected);
                if ((layer == Layer.ALL || layer == Layer.LIMITS) && joint.enabled()) lines.limits(
                    joint,
                    view.definition()
                        .joints()
                        .get(i),
                    selected);
            }
            int distanceBase = snapshot.jointCount();
            for (int i = 0; i < snapshot.distanceJointCount(); i++) {
                var joint = snapshot.distanceJoint(i);
                int constraintIndex = distanceBase + i;
                boolean selected = switch (selection.kind()) {
                    case ALL -> false;
                    case NODE -> joint.bodyA() == selection.first() || joint.bodyB() == selection.first();
                    case PAIR -> connects(joint, selection.first(), selection.second());
                    case CONSTRAINT -> constraintIndex == selection.first();
                };
                if (layer == Layer.ALL || layer == Layer.JOINTS)
                    lines.distanceJoint(joint, snapshot.body(joint.bodyA()), snapshot.body(joint.bodyB()), selected);
                if ((layer == Layer.ALL || layer == Layer.LIMITS) && joint.enabled())
                    lines.distanceLimit(joint, selected);
            }
        }
        if (layer == Layer.ALL || layer == Layer.CONTACTS) {
            snapshot.forEachContact((a, b, state) -> lines.contact(snapshot.body(a), snapshot.body(b), state));
        }
        highlight(lines, snapshot, selection);
    }

    private static boolean connects(Joint joint, int a, int b) {
        return (joint.bodyA() == a && joint.bodyB() == b) || (joint.bodyB() == a && joint.bodyA() == b);
    }

    private static boolean connects(DistanceJoint joint, int a, int b) {
        return (joint.bodyA() == a && joint.bodyB() == b) || (joint.bodyB() == a && joint.bodyA() == b);
    }

    private static void highlight(Lines lines, PhysicsDebugSnapshot snapshot, Selection selection) {
        switch (selection.kind()) {
            case ALL -> {}
            case NODE -> lines.markBody(snapshot.body(selection.first()), SELECTED_COLOR);
            case PAIR -> {
                lines.markBody(snapshot.body(selection.first()), SELECTED_COLOR);
                if (selection.second() != selection.first())
                    lines.markBody(snapshot.body(selection.second()), SECOND_COLOR);
            }
            case CONSTRAINT -> {
                int index = selection.first();
                if (index < snapshot.jointCount()) {
                    var joint = snapshot.joint(index);
                    lines.markBody(snapshot.body(joint.bodyA()), SELECTED_COLOR);
                    lines.markBody(snapshot.body(joint.bodyB()), SECOND_COLOR);
                } else {
                    var joint = snapshot.distanceJoint(index - snapshot.jointCount());
                    lines.markBody(snapshot.body(joint.bodyA()), SELECTED_COLOR);
                    lines.markBody(snapshot.body(joint.bodyB()), SECOND_COLOR);
                }
            }
        }
    }

    private static final class Lines {

        private static final FloatBuffer MATRIX = BufferUtils.createFloatBuffer(16);

        private static void rotate(Quaternionf q) {
            GL11.glMultMatrix(
                new Matrix4f().rotation(q)
                    .get(MATRIX));
        }

        private void box(float x, float y, float z, int color) {
            for (int i = -1; i <= 1; i += 2) {
                for (int j = -1; j <= 1; j += 2) {
                    line(-x, i * y, j * z, x, i * y, j * z, color);
                    line(i * x, -y, j * z, i * x, y, j * z, color);
                    line(i * x, j * y, -z, i * x, j * y, z, color);
                }
            }
        }

        void body(Body body) {
            if (body.disableReason() != DisableReason.NONE) {
                cross(body.px(), body.py(), body.pz(), 0.035f, DISABLED_COLOR);
                return;
            }
            int color = switch (body.mode()) {
                case 0 -> 0xFFFFA040;
                case 1 -> 0xFF40C8FF;
                case 2 -> 0xFF72E65C;
                default -> throw new IllegalStateException("Unknown physics debug mode: " + body.mode());
            };
            GL11.glPushMatrix();
            try {
                GL11.glTranslatef(body.px(), body.py(), body.pz());
                rotate(new Quaternionf(body.qx(), body.qy(), body.qz(), body.qw()));
                float x = body.radiusOrX();
                float y = body.y();
                float z = body.z();
                switch (body.shape()) {
                    case NONE -> cross(0, 0, 0, 0.035f, color);
                    case SPHERE -> capsule(x, 0, color);
                    case BOX -> box(x, y, z, color);
                    case CAPSULE -> capsule(x, y, color);
                    default -> throw new IllegalStateException("Unknown physics debug shape: " + body.shape());
                }
            } finally {
                GL11.glPopMatrix();
            }
        }

        void markBody(Body body, int color) {
            cross(body.px(), body.py(), body.pz(), 0.06f, color);
        }

        void joint(Joint joint, Body a, Body b, boolean selected) {
            float ax = joint.ax(), ay = joint.ay(), az = joint.az();
            float bx = joint.bx(), by = joint.by(), bz = joint.bz();
            int color = !joint.enabled() ? DISABLED_COLOR : selected ? SELECTED_COLOR : JOINT_COLOR;
            cross(ax, ay, az, 0.022f, color);
            cross(bx, by, bz, 0.022f, color);
            // Keep the endpoints identifiable when a constraint has coincident anchors.
            line(a.px(), a.py(), a.pz(), ax, ay, az, color);
            line(ax, ay, az, bx, by, bz, color);
            line(bx, by, bz, b.px(), b.py(), b.pz(), color);
        }

        void distanceJoint(DistanceJoint joint, Body a, Body b, boolean selected) {
            float ax = joint.ax(), ay = joint.ay(), az = joint.az();
            float bx = joint.bx(), by = joint.by(), bz = joint.bz();
            int color = !joint.enabled() ? DISABLED_COLOR : selected ? SELECTED_COLOR : JOINT_COLOR;
            cross(ax, ay, az, 0.018f, color);
            cross(bx, by, bz, 0.018f, color);
            line(a.px(), a.py(), a.pz(), ax, ay, az, color);
            line(ax, ay, az, bx, by, bz, color);
            line(bx, by, bz, b.px(), b.py(), b.pz(), color);
        }

        void distanceLimit(DistanceJoint joint, boolean selected) {
            float dx = joint.bx() - joint.ax(), dy = joint.by() - joint.ay(), dz = joint.bz() - joint.az();
            float dist = MathHelper.sqrt_float(dx * dx + dy * dy + dz * dz);
            int color = selected ? SELECTED_COLOR
                : dist > joint.maxDistance() + 1e-4f ? STRETCH_COLOR
                    : dist < joint.minDistance() - 1e-4f ? COMPRESS_COLOR : LIMIT_COLOR;
            line(joint.ax(), joint.ay(), joint.az(), joint.bx(), joint.by(), joint.bz(), color);
        }

        void contact(Body a, Body b, ContactState state) {
            int color = state == ContactState.TOUCHING ? TOUCHING_COLOR : SPECULATIVE_COLOR;
            line(a.px(), a.py(), a.pz(), b.px(), b.py(), b.pz(), color);
            cross(a.px(), a.py(), a.pz(), 0.02f, color);
            cross(b.px(), b.py(), b.pz(), 0.02f, color);
        }

        void limits(Joint joint, PhysicsJointProto definition, boolean selected) {
            float ax = joint.ax(), ay = joint.ay(), az = joint.az();
            if (Float.isFinite(joint.animationX())) {
                line(
                    ax,
                    ay,
                    az,
                    ax + joint.animationX() * LIMIT_LENGTH,
                    ay + joint.animationY() * LIMIT_LENGTH,
                    az + joint.animationZ() * LIMIT_LENGTH,
                    TARGET_COLOR);
            }
            GL11.glPushMatrix();
            try {
                GL11.glTranslatef(ax, ay, az);
                rotate(new Quaternionf(joint.qx(), joint.qy(), joint.qz(), joint.qw()));
                int color = selected ? SELECTED_COLOR : LIMIT_COLOR;
                line(0, 0, 0, LIMIT_LENGTH, 0, 0, color);
                if (definition.hasCone()) {
                    cone(joint.coneHalfAngle(), color);
                } else {
                    SwingLimitOutline.trace(
                        joint.swingYMin(),
                        joint.swingYMax(),
                        joint.swingZMin(),
                        joint.swingZMax(),
                        (a, b) -> limitSide(a, b, color));
                }
                twist(joint.twistMin(), joint.twistMax(), color);
            } finally {
                GL11.glPopMatrix();
            }
        }

        void limitSide(Vector3f a, Vector3f b, int color) {
            if (a.equals(b)) {
                line(0, 0, 0, a.x * LIMIT_LENGTH, a.y * LIMIT_LENGTH, a.z * LIMIT_LENGTH, color);
            } else {
                line(
                    a.x * LIMIT_LENGTH,
                    a.y * LIMIT_LENGTH,
                    a.z * LIMIT_LENGTH,
                    b.x * LIMIT_LENGTH,
                    b.y * LIMIT_LENGTH,
                    b.z * LIMIT_LENGTH,
                    color);
            }
        }

        void cone(float halfAngle, int color) {
            if (halfAngle == 0) return;
            if (halfAngle >= (float) Math.PI) {
                line(0, 0, 0, -LIMIT_LENGTH, 0, 0, color);
                return;
            }
            float x = LIMIT_LENGTH * MathHelper.cos(halfAngle);
            float radius = LIMIT_LENGTH * MathHelper.sin(halfAngle);
            arc(x, radius, 0, (float) (2 * Math.PI), color);
            line(0, 0, 0, x, radius, 0, color);
            line(0, 0, 0, x, -radius, 0, color);
            line(0, 0, 0, x, 0, radius, color);
            line(0, 0, 0, x, 0, -radius, color);
        }

        void twist(float min, float max, int color) {
            float radius = LIMIT_LENGTH * 0.55f;
            if (max > min) arc(0, radius, min, max, color);
            if (max - min < (float) (2 * Math.PI)) {
                line(0, 0, 0, 0, radius * MathHelper.cos(min), radius * MathHelper.sin(min), color);
                if (max != min) line(0, 0, 0, 0, radius * MathHelper.cos(max), radius * MathHelper.sin(max), color);
            }
        }

        void arc(float x, float radius, float min, float max, int color) {
            int steps = Math.max(1, (int) Math.ceil((max - min) * SEGMENTS / (float) (2 * Math.PI)));
            float oldY = radius * MathHelper.cos(min), oldZ = radius * MathHelper.sin(min);
            for (int i = 1; i <= steps; i++) {
                float angle = i == steps ? max : min + (max - min) * i / steps;
                float y = radius * MathHelper.cos(angle), z = radius * MathHelper.sin(angle);
                line(x, oldY, oldZ, x, y, z, color);
                oldY = y;
                oldZ = z;
            }
        }

        void capsule(float radius, float halfHeight, int color) {
            float prevRadial = radius;
            float prevHeight = 0;
            for (int i = 1; i <= SEGMENTS / 2; i++) {
                float angle = (float) (2 * Math.PI) * i / SEGMENTS;
                float radial = radius * MathHelper.cos(angle);
                float height = radius * MathHelper.sin(angle);
                verticalPair(prevRadial, halfHeight + prevHeight, radial, halfHeight + height, color);
                verticalPair(prevRadial, -halfHeight - prevHeight, radial, -halfHeight - height, color);
                prevRadial = radial;
                prevHeight = height;
            }
            float prevX = radius;
            float prevZ = 0;
            for (int i = 1; i <= SEGMENTS; i++) {
                float angle = (float) (2 * Math.PI) * i / SEGMENTS;
                float x = radius * MathHelper.cos(angle);
                float z = radius * MathHelper.sin(angle);
                line(prevX, halfHeight, prevZ, x, halfHeight, z, color);
                if (halfHeight > 0) line(prevX, -halfHeight, prevZ, x, -halfHeight, z, color);
                prevX = x;
                prevZ = z;
            }
            if (halfHeight > 0) {
                verticalPair(radius, -halfHeight, radius, halfHeight, color);
                verticalPair(-radius, -halfHeight, -radius, halfHeight, color);
            }
        }

        private void verticalPair(float r0, float y0, float r1, float y1, int color) {
            line(r0, y0, 0, r1, y1, 0, color);
            line(0, y0, r0, 0, y1, r1, color);
        }

        private void cross(float x, float y, float z, float size, int color) {
            line(x - size, y, z, x + size, y, z, color);
            line(x, y - size, z, x, y + size, z, color);
            line(x, y, z - size, x, y, z + size, color);
        }

        private void line(float x0, float y0, float z0, float x1, float y1, float z1, int color) {
            float dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
            float length = MathHelper.sqrt_float(dx * dx + dy * dy + dz * dz);
            // A zero-length segment cannot supply the line shader with a direction.
            if (length == 0) return;
            GL11.glColor4ub((byte) (color >> 16), (byte) (color >> 8), (byte) color, (byte) (color >>> 24));
            GL11.glBegin(GL11.GL_LINES);
            GL11.glVertex3f(x0, y0, z0);
            GL11.glVertex3f(x1, y1, z1);
            GL11.glEnd();
        }
    }
}
