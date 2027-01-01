package com.fox.ysmu.mixin.client;

import net.minecraft.client.renderer.Tessellator;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Access needed to discard a partially emitted replacement-model batch before the host renderer resumes. */
@Mixin(Tessellator.class)
public interface TessellatorDrawAccess {

    @Accessor("isDrawing")
    void ysmu$setDrawing(boolean drawing);

    @Invoker("reset")
    void ysmu$reset();
}
