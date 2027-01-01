package review.molang;

import net.minecraft.entity.Entity;

import com.fox.ysmu.api.annotation.DefaultValue;
import com.fox.ysmu.api.annotation.MolangFunction;
import com.fox.ysmu.api.annotation.YsmEntityComponent;
import com.fox.ysmu.api.molang.MolangContextView;
import com.fox.ysmu.api.molang.MolangEffect;

/** Static functions need no instance or lifecycle hooks. */
@YsmEntityComponent(value = "sampleext", modId = "sampleext")
public final class DemoFunctions {

    private DemoFunctions() {}

    @MolangFunction(effect = MolangEffect.STABLE)
    public static float sum(float left, float right) {
        return left + right;
    }

    @MolangFunction
    public static float partial(MolangContextView<Entity> context) {
        return context.inputs().partialTick();
    }

    @MolangFunction(effect = MolangEffect.STABLE)
    public static float optional(int argc, float left, @DefaultValue("2.5f") float right) {
        return left + right;
    }

    @MolangFunction(effect = MolangEffect.STABLE, minArgs = 1, maxArgs = 6)
    public static float variadic(int argc, float... values) {
        float total = 0;
        for (float value : values) total += value;
        return total;
    }
}
