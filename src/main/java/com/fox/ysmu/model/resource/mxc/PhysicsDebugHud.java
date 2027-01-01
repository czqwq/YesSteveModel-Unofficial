package com.fox.ysmu.model.resource.mxc;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;

import net.minecraft.client.resources.I18n;

import com.fox.ysmu.model.resource.mxc.PhysicsDebug.View;
import com.fox.ysmu.model.resource.mxc.PhysicsWire.PhysicsMode;
import com.fox.ysmu.model.resource.mxc.PhysicsWire.PhysicsVec3Proto;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.Joint;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.Vec3;

/** PhysicsDebugHud.java:126-352, localized using the legacy font renderer. */
final class PhysicsDebugHud {

    static List<String> lines(View view) {
        var lines = new ArrayList<String>();
        lines.add(text("title", text("layer." + key(view.layer()))));
        if (view.snapshot() == null) {
            lines.add(text("no_sample"));
            if (view.lastInvalidInput() != null) lines.add(text("invalid_input", view.lastInvalidInput()));
        } else {
            lines.add(
                text(
                    "world_gravity",
                    vector(
                        view.snapshot()
                            .gravity())));
        }
        var selection = view.selection();
        switch (selection.kind()) {
            case ALL -> {
                var model = view.definition();
                lines.add(
                    text(
                        "overview",
                        model.rigidBodies()
                            .size(),
                        model.joints()
                            .size()
                            + model.distanceJoints()
                                .size()));
                if (view.snapshot() != null && !view.snapshot()
                    .contactsSampled()) lines.add(text("contact.unsampled"));
            }
            case NODE -> body(lines, view, selection.first());
            case PAIR -> pair(lines, view, selection.first(), selection.second());
            case CONSTRAINT -> constraint(lines, view, selection.first());
        }
        return lines;
    }

    private static void body(List<String> lines, View view, int index) {
        var body = view.definition()
            .rigidBodies()
            .get(index);
        lines.add(
            text(
                "body",
                indexed(
                    index,
                    body.name()
                        .orElse("")),
                body.modeUnsafe()
                    .ordinal()));
        lines.add(text("bone", body.hasBone() ? body.boneUnsafe() : text("no_bone")));
        if (view.snapshot() != null) {
            var sample = view.snapshot()
                .body(index);
            lines.add(authorSwitch(sample.active()));
            lines.add(text("body.state", number(sample.scale()), text("body." + key(sample.disableReason()))));
            if (body.modeUnsafe() != PhysicsMode.MODE_0_BONE) {
                lines.add(
                    text(
                        "mass_decay",
                        number(sample.mass()),
                        number(sample.linearDecayRate()),
                        number(sample.angularDecayRate())));
                lines.add(text("gravity", number(sample.gravityScale()), number(sample.gravityFalloff())));
                lines.add(
                    text(
                        "immobile",
                        number(sample.immobile()),
                        body.hasImmobileRefBone() ? body.immobileRefBoneUnsafe() : text("entity_root")));
            }
            if (!body.hasNone()) lines.add(text("material", number(sample.friction()), number(sample.restitution())));
        }
        lines.add(
            text(
                "group",
                body.collisionGroupUnsafe(),
                String.format(Locale.ROOT, "0x%04X", body.nonCollisionMaskUnsafe())));
        if (body.nonCollisionSet()
            .orElse(0) != 0) lines.add(text("non_collision_set", body.nonCollisionSetUnsafe()));
    }

