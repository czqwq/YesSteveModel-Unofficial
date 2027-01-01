package com.fox.ysmu.model.resource.mxc;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import javax.annotation.Nullable;

import net.minecraft.util.ResourceLocation;

import org.joml.Quaternionf;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.resource.mxc.PhysicsWire.PhysicsTargetPose;
import com.fox.ysmu.nativebridge.NativePhysics;
import com.fox.ysmu.nativebridge.NativePhysics.Action;
import com.fox.ysmu.nativebridge.NativePhysics.InvalidInputDiagnostic;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.Quat;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.Vec3;
import com.fox.ysmu.util.ModelIdUtil;
import com.google.common.hash.Hashing;

import software.bernie.geckolib3.core.controller.PlaybackCapture;

/**
 * Detached data for one [world observation](docs/architecture/rendering/overview.md#穿戴物理调试叠加).
 *
 * <p>
 * Invariant: every index refers to the same header, including disabled bodies and constraints. Missing indices use -1.
 * Positions are metres, angles are radians and rotations are XYZW.
 *
 * <p>
 * Ownership: consumers may retain the header and updates after the installation ends. They contain no live models,
 * scripts, absolute world coordinates or borrowed buffers.
 */
public final class PhysicsObservation {

    private PhysicsObservation() {}

    public interface Receiver {

        /**
         * Runs on the main thread at handoff. Return false to end reception without a recursive stop or wait. A
         * terminal failure always ends reception itself. Neither case calls {@link #ended}.
         */
        boolean accept(Update update);

        /** Only unsolicited termination, on the main thread. Both callbacks must be nonblocking. */
        void ended(UUID id, End reason);
    }

    public enum End {
        DEBUG_OFF,
        TARGET_CHANGED,
        REPLACED,
        RETIRED,
        LEFT_WORLD,
        INCOMPLETE
    }

    public enum Role {
        INTRINSIC_DEFAULT,
        MODEL
    }

    public record Header(Role role, String modelId, String targetId, String definitionHash, List<Bone> bones,
        List<Integer> slots, List<Body> bodies, List<Joint> joints, List<Distance> distances) {

        /** The caller owns the installation while projecting its verified layout, even before the first world. */
        public static Header read(PlayerPhysics.Prepared plan, NativePhysics binding, ResourceLocation target) {
            var role = ClientModelManager.isDefaultModelId(target) ? Role.INTRINSIC_DEFAULT : Role.MODEL;
            var id = ModelIdentities.identity(ModelIdUtil.getModelIdFromMainId(target));
            return id == null ? null : read(plan, binding, role, id);
        }

        static Header read(PlayerPhysics.Prepared plan, NativePhysics binding, Role role, String modelId) {
            var definition = plan.definition;
            var layout = binding.readLayout();
            var bones = new ArrayList<Bone>(plan.bones.size());
            for (int i = 0; i < plan.bones.size(); i++)
                bones.add(new Bone(Objects.requireNonNull(plan.bones.get(i)), layout.parent(i), layout.pivot(i)));
            var slots = new ArrayList<Integer>(layout.slotCount());
            for (int i = 0; i < layout.slotCount(); i++) slots.add(layout.boneIndex(i));
            var bodies = new ArrayList<Body>(
                definition.rigidBodies()
                    .size());
            for (int i = 0; i < definition.rigidBodies()
                .size(); i++) {
                var body = definition.rigidBodies()
                    .get(i);
                bodies.add(
                    new Body(
                        body.name()
                            .orElse(null),
                        layout.bodyBone(i),
                        layout.immobileReferenceBone(i),
                        body.modeUnsafe()
                            .ordinal(),
                        body.shapeCase()
                            .name(),
                        body.collisionGroupUnsafe(),
                        body.nonCollisionMaskUnsafe(),
                        body.nonCollisionSet()
                            .orElse(0),
                        body.additionalInertia()
                            .orElse(0f)));
            }
            var joints = new ArrayList<Joint>(
                definition.joints()
                    .size());
            for (int i = 0; i < definition.joints()
                .size(); i++) {
                var joint = definition.joints()
                    .get(i);
                joints.add(
                    new Joint(
                        joint.name()
                            .orElse(null),
                        joint.bodyAUnsafe(),
                        joint.bodyBUnsafe(),
                        joint.disableCollisions()
                            .orElse(false),
                        layout.hardLimitChild(i),
                        joint.rotationLimitCase()
                            .name(),
                        joint.limitPose()
                            .orElse(PhysicsTargetPose.REST_POSE),
                        joint.springCase()
                            .name()));
            }
            var distances = new ArrayList<Distance>(
                definition.distanceJoints()
                    .size());
            for (var joint : definition.distanceJoints()) distances.add(
                new Distance(
                    joint.name()
                        .orElse(null),
                    joint.bodyAUnsafe(),
                    joint.bodyBUnsafe(),
                    joint.disableCollisions()
                        .orElse(false),
                    joint.springCase()
                        .name()));
            // The 1.7 loader has no published MXC blob for legacy models. Keep paths out of shared recordings.
            return new Header(
                role,
                modelId,
                "main",
                Hashing.sha256()
                    .hashBytes(definition.encode())
                    .toString(),
                List.copyOf(bones),
                List.copyOf(slots),
                List.copyOf(bodies),
                List.copyOf(joints),
                List.copyOf(distances));
        }
    }

