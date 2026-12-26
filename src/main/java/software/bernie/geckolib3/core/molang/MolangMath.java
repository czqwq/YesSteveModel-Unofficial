package software.bernie.geckolib3.core.molang;

/** Numeric helpers shared by the keyframe parser and the OpenYSM controller evaluators. */
public final class MolangMath {

    private MolangMath() {}

    /**
     * Upstream AdditionalMathBuiltins.java:56-64 uses the smoothstep polynomial and returns a finite float.
     * Keep the float input and output because upstream evaluates this builtin with Molang floats.
     */
    public static float hermiteBlend(float value) {
        float result = (float) ((double) value * value * (3.0d - 2.0d * value));
        return Float.isFinite(result) ? result : 0.0f;
    }
}
