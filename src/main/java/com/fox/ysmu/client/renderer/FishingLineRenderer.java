package com.fox.ysmu.client.renderer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.entity.projectile.EntityFishHook;
import net.minecraft.item.ItemFishingRod;
import net.minecraft.util.MathHelper;
import net.minecraft.util.Vec3;

import org.lwjgl.opengl.GL11;

/**
 * FishingHookRendererReplace.java:23-41,46-111,125-145. A successful replacement owns the line as well
 * as the bobber. The 1.7 first-person hand projection comes from RenderFish.java:58-68.
 */
final class FishingLineRenderer {

    private FishingLineRenderer() {}

    static void render(EntityFishHook hook, double x, double y, double z, float partial) {
        var player = hook.field_146042_b;
        if (player == null) return;
        var held = player.getHeldItem();
        int hand = held != null && held.getItem() instanceof ItemFishingRod ? 1 : -1;
        double px = lerp(player.prevPosX, player.posX, partial);
        double py = lerp(player.prevPosY, player.posY, partial);
        double pz = lerp(player.prevPosZ, player.posZ, partial);
        var mc = Minecraft.getMinecraft();
        // On this host the local player's position already includes the eye offset.
        if (player == mc.thePlayer && mc.gameSettings.thirdPersonView == 0) {
            float swing = MathHelper.sin(MathHelper.sqrt_float(player.getSwingProgress(partial)) * (float) Math.PI);
            var offset = Vec3.createVectorHelper(-0.5D * hand, 0.03D, 0.8D);
            offset
                .rotateAroundX((float) -Math.toRadians(lerp(player.prevRotationPitch, player.rotationPitch, partial)));
            offset.rotateAroundY((float) -Math.toRadians(lerp(player.prevRotationYaw, player.rotationYaw, partial)));
            offset.rotateAroundY(swing * 0.5F);
            offset.rotateAroundX(-swing * 0.7F);
            px += offset.xCoord;
            py += offset.yCoord;
            pz += offset.zCoord;
        } else {
            float body = (float) Math.toRadians(lerp(player.prevRenderYawOffset, player.renderYawOffset, partial));
            double sin = MathHelper.sin(body);
            double cos = MathHelper.cos(body);
            px -= cos * hand * 0.35D + sin * 0.8D;
            py += (player == mc.thePlayer ? 0 : player.getEyeHeight()) - 0.45D;
            if (player.isSneaking()) py -= 0.1875D;
            pz += cos * 0.8D - sin * hand * 0.35D;
        }

        double dx = px - lerp(hook.prevPosX, hook.posX, partial);
        double dy = py - lerp(hook.prevPosY, hook.posY, partial) - 0.25D;
        double dz = pz - lerp(hook.prevPosZ, hook.posZ, partial);
        var buffer = Tessellator.instance;
        boolean owned = false;
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glDisable(GL11.GL_LIGHTING);
            buffer.startDrawing(GL11.GL_LINE_STRIP);
            owned = true;
            buffer.setColorOpaque_I(0);
            for (int i = 0; i <= 16; i++) {
                double t = i / 16D;
                buffer.addVertex(x + dx * t, y + dy * (t * t + t) * 0.5D + 0.25D, z + dz * t);
            }
            buffer.draw();
            owned = false;
        } finally {
            try {
                if (owned) TessellatorDrawRecovery.discardOwnedBatch(buffer);
            } finally {
                GL11.glPopAttrib();
            }
        }
    }

    private static double lerp(double from, double to, float partial) {
        return from + (to - from) * partial;
    }
}
