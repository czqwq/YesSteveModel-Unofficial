package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.imageio.ImageIO;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager.GuiImageSource;
import com.fox.ysmu.client.ClientModelManager.GuiImageUse;
import com.fox.ysmu.client.model.locator.FirstPersonLocator;
import com.fox.ysmu.client.model.locator.PlayerLocator;
import com.fox.ysmu.client.model.locator.ProjectileLocator;
import com.fox.ysmu.client.model.locator.VehicleLocator;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.mxc.MxcPresentation;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ResourceDiagnostics;
import com.fox.ysmu.util.ResourceDiagnostics.Kind;

import software.bernie.geckolib3.geo.raw.pojo.Converter;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** Drive the real admission, preparation and publication paths in a deterministic order, without GL. */
public final class ModelPreparationLifecycleCheck {

    private static final ManualExecutor WORKER = new ManualExecutor();
    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("MODEL_PREPARATION_LIFECYCLE_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        PlayerLocator.init(ignored -> {});
        FirstPersonLocator.init(ignored -> {});
        ProjectileLocator.init(ignored -> {});
        VehicleLocator.init(ignored -> {});
        ClientModelManager.markClientThread();
        ClientModelManager.installModelLoaderForTest(WORKER);
        try {
            presentationImages();
            remotePresentationImages();
            cancelledCatalogRead();
            demandedCatalogContent();
            discardCompletedGeometry();
            discardPartlyBuiltGeometry();
            discardRejectedTarget();
            replacePublishedGeometry(false);
            replacePublishedGeometry(true);
            replaceQueuedModel();
            interruptedIntrinsicDefault();
            check(WORKER.tasks.isEmpty(), "every queued task drained");
            checkBudgetReturned();
        } finally {
            ClientModelManager.installTextureUploadProbeForTest(null);
            ClientModelManager.installCatalogReloadHooksForTest(null, null);
            ClientModelManager.installModelLoaderForTest(null);
            ClientModelManager.clearBuildQueuesForTest();
        }
    }

