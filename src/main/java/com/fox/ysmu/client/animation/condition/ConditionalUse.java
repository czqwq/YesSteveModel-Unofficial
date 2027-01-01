package com.fox.ysmu.client.animation.condition;

import net.minecraft.entity.player.EntityPlayer;

import com.fox.ysmu.compat.BackhandCompat;

/** The model's use condition for one hand. See {@link HandItemCondition} for the shared selection order. */
public class ConditionalUse {

    final HandItemCondition conditions;

    public ConditionalUse(boolean isMainHand) {
        conditions = new HandItemCondition(isMainHand ? "use_mainhand" : "use_offhand", false);
    }

    public void addTest(String name) {
        conditions.addTest(name);
    }

    public String doTest(EntityPlayer player, boolean isMainHand) {
        return conditions.doTest(BackhandCompat.getItemInHand(player, isMainHand));
    }
}
