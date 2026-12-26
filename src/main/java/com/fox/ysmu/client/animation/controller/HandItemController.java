package com.fox.ysmu.client.animation.controller;

import net.minecraft.item.ItemStack;

import com.fox.ysmu.client.entity.CustomPlayerEntity;

import software.bernie.geckolib3.core.controller.AnimationController;

/**
 * HumanoidStateTracker.java:8-38 holds one stack reference per hand. The 1.7.10 renderer shares its
 * animatable across subjects, so the two hand controllers in each subject's AnimationData own those references.
 */
public final class HandItemController extends AnimationController<CustomPlayerEntity> {

    private ItemStack previous;

    public HandItemController(CustomPlayerEntity owner, String name,
        IAnimationPredicate<CustomPlayerEntity> predicate) {
        super(owner, name, 2.0f, predicate);
    }

    /** MainhandPredicate.java:51-55,68-73 and OffhandPredicate.java:36-40,53-59. */
    public void observe(ItemStack stack) {
        if (sameItem(previous, stack)) return;
        previous = stack;
        markNeedsReload();
    }

    static boolean sameItem(ItemStack previous, ItemStack stack) {
        if (previous == stack) return true;
        if (previous == null || stack == null) return false;
        return previous.isItemDamaged() ? stack.getItem() == previous.getItem()
            : ItemStack.areItemStacksEqual(previous, stack);
    }

    @Override
    public void releaseAnimationResources() {
        previous = null;
        super.releaseAnimationResources();
    }
}
