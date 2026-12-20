package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ModelTargetRetention.Binding;
import com.fox.ysmu.client.asset.ReleaseMode;
import com.fox.ysmu.client.asset.provider.GeoModelProvider;
import com.fox.ysmu.client.model.locator.FirstPersonLocator;
import com.fox.ysmu.client.model.locator.PlayerLocator;
import com.fox.ysmu.client.model.locator.ProjectileLocator;
import com.fox.ysmu.client.model.locator.VehicleLocator;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** Standalone checks for the 1.7 target lease and the actual applied-model registry. */
public final class ModelRetentionCheck {

    private static final ResourceLocation A = new ResourceLocation("ysmu", "a");
    private static final ResourceLocation B = new ResourceLocation("ysmu", "b");
    private static final ResourceLocation C = new ResourceLocation("ysmu", "c");

    public static void main(String[] args) {
        try {
            // Mirror ClientProxy's four locator registries before publishing the real target.
            PlayerLocator.init(ignored -> {});
            FirstPersonLocator.init(ignored -> {});
            ProjectileLocator.init(ignored -> {});
            VehicleLocator.init(ignored -> {});
            sharedAndPendingDemand();
            oldestUnusedFirst();
            supersededTargets();
            activeAndApplied();
            catalogRoundTrip();
            System.out.println("MODEL_RETENTION_RESULT pass=1 fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void sharedAndPendingDemand() {
        var targets = new ModelTargetRetention();
        var released = new ArrayList<ResourceLocation>();
        var body = new Binding(targets);
        var preview = new Binding(targets);
        body.bindMain(ModelIdUtil.getMainId(A));
        body.bind(A);
        preview.bind(A);
        targets.publish(A);
        body.close();
        body.close();
        targets.evictUnused(0, id -> true, released::add);
        check(released.isEmpty() && targets.inUse(A), "a second consumer must protect the target");
        preview.close();
        targets.evictUnused(0, id -> false, released::add);
        check(released.isEmpty(), "unfinished animations can still own the target");
        targets.evictUnused(0, id -> true, released::add);
        check(released.equals(List.of(A)), "zero keeps no unused target");
        body.bind(A);
        body.close();
        targets.publish(A);
        targets.evictUnused(0, id -> true, released::add);
        check(released.equals(List.of(A, A)), "publication after the last close is unused");
        body.bind(B);
        body.close();
        targets.evictUnused(0, id -> true, released::add);
        check(released.size() == 2, "a never-published request has nothing to evict");
        targets.publish(B);
        targets.publish(C);
        targets.evictUnused(1, id -> !id.equals(B), released::add);
        check(released.size() == 2, "unfinished animation installation is outside the ready count");
        targets.evictUnused(0, id -> !id.equals(B), released::add);
        check(released.equals(List.of(A, A, C)), "unfinished B must not block ready C from being released");
        targets.evictUnused(0, id -> true, released::add);
        check(released.equals(List.of(A, A, C, B)), "B is released once ready");
    }

    private static void oldestUnusedFirst() {
        var targets = new ModelTargetRetention();
        var released = new ArrayList<ResourceLocation>();
        var lease = new Binding(targets);
        targets.publish(A);
        targets.publish(B);
        lease.bind(A);
        targets.publish(C);
        lease.close();
        check(!targets.inUse(B), "a presence query must not take a lease");
        targets.evictUnused(2, id -> true, released::add);
        check(released.equals(List.of(B)), "reuse moves A to the last-release position");
        targets.evictUnused(0, id -> true, released::add);
        check(released.equals(List.of(B, C, A)), "a live limit reduction drains oldest first");
        try {
            targets.evictUnused(-1, id -> true, released::add);
            throw new AssertionError("a negative count was accepted");
        } catch (IllegalStateException expected) {
            // ModelRenderTargetCache.evictUnused rejects negative limits independently of config validation.
        }
    }

    private static void supersededTargets() {
        var targets = new ModelTargetRetention();
        var released = new ArrayList<ResourceLocation>();
        var old = new Binding(targets);
        var current = new Binding(targets);
        old.bind(A);
        targets.publish(A);
        targets.retire(A);
        targets.publish(A);
        current.bind(A);
        old.close();
        targets.evictUnused(0, id -> true, released::add);
        check(targets.inUse(A) && released.isEmpty(), "late close must leave the replacement alone");
        targets.clear();
        targets.publish(A);
        current.bind(A);
        targets.evictUnused(0, id -> true, released::add);
        check(released.isEmpty(), "same-id binding after reconnect must attach to the new target");
        current.close();
        targets.evictUnused(0, id -> true, released::add);
        check(released.equals(List.of(A)), "only one generation remains");
    }

    private static void activeAndApplied() {
        var targets = ModelTargetRetention.INSTANCE;
        var released = new ArrayList<ResourceLocation>();
        var requested = new Binding();
        var main = ModelIdUtil.getMainId(A);
        var texture = ModelIdUtil.getSubModelId(A, "first.png");
        targets.publish(A);
        requested.bind(A);
        AppliedModelRegistry.install(15, main, texture);
        AppliedModelRegistry.install(15, main, texture);
        AppliedModelRegistry.install(15, main, ModelIdUtil.getSubModelId(A, "second.png"));
        requested.bind(B);
        targets.evictUnused(0, id -> true, released::add);
        check(released.isEmpty(), "pending B must not evict the applied A");
        targets.publish(B);
        AppliedModelRegistry.install(15, ModelIdUtil.getMainId(B), ModelIdUtil.getSubModelId(B, "first.png"));
        targets.evictUnused(0, id -> true, released::add);
        check(released.equals(List.of(A)), "installing B releases A even after a skin change");
        requested.close();
        AppliedModelRegistry.retainAll(Long.MAX_VALUE, id -> false, 0);
        targets.evictUnused(0, id -> true, released::add);
        check(released.equals(List.of(A, B)), "entity cleanup must release its applied target");
        targets.clear();
    }

    /** Real model construction, publication and removal. Only GL texture uploads are replaced by a probe. */
    private static void catalogRoundTrip() throws Exception {
        var id = new ResourceLocation("ysmu", "retention_check");
        ModelData source = model(id.getResourcePath(), png());
        var main = ModelIdUtil.getMainId(id);
        var arm = ModelIdUtil.getArmId(id);
        var vehicle = ModelIdUtil.getSubModelId(id, "vehicle_cart");
        var projectile = ModelIdUtil.getSubModelId(id, "projectile_arrow");
        var worker = Executors.newSingleThreadExecutor();
        int previous = Config.MODEL_RETENTION_COUNT;
        var uploads = new AtomicInteger();
        try (Binding consumer = new Binding()) {
            Config.MODEL_RETENTION_COUNT = 0;
            ClientModelManager.installModelLoaderForTest(worker);
            ClientModelManager.installTextureUploadProbeForTest((modelId, texture) -> {
                uploads.incrementAndGet();
                return true;
            });
            ClientModelManager.registerAll(source, "o:retention_check", false);
            var models = GeckoLibCache.getInstance().getGeoModels();
            var provider = new GeoModelProvider();
            for (int attempt = 1; attempt <= 2; attempt++) {
                consumer.bind(id);
                check(!ClientModelManager.ensureGeometry(id), "demand must submit a fresh build");
                worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
                ClientModelManager.tick();
                check(ClientModelManager.isModelReady(main), "the active target must be drawable");
                check(uploads.get() == attempt, "one upload per publication");
                for (var part : List.of(main, arm, vehicle, projectile)) {
                    check(models.containsKey(part), "the whole target must be installed: " + part);
                }
                var first = models.get(main);
                provider.release(main, new GeoModel(), ReleaseMode.DROP_HEAP);
                check(models.get(main) == first, "an old publication cannot remove the current geometry");
                consumer.close();
                ClientModelManager.tick();
                check(!ClientModelManager.isModelPublished(id) && !ClientModelManager.isModelPublished(main)
                    && !ClientModelManager.isModelPublished(arm), "all readiness aliases must be cleared");
                for (var part : List.of(main, arm, vehicle, projectile)) {
                    check(!models.containsKey(part), "the whole target must be evicted: " + part);
                }
                check(ClientModelManager.isModelAvailable(id) && ClientModelManager.hasModelContent(id)
                    && ClientModelManager.catalogContentForTest(id) == source, "eviction must keep the reload source");
            }
        } finally {
            Config.MODEL_RETENTION_COUNT = previous;
            ClientModelManager.installTextureUploadProbeForTest(null);
            ClientModelManager.installModelLoaderForTest(null);
            worker.shutdownNow();
        }
    }

    private static ModelData model(String id, byte[] png) {
        String geometry = "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":"
            + "{\"identifier\":\"geometry.catalog\",\"texture_width\":16,\"texture_height\":16},"
            + "\"bones\":[{\"name\":\"body\",\"pivot\":[0,0,0],\"cubes\":[{\"origin\":[-4,0,-2],"
            + "\"size\":[8,12,4],\"uv\":[0,0]}]}]}]}";
        Map<String, byte[]> geo = new LinkedHashMap<>();
        geo.put("main", geometry.getBytes(StandardCharsets.UTF_8));
        geo.put("arm", geometry.getBytes(StandardCharsets.UTF_8));
        geo.put("vehicle_cart", geometry.getBytes(StandardCharsets.UTF_8));
        geo.put("projectile_arrow", geometry.getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> textures = new LinkedHashMap<>();
        textures.put("skin.png", png);
        return new ModelData(id, Type.FOLDER, geo, textures, Collections.emptyMap());
    }

    private static byte[] png() throws Exception {
        BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        }
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