    public record Bone(String name, int parent, Vec3 pivot) {}

    public record Body(@Nullable String name, int bone, int referenceBone, int mode, String shape, int group, int mask,
        int nonCollisionSet, float additionalInertia) {}

    public record Joint(@Nullable String name, int bodyA, int bodyB, boolean disableCollisions, int hardLimitChild,
        String limit, PhysicsTargetPose limitPose, String spring) {}

    public record Distance(@Nullable String name, int bodyA, int bodyB, boolean disableCollisions, String spring) {}

    public record Update(UUID id, long frame, double timeSeconds, Result result) {}

    public interface Result {
    }

    public enum Reason {
        INVALID_INPUT,
        INITIAL_VALUES,
        CONFIGURATION,
        WORLD_CREATION,
        SOLVER_FAULT
    }

    public record Failure(Reason reason, @Nullable InvalidInputDiagnostic diagnostic) implements Result {

        public boolean terminal() {
            return reason != Reason.INVALID_INPUT;
        }
    }

    /** A null playback list means a pose sampled from existing queues without advancing controllers. */
    public record Sample(Action action, double dtSeconds, Quat rotation, @Nullable Vec3 displacement,
        @Nullable List<PlaybackCapture.Sample> animations, Pose pose, Delta delta, PhysicsDebugSnapshot snapshot)
        implements Result {}

    /** The work array contains the final local Euler angles, including the bind rotation. */
    public static final class Pose {

        private final float[] transforms;
        private final byte[] hidden;

        public Pose(float[] attributes) {
            int count = attributes.length / 14;
            transforms = new float[count * 10];
            hidden = new byte[count];
            var rotation = new Quaternionf();
            for (int i = 0; i < count; i++) {
                int p = i * 14;
                int t = i * 10;
                transforms[t] = -attributes[p + 3] / 16;
                transforms[t + 1] = attributes[p + 4] / 16;
                transforms[t + 2] = attributes[p + 5] / 16;
                rotation.rotationZYX(attributes[p + 2], attributes[p + 1], attributes[p])
                    .normalize();
                transforms[t + 3] = rotation.x;
                transforms[t + 4] = rotation.y;
                transforms[t + 5] = rotation.z;
                transforms[t + 6] = rotation.w;
                transforms[t + 7] = attributes[p + 6];
                transforms[t + 8] = attributes[p + 7];
                transforms[t + 9] = attributes[p + 8];
                hidden[i] = (byte) ((attributes[p + 9] != 0 ? 1 : 0) | (attributes[p + 10] != 0 ? 2 : 0));
            }
        }

        public int size() {
            return hidden.length;
        }

        public Vec3 translation(int bone) {
            return vector(transforms, bone * 10);
        }

        public Quat rotation(int bone) {
            return quaternion(transforms, bone * 10 + 3);
        }

        public Vec3 scale(int bone) {
            return vector(transforms, bone * 10 + 7);
        }

        public boolean cubesHidden(int bone) {
            return (hidden[bone] & 1) != 0;
        }

        public boolean childrenHidden(int bone) {
            return (hidden[bone] & 2) != 0;
        }
    }

    /** Only the values need detaching. The slot map is part of the header. */
    public static final class Delta {

        private final float[] values;

        public Delta(float[] delta, boolean reset) {
            // NativePhysicsWorld.java:59,116-124. A reset publishes identity, never the borrowed advance buffer.
            values = reset ? new float[delta.length] : delta.clone();
            if (reset) for (int w = 6; w < values.length; w += 7) values[w] = 1;
        }

        public int size() {
            return values.length / 7;
        }

        public Vec3 translation(int slot) {
            return vector(values, slot * 7);
        }

        public Quat rotation(int slot) {
            return quaternion(values, slot * 7 + 3);
        }
    }

    private static Vec3 vector(float[] values, int p) {
        return new Vec3(values[p], values[p + 1], values[p + 2]);
    }

    private static Quat quaternion(float[] values, int p) {
        return new Quat(values[p], values[p + 1], values[p + 2], values[p + 3]);
    }
}
