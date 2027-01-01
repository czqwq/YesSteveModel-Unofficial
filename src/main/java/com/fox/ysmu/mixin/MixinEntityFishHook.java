package com.fox.ysmu.mixin;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.projectile.EntityFishHook;
import net.minecraft.world.World;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.fox.ysmu.network.message.S2CVehicleModelState;
import com.fox.ysmu.util.IFishingHookState;

/**
 * ProjectileEntityMixin.java:15-27 and ProjectileBuiltins.java:30-42. Unlike modern FishingHook,
 * EntityFishHook.java:202-212,371-401,530-542 keeps these two facts only on the server.
 */
@Mixin(EntityFishHook.class)
public abstract class MixinEntityFishHook implements IFishingHookState {

    @Shadow
    private int field_146045_ax;

    @Unique
    private static final int ysmu$HOOKED = 16;
    @Unique
    private static final int ysmu$BITING = 17;

    @Inject(
        method = "<init>(Lnet/minecraft/world/World;Lnet/minecraft/entity/player/EntityPlayer;)V",
        at = @At("RETURN"))
    private void ysmu$assignAngler(World world, EntityPlayer player, CallbackInfo ci) {
        S2CVehicleModelState.onProjectileOwner((Entity) (Object) this, player);
    }

    // Entity.java:217-220 uses 0/1 and EntityFishHook.java:106 has no additional slots. Preserve
    // every subclass's own layout. Vanilla clients ignore absent keys (DataWatcher.java:350-366).
    @Inject(method = "entityInit", at = @At("TAIL"))
    private void ysmu$initFishingData(CallbackInfo ci) {
        var hook = (EntityFishHook) (Object) this;
        if (hook.getClass() != EntityFishHook.class) return;
        hook.getDataWatcher()
            .addObject(ysmu$HOOKED, -1);
        hook.getDataWatcher()
            .addObject(ysmu$BITING, (byte) 0);
    }

    @Inject(method = "onUpdate", at = @At("RETURN"))
    private void ysmu$updateFishingData(CallbackInfo ci) {
        var hook = (EntityFishHook) (Object) this;
        if (hook.getClass() != EntityFishHook.class || hook.worldObj.isRemote) return;
        var caught = hook.field_146043_c;
        hook.getDataWatcher()
            .updateObject(ysmu$HOOKED, caught == null ? -1 : caught.getEntityId());
        hook.getDataWatcher()
            .updateObject(ysmu$BITING, (byte) (field_146045_ax > 0 ? 1 : 0));
    }

    @Unique
    @Override
    public boolean ysmu$isBiting() {
        var hook = (EntityFishHook) (Object) this;
        return hook.getClass() == EntityFishHook.class ? hook.getDataWatcher()
            .getWatchableObjectByte(ysmu$BITING) != 0 : field_146045_ax > 0;
    }

    @Unique
    @Override
    public Entity ysmu$getHookedIn() {
        var hook = (EntityFishHook) (Object) this;
        if (hook.getClass() != EntityFishHook.class) return hook.field_146043_c;
        int id = hook.getDataWatcher()
            .getWatchableObjectInt(ysmu$HOOKED);
        return id < 0 ? null : hook.worldObj.getEntityByID(id);
    }
}
