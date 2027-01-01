package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.compat.PbrConsumptionCheck;
import com.fox.ysmu.client.texture.ModelTextureRegistry;
import com.fox.ysmu.client.texture.OuterFileTexture;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.nativebridge.NativeFacesPixelsCheck;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.geo.raw.pojo.Cube;
import software.bernie.geckolib3.geo.raw.pojo.ModelProperties;
import software.bernie.geckolib3.geo.raw.pojo.UvUnion;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoCube;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * 评审 11b / B3b：分批上传策略与构建预算转移的离线夹具。GL 上传本身只能在真实客户端测，这里固定：
 *
 * <ul>
 * <li>哪些模型进入分批队列（原有 11b 边界）；</li>
 * <li>构建完成但尚未 tick 发布时，压缩/像素预算仍由 BuiltModel 持有；</li>
 * <li>分批上传期间预算继续持有，上传完成/失败/过期才恰好释放一次；</li>
 * <li>断线不跨线程清 deque，下一次 tick 丢弃过期项并释放；</li>
 * <li>超大单任务、urgent default 与队列满门不自锁；</li>
 * <li>E2: {@link com.fox.ysmu.nativebridge.NativeFaces.Pixels} 的 ARGB backing-array 快路径与透明度分类一致性。</li>
 * <li>P3: PBR 组件门控表与“无 shader pack 仍保留压缩组件”的上传分支。</li>
 * </ul>
 *
 * <p>使用 {@link ClientModelManager#installTextureUploadProbeForTest} 代替真实 GL，使用
 * {@link ClientModelManager#installMainGeometryPresentForTest} 代替真实几何烘焙；真实 GL 上传耗时仍只能在
 * 实机测量。
 */
public final class TextureUploadBatchCheck {

    private static final int LARGE_EDGE = 2048;

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("TEXTURE_UPLOAD_BATCH_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.out.println("TEXTURE_UPLOAD_BATCH_RESULT pass=" + passed + " fail=1");
            System.exit(1);
        }
    }

    private static void run() {
        passed += NativeFacesPixelsCheck.run();
        passed += PbrConsumptionCheck.run();
        fastPathTextureClassification();
        thresholdPolicy();
        pbrComponentDataRoute();
        completedBuildHoldsBudgetUntilTick();
        batchHoldsBudgetUntilUploadsFinish();
        blockedUploadHoldsBudgetThenPublishes();
        failedUploadRollsBackAndReleases();
        staleAndDisconnectReleaseExactlyOnce();
        runtimeQueueClearReleasesBothQueues();
        oversizedAndUrgentReservationsRelease();
        syncUploadDisconnectDoesNotPublish();
        batchedLastUploadDisconnectDoesNotPublish();
        sameIdReplacementDuringUploadDoesNotPublish();
        staleSyncFailureDoesNotRefuseReplacement();
        staleFailureDoesNotRefuseReplacement();
        oversizeAdmissionRequiresNoLiveLease();
        replacementBeforeTick(true);
        replacementBeforeTick(false);
        replacementPendingUploadBeforeTick();
        replacementTextureCommit(true);
        replacementTextureCommit(false);
        registeredTextureOwnership();

        ClientModelManager.installTextureUploadProbeForTest(null);
        ClientModelManager.installMainGeometryPresentForTest(null);
        ClientModelManager.installModelLoaderForTest(null);
        ClientModelManager.installCatalogReloadHooksForTest(null, null);
        ClientModelManager.clearBuildQueuesForTest();
    }

    /**
     * E2: the translucency classification reads the same alpha values whether the pixels came from the fast backing
     * array or from a {@code getRGB} copy. The check replays the exact array {@link NativeFacesPixelsCheck#pixelsOf}
     * hands the native copy into a fresh image and runs the production rule on both, so a channel/offset mistake in
     * the extraction would change the answer.
     */
    private static void fastPathTextureClassification() {
        GeoModel model = classificationModel();
        check(!ClientModelManager.samplesTranslucentTexel(classificationTexture(255), model),
            "E2 an opaque texture is not classified translucent");
        check(ClientModelManager.samplesTranslucentTexel(classificationTexture(128), model),
            "E2 a semi-transparent texture is classified translucent");
        checkClassificationAgrees(classificationTexture(255), model, "opaque ARGB");
        checkClassificationAgrees(classificationTexture(128), model, "semi-transparent ARGB");

        BufferedImage abgr = new BufferedImage(64, 64, BufferedImage.TYPE_4BYTE_ABGR);
        seedClassificationPixels(abgr, 128);
        checkClassificationAgrees(abgr, model, "semi-transparent ABGR fallback");
    }

    private static void checkClassificationAgrees(BufferedImage source, GeoModel model, String label) {
        int width = source.getWidth();
        int height = source.getHeight();
        int[] pixels = NativeFacesPixelsCheck.pixelsOf(source);
        check(Arrays.equals(pixels, source.getRGB(0, 0, width, height, null, 0, width)),
            "E2 " + label + " extraction is pixel-identical to getRGB");
        BufferedImage replayed = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        replayed.setRGB(0, 0, width, height, pixels, 0, width);
        check(ClientModelManager.samplesTranslucentTexel(source, model)
            == ClientModelManager.samplesTranslucentTexel(replayed, model),
            "E2 " + label + " translucency classification agrees between the image and the extracted pixels");
    }

    private static BufferedImage classificationTexture(int alpha) {
        BufferedImage image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        seedClassificationPixels(image, alpha);
        return image;
    }

    private static void seedClassificationPixels(BufferedImage image, int alpha) {
        int argb = alpha << 24 | 0x00336699;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                image.setRGB(x, y, argb);
            }
        }
    }

    /** A single box-UV cube, so the production sampler has real quad vertices to visit. */
    private static GeoModel classificationModel() {
        ModelProperties properties = new ModelProperties();
        properties.setTextureWidth(64.0);
        properties.setTextureHeight(64.0);
        Cube cube = new Cube();
        cube.setOrigin(new double[] { 0, 0, 0 });
        cube.setPivot(new double[] { 0, 0, 0 });
        cube.setRotation(new double[] { 0, 0, 0 });
        cube.setSize(new double[] { 16, 16, 16 });
        UvUnion uv = new UvUnion();
        uv.boxUVCoords = new double[] { 0, 0 };
        uv.isBoxUV = true;
        cube.setUv(uv);
        GeoBone bone = new GeoBone();
        bone.name = "root";
        bone.childCubes.add(GeoCube.createFromPojoCube(cube, properties, 0.0, false));
        GeoModel model = new GeoModel();
        model.topLevelBones.add(bone);
        return model;
    }

    /** The original 11b boundary, unchanged. */
    private static void thresholdPolicy() {
        check(!ClientModelManager.shouldBatchTextures(1, 64L * 1024 * 1024),
            "11b single texture stays synchronous");
        check(!ClientModelManager.shouldBatchTextures(6, 6L * 512 * 512),
            "11b small multi-texture model stays synchronous");
        check(ClientModelManager.shouldBatchTextures(8, 2L * 4096 * 4096 + 6L * 512 * 512),
            "11b large multi-texture model is queued");
        check(ClientModelManager.shouldBatchTextures(2, 8L * 1024 * 1024),
            "11b threshold is inclusive");
    }

    /**
     * Phase 3 PBR gate: with no shader pack the loader thread produces a decoded base but no component images, and the
     * published texture must still receive the compressed component bytes. Falling through to the plain route would
     * lose the PBR classification and let {@code uploadImage} downscale the base.
     */
    private static void pbrComponentDataRoute() {
        check(ClientModelManager.pbrComponentDataRoute(true, false, true),
            "P3 an empty component image map with compressed components stays on the componentData route");
        check(!ClientModelManager.pbrComponentDataRoute(true, true, true),
            "P3 decoded components take the componentImages route instead");
        check(!ClientModelManager.pbrComponentDataRoute(false, false, true),
            "P3 an undecoded base with compressed components keeps the byte constructor");
        check(!ClientModelManager.pbrComponentDataRoute(true, false, false),
            "P3 a base without PBR components is a plain texture");
    }

    /** A finished build keeps its reservation while it waits on COMPLETED_BUILDS. */
    private static void completedBuildHoldsBudgetUntilTick() {
        preparePublishHooks();
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        ModelData data = model("b3_hold", 1);
        ResourceLocation id = id("b3_hold");
        ClientModelManager.parkGeometryForTest(data);
        Object built = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("skin.png"),
            Collections.emptyMap(),
            data,
            ClientModelManager.currentGeneration(),
            1234L,
            5678L);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed + 1234L,
            "B3b a finished build holds its compressed reservation");
        check(ClientModelManager.inFlightPixelsForTest() == beforePixels + 5678L,
            "B3b a finished build holds its pixel reservation");

        ClientModelManager.tick();
        check(ClientModelManager.isModelPublished(id), "B3b the single-texture build publishes on tick");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed,
            "B3b sync upload success returns the compressed reservation");
        check(ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b sync upload success returns the pixel reservation");
        ClientModelManager.clearBuildQueuesForTest();
    }

    /** A batched model keeps its reservation until the last queued texture uploads. */
    private static void batchHoldsBudgetUntilUploadsFinish() {
        preparePublishHooks();
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        ModelData data = model("b3_batch", 2);
        ResourceLocation id = id("b3_batch");
        ClientModelManager.parkGeometryForTest(data);
        Object built = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("a.png", "b.png"),
            largeImages("a.png", "b.png"),
            data,
            ClientModelManager.currentGeneration(),
            4321L,
            8765L);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        ClientModelManager.tick();

        check(ClientModelManager.pendingTextureUploadsForTest() == 1,
            "B3b a large multi-texture model enters the upload queue");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed + 4321L,
            "B3b batching keeps the compressed reservation");
        check(ClientModelManager.inFlightPixelsForTest() == beforePixels + 8765L,
            "B3b batching keeps the pixel reservation");
        check(!ClientModelManager.isModelPublished(id), "B3b a batched model is not ready before its uploads");

        int drainTicks = tickUntilUploadsDrained(8, "B3b batch");
        check(drainTicks >= 2,
            "B3b two 4M-pixel textures are not uploaded in one tick (ticks=" + drainTicks + ")");
        check(ClientModelManager.pendingTextureUploadsForTest() == 0,
            "B3b the upload queue drains after the last texture");
        check(ClientModelManager.isModelPublished(id), "B3b the model becomes ready after its last upload");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed,
            "B3b batched completion returns the compressed reservation");
        check(ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b batched completion returns the pixel reservation");
    }

    /** The reservation is held while the upload blocks and released when it completes. */
    private static void blockedUploadHoldsBudgetThenPublishes() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        ModelData data = model("b3_blocked", 2);
        ResourceLocation id = id("b3_blocked");
        ClientModelManager.parkGeometryForTest(data);
        Object built = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("a.png", "b.png"),
            largeImages("a.png", "b.png"),
            data,
            ClientModelManager.currentGeneration(),
            2222L,
            3333L);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        ClientModelManager.tick();
        check(ClientModelManager.pendingTextureUploadsForTest() == 1,
            "B3b blocked fixture queues the model first");

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> {
            entered.countDown();
            await(release);
            return true;
        });
        Thread uploader = new Thread(ClientModelManager::tick, "b3-blocked-upload");
        uploader.setDaemon(true);
        uploader.start();
        await(entered);
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed + 2222L,
            "B3b a blocked upload holds the compressed reservation");
        check(ClientModelManager.inFlightPixelsForTest() == beforePixels + 3333L,
            "B3b a blocked upload holds the pixel reservation");

        release.countDown();
        join(uploader);
        int drainTicks = tickUntilUploadsDrained(8, "B3b blocked upload");
        check(drainTicks >= 1, "B3b a blocked model needs a later tick to finish (ticks=" + drainTicks + ")");
        check(ClientModelManager.pendingTextureUploadsForTest() == 0,
            "B3b the released upload leaves no pending model");
        check(ClientModelManager.isModelPublished(id), "B3b the model becomes ready after the blocked upload");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed,
            "B3b the released upload returns the compressed reservation");
        check(ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b the released upload returns the pixel reservation");
    }

    /** A failed upload rolls the publish back and releases the lease exactly once. */
    private static void failedUploadRollsBackAndReleases() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        ModelData data = model("b3_failed", 2);
        ResourceLocation id = id("b3_failed");
        ClientModelManager.parkGeometryForTest(data);
        Object built = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("a.png", "b.png"),
            largeImages("a.png", "b.png"),
            data,
            ClientModelManager.currentGeneration(),
            4444L,
            5555L);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        ClientModelManager.tick();
        check(ClientModelManager.pendingTextureUploadsForTest() == 1,
            "B3b the failing fixture queues the model first");

        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> false);
        int drainTicks = tickUntilUploadsDrained(8, "B3b failed upload");
        check(drainTicks >= 2,
            "B3b the failing two-texture batch still respects the per-tick budget (ticks=" + drainTicks + ")");
        check(ClientModelManager.pendingTextureUploadsForTest() == 0,
            "B3b a failed upload leaves the upload queue");
        check(!ClientModelManager.isModelPublished(id), "B3b a failed upload does not publish the model");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed,
            "B3b a failed upload returns the compressed reservation");
        check(ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b a failed upload returns the pixel reservation");
        check(ClientModelManager.inFlightCompressedBytesForTest() >= 0L
            && ClientModelManager.inFlightPixelsForTest() >= 0L,
            "B3b a failed upload leaves non-negative counters");
    }

    /** Disconnect releases the completed queue and lets the next tick drop a pending upload exactly once. */
    private static void staleAndDisconnectReleaseExactlyOnce() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        ModelData data = model("b3_disconnect", 2);
        ResourceLocation id = id("b3_disconnect");
        ClientModelManager.parkGeometryForTest(data);
        Object built = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("a.png", "b.png"),
            largeImages("a.png", "b.png"),
            data,
            ClientModelManager.currentGeneration(),
            6666L,
            7777L);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        ClientModelManager.tick();
        check(ClientModelManager.pendingTextureUploadsForTest() == 1,
            "B3b the disconnect fixture has a pending upload");

        ClientModelManager.clearConnectionState();
        check(ClientModelManager.pendingTextureUploadsForTest() == 1,
            "B3b disconnect leaves the client-thread upload deque for the next tick");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed + 6666L,
            "B3b disconnect does not clear a pending upload's budget off-thread");
        int staleTicks = tickUntilUploadsDrained(1, "B3b stale pending upload");
        check(staleTicks == 1, "B3b the next tick discards the stale pending upload");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed,
            "B3b the stale pending upload releases its compressed reservation");
        check(ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b the stale pending upload releases its pixel reservation");

        ClientModelManager.clearConnectionState();
        ClientModelManager.clearBuildQueuesForTest();
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b repeated clears do not release twice");
    }

    /** Both queues release their leases through the same helpers clearRuntimeModelCaches uses. */
    private static void runtimeQueueClearReleasesBothQueues() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        ModelData batched = model("b3_runtime_batch", 2);
        ResourceLocation batchedId = id("b3_runtime_batch");
        ClientModelManager.parkGeometryForTest(batched);
        Object pendingBuilt = ClientModelManager.reserveBuiltModelForTest(
            batchedId,
            textures("a.png", "b.png"),
            largeImages("a.png", "b.png"),
            batched,
            ClientModelManager.currentGeneration(),
            1111L,
            2222L);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
        ClientModelManager.enqueueCompletedBuildForTest(pendingBuilt);
        ClientModelManager.tick();
        check(ClientModelManager.pendingTextureUploadsForTest() == 1,
            "B3b runtime-clear fixture has a queued upload");

        ModelData completed = model("b3_runtime_completed", 1);
        ClientModelManager.parkGeometryForTest(completed);
        Object completedBuilt = ClientModelManager.reserveBuiltModelForTest(
            id("b3_runtime_completed"),
            textures("skin.png"),
            Collections.emptyMap(),
            completed,
            ClientModelManager.currentGeneration(),
            3333L,
            4444L);
        ClientModelManager.enqueueCompletedBuildForTest(completedBuilt);
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed + 1111L + 3333L,
            "B3b both queues hold their compressed reservations");

        ClientModelManager.clearBuildQueuesForTest();
        check(ClientModelManager.completedBuildsForTest() == 0
            && ClientModelManager.pendingTextureUploadsForTest() == 0,
            "B3b the runtime clear empties both queues");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed,
            "B3b the runtime clear returns all compressed reservations");
        check(ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b the runtime clear returns all pixel reservations");
    }

    /** Oversized reservations and the urgent path release cleanly; the publish gate does not self-lock. */
    private static void oversizedAndUrgentReservationsRelease() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);

        ModelData oversized = model("b3_oversized", 1);
        Object oversizedBuilt = ClientModelManager.reserveBuiltModelForTest(
            id("b3_oversized"),
            textures("skin.png"),
            Collections.emptyMap(),
            oversized,
            ClientModelManager.currentGeneration(),
            65L * 1024 * 1024,
            513L * 1024 * 1024);
        check(ClientModelManager.inFlightCompressedBytesForTest() > beforeCompressed,
            "B3b an oversized single build reserves its full compressed footprint");
        ClientModelManager.enqueueCompletedBuildForTest(oversizedBuilt);
        ClientModelManager.clearBuildQueuesForTest();
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b an oversized build releases exactly its reservation");

        ClientModelManager.installModelLoaderForTest(DIRECT_EXECUTOR);
        ModelData urgent = model("b3_urgent", 0);
        for (int i = 0; i < 16; i++) {
            Object filler = ClientModelManager.reserveBuiltModelForTest(
                id("b3_filler_" + i),
                Collections.emptyMap(),
                Collections.emptyMap(),
                model("b3_filler_" + i, 0),
                ClientModelManager.currentGeneration(),
                1L,
                1L);
            ClientModelManager.enqueueCompletedBuildForTest(filler);
        }
        int completedBefore = ClientModelManager.completedBuildsForTest();
        ClientModelManager.requestBuildForTest(urgent, true);
        check(ClientModelManager.completedBuildsForTest() > completedBefore,
            "B3b the urgent default request is not blocked by a full completed queue");
        check(ClientModelManager.outstandingBuildsForTest() == 0,
            "B3b a synchronously completed urgent build leaves no outstanding task");
        ClientModelManager.clearBuildQueuesForTest();
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b urgent/filler reservations are all released");
        check(ClientModelManager.inFlightCompressedBytesForTest() >= 0L
            && ClientModelManager.inFlightPixelsForTest() >= 0L,
            "B3b repeated releases never drive the counters negative");
        ClientModelManager.installModelLoaderForTest(null);
    }

    /** A sync upload that disconnects before its final commit must not write READY for the old payload. */
    private static void syncUploadDisconnectDoesNotPublish() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        ModelData data = model("b3_sync_disconnect", 1);
        ResourceLocation id = id("b3_sync_disconnect");
        ClientModelManager.parkGeometryForTest(data);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> {
            ClientModelManager.clearConnectionState();
            return true;
        });
        Object built = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("skin.png"),
            Collections.emptyMap(),
            data,
            ClientModelManager.currentGeneration(),
            100L,
            500L);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        ClientModelManager.tick();

        check(!ClientModelManager.isModelPublished(id),
            "B3b a disconnect during a sync upload does not write READY");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b a disconnect during a sync upload releases the lease");
        ClientModelManager.clearBuildQueuesForTest();
    }

    /** A disconnect during the last batched upload must not commit READY after the generation changed. */
    private static void batchedLastUploadDisconnectDoesNotPublish() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        ModelData data = model("b3_batch_disconnect", 2);
        ResourceLocation id = id("b3_batch_disconnect");
        ClientModelManager.parkGeometryForTest(data);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
        Object built = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("a.png", "b.png"),
            largeImages("a.png", "b.png"),
            data,
            ClientModelManager.currentGeneration(),
            200L,
            600L);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        ClientModelManager.tick();
        check(ClientModelManager.pendingTextureUploadsForTest() == 1,
            "B3b the batched disconnect fixture queues the model");

        AtomicInteger uploads = new AtomicInteger();
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> {
            if (uploads.incrementAndGet() == 2) {
                ClientModelManager.clearConnectionState();
            }
            return true;
        });
        int ticks = tickUntilUploadsDrained(8, "B3b batched disconnect");
        check(ticks >= 2, "B3b the batched disconnect spans the per-tick budget (ticks=" + ticks + ")");
        check(!ClientModelManager.isModelPublished(id),
            "B3b a disconnect during the last batched upload does not write READY");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b a disconnect during the last batched upload releases the lease once");
        ClientModelManager.clearBuildQueuesForTest();
    }

    /** A same-id replacement during a sync upload keeps the new parked payload and never marks it ready. */
    private static void sameIdReplacementDuringUploadDoesNotPublish() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        String name = "b3_replace_upload";
        ResourceLocation id = id(name);
        ModelData oldData = model(name, 1);
        ModelData replacement = model(name, 1);
        ClientModelManager.parkGeometryForTest(oldData);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> {
            ClientModelManager.registerAll(replacement, "o:b3_replace_upload_new", false, true);
            ClientModelManager.parkGeometryForTest(replacement);
            return true;
        });
        Object built = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("skin.png"),
            Collections.emptyMap(),
            oldData,
            ClientModelManager.currentGeneration(),
            300L,
            700L);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        ClientModelManager.tick();

        check(!ClientModelManager.isModelPublished(id),
            "B3b a same-id replacement during upload is not marked ready");
        check(ClientModelManager.pendingGeometryForTest(id),
            "B3b the replacement payload stays parked and publishable");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b the replaced upload releases only its own lease");
        ClientModelManager.clearBuildQueuesForTest();
    }

    /** A sync upload failure after a same-id replacement must not refuse the replacement. */
    private static void staleSyncFailureDoesNotRefuseReplacement() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        String name = "b3_stale_sync";
        ResourceLocation id = id(name);
        ModelData oldData = model(name, 1);
        ModelData replacement = model(name, 1);
        ClientModelManager.parkGeometryForTest(oldData);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> {
            ClientModelManager.registerAll(replacement, "o:b3_stale_sync_new", false, true);
            ClientModelManager.parkGeometryForTest(replacement);
            return false;
        });
        Object built = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("skin.png"),
            Collections.emptyMap(),
            oldData,
            ClientModelManager.currentGeneration(),
            350L,
            750L);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        ClientModelManager.tick();

        check(!ClientModelManager.isGeometryFailed(id),
            "B3b a stale sync upload failure does not refuse the replacement");
        check(ClientModelManager.pendingGeometryForTest(id),
            "B3b the replacement still owns the parked payload after the stale failure");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b the stale sync failure releases only its own lease");
        ClientModelManager.clearBuildQueuesForTest();
    }

    /** A failed stale upload must not refuse the replacement payload that took the id. */
    private static void staleFailureDoesNotRefuseReplacement() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        String name = "b3_stale_failure";
        ResourceLocation id = id(name);
        ModelData oldData = model(name, 2);
        ModelData replacement = model(name, 1);
        ClientModelManager.parkGeometryForTest(oldData);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
        Object built = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("a.png", "b.png"),
            largeImages("a.png", "b.png"),
            oldData,
            ClientModelManager.currentGeneration(),
            400L,
            800L);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        ClientModelManager.tick();
        check(ClientModelManager.pendingTextureUploadsForTest() == 1,
            "B3b the stale-failure fixture queues the model");

        AtomicInteger uploads = new AtomicInteger();
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> {
            if (uploads.incrementAndGet() == 1) {
                ClientModelManager.registerAll(replacement, "o:b3_stale_failure_new", false, true);
                ClientModelManager.parkGeometryForTest(replacement);
            }
            return false;
        });
        tickUntilUploadsDrained(8, "B3b stale failure");
        check(!ClientModelManager.isGeometryFailed(id),
            "B3b a stale upload failure does not refuse the replacement payload");
        check(ClientModelManager.pendingGeometryForTest(id),
            "B3b the replacement payload is still parked after the stale failure");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b the stale failure releases only its own lease");
        ClientModelManager.clearBuildQueuesForTest();
    }

    /** Oversized admission must count completed/pending leases, not just outstanding worker tasks. */
    private static void oversizeAdmissionRequiresNoLiveLease() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        ClientModelManager.installModelLoaderForTest(DIRECT_EXECUTOR);

        ModelData pixelOversize = oversizePixels("b3_oversize_pixels");
        assertOversizeRejectedThenAccepted(pixelOversize, "pixels", beforeCompressed, beforePixels);

        ModelData compressedOversize = oversizeCompressed("b3_oversize_compressed");
        assertOversizeRejectedThenAccepted(compressedOversize, "compressed", beforeCompressed, beforePixels);

        Object live = ClientModelManager.reserveBuiltModelForTest(
            id("b3_urgent_blocker"),
            Collections.emptyMap(),
            Collections.emptyMap(),
            model("b3_urgent_blocker", 0),
            ClientModelManager.currentGeneration(),
            1L,
            1L);
        ClientModelManager.enqueueCompletedBuildForTest(live);
        int completedBefore = ClientModelManager.completedBuildsForTest();
        // A fresh id: the earlier acceptance left GEOMETRY_REQUESTED set for pixelOversize, and reusing that id would
        // make putIfAbsent reject the urgent request before the admission gate is even reached.
        ModelData urgentOversize = oversizePixels("b3_urgent_oversize_pixels");
        ClientModelManager.requestBuildForTest(urgentOversize, true);
        check(ClientModelManager.completedBuildsForTest() > completedBefore,
            "B3b an urgent default request bypasses the live-lease oversize gate");
        check(ClientModelManager.outstandingBuildsForTest() == 0,
            "B3b the urgent oversized build leaves no outstanding worker");
        ClientModelManager.clearBuildQueuesForTest();
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b oversize/urgent admission returns all reservations");
        ClientModelManager.installModelLoaderForTest(null);
    }

    private static void assertOversizeRejectedThenAccepted(ModelData oversized, String kind, long beforeCompressed,
        long beforePixels) {
        Object blocker = ClientModelManager.reserveBuiltModelForTest(
            id("b3_blocker_" + kind),
            Collections.emptyMap(),
            Collections.emptyMap(),
            model("b3_blocker_" + kind, 0),
            ClientModelManager.currentGeneration(),
            1L,
            1L);
        ClientModelManager.enqueueCompletedBuildForTest(blocker);
        int completedBefore = ClientModelManager.completedBuildsForTest();
        long compressedBefore = ClientModelManager.inFlightCompressedBytesForTest();
        long pixelsBefore = ClientModelManager.inFlightPixelsForTest();
        ClientModelManager.requestBuildForTest(oversized, false);
        check(ClientModelManager.completedBuildsForTest() == completedBefore
            && ClientModelManager.inFlightCompressedBytesForTest() == compressedBefore
            && ClientModelManager.inFlightPixelsForTest() == pixelsBefore,
            "B3b an oversized " + kind + " task is rejected while a completed lease is alive");

        ClientModelManager.clearBuildQueuesForTest();
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b releasing the live lease returns the " + kind + " baseline");
        int acceptedBefore = ClientModelManager.completedBuildsForTest();
        ClientModelManager.requestBuildForTest(oversized, false);
        check(ClientModelManager.completedBuildsForTest() > acceptedBefore,
            "B3b the oversized " + kind + " task is accepted after the live lease is released");
        check(ClientModelManager.outstandingBuildsForTest() == 0,
            "B3b the accepted oversized " + kind + " task leaves no outstanding worker");
        int afterAccepted = ClientModelManager.completedBuildsForTest();
        ClientModelManager.requestBuildForTest(model("b3_after_oversize_" + kind, 1), false);
        check(ClientModelManager.completedBuildsForTest() == afterAccepted,
            "B3b a normal task waits while the oversized " + kind + " lease is alive");
        ClientModelManager.clearBuildQueuesForTest();
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b the accepted oversized " + kind + " task releases its reservation");
        check(ClientModelManager.inFlightCompressedBytesForTest() >= 0L
            && ClientModelManager.inFlightPixelsForTest() >= 0L,
            "B3b oversized " + kind + " admission never drives the counters negative");
    }

    private static ModelData oversizePixels(String name) {
        Map<String, byte[]> textures = new LinkedHashMap<>();
        for (int i = 0; i < 9; i++) {
            textures.put(i + ".png", fakePngHeader(4096, 4096));
        }
        return new ModelData(name, Type.FOLDER, Collections.emptyMap(), textures, Collections.emptyMap());
    }

    private static ModelData oversizeCompressed(String name) {
        Map<String, byte[]> textures = new LinkedHashMap<>();
        textures.put("big.bin", new byte[65 * 1024 * 1024]);
        return new ModelData(name, Type.FOLDER, Collections.emptyMap(), textures, Collections.emptyMap());
    }

    private static byte[] fakePngHeader(int width, int height) {
        ByteBuffer buffer = ByteBuffer.allocate(24);
        buffer.putInt(0x89504e47);
        buffer.position(16);
        buffer.putInt(width);
        buffer.putInt(height);
        return buffer.array();
    }

    /**
     * P1-05: A has already finished building and sits in COMPLETED_BUILDS. B is then registered only through the real
     * catalog sequence (registerAll + remember + markCatalogContentReloadable). Tick must let old A release its lease
     * without uploading/publishing/refusing; B's first ensureGeometry must later build and publish normally.
     */
    private static void replacementBeforeTick(boolean oldUploadWouldSucceed) {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        String name = "b3_replace_before_tick_" + (oldUploadWouldSucceed ? "success" : "failure");
        ResourceLocation id = id(name);
        ModelData oldData = model(name, 1);
        ModelData replacement = buildableModel(name);

        ClientModelManager.registerAll(oldData, "o:" + name + "_a", false, true);
        ClientModelManager.rememberOpenYsmModelCache(id, "0/" + name + "_a", false);
        ClientModelManager.markCatalogContentReloadable(id);
        ClientModelManager.parkGeometryForTest(oldData);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        AtomicInteger oldUploads = new AtomicInteger();
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> {
            oldUploads.incrementAndGet();
            return oldUploadWouldSucceed;
        });
        Object oldBuilt = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("skin.png"),
            Collections.emptyMap(),
            oldData,
            ClientModelManager.currentGeneration(),
            120L,
            520L);
        ClientModelManager.enqueueCompletedBuildForTest(oldBuilt);

        // Real replacement registration: no manual parkGeometryForTest for B.
        ClientModelManager.registerAll(replacement, "o:" + name + "_b", false, true);
        ClientModelManager.rememberOpenYsmModelCache(id, "0/" + name + "_b", false);
        ClientModelManager.markCatalogContentReloadable(id);
        ClientModelManager.tick();

        check(oldUploads.get() == 0,
            "B3b the superseded build does not reach the texture upload after a real registration");
        check(!ClientModelManager.isModelPublished(id),
            "B3b a superseded build does not mark the replacement READY");
        check(!ClientModelManager.isGeometryFailed(id),
            "B3b a superseded build does not mark the replacement FAILED");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b the superseded build releases its lease exactly once");

        ClientModelManager.installModelLoaderForTest(DIRECT_EXECUTOR);
        ClientModelManager.installCatalogReloadHooksForTest(key -> replacement, DIRECT_EXECUTOR);
        ClientModelManager.ensureGeometry(id);
        ClientModelManager.ensureGeometry(id);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
        ClientModelManager.tick();
        check(ClientModelManager.isModelPublished(id),
            "B3b the replacement builds and publishes on its first display");
        ClientModelManager.installCatalogReloadHooksForTest(null, null);
        ClientModelManager.installModelLoaderForTest(null);
        ClientModelManager.clearBuildQueuesForTest();
    }

    /** The same replacement before the first upload of a batched old build must not upload any old texture. */
    private static void replacementPendingUploadBeforeTick() {
        long beforeCompressed = ClientModelManager.inFlightCompressedBytesForTest();
        long beforePixels = ClientModelManager.inFlightPixelsForTest();
        String name = "b3_replace_pending";
        ResourceLocation id = id(name);
        ModelData oldData = model(name, 2);
        ModelData replacement = model(name, 1);
        ClientModelManager.registerAll(oldData, "o:" + name + "_a", false, true);
        ClientModelManager.rememberOpenYsmModelCache(id, "0/" + name + "_a", false);
        ClientModelManager.markCatalogContentReloadable(id);
        ClientModelManager.parkGeometryForTest(oldData);
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
        Object oldBuilt = ClientModelManager.reserveBuiltModelForTest(
            id,
            textures("a.png", "b.png"),
            largeImages("a.png", "b.png"),
            oldData,
            ClientModelManager.currentGeneration(),
            130L,
            530L);
        ClientModelManager.enqueueCompletedBuildForTest(oldBuilt);
        ClientModelManager.tick();
        check(ClientModelManager.pendingTextureUploadsForTest() == 1,
            "B3b the batched old build is queued before the replacement");

        ClientModelManager.registerAll(replacement, "o:" + name + "_b", false, true);
        ClientModelManager.rememberOpenYsmModelCache(id, "0/" + name + "_b", false);
        ClientModelManager.markCatalogContentReloadable(id);
        AtomicInteger oldUploads = new AtomicInteger();
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> {
            oldUploads.incrementAndGet();
            return true;
        });
        ClientModelManager.tick();

        check(oldUploads.get() == 0,
            "B3b a superseded pending upload is discarded before uploading a texture");
        check(ClientModelManager.pendingTextureUploadsForTest() == 0,
            "B3b the superseded pending upload leaves the queue");
        check(!ClientModelManager.isModelPublished(id) && !ClientModelManager.isGeometryFailed(id),
            "B3b the replacement is neither READY nor FAILED after the stale pending discard");
        check(ClientModelManager.inFlightCompressedBytesForTest() == beforeCompressed
            && ClientModelManager.inFlightPixelsForTest() == beforePixels,
            "B3b the stale pending upload releases its lease exactly once");
        ClientModelManager.clearBuildQueuesForTest();
    }

    /**
     * Exercise the actual registry. MinecraftHost skips only the platform call without a Minecraft instance.
     * In particular, a probe that returns true for the first texture would never create any binding to retire.
     */
    private static void registeredTextureOwnership() {
        int before = ModelTextureRegistry.size();
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest(null);
        ResourceLocation ready = submitTextures("bindings_ready", textures("a.png", "b.png"), Collections.emptyMap());
        check(ClientModelManager.isModelPublished(ready) && ModelTextureRegistry.size() == before + 2,
            "a committed target keeps both registrations after the build closes");
        ModelTextureRegistry.releaseTexture(ModelIdUtil.getSubModelId(ready, "a.png"));
        ModelTextureRegistry.releaseTexture(ModelIdUtil.getSubModelId(ready, "b.png"));
        check(ModelTextureRegistry.size() == before, "the target releases the adopted registrations");

        AtomicInteger failures = new AtomicInteger();
        Map<String, BufferedImage> failSecond = new LinkedHashMap<>() {
            @Override
            public BufferedImage get(Object key) {
                if ("b.png".equals(key) && ModelTextureRegistry.size() == before + 1) {
                    failures.incrementAndGet();
                    throw new IllegalStateException("fixture failure after first registration");
                }
                return null;
            }
        };
        ResourceLocation failed = submitTextures("bindings_sync", textures("a.png", "b.png"), failSecond);
        check(failures.get() == 1 && ClientModelManager.isGeometryFailed(failed)
            && ModelTextureRegistry.size() == before, "synchronous failure retires the first binding");

        ResourceLocation partial = registerFirstTexture("bindings_partial", before);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> false);
        ClientModelManager.tick();
        check(ClientModelManager.isGeometryFailed(partial) && ModelTextureRegistry.size() == before,
            "a failed later tick retires the first binding");
        ClientModelManager.installTextureUploadProbeForTest(null);

        ResourceLocation stale = registerFirstTexture("bindings_stale", before);
        ClientModelManager.parkGeometryForTest(model("bindings_stale", 1));
        ClientModelManager.tick();
        check(ModelTextureRegistry.size() == before && ClientModelManager.pendingGeometryForTest(stale),
            "a stale batch retires its partial upload and leaves the new payload pending");

        ResourceLocation same = registerFirstTexture("bindings_replaced", before);
        ResourceLocation replaced = ModelIdUtil.getSubModelId(same, "a.png");
        ClientModelManager.parkGeometryForTest(model("bindings_replaced", 1));
        ModelTextureRegistry.register(replaced, new OuterFileTexture(tinyBytes()));
        ClientModelManager.tick();
        check(ModelTextureRegistry.size() == before + 1 && ClientModelManager.pendingTextureUploadsForTest() == 0,
            "discarding the old batch leaves another registration at the same id intact");
        ModelTextureRegistry.releaseTexture(replaced);
        check(ModelTextureRegistry.size() == before, "only the replacement owner retires the replacement");

        registerFirstTexture("default", before);
        ClientModelManager.clearBuildQueuesForTest();
        check(ModelTextureRegistry.size() == before, "queue cancellation does not pin an unpublished default texture");
    }

    /** ModelRenderTargetCache.java:587-604. Only a wholly published batch can replace the catalog texture ids. */
    private static void replacementTextureCommit(boolean success) {
        String path = "replacement_commit_" + success;
        var id = id(path);
        var geometry = Map.of("main", tinyBytes(), "projectile_arrow", tinyBytes(), "vehicle_boat", tinyBytes());
        var catalog = new ModelData(path, Type.FOLDER, geometry,
            textures("skin.png", "projectile_arrow_red.png", "vehicle_boat_blue.png"), Map.of());
        ClientModelManager.registerAll(catalog, "o:" + path, false, true);
        var oldArrow = List.of(ModelIdUtil.getSubModelId(id, "projectile_arrow_red.png"));
        var oldBoat = List.of(ModelIdUtil.getSubModelId(id, "vehicle_boat_blue.png"));
        String arrow = "projectile_arrow_base_texture_0.png";
        String boat = "vehicle_boat_base_texture_0.png";
        var textures = textures(arrow, boat, "skin.png");
        textures.put(arrow, fakePngHeader(LARGE_EDGE, LARGE_EDGE));
        textures.put(boat, fakePngHeader(LARGE_EDGE, LARGE_EDGE));
        var reopened = new ModelData(path, Type.FOLDER, geometry, textures, Map.of());
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((base, name) -> success || !"skin.png".equals(name));
        ClientModelManager.parkGeometryForTest(reopened);
        ClientModelManager.enqueueCompletedBuildForTest(ClientModelManager.reserveBuiltModelForTest(
            id, textures, Map.of(), reopened, ClientModelManager.currentGeneration(), 1L, 1L));
        ClientModelManager.tick();
        ClientModelManager.tick();
        check(ClientModelManager.pendingTextureUploadsForTest() == 1 && !ClientModelManager.isModelPublished(id)
            && oldArrow.equals(ClientModelManager.PROJECTILE_TEXTURE_IDS.get(id))
            && oldBoat.equals(ClientModelManager.VEHICLE_TEXTURE_IDS.get(id)),
            "a partial upload never advertises the reopened replacement names");
        tickUntilUploadsDrained(8, path);
        check(ClientModelManager.isModelPublished(id) == success && ClientModelManager.isGeometryFailed(id) != success,
            "replacement texture batch reaches the expected terminal state");
        check((success ? List.of(ModelIdUtil.getSubModelId(id, arrow)) : oldArrow)
            .equals(ClientModelManager.PROJECTILE_TEXTURE_IDS.get(id))
            && (success ? List.of(ModelIdUtil.getSubModelId(id, boat)) : oldBoat)
                .equals(ClientModelManager.VEHICLE_TEXTURE_IDS.get(id)),
            "only a successful final upload changes both replacement texture indices");
    }

    private static ResourceLocation registerFirstTexture(String name, int before) {
        Map<String, byte[]> skins = new LinkedHashMap<>();
        skins.put("a.png", fakePngHeader(LARGE_EDGE, LARGE_EDGE));
        skins.put("b.png", fakePngHeader(LARGE_EDGE, LARGE_EDGE));
        ResourceLocation modelId = submitTextures(name, skins, Collections.emptyMap());
        ClientModelManager.tick();
        check(ClientModelManager.pendingTextureUploadsForTest() == 1 && ModelTextureRegistry.size() == before + 1,
            name + " owns its first real registration across ticks");
        return modelId;
    }

    private static ResourceLocation submitTextures(String name, Map<String, byte[]> skins,
        Map<String, BufferedImage> decoded) {
        ModelData data = new ModelData(name, Type.FOLDER, Collections.emptyMap(), skins, Collections.emptyMap());
        ResourceLocation modelId = id(name);
        ClientModelManager.parkGeometryForTest(data);
        Object built = ClientModelManager.reserveBuiltModelForTest(
            modelId, skins, decoded, data, ClientModelManager.currentGeneration(), 1L, 1L);
        ClientModelManager.enqueueCompletedBuildForTest(built);
        ClientModelManager.tick();
        return modelId;
    }

    private static void preparePublishHooks() {
        ClientModelManager.installMainGeometryPresentForTest(key -> true);
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
    }

    private static ModelData model(String name, int textureCount) {
        Map<String, byte[]> textures = new LinkedHashMap<>();
        if (textureCount >= 2) {
            textures.put("a.png", tinyBytes());
            textures.put("b.png", tinyBytes());
        } else if (textureCount == 1) {
            textures.put("skin.png", tinyBytes());
        }
        return new ModelData(name, Type.FOLDER, Collections.emptyMap(), textures, Collections.emptyMap());
    }

    /** A payload that can pass ensureGeometry's non-empty geometry check before the headless main-geometry hook. */
    private static ModelData buildableModel(String name) {
        Map<String, byte[]> geometry = new LinkedHashMap<>();
        geometry.put("main", new byte[] { 1 });
        Map<String, byte[]> textures = new LinkedHashMap<>();
        textures.put("skin.png", tinyBytes());
        return new ModelData(name, Type.FOLDER, geometry, textures, Collections.emptyMap());
    }

    private static Map<String, byte[]> textures(String... keys) {
        Map<String, byte[]> map = new LinkedHashMap<>();
        for (String key : keys) map.put(key, tinyBytes());
        return map;
    }

    private static Map<String, BufferedImage> largeImages(String... keys) {
        Map<String, BufferedImage> map = new LinkedHashMap<>();
        for (String key : keys) {
            map.put(key, new BufferedImage(LARGE_EDGE, LARGE_EDGE, BufferedImage.TYPE_INT_ARGB));
        }
        return map;
    }

    private static byte[] tinyBytes() {
        return new byte[] { 1, 2, 3, 4 };
    }

    private static ResourceLocation id(String name) {
        return new ResourceLocation(ysmu.MODID, name);
    }

    /**
     * Runs real client ticks until the queued uploads are gone, with a hard bound. The per-tick texture budget is
     * production policy, so a fixture that expects one tick to clear a model with several 4M-pixel textures is wrong;
     * this helper keeps the terminal assertions while respecting that policy.
     */
    private static int tickUntilUploadsDrained(int maxTicks, String label) {
        int ticks = 0;
        while (ClientModelManager.pendingTextureUploadsForTest() > 0) {
            if (ticks >= maxTicks) {
                throw new AssertionError(
                    label + ": upload queue still has " + ClientModelManager.pendingTextureUploadsForTest()
                        + " model(s) after " + ticks + " ticks");
            }
            ClientModelManager.tick();
            ticks++;
        }
        return ticks;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10_000L, TimeUnit.MILLISECONDS)) {
                throw new AssertionError("timed out waiting for the fixture latch");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread()
                .interrupt();
            throw new AssertionError("interrupted while waiting for the fixture latch");
        }
    }

    private static void join(Thread thread) {
        try {
            thread.join(10_000L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread()
                .interrupt();
            throw new AssertionError("interrupted while joining the upload thread");
        }
        if (thread.isAlive()) {
            throw new AssertionError("the upload thread did not finish");
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }

    private static final DirectExecutor DIRECT_EXECUTOR = new DirectExecutor();

    /** Runs loader tasks inline so the urgent-path fixture does not need a background thread. */
    private static final class DirectExecutor extends AbstractExecutorService {

        private volatile boolean shutdown;

        @Override
        public void execute(Runnable command) {
            command.run();
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            return new ArrayList<>();
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return shutdown;
        }
    }
}
