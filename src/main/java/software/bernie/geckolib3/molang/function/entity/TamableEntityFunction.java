package software.bernie.geckolib3.molang.function.entity;

import net.minecraft.entity.passive.EntityTameable;

import software.bernie.geckolib3.molang.context.IContext;
import software.bernie.geckolib3.molang.function.ContextFunction;

public abstract class TamableEntityFunction extends ContextFunction<EntityTameable> {

    @Override
    protected boolean validateContext(IContext<?> context) {
        return context.entity() instanceof EntityTameable;
    }
}