    private static void pair(List<String> lines, View view, int first, int second) {
        var model = view.definition();
        var a = model.rigidBodies()
            .get(first);
        var b = model.rigidBodies()
            .get(second);
        boolean forward = (a.nonCollisionMaskUnsafe() & (1 << b.collisionGroupUnsafe())) != 0;
        boolean reverse = (b.nonCollisionMaskUnsafe() & (1 << a.collisionGroupUnsafe())) != 0;
        int setA = a.nonCollisionSet()
            .orElse(0);
        int setB = b.nonCollisionSet()
            .orElse(0);
        boolean sameSet = first != second && setA != 0 && setA == setB;
        boolean layers = first != second && !a.hasNone()
            && !b.hasNone()
            && (a.modeUnsafe() != PhysicsMode.MODE_0_BONE || b.modeUnsafe() != PhysicsMode.MODE_0_BONE);
        var blockers = new StringJoiner(", ");
        for (int i = 0; i < model.joints()
            .size(); i++) {
            var joint = model.joints()
                .get(i);
            int bodyA = joint.bodyAUnsafe();
            int bodyB = joint.bodyBUnsafe();
            if (joint.disableCollisions()
                .orElse(false) && ((bodyA == first && bodyB == second) || (bodyA == second && bodyB == first))) {
                blockers.add(
                    indexed(
                        i,
                        joint.name()
                            .orElse("")));
            }
        }
        int distanceBase = model.joints()
            .size();
        for (int i = 0; i < model.distanceJoints()
            .size(); i++) {
            var joint = model.distanceJoints()
                .get(i);
            int bodyA = joint.bodyAUnsafe();
            int bodyB = joint.bodyBUnsafe();
            if (joint.disableCollisions()
                .orElse(false) && ((bodyA == first && bodyB == second) || (bodyA == second && bodyB == first))) {
                blockers.add(
                    indexed(
                        distanceBase + i,
                        joint.name()
                            .orElse("")));
            }
        }
        boolean allowed = layers && !forward && !reverse && !sameSet && blockers.length() == 0;
        lines.add(text("pair", bodyName(view, first), bodyName(view, second)));
        lines.add(text("pair.permission", text(allowed ? "pair.allowed" : "pair.blocked")));
        lines.add(
            text(
                "pair.masks",
                text(forward ? "pair.blocked" : "pair.allowed"),
                text(reverse ? "pair.blocked" : "pair.allowed")));
        if (sameSet) lines.add(text("pair.non_collision_set", setA));
        if (!layers) lines.add(text("pair.no_collision_layer"));
        if (blockers.length() > 0) lines.add(text("pair.joint_blocks", blockers.toString()));
        if (view.snapshot() != null) {
            var contact = view.snapshot()
                .contact(first, second);
            lines.add(text("contact", text("contact." + key(contact))));
        }
    }

    private static void constraint(List<String> lines, View view, int index) {
        int sixDofCount = view.definition()
            .joints()
            .size();
        if (index >= sixDofCount) {
            distanceConstraint(lines, view, index, index - sixDofCount);
            return;
        }
        var joint = view.definition()
            .joints()
            .get(index);
        lines.add(
            text(
                "joint",
                indexed(
                    index,
                    joint.name()
                        .orElse("")),
                text(joint.hasCone() ? "joint.cone" : "joint.swing_twist")));
        lines.add(text("endpoints", bodyName(view, joint.bodyAUnsafe()), bodyName(view, joint.bodyBUnsafe())));
        if (view.snapshot() == null) return;
        var sample = view.snapshot()
            .joint(index);
        lines.add(authorSwitch(sample.active()));
        lines.add(
            sample.hardLimitChild() < 0 ? text("joint.auxiliary")
                : text("joint.parent", bodyName(view, sample.hardLimitChild())));
        if (sample.enabled()) {
            lines.add(separation(sample.ax() - sample.bx(), sample.ay() - sample.by(), sample.az() - sample.bz()));
            lines.add(text("joint.axis_angle", degrees(sample.coneAngle())));
            if (Float.isNaN(sample.twist())) {
                lines.add(text("joint.singular"));
            } else if (joint.hasCone()) {
                lines.add(text("joint.twist_reading", degrees(sample.twist())));
            } else {
                lines.add(
                    text(
                        "joint.pyramid_reading",
                        degrees(sample.twist()),
                        degrees(sample.swingY()),
                        degrees(sample.swingZ())));
            }
            var rotation = sample.targetRotation();
            lines.add(text("joint.target_position", vector(sample.targetPosition())));
            lines.add(
                text(
                    "joint.target_rotation",
                    number(rotation.x()),
                    number(rotation.y()),
                    number(rotation.z()),
                    number(rotation.w())));
            float scale = view.snapshot()
                .body(sample.bodyA())
                .scale();
            lines.add(
                text(
                    "joint.translation",
                    scaled(joint.translationLimitMin(), scale),
                    scaled(joint.translationLimitMax(), scale)));
        } else {
            lines.add(text("joint." + key(sample.disableReason())));
        }
        lines.add(text("joint.target", text("target." + key(sample.targetPose()))));
        lines.add(text("joint.twist_limit", range(sample.twistMin(), sample.twistMax())));
        if (joint.hasCone()) {
            lines.add(text("joint.cone_limit", degrees(sample.coneHalfAngle())));
        } else {
            lines.add(
                text(
                    "joint.pyramid_limit",
                    range(sample.swingYMin(), sample.swingYMax()),
                    range(sample.swingZMin(), sample.swingZMax())));
        }
        springs(lines, joint.hasFrequency(), sample);
    }

