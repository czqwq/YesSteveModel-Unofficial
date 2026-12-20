package com.fox.ysmu.mixin;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.projectile.EntityFireball;
import net.minecraft.util.DamageSource;
import net.minecraft.world.World;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.fox.ysmu.network.message.S2CVehicleModelState;

/** ProjectileEntityMixin.java:15-27. EntityFireball.java:65-68,313-316 has two distinct owner writes. */
@Mixin(EntityFireball.class)
public abstract class MixinEntityFireballOwner {

    @Inject(
        method = "<init>(Lnet/minecraft/world/World;Lnet/minecraft/entity/EntityLivingBase;DDD)V",
        at = @At("RETURN"))
    private void ysmu$assignShooter(World world, EntityLivingBase owner, double x, double y, double z,
        CallbackInfo ci) {
        S2CVehicleModelState.onProjectileOwner((Entity) (Object) this, owner);
    }

    @Inject(
        method = "attackEntityFrom",
        at = @At(
            value = "FIELD",
            target = "Lnet/minecraft/entity/projectile/EntityFireball;shootingEntity:Lnet/minecraft/entity/EntityLivingBase;",
            shift = At.Shift.AFTER))
    private void ysmu$assignDeflector(DamageSource source, float amount, CallbackInfoReturnable<Boolean> ci) {
        var fireball = (EntityFireball) (Object) this;
        S2CVehicleModelState.onProjectileOwner(fireball, fireball.shootingEntity);
    }
}
