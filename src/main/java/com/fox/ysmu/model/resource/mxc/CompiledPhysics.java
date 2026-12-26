package com.fox.ysmu.model.resource.mxc;

import static com.fox.ysmu.model.resource.mxc.PhysicsWire.*;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/** Write-only schema from baked/compiled_physics.proto:1-141 at 9f11443. */
final class CompiledPhysics {

    private CompiledPhysics() {}

    enum CompiledParameterField {
        GRAVITY,
        BODY_ACTIVE,
        GRAVITY_SCALE,
        GRAVITY_FALLOFF,
        IMMOBILE,
        FRICTION,
        RESTITUTION,
        LINEAR_DECAY_RATE,
        ANGULAR_DECAY_RATE,
        JOINT_ACTIVE,
        TARGET_POSE,
        CONE_HALF_ANGLE,
        LINEAR_SPRING_P1,
        LINEAR_SPRING_P2,
        ANGULAR_SPRING_P1,
        ANGULAR_SPRING_P2,
        DISTANCE_ACTIVE,
        MIN_DISTANCE,
        MAX_DISTANCE,
        DISTANCE_SPRING_P1,
        DISTANCE_SPRING_P2
    }

    enum CompiledInitialField {
        SHAPE_PARAMETER,
        LOCAL_POSITION,
        MASS,
        ROTATION_LIMIT
    }

    static final class CompiledVec3Proto {

        static CompiledVec3Proto newBuilder() {
            return new CompiledVec3Proto();
        }

        CompiledVec3Proto build() {
            return this;
        }

        private Float x;

        CompiledVec3Proto setX(float v) {
            x = v;
            return this;
        }

        float x() {
            return x;
        }

        private Float y;

        CompiledVec3Proto setY(float v) {
            y = v;
            return this;
        }

        float y() {
            return y;
        }

        private Float z;

        CompiledVec3Proto setZ(float v) {
            z = v;
            return this;
        }

        float z() {
            return z;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (x != null) scalar(out, 1, x);
            if (y != null) scalar(out, 2, y);
            if (z != null) scalar(out, 3, z);
            return out.toByteArray();
        }
    }

    static final class CompiledQuatProto {

        static CompiledQuatProto newBuilder() {
            return new CompiledQuatProto();
        }

        CompiledQuatProto build() {
            return this;
        }

        private Float x;

        CompiledQuatProto setX(float v) {
            x = v;
            return this;
        }

        private Float y;

        CompiledQuatProto setY(float v) {
            y = v;
            return this;
        }

        private Float z;

        CompiledQuatProto setZ(float v) {
            z = v;
            return this;
        }

        private Float w;

        CompiledQuatProto setW(float v) {
            w = v;
            return this;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (x != null) scalar(out, 1, x);
            if (y != null) scalar(out, 2, y);
            if (z != null) scalar(out, 3, z);
            if (w != null) scalar(out, 4, w);
            return out.toByteArray();
        }
    }

    static final class CompiledBoneProto {

        static CompiledBoneProto newBuilder() {
            return new CompiledBoneProto();
        }

        CompiledBoneProto build() {
            return this;
        }

        private Integer parentIndex;

        CompiledBoneProto setParentIndex(int v) {
            parentIndex = v;
            return this;
        }

        private CompiledVec3Proto geomPivotPx;

        CompiledBoneProto setGeomPivotPx(CompiledVec3Proto v) {
            geomPivotPx = v;
            return this;
        }

        private CompiledVec3Proto bindPosM;

        CompiledBoneProto setBindPosM(CompiledVec3Proto v) {
            bindPosM = v;
            return this;
        }

        private CompiledQuatProto bindRotQuat;

        CompiledBoneProto setBindRotQuat(CompiledQuatProto v) {
            bindRotQuat = v;
            return this;
        }

        private Boolean requiresUniformScale;

