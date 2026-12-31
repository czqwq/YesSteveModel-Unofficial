package com.fox.ysmu.client.renderer;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.render.AppliedModelRegistry.Applied;
import com.fox.ysmu.client.renderer.EntityModelRenderApi.InstallationRelation;

import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.RenderContextType;

public final class ModelQueryCheck {

    private ModelQueryCheck() {}

    public static void run() {
        var model = new ResourceLocation("check", "a/main");
        var other = new ResourceLocation("check", "b/main");
        var texture = new ResourceLocation("check", "skin");
        var fallback = new ResourceLocation("check", "default/main");
        var applied = new Applied(model, texture);
        check(EntityModelRenderApi.relation(null, model, texture, fallback) == InstallationRelation.UNBOUND);
        check(EntityModelRenderApi.relation(applied, model, texture, fallback) == InstallationRelation.MATCHING);
        check(EntityModelRenderApi.relation(applied, other, texture, fallback) == InstallationRelation.RETAINED);
        check(EntityModelRenderApi.relation(applied, model, other, fallback) == InstallationRelation.RETAINED);
        check(EntityModelRenderApi.relation(new Applied(fallback, texture), model, texture, fallback)
            == InstallationRelation.DEFAULT_SUBSTITUTE);
        check(RenderContext.NONE.isWorldBody() && RenderContext.levelImmutable().immutable());
        check(RenderContext.SHADOW.observesWorldPhysics() && !RenderContext.SHADOW.isWorldBody());
        check(RenderContext.inventoryPass().guiEvaluation() && !RenderContext.paperDollPass().observesWorldPhysics());
        var offScreen = new RenderContext(false, false, false, false, false, true, false).withImmutable(true);
        check(offScreen.offScreen() && !offScreen.isWorldBody() && offScreen.observesWorldPhysics());
        check(offScreen.nativeType() == RenderContextType.LEVEL && !RenderContext.firstPersonPass().isWorldBody());
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Model query or render context mismatch");
    }
}
