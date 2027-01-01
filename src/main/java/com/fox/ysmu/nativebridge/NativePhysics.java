package com.fox.ysmu.nativebridge;

import java.io.IOException;

import com.fox.ysmu.model.resource.mxc.PlayerPhysics.Prepared;
import com.fox.ysmu.ysmu;

/**
 * NativePhysicsBinding, NativePhysicsTemplate and NativePhysicsWorld at 9f11443.
 * The 1.7 renderer serializes all sources of an installation through one closeable JNI owner.
 */
public final class NativePhysics implements AutoCloseable {

    public enum Action {
        HOLD,
        REUSE,
        RESET,
        ADVANCE
    }

    public enum Result {
        OK,
        SKIPPED,
        RESET,
        INVALID_INPUT,
        SOLVER_FAULT,
        CREATION_FAILURE
    }

    public record Root(double x, double y, double z, float qx, float qy, float qz, float qw) {

        public double distanceSquared(Root other) {
            double dx = x - other.x, dy = y - other.y, dz = z - other.z;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    public enum InvalidInput {
        NONE,
        NON_FINITE_DT,
        NON_FINITE_ROOT,
        NON_FINITE_ATTRIBUTE,
        INVALID_DT_RANGE,
        NEGATIVE_SCALE,
        SCALE_OUT_OF_RANGE,
        NON_UNIFORM_SCALE,
        NON_FINITE_PARAMETER
    }

    private static final Result[] RESULTS = Result.values();
    private static final boolean AVAILABLE = load();
    private final Prepared plan;
    private final short[] indices;
    private final int[] diagnostic = new int[2];
    private long handle;

    private static boolean load() {
        try {
            NativeLoader.loadPhysics();
            return true;
        } catch (IOException | LinkageError | SecurityException failure) {
            ysmu.LOG.warn("Visual physics unavailable: {}", failure.toString());
            return false;
        }
    }

    public static boolean available() {
        return AVAILABLE;
    }

    public NativePhysics(Prepared plan, float[] initial, float[] sample) {
        if (!AVAILABLE) throw new IllegalStateException("No physics library");
        this.plan = plan;
        indices = new short[plan.dynamicCount];
        handle = nCreate(
            plan.specification(),
            indices,
            plan.bones.size(),
            initial == null ? 0 : initial.length,
            sample == null ? 0 : sample.length);
        if (handle == 0) throw new IllegalArgumentException("Cannot create physics binding");
    }

    public int boneIndex(int slot) {
        return Short.toUnsignedInt(indices[slot]);
    }

    public synchronized boolean resolve(float[] values) {
        return nResolve(handle, values);
    }

    public synchronized Result process(int source, Action action, double dt, Root root, float[] pose,
        float[] parameters, float[] delta) {
        if (handle == 0) throw new IllegalStateException("Physics installation closed");
        int status = nProcess(
            handle,
            source,
            action.ordinal(),
            dt,
            root.x,
            root.y,
            root.z,
            root.qx,
            root.qy,
            root.qz,
            root.qw,
            pose,
            parameters,
            delta,
            diagnostic);
        return status == -1 ? Result.CREATION_FAILURE : RESULTS[status];
    }

    public synchronized void setDebugContactCapture(int source, boolean enable) {
        nCapture(handle, source, enable);
    }

    public synchronized PhysicsDebugSnapshot snapshot(int source, boolean recording) {
        var data = new PhysicsDebugSnapshot(plan.bodies, plan.joints, plan.distances, recording);
        int status = nSnapshot(handle, source, data.packed, data.observed, data.touching, data.gravityFactors);
        if (status < 0) throw new IllegalStateException("No physics contact capture");
        data.contactsSampled = status == 1;
        return data;
    }

    public synchronized Layout readLayout() {
        var layout = new Layout(plan.bones.size(), plan.bodies, plan.joints, indices);
        if (!nLayout(handle, layout.parents, layout.pivots, layout.bindings, layout.children))
            throw new IllegalStateException("Failed to read physics layout");
        return layout;
    }

    /** Indices use baked order. A missing parent, unbound body or entity-root reference is -1. */
    public static final class Layout {

        private final int[] parents, bindings, children;
        private final float[] pivots;
        private final short[] slots;

        private Layout(int bones, int bodies, int joints, short[] slots) {
            parents = new int[bones];
            pivots = new float[3 * bones];
            bindings = new int[2 * bodies];
            children = new int[joints];
            this.slots = slots;
        }

        public int parent(int bone) {
            return parents[bone];
        }

        /** Mirrored geometry pivot in metres, before the hierarchy applies any rotation. */
        public PhysicsDebugSnapshot.Vec3 pivot(int bone) {
            int p = bone * 3;
            return new PhysicsDebugSnapshot.Vec3(pivots[p], pivots[p + 1], pivots[p + 2]);
        }

        public int bodyBone(int body) {
            return bindings[2 * body];
        }

        public int immobileReferenceBone(int body) {
            return bindings[2 * body + 1];
        }

        /** The uniquely constrained child body, or -1 for auxiliary joints. */
        public int hardLimitChild(int joint) {
            return children[joint];
        }

        public int slotCount() {
            return slots.length;
        }

        public int boneIndex(int slot) {
            return Short.toUnsignedInt(slots[slot]);
        }
    }

    private static native boolean nLayout(long handle, int[] parents, float[] pivots, int[] bindings, int[] children);

    public record InvalidInputDiagnostic(InvalidInput reason, int boneSlot, String boneName) {}

    public synchronized InvalidInputDiagnostic diagnostic() {
        int slot = diagnostic[1];
        return new InvalidInputDiagnostic(
            InvalidInput.values()[diagnostic[0]],
            slot,
            slot < 0 || slot >= plan.bones.size() ? null : plan.bones.get(slot));
    }

    public synchronized String invalidInput() {
        int slot = diagnostic[1];
        String reason = InvalidInput.values()[diagnostic[0]].name();
        return slot < 0 ? reason : reason + " at bone '" + plan.bones.get(slot) + "' (slot " + slot + ")";
    }

    @Override
    public synchronized void close() {
        if (handle != 0) nClose(handle);
        handle = 0;
    }

    private static native long nCreate(byte[] data, short[] indices, int bones, int initial, int parameters);

    private static native boolean nResolve(long ptr, float[] initial);

    private static native int nProcess(long ptr, int source, int action, double dt, double x, double y, double z,
        float qx, float qy, float qz, float qw, float[] pose, float[] parameters, float[] output, int[] diagnostic);

    private static native void nCapture(long ptr, int source, boolean enabled);

    private static native int nSnapshot(long ptr, int source, float[] output, long[] observed, long[] touching,
        float[] gravityFactors);

    private static native void nClose(long ptr);
}
