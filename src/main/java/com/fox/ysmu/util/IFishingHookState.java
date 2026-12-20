package com.fox.ysmu.util;

import javax.annotation.Nullable;

import net.minecraft.entity.Entity;

/** FishingHookAccessor.java:8-15 and ProjectileBuiltins.java:30-42. */
public interface IFishingHookState {

    boolean ysmu$isBiting();

    @Nullable
    Entity ysmu$getHookedIn();
}
