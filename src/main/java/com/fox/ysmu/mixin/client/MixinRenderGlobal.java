package com.fox.ysmu.mixin.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.Tessellator;

import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

@Mixin(RenderGlobal.class)
public abstract class MixinRenderGlobal {

    @Shadow
    private Minecraft mc;

    /**
     * 1.7.10 only. Upstream LevelRendererMixin.java:18-27 leaves the sky to the host. Here the fifth
     * Tessellator draw in RenderGlobal.renderSky (lines 1228-1262) is a two-block-wide black box below
     * the player. A detached camera sees its outside walls against the sky, even before entities render.
     * ActiveRenderInfo.java:50-60 gives the near-plane centre after camera collision and front-view
     * rotation (EntityRenderer.java:592-645,1234-1243). Centre just this draw there, like first person.
     */
    @WrapOperation(
        method = "renderSky(F)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/Tessellator;draw()I", ordinal = 4),
        require = 0)
    private int ysmu$drawVoidBelowCamera(Tessellator tessellator, Operation<Integer> draw) {
        if (mc.gameSettings.thirdPersonView == 0) return draw.call(tessellator);

        GL11.glPushMatrix();
        try {
            GL11.glTranslatef(ActiveRenderInfo.objectX, ActiveRenderInfo.objectY, ActiveRenderInfo.objectZ);
            return draw.call(tessellator);
        } finally {
            GL11.glPopMatrix();
        }
    }
}