        CompiledBoneProto setRequiresUniformScale(boolean v) {
            requiresUniformScale = v;
            return this;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (parentIndex != null) number(out, 1, parentIndex);
            if (geomPivotPx != null) bytes(out, 2, geomPivotPx.encode());
            if (bindPosM != null) bytes(out, 3, bindPosM.encode());
            if (bindRotQuat != null) bytes(out, 4, bindRotQuat.encode());
            if (requiresUniformScale != null) number(out, 5, requiresUniformScale ? 1 : 0);
            return out.toByteArray();
        }
    }

    static final class CompiledRigidBodyProto {

        static CompiledRigidBodyProto newBuilder() {
            return new CompiledRigidBodyProto();
        }

        CompiledRigidBodyProto build() {
            return this;
        }

        private Integer boneIndex;

        CompiledRigidBodyProto setBoneIndex(int v) {
            boneIndex = v;
            return this;
        }

        private Integer immobileRefBoneIndex;

        CompiledRigidBodyProto setImmobileRefBoneIndex(int v) {
            immobileRefBoneIndex = v;
            return this;
        }

        private Integer mode;

        CompiledRigidBodyProto setMode(int v) {
            mode = v;
            return this;
        }

        private Integer shapeType;

        CompiledRigidBodyProto setShapeType(int v) {
            shapeType = v;
            return this;
        }

        private Integer collisionGroup;

        CompiledRigidBodyProto setCollisionGroup(int v) {
            collisionGroup = v;
            return this;
        }

        private Integer nonCollisionMask;

        CompiledRigidBodyProto setNonCollisionMask(int v) {
            nonCollisionMask = v;
            return this;
        }

        private Integer nonCollisionSet;

        CompiledRigidBodyProto setNonCollisionSet(int v) {
            nonCollisionSet = v;
            return this;
        }

        private CompiledVec3Proto shapeParams;

        CompiledRigidBodyProto setShapeParams(CompiledVec3Proto v) {
            shapeParams = v;
            return this;
        }

        private CompiledVec3Proto localPos;

        CompiledRigidBodyProto setLocalPos(CompiledVec3Proto v) {
            localPos = v;
            return this;
        }

        private CompiledQuatProto localRot;

        CompiledRigidBodyProto setLocalRot(CompiledQuatProto v) {
            localRot = v;
            return this;
        }

        private Float mass;

        CompiledRigidBodyProto setMass(float v) {
            mass = v;
            return this;
        }

        private Float linearDecayRate;

        CompiledRigidBodyProto setLinearDecayRate(float v) {
            linearDecayRate = v;
            return this;
        }

        private Float angularDecayRate;

        CompiledRigidBodyProto setAngularDecayRate(float v) {
            angularDecayRate = v;
            return this;
        }

        private Float restitution;

        CompiledRigidBodyProto setRestitution(float v) {
            restitution = v;
            return this;
        }

        private Float friction;

        CompiledRigidBodyProto setFriction(float v) {
            friction = v;
            return this;
        }

        private Float gravityScale;

        CompiledRigidBodyProto setGravityScale(float v) {
            gravityScale = v;
            return this;
        }

        private Float gravityFalloff;

        CompiledRigidBodyProto setGravityFalloff(float v) {
            gravityFalloff = v;
            return this;
        }

        private Float immobile;

        CompiledRigidBodyProto setImmobile(float v) {
            immobile = v;
            return this;
        }

        private Boolean disableWhenHidden;

        CompiledRigidBodyProto setDisableWhenHidden(boolean v) {
            disableWhenHidden = v;
            return this;
        }

        private Boolean disabled;

        CompiledRigidBodyProto setDisabled(boolean v) {
            disabled = v;
            return this;
        }

        private Float additionalInertia;