    private static void presentationImages() throws Exception {
        ResourceLocation id = new ResourceLocation("ysmu", "presentation_images");
        String back = ClientModelManager.GUI_IMAGE_BACKGROUND;
        String front = ClientModelManager.GUI_IMAGE_FOREGROUND;
        byte[] blue = png(0xff0000ff);
        byte[] red = png(0xffff0000);
        byte[] corrupt = new byte[] { 1, 2, 3 };
        long generation = ClientModelManager.currentGeneration();
        registerImages(id, "first", Map.of(back, blue, front, corrupt));
        check(WORKER.tasks.isEmpty() && Arrays.equals(blue, ClientModelManager.guiImageBytesFor(id, back)),
            "indexing the model preserves the PNG without decoding either selector");
        try (var a = new GuiImageUse(id, back); var b = new GuiImageUse(id, back);
            var foreground = new GuiImageUse(id, front)) {
            check(a.texture() == null && a.texture() == null && b.texture() == null && WORKER.tasks.size() == 1,
                "two visible tiles share one background claim and leave the foreground untouched");
            a.close();
            a.close();
            WORKER.runNext();
            var original = b.texture();
            check(original != null && a.texture() == original && WORKER.tasks.isEmpty(),
                "closing and reopening one tile does not retire another tile's result");
            a.close();
            b.close();
            check(original.equals(b.texture()) && WORKER.tasks.isEmpty(),
                "page reorder reuses the delayed registration without a new decode");
            check(foreground.texture() == null && WORKER.tasks.size() == 1, "bad PNG starts one decode");
            WORKER.runNext();
            for (int i = 0; i < 50; ++i) check(foreground.texture() == null, "failed image stays absent");
            check(WORKER.tasks.isEmpty(), "a broken image is never decoded per frame");

            registerImages(id, "new_front", Map.of(back, blue.clone(), front, red));
            check(original.equals(b.texture()) && foreground.texture() == null && WORKER.tasks.size() == 1,
                "an unchanged PNG retains its registration while changed bytes clear a failed selector");
            WORKER.runNext();
            var repaired = foreground.texture();
            check(repaired != null && !original.equals(repaired), "the repaired foreground has its own texture");
            registerImages(id, "new_back", Map.of(back, red.clone(), front, red.clone()));
            check(ClientModelManager.currentGeneration() == generation && b.texture() == null
                && repaired.equals(foreground.texture()) && WORKER.tasks.size() == 1,
                "same-generation replacement immediately detaches only the changed image");
            WORKER.runNext();
            var changed = b.texture();
            check(changed != null && !changed.equals(original) && !changed.equals(repaired)
                && changed.equals(ClientModelManager.guiImageTextureFor(id, back)),
                "a fresh registration cannot alias the previous holder or the other selector");

            registerImages(id, "cancel", Map.of(back, blue));
            check(b.texture() == null && foreground.texture() == null && WORKER.tasks.size() == 1,
                "missing foreground drops its use while the new background is queued");
            b.close();
            WORKER.runNext();
            check(a.texture() == null && WORKER.tasks.size() == 1,
                "a page closed before decoding cannot publish its cancelled task");
            WORKER.runNext();
            registerImages(id, "remove", Map.of());
            check(a.texture() == null && ClientModelManager.guiImageBytesFor(id, back) == null,
                "removal discards even already prepared pixels before upload");
            registerImages(id, "again", Map.of(back, red));
            check(a.texture() == null && WORKER.tasks.size() == 1, "a newly declared image can prepare again");
            var local = new ResourceLocation("ysmu", "local_decoration");
            ClientModelManager.registerAll(
                new ModelData(local.getResourcePath(), Type.FOLDER, Map.of(), Map.of(), Map.of(), Map.of(front, blue)),
                "l:local_decoration", false, false);
            ClientModelManager.clearConnectionState();
            WORKER.runNext();
            check(a.texture() == null && WORKER.tasks.isEmpty(), "retired connection cannot publish a GUI image");
            check(Arrays.equals(blue, ClientModelManager.guiImageBytesFor(local, front)),
                "disconnect preserves a local catalog image");
        }
    }

    private static void registerImages(ResourceLocation id, String version, Map<String, byte[]> images) {
        var source = new ModelData(id.getResourcePath(), Type.FOLDER, Map.of(), Map.of(), Map.of(), images);
        ClientModelManager.registerAll(source, "o:" + version, false, true);
    }

