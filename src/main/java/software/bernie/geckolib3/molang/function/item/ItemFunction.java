package software.bernie.geckolib3.molang.function.item;

import net.minecraft.item.Item;

import software.bernie.geckolib3.molang.context.IContext;
import software.bernie.geckolib3.molang.function.ContextFunction;

public abstract class ItemFunction extends ContextFunction<Item> {

    @Override
    protected boolean validateContext(IContext<?> context) {
        return context.entity() instanceof Item;
    }
}
