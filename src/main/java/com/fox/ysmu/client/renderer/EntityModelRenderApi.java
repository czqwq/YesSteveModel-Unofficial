package com.fox.ysmu.client.renderer;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.api.rendering.BonePoseView;
import com.fox.ysmu.api.rendering.event.RenderModelEvent;
import com.fox.ysmu.client.ClientProxy;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.data.NPCData;

import software.bernie.geckolib3.resource.GeckoLibCache;

/**
 * Client-side entry point for player WORLD pose queries and rendering non-player entities.
 * <p>
 * A companion or NPC mod that owns its own renderer should register the entity's model once, then call
 * {@link #render} from its render pass - the same coordinates it would pass to a vanilla renderer. YSMU sets
 * the shared animatable, posts {@code SpecialPlayerRenderEvent} so other listeners can still override the
 * texture, and draws the GeckoLib model. Subscribe to {@link RenderModelEvent} on the Forge event bus
 * to read or temporarily edit {@link RenderModelEvent#bones()} after animation and before body drawing.
 * <p>
 * {@link #render} returns whether a frame was drawn, so a caller can fall back to its own renderer when this
 * client has not loaded the model. {@link #isModelLoaded} answers the same question without drawing.
 * <p>
 * Mods whose renderer still routes through {@code RendererLivingEntity#doRender} do not need to call this;
 * YSMU intercepts {@code RenderLivingEvent.Pre} for entities already present in the registry.
 */
public final class EntityModelRenderApi {

    private EntityModelRenderApi() {}

    /**
     * YSM 9f11443f EntityRenderOutputs.java:50-62 and EntityExecutionLifecycle.java:122-127.
     * Borrows the player's last completed WORLD pose, possibly from an earlier frame. Returns null
     * until a matching installation has published one. No animation, loading or rendering is triggered.
     * Client thread only. Copy the desired matrices before the next extraction or resource change.
     */
    @Nullable
    public static BonePoseView previousModelState(EntityPlayer player) {
        Minecraft client = Minecraft.getMinecraft();
        if (client == null) return null;
        if (!client.func_152345_ab()) throw new IllegalStateException("WORLD pose requires the client thread");
        if (player == null || player.isDead
            || client.theWorld == null
            || player.worldObj != client.theWorld
            || player != client.thePlayer && client.theWorld.getEntityByID(player.getEntityId()) != player) return null;
        var renderer = ClientProxy.getInstance();
        var applied = AppliedModelRegistry.applied(player);
        if (renderer == null || applied == null) return null;
        var session = renderer.installedSession(player, applied.mainModelId());
        if (session == null) return null;
        var model = GeckoLibCache.getInstance()
            .getGeoModels()
            .get(applied.mainModelId());
        return session.poses.previousModelState(player, model, applied.textureId());
    }

    /** Whether the entity currently has a model override registered on this client. */
    public static boolean hasModel(EntityLivingBase entity) {
        return NPCData.contains(entity);
    }

    /** Whether this client can actually draw the entity's registered override. */
    public static boolean isModelLoaded(EntityLivingBase entity) {
        CustomPlayerRenderer renderer = ClientProxy.getInstance();
        return renderer != null && renderer.canDrawModelFor(entity);
    }

    /** Registers a client-side override, for example from a packet the companion mod handles itself. */
    public static void setModel(EntityLivingBase entity, ResourceLocation modelId, ResourceLocation textureId) {
        NPCData.put(entity, modelId, textureId);
    }

    public static void clearModel(EntityLivingBase entity) {
        NPCData.remove(entity);
    }

    /**
     * Renders the entity with the model currently registered for it.
     *
     * @param partialTicks partial render tick, as passed to the caller's render method.
     * @return {@code true} when YSM produced a frame; {@code false} when the model this entity asked for is
     *         not loaded on this client, so the caller should render the entity itself instead of allowing
     *         YSM's generic default model to stand in for it.
     */
    public static boolean render(EntityLivingBase entity, double x, double y, double z, float entityYaw,
        float partialTicks) {
        CustomPlayerRenderer renderer = ClientProxy.getInstance();
        if (renderer == null) {
            return false;
        }
        return renderer.doRenderModel(entity, x, y, z, entityYaw, partialTicks);
    }
}