    private static void remotePresentationImages() throws Exception {
        ResourceLocation id = new ResourceLocation("ysmu", "remote_decorations");
        String back = ClientModelManager.GUI_IMAGE_BACKGROUND;
        String front = ClientModelManager.GUI_IMAGE_FOREGROUND;
        var descriptor = new AtomicReference<Object>();
        var requests = new ArrayDeque<CompletableFuture<RawImage>>();
        var kinds = new ArrayDeque<MxcPresentation.Kind>();
        var source = new GuiImageSource(ignored -> descriptor.get(), (model, kind) -> {
            check(model.equals(id), "remote selector belongs to the displayed model");
            kinds.add(kind);
            var reply = new CompletableFuture<RawImage>();
            requests.add(reply);
            return reply;
        });
        var raw = new RawImage();
        raw.width = raw.height = 1;
        raw.format = -1;
        raw.data = new byte[] { 10, 20, 30, -1 };
        registerImages(id, "remote", Map.of(back, new byte[0]));
        try (var a = new GuiImageUse(id, back, source); var b = new GuiImageUse(id, back, source);
            var foreground = new GuiImageUse(id, front, source)) {
            check(a.texture() == null && requests.isEmpty(), "non-MXC entries cannot start a transfer");
            descriptor.set(new Object());
            check(ClientModelManager.guiImageBytesFor(id, back) == null && requests.isEmpty(),
                "byte lookup and hidden selectors do not fetch remote chunks");
            check(a.texture() == null && b.texture() == null && requests.size() == 1
                && kinds.getLast() == MxcPresentation.Kind.GUI_BACKGROUND && WORKER.tasks.isEmpty(),
                "two visible cards share one remote background request");
            var first = requests.remove();
            a.close();
            check(!first.isDone(), "another tile still owns the request");
            b.close();
            check(first.isCancelled() && !first.complete(raw), "last use cancels the transport");

            check(a.texture() == null && requests.remove().complete(raw) && WORKER.tasks.isEmpty(),
                "network completion never decodes or publishes");
            check(a.texture() == null && WORKER.tasks.size() == 1, "raw presentation conversion is queued");
            descriptor.set(new Object());
            check(a.texture() == null && requests.size() == 1, "new descriptor displaces an old queued conversion");
            WORKER.runNext();
            check(a.texture() == null && requests.remove().complete(raw) && a.texture() == null,
                "retired conversion cannot publish into the replacement");
            WORKER.runNext();
            var published = a.texture();
            check(published != null && b.texture() == published && requests.isEmpty(),
                "a converted remote RGBA image is shared by the visible cards");
            a.close();
            b.close();
            check(published.equals(a.texture()) && requests.isEmpty() && WORKER.tasks.isEmpty(),
                "a retained remote registration does not transfer or decode again");
            descriptor.set(new Object());
            check(a.texture() == null && requests.size() == 1, "changed descriptor invalidates a published texture");
            descriptor.set(null);
            check(a.texture() == null && requests.remove().isCancelled(), "loss of authority cancels the request");

            descriptor.set(new Object());
            check(foreground.texture() == null && kinds.getLast() == MxcPresentation.Kind.GUI_FOREGROUND
                && requests.remove().complete(null) && foreground.texture() == null, "undeclared foreground is absent");
            foreground.close();
            check(foreground.texture() == null && requests.isEmpty() && WORKER.tasks.isEmpty(),
                "absence is stable for the descriptor and never enters a decoder");
            descriptor.set(new Object());
            check(foreground.texture() == null && requests.remove().completeExceptionally(new IOException("fixture"))
                && foreground.texture() == null && foreground.texture() == null && requests.isEmpty(),
                "transfer failure does not resubmit on each draw");
            foreground.close();
            check(foreground.texture() == null && requests.size() == 1, "a new page can retry a failed request");
            registerImages(id, "inline", Map.of(front, png(0xff112233)));
            check(requests.remove().isCancelled() && foreground.texture() == null && requests.isEmpty()
                && WORKER.tasks.size() == 1, "inline replacement cancels remote work and uses local bytes");
            WORKER.runNext();
            check(foreground.texture() != null && requests.isEmpty(), "inline PNG takes precedence over remote data");
            check(a.texture() == null && requests.size() == 1, "the other selector remains independent");
            ClientModelManager.clearConnectionState();
            check(requests.remove().isCancelled() && WORKER.tasks.isEmpty(), "disconnect cancels the source future");
        }
    }

    private static void cancelledCatalogRead() throws Exception {
        ResourceLocation id = new ResourceLocation("ysmu", "retired_read");
        ModelData source = model(id, new Textures(), null);
        AtomicInteger reads = new AtomicInteger();
        ClientModelManager.installCatalogReloadHooksForTest(request -> {
            reads.incrementAndGet();
            return source;
        }, WORKER);
        ClientModelManager.registerAll(source, "o:retired_read", false, true);
        ClientModelManager.rememberOpenYsmModelCache(id, "0/old-file");
        ClientModelManager.markCatalogContentReloadable(id);
        ClientModelManager.ensureGeometry(id);
        ClientModelManager.rememberOpenYsmModelCache(id, "0/new-file");
        ClientModelManager.ensureGeometry(id);
        check(WORKER.tasks.size() == 2, "each cache binding queues a distinct reload");
        WORKER.runNext();
        check(reads.get() == 0 && ClientModelManager.catalogReloadInFlightForTest(id),
            "retired task skips I/O and leaves the new binding in flight");
        WORKER.runNext();
        check(reads.get() == 1 && ClientModelManager.catalogContentForTest(id) == source,
            "current binding still reloads and publishes");
        ClientModelManager.installCatalogReloadHooksForTest(null, null);
    }

