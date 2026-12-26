package com.fox.ysmu.mixin.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.network.play.server.S08PacketPlayerPosLook;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.fox.ysmu.client.render.PlayerPhysicsSession;

/** ClientPlayerPhysicsPacketsMixin.java:14-21. The S08 handler has applied the correction on return. */
@Mixin(NetHandlerPlayClient.class)
public abstract class MixinPlayerPhysicsPackets {

    @Inject(
        method = "handlePlayerPosLook(Lnet/minecraft/network/play/server/S08PacketPlayerPosLook;)V",
        at = @At("RETURN"))
    private void ysmu$teleport(S08PacketPlayerPosLook packet, CallbackInfo ci) {
        PlayerPhysicsSession.localTeleport(Minecraft.getMinecraft().thePlayer);
    }
}