        CompiledRigidBodyProto setAdditionalInertia(float v) {
            additionalInertia = v;
            return this;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (boneIndex != null) number(out, 1, boneIndex);
            if (immobileRefBoneIndex != null) number(out, 2, immobileRefBoneIndex);
            if (mode != null) number(out, 3, mode);
            if (shapeType != null) number(out, 4, shapeType);
            if (collisionGroup != null) number(out, 5, collisionGroup);
            if (nonCollisionMask != null) number(out, 6, nonCollisionMask);
            if (nonCollisionSet != null) number(out, 7, nonCollisionSet);
            if (shapeParams != null) bytes(out, 8, shapeParams.encode());
            if (localPos != null) bytes(out, 9, localPos.encode());
            if (localRot != null) bytes(out, 10, localRot.encode());
            if (mass != null) scalar(out, 11, mass);
            if (linearDecayRate != null) scalar(out, 12, linearDecayRate);
            if (angularDecayRate != null) scalar(out, 13, angularDecayRate);
            if (restitution != null) scalar(out, 14, restitution);
            if (friction != null) scalar(out, 15, friction);
            if (gravityScale != null) scalar(out, 16, gravityScale);
            if (gravityFalloff != null) scalar(out, 17, gravityFalloff);
            if (immobile != null) scalar(out, 18, immobile);
            if (disableWhenHidden != null) number(out, 19, disableWhenHidden ? 1 : 0);
            if (disabled != null) number(out, 20, disabled ? 1 : 0);
            if (additionalInertia != null) scalar(out, 21, additionalInertia);
            return out.toByteArray();
        }
    }

    static final class CompiledJointProto {

        static CompiledJointProto newBuilder() {
            return new CompiledJointProto();
        }

        CompiledJointProto build() {
            return this;
        }

        private Integer bodyA;

        CompiledJointProto setBodyA(int v) {
            bodyA = v;
            return this;
        }

        private Integer bodyB;

        CompiledJointProto setBodyB(int v) {
            bodyB = v;
            return this;
        }

        private Integer rotLimitType;

        CompiledJointProto setRotLimitType(int v) {
            rotLimitType = v;
            return this;
        }

        private Integer springMode;

        CompiledJointProto setSpringMode(int v) {
            springMode = v;
            return this;
        }

        private Integer targetPose;

        CompiledJointProto setTargetPose(int v) {
            targetPose = v;
            return this;
        }

        private Boolean disableCollisions;

        CompiledJointProto setDisableCollisions(boolean v) {
            disableCollisions = v;
            return this;
        }

        private CompiledVec3Proto localAnchorA;

        CompiledJointProto setLocalAnchorA(CompiledVec3Proto v) {
            localAnchorA = v;
            return this;
        }

        private CompiledVec3Proto localAnchorB;

        CompiledJointProto setLocalAnchorB(CompiledVec3Proto v) {
            localAnchorB = v;
            return this;
        }

        private CompiledQuatProto localFrameA;

        CompiledJointProto setLocalFrameA(CompiledQuatProto v) {
            localFrameA = v;
            return this;
        }

        private CompiledQuatProto localFrameB;

        CompiledJointProto setLocalFrameB(CompiledQuatProto v) {
            localFrameB = v;
            return this;
        }

        private CompiledVec3Proto transMin;

        CompiledJointProto setTransMin(CompiledVec3Proto v) {
            transMin = v;
            return this;
        }

        private CompiledVec3Proto transMax;

        CompiledJointProto setTransMax(CompiledVec3Proto v) {
            transMax = v;
            return this;
        }

        private float[] rotLimit;

        void addRotLimit(float... values) {
            rotLimit = values;
        }

        private CompiledVec3Proto linSpringP1;

        CompiledJointProto setLinSpringP1(CompiledVec3Proto v) {
            linSpringP1 = v;
            return this;
        }

        private CompiledVec3Proto linSpringP2;

        CompiledJointProto setLinSpringP2(CompiledVec3Proto v) {
            linSpringP2 = v;
            return this;
        }

        private CompiledVec3Proto angSpringP1;

        CompiledJointProto setAngSpringP1(CompiledVec3Proto v) {
            angSpringP1 = v;
            return this;
        }

        private CompiledVec3Proto angSpringP2;

        CompiledJointProto setAngSpringP2(CompiledVec3Proto v) {
            angSpringP2 = v;
            return this;
        }

        private Boolean disabled;

        CompiledJointProto setDisabled(boolean v) {
            disabled = v;
            return this;
        }

        private Integer limitPose;

