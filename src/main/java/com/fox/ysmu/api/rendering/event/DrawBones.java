package com.fox.ysmu.api.rendering.event;

import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

import net.minecraft.entity.EntityLivingBase;

import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import com.fox.ysmu.api.rendering.Bone;
import com.fox.ysmu.client.render.AppliedModelRegistry;

import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.geo.IGeoRenderer;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.YsmRenderType;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * RenderModelEvent.java:11-53 and RenderLayerEvent.java:11-51 use per-draw render data.
 * The 1.7.10 renderer shares geometry, so nested layer edits must unwind before body edits.
 */
final class DrawBones implements AutoCloseable {

    private final GeoModel model;
    private final float width;
    private final float height;
    private final YsmRenderType type;
    private final boolean renderLayersFirst;
    private final RenderContext ctx;
    private final EntityLivingBase target;
    private final Object installation;
    private final AnimationEvent<?> predicate;
    private GeoRenderData renderData;
    private Map<String, Bone> bones;
    private boolean closed;

    DrawBones(GeoModel model, float width, float height, YsmRenderType type, boolean renderLayersFirst,
        RenderContext ctx) {
        this(model, width, height, type, renderLayersFirst, ctx, null, null);
    }

    DrawBones(GeoModel model, float width, float height, YsmRenderType type, boolean renderLayersFirst,
        RenderContext ctx, EntityLivingBase target, AnimationEvent<?> predicate) {
        this.target = target;
        // Capture before the first listener. A nested draw can replace the binding before renderData() is read.
        this.installation = target == null || predicate == null ? null : AppliedModelRegistry.installed(target, model);
        this.predicate = predicate;
        this.model = model;
        this.type = type;
        this.renderLayersFirst = renderLayersFirst;
        this.ctx = ctx;
        this.width = width;
        this.height = height;
    }

    // GeoReplacedEntityRenderer.java:147-170 and IGeoRenderer.java:29-33 scale before either event.
    // On 1.7.10 both events run outside renderEarly/renderAfter, so include the pending scale once.
    Matrix4f pose() {
        checkOpen();
        FloatBuffer values = BufferUtils.createFloatBuffer(16);
        GL11.glGetFloat(GL11.GL_MODELVIEW_MATRIX, values);
        var m = IGeoRenderer.MATRIX_STACK.getModelMatrix();
        Matrix4f local = new Matrix4f(
            m.m00,
            m.m10,
            m.m20,
            m.m30,
            m.m01,
            m.m11,
            m.m21,
            m.m31,
            m.m02,
            m.m12,
            m.m22,
            m.m32,
            m.m03,
            m.m13,
            m.m23,
            m.m33);
        return new Matrix4f().set(values)
            .mul(local)
            .scale(width, height, width);
    }

    void checkOpen() {
        if (closed) throw new IllegalStateException("Model draw has ended");
    }

    boolean isOpen() {
        return !closed;
    }

    GeoModel model() {
        checkOpen();
        return model;
    }

    GeoRenderData renderData(float partialTicks) {
        checkOpen();
        if (renderData == null) {
            renderData = new GeoRenderData(
                this,
                width,
                height,
                partialTicks,
                type,
                renderLayersFirst,
                ctx,
                target,
                installation,
                predicate);
        }
        return renderData;
    }

    /** Sorted by exact name. Neither the index nor any geometry is built for uninterested listeners. */
    Map<String, Bone> bones() {
        checkOpen();
        if (bones == null) {
            Map<String, Bone> index = new TreeMap<>();
            for (GeoBone root : model.topLevelBones) collect(root, index);
            bones = Collections.unmodifiableMap(index);
        }
        return bones;
    }

    private static void collect(GeoBone bone, Map<String, Bone> index) {
        index.put(bone.getName(), new GeoBoneAdapter(bone));
        for (GeoBone child : bone.childBones) collect(child, index);
    }

    /** Renderer only. Restore even if a listener or draw throws, before the shared model can be reused. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (bones != null) {
            for (Bone bone : bones.values()) ((GeoBoneAdapter) bone).restore();
        }
    }
}
