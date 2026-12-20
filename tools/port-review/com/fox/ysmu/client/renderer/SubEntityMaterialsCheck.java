package com.fox.ysmu.client.renderer;

import java.util.List;

import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;

import software.bernie.geckolib3.geo.IGeoRenderer;
import software.bernie.geckolib3.geo.raw.pojo.ModelProperties;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.model.provider.GeoModelProvider;

public final class SubEntityMaterialsCheck {

    private SubEntityMaterialsCheck() {}

    public static int run() {
        var renderer = new IGeoRenderer<Entity>() {
            @Override
            public GeoModelProvider getGeoModelProvider() {
                throw new AssertionError("borrowed player model");
            }

            @Override
            public ResourceLocation getTextureLocation(Entity entity) {
                throw new AssertionError("borrowed player texture");
            }

            @Override
            public boolean hasTranslucentVertices(Entity entity) {
                throw new AssertionError("borrowed player material");
            }
        };
        var model = new GeoModel();
        model.properties = new ModelProperties();
        var arrow = new ResourceLocation("ysmu", "probe/projectile_arrow");
        var boat = new ResourceLocation("ysmu", "probe/vehicle_boat");
        var sibling = new ResourceLocation("ysmu", "probe/projectile_arrow_fire_alt.png");
        var first = new ResourceLocation("ysmu", "probe/projectile_arrow_default.png");
        var target = new ResourceLocation("ysmu", "probe/projectile_arrow_alt.png");
        var textures = List.of(first, sibling, target);
        model.properties.setDefaultTexture("alt.png");
        if (!target.equals(SubEntityMaterials.texture(arrow, model, textures))) throw new AssertionError("target texture");
        if (SubEntityMaterials.texture(boat, model, textures) != null) throw new AssertionError("wrong target");
        model.properties.setDefaultTexture("absent.png");
        if (!first.equals(SubEntityMaterials.texture(arrow, model, textures))) throw new AssertionError("first texture");
        boolean added = ClientModelManager.TRANSLUCENT_TEXTURES.add(target);
        try {
            var blend = SubEntityMaterials.renderType(renderer, target);
            if (!blend.isBlend() || blend.isAlphaTest() || !target.equals(blend.getTexture())) {
                throw new AssertionError("translucent target");
            }
            var cutout = SubEntityMaterials.renderType(renderer, first);
            if (cutout.isBlend() || !cutout.isAlphaTest() || cutout.isCull() || !first.equals(cutout.getTexture())) {
                throw new AssertionError("cutout target");
            }
        } finally {
            if (added) ClientModelManager.TRANSLUCENT_TEXTURES.remove(target);
        }
        return 5;
    }
}