    /** ClientModelRenderTargetManager.java:501-521 and ModelRenderTargetCache.java:416-443. */
    private static void demandedCatalogContent() throws Exception {
        var id = new ResourceLocation("ysmu", "direct_demand");
        var main = ModelIdUtil.getMainId(id);
        var row = new ModelData(
            id.getResourcePath(), Type.FOLDER, Map.of(), Map.of("alpha.png", new byte[0]), Map.of());
        var template = model(id, new Textures(), null);
        var data = new ModelData(id.getResourcePath(), Type.FOLDER, Map.of(), template.getTexture(), Map.of());
        var json = new String(template.getModel().get("main"), StandardCharsets.UTF_8);
        data.setPreParsedGeometry(Map.of("main", Converter.fromJsonString(json)));
        var reads = new AtomicInteger();
        ClientModelManager.installCatalogReloadHooksForTest(request -> {
            reads.incrementAndGet();
            return data;
        }, WORKER);
        try (var consumer = new ModelTargetRetention.Binding()) {
            ClientModelManager.registerAll(row, "op:1:2", false, true);
            consumer.bindMain(main);
            ClientModelManager.registerAll(data, "o:1:2", false, true);
            ClientModelManager.rememberOpenYsmModelCache(id, "0/demand");
            ClientModelManager.markCatalogContentReloadable(id);
            check(!ClientModelManager.catalogHasContentForTest(id) && WORKER.tasks.isEmpty(),
                "ordinary registration drops the projection until a successful demand hands it back");
            ClientModelManager.acceptDemandedCatalogContent(id, data);
            check(ClientModelManager.catalogContentForTest(id) == data
                && ClientModelManager.hasReloadableClientCache(id)
                && !ClientModelManager.pendingGeometryForTest(id) && WORKER.tasks.isEmpty(),
                "promoting the advertised identity preserves its consumer and its structured geometry");
            ClientModelManager.ensureGeometry(main);
            ClientModelManager.ensureGeometry(ModelIdUtil.getArmId(id));
            check(ClientModelManager.pendingGeometryForTest(id) && !ClientModelManager.catalogReloadInFlightForTest(id)
                && WORKER.tasks.size() == 1, "the first draw queues one geometry build without a second parse");
            ClientModelManager.clearConnectionState();
            ClientModelManager.acceptDemandedCatalogContent(id, data);
            WORKER.runNext();
            check(reads.get() == 0 && !ClientModelManager.catalogHasContentForTest(id)
                && !ClientModelManager.pendingGeometryForTest(id), "disconnect retires the handoff and queued build");
            checkBudgetReturned();

            ClientModelManager.registerAll(row, "op:1:2", false, true);
            consumer.bind(id);
            consumer.close();
            ClientModelManager.registerAll(data, "o:1:2", false, true);
            ClientModelManager.rememberOpenYsmModelCache(id, "0/demand");
            ClientModelManager.markCatalogContentReloadable(id);
            ClientModelManager.acceptDemandedCatalogContent(id, data);
            check(!ClientModelManager.catalogHasContentForTest(id) && WORKER.tasks.isEmpty(),
                "closing the last preview before delivery retains only the cache binding");
            consumer.bind(id);
            ClientModelManager.ensureGeometry(id);
            WORKER.runNext();
            check(reads.get() == 1 && ClientModelManager.catalogContentForTest(id) == data,
                "a later demand can still open the bound cache");

            ClientModelManager.registerAll(row, "op:3:4", false, true);
            consumer.bind(id);
            ClientModelManager.registerAll(template, "o:5:6", false, true);
            ClientModelManager.rememberOpenYsmModelCache(id, "0/replacement");
            ClientModelManager.markCatalogContentReloadable(id);
            ClientModelManager.acceptDemandedCatalogContent(id, template);
            check(!ClientModelManager.catalogHasContentForTest(id), "a different revision retires the old interest");
            consumer.bind(id);
            ClientModelManager.acceptDemandedCatalogContent(id, data);
            check(!ClientModelManager.catalogHasContentForTest(id), "a late handoff cannot populate another revision");
            ClientModelAccess.update(Set.of(id.getResourcePath()), Set.of(), true);
            ClientModelManager.acceptDemandedCatalogContent(id, template);
            check(!ClientModelManager.catalogHasContentForTest(id), "a withdrawn grant blocks a waiting consumer");
        } finally {
            ClientModelAccess.clear();
            ClientModelManager.installCatalogReloadHooksForTest(null, null);
            ClientModelManager.clearConnectionState();
        }
    }

