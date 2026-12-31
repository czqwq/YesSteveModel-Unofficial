package com.fox.ysmu.client.renderer;

import java.util.List;
import java.util.Map;

import net.minecraft.util.ResourceLocation;

import org.joml.Matrix4f;
import org.joml.Quaternionf;

import com.fox.ysmu.api.rendering.event.RenderModelEvent;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime;
import com.fox.ysmu.client.animation.molang.MolangFrameContext;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.expression.host.ProviderLifecycleCheck;

import com.fox.ysmu.client.render.AppliedModelRegistry.Applied;
import com.fox.ysmu.client.renderer.EntityModelRenderApi.InstallationRelation;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.geo.PhysicsRenderRoot;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.model.provider.data.EntityModelData;
import software.bernie.geckolib3.resource.GeckoLibCache;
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

    public static void eventAndReplacement() {
        var input = new EntityModelData();
        var event = new AnimationEvent<>(null, 0, 0, .25f, false, List.of(input), 9, 1);
        check(event.getEntityTickCount() == 9 && event.getRequestedPartialTick() == 1);
        check(event.getRenderTicks() == 9.25f && event.getPartialTick() == .25f && event.isRenderingInLevelExclusive());
        var matrix = new Matrix4f().translation(1, 2, 3);
        var rotation = new Quaternionf();
        var root = new PhysicsRenderRoot(3, 4, 0, 0, 0, 0, 0, 0, 0, 1, matrix, rotation);
        matrix.identity();
        rotation.rotateX(1);
        root.riderPose().identity();
        check(root.riderPose().m30() == 1 && root.localRotation().x() == 0);
        check(root.distanceSquared(PhysicsRenderRoot.inventory(180)) == 25);
        var sample = new Object();
        event.setPhysicsSample(sample, root);
        var model = new GeoModel();
        var bone = new GeoBone();
        bone.name = "probe";
        model.topLevelBones.add(bone);
        for (var ctx : List.of(RenderContext.NONE, RenderContext.SHADOW, RenderContext.paperDollPass())) {
            event.setRenderContext(ctx);
            var body = new RenderModelEvent(null, model, null, .25f, 1, 1, -1, false, ctx, event);
            var data = body.renderData();
            check(data.animationData == input && data.physicsSample == sample);
            check(data.physicsRoot == (ctx.paperDoll() ? null : root) && data.modelState.isValid());
            body.close();
            check(!data.modelState.isValid());
        }
        var clip = new Animation();
        try (var fallback = AnimationStore.eager(Map.of("probe", clip));
            var local = AnimationStore.lazy(List.of(), null, fallback)) {
            var view = local.view();
            check(view.containsKey("probe") && view.resolve("probe").fallback() && view.get("probe") == clip);
            check(view.resolve("absent").animation() == null && view.resolve("absent").cacheable());
        }
        var subject = ProviderLifecycleCheck.subject();
        var geoId = new ResourceLocation("check", "api/vehicle_probe");
        var cache = GeckoLibCache.getInstance().getGeoModels();
        cache.put(geoId, model);
        MolangFrameContext.begin(subject, new ResourceLocation("check", "api/main"), RenderContext.NONE);
        try (var store = AnimationStore.eager(Map.of())) {
            try (var frame = ProjectileControllerRuntime.begin(subject.getEntityId(), geoId, store, 0)) {
                frame.applyPose(model);
            }
            var pose = ProjectileControllerRuntime.previousModelState(subject);
            check(pose != null && pose.isValid() && pose.getBoneCount() == 1);
            MolangFrameContext.swapRenderContext(RenderContext.SHADOW);
            try (var frame = ProjectileControllerRuntime.begin(subject.getEntityId(), geoId, store, 1)) {
                frame.applyPose(model);
            }
            check(ProjectileControllerRuntime.previousModelState(subject) == pose);
            cache.put(geoId, new GeoModel());
            check(ProjectileControllerRuntime.previousModelState(subject) == null);
            ProjectileControllerRuntime.cleanupEntity(subject.getEntityId());
            check(!pose.isValid());
        } finally {
            ProjectileControllerRuntime.cleanupEntity(subject.getEntityId());
            MolangFrameContext.end();
            cache.remove(geoId);
        }
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Model query or render context mismatch");
    }
}
