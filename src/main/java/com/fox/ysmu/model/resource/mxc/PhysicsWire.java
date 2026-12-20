package com.fox.ysmu.model.resource.mxc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Generated from the CC0 common/program.proto and asset/model/data/physics.proto at 9f11443.
 * Uses the 1.7 port's bounded MixelMessage reader. Builders never escape the admission package.
 */
final class PhysicsWire {

    private PhysicsWire() {}

    private static void varint(ByteArrayOutputStream out, long n) {
        while (n >= 128) {
            out.write((int) n | 128);
            n >>>= 7;
        }
        out.write((int) n);
    }

    static void bytes(ByteArrayOutputStream out, int id, byte[] bytes) {
        varint(out, id * 8 + 2);
        varint(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    static void number(ByteArrayOutputStream out, int id, int value) {
        varint(out, id * 8);
        varint(out, Integer.toUnsignedLong(value));
    }

    static void scalar(ByteArrayOutputStream out, int id, float value) {
        varint(out, id * 8 + 5);
        int bits = Float.floatToIntBits(value);
        for (int i = 0; i < 32; i += 8) out.write(bits >>> i);
    }

    enum PhysicsMode {

        MODE_0_BONE,
        MODE_1_PHYSICS,
        MODE_2_PHYSICS_BONE,
        UNRECOGNIZED;

        static PhysicsMode decode(int n) {
            return n < UNRECOGNIZED.ordinal() ? values()[n] : UNRECOGNIZED;
        }
    }

    enum PhysicsTargetPose {

        REST_POSE,
        ANIMATION,
        UNRECOGNIZED;

        static PhysicsTargetPose decode(int n) {
            return n < UNRECOGNIZED.ordinal() ? values()[n] : UNRECOGNIZED;
        }
    }

    enum PhysicsObject {

        OBJECT_UNSPECIFIED,
        MODEL,
        BODY,
        JOINT,
        DISTANCE,
        UNRECOGNIZED;

        static PhysicsObject decode(int n) {
            return n < UNRECOGNIZED.ordinal() ? values()[n] : UNRECOGNIZED;
        }
    }

    enum PhysicsQuantity {

        QUANTITY_UNSPECIFIED,
        ACTIVE,
        GRAVITY,
        GRAVITY_SCALE,
        GRAVITY_FALLOFF,
        LINEAR_DAMPING,
        ANGULAR_DAMPING,
        IMMOBILE,
        FRICTION,
        RESTITUTION,
        TARGET_POSE,
        CONE_HALF_ANGLE,
        LINEAR_FREQUENCY_HZ,
        ANGULAR_FREQUENCY_HZ,
        LINEAR_DAMPING_RATIO,
        ANGULAR_DAMPING_RATIO,
        LINEAR_STIFFNESS,
        ANGULAR_STIFFNESS,
        LINEAR_SPRING_DAMPING,
        ANGULAR_SPRING_DAMPING,
        MIN_DISTANCE,
        MAX_DISTANCE,
        FREQUENCY_HZ,
        DAMPING_RATIO,
        STIFFNESS,
        DAMPING,
        CHAIN_PULL,
        CHAIN_SPRING,
        STRETCH,
        COMPRESS,
        LINK_PULL,
        LINK_SPRING,
        RADIUS,
        HALF_HEIGHT,
        HALF_EXTENTS,
        LOCAL_POSITION,
        MASS,
        TWIST_MIN,
        TWIST_MAX,
        SWING_Y_MIN,
        SWING_Y_MAX,
        SWING_Z_MIN,
        SWING_Z_MAX,
        CHAIN_RADIUS,
        UNRECOGNIZED;

        static PhysicsQuantity decode(int n) {
            return n < UNRECOGNIZED.ordinal() ? values()[n] : UNRECOGNIZED;
        }
    }

    static final class ProgramProto {

        private Integer format = 0;
        private byte[] bytecode;
        private String source;

        static ProgramProto newBuilder() {
            return new ProgramProto();
        }

        ProgramProto build() {
            return this;
        }

        ProgramProto setFormat(int v) {
            format = v;
            return this;
        }

        boolean hasFormat() {
            return format != null;
        }

        Integer formatUnsafe() {
            return format;
        }

        Integer format() {
            return format;
        }

        ProgramProto setBytecode(byte[] v) {
            bytecode = v;
            return this;
        }

        boolean hasBytecode() {
            return bytecode != null;
        }

        byte[] bytecodeUnsafe() {
            return bytecode;
        }

        byte[] bytecode() {
            return bytecode;
        }

        ProgramProto setSource(String v) {
            source = v;
            return this;
        }

        boolean hasSource() {
            return source != null;
        }

        String sourceUnsafe() {
            return source;
        }

        String source() {
            return source;
        }

        static ProgramProto read(MixelMessage input) throws IOException {
            var result = new ProgramProto();
            if (input.has(1)) result.setFormat(input.integer(1));
            if (input.has(2)) result.setBytecode(input.bytes(2));
            if (input.has(3) && (input.has(2))) throw new IOException("Conflicting Payload in Program");
            if (input.has(3)) result.setSource(input.text(3));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (format != null) number(out, 1, format);
            if (bytecode != null) bytes(out, 2, bytecode);
            if (source != null) bytes(out, 3, source.getBytes(StandardCharsets.UTF_8));
            return out.toByteArray();
        }
    }

    static final class PhysicsVec3Proto {

        private Float x;
        private Float y;
        private Float z;

        static PhysicsVec3Proto newBuilder() {
            return new PhysicsVec3Proto();
        }

        PhysicsVec3Proto build() {
            return this;
        }

        PhysicsVec3Proto setX(float v) {
            x = v;
            return this;
        }

        boolean hasX() {
            return x != null;
        }

        Float xUnsafe() {
            return x;
        }

        Optional<Float> x() {
            return Optional.ofNullable(x);
        }

        PhysicsVec3Proto setY(float v) {
            y = v;
            return this;
        }

        boolean hasY() {
            return y != null;
        }

        Float yUnsafe() {
            return y;
        }

        Optional<Float> y() {
            return Optional.ofNullable(y);
        }

        PhysicsVec3Proto setZ(float v) {
            z = v;
            return this;
        }

        boolean hasZ() {
            return z != null;
        }

        Float zUnsafe() {
            return z;
        }

        Optional<Float> z() {
            return Optional.ofNullable(z);
        }

        static PhysicsVec3Proto read(MixelMessage input) throws IOException {
            var result = new PhysicsVec3Proto();
            if (input.has(1)) result.setX(input.scalar(1));
            if (input.has(2)) result.setY(input.scalar(2));
            if (input.has(3)) result.setZ(input.scalar(3));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (x != null) scalar(out, 1, x);
            if (y != null) scalar(out, 2, y);
            if (z != null) scalar(out, 3, z);
            return out.toByteArray();
        }
    }

    static final class PhysicsQuatProto {

        private Float x;
        private Float y;
        private Float z;
        private Float w;

        static PhysicsQuatProto newBuilder() {
            return new PhysicsQuatProto();
        }

        PhysicsQuatProto build() {
            return this;
        }

        PhysicsQuatProto setX(float v) {
            x = v;
            return this;
        }

        boolean hasX() {
            return x != null;
        }

        Float xUnsafe() {
            return x;
        }

        Optional<Float> x() {
            return Optional.ofNullable(x);
        }

        PhysicsQuatProto setY(float v) {
            y = v;
            return this;
        }

        boolean hasY() {
            return y != null;
        }

        Float yUnsafe() {
            return y;
        }

        Optional<Float> y() {
            return Optional.ofNullable(y);
        }

        PhysicsQuatProto setZ(float v) {
            z = v;
            return this;
        }

        boolean hasZ() {
            return z != null;
        }

        Float zUnsafe() {
            return z;
        }

        Optional<Float> z() {
            return Optional.ofNullable(z);
        }

        PhysicsQuatProto setW(float v) {
            w = v;
            return this;
        }

        boolean hasW() {
            return w != null;
        }

        Float wUnsafe() {
            return w;
        }

        Optional<Float> w() {
            return Optional.ofNullable(w);
        }

        static PhysicsQuatProto read(MixelMessage input) throws IOException {
            var result = new PhysicsQuatProto();
            if (input.has(1)) result.setX(input.scalar(1));
            if (input.has(2)) result.setY(input.scalar(2));
            if (input.has(3)) result.setZ(input.scalar(3));
            if (input.has(4)) result.setW(input.scalar(4));
            return result;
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

    static final class PhysicsNoneProto {

        static PhysicsNoneProto newBuilder() {
            return new PhysicsNoneProto();
        }

        PhysicsNoneProto build() {
            return this;
        }

        static PhysicsNoneProto read(MixelMessage input) throws IOException {
            var result = new PhysicsNoneProto();
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            return out.toByteArray();
        }
    }

    static final class PhysicsSphereProto {

        private Float radius;

        static PhysicsSphereProto newBuilder() {
            return new PhysicsSphereProto();
        }

        PhysicsSphereProto build() {
            return this;
        }

        PhysicsSphereProto setRadius(float v) {
            radius = v;
            return this;
        }

        boolean hasRadius() {
            return radius != null;
        }

        Float radiusUnsafe() {
            return radius;
        }

        Optional<Float> radius() {
            return Optional.ofNullable(radius);
        }

        static PhysicsSphereProto read(MixelMessage input) throws IOException {
            var result = new PhysicsSphereProto();
            if (input.has(1)) result.setRadius(input.scalar(1));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (radius != null) scalar(out, 1, radius);
            return out.toByteArray();
        }
    }

    static final class PhysicsBoxProto {

        private PhysicsVec3Proto halfExtents;

        static PhysicsBoxProto newBuilder() {
            return new PhysicsBoxProto();
        }

        PhysicsBoxProto build() {
            return this;
        }

        PhysicsBoxProto setHalfExtents(PhysicsVec3Proto v) {
            halfExtents = v;
            return this;
        }

        boolean hasHalfExtents() {
            return halfExtents != null;
        }

        PhysicsVec3Proto halfExtentsUnsafe() {
            return halfExtents;
        }

        PhysicsVec3Proto halfExtents() {
            return halfExtents;
        }

        static PhysicsBoxProto read(MixelMessage input) throws IOException {
            var result = new PhysicsBoxProto();
            if (input.has(1)) result.setHalfExtents(PhysicsVec3Proto.read(input.message(1)));
            else throw new IOException("Missing PhysicsBox.halfExtents");
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (halfExtents != null) bytes(out, 1, halfExtents.encode());
            return out.toByteArray();
        }
    }

    static final class PhysicsCapsuleProto {

        private Float radius;
        private Float halfHeight;

        static PhysicsCapsuleProto newBuilder() {
            return new PhysicsCapsuleProto();
        }

        PhysicsCapsuleProto build() {
            return this;
        }

        PhysicsCapsuleProto setRadius(float v) {
            radius = v;
            return this;
        }

        boolean hasRadius() {
            return radius != null;
        }

        Float radiusUnsafe() {
            return radius;
        }

        Optional<Float> radius() {
            return Optional.ofNullable(radius);
        }

        PhysicsCapsuleProto setHalfHeight(float v) {
            halfHeight = v;
            return this;
        }

        boolean hasHalfHeight() {
            return halfHeight != null;
        }

        Float halfHeightUnsafe() {
            return halfHeight;
        }

        Optional<Float> halfHeight() {
            return Optional.ofNullable(halfHeight);
        }

        static PhysicsCapsuleProto read(MixelMessage input) throws IOException {
            var result = new PhysicsCapsuleProto();
            if (input.has(1)) result.setRadius(input.scalar(1));
            if (input.has(2)) result.setHalfHeight(input.scalar(2));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (radius != null) scalar(out, 1, radius);
            if (halfHeight != null) scalar(out, 2, halfHeight);
            return out.toByteArray();
        }
    }

    static final class PhysicsRigidBodyProto {

        private String name;
        private PhysicsMode mode;
        private String bone;
        private PhysicsNoneProto none;
        private PhysicsSphereProto sphere;
        private PhysicsBoxProto box;
        private PhysicsCapsuleProto capsule;
        private PhysicsVec3Proto localPosition;
        private PhysicsQuatProto localRotation;
        private Integer collisionGroup;
        private Integer nonCollisionMask;
        private Float mass;
        private Float linearDamping;
        private Float angularDamping;
        private Float restitution;
        private Float friction;
        private Float gravityScale;
        private Float gravityFalloff;
        private Float immobile;
        private String immobileRefBone;
        private Boolean disableWhenHidden;
        private Integer nonCollisionSet;
        private Boolean active;
        private Float additionalInertia;

        static PhysicsRigidBodyProto newBuilder() {
            return new PhysicsRigidBodyProto();
        }

        PhysicsRigidBodyProto build() {
            return this;
        }

        enum ShapeCase {
            NONE,
            SPHERE,
            BOX,
            CAPSULE,
            UNSET
        }

        ShapeCase shapeCase() {
            if (none != null) return ShapeCase.NONE;
            if (sphere != null) return ShapeCase.SPHERE;
            if (box != null) return ShapeCase.BOX;
            if (capsule != null) return ShapeCase.CAPSULE;
            return ShapeCase.UNSET;
        }

        boolean hasShape() {
            return shapeCase() != ShapeCase.UNSET;
        }

        PhysicsRigidBodyProto setName(String v) {
            name = v;
            return this;
        }

        boolean hasName() {
            return name != null;
        }

        String nameUnsafe() {
            return name;
        }

        Optional<String> name() {
            return Optional.ofNullable(name);
        }

        PhysicsRigidBodyProto setMode(PhysicsMode v) {
            mode = v;
            return this;
        }

        boolean hasMode() {
            return mode != null;
        }

        PhysicsMode modeUnsafe() {
            return mode;
        }

        Optional<PhysicsMode> mode() {
            return Optional.ofNullable(mode);
        }

        PhysicsRigidBodyProto setBone(String v) {
            bone = v;
            return this;
        }

        boolean hasBone() {
            return bone != null;
        }

        String boneUnsafe() {
            return bone;
        }

        Optional<String> bone() {
            return Optional.ofNullable(bone);
        }

        PhysicsRigidBodyProto setNone(PhysicsNoneProto v) {
            none = v;
            return this;
        }

        boolean hasNone() {
            return none != null;
        }

        PhysicsNoneProto noneUnsafe() {
            return none;
        }

        PhysicsNoneProto none() {
            return none;
        }

        PhysicsRigidBodyProto setSphere(PhysicsSphereProto v) {
            sphere = v;
            return this;
        }

        boolean hasSphere() {
            return sphere != null;
        }

        PhysicsSphereProto sphereUnsafe() {
            return sphere;
        }

        PhysicsSphereProto sphere() {
            return sphere;
        }

        PhysicsRigidBodyProto setBox(PhysicsBoxProto v) {
            box = v;
            return this;
        }

        boolean hasBox() {
            return box != null;
        }

        PhysicsBoxProto boxUnsafe() {
            return box;
        }

        PhysicsBoxProto box() {
            return box;
        }

        PhysicsRigidBodyProto setCapsule(PhysicsCapsuleProto v) {
            capsule = v;
            return this;
        }

        boolean hasCapsule() {
            return capsule != null;
        }

        PhysicsCapsuleProto capsuleUnsafe() {
            return capsule;
        }

        PhysicsCapsuleProto capsule() {
            return capsule;
        }

        PhysicsRigidBodyProto setLocalPosition(PhysicsVec3Proto v) {
            localPosition = v;
            return this;
        }

        boolean hasLocalPosition() {
            return localPosition != null;
        }

        PhysicsVec3Proto localPositionUnsafe() {
            return localPosition;
        }

        PhysicsVec3Proto localPosition() {
            return localPosition;
        }

        PhysicsRigidBodyProto setLocalRotation(PhysicsQuatProto v) {
            localRotation = v;
            return this;
        }

        PhysicsRigidBodyProto withLocalRotation(PhysicsQuatProto v) {
            return setLocalRotation(v);
        }

        boolean hasLocalRotation() {
            return localRotation != null;
        }

        PhysicsQuatProto localRotationUnsafe() {
            return localRotation;
        }

        PhysicsQuatProto localRotation() {
            return localRotation;
        }

        PhysicsRigidBodyProto setCollisionGroup(int v) {
            collisionGroup = v;
            return this;
        }

        boolean hasCollisionGroup() {
            return collisionGroup != null;
        }

        Integer collisionGroupUnsafe() {
            return collisionGroup;
        }

        Optional<Integer> collisionGroup() {
            return Optional.ofNullable(collisionGroup);
        }

        PhysicsRigidBodyProto setNonCollisionMask(int v) {
            nonCollisionMask = v;
            return this;
        }

        boolean hasNonCollisionMask() {
            return nonCollisionMask != null;
        }

        Integer nonCollisionMaskUnsafe() {
            return nonCollisionMask;
        }

        Optional<Integer> nonCollisionMask() {
            return Optional.ofNullable(nonCollisionMask);
        }

        PhysicsRigidBodyProto setMass(float v) {
            mass = v;
            return this;
        }

        boolean hasMass() {
            return mass != null;
        }

        Float massUnsafe() {
            return mass;
        }

        Optional<Float> mass() {
            return Optional.ofNullable(mass);
        }

        PhysicsRigidBodyProto setLinearDamping(float v) {
            linearDamping = v;
            return this;
        }

        boolean hasLinearDamping() {
            return linearDamping != null;
        }

        Float linearDampingUnsafe() {
            return linearDamping;
        }

        Optional<Float> linearDamping() {
            return Optional.ofNullable(linearDamping);
        }

        PhysicsRigidBodyProto setAngularDamping(float v) {
            angularDamping = v;
            return this;
        }

        boolean hasAngularDamping() {
            return angularDamping != null;
        }

        Float angularDampingUnsafe() {
            return angularDamping;
        }

        Optional<Float> angularDamping() {
            return Optional.ofNullable(angularDamping);
        }

        PhysicsRigidBodyProto setRestitution(float v) {
            restitution = v;
            return this;
        }

        boolean hasRestitution() {
            return restitution != null;
        }

        Float restitutionUnsafe() {
            return restitution;
        }

        Optional<Float> restitution() {
            return Optional.ofNullable(restitution);
        }

        PhysicsRigidBodyProto setFriction(float v) {
            friction = v;
            return this;
        }

        boolean hasFriction() {
            return friction != null;
        }

        Float frictionUnsafe() {
            return friction;
        }

        Optional<Float> friction() {
            return Optional.ofNullable(friction);
        }

        PhysicsRigidBodyProto setGravityScale(float v) {
            gravityScale = v;
            return this;
        }

        boolean hasGravityScale() {
            return gravityScale != null;
        }

        Float gravityScaleUnsafe() {
            return gravityScale;
        }

        Optional<Float> gravityScale() {
            return Optional.ofNullable(gravityScale);
        }

        PhysicsRigidBodyProto setGravityFalloff(float v) {
            gravityFalloff = v;
            return this;
        }

        boolean hasGravityFalloff() {
            return gravityFalloff != null;
        }

        Float gravityFalloffUnsafe() {
            return gravityFalloff;
        }

        Optional<Float> gravityFalloff() {
            return Optional.ofNullable(gravityFalloff);
        }

        PhysicsRigidBodyProto setImmobile(float v) {
            immobile = v;
            return this;
        }

        boolean hasImmobile() {
            return immobile != null;
        }

        Float immobileUnsafe() {
            return immobile;
        }

        Optional<Float> immobile() {
            return Optional.ofNullable(immobile);
        }

        PhysicsRigidBodyProto setImmobileRefBone(String v) {
            immobileRefBone = v;
            return this;
        }

        boolean hasImmobileRefBone() {
            return immobileRefBone != null;
        }

        String immobileRefBoneUnsafe() {
            return immobileRefBone;
        }

        Optional<String> immobileRefBone() {
            return Optional.ofNullable(immobileRefBone);
        }

        PhysicsRigidBodyProto setDisableWhenHidden(boolean v) {
            disableWhenHidden = v;
            return this;
        }

        boolean hasDisableWhenHidden() {
            return disableWhenHidden != null;
        }

        Boolean disableWhenHiddenUnsafe() {
            return disableWhenHidden;
        }

        Optional<Boolean> disableWhenHidden() {
            return Optional.ofNullable(disableWhenHidden);
        }

        PhysicsRigidBodyProto setNonCollisionSet(int v) {
            nonCollisionSet = v;
            return this;
        }

        boolean hasNonCollisionSet() {
            return nonCollisionSet != null;
        }

        Integer nonCollisionSetUnsafe() {
            return nonCollisionSet;
        }

        Optional<Integer> nonCollisionSet() {
            return Optional.ofNullable(nonCollisionSet);
        }

        PhysicsRigidBodyProto setActive(boolean v) {
            active = v;
            return this;
        }

        boolean hasActive() {
            return active != null;
        }

        Boolean activeUnsafe() {
            return active;
        }

        Optional<Boolean> active() {
            return Optional.ofNullable(active);
        }

        PhysicsRigidBodyProto setAdditionalInertia(float v) {
            additionalInertia = v;
            return this;
        }

        boolean hasAdditionalInertia() {
            return additionalInertia != null;
        }

        Float additionalInertiaUnsafe() {
            return additionalInertia;
        }

        Optional<Float> additionalInertia() {
            return Optional.ofNullable(additionalInertia);
        }

        static PhysicsRigidBodyProto read(MixelMessage input) throws IOException {
            var result = new PhysicsRigidBodyProto();
            if (input.has(1)) result.setName(input.text(1));
            if (input.has(2)) result.setMode(PhysicsMode.decode(input.integer(2)));
            if (input.has(3)) result.setBone(input.text(3));
            if (input.has(4)) result.setNone(PhysicsNoneProto.read(input.message(4)));
            if (input.has(5) && (input.has(4))) throw new IOException("Conflicting Shape in PhysicsRigidBody");
            if (input.has(5)) result.setSphere(PhysicsSphereProto.read(input.message(5)));
            if (input.has(6) && (input.has(4) || input.has(5)))
                throw new IOException("Conflicting Shape in PhysicsRigidBody");
            if (input.has(6)) result.setBox(PhysicsBoxProto.read(input.message(6)));
            if (input.has(7) && (input.has(4) || input.has(5) || input.has(6)))
                throw new IOException("Conflicting Shape in PhysicsRigidBody");
            if (input.has(7)) result.setCapsule(PhysicsCapsuleProto.read(input.message(7)));
            if (input.has(8)) result.setLocalPosition(PhysicsVec3Proto.read(input.message(8)));
            else throw new IOException("Missing PhysicsRigidBody.localPosition");
            if (input.has(9)) result.setLocalRotation(PhysicsQuatProto.read(input.message(9)));
            else throw new IOException("Missing PhysicsRigidBody.localRotation");
            if (input.has(10)) result.setCollisionGroup(input.integer(10));
            if (input.has(11)) result.setNonCollisionMask(input.integer(11));
            if (input.has(12)) result.setMass(input.scalar(12));
            if (input.has(13)) result.setLinearDamping(input.scalar(13));
            if (input.has(14)) result.setAngularDamping(input.scalar(14));
            if (input.has(15)) result.setRestitution(input.scalar(15));
            if (input.has(16)) result.setFriction(input.scalar(16));
            if (input.has(17)) result.setGravityScale(input.scalar(17));
            if (input.has(18)) result.setGravityFalloff(input.scalar(18));
            if (input.has(19)) result.setImmobile(input.scalar(19));
            if (input.has(20)) result.setImmobileRefBone(input.text(20));
            if (input.has(21)) result.setDisableWhenHidden(input.number(21) != 0);
            if (input.has(22)) result.setNonCollisionSet(input.integer(22));
            if (input.has(23)) result.setActive(input.number(23) != 0);
            if (input.has(24)) result.setAdditionalInertia(input.scalar(24));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (name != null) bytes(out, 1, name.getBytes(StandardCharsets.UTF_8));
            if (mode != null) number(out, 2, mode.ordinal());
            if (bone != null) bytes(out, 3, bone.getBytes(StandardCharsets.UTF_8));
            if (none != null) bytes(out, 4, none.encode());
            if (sphere != null) bytes(out, 5, sphere.encode());
            if (box != null) bytes(out, 6, box.encode());
            if (capsule != null) bytes(out, 7, capsule.encode());
            if (localPosition != null) bytes(out, 8, localPosition.encode());
            if (localRotation != null) bytes(out, 9, localRotation.encode());
            if (collisionGroup != null) number(out, 10, collisionGroup);
            if (nonCollisionMask != null) number(out, 11, nonCollisionMask);
            if (mass != null) scalar(out, 12, mass);
            if (linearDamping != null) scalar(out, 13, linearDamping);
            if (angularDamping != null) scalar(out, 14, angularDamping);
            if (restitution != null) scalar(out, 15, restitution);
            if (friction != null) scalar(out, 16, friction);
            if (gravityScale != null) scalar(out, 17, gravityScale);
            if (gravityFalloff != null) scalar(out, 18, gravityFalloff);
            if (immobile != null) scalar(out, 19, immobile);
            if (immobileRefBone != null) bytes(out, 20, immobileRefBone.getBytes(StandardCharsets.UTF_8));
            if (disableWhenHidden != null) number(out, 21, disableWhenHidden ? 1 : 0);
            if (nonCollisionSet != null) number(out, 22, nonCollisionSet);
            if (active != null) number(out, 23, active ? 1 : 0);
            if (additionalInertia != null) scalar(out, 24, additionalInertia);
            return out.toByteArray();
        }
    }

    static final class PhysicsSwingTwistLimitProto {

        private Float twistMin;
        private Float twistMax;
        private Float swingYMin;
        private Float swingYMax;
        private Float swingZMin;
        private Float swingZMax;

        static PhysicsSwingTwistLimitProto newBuilder() {
            return new PhysicsSwingTwistLimitProto();
        }

        PhysicsSwingTwistLimitProto build() {
            return this;
        }

        PhysicsSwingTwistLimitProto setTwistMin(float v) {
            twistMin = v;
            return this;
        }

        boolean hasTwistMin() {
            return twistMin != null;
        }

        Float twistMinUnsafe() {
            return twistMin;
        }

        Optional<Float> twistMin() {
            return Optional.ofNullable(twistMin);
        }

        PhysicsSwingTwistLimitProto setTwistMax(float v) {
            twistMax = v;
            return this;
        }

        boolean hasTwistMax() {
            return twistMax != null;
        }

        Float twistMaxUnsafe() {
            return twistMax;
        }

        Optional<Float> twistMax() {
            return Optional.ofNullable(twistMax);
        }

        PhysicsSwingTwistLimitProto setSwingYMin(float v) {
            swingYMin = v;
            return this;
        }

        boolean hasSwingYMin() {
            return swingYMin != null;
        }

        Float swingYMinUnsafe() {
            return swingYMin;
        }

        Optional<Float> swingYMin() {
            return Optional.ofNullable(swingYMin);
        }

        PhysicsSwingTwistLimitProto setSwingYMax(float v) {
            swingYMax = v;
            return this;
        }

        boolean hasSwingYMax() {
            return swingYMax != null;
        }

        Float swingYMaxUnsafe() {
            return swingYMax;
        }

        Optional<Float> swingYMax() {
            return Optional.ofNullable(swingYMax);
        }

        PhysicsSwingTwistLimitProto setSwingZMin(float v) {
            swingZMin = v;
            return this;
        }

        boolean hasSwingZMin() {
            return swingZMin != null;
        }

        Float swingZMinUnsafe() {
            return swingZMin;
        }

        Optional<Float> swingZMin() {
            return Optional.ofNullable(swingZMin);
        }

        PhysicsSwingTwistLimitProto setSwingZMax(float v) {
            swingZMax = v;
            return this;
        }

        boolean hasSwingZMax() {
            return swingZMax != null;
        }

        Float swingZMaxUnsafe() {
            return swingZMax;
        }

        Optional<Float> swingZMax() {
            return Optional.ofNullable(swingZMax);
        }

        static PhysicsSwingTwistLimitProto read(MixelMessage input) throws IOException {
            var result = new PhysicsSwingTwistLimitProto();
            if (input.has(1)) result.setTwistMin(input.scalar(1));
            if (input.has(2)) result.setTwistMax(input.scalar(2));
            if (input.has(3)) result.setSwingYMin(input.scalar(3));
            if (input.has(4)) result.setSwingYMax(input.scalar(4));
            if (input.has(5)) result.setSwingZMin(input.scalar(5));
            if (input.has(6)) result.setSwingZMax(input.scalar(6));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (twistMin != null) scalar(out, 1, twistMin);
            if (twistMax != null) scalar(out, 2, twistMax);
            if (swingYMin != null) scalar(out, 3, swingYMin);
            if (swingYMax != null) scalar(out, 4, swingYMax);
            if (swingZMin != null) scalar(out, 5, swingZMin);
            if (swingZMax != null) scalar(out, 6, swingZMax);
            return out.toByteArray();
        }
    }

    static final class PhysicsConeLimitProto {

        private Float twistMin;
        private Float twistMax;
        private Float coneHalfAngle;

        static PhysicsConeLimitProto newBuilder() {
            return new PhysicsConeLimitProto();
        }

        PhysicsConeLimitProto build() {
            return this;
        }

        PhysicsConeLimitProto setTwistMin(float v) {
            twistMin = v;
            return this;
        }

        boolean hasTwistMin() {
            return twistMin != null;
        }

        Float twistMinUnsafe() {
            return twistMin;
        }

        Optional<Float> twistMin() {
            return Optional.ofNullable(twistMin);
        }

        PhysicsConeLimitProto setTwistMax(float v) {
            twistMax = v;
            return this;
        }

        boolean hasTwistMax() {
            return twistMax != null;
        }

        Float twistMaxUnsafe() {
            return twistMax;
        }

        Optional<Float> twistMax() {
            return Optional.ofNullable(twistMax);
        }

        PhysicsConeLimitProto setConeHalfAngle(float v) {
            coneHalfAngle = v;
            return this;
        }

        boolean hasConeHalfAngle() {
            return coneHalfAngle != null;
        }

        Float coneHalfAngleUnsafe() {
            return coneHalfAngle;
        }

        Optional<Float> coneHalfAngle() {
            return Optional.ofNullable(coneHalfAngle);
        }

        static PhysicsConeLimitProto read(MixelMessage input) throws IOException {
            var result = new PhysicsConeLimitProto();
            if (input.has(1)) result.setTwistMin(input.scalar(1));
            if (input.has(2)) result.setTwistMax(input.scalar(2));
            if (input.has(3)) result.setConeHalfAngle(input.scalar(3));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (twistMin != null) scalar(out, 1, twistMin);
            if (twistMax != null) scalar(out, 2, twistMax);
            if (coneHalfAngle != null) scalar(out, 3, coneHalfAngle);
            return out.toByteArray();
        }
    }

    static final class PhysicsAxisDampingProto {

        private Float x;
        private Float y;
        private Float z;

        static PhysicsAxisDampingProto newBuilder() {
            return new PhysicsAxisDampingProto();
        }

        PhysicsAxisDampingProto build() {
            return this;
        }

        PhysicsAxisDampingProto setX(float v) {
            x = v;
            return this;
        }

        boolean hasX() {
            return x != null;
        }

        Float xUnsafe() {
            return x;
        }

        Optional<Float> x() {
            return Optional.ofNullable(x);
        }

        PhysicsAxisDampingProto setY(float v) {
            y = v;
            return this;
        }

        boolean hasY() {
            return y != null;
        }

        Float yUnsafe() {
            return y;
        }

        Optional<Float> y() {
            return Optional.ofNullable(y);
        }

        PhysicsAxisDampingProto setZ(float v) {
            z = v;
            return this;
        }

        boolean hasZ() {
            return z != null;
        }

        Float zUnsafe() {
            return z;
        }

        Optional<Float> z() {
            return Optional.ofNullable(z);
        }

        static PhysicsAxisDampingProto read(MixelMessage input) throws IOException {
            var result = new PhysicsAxisDampingProto();
            if (input.has(1)) result.setX(input.scalar(1));
            if (input.has(2)) result.setY(input.scalar(2));
            if (input.has(3)) result.setZ(input.scalar(3));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (x != null) scalar(out, 1, x);
            if (y != null) scalar(out, 2, y);
            if (z != null) scalar(out, 3, z);
            return out.toByteArray();
        }
    }

    static final class PhysicsStiffnessSpringProto {

        private PhysicsVec3Proto linearStiffness;
        private PhysicsVec3Proto angularStiffness;
        private PhysicsAxisDampingProto linearDamping;
        private PhysicsAxisDampingProto angularDamping;

        static PhysicsStiffnessSpringProto newBuilder() {
            return new PhysicsStiffnessSpringProto();
        }

        PhysicsStiffnessSpringProto build() {
            return this;
        }

        PhysicsStiffnessSpringProto setLinearStiffness(PhysicsVec3Proto v) {
            linearStiffness = v;
            return this;
        }

        boolean hasLinearStiffness() {
            return linearStiffness != null;
        }

        PhysicsVec3Proto linearStiffnessUnsafe() {
            return linearStiffness;
        }

        PhysicsVec3Proto linearStiffness() {
            return linearStiffness;
        }

        PhysicsStiffnessSpringProto setAngularStiffness(PhysicsVec3Proto v) {
            angularStiffness = v;
            return this;
        }

        boolean hasAngularStiffness() {
            return angularStiffness != null;
        }

        PhysicsVec3Proto angularStiffnessUnsafe() {
            return angularStiffness;
        }

        PhysicsVec3Proto angularStiffness() {
            return angularStiffness;
        }

        PhysicsStiffnessSpringProto setLinearDamping(PhysicsAxisDampingProto v) {
            linearDamping = v;
            return this;
        }

        boolean hasLinearDamping() {
            return linearDamping != null;
        }

        PhysicsAxisDampingProto linearDampingUnsafe() {
            return linearDamping;
        }

        Optional<PhysicsAxisDampingProto> linearDamping() {
            return Optional.ofNullable(linearDamping);
        }

        PhysicsStiffnessSpringProto setAngularDamping(PhysicsAxisDampingProto v) {
            angularDamping = v;
            return this;
        }

        boolean hasAngularDamping() {
            return angularDamping != null;
        }

        PhysicsAxisDampingProto angularDampingUnsafe() {
            return angularDamping;
        }

        Optional<PhysicsAxisDampingProto> angularDamping() {
            return Optional.ofNullable(angularDamping);
        }

        static PhysicsStiffnessSpringProto read(MixelMessage input) throws IOException {
            var result = new PhysicsStiffnessSpringProto();
            if (input.has(1)) result.setLinearStiffness(PhysicsVec3Proto.read(input.message(1)));
            else throw new IOException("Missing PhysicsStiffnessSpring.linearStiffness");
            if (input.has(2)) result.setAngularStiffness(PhysicsVec3Proto.read(input.message(2)));
            else throw new IOException("Missing PhysicsStiffnessSpring.angularStiffness");
            if (input.has(3)) result.setLinearDamping(PhysicsAxisDampingProto.read(input.message(3)));
            if (input.has(4)) result.setAngularDamping(PhysicsAxisDampingProto.read(input.message(4)));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (linearStiffness != null) bytes(out, 1, linearStiffness.encode());
            if (angularStiffness != null) bytes(out, 2, angularStiffness.encode());
            if (linearDamping != null) bytes(out, 3, linearDamping.encode());
            if (angularDamping != null) bytes(out, 4, angularDamping.encode());
            return out.toByteArray();
        }
    }

    static final class PhysicsFrequencySpringProto {

        private PhysicsVec3Proto linearFrequencyHz;
        private PhysicsVec3Proto angularFrequencyHz;
        private PhysicsVec3Proto linearDampingRatio;
        private PhysicsVec3Proto angularDampingRatio;

        static PhysicsFrequencySpringProto newBuilder() {
            return new PhysicsFrequencySpringProto();
        }

        PhysicsFrequencySpringProto build() {
            return this;
        }

        PhysicsFrequencySpringProto setLinearFrequencyHz(PhysicsVec3Proto v) {
            linearFrequencyHz = v;
            return this;
        }

        boolean hasLinearFrequencyHz() {
            return linearFrequencyHz != null;
        }

        PhysicsVec3Proto linearFrequencyHzUnsafe() {
            return linearFrequencyHz;
        }

        PhysicsVec3Proto linearFrequencyHz() {
            return linearFrequencyHz;
        }

        PhysicsFrequencySpringProto setAngularFrequencyHz(PhysicsVec3Proto v) {
            angularFrequencyHz = v;
            return this;
        }

        boolean hasAngularFrequencyHz() {
            return angularFrequencyHz != null;
        }

        PhysicsVec3Proto angularFrequencyHzUnsafe() {
            return angularFrequencyHz;
        }

        PhysicsVec3Proto angularFrequencyHz() {
            return angularFrequencyHz;
        }

        PhysicsFrequencySpringProto setLinearDampingRatio(PhysicsVec3Proto v) {
            linearDampingRatio = v;
            return this;
        }

        boolean hasLinearDampingRatio() {
            return linearDampingRatio != null;
        }

        PhysicsVec3Proto linearDampingRatioUnsafe() {
            return linearDampingRatio;
        }

        PhysicsVec3Proto linearDampingRatio() {
            return linearDampingRatio;
        }

        PhysicsFrequencySpringProto setAngularDampingRatio(PhysicsVec3Proto v) {
            angularDampingRatio = v;
            return this;
        }

        boolean hasAngularDampingRatio() {
            return angularDampingRatio != null;
        }

        PhysicsVec3Proto angularDampingRatioUnsafe() {
            return angularDampingRatio;
        }

        PhysicsVec3Proto angularDampingRatio() {
            return angularDampingRatio;
        }

        static PhysicsFrequencySpringProto read(MixelMessage input) throws IOException {
            var result = new PhysicsFrequencySpringProto();
            if (input.has(1)) result.setLinearFrequencyHz(PhysicsVec3Proto.read(input.message(1)));
            else throw new IOException("Missing PhysicsFrequencySpring.linearFrequencyHz");
            if (input.has(2)) result.setAngularFrequencyHz(PhysicsVec3Proto.read(input.message(2)));
            else throw new IOException("Missing PhysicsFrequencySpring.angularFrequencyHz");
            if (input.has(3)) result.setLinearDampingRatio(PhysicsVec3Proto.read(input.message(3)));
            else throw new IOException("Missing PhysicsFrequencySpring.linearDampingRatio");
            if (input.has(4)) result.setAngularDampingRatio(PhysicsVec3Proto.read(input.message(4)));
            else throw new IOException("Missing PhysicsFrequencySpring.angularDampingRatio");
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (linearFrequencyHz != null) bytes(out, 1, linearFrequencyHz.encode());
            if (angularFrequencyHz != null) bytes(out, 2, angularFrequencyHz.encode());
            if (linearDampingRatio != null) bytes(out, 3, linearDampingRatio.encode());
            if (angularDampingRatio != null) bytes(out, 4, angularDampingRatio.encode());
            return out.toByteArray();
        }
    }

    static final class PhysicsJointProto {

        private String name;
        private Integer bodyA;
        private Integer bodyB;
        private PhysicsVec3Proto anchorPosition;
        private PhysicsQuatProto anchorRotation;
        private PhysicsVec3Proto translationLimitMin;
        private PhysicsVec3Proto translationLimitMax;
        private PhysicsSwingTwistLimitProto swingTwist;
        private PhysicsConeLimitProto cone;
        private PhysicsStiffnessSpringProto stiffness;
        private PhysicsFrequencySpringProto frequency;
        private PhysicsTargetPose targetPose;
        private Boolean disableCollisions;
        private Boolean active;
        private PhysicsTargetPose limitPose;

        static PhysicsJointProto newBuilder() {
            return new PhysicsJointProto();
        }

        PhysicsJointProto build() {
            return this;
        }

        enum RotationLimitCase {
            SWING_TWIST,
            CONE,
            NONE
        }

        RotationLimitCase rotationLimitCase() {
            if (swingTwist != null) return RotationLimitCase.SWING_TWIST;
            if (cone != null) return RotationLimitCase.CONE;
            return RotationLimitCase.NONE;
        }

        boolean hasRotationLimit() {
            return rotationLimitCase() != RotationLimitCase.NONE;
        }

        enum SpringCase {
            STIFFNESS,
            FREQUENCY,
            NONE
        }

        SpringCase springCase() {
            if (stiffness != null) return SpringCase.STIFFNESS;
            if (frequency != null) return SpringCase.FREQUENCY;
            return SpringCase.NONE;
        }

        boolean hasSpring() {
            return springCase() != SpringCase.NONE;
        }

        PhysicsJointProto setName(String v) {
            name = v;
            return this;
        }

        boolean hasName() {
            return name != null;
        }

        String nameUnsafe() {
            return name;
        }

        Optional<String> name() {
            return Optional.ofNullable(name);
        }

        PhysicsJointProto setBodyA(int v) {
            bodyA = v;
            return this;
        }

        boolean hasBodyA() {
            return bodyA != null;
        }

        Integer bodyAUnsafe() {
            return bodyA;
        }

        Optional<Integer> bodyA() {
            return Optional.ofNullable(bodyA);
        }

        PhysicsJointProto setBodyB(int v) {
            bodyB = v;
            return this;
        }

        boolean hasBodyB() {
            return bodyB != null;
        }

        Integer bodyBUnsafe() {
            return bodyB;
        }

        Optional<Integer> bodyB() {
            return Optional.ofNullable(bodyB);
        }

        PhysicsJointProto setAnchorPosition(PhysicsVec3Proto v) {
            anchorPosition = v;
            return this;
        }

        boolean hasAnchorPosition() {
            return anchorPosition != null;
        }

        PhysicsVec3Proto anchorPositionUnsafe() {
            return anchorPosition;
        }

        PhysicsVec3Proto anchorPosition() {
            return anchorPosition;
        }

        PhysicsJointProto setAnchorRotation(PhysicsQuatProto v) {
            anchorRotation = v;
            return this;
        }

        PhysicsJointProto withAnchorRotation(PhysicsQuatProto v) {
            return setAnchorRotation(v);
        }

        boolean hasAnchorRotation() {
            return anchorRotation != null;
        }

        PhysicsQuatProto anchorRotationUnsafe() {
            return anchorRotation;
        }

        PhysicsQuatProto anchorRotation() {
            return anchorRotation;
        }

        PhysicsJointProto setTranslationLimitMin(PhysicsVec3Proto v) {
            translationLimitMin = v;
            return this;
        }

        boolean hasTranslationLimitMin() {
            return translationLimitMin != null;
        }

        PhysicsVec3Proto translationLimitMinUnsafe() {
            return translationLimitMin;
        }

        PhysicsVec3Proto translationLimitMin() {
            return translationLimitMin;
        }

        PhysicsJointProto setTranslationLimitMax(PhysicsVec3Proto v) {
            translationLimitMax = v;
            return this;
        }

        boolean hasTranslationLimitMax() {
            return translationLimitMax != null;
        }

        PhysicsVec3Proto translationLimitMaxUnsafe() {
            return translationLimitMax;
        }

        PhysicsVec3Proto translationLimitMax() {
            return translationLimitMax;
        }

        PhysicsJointProto setSwingTwist(PhysicsSwingTwistLimitProto v) {
            swingTwist = v;
            return this;
        }

        boolean hasSwingTwist() {
            return swingTwist != null;
        }

        PhysicsSwingTwistLimitProto swingTwistUnsafe() {
            return swingTwist;
        }

        PhysicsSwingTwistLimitProto swingTwist() {
            return swingTwist;
        }

        PhysicsJointProto setCone(PhysicsConeLimitProto v) {
            cone = v;
            return this;
        }

        boolean hasCone() {
            return cone != null;
        }

        PhysicsConeLimitProto coneUnsafe() {
            return cone;
        }

        PhysicsConeLimitProto cone() {
            return cone;
        }

        PhysicsJointProto setStiffness(PhysicsStiffnessSpringProto v) {
            stiffness = v;
            return this;
        }

        boolean hasStiffness() {
            return stiffness != null;
        }

        PhysicsStiffnessSpringProto stiffnessUnsafe() {
            return stiffness;
        }

        PhysicsStiffnessSpringProto stiffness() {
            return stiffness;
        }

        PhysicsJointProto setFrequency(PhysicsFrequencySpringProto v) {
            frequency = v;
            return this;
        }

        boolean hasFrequency() {
            return frequency != null;
        }

        PhysicsFrequencySpringProto frequencyUnsafe() {
            return frequency;
        }

        PhysicsFrequencySpringProto frequency() {
            return frequency;
        }

        PhysicsJointProto setTargetPose(PhysicsTargetPose v) {
            targetPose = v;
            return this;
        }

        boolean hasTargetPose() {
            return targetPose != null;
        }

        PhysicsTargetPose targetPoseUnsafe() {
            return targetPose;
        }

        Optional<PhysicsTargetPose> targetPose() {
            return Optional.ofNullable(targetPose);
        }

        PhysicsJointProto setDisableCollisions(boolean v) {
            disableCollisions = v;
            return this;
        }

        boolean hasDisableCollisions() {
            return disableCollisions != null;
        }

        Boolean disableCollisionsUnsafe() {
            return disableCollisions;
        }

        Optional<Boolean> disableCollisions() {
            return Optional.ofNullable(disableCollisions);
        }

        PhysicsJointProto setActive(boolean v) {
            active = v;
            return this;
        }

        boolean hasActive() {
            return active != null;
        }

        Boolean activeUnsafe() {
            return active;
        }

        Optional<Boolean> active() {
            return Optional.ofNullable(active);
        }

        PhysicsJointProto setLimitPose(PhysicsTargetPose v) {
            limitPose = v;
            return this;
        }

        boolean hasLimitPose() {
            return limitPose != null;
        }

        PhysicsTargetPose limitPoseUnsafe() {
            return limitPose;
        }

        Optional<PhysicsTargetPose> limitPose() {
            return Optional.ofNullable(limitPose);
        }

        static PhysicsJointProto read(MixelMessage input) throws IOException {
            var result = new PhysicsJointProto();
            if (input.has(1)) result.setName(input.text(1));
            if (input.has(2)) result.setBodyA(input.integer(2));
            if (input.has(3)) result.setBodyB(input.integer(3));
            if (input.has(4)) result.setAnchorPosition(PhysicsVec3Proto.read(input.message(4)));
            else throw new IOException("Missing PhysicsJoint.anchorPosition");
            if (input.has(5)) result.setAnchorRotation(PhysicsQuatProto.read(input.message(5)));
            else throw new IOException("Missing PhysicsJoint.anchorRotation");
            if (input.has(6)) result.setTranslationLimitMin(PhysicsVec3Proto.read(input.message(6)));
            else throw new IOException("Missing PhysicsJoint.translationLimitMin");
            if (input.has(7)) result.setTranslationLimitMax(PhysicsVec3Proto.read(input.message(7)));
            else throw new IOException("Missing PhysicsJoint.translationLimitMax");
            if (input.has(8)) result.setSwingTwist(PhysicsSwingTwistLimitProto.read(input.message(8)));
            if (input.has(9) && (input.has(8))) throw new IOException("Conflicting RotationLimit in PhysicsJoint");
            if (input.has(9)) result.setCone(PhysicsConeLimitProto.read(input.message(9)));
            if (input.has(10)) result.setStiffness(PhysicsStiffnessSpringProto.read(input.message(10)));
            if (input.has(11) && (input.has(10))) throw new IOException("Conflicting Spring in PhysicsJoint");
            if (input.has(11)) result.setFrequency(PhysicsFrequencySpringProto.read(input.message(11)));
            if (input.has(12)) result.setTargetPose(PhysicsTargetPose.decode(input.integer(12)));
            if (input.has(13)) result.setDisableCollisions(input.number(13) != 0);
            if (input.has(14)) result.setActive(input.number(14) != 0);
            if (input.has(15)) result.setLimitPose(PhysicsTargetPose.decode(input.integer(15)));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (name != null) bytes(out, 1, name.getBytes(StandardCharsets.UTF_8));
            if (bodyA != null) number(out, 2, bodyA);
            if (bodyB != null) number(out, 3, bodyB);
            if (anchorPosition != null) bytes(out, 4, anchorPosition.encode());
            if (anchorRotation != null) bytes(out, 5, anchorRotation.encode());
            if (translationLimitMin != null) bytes(out, 6, translationLimitMin.encode());
            if (translationLimitMax != null) bytes(out, 7, translationLimitMax.encode());
            if (swingTwist != null) bytes(out, 8, swingTwist.encode());
            if (cone != null) bytes(out, 9, cone.encode());
            if (stiffness != null) bytes(out, 10, stiffness.encode());
            if (frequency != null) bytes(out, 11, frequency.encode());
            if (targetPose != null) number(out, 12, targetPose.ordinal());
            if (disableCollisions != null) number(out, 13, disableCollisions ? 1 : 0);
            if (active != null) number(out, 14, active ? 1 : 0);
            if (limitPose != null) number(out, 15, limitPose.ordinal());
            return out.toByteArray();
        }
    }

    static final class PhysicsDistanceStiffnessSpringProto {

        private Float stiffness;
        private Float damping;

        static PhysicsDistanceStiffnessSpringProto newBuilder() {
            return new PhysicsDistanceStiffnessSpringProto();
        }

        PhysicsDistanceStiffnessSpringProto build() {
            return this;
        }

        PhysicsDistanceStiffnessSpringProto setStiffness(float v) {
            stiffness = v;
            return this;
        }

        boolean hasStiffness() {
            return stiffness != null;
        }

        Float stiffnessUnsafe() {
            return stiffness;
        }

        Optional<Float> stiffness() {
            return Optional.ofNullable(stiffness);
        }

        PhysicsDistanceStiffnessSpringProto setDamping(float v) {
            damping = v;
            return this;
        }

        boolean hasDamping() {
            return damping != null;
        }

        Float dampingUnsafe() {
            return damping;
        }

        Optional<Float> damping() {
            return Optional.ofNullable(damping);
        }

        static PhysicsDistanceStiffnessSpringProto read(MixelMessage input) throws IOException {
            var result = new PhysicsDistanceStiffnessSpringProto();
            if (input.has(1)) result.setStiffness(input.scalar(1));
            if (input.has(2)) result.setDamping(input.scalar(2));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (stiffness != null) scalar(out, 1, stiffness);
            if (damping != null) scalar(out, 2, damping);
            return out.toByteArray();
        }
    }

    static final class PhysicsDistanceFrequencySpringProto {

        private Float frequencyHz;
        private Float dampingRatio;

        static PhysicsDistanceFrequencySpringProto newBuilder() {
            return new PhysicsDistanceFrequencySpringProto();
        }

        PhysicsDistanceFrequencySpringProto build() {
            return this;
        }

        PhysicsDistanceFrequencySpringProto setFrequencyHz(float v) {
            frequencyHz = v;
            return this;
        }

        boolean hasFrequencyHz() {
            return frequencyHz != null;
        }

        Float frequencyHzUnsafe() {
            return frequencyHz;
        }

        Optional<Float> frequencyHz() {
            return Optional.ofNullable(frequencyHz);
        }

        PhysicsDistanceFrequencySpringProto setDampingRatio(float v) {
            dampingRatio = v;
            return this;
        }

        boolean hasDampingRatio() {
            return dampingRatio != null;
        }

        Float dampingRatioUnsafe() {
            return dampingRatio;
        }

        Optional<Float> dampingRatio() {
            return Optional.ofNullable(dampingRatio);
        }

        static PhysicsDistanceFrequencySpringProto read(MixelMessage input) throws IOException {
            var result = new PhysicsDistanceFrequencySpringProto();
            if (input.has(1)) result.setFrequencyHz(input.scalar(1));
            if (input.has(2)) result.setDampingRatio(input.scalar(2));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (frequencyHz != null) scalar(out, 1, frequencyHz);
            if (dampingRatio != null) scalar(out, 2, dampingRatio);
            return out.toByteArray();
        }
    }

    static final class PhysicsDistanceJointProto {

        private String name;
        private Integer bodyA;
        private Integer bodyB;
        private PhysicsVec3Proto anchorA;
        private PhysicsVec3Proto anchorB;
        private Float minDistance;
        private Float maxDistance;
        private PhysicsDistanceStiffnessSpringProto stiffness;
        private PhysicsDistanceFrequencySpringProto frequency;
        private Boolean disableCollisions;
        private Boolean active;

        static PhysicsDistanceJointProto newBuilder() {
            return new PhysicsDistanceJointProto();
        }

        PhysicsDistanceJointProto build() {
            return this;
        }

        enum SpringCase {
            STIFFNESS,
            FREQUENCY,
            NONE
        }

        SpringCase springCase() {
            if (stiffness != null) return SpringCase.STIFFNESS;
            if (frequency != null) return SpringCase.FREQUENCY;
            return SpringCase.NONE;
        }

        boolean hasSpring() {
            return springCase() != SpringCase.NONE;
        }

        PhysicsDistanceJointProto setName(String v) {
            name = v;
            return this;
        }

        boolean hasName() {
            return name != null;
        }

        String nameUnsafe() {
            return name;
        }

        Optional<String> name() {
            return Optional.ofNullable(name);
        }

        PhysicsDistanceJointProto setBodyA(int v) {
            bodyA = v;
            return this;
        }

        boolean hasBodyA() {
            return bodyA != null;
        }

        Integer bodyAUnsafe() {
            return bodyA;
        }

        Optional<Integer> bodyA() {
            return Optional.ofNullable(bodyA);
        }

        PhysicsDistanceJointProto setBodyB(int v) {
            bodyB = v;
            return this;
        }

        boolean hasBodyB() {
            return bodyB != null;
        }

        Integer bodyBUnsafe() {
            return bodyB;
        }

        Optional<Integer> bodyB() {
            return Optional.ofNullable(bodyB);
        }

        PhysicsDistanceJointProto setAnchorA(PhysicsVec3Proto v) {
            anchorA = v;
            return this;
        }

        boolean hasAnchorA() {
            return anchorA != null;
        }

        PhysicsVec3Proto anchorAUnsafe() {
            return anchorA;
        }

        PhysicsVec3Proto anchorA() {
            return anchorA;
        }

        PhysicsDistanceJointProto setAnchorB(PhysicsVec3Proto v) {
            anchorB = v;
            return this;
        }

        boolean hasAnchorB() {
            return anchorB != null;
        }

        PhysicsVec3Proto anchorBUnsafe() {
            return anchorB;
        }

        PhysicsVec3Proto anchorB() {
            return anchorB;
        }

        PhysicsDistanceJointProto setMinDistance(float v) {
            minDistance = v;
            return this;
        }

        boolean hasMinDistance() {
            return minDistance != null;
        }

        Float minDistanceUnsafe() {
            return minDistance;
        }

        Optional<Float> minDistance() {
            return Optional.ofNullable(minDistance);
        }

        PhysicsDistanceJointProto setMaxDistance(float v) {
            maxDistance = v;
            return this;
        }

        boolean hasMaxDistance() {
            return maxDistance != null;
        }

        Float maxDistanceUnsafe() {
            return maxDistance;
        }

        Optional<Float> maxDistance() {
            return Optional.ofNullable(maxDistance);
        }

        PhysicsDistanceJointProto setStiffness(PhysicsDistanceStiffnessSpringProto v) {
            stiffness = v;
            return this;
        }

        boolean hasStiffness() {
            return stiffness != null;
        }

        PhysicsDistanceStiffnessSpringProto stiffnessUnsafe() {
            return stiffness;
        }

        PhysicsDistanceStiffnessSpringProto stiffness() {
            return stiffness;
        }

        PhysicsDistanceJointProto setFrequency(PhysicsDistanceFrequencySpringProto v) {
            frequency = v;
            return this;
        }

        boolean hasFrequency() {
            return frequency != null;
        }

        PhysicsDistanceFrequencySpringProto frequencyUnsafe() {
            return frequency;
        }

        PhysicsDistanceFrequencySpringProto frequency() {
            return frequency;
        }

        PhysicsDistanceJointProto setDisableCollisions(boolean v) {
            disableCollisions = v;
            return this;
        }

        boolean hasDisableCollisions() {
            return disableCollisions != null;
        }

        Boolean disableCollisionsUnsafe() {
            return disableCollisions;
        }

        Optional<Boolean> disableCollisions() {
            return Optional.ofNullable(disableCollisions);
        }

        PhysicsDistanceJointProto setActive(boolean v) {
            active = v;
            return this;
        }

        boolean hasActive() {
            return active != null;
        }

        Boolean activeUnsafe() {
            return active;
        }

        Optional<Boolean> active() {
            return Optional.ofNullable(active);
        }

        static PhysicsDistanceJointProto read(MixelMessage input) throws IOException {
            var result = new PhysicsDistanceJointProto();
            if (input.has(1)) result.setName(input.text(1));
            if (input.has(2)) result.setBodyA(input.integer(2));
            if (input.has(3)) result.setBodyB(input.integer(3));
            if (input.has(4)) result.setAnchorA(PhysicsVec3Proto.read(input.message(4)));
            else throw new IOException("Missing PhysicsDistanceJoint.anchorA");
            if (input.has(5)) result.setAnchorB(PhysicsVec3Proto.read(input.message(5)));
            else throw new IOException("Missing PhysicsDistanceJoint.anchorB");
            if (input.has(6)) result.setMinDistance(input.scalar(6));
            if (input.has(7)) result.setMaxDistance(input.scalar(7));
            if (input.has(8)) result.setStiffness(PhysicsDistanceStiffnessSpringProto.read(input.message(8)));
            if (input.has(9) && (input.has(8))) throw new IOException("Conflicting Spring in PhysicsDistanceJoint");
            if (input.has(9)) result.setFrequency(PhysicsDistanceFrequencySpringProto.read(input.message(9)));
            if (input.has(10)) result.setDisableCollisions(input.number(10) != 0);
            if (input.has(11)) result.setActive(input.number(11) != 0);
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (name != null) bytes(out, 1, name.getBytes(StandardCharsets.UTF_8));
            if (bodyA != null) number(out, 2, bodyA);
            if (bodyB != null) number(out, 3, bodyB);
            if (anchorA != null) bytes(out, 4, anchorA.encode());
            if (anchorB != null) bytes(out, 5, anchorB.encode());
            if (minDistance != null) scalar(out, 6, minDistance);
            if (maxDistance != null) scalar(out, 7, maxDistance);
            if (stiffness != null) bytes(out, 8, stiffness.encode());
            if (frequency != null) bytes(out, 9, frequency.encode());
            if (disableCollisions != null) number(out, 10, disableCollisions ? 1 : 0);
            if (active != null) number(out, 11, active ? 1 : 0);
            return out.toByteArray();
        }
    }

    static final class PhysicsTargetProto {

        private PhysicsObject kind = PhysicsObject.OBJECT_UNSPECIFIED;
        private Integer index;
        private PhysicsQuantity field = PhysicsQuantity.QUANTITY_UNSPECIFIED;
        private Integer axis;
        private Float base;

        static PhysicsTargetProto newBuilder() {
            return new PhysicsTargetProto();
        }

        PhysicsTargetProto build() {
            return this;
        }

        PhysicsTargetProto setKind(PhysicsObject v) {
            kind = v;
            return this;
        }

        boolean hasKind() {
            return kind != null;
        }

        PhysicsObject kindUnsafe() {
            return kind;
        }

        PhysicsObject kind() {
            return kind;
        }

        PhysicsTargetProto setIndex(int v) {
            index = v;
            return this;
        }

        boolean hasIndex() {
            return index != null;
        }

        Integer indexUnsafe() {
            return index;
        }

        Optional<Integer> index() {
            return Optional.ofNullable(index);
        }

        PhysicsTargetProto setField(PhysicsQuantity v) {
            field = v;
            return this;
        }

        boolean hasField() {
            return field != null;
        }

        PhysicsQuantity fieldUnsafe() {
            return field;
        }

        PhysicsQuantity field() {
            return field;
        }

        PhysicsTargetProto setAxis(int v) {
            axis = v;
            return this;
        }

        boolean hasAxis() {
            return axis != null;
        }

        Integer axisUnsafe() {
            return axis;
        }

        Optional<Integer> axis() {
            return Optional.ofNullable(axis);
        }

        PhysicsTargetProto setBase(float v) {
            base = v;
            return this;
        }

        boolean hasBase() {
            return base != null;
        }

        Float baseUnsafe() {
            return base;
        }

        Optional<Float> base() {
            return Optional.ofNullable(base);
        }

        static PhysicsTargetProto read(MixelMessage input) throws IOException {
            var result = new PhysicsTargetProto();
            if (input.has(1)) result.setKind(PhysicsObject.decode(input.integer(1)));
            if (input.has(2)) result.setIndex(input.integer(2));
            if (input.has(3)) result.setField(PhysicsQuantity.decode(input.integer(3)));
            if (input.has(4)) result.setAxis(input.integer(4));
            if (input.has(5)) result.setBase(input.scalar(5));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (kind != null) number(out, 1, kind.ordinal());
            if (index != null) number(out, 2, index);
            if (field != null) number(out, 3, field.ordinal());
            if (axis != null) number(out, 4, axis);
            if (base != null) scalar(out, 5, base);
            return out.toByteArray();
        }
    }

    static final class PhysicsSourceProto {

        private ProgramProto program;
        private PhysicsQuantity quantity = PhysicsQuantity.QUANTITY_UNSPECIFIED;
        private List<PhysicsTargetProto> targets = new ArrayList<>();
        private Float maxPullFrequencyHz;

        static PhysicsSourceProto newBuilder() {
            return new PhysicsSourceProto();
        }

        PhysicsSourceProto build() {
            return this;
        }

        PhysicsSourceProto setProgram(ProgramProto v) {
            program = v;
            return this;
        }

        boolean hasProgram() {
            return program != null;
        }

        ProgramProto programUnsafe() {
            return program;
        }

        ProgramProto program() {
            return program;
        }

        PhysicsSourceProto setQuantity(PhysicsQuantity v) {
            quantity = v;
            return this;
        }

        boolean hasQuantity() {
            return quantity != null;
        }

        PhysicsQuantity quantityUnsafe() {
            return quantity;
        }

        PhysicsQuantity quantity() {
            return quantity;
        }

        List<PhysicsTargetProto> targets() {
            return targets;
        }

        PhysicsSourceProto addTargets(PhysicsTargetProto v) {
            targets.add(v);
            return this;
        }

        PhysicsSourceProto setMaxPullFrequencyHz(float v) {
            maxPullFrequencyHz = v;
            return this;
        }

        boolean hasMaxPullFrequencyHz() {
            return maxPullFrequencyHz != null;
        }

        Float maxPullFrequencyHzUnsafe() {
            return maxPullFrequencyHz;
        }

        Optional<Float> maxPullFrequencyHz() {
            return Optional.ofNullable(maxPullFrequencyHz);
        }

        static PhysicsSourceProto read(MixelMessage input) throws IOException {
            var result = new PhysicsSourceProto();
            if (input.has(1)) result.setProgram(ProgramProto.read(input.message(1)));
            else throw new IOException("Missing PhysicsSource.program");
            if (input.has(2)) result.setQuantity(PhysicsQuantity.decode(input.integer(2)));
            for (var entry : input.messages(3)) result.addTargets(PhysicsTargetProto.read(entry));
            if (input.has(4)) result.setMaxPullFrequencyHz(input.scalar(4));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (program != null) bytes(out, 1, program.encode());
            if (quantity != null) number(out, 2, quantity.ordinal());
            for (var entry : targets) bytes(out, 3, entry.encode());
            if (maxPullFrequencyHz != null) scalar(out, 4, maxPullFrequencyHz);
            return out.toByteArray();
        }
    }

    static final class PhysicsModelProto {

        private PhysicsVec3Proto gravity;
        private List<PhysicsRigidBodyProto> rigidBodies = new ArrayList<>();
        private List<PhysicsJointProto> joints = new ArrayList<>();
        private List<PhysicsDistanceJointProto> distanceJoints = new ArrayList<>();
        private List<PhysicsSourceProto> sources = new ArrayList<>();

        static PhysicsModelProto newBuilder() {
            return new PhysicsModelProto();
        }

        PhysicsModelProto build() {
            return this;
        }

        PhysicsModelProto setGravity(PhysicsVec3Proto v) {
            gravity = v;
            return this;
        }

        boolean hasGravity() {
            return gravity != null;
        }

        PhysicsVec3Proto gravityUnsafe() {
            return gravity;
        }

        Optional<PhysicsVec3Proto> gravity() {
            return Optional.ofNullable(gravity);
        }

        List<PhysicsRigidBodyProto> rigidBodies() {
            return rigidBodies;
        }

        PhysicsModelProto addRigidBodies(PhysicsRigidBodyProto v) {
            rigidBodies.add(v);
            return this;
        }

        PhysicsModelProto withRigidBodies(List<PhysicsRigidBodyProto> v) {
            rigidBodies = v;
            return this;
        }

        List<PhysicsJointProto> joints() {
            return joints;
        }

        PhysicsModelProto addJoints(PhysicsJointProto v) {
            joints.add(v);
            return this;
        }

        PhysicsModelProto withJoints(List<PhysicsJointProto> v) {
            joints = v;
            return this;
        }

        List<PhysicsDistanceJointProto> distanceJoints() {
            return distanceJoints;
        }

        PhysicsModelProto addDistanceJoints(PhysicsDistanceJointProto v) {
            distanceJoints.add(v);
            return this;
        }

        List<PhysicsSourceProto> sources() {
            return sources;
        }

        PhysicsModelProto addSources(PhysicsSourceProto v) {
            sources.add(v);
            return this;
        }

        static PhysicsModelProto read(MixelMessage input) throws IOException {
            var result = new PhysicsModelProto();
            if (input.has(1)) result.setGravity(PhysicsVec3Proto.read(input.message(1)));
            for (var entry : input.messages(2)) result.addRigidBodies(PhysicsRigidBodyProto.read(entry));
            for (var entry : input.messages(3)) result.addJoints(PhysicsJointProto.read(entry));
            for (var entry : input.messages(4)) result.addDistanceJoints(PhysicsDistanceJointProto.read(entry));
            for (var entry : input.messages(5)) result.addSources(PhysicsSourceProto.read(entry));
            return result;
        }

        byte[] encode() {
            var out = new ByteArrayOutputStream();
            if (gravity != null) bytes(out, 1, gravity.encode());
            for (var entry : rigidBodies) bytes(out, 2, entry.encode());
            for (var entry : joints) bytes(out, 3, entry.encode());
            for (var entry : distanceJoints) bytes(out, 4, entry.encode());
            for (var entry : sources) bytes(out, 5, entry.encode());
            return out.toByteArray();
        }
    }
}