    private static void distanceConstraint(List<String> lines, View view, int displayIndex, int distanceIndex) {
        var joint = view.definition()
            .distanceJoints()
            .get(distanceIndex);
        lines.add(
            text(
                "joint",
                indexed(
                    displayIndex,
                    joint.name()
                        .orElse("")),
                text("joint.distance")));
        lines.add(text("endpoints", bodyName(view, joint.bodyAUnsafe()), bodyName(view, joint.bodyBUnsafe())));
        if (view.snapshot() == null) return;
        var sample = view.snapshot()
            .distanceJoint(distanceIndex);
        lines.add(authorSwitch(sample.active()));
        if (sample.enabled()) {
            lines.add(separation(sample.ax() - sample.bx(), sample.ay() - sample.by(), sample.az() - sample.bz()));
        } else {
            lines.add(text("joint." + key(sample.disableReason())));
        }
        lines.add(
            text(
                sample.enabled() ? "joint.distance_live" : "joint.distance_preview",
                number(sample.minDistance()),
                number(sample.maxDistance())));
        switch (joint.springCase()) {
            case NONE -> lines.add(text("spring.distance_hard"));
            case FREQUENCY, STIFFNESS -> lines.add(
                text(
                    "spring.distance_" + key(joint.springCase()),
                    number(sample.springP1()),
                    number(sample.springP2())));
        }
    }

    private static String authorSwitch(boolean active) {
        return text(active ? "author_on" : "author_off");
    }

    private static String separation(double dx, double dy, double dz) {
        return text("joint.enabled", number(Math.sqrt(dx * dx + dy * dy + dz * dz)));
    }

    private static void springs(List<String> lines, boolean frequency, Joint sample) {
        String mode = frequency ? "spring.frequency" : "spring.stiffness";
        lines.add(text(mode));
        lines.add(text(mode + "_linear", vector(sample.linearSpringP1()), vector(sample.linearSpringP2())));
        lines.add(text(mode + "_angular", vector(sample.angularSpringP1()), vector(sample.angularSpringP2())));
    }

    private static String bodyName(View view, int index) {
        return indexed(
            index,
            view.definition()
                .rigidBodies()
                .get(index)
                .name()
                .orElse(""));
    }

    private static String indexed(int index, String name) {
        return name.isEmpty() ? "#" + index : "#" + index + " " + name;
    }

    private static String scaled(PhysicsVec3Proto value, float scale) {
        return vector(value.xUnsafe() * scale, value.yUnsafe() * scale, value.zUnsafe() * scale);
    }

    private static String vector(Vec3 value) {
        return vector(value.x(), value.y(), value.z());
    }

    private static String vector(float x, float y, float z) {
        return "(" + number(x) + ", " + number(y) + ", " + number(z) + ")";
    }

    private static String range(float min, float max) {
        return "[" + degrees(min) + ", " + degrees(max) + "]";
    }

    private static String degrees(float radians) {
        return number(Math.toDegrees(radians)) + "°";
    }

    private static String number(double value) {
        return value == 0 ? "0" : String.format(Locale.ROOT, "%.6g", value);
    }

    private static String text(String key, Object... arguments) {
        return I18n.format("hud.ysm.physics." + key, arguments);
    }

    private static String key(Enum<?> value) {
        return value.name()
            .toLowerCase(Locale.ROOT);
    }
}
