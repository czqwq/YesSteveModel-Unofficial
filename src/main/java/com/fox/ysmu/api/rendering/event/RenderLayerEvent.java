package com.fox.ysmu.api.rendering.event;

import java.util.Map;

import net.minecraft.entity.EntityLivingBase;

import org.joml.Matrix4f;

import com.fox.ysmu.api.rendering.Bone;

import cpw.mods.fml.common.eventhandler.Cancelable;
import cpw.mods.fml.common.eventhandler.Event;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.YsmRenderType;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * Posted immediately before YSMU renders the entity's registered layers.
 * Cancelling skips those layers for this draw only. The supplied model is the same live model used by
 * {@link RenderModelEvent}, and the event is only valid during this call.
 *
 * <p>
 * Ported from YSM dev/1.20 api/rendering/event/RenderLayerEvent.java:11-51 and
 * geckolib3/geo/GeoReplacedEntityRenderer.java:147-170,282-291. The 1.7.10 host exposes the
 * current root matrix instead of a mutable PoseStack and has no buffer-source argument.
 * </p>
 */
@Cancelable
public final class RenderLayerEvent extends Event implements AutoCloseable {

    private final EntityLivingBase target;
    private final GeoModel model;
    private final DrawBones draw;
    private final float limbSwing;
    private final float limbSwingAmount;
    private final float partialTicks;
    private final float ageInTicks;
    private final float netHeadYaw;
    private final float headPitch;

    public RenderLayerEvent(EntityLivingBase target, GeoModel model, float limbSwing, float limbSwingAmount,
        float partialTicks, float ageInTicks, float netHeadYaw, float headPitch) {
        this(target, model, limbSwing, limbSwingAmount, partialTicks, ageInTicks, netHeadYaw, headPitch, 1, 1);
    }

    public RenderLayerEvent(EntityLivingBase target, GeoModel model, float limbSwing, float limbSwingAmount,
        float partialTicks, float ageInTicks, float netHeadYaw, float headPitch, float width, float height) {
        this(
            target,
            model,
            limbSwing,
            limbSwingAmount,
            partialTicks,
            ageInTicks,
            netHeadYaw,
            headPitch,
            width,
            height,
            null,
            false,
            RenderContext.NONE);
    }

    public RenderLayerEvent(EntityLivingBase target, GeoModel model, float limbSwing, float limbSwingAmount,
        float partialTicks, float ageInTicks, float netHeadYaw, float headPitch, float width, float height,
        YsmRenderType type, boolean renderLayersFirst, RenderContext ctx) {
        this(
            target,
            model,
            limbSwing,
            limbSwingAmount,
            partialTicks,
            ageInTicks,
            netHeadYaw,
            headPitch,
            width,
            height,
            type,
            renderLayersFirst,
            ctx,
            null);
    }

    public RenderLayerEvent(EntityLivingBase target, GeoModel model, float limbSwing, float limbSwingAmount,
        float partialTicks, float ageInTicks, float netHeadYaw, float headPitch, float width, float height,
        YsmRenderType type, boolean renderLayersFirst, RenderContext ctx, AnimationEvent<?> predicate) {
        this.target = target;
        this.model = model;
        this.draw = new DrawBones(model, width, height, type, renderLayersFirst, ctx, target, predicate);
        this.limbSwing = limbSwing;
        this.limbSwingAmount = limbSwingAmount;
        this.partialTicks = partialTicks;
        this.ageInTicks = ageInTicks;
        this.netHeadYaw = netHeadYaw;
        this.headPitch = headPitch;
    }

    public EntityLivingBase target() {
        return target;
    }

    public Object modelKey() {
        return model;
    }

    /** Active locator poses for this layer draw, as in YSM RenderLayerEvent.java:33-35. */
    public GeoRenderData renderData() {
        return draw.renderData(partialTicks);
    }

    /** Snapshot of the same scaled model-view root as {@link RenderModelEvent#pose()}, in blocks. */
    public Matrix4f poseStack() {
        return draw.pose();
    }

    /** Changes apply to these layers only, including when a listener cancels or throws. */
    public Map<String, Bone> bones() {
        return draw.bones();
    }

    @Override
    public void close() {
        draw.close();
    }

    public float limbSwing() {
        return limbSwing;
    }

    public float limbSwingAmount() {
        return limbSwingAmount;
    }

    public float partialTicks() {
        return partialTicks;
    }

    public float ageInTicks() {
        return ageInTicks;
    }

    public float netHeadYaw() {
        return netHeadYaw;
    }

    public float headPitch() {
        return headPitch;
    }
}
