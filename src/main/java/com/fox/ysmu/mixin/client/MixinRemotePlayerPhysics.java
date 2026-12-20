package com.fox.ysmu.mixin.client;

import net.minecraft.client.entity.EntityOtherPlayerMP;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.fox.ysmu.client.render.PlayerPhysicsSession;

/**
 * 1.7 stores remote interpolation on EntityOtherPlayerMP itself.
 * ClientPlayerPhysicsPacketsMixin.java:23-36 and WorldEntityUpdates.java:466-485.
 */
@Mixin(EntityOtherPlayerMP.class)
public abstract class MixinRemotePlayerPhysics implements PlayerPhysicsSession.Interpolation {

    @Shadow
    private int otherPlayerMPPosRotationIncrements;
    @Shadow
    private double otherPlayerMPX;
    @Shadow
    private double otherPlayerMPY;
    @Shadow
    private double otherPlayerMPZ;

    @Override
    public boolean ysmu$matches(double x, double y, double z) {
        return otherPlayerMPX == x && otherPlayerMPY == y && otherPlayerMPZ == z;
    }

    @Override
    public boolean ysmu$interpolating() {
        return otherPlayerMPPosRotationIncrements > 0;
    }

    @Inject(method = "setPositionAndRotation2", at = @At("HEAD"))
    private void ysmu$target(double x, double y, double z, float yaw, float pitch, int steps, CallbackInfo ci) {
        PlayerPhysicsSession.remoteTarget((EntityOtherPlayerMP) (Object) this, this, x, y, z);
    }
}
