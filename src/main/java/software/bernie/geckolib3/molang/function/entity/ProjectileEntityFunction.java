package software.bernie.geckolib3.molang.function.entity;

import net.minecraft.entity.Entity;

import software.bernie.geckolib3.molang.context.IContext;
import software.bernie.geckolib3.molang.function.ContextFunction;

public abstract class ProjectileEntityFunction extends ContextFunction<Entity> {

    @Override
    protected boolean validateContext(IContext<?> context) {
        return context.entity() instanceof Entity;
    }
}
