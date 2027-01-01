package software.bernie.geckolib3.molang.function.blocks;

import net.minecraft.block.Block;

import software.bernie.geckolib3.molang.context.IContext;
import software.bernie.geckolib3.molang.function.ContextFunction;

public abstract class AbstractBlockFunction extends ContextFunction<Block> {

    @Override
    protected boolean validateContext(IContext<?> context) {
        return context.entity() instanceof Block;
    }
}