    private static void discardCompletedGeometry() throws Exception {
        ResourceLocation id = new ResourceLocation("ysmu", "completed_before_disconnect");
        ModelData source = model(id, new Textures(), null);
        ClientModelManager.registerAll(source, "o:completed", false, true);
        ClientModelManager.ensureGeometry(id);
        WORKER.runNext();
        check(ClientModelManager.completedBuildsForTest() == 1 && ResourceDiagnostics.dump(Kind.GEO) == 1,
            "the unpublished candidate owns a baked geometry");
        ClientModelManager.clearConnectionState();
        check(ResourceDiagnostics.dump(Kind.GEO) == 0 && ResourceDiagnostics.dump(Kind.RENDERTARGET) == 0,
            "disconnect releases the unpublished candidate without an engine cache sweep");
        checkBudgetReturned();
    }

    private static void discardPartlyBuiltGeometry() throws Exception {
        ResourceLocation id = new ResourceLocation("ysmu", "partial_geometry");
        Textures textures = new Textures();
        ModelData source = model(id, textures, null);
        ClientModelManager.registerAll(source, "o:partial", false, true);
        ClientModelManager.ensureGeometry(id);
        textures.failBeforeDecode = true;
        WORKER.runNext();
        check(textures.bakedBeforeFailure && ClientModelManager.isGeometryFailed(id),
            "a deterministic failure after geometry preparation refuses its own payload");
        check(ResourceDiagnostics.dump(Kind.GEO) == 0 && ResourceDiagnostics.dump(Kind.RENDERTARGET) == 0,
            "a later build failure releases the geometry baked before it");
        checkBudgetReturned();
    }

    private static void discardRejectedTarget() throws Exception {
        ResourceLocation id = new ResourceLocation("ysmu", "rejected_target");
        ModelData base = model(id, new Textures(), null);
        Map<String, byte[]> geometry = new LinkedHashMap<>(base.getModel());
        geometry.put("vehicle_cart", geometry.get("main"));
        geometry.put("projectile_arrow", geometry.get("main"));
        ModelData source = new ModelData(id.getResourcePath(), Type.FOLDER, geometry, base.getTexture(), Map.of());
        ClientModelManager.registerAll(source, "o:rejected", false, true);
        ClientModelManager.ensureGeometry(id);
        WORKER.runNext();
        check(ResourceDiagnostics.dump(Kind.GEO) == 3, "the candidate owns the body and both sub-entities");
        ClientModelManager.installTextureUploadProbeForTest((baseId, key) -> false);
        ClientModelManager.tick();
        check(ClientModelManager.isGeometryFailed(id), "upload failure refuses the complete target");
        var installed = GeckoLibCache.getInstance().getGeoModels();
        for (String part : geometry.keySet()) {
            ResourceLocation key = ModelIdUtil.getSubModelId(id, part);
            check(!installed.containsKey(key) && !ClientModelManager.SCALE_INFO.containsKey(key),
                "rejected geometry and metadata removed for " + part);
        }
        check(ResourceDiagnostics.dump(Kind.GEO) == 0, "no rejected sub-entity remains registered");
        checkBudgetReturned();
    }

