package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ModelTargetRetention.Binding;
import com.fox.ysmu.client.animation.AnimationDomain;
import com.fox.ysmu.client.asset.AssetManager;
import com.fox.ysmu.client.asset.ReleaseMode;
import com.fox.ysmu.client.asset.provider.GeoModelProvider;
import com.fox.ysmu.client.model.AnimationPayload;
import com.fox.ysmu.client.model.locator.FirstPersonLocator;
import com.fox.ysmu.client.model.locator.PlayerLocator;
import com.fox.ysmu.client.model.locator.ProjectileLocator;
import com.fox.ysmu.client.model.locator.VehicleLocator;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.client.render.ModelFailureNotifier;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.storage.RemoteUsageCheck;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ThreadTools;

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
            modelIdPaths();
            catalogRoundTrip();
            reopenedReplacementTextures();
            idleReplacementGeometry();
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

    private static void modelIdPaths() {
        check(!ClientModelManager.isModelReady(null) && !ClientModelManager.isDefaultModelId(null)
            && !AnimationDomain.isFirstPersonId(null), "missing model handle");
        for (String domain : List.of("ysmu", "other")) {
            for (String path : List.of("default", "default/main", "default/arm", "default/", "default/skin.png",
                "default/nested/main", "default_extra/arm", "main", "arm", "pack/main/main", "pack/arm/arm",
                "pack/forearm", "pack/arm/", "pack/custom", "pack//main", "pack/ARM")) {
                var id = new ResourceLocation(domain, path);
                var parent = ModelIdUtil.getParentModelId(id);
                var main = ModelIdUtil.getMainId(parent);
                var actual = ModelIdUtil.getMainIdFromSubId(id);
                check(actual.equals(main), "parent's main key for " + id);
                if (id.equals(main)) check(actual == id, "reuse the existing main handle for " + id);
                check(ClientModelManager.isDefaultModelId(id) == new ResourceLocation("ysmu", "default").equals(parent),
                    "only one sub-model segment may be stripped for " + id);
                boolean arm = "arm".equals(ModelIdUtil.getSubNameFromId(id));
                check(AnimationDomain.isFirstPersonId(id) == arm, "exact arm segment for " + id);
                check(AnimationDomain.controllerSetId(id).equals(arm ? main : id), "controller owner for " + id);
            }
        }
    }

    private static void pendingAliases(ResourceLocation id, ResourceLocation main, ResourceLocation arm) {
        var pending = new ModelData(id.getResourcePath(), Type.FOLDER, Map.of(), Map.of(),
            Map.of("main", "{}".getBytes(StandardCharsets.UTF_8)));
        check(ClientModelManager.isModelReady(id) && ClientModelManager.isModelReady(arm), "ready model aliases");
        ClientModelManager.deferAnimations(id, pending);
        try {
            check(!ClientModelManager.isModelReady(id) && !ClientModelManager.isModelReady(main)
                && !ClientModelManager.isModelReady(arm), "all aliases wait for the pending main install");
            // A model named pack/main owns pack/main/main, even if pack also exists.
            check(ClientModelManager.MODELS.putIfAbsent(main, List.of()) == null, "unclaimed alias for this fixture");
            try {
                check(ClientModelManager.isModelReady(main), "exact model name precedes the parent's pending key");
                ClientModelManager.takePendingAnimations(main);
                ClientModelManager.deferAnimations(main, pending);
                check(!ClientModelManager.isModelReady(main) && ClientModelManager.isModelReady(arm),
                    "a nested model's pending key does not block the parent's arm");
            } finally {
                ClientModelManager.MODELS.remove(main);
                ClientModelManager.takePendingAnimations(ModelIdUtil.getMainId(main));
            }
        } finally {
            ClientModelManager.takePendingAnimations(main);
        }
        check(ClientModelManager.isModelReady(main), "the alias is ready after installation");
    }

    /** Real model construction, publication and removal. Only GL texture uploads are replaced by a probe. */
    private static void catalogRoundTrip() throws Exception {
        var id = new ResourceLocation("ysmu", "retention_check");
        var base = model(id.getResourcePath(), png());
        var declarations = new WheelDeclarations.Values();
        declarations.replacementDomains = Map.of("projectile_arrow",
            DefaultAnimationProfile.replacementDomain("projectile", List.of("arrow")));
        var source = new ModelData(id.getResourcePath(), Type.FOLDER, base.getModel(), base.getTexture(),
            Map.of(), Map.of(), WheelDeclarations.snapshot(declarations));
        ModelFailureNotifier.clear();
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
                ClientModelManager.ensureAnimationsImmediately(main);
                check(ClientModelManager.isModelReady(main), "the active target must be drawable");
                if (attempt == 1) pendingAliases(id, main, arm);
                var projectiles = ClientModelManager.PROJECTILE_MODEL_IDS.get(id);
                check(ModelFailureNotifier.pendingCount() == 0, "preview never reports an unused projectile");
                check(!ClientModelManager.prepareReplacement(id, projectile, projectiles, "arrow")
                    && ModelFailureNotifier.pendingCount() == 1, "active missing projectile yields to vanilla");
                ModelFailureNotifier.clear();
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

    // A catalog can remember the MXC names while the reopenable v32 file has one unnamed
    // texture per replacement. Exercise the reload worker and publication, replacing only I/O and GL.
    private static void reopenedReplacementTextures() throws Exception {
        String path = "retention_reopened";
        var id = new ResourceLocation("ysmu", path);
        var image = png();
        var geometry = new LinkedHashMap<>(model(path, image).getModel());
        geometry.put("projectile_withdrawn", geometry.get("projectile_arrow"));
        var catalog = new ModelData(path, Type.FOLDER, geometry,
            Map.of("skin.png", image, "projectile_arrow_red.png", image, "projectile_arrow_blue.png", image,
                "vehicle_cart_oak.png", image), Map.of());
        String arrow = "projectile_arrow_base_texture_0.png";
        String cart = "vehicle_cart_base_texture_0.png";
        var reopened = new ModelData(path, Type.FOLDER, geometry,
            Map.of("skin.png", image, arrow, image, cart, image), Map.of());
        var uploads = new ArrayList<ResourceLocation>();
        var worker = Executors.newSingleThreadExecutor();
        int previous = Config.MODEL_RETENTION_COUNT;
        try (Binding consumer = new Binding()) {
            Config.MODEL_RETENTION_COUNT = 0;
            ClientModelManager.installModelLoaderForTest(worker);
            ClientModelManager.installCatalogReloadHooksForTest(key -> reopened, worker);
            ClientModelManager.installTextureUploadProbeForTest((base, name) -> {
                uploads.add(ModelIdUtil.getSubModelId(base, name));
                return true;
            });
            ClientModelManager.registerAll(catalog, "o:feed:aa", false, true);
            ClientModelManager.rememberOpenYsmModelCache(id, "0/retention_reopened");
            ClientModelManager.markCatalogContentReloadable(id);
            consumer.bind(id);
            check(!ClientModelManager.ensureGeometry(id), "load the reopenable replacement source");
            worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
            check(ClientModelManager.catalogContentForTest(id) == reopened
                && ClientModelManager.PROJECTILE_TEXTURE_IDS.get(id).size() == 2 && uploads.isEmpty(),
                "the reload worker must leave the published texture index alone");
            check(!ClientModelManager.ensureGeometry(id), "build the reopened target");
            worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
            // Simulate a withdrawn declaration while the catalog member is still pending.
            check(ClientModelManager.PROJECTILE_MODEL_IDS.get(id).remove("withdrawn"), "withdraw a pending match");
            ClientModelManager.tick();
            var arrowId = ModelIdUtil.getSubModelId(id, arrow);
            var cartId = ModelIdUtil.getSubModelId(id, cart);
            check(ClientModelManager.isModelReady(id) && uploads.containsAll(List.of(arrowId, cartId)),
                "the reopened target published both replacement textures");
            check(List.of(arrowId).equals(ClientModelManager.PROJECTILE_TEXTURE_IDS.get(id))
                && List.of(cartId).equals(ClientModelManager.VEHICLE_TEXTURE_IDS.get(id)),
                "replacement renderers must bind the uploaded names, discarding the MXC names");
            check(List.of("arrow").equals(ClientModelManager.PROJECTILE_MODEL_IDS.get(id))
                && List.of("cart").equals(ClientModelManager.VEHICLE_MODEL_IDS.get(id)),
                "publishing textures must not reinstate a withdrawn replacement");
            check(List.of(ModelIdUtil.getSubModelId(id, "skin.png")).equals(ClientModelManager.MODELS.get(id)),
                "replacement textures do not enter the player skin list");
            consumer.close();
            ClientModelManager.tick();
            check(!ClientModelManager.isModelPublished(id), "the reopened group is still evictable");
        } finally {
            Config.MODEL_RETENTION_COUNT = previous;
            ClientModelManager.installCatalogReloadHooksForTest(null, null);
            ClientModelManager.installTextureUploadProbeForTest(null);
            ClientModelManager.installModelLoaderForTest(null);
            worker.shutdownNow();
        }
    }

    private static void idleReplacementGeometry() throws Exception {
        String path = "retention_idle";
        var id = new ResourceLocation("ysmu", path);
        var main = ModelIdUtil.getMainId(id);
        var image = png();
        var geometry = new LinkedHashMap<>(model(path, image).getModel());
        var textures = new LinkedHashMap<String, byte[]>();
        textures.put("skin.png", image);
        var parts = Map.of("projectile_arrow", "arrow", "vehicle_cart", "cart");
        for (String part : parts.keySet()) {
            String json = new String(geometry.get(part), StandardCharsets.UTF_8)
                .replace("\"texture_width\":16", "\"texture_width\":16,\"ysm_default_texture\":\"red.png\"");
            geometry.put(part, json.getBytes(StandardCharsets.UTF_8));
            textures.put(part + "_blue.png", image);
            textures.put(part + "_red.png", image);
        }
        var source = new ModelData(path, Type.FOLDER, geometry, textures, Map.of());
        var worker = Executors.newSingleThreadExecutor();
        int previous = Config.MODEL_RETENTION_COUNT;
        boolean idle = Config.ENABLE_IDLE_ASSET_EVICTION;
        var blocked = new CountDownLatch(1);
        try (Binding consumer = new Binding()) {
            Config.MODEL_RETENTION_COUNT = 0;
            Config.ENABLE_IDLE_ASSET_EVICTION = true;
            ClientModelManager.installModelLoaderForTest(worker);
            ClientModelManager.installTextureUploadProbeForTest((base, name) -> true);
            ClientModelManager.registerAll(source, "o:feed:bb", false, true);
            ClientModelManager.rememberOpenYsmModelCache(id, "0/retention_idle");
            consumer.bind(id);
            check(!ClientModelManager.ensureGeometry(id), "load idle replacement fixture");
            worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
            ClientModelManager.tick();
            var models = GeckoLibCache.getInstance().getGeoModels();
            var owner = models.get(main);
            var provider = new GeoModelProvider();
            // Hold the real queue until each request is cancelled. Exercise the provider's two phases
            // on the fixture worker and this thread without dispatching callbacks to a Minecraft client.
            var pool = (ThreadPoolExecutor) ThreadTools.THREAD_POOL;
            for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
                pool.submit(() -> blocked.await(30, TimeUnit.SECONDS));
            }
            for (var entry : parts.entrySet()) {
                var part = ModelIdUtil.getSubModelId(id, entry.getKey());
                String match = entry.getValue();
                var declared = (match.equals("arrow") ? ClientModelManager.PROJECTILE_MODEL_IDS
                    : ClientModelManager.VEHICLE_MODEL_IDS).get(id);
                var original = models.get(part);
                check(original != null && ClientModelManager.prepareReplacement(id, part, declared, match),
                    "the published replacement is ready");
                AssetManager.release(part);
                int retained = AssetManager.geoSize();
                check(!models.containsKey(part) && owner != null && models.get(main) == owner,
                    "only the replacement was evicted");
                Config.ENABLE_IDLE_ASSET_EVICTION = false;
                check(ClientModelManager.prepareReplacement(id, part, declared, match)
                    && AssetManager.geoSize() == retained, "disabled eviction does not schedule any reload");
                Config.ENABLE_IDLE_ASSET_EVICTION = true;
                ClientModelAccess.update(List.of(path), List.of(), true);
                check(!ClientModelManager.prepareReplacement(id, part, declared, match)
                    && provider.load(part) == null && AssetManager.geoSize() == retained, "access was revoked");
                ClientModelAccess.clear();
                check(!ClientModelManager.prepareReplacement(id, part, List.of(), match)
                    && AssetManager.geoSize() == retained, "a withdrawn match stays withdrawn");
                var pending = new ModelData(path, Type.FOLDER, Map.of(), Map.of(),
                    Map.of("main", "{}".getBytes(StandardCharsets.UTF_8)));
                AssetManager.registerAnim(main, AnimationPayload.of(pending));
                check(!ClientModelManager.prepareReplacement(id, part, declared, match)
                    && AssetManager.geoSize() == retained, "wait for managed animation stores");
                AssetManager.releaseCatalogAnimations(main);
                check(!ClientModelManager.prepareReplacement(id, part, declared, match)
                    && !ClientModelManager.prepareReplacement(id, part, declared, match)
                    && AssetManager.geoSize() == retained + 1, "one request for the missing part");
                AssetManager.releaseCatalogGeometry(part);
                var restored = worker.submit(() -> provider.load(part)).get(30, TimeUnit.SECONDS);
                check(restored != null && restored != original
                    && "red.png".equals(restored.properties.getDefaultTexture()),
                    "rebake the current projection with its own non-first texture");
                provider.apply(part, restored);
                AssetManager.registerGeo(part, restored);
                check(ClientModelManager.prepareReplacement(id, part, declared, match)
                    && models.get(part) == restored && models.get(main) == owner, "replacement alone recovered");
            }
            consumer.close();
            ClientModelManager.tick();
            check(!ClientModelManager.isModelPublished(id) && !models.containsKey(main),
                "count-based retirement still owns the whole target");
            for (String part : parts.keySet()) {
                var retired = ModelIdUtil.getSubModelId(id, part);
                check(!models.containsKey(retired) && provider.load(retired) == null, "never revive a retired group");
            }
        } finally {
            AssetManager.clearAll();
            blocked.countDown();
            ClientModelAccess.clear();
            Config.MODEL_RETENTION_COUNT = previous;
            Config.ENABLE_IDLE_ASSET_EVICTION = idle;
            ClientModelManager.installTextureUploadProbeForTest(null);
            ClientModelManager.installModelLoaderForTest(null);
            worker.shutdownNow();
        }
    }

    /** ClientModelBootstrapTest.java:473-485,628-643. Ready probes and unused requests are not deliveries. */
    public static void checkRemoteDelivery(NativeCacheIndex probe) throws Exception {
        PlayerLocator.init(ignored -> {});
        FirstPersonLocator.init(ignored -> {});
        ProjectileLocator.init(ignored -> {});
        VehicleLocator.init(ignored -> {});
        var id = new ResourceLocation("ysmu", "delivery_check");
        var main = ModelIdUtil.getMainId(id);
        var payload = model(id.getResourcePath(), png());
        var legacy = "l:" + "E".repeat(32);
        String remote = "o:dea:db33f";
        var worker = Executors.newSingleThreadExecutor();
        int previous = Config.MODEL_RETENTION_COUNT;
        try (Binding consumer = new Binding()) {
            Config.MODEL_RETENTION_COUNT = 0;
            ClientModelManager.installModelLoaderForTest(worker);
            ClientModelManager.installTextureUploadProbeForTest((modelId, texture) -> true);
            ClientModelManager.registerAll(payload, legacy, false, false);
            check(ClientModelManager.remoteContainer(id) == null, "local files do not own remote usage");
            ClientModelManager.registerAll(payload, legacy, false, true);
            check(legacy.equals(ClientModelManager.remoteContainer(id)), "verified legacy registration");
            ClientModelManager.registerAll(payload, "op:dea:db33f", false, true);
            check(ClientModelManager.remoteContainer(id) == null, "unverified catalog row has no usage key");
            ClientModelManager.registerAll(payload, remote, false, true);
            check(remote.equals(ClientModelManager.remoteContainer(id)), "verified OpenYSM registration");
            try {
                var restricted = List.of(id.getResourcePath());
                ClientModelAccess.update(restricted, List.of(), true);
                check(ClientModelManager.remoteContainer(id) == null, "strict revocation hides the usage key");
                ClientModelAccess.update(restricted, restricted, true);
                check(remote.equals(ClientModelManager.remoteContainer(id)), "grant restores the verified usage key");
            } finally {
                ClientModelAccess.clear();
            }
            consumer.bind(id);
            consumer.recordDelivery(main);
            check(!ClientModelManager.ensureGeometry(id), "load delivery target");
            worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
            ClientModelManager.tick();
            check(ClientModelManager.isModelReady(main), "delivery target ready");
            consumer.recordDelivery(A);
            RemoteUsageCheck.awaitBatch(probe);
            check(probe.readUsage(legacy) < 0 && probe.readUsage(remote) < 0,
                "registration, pending, probe and fallback keep the previous usage");
            consumer.recordDelivery(main);
            RemoteUsageCheck.awaitBatch(probe);
            long first = probe.readUsage(remote);
            check(first > 0, "successful installation records the verified identity");
            // Advance past the integer UTC second before testing that a steady-state draw is a no-op.
            long wait = (first + 1) * 1000L - System.currentTimeMillis();
            if (wait > 0 && wait <= 1000) Thread.sleep(wait + 5);
            consumer.bindMain(main);
            consumer.recordDelivery(main);
            consumer.close();
            consumer.recordDelivery(main);
            RemoteUsageCheck.awaitBatch(probe);
            check(probe.readUsage(remote) == first, "one delivery per receiving lease");
            ClientModelManager.tick();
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
