package com.fox.ysmu.mixin;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.projectile.EntityThrowable;
import net.minecraft.world.World;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.fox.ysmu.network.message.S2CVehicleModelState;

/** ProjectileEntityMixin.java:15-27. EntityThrowable.java:54-57 assigns its thrower only in this constructor. */
@Mixin(EntityThrowable.class)
public abstract class MixinEntityProjectileOwner {

    @Inject(method = "<init>(Lnet/minecraft/world/World;Lnet/minecraft/entity/EntityLivingBase;)V", at = @At("RETURN"))
    private void ysmu$assignThrower(World world, EntityLivingBase owner, CallbackInfo ci) {
        S2CVehicleModelState.onProjectileOwner((Entity) (Object) this, owner);
    }
}
