package com.fox.ysmu.client.renderer;

import net.minecraft.client.renderer.Tessellator;

import com.fox.ysmu.mixin.client.TessellatorDrawAccess;

/**
 * 1.7.10's Tessellator has no abort operation for a failed, partially emitted batch.
 *
 * <p>
 * The upstream dispatcher lets the host draw when replacement rendering fails
 * ({@code client/renderer/replace/ProjectileRendererReplace.java:9-15}). In 1.7.10, the host shares the singleton
 * Tessellator, whose {@code startDrawing} rejects a still-open batch and whose private {@code reset} clears its
 * partial vertices
 * ({@code build/rfg/minecraft-src/java/net/minecraft/client/renderer/Tessellator.java:94-105,234-265}).
 * This adapter closes only a batch that the caller successfully opened.
 * </p>
 */
final class TessellatorDrawRecovery {

    private TessellatorDrawRecovery() {}

    /** Call only after the caller successfully opened this Tessellator batch. */
    static void discardOwnedBatch(Tessellator tessellator) {
        TessellatorDrawAccess access = (TessellatorDrawAccess) (Object) tessellator;
        access.ysmu$reset();
        access.ysmu$setDrawing(false);
    }
}
