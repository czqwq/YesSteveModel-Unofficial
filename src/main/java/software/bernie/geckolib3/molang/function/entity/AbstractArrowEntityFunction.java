package software.bernie.geckolib3.molang.function.entity;

import net.minecraft.entity.projectile.EntityArrow;

import software.bernie.geckolib3.molang.context.IContext;
import software.bernie.geckolib3.molang.function.ContextFunction;

public abstract class AbstractArrowEntityFunction extends ContextFunction<EntityArrow> {

    @Override
    protected boolean validateContext(IContext<?> context) {
        return context.entity() instanceof EntityArrow;
    }
}
