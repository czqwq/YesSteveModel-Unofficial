package com.fox.ysmu.mixin;

import net.minecraft.entity.Entity;
import net.minecraft.world.World;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.fox.ysmu.data.VehicleModelStates;
import com.fox.ysmu.network.message.S2CVehicleModelState;

/** ServerLevelMixin.java:13-23. World.java:2289-2299 also covers minecarts that skip Entity.onUpdate. */
@Mixin(World.class)
public abstract class MixinEntityModelRecovery {

    @Inject(
        method = "updateEntityWithOptionalForce",
        at = { @At(value = "INVOKE", target = "Lnet/minecraft/entity/Entity;updateRidden()V"),
            @At(value = "INVOKE", target = "Lnet/minecraft/entity/Entity;onUpdate()V") })
    private void ysmu$recoverAssignment(Entity entity, boolean force, CallbackInfo ci) {
        if (entity.worldObj == null || entity.worldObj.isRemote) return;
        var state = VehicleModelStates.get(entity);
        if (state != null) S2CVehicleModelState.recover(entity, state);
    }
}
