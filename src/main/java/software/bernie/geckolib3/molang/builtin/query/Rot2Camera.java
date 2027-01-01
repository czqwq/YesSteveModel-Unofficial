package software.bernie.geckolib3.molang.builtin.query;

import com.fox.ysmu.client.animation.molang.Rot2CameraFunction;

import software.bernie.geckolib3.molang.context.IContext;
import software.bernie.geckolib3.molang.function.ContextFunction;
import software.bernie.geckolib3.molang.runtime.ExecutionContext;

/** RenderBuiltins.java:70-76. Keep both Molang parsers on the same render-frame camera. */
public class Rot2Camera extends ContextFunction<Object> {

    @Override
    protected Object eval(ExecutionContext<IContext<Object>> ctx, ArgumentCollection arguments) {
        return (float) Rot2CameraFunction.valueForAxis(arguments.getAsInt(ctx, 0));
    }

    @Override
    public boolean validateArgumentSize(int size) {
        return size == 1;
    }
}
