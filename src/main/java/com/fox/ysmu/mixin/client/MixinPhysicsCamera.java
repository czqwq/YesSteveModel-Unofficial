package com.fox.ysmu.mixin.client;

import java.nio.FloatBuffer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ActiveRenderInfo;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.fox.ysmu.client.render.PlayerPhysicsSession;

/**
 * LevelRendererMixin.java:18-27 schedules after camera setup and before entity draws.
 * EntityRenderer.java:1234-1235 and ActiveRenderInfo.java:50-68 provide that boundary on 1.7.10.
 */
@Mixin(ActiveRenderInfo.class)
public abstract class MixinPhysicsCamera {

    @Shadow
    private static FloatBuffer modelview;

    @Inject(method = "updateRenderInfo(Lnet/minecraft/entity/player/EntityPlayer;Z)V", at = @At("RETURN"))
    private static void ysmu$scheduleWorld(CallbackInfo ci) {
        PlayerPhysicsSession.scheduleWorld(Minecraft.getMinecraft(), modelview);
    }
}
