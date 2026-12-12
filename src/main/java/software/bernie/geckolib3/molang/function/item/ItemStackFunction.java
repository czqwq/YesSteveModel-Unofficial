package software.bernie.geckolib3.molang.function.item;

import net.minecraft.item.ItemStack;

import software.bernie.geckolib3.molang.context.IContext;
import software.bernie.geckolib3.molang.function.ContextFunction;

public abstract class ItemStackFunction extends ContextFunction<ItemStack> {

    @Override
    protected boolean validateContext(IContext<?> context) {
        return context.entity() instanceof ItemStack;
    }
}
