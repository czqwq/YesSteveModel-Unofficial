package com.fox.ysmu.model.resource;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.api.rendering.event.GeoRenderData;
import com.fox.ysmu.api.rendering.event.RenderLayerEvent;
import com.fox.ysmu.api.rendering.event.RenderModelEvent;
import com.fox.ysmu.api.rendering.type.RenderStateModifier;
import com.fox.ysmu.client.model.locator.PlayerLocator;

import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.RiderPose;
import software.bernie.geckolib3.geo.YsmRenderType;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/** CPU-only regression for the draw metadata and the activity test shared by events and attachment layers. */
final class RenderEventLocatorCheck {

    private RenderEventLocatorCheck() {}

    static void run() {
        PlayerLocator.init(event -> {});
        GeoModel model = new GeoModel();
        GeoBone root = new GeoBone();
        root.name = "Root";
        model.topLevelBones.add(root);
        GeoBone primary = hand(root, "RightHandLocator");
        GeoBone extra = hand(root, "RightHandLocator2");
        model.bindLocators(PlayerLocator.get());
        var texture = new ResourceLocation("ysmu", "test/sleeve.png");
        var type = YsmRenderType.translucent(texture);
        var context = RenderContext.inventoryPass().withImmutable(true);
        RenderStateModifier<ResourceLocation, GeoRenderData> check = (expected, data) -> {
            require(expected.equals(data.texture) && data.ctx == context && data.renderLayersFirst,
                "pass metadata");
            require(data.modelState.hasTranslucentVertices(), "translucent pass");
        };
        GeoRenderData held;
        try (var body = new RenderModelEvent(null, model, type, .25f, 2, 3, -1, true, context)) {
            held = body.renderData();
            check.apply(texture, held);
            checkActive(held, primary, extra, true, true);
            body.bones().get(primary.name).setHidden(true, false);
            checkActive(held, primary, extra, false, true);
            try (var layer = new RenderLayerEvent(null, model, 0, 0, .25f, 0, 0, 0, 2, 3, type, true, context)) {
                check.apply(texture, layer.renderData());
                layer.bones().get(root.name).setHidden(false, true);
                checkActive(layer.renderData(), primary, extra, false, false);
                layer.bones().get(root.name).setHidden(true, false);
                checkActive(layer.renderData(), primary, extra, false, true);
                float[] pose = layer.bones().get(root.name).snapshot();
                pose[6] = 0;
                layer.bones().get(root.name).apply(pose);
                checkActive(layer.renderData(), primary, extra, false, false);
                pose[6] = Float.NaN;
                layer.bones().get(root.name).apply(pose);
                checkActive(layer.renderData(), primary, extra, false, false);
            }
            checkActive(held, primary, extra, false, true);
        }
        require(!held.modelState.isValid(), "body closed");
        try (var legacy = new RenderModelEvent(null, model, YsmRenderType.cutoutNoCull(texture), .5f, 1, 1)) {
            var data = legacy.renderData();
            require(!data.modelState.hasTranslucentVertices() && !data.renderLayersFirst
                && data.ctx == RenderContext.NONE && texture.equals(data.texture), "legacy cutout draw");
            checkActive(data, primary, extra, true, true);
        }
    }

    private static GeoBone hand(GeoBone root, String name) {
        GeoBone bone = new GeoBone();
        bone.name = name;
        bone.parent = root;
        root.childBones.add(bone);
        return bone;
    }

    private static void checkActive(GeoRenderData data, GeoBone primary, GeoBone extra, boolean first,
        boolean second) {
        require(RiderPose.isActiveLocator(primary) == first && RiderPose.isActiveLocator(extra) == second,
            "layer activity");
        require(data.modelState.locatorGroupSize(PlayerLocator.get().rightHand) == (first ? 1 : 0) + (second ? 1 : 0),
            "event activity");
    }

    private static void require(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