        CompiledJointProto setLimitPose(int v) {
            limitPose = v;
            return this;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (bodyA != null) number(out, 1, bodyA);
            if (bodyB != null) number(out, 2, bodyB);
            if (rotLimitType != null) number(out, 3, rotLimitType);
            if (springMode != null) number(out, 4, springMode);
            if (targetPose != null) number(out, 5, targetPose);
            if (disableCollisions != null) number(out, 6, disableCollisions ? 1 : 0);
            if (localAnchorA != null) bytes(out, 7, localAnchorA.encode());
            if (localAnchorB != null) bytes(out, 8, localAnchorB.encode());
            if (localFrameA != null) bytes(out, 9, localFrameA.encode());
            if (localFrameB != null) bytes(out, 10, localFrameB.encode());
            if (transMin != null) bytes(out, 11, transMin.encode());
            if (transMax != null) bytes(out, 12, transMax.encode());
            // compiled_physics.proto: repeated float rot_limit is packed by proto3.
            var packed = new ByteArrayOutputStream();
            for (float value : rotLimit) {
                int bits = Float.floatToRawIntBits(value);
                for (int shift = 0; shift < 32; shift += 8) packed.write(bits >>> shift);
            }
            bytes(out, 13, packed.toByteArray());
            if (linSpringP1 != null) bytes(out, 14, linSpringP1.encode());
            if (linSpringP2 != null) bytes(out, 15, linSpringP2.encode());
            if (angSpringP1 != null) bytes(out, 16, angSpringP1.encode());
            if (angSpringP2 != null) bytes(out, 17, angSpringP2.encode());
            if (disabled != null) number(out, 18, disabled ? 1 : 0);
            if (limitPose != null) number(out, 19, limitPose);
            return out.toByteArray();
        }
    }

    static final class CompiledDistanceJointProto {

        static CompiledDistanceJointProto newBuilder() {
            return new CompiledDistanceJointProto();
        }

        CompiledDistanceJointProto build() {
            return this;
        }

        private Integer bodyA;

        CompiledDistanceJointProto setBodyA(int v) {
            bodyA = v;
            return this;
        }

        private Integer bodyB;

        CompiledDistanceJointProto setBodyB(int v) {
            bodyB = v;
            return this;
        }

        private Integer springMode;

        CompiledDistanceJointProto setSpringMode(int v) {
            springMode = v;
            return this;
        }

        private Boolean disableCollisions;

        CompiledDistanceJointProto setDisableCollisions(boolean v) {
            disableCollisions = v;
            return this;
        }

        private CompiledVec3Proto localAnchorA;

        CompiledDistanceJointProto setLocalAnchorA(CompiledVec3Proto v) {
            localAnchorA = v;
            return this;
        }

        private CompiledVec3Proto localAnchorB;

        CompiledDistanceJointProto setLocalAnchorB(CompiledVec3Proto v) {
            localAnchorB = v;
            return this;
        }

        private Float minDistance;

        CompiledDistanceJointProto setMinDistance(float v) {
            minDistance = v;
            return this;
        }

        private Float maxDistance;

        CompiledDistanceJointProto setMaxDistance(float v) {
            maxDistance = v;
            return this;
        }

        private Float springP1;

        CompiledDistanceJointProto setSpringP1(float v) {
            springP1 = v;
            return this;
        }

        private Float springP2;

        CompiledDistanceJointProto setSpringP2(float v) {
            springP2 = v;
            return this;
        }

        private Boolean disabled;

        CompiledDistanceJointProto setDisabled(boolean v) {
            disabled = v;
            return this;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (bodyA != null) number(out, 1, bodyA);
            if (bodyB != null) number(out, 2, bodyB);
            if (springMode != null) number(out, 3, springMode);
            if (disableCollisions != null) number(out, 4, disableCollisions ? 1 : 0);
            if (localAnchorA != null) bytes(out, 5, localAnchorA.encode());
            if (localAnchorB != null) bytes(out, 6, localAnchorB.encode());
            if (minDistance != null) scalar(out, 7, minDistance);
            if (maxDistance != null) scalar(out, 8, maxDistance);
            if (springP1 != null) scalar(out, 9, springP1);
            if (springP2 != null) scalar(out, 10, springP2);
            if (disabled != null) number(out, 11, disabled ? 1 : 0);
            return out.toByteArray();
        }
    }

