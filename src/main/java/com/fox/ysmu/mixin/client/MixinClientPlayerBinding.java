package com.fox.ysmu.mixin.client;

import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.network.play.server.S01PacketJoinGame;
import net.minecraft.network.play.server.S07PacketRespawn;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.fox.ysmu.network.PlayerBinding;

/** ClientPlayerBindingMixin.java:24-33. In 1.7 both vanilla handlers install the player before returning. */
@Mixin(NetHandlerPlayClient.class)
public abstract class MixinClientPlayerBinding implements PlayerBinding {

    @Unique
    private long ysmu$playerInstanceId;

    @Inject(method = "handleJoinGame(Lnet/minecraft/network/play/server/S01PacketJoinGame;)V", at = @At("RETURN"))
    private void ysmu$joined(S01PacketJoinGame packet, CallbackInfo ci) {
        ysmu$playerInstanceId = 1L;
    }

    @Inject(method = "handleRespawn(Lnet/minecraft/network/play/server/S07PacketRespawn;)V", at = @At("RETURN"))
    private void ysmu$respawned(S07PacketRespawn packet, CallbackInfo ci) {
        ysmu$playerInstanceId = PlayerBinding.respawn(ysmu$playerInstanceId);
    }

    @Override
    public long ysmu$playerInstanceId() {
        return ysmu$playerInstanceId;
    }
}
