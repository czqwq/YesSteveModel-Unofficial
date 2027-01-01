package com.fox.ysmu.client.renderer;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.rendering.BonePoseView;
import com.fox.ysmu.api.rendering.event.GeoRenderData;
import com.fox.ysmu.api.rendering.event.RenderModelEvent;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientProxy;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime;
import com.fox.ysmu.client.model.CustomPlayerModel;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.data.NPCData;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.geo.RenderContext;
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

    /** Same borrow contract for player bodies, replaced vehicles and projectiles. */
    @Nullable
    public static BonePoseView previousModelState(Entity entity) {
        if (entity instanceof EntityPlayer player) return previousModelState(player);
        return active(entity) ? ProjectileControllerRuntime.previousModelState(entity) : null;
    }

    public enum InstallationRelation {
        UNBOUND,
        MATCHING,
        RETAINED,
        DEFAULT_SUBSTITUTE
    }

    public enum BlockReason {
        NONE,
        UNASSIGNED,
        RESTRICTED,
        WAITING,
        FAILED,
        MISSING_PART,
        STALE_RESULT
    }

    /** YSM EntityModelBinding.java:713-733. Compare actual installed geometry and resolved texture. */
    public static InstallationRelation getInstallationRelation(EntityLivingBase entity) {
        var applied = installed(entity);
        if (applied == null) return InstallationRelation.UNBOUND;
        var requested = CustomPlayerRenderer.requestedModel(entity);
        if (requested == null) return InstallationRelation.UNBOUND;
        var model = ModelIdUtil.getModelIdFromMainId(requested);
        var texture = CustomPlayerModel.resolveTexture(
            model,
            ClientModelManager.MODELS.get(model),
            CustomPlayerRenderer.requestedTexture(entity),
            ClientModelManager.DECLARED_DEFAULT_TEXTURES.get(model));
        return relation(applied, requested, texture, CustomPlayerModel.DEFAULT_MAIN_MODEL);
    }

    static InstallationRelation relation(AppliedModelRegistry.Applied applied, ResourceLocation requested,
        ResourceLocation texture, ResourceLocation intrinsic) {
        if (applied == null) return InstallationRelation.UNBOUND;
        if (applied.mainModelId()
            .equals(requested)
            && applied.textureId()
                .equals(texture))
            return InstallationRelation.MATCHING;
        return applied.mainModelId()
            .equals(intrinsic) ? InstallationRelation.DEFAULT_SUBSTITUTE : InstallationRelation.RETAINED;
    }

    public static boolean hasInstalledModel(EntityLivingBase entity) {
        return installed(entity) != null;
    }

    public static boolean hasMatchingInstallation(EntityLivingBase entity) {
        return getInstallationRelation(entity) == InstallationRelation.MATCHING;
    }

    @Nullable
    public static ResourceLocation getInstalledModelId(EntityLivingBase entity) {
        var current = installed(entity);
        return current == null ? null : ModelIdUtil.getModelIdFromMainId(current.mainModelId());
    }

    @Nullable
    public static ResourceLocation getRequestedTextureName(EntityLivingBase entity) {
        return active(entity) ? CustomPlayerRenderer.requestedTexture(entity) : null;
    }

    @Nullable
    private static AppliedModelRegistry.Applied installed(EntityLivingBase entity) {
        if (!active(entity)) return null;
        var current = AppliedModelRegistry.applied(entity);
        if (current == null) return null;
        var main = current.mainModelId();
        if (!ClientModelManager.isModelReady(main)
            && !(main.equals(CustomPlayerModel.DEFAULT_MAIN_MODEL) && ClientModelManager.isFallbackAvailable()))
            return null;
        return AppliedModelRegistry.installed(
            entity,
            GeckoLibCache.getInstance()
                .getGeoModels()
                .get(main));
    }

    private static boolean active(Entity entity) {
        var mc = Minecraft.getMinecraft();
        if (mc == null) return false;
        if (!mc.func_152345_ab()) throw new IllegalStateException("Model queries require the client thread");
        return entity != null && !entity.isDead
            && mc.theWorld != null
            && entity.worldObj == mc.theWorld
            && (entity == mc.thePlayer || mc.theWorld.getEntityByID(entity.getEntityId()) == entity);
    }

    /** AnimatableEntity.java:632-693. Local producers continue to evaluate while hidden. */
    public static boolean isAssigned(EntityLivingBase entity) {
        return active(entity) && CustomPlayerRenderer.requestedModel(entity) != null;
    }

    public static boolean isPresentationAllowed(EntityLivingBase entity) {
        if (!isAssigned(entity)) return false;
        if (!(entity instanceof EntityPlayer player)) return true;
        var info = ExtendedModelInfo.get(player);
        return (info == null || !info.isDisabled())
            && !(player == Minecraft.getMinecraft().thePlayer ? Config.DISABLE_SELF_MODEL : Config.DISABLE_OTHER_MODEL);
    }

    public static boolean isRunRequired(EntityLivingBase entity) {
        return isAssigned(entity) && (entity == Minecraft.getMinecraft().thePlayer || isPresentationAllowed(entity));
    }

    @Nullable
    public static Throwable modelLoadFailure(EntityLivingBase entity) {
        if (!isAssigned(entity)) return null;
        return ClientModelManager
            .modelLoadFailure(ModelIdUtil.getModelIdFromMainId(CustomPlayerRenderer.requestedModel(entity)));
    }

    public static BlockReason getSelectionBlockReason(EntityLivingBase entity) {
        if (!isAssigned(entity)) return BlockReason.UNASSIGNED;
        if (!isRunRequired(entity)) return BlockReason.RESTRICTED;
        if (hasMatchingInstallation(entity)) return BlockReason.NONE;
        return modelLoadFailure(entity) == null ? BlockReason.WAITING : BlockReason.FAILED;
    }

    public static boolean canEvaluate(EntityLivingBase entity) {
        return isRunRequired(entity) && installed(entity) != null;
    }

    public static boolean canAcceptPlayback(EntityLivingBase entity) {
        return canEvaluate(entity);
    }

    /** AnimatableEntity.java:1075-1086. GUI preview owners are separate from tracked world entities on 1.7. */
    public static boolean canPrepare(EntityLivingBase entity, RenderContext context) {
        return isPresentationAllowed(entity) && canEvaluate(entity);
    }

    public static BlockReason getPreparationBlockReason(EntityLivingBase entity) {
        return getPreparationBlockReason(entity, RenderContext.NONE);
    }

    public static BlockReason getPreparationBlockReason(EntityLivingBase entity, RenderContext context) {
        if (!isAssigned(entity)) return BlockReason.UNASSIGNED;
        if (!isPresentationAllowed(entity)) return BlockReason.RESTRICTED;
        return canPrepare(entity, context) ? BlockReason.NONE : getSelectionBlockReason(entity);
    }

    /** EntityRenderOutputs.java:116-129. This port lends the result only during the event. */
    public static boolean canConsume(EntityLivingBase entity, GeoRenderData data, RenderContext context) {
        return data != null && data.owner == entity
            && data.installation != null
            && data.ctx.equals(context)
            && data.modelState.isValid()
            && canPrepare(entity, context)
            && data.installation == installed(entity);
    }

    public static BlockReason getConsumptionBlockReason(EntityLivingBase entity, GeoRenderData data,
        RenderContext context) {
        var reason = getPreparationBlockReason(entity, context);
        if (reason != BlockReason.NONE) return reason;
        return canConsume(entity, data, context) ? BlockReason.NONE : BlockReason.STALE_RESULT;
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
