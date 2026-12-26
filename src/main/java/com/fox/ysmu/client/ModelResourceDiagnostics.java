package com.fox.ysmu.client;

import java.util.ArrayDeque;
import java.util.List;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ResourceDiagnostics;
import com.fox.ysmu.util.ResourceDiagnostics.Kind;

import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * GeoModel.java:71,105-109 and ModelRenderTarget.java:77-82,210-216,330-334 at 9f11443.
 * A 1.7 target does not own a native cleanup state. Its main, vehicle or projectile geometry is the
 * resource kept in the renderer cache until replacement or eviction. A player's arm belongs to its
 * main target. The port publishes the player's skins together, leaving selection to the drawing entity.
 */
public final class ModelResourceDiagnostics {

    private ModelResourceDiagnostics() {}

    static void prepared(ResourceLocation id, GeoModel model) {
        int count = 0;
        var pending = new ArrayDeque<>(model.topLevelBones);
        while (!pending.isEmpty()) {
            var bone = pending.removeLast();
            ++count;
            pending.addAll(bone.childBones);
        }
        var trace = ResourceTrace.client();
        String description = id + " bones=" + count;
        ResourceDiagnostics.track(Kind.GEO, model, description);
        ResourceTrace.info(trace, "geometry_register", description, "success");
        String part = ModelIdUtil.getSubNameFromId(id);
        if ("main".equals(part) || part.startsWith(ClientModelManager.PROJECTILE_KEY_PREFIX)
            || part.startsWith(ClientModelManager.VEHICLE_KEY_PREFIX)) {
            ResourceDiagnostics.track(Kind.RENDERTARGET, model, id + " prepared");
            ResourceTrace.info(trace, "target_prepare", id, "success");
        }
    }

    /** Called only after publication, on the same thread that owns the texture tables. */
    public static void published(ResourceLocation id, GeoModel model) {
        var base = ModelIdUtil.getParentModelId(id);
        String part = ModelIdUtil.getSubNameFromId(id);
        if ("main".equals(part)) {
            ResourceDiagnostics.track(
                Kind.RENDERTARGET,
                model,
                id + " textures=" + ClientModelManager.MODELS.getOrDefault(base, List.of()));
            ResourceTrace.info(ResourceTrace.client(), "target_publish", id, "success");
            return;
        }
        List<ResourceLocation> textures;
        if (part.startsWith(ClientModelManager.PROJECTILE_KEY_PREFIX)) {
            textures = ClientModelManager.PROJECTILE_TEXTURE_IDS.get(base);
        } else if (part.startsWith(ClientModelManager.VEHICLE_KEY_PREFIX)) {
            textures = ClientModelManager.VEHICLE_TEXTURE_IDS.get(base);
        } else {
            return;
        }
        if (textures == null) return;
        String prefix = part + "_";
        for (var texture : textures) {
            if (texture.getResourcePath()
                .contains(prefix)) {
                ResourceDiagnostics.track(Kind.RENDERTARGET, model, id + " texture=" + texture);
                ResourceTrace.info(ResourceTrace.client(), "target_publish", id, "success");
                return;
            }
        }
    }

    public static void released(GeoModel model) {
        var trace = ResourceTrace.client();
        var target = ResourceDiagnostics.untrack(Kind.RENDERTARGET, model);
        var geometry = ResourceDiagnostics.untrack(Kind.GEO, model);
        if (target != null) ResourceTrace.info(trace, "target_cleanup", target, "success");
        if (geometry != null) ResourceTrace.info(trace, "geometry_unregister", geometry, "success");
    }
}