    /** ModelRenderTargetLoader.java:575-600. An arm belongs to its exact player revision. */
    private static void replacePublishedGeometry(boolean disconnect) throws Exception {
        var id = new ResourceLocation("ysmu", "replace_installed");
        var main = ModelIdUtil.getMainId(id);
        var arm = ModelIdUtil.getArmId(id);
        var other = new ResourceLocation("ysmu", "still_applied");
        var otherMain = ModelIdUtil.getMainId(other);
        var replacement = model(id, new Textures(), null);
        var parts = new LinkedHashMap<>(replacement.getModel());
        for (String part : List.of("arm", "projectile_arrow", "vehicle_cart")) {
            parts.put(part, parts.get("main"));
        }
        var original = new ModelData(id.getResourcePath(), Type.FOLDER, parts, replacement.getTexture(), Map.of());
        var models = GeckoLibCache.getInstance().getGeoModels();
        ClientModelManager.installTextureUploadProbeForTest((base, key) -> true);
        try (var consumer = new ModelTargetRetention.Binding()) {
            ClientModelManager.registerAll(model(other, new Textures(), null), "l:applied", false);
            consumer.bind(other);
            ClientModelManager.ensureGeometry(other);
            WORKER.runNext();
            ClientModelManager.tick();
            AppliedModelRegistry.install(71, otherMain, ModelIdUtil.getSubModelId(other, "alpha.png"));
            var applied = models.get(otherMain);
            ClientModelManager.registerAll(original, "l:with_arm", false, true);
            consumer.bind(id);
            ClientModelManager.ensureGeometry(id);
            WORKER.runNext();
            ClientModelManager.tick();
            AppliedModelRegistry.install(72, main, ModelIdUtil.getSubModelId(id, "alpha.png"));
            var old = new LinkedHashMap<>(models);
            var oldArm = old.get(arm);
            check(oldArm != null && applied != null && ClientModelManager.isModelReady(main),
                "the old player and independent applied target are ready");
            ClientModelManager.registerAll(original, "l:with_arm", false, true);
            check(ClientModelManager.ensureGeometry(id) && WORKER.tasks.isEmpty() && models.get(arm) == oldArm,
                "the same content reuses its installed arm without another build");

            if (disconnect) {
                ClientModelManager.clearConnectionState();
                check(!ClientModelManager.catalogHasContentForTest(id) && models.get(arm) == oldArm,
                    "disconnect withdraws the source but leaves engine retirement to its client-thread owner");
            }
            ClientModelManager.registerAll(replacement, "l:body_only", false);
            consumer.bind(id);
            ClientModelManager.ensureGeometry(id);
            check(!ClientModelManager.isModelReady(id) && !ClientModelManager.isModelReady(arm)
                && !ClientModelManager.isModelReady(main),
                "all aliases of the withdrawn revision are ineligible while the replacement is pending");
            if (!disconnect) {
                var previous = AppliedModelRegistry.applied(72);
                var retained = AppliedModelRegistry.applied(71);
                check(previous != null && !ClientModelManager.isModelReady(previous.mainModelId())
                    && retained != null && models.get(otherMain) == applied && AppliedModelRegistry.keepsAppliedModel(
                        ClientModelManager.isModelReady(main), ClientModelManager.hasModelContent(main),
                        ClientModelManager.isModelReady(retained.mainModelId())),
                    "a valid applied target stays drawable until its new selection is ready");
            }
            for (String part : parts.keySet()) {
                var key = ModelIdUtil.getSubModelId(id, part);
                var retired = old.get(key);
                check(retired != null && retired.nativeHandle == 0L
                    && ResourceDiagnostics.untrack(Kind.GEO, retired) == null && !models.containsKey(key)
                    && !ClientModelManager.SCALE_INFO.containsKey(key),
                    "the withdrawn target released its geometry and metadata for " + part);
            }
            WORKER.runNext();
            ClientModelManager.tick();
            check(ClientModelManager.isModelReady(main) && models.get(main) != null && models.get(main) != old.get(main)
                && !models.containsKey(arm) && models.get(otherMain) == applied,
                "the replacement cannot draw an old arm with its new body");
            checkBudgetReturned();
        } finally {
            AppliedModelRegistry.forget(71);
            AppliedModelRegistry.forget(72);
            ClientModelManager.beginRemoteCatalog();
        }
    }

