package com.fox.ysmu.api.rendering.event;

import java.util.Map;

import net.minecraft.entity.EntityLivingBase;

import org.joml.Matrix4f;

import com.fox.ysmu.api.rendering.Bone;
import com.fox.ysmu.api.rendering.YsmAnimationBridge;
import com.fox.ysmu.api.rendering.YsmAnimationClip;

import cpw.mods.fml.common.eventhandler.Cancelable;
import cpw.mods.fml.common.eventhandler.Event;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.core.util.Color;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.YsmRenderType;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * Client Forge event for the animated body immediately before drawing. Cancelling means the listener
 * supplies the body output. Ordinary pose edits need no cancellation. The renderer owns this scope.
 *
 * YSM dev/1.20 api/rendering/event/RenderModelEvent.java:11-53 and
 * geckolib3/geo/GeoReplacedEntityRenderer.java:147-173. On 1.7.10 the shared model is the identity
 * of the actual render data, including when the renderer keeps a previously loaded model.
 */
@Cancelable
public final class RenderModelEvent extends Event implements AutoCloseable {

    private final EntityLivingBase target;
    private final GeoModel model;
    private final YsmRenderType renderType;
    private final float partialTicks;
    private final int color;
    private final DrawBones draw;

    public RenderModelEvent(EntityLivingBase target, GeoModel model, YsmRenderType renderType, float partialTicks,
        float width, float height) {
        this(target, model, renderType, partialTicks, width, height, Color.WHITE.getColor());
    }

    public RenderModelEvent(EntityLivingBase target, GeoModel model, YsmRenderType renderType, float partialTicks,
        float width, float height, int color) {
        this(target, model, renderType, partialTicks, width, height, color, false, RenderContext.NONE);
    }

    public RenderModelEvent(EntityLivingBase target, GeoModel model, YsmRenderType renderType, float partialTicks,
        float width, float height, int color, boolean renderLayersFirst, RenderContext ctx) {
        this(target, model, renderType, partialTicks, width, height, color, renderLayersFirst, ctx, null);
    }

    public RenderModelEvent(EntityLivingBase target, GeoModel model, YsmRenderType renderType, float partialTicks,
        float width, float height, int color, boolean renderLayersFirst, RenderContext ctx,
        AnimationEvent<?> predicate) {
        this.target = target;
        this.color = color;
        this.model = model;
        this.draw = new DrawBones(model, width, height, renderType, renderLayersFirst, ctx, target, predicate);
        this.renderType = renderType;
        this.partialTicks = partialTicks;
    }

    public EntityLivingBase target() {
        return target;
    }

    public Object modelKey() {
        return model;
    }

    /** Active locator poses for this body draw, as in YSM RenderModelEvent.java:39-41. */
    public GeoRenderData renderData() {
        return draw.renderData(partialTicks);
    }

    public YsmRenderType renderType() {
        return renderType;
    }

    /** Packed ARGB modulation passed to the default body draw. */
    public int color() {
        return color;
    }

    public float partialTicks() {
        return partialTicks;
    }

    /** Apply an external action and expression after the model controllers. Times are elapsed seconds. */
    public void applyAnimations(YsmAnimationClip action, double actionSeconds, boolean loopAction,
        YsmAnimationClip expression, double expressionSeconds) {
        draw.checkOpen();
        YsmAnimationBridge.apply(this, action, actionSeconds, loopAction, expression, expressionSeconds);
    }

    public Map<String, Bone> bones() {
        return draw.bones();
    }

    /**
     * Copy of the current model-view root in blocks. 1.7.10 splits the upstream PoseStack between GL
     * and the engine stack. Include the pending renderEarly scale exactly once (YSM IGeoRenderer.java:29-33).
     */
    public Matrix4f pose() {
        return draw.pose();
    }

    @Override
    public void close() {
        draw.close();
    }
}