    static final class CompiledParameterSlotProto {

        static CompiledParameterSlotProto newBuilder() {
            return new CompiledParameterSlotProto();
        }

        CompiledParameterSlotProto build() {
            return this;
        }

        private CompiledParameterField field;

        CompiledParameterSlotProto setField(CompiledParameterField v) {
            field = v;
            return this;
        }

        private Integer index;

        CompiledParameterSlotProto setIndex(int v) {
            index = v;
            return this;
        }

        private Integer axis;

        CompiledParameterSlotProto setAxis(int v) {
            axis = v;
            return this;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (field != null) number(out, 1, field.ordinal());
            if (index != null) number(out, 2, index);
            if (axis != null) number(out, 3, axis);
            return out.toByteArray();
        }
    }

    static final class CompiledInitialSlotProto {

        static CompiledInitialSlotProto newBuilder() {
            return new CompiledInitialSlotProto();
        }

        CompiledInitialSlotProto build() {
            return this;
        }

        private CompiledInitialField field;

        CompiledInitialSlotProto setField(CompiledInitialField v) {
            field = v;
            return this;
        }

        private Integer index;

        CompiledInitialSlotProto setIndex(int v) {
            index = v;
            return this;
        }

        private Integer axis;

        CompiledInitialSlotProto setAxis(int v) {
            axis = v;
            return this;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (field != null) number(out, 1, field.ordinal());
            if (index != null) number(out, 2, index);
            if (axis != null) number(out, 3, axis);
            return out.toByteArray();
        }
    }

    static final class CompiledPhysicsSpecProto {

        static CompiledPhysicsSpecProto newBuilder() {
            return new CompiledPhysicsSpecProto();
        }

        CompiledPhysicsSpecProto build() {
            return this;
        }

        private Integer dynamicBoneCount;

        int bodies() {
            return bodies.size();
        }

        int joints() {
            return joints.size();
        }

        int distances() {
            return distanceJoints.size();
        }

        int dynamicBoneCount() {
            return dynamicBoneCount;
        }

        CompiledPhysicsSpecProto setDynamicBoneCount(int v) {
            dynamicBoneCount = v;
            return this;
        }

        private CompiledVec3Proto gravity;

        CompiledPhysicsSpecProto setGravity(CompiledVec3Proto v) {
            gravity = v;
            return this;
        }

        private final List<CompiledBoneProto> bones = new ArrayList<>();

        void addBones(CompiledBoneProto v) {
            bones.add(v);
        }

        private final List<CompiledRigidBodyProto> bodies = new ArrayList<>();

        void addBodies(CompiledRigidBodyProto v) {
            bodies.add(v);
        }

        private final List<CompiledJointProto> joints = new ArrayList<>();

        void addJoints(CompiledJointProto v) {
            joints.add(v);
        }

        private final List<CompiledDistanceJointProto> distanceJoints = new ArrayList<>();

        void addDistanceJoints(CompiledDistanceJointProto v) {
            distanceJoints.add(v);
        }

        private final List<CompiledParameterSlotProto> slots = new ArrayList<>();

        CompiledPhysicsSpecProto addAllSlots(List<CompiledParameterSlotProto> v) {
            slots.addAll(v);
            return this;
        }

        private final List<CompiledInitialSlotProto> initialSlots = new ArrayList<>();

        CompiledPhysicsSpecProto addAllInitialSlots(List<CompiledInitialSlotProto> v) {
            initialSlots.addAll(v);
            return this;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (dynamicBoneCount != null) number(out, 1, dynamicBoneCount);
            if (gravity != null) bytes(out, 2, gravity.encode());
            for (var entry : bones) bytes(out, 3, entry.encode());
            for (var entry : bodies) bytes(out, 4, entry.encode());
            for (var entry : joints) bytes(out, 5, entry.encode());
            for (var entry : distanceJoints) bytes(out, 6, entry.encode());
            for (var entry : slots) bytes(out, 7, entry.encode());
            for (var entry : initialSlots) bytes(out, 8, entry.encode());
            return out.toByteArray();
        }
    }
}
