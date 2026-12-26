package com.fox.ysmu.client;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.store.DefaultAnimationStores;
import com.fox.ysmu.client.model.locator.FirstPersonLocator;
import com.fox.ysmu.client.model.locator.PlayerLocator;
import com.fox.ysmu.client.model.locator.ProjectileLocator;
import com.fox.ysmu.client.model.locator.VehicleLocator;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.file.AnimationFile;

/** Reopen the encrypted v32 payload and exercise publication, substituting only the GL upload. */
public final class SidecarReplacementFixture {

    private SidecarReplacementFixture() {}

    public static List<ResourceLocation> reopen(ResourceLocation model) throws Exception {
        ClientModelManager.markClientThread();
        PlayerLocator.init(ignored -> {});
        FirstPersonLocator.init(ignored -> {});
        ProjectileLocator.init(ignored -> {});
        VehicleLocator.init(ignored -> {});
        var uploads = new ArrayList<ResourceLocation>();
        var worker = Executors.newSingleThreadExecutor();
        try (var binding = new ModelTargetRetention.Binding()) {
            binding.bind(model);
            ClientModelManager.installModelLoaderForTest(worker);
            ClientModelManager.installTextureUploadProbeForTest((base, name) -> {
                uploads.add(ModelIdUtil.getSubModelId(base, name));
                return true;
            });
            if (ClientModelManager.ensureGeometry(model)) throw new AssertionError("Expected a v32 cache reload");
            worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
            var data = ClientModelManager.catalogContentForTest(model);
            if (data == null) throw new AssertionError("Could not reopen the v32 sidecar's payload");
            // ModelRenderTargetLoader.java:499-502. Only the projectile has an available default domain.
            var domains = data.getReplacementDomains();
            if (!domains.containsKey("projectile_arrow") || !domains.containsKey("vehicle_boat"))
                throw new AssertionError("Missing replacement domains in the reopened model");
            DefaultAnimationStores.instance().publishReplacement(
                domains.get("projectile_arrow"), new AnimationFile(), List.of());
            if (ClientModelManager.ensureGeometry(model)) throw new AssertionError("Expected a new geometry build");
            worker.submit(() -> {}).get(30, TimeUnit.SECONDS);
            ClientModelManager.tick();
            if (!ClientModelManager.isModelReady(model)) throw new AssertionError("Reopened model was not ready");
            return uploads;
        } finally {
            ClientModelManager.installTextureUploadProbeForTest(null);
            ClientModelManager.installModelLoaderForTest(null);
            worker.shutdownNow();
        }
    }
}