    private static void replaceQueuedModel() throws Exception {
        ResourceLocation id = new ResourceLocation("ysmu", "replace_preparation");
        ResourceLocation main = ModelIdUtil.getMainId(id);
        Textures oldTextures = new Textures();
        ModelData first = model(id, oldTextures, "old_clip");
        ClientModelManager.registerAll(first, "o:first", false, true);
        ClientModelManager.ensureGeometry(id);
        int scans = oldTextures.budgetScans;
        for (int i = 0; i < 100; ++i) {
            ClientModelManager.ensureGeometry(id);
            ClientModelManager.ensureGeometry(main);
            ClientModelManager.ensureGeometry(ModelIdUtil.getArmId(id));
        }
        check(scans > 0 && oldTextures.budgetScans == scans && WORKER.tasks.size() == 2,
            "repeated base, main and arm demand shares one budget scan and one task per domain");
        ModelData second = model(id, new Textures(), "new_clip");
        ClientModelManager.registerAll(second, "o:second", false, true);
        ClientModelManager.ensureGeometry(id);
        check(WORKER.tasks.size() == 4, "replacement can schedule geometry and animations immediately");
        int before = oldTextures.decodeScans;
        WORKER.runNext();
        WORKER.runNext();
        check(oldTextures.decodeScans == before && ClientModelManager.completedBuildsForTest() == 0,
            "retired geometry skips decode and never reaches the publication queue");
        ClientModelManager.ensureGeometry(main);
        ClientModelManager.ensureAnimations(main);
        check(WORKER.tasks.size() == 2, "late completion cannot clear the new animation or geometry marker");
        WORKER.runNext();
        WORKER.runNext();
        ResourceLocation translucent = ModelIdUtil.getSubModelId(id, "alpha.png");
        ResourceLocation opaque = ModelIdUtil.getSubModelId(id, "opaque.png");
        AtomicInteger uploads = new AtomicInteger();
        ClientModelManager.installTextureUploadProbeForTest((base, key) -> {
            uploads.incrementAndGet();
            check(!ClientModelManager.TRANSLUCENT_TEXTURES.contains(translucent),
                "candidate sampling stays private until the last upload succeeds");
            return true;
        });
        try (var consumer = new ModelTargetRetention.Binding()) {
            consumer.bind(id);
            ClientModelManager.tick();
            check(uploads.get() == 2 && ClientModelManager.isModelPublished(id),
                "the replacement alone publishes both textures");
            check(ClientModelManager.TRANSLUCENT_TEXTURES.contains(translucent)
                && !ClientModelManager.TRANSLUCENT_TEXTURES.contains(opaque),
                "the precomputed flags distinguish translucent and opaque skins");
            Set<String> names = ClientModelManager.allAnimationNames();
            check(names.contains("new_clip") && !names.contains("old_clip"),
                "only the current payload's clip names are installed");
        }
    }

    private static ModelData model(ResourceLocation id, Textures textures, String clip) throws Exception {
        String geometry = "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":"
            + "{\"identifier\":\"geometry.preparation\",\"texture_width\":16,\"texture_height\":16},"
            + "\"bones\":[{\"name\":\"body\",\"pivot\":[0,0,0],\"cubes\":[{\"origin\":[0,0,0],"
            + "\"size\":[1,1,1],\"uv\":[0,0]}]}]}]}";
        textures.put("alpha.png", png(0x7FFFFFFF));
        textures.put("opaque.png", png(0xFFFFFFFF));
        String json = "{\"animations\":{\"" + clip + "\":{\"animation_length\":1.0}}}";
        return new ModelData(id.getResourcePath(), Type.FOLDER,
            Map.of("main", geometry.getBytes(StandardCharsets.UTF_8)), textures,
            clip == null ? Map.of() : Map.of("main", json.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] png(int color) throws Exception {
        BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, color);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        }
    }

