package com.fox.ysmu.mixin;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S01PacketJoinGame;
import net.minecraft.network.play.server.S07PacketRespawn;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.network.PlayerBinding;

/** ServerPlayerBindingMixin.java:27-39. A dimension transfer can keep the server-side player object. */
@Mixin(NetHandlerPlayServer.class)
public abstract class MixinServerPlayerBinding implements PlayerBinding {

    @Shadow
    public EntityPlayerMP playerEntity;

    @Unique
    private long ysmu$playerInstanceId;

    @Inject(method = "sendPacket(Lnet/minecraft/network/Packet;)V", at = @At("RETURN"))
    private void ysmu$sentPlayerBinding(Packet packet, CallbackInfo ci) {
        if (packet instanceof S01PacketJoinGame) {
            ysmu$playerInstanceId = 1L;
        } else if (packet instanceof S07PacketRespawn) {
            ysmu$playerInstanceId = PlayerBinding.respawn(ysmu$playerInstanceId);
            var info = ExtendedModelInfo.get(playerEntity);
            if (info != null && info.getSelectionIntent() > 0) {
                info.setSelectionIntent(0L);
                info.markDirty();
            }
        }
    }

    @Override
    public long ysmu$playerInstanceId() {
        return ysmu$playerInstanceId;
    }
}
