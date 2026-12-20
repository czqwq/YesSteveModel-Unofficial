package com.fox.ysmu.expression.host.builtin;

import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;

import com.fox.ysmu.client.animation.AnimationRegister;
import com.fox.ysmu.compat.EtFuturumCompat;
import com.fox.ysmu.expression.host.SubjectSample.Control;

/**
 * ControllerPredicateBuiltins.java:34-36,179-247. The 1.7 actor has no swimming pose or riptide.
 * Use the same swimming, flight, Elytra and remote-ground sources as the player state table.
 */
public final class ControllerPredicateBuiltins {

    private ControllerPredicateBuiltins() {}

    public static Control classify(EntityLivingBase living, boolean preview, float limbSwingAmount) {
        if (preview || living.ridingEntity != null && living.ridingEntity.isEntityAlive()) return Control.NONE;
        if (!living.isEntityAlive()) return Control.DEATH;
        if (living.isPlayerSleeping()) return Control.SLEEP;
        boolean moving = Math.abs(limbSwingAmount) > 0.05f;
        if (living.isInWater() && moving) return Control.SWIM;
        if (living.isOnLadder()) {
            float vertical = verticalSpeed(living);
            if (vertical > 0) return Control.LADDER_UP;
            return vertical == 0 ? Control.LADDER_STILLNESS : Control.LADDER_DOWN;
        }
        boolean ground = living.onGround;
        if (living instanceof EntityPlayer player) {
            if (AnimationRegister.isPlayerFlying(player)) return Control.FLY;
            if (EtFuturumCompat.isElytraFlying(player)) return Control.ELYTRA_FLY;
            ground = AnimationRegister.isPlayerOnGround(player);
        }
        if (living.isInWater() && !ground) return Control.SWIM_STAND;
        if (living.hurtTime > 0) return Control.ATTACKED;
        if (!ground && !living.isInWater()) return Control.JUMP;
        if (ground && living.isSneaking()) return moving ? Control.SNEAK : Control.SNEAKING;
        if (ground && living.isSprinting()) return Control.RUN;
        if (ground && moving) return Control.WALK;
        return Control.IDLE;
    }

    /** Also used by the coded main-state ladder predicates, AnimationRegister.java:31-36,71-73. */
    public static float verticalSpeed(EntityLivingBase living) {
        return 20 * (float) (living.posY - living.prevPosY);
    }
}