    private static void interruptedIntrinsicDefault() throws Exception {
        ResourceLocation id = new ResourceLocation("ysmu", "default");
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
        ClientModelManager.loadDefaultModel();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!ClientModelManager.hasPendingDefaultModelForTest() && System.nanoTime() < deadline) Thread.sleep(5L);
        ClientModelManager.tick();
        check(WORKER.tasks.size() == 2 && ClientModelManager.outstandingBuildsForTest() == 1,
            "initial default schedules one geometry build and one animation preparation");
        long previous = ClientModelManager.currentGeneration();
        int parses = ClientModelManager.defaultParseCount();
        ClientModelManager.beginRemoteCatalog();
        ClientModelManager.tick();
        long current = ClientModelManager.currentGeneration();
        check(previous != current && WORKER.tasks.size() == 4 && ClientModelManager.defaultParseCount() == parses,
            "reset reuses the process-owned default without reparsing");
        WORKER.runNext();
        WORKER.runNext();
        check(ClientModelManager.completedBuildsForTest() == 0
            && Long.valueOf(current).equals(ClientModelManager.geometryRequestGenerationForTest(id)),
            "old worker cannot transfer a candidate or remove the replacement request for the same source");
        WORKER.runNext();
        WORKER.runNext();
        check(ClientModelManager.completedBuildsForTest() == 1, "new generation owns the only default candidate");
        ClientModelManager.clearConnectionState();
        checkBudgetReturned();
        check(ClientModelManager.isFallbackInitializing(), "disconnect before publication preserves the source");
        ClientModelManager.tick();
        check(WORKER.tasks.size() == 2 && ClientModelManager.outstandingBuildsForTest() == 1,
            "the next client tick schedules exactly one replacement and its animations");
        WORKER.runNext();
        WORKER.runNext();
        ClientModelManager.tick();
        check(ClientModelManager.isModelReady(id) && ClientModelManager.isFallbackAvailable(),
            "interrupted default eventually publishes");
        ClientModelManager.beginRemoteCatalog();
        ClientModelManager.tick();
        check(ClientModelManager.isModelReady(id) && ClientModelManager.defaultParseCount() == parses
            && WORKER.tasks.isEmpty(), "a published intrinsic target stays pinned across catalog resets");
    }

    private static void checkBudgetReturned() {
        check(ClientModelManager.completedBuildsForTest() == 0 && ClientModelManager.outstandingBuildsForTest() == 0
            && ClientModelManager.inFlightCompressedBytesForTest() == 0L
            && ClientModelManager.inFlightPixelsForTest() == 0L, "all build reservations returned");
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
        ++passed;
    }

    private static final class Textures extends LinkedHashMap<String, byte[]> {

        private int budgetScans;
        private int decodeScans;
        private boolean failBeforeDecode;
        private boolean bakedBeforeFailure;

        @Override
        public Collection<byte[]> values() {
            ++budgetScans;
            return super.values();
        }

        @Override
        public Set<Map.Entry<String, byte[]>> entrySet() {
            ++decodeScans;
            if (failBeforeDecode) {
                bakedBeforeFailure = ResourceDiagnostics.dump(Kind.GEO) == 1;
                throw new IllegalStateException("fixture failure before texture decode");
            }
            return super.entrySet();
        }
    }

    private static final class ManualExecutor extends AbstractExecutorService {

        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

        private void runNext() throws Exception {
            Runnable next = tasks.removeFirst();
            next.run();
            // CompletableFuture's async wrapper is a ForkJoinTask whose result lives on its dependent future.
            if (next instanceof Future<?> future && future.isDone() && !future.isCancelled()) future.get();
        }

        @Override
        public void execute(Runnable command) {
            tasks.addLast(command);
        }

        @Override
        public void shutdown() {}

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return false;
        }
    }
}
