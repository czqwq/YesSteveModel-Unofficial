package software.bernie.geckolib3.molang.value;

import java.io.Serializable;

import software.bernie.geckolib3.molang.runtime.ExpressionEvaluator;

public class RotationValue implements IValue, Serializable {

    private static final long serialVersionUID = 42L;
    private final IValue value;
    private final boolean flip;

    public RotationValue(IValue value, boolean flip) {
        this.value = value;
        this.flip = flip;
    }

    public static float processValue(float value, boolean flip) {
        float ret = (float) Math.toRadians(value);
        if (flip) {
            return -ret;
        }
        return ret;
    }

    @Override
    public float evalAsFloat(ExpressionEvaluator<?> evaluator) {
        return processValue(this.value.evalAsFloat(evaluator), this.flip);
    }

    @Override
    public Object eval(ExpressionEvaluator<?> evaluator) {
        return evalAsFloat(evaluator);
    }

    @Override
    public Object evalUnsafe(ExpressionEvaluator<?> evaluator) {
        return evalAsFloat(evaluator);
    }
}
