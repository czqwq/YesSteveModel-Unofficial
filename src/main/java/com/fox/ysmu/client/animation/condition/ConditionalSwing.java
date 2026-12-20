package com.fox.ysmu.client.animation.condition;

import net.minecraft.entity.player.EntityPlayer;

import com.fox.ysmu.compat.BackhandCompat;

/** The model's swing condition for one hand. See {@link HandItemCondition} for the shared selection order. */
public class ConditionalSwing {

    final HandItemCondition conditions;

    /** Compatibility entry for a main-hand swing. */
    public ConditionalSwing() {
        this(true);
    }

    public ConditionalSwing(boolean isMainHand) {
        conditions = new HandItemCondition(isMainHand ? "swing" : "swing_offhand", false);
    }

    public void addTest(String name) {
        conditions.addTest(name);
    }

    public String doTest(EntityPlayer player, boolean isMainHand) {
        return conditions.doTest(BackhandCompat.getItemInHand(player, isMainHand));
    }
}
