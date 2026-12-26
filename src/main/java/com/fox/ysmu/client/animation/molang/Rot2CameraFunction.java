package com.fox.ysmu.client.animation.molang;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;
import com.fox.ysmu.client.render.PlayerPhysicsSession;

/**
 * {@code query.rotation_to_camera(axis)} - the camera's own orientation, one axis at a time.
 *
 * <p>
 * The live upstream registration is {@code expression/host/builtin/RenderBuiltins.java:70-76}: exactly one argument,
 * axis {@code 0} answers {@code -camera.getXRot()} and axis {@code 1} answers {@code 180 + camera.getYRot()}, while
 * other axes answer zero. The camera is the main camera, so this is a client-global value rather than an entity value.
 *
 * <p>
 * The name has to exist in both live evaluator paths: a pack's expression containing an unknown function fails to
 * parse, and the whole keyframe channel is dropped. This function is shared with the controller evaluator so the
 * two paths answer from the same 1.7.10 interpolated camera state.
 */
public class Rot2CameraFunction extends Function {

    private final IValue[] arguments;

    // 必须实现这个特定签名的构造函数，供 MathBuilder 反射调用
    public Rot2CameraFunction(IValue[] values, String name) throws Exception {
        super(values, name);
        this.arguments = values;
    }

    @Override
    public double get() {
        // Upstream's validateArgumentSize(1) plus its `axis < 0 || axis > 1 -> null` guard.
        if (this.arguments == null || this.arguments.length != 1) {
            return 0.0D;
        }
        return valueForAxis((int) this.arguments[0].get());
    }

    /** Shared answer for both the keyframe parser and the OpenYSM controller-expression path. */
    public static double valueForAxis(int axis) {
        var camera = PlayerPhysicsSession.mainCamera();
        return camera == null ? 0 : camera.rotationToCamera(axis);
    }
}
