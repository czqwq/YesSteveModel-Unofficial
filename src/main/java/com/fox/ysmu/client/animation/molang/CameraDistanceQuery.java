package com.fox.ysmu.client.animation.molang;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;

import com.fox.ysmu.client.render.PlayerPhysicsSession;

/** Upstream expression/host/builtin/RenderBuiltins.java:79-84 measures from the main camera to the subject. */
public final class CameraDistanceQuery {

    private CameraDistanceQuery() {}

    public static double forPlayer(EntityPlayer player) {
        return forEntity(player);
    }

    /** Retained for callers passing partial ticks. The camera has already been interpolated for the frame. */
    public static double forEntity(Entity entity, float partialTicks) {
        return forEntity(entity);
    }

    public static double forEntity(Entity entity) {
        if (entity == null) return 0;
        var camera = PlayerPhysicsSession.mainCamera();
        if (camera == null) return 0;
        // RenderPlayer.java:160, EntityPlayer.java:170 and EntityOtherPlayerMP.java:29,41. Local player
        // posY includes the eye offset in 1.7. Remote players already have a zero offset.
        double y = entity instanceof EntityPlayer ? entity.posY - entity.yOffset : entity.posY;
        return camera.distanceTo(entity.posX, y, entity.posZ);
    }
}
