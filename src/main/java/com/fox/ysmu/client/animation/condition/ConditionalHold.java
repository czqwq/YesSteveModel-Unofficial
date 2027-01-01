package com.fox.ysmu.client.animation.condition;

import net.minecraft.entity.player.EntityPlayer;

import com.fox.ysmu.compat.BackhandCompat;

/** The model's hold condition for one hand. See {@link HandItemCondition} for the shared selection order. */
public class ConditionalHold {

    final HandItemCondition conditions;

    public ConditionalHold(boolean isMainHand) {
        conditions = new HandItemCondition(isMainHand ? "hold_mainhand" : "hold_offhand", true);
    }

    public void addTest(String name) {
        conditions.addTest(name);
    }

    public String doTest(EntityPlayer player, boolean isMainHand) {
        return conditions.doTest(BackhandCompat.getItemInHand(player, isMainHand));
    }
}
