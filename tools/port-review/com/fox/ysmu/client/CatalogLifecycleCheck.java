package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import javax.annotation.Nullable;
import javax.imageio.ImageIO;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.audio.YSMSoundManager;
import com.fox.ysmu.client.sync.LocalModelLoader;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.nativebridge.NativeImages;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.nativebridge.NativeWebpFallbackCheck;
import com.fox.ysmu.util.Md5Utils;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import rip.ysm.imagestream.webp.WebpDecoder;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YSMClientCache;
import rip.ysm.security.YsmCrypt;

/**
 * Review B2 regression fixture for the cache generation and ownership paths. It covers:
 *
 * <ul>
 * <li>a catalog reload from an ended round must not publish, fail or clear a replacement round's in-flight marker;</li>
 * <li>a rejected reload submission is terminal for that connection instead of being retried every frame, and it does
 * not affect the next round;</li>
 * <li>a lazy reload failure after the sync round completed drops the unreadable cache entry so the next round sees a
 * miss, without sending a request from the finished round;</li>
 * <li>a stale geometry build does not clear a replacement round's request marker;</li>
 * <li>a never-displayed client-local model can be rebuilt after a disconnect without inheriting a remote payload that
 * used the same id;</li>
 * <li>a local registration that started before a remote sync is discarded even if it finishes afterwards.</li>
 * </ul>
 *
 * <p>No Minecraft client or GL context is started. Catalog reloads use the fixture's executor and loader function;
 * geometry builds are captured by a queueing model loader so nothing needs a texture manager.
 */
public final class CatalogLifecycleCheck {

    private static final int FORMAT = 32;
    private static final long WAIT_MS = 5_000L;

    private static final Map<ResourceLocation, Plan> PLANS = new ConcurrentHashMap<>();
    private static final ConcurrentLinkedQueue<Runnable> CLIENT_TASKS = new ConcurrentLinkedQueue<>();
    private static final QueueingExecutor BUILDS = new QueueingExecutor();
    private static final ExecutorService RELOADS = Executors.newFixedThreadPool(2);
    private static final AtomicInteger SENT_PAYLOADS = new AtomicInteger();
    private static final Path WORK = Path.of("config", "ysmu", "cache");

    private static Method installTransport;
    private static Method localClientKey;
    private static Method installLocalFence;
    private static Constructor<?> builtModelConstructor;
    private static Method publishBuiltModelChecked;
    private static byte[] localClientKeyBytes;

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("CATALOG_LIFECYCLE_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.out.println("CATALOG_LIFECYCLE_RESULT pass=" + passed + " fail=1");
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        deleteTree(WORK);
        ServerModelManager.OPEN_YSM_SERVER_KEY = key(7);
        resolveSeams();
        // Initialize Log4j on the fixture's main thread: the new per-reload profile logs from the reload worker,
        // and a first-time Log4j class scan there can exceed the fixture's completion timeout.
        ysmu.LOG.info("YSMU catalog lifecycle fixture starting");
        installTestTransport();
        ClientModelManager.installModelLoaderForTest(BUILDS);
        ClientModelManager.installCatalogReloadHooksForTest(CatalogLifecycleCheck::runPlan, RELOADS);
        localClientKeyBytes = (byte[]) localClientKey.invoke(null);
        check(localClientKeyBytes != null, "B2 local client key is available");

        staleSuccessKeepsReplacementMarker();
        staleFailureDoesNotPolluteReplacement();
        sameRoundReplacement("success");
        sameRoundReplacement("null");
        sameRoundReplacement("throw");
        samePathRewriteSkipsInvalidation();
        cacheDeleteFailureStillClearsAssociations();
        sameIdentityRepairRetriesOnce();
        waitingFramesReadFileIdentityOnce();
        rejectedSubmissionIsTerminal();
        lazyReloadFailureInvalidatesCache();
        binaryProfileGating();
        passed += NativeWebpFallbackCheck.run();
        String previousImageProbe = System.getProperty("ysmu.perf.imageProbe");
        System.setProperty("ysmu.perf.imageProbe", "true");
        try {
            catalogReloadProfilePhases();
        } finally {
            if (previousImageProbe == null) {
                System.clearProperty("ysmu.perf.imageProbe");
            } else {
                System.setProperty("ysmu.perf.imageProbe", previousImageProbe);
            }
        }
        staleBuildKeepsReplacementRequestMarker();
        localModelRebuildsAfterReconnect();
        remoteSameNameIsNotInherited();
        localRegistrationBoundToItsGeneration();
        localRegistrationTraceStages();
        verifiedLocalDirectoryReuse();
        rawCacheReadBindsGeneration();
        rawCacheReadBindsRepresentation();
        localLegacyRegistration();
        checkRealTargetWebpParity();

        ClientModelManager.installCatalogReloadHooksForTest(null, null);
        ClientModelManager.installModelLoaderForTest(null);
        ClientModelManager.installRawCacheReadFenceForTest(null);
        ClientModelManager.installCacheFileDeleterForTest(null);
        installLocalFence.invoke(null, new Object[] { null });
        RELOADS.shutdownNow();
    }

    /**
     * Local-only validation: decrypt the real AK_Rosmontis client cache and compare the native VP8L→PNG pixels with
     * the Java decoder. Skips when the developer's run/client cache is absent, so CI remains self-contained.
     */
    private static void checkRealTargetWebpParity() throws Exception {
        Path repo = Path.of(System.getenv().getOrDefault("YSMU_REPO",
            Path.of("..", "..")
                .toAbsolutePath()
                .normalize()
                .toString()));
        Path keyFile = repo.resolve("run/client/config/ysmu/cache/server_index");
        Path cacheDir = repo.resolve("run/client/config/ysmu/cache/client/0");
        if (!Files.isRegularFile(keyFile) || !Files.isDirectory(cacheDir)) {
            System.out.println("SKIP real target WebP parity: local client cache is unavailable");
            return;
        }
        JsonObject root = new JsonParser().parse(Files.readString(keyFile, StandardCharsets.UTF_8))
            .getAsJsonObject();
        byte[] key = Base64.getDecoder()
            .decode(root.get("server_key")
                .getAsString());
        byte[] previous = ServerModelManager.OPEN_YSM_SERVER_KEY;
        ServerModelManager.OPEN_YSM_SERVER_KEY = key;
        try {
            int textures = 0;
            int compared = 0;
            try (var files = Files.list(cacheDir)) {
                for (Path file : files.toList()) {
                    if (!Files.isRegularFile(file)) continue;
                    byte[] clear = OpenYsmModelSyncClient.readClientCacheToClearBytes(Files.readAllBytes(file));
                    if (clear == null) continue;
                    RawYsmModel raw;
                    try (YSMBinaryDeserializer deserializer = new YSMBinaryDeserializer(clear, 32)) {
                        raw = deserializer.deserializeKeepOpen();
                        deserializer.parseYSMFooter(raw);
                    } catch (Exception ignored) {
                        continue;
                    }
                    if (raw == null || raw.mainEntity == null) continue;
                    String name = raw.properties == null ? null : raw.properties.stableModelId;
                    if (name == null || !name.contains("Rosmontis")) {
                        if (raw.metadata == null || raw.metadata.name == null
                            || !raw.metadata.name.contains("Rosmontis")) {
                            continue;
                        }
                    }
                    List<RawYsmModel.RawTexture> all = new ArrayList<>(raw.mainEntity.textures.values());
                    if (raw.projectiles != null) {
                        for (RawYsmModel.RawSubEntity sub : raw.projectiles.values()) {
                            all.addAll(sub.textures.values());
                        }
                    }
                    if (raw.vehicles != null) {
                        for (RawYsmModel.RawSubEntity sub : raw.vehicles.values()) {
                            all.addAll(sub.textures.values());
                        }
                    }
                    for (RawYsmModel.RawTexture texture : all) {
                        if (texture.imageFormat != 4 || texture.data == null) continue;
                        textures++;
                        byte[] png = NativeImages.encodeWebpAsPng(texture.data, 2);
                        if (png == null) continue;
                        BufferedImage javaImage = new WebpDecoder().read(texture.data);
                        int width = javaImage.getWidth();
                        int height = javaImage.getHeight();
                        int[] javaPixels = javaImage.getRGB(0, 0, width, height, null, 0, width);
                        int[] nativePixels = NativeImages.decodePng(png);
                        check(
                            nativePixels != null && nativePixels.length == javaPixels.length + 2,
                            "real target WebP PNG decodes natively");
                        check(
                            nativePixels[0] == width && nativePixels[1] == height,
                            "real target WebP dimensions match");
                        for (int pixel = 0; pixel < javaPixels.length; pixel++) {
                            if (nativePixels[pixel + 2] != javaPixels[pixel]) {
                                throw new AssertionError(
                                    "real target WebP pixel mismatch at " + (pixel % width) + "," + (pixel / width)
                                        + ": java=" + Integer.toHexString(javaPixels[pixel]) + " native="
                                        + Integer.toHexString(nativePixels[pixel + 2]));
                            }
                        }
                        compared++;
                    }
                    break;
                }
            }
            System.out.println("TARGET_WEBP_PARITY textures=" + textures + " compared=" + compared);
            if (textures == 0) {
                System.out.println("SKIP real target WebP parity: AK_Rosmontis is not in this cache");
                return;
            }
            check(compared == textures, "every real target lossless WebP texture was compared");
        } finally {
            ServerModelManager.OPEN_YSM_SERVER_KEY = previous;
        }
    }

    /** A's success after B took ownership must neither publish nor remove B's in-flight marker. */
    private static void staleSuccessKeepsReplacementMarker() throws Exception {
        reset("reload_stale_success");
        ResourceLocation id = id("reload_stale_success");
        ModelData a = model("reload_stale_success", "a_only");
        ModelData b = model("reload_stale_success", "b_only");
        Plan planA = plan(a, false);
        PLANS.put(id, planA);
        registerRemote(id, a);
        remember(id, "0/stale_success");
        ClientModelManager.markCatalogContentReloadable(id);

        ClientModelManager.ensureGeometry(id);
        await(planA.entered, "B2 stale success: A started");

        ClientModelManager.clearConnectionState();
        Plan planB = plan(b, false);
        PLANS.put(id, planB);
        registerRemote(id, b);
        remember(id, "0/stale_success_b");
        ClientModelManager.markCatalogContentReloadable(id);
        ClientModelManager.ensureGeometry(id);
        await(planB.entered, "B2 stale success: B started");

        int completedBefore = ClientModelManager.catalogReloadCompletedForTest();
        planA.release.countDown();
        waitUntil(() -> ClientModelManager.catalogReloadCompletedForTest() > completedBefore,
            "B2 stale success: A's reload task finished");
        check(ClientModelManager.catalogContentForTest(id) == null,
            "B2 stale success: the ended round does not publish content");
        check(ClientModelManager.catalogReloadInFlightForTest(id),
            "B2 stale success: A's cleanup keeps B's in-flight marker");
        int callsAfterA = planB.calls.get();
        ClientModelManager.ensureGeometry(id);
        Thread.sleep(100L);
        check(planB.calls.get() == callsAfterA, "B2 stale success: B is not read twice");

        planB.release.countDown();
        waitUntil(() -> ClientModelManager.catalogContentForTest(id) == b, "B2 stale success: B publishes");
        check(!ClientModelManager.catalogReloadInFlightForTest(id), "B2 stale success: B releases its marker");
        check(!ClientModelManager.catalogReloadFailedForTest(id), "B2 stale success: no failure is recorded");
        check(planB.calls.get() == 1, "B2 stale success: B was read exactly once");
        ClientModelManager.ensureGeometry(id);
        check(ClientModelManager.pendingGeometryForTest(id),
            "B2 stale success: the published content can proceed to a build");
    }

    /** A's null/throw must not add a failure while B owns the same id. */
    private static void staleFailureDoesNotPolluteReplacement() throws Exception {
        staleFailureCase("reload_stale_throw", true, false);
        staleFailureCase("reload_stale_null", false, true);
    }

    private static void staleFailureCase(String name, boolean throwFailure, boolean returnNull) throws Exception {
        reset(name);
        ResourceLocation id = id(name);
        ModelData a = model(name, "a_only");
        ModelData b = model(name, "b_only");
        Plan planA = plan(a, throwFailure);
        if (returnNull) {
            planA.result = null;
        }
        PLANS.put(id, planA);
        registerRemote(id, a);
        remember(id, "0/" + name);
        ClientModelManager.markCatalogContentReloadable(id);
        ClientModelManager.ensureGeometry(id);
        await(planA.entered, "B2 " + name + ": A started");

        ClientModelManager.clearConnectionState();
        Plan planB = plan(b, false);
        PLANS.put(id, planB);
        registerRemote(id, b);
        remember(id, "0/" + name + "_b");
        ClientModelManager.markCatalogContentReloadable(id);
        ClientModelManager.ensureGeometry(id);
        await(planB.entered, "B2 " + name + ": B started");

        int completedBefore = ClientModelManager.catalogReloadCompletedForTest();
        planA.release.countDown();
        waitUntil(() -> ClientModelManager.catalogReloadCompletedForTest() > completedBefore,
            "B2 " + name + ": A's reload task finished");
        check(!ClientModelManager.catalogReloadFailedForTest(id),
            "B2 " + name + ": A's failure/null does not enter B's failure set");
        check(ClientModelManager.catalogReloadInFlightForTest(id),
            "B2 " + name + ": A's cleanup keeps B's in-flight marker");

        planB.release.countDown();
        waitUntil(() -> ClientModelManager.catalogContentForTest(id) == b, "B2 " + name + ": B publishes");
        check(!ClientModelManager.catalogReloadFailedForTest(id), "B2 " + name + ": B publishes without a failure");
    }

    /** Submission rejection must be contained, terminal for this round and harmless to the next round. */
    private static void rejectedSubmissionIsTerminal() throws Exception {
        reset("reload_rejected");
        ResourceLocation id = id("reload_rejected");
        ModelData a = model("reload_rejected", "a_only");
        ModelData b = model("reload_rejected", "b_only");
        Plan planA = plan(a, false);
        PLANS.put(id, planA);
        registerRemote(id, a);
        remember(id, "0/reload_rejected");
        ClientModelManager.markCatalogContentReloadable(id);

        SwitchableExecutor rejecting = new SwitchableExecutor(RELOADS);
        rejecting.reject = true;
        ClientModelManager.installCatalogReloadHooksForTest(CatalogLifecycleCheck::runPlan, rejecting);
        boolean threw = false;
        try {
            ClientModelManager.ensureGeometry(id);
        } catch (RuntimeException failure) {
            threw = true;
        }
        check(!threw, "B2 rejected: ensureGeometry contains the rejection");
        check(!ClientModelManager.catalogReloadInFlightForTest(id), "B2 rejected: the marker is released");
        check(ClientModelManager.catalogReloadFailedForTest(id),
            "B2 rejected: rejection is terminal for this connection");
        check(ClientModelManager.ensureGeometry(id), "B2 rejected: the next frame stops waiting");
        int calls = planA.calls.get();
        for (int i = 0; i < 4; i++) {
            ClientModelManager.ensureGeometry(id);
        }
        Thread.sleep(100L);
        check(planA.calls.get() == calls, "B2 rejected: no per-frame resubmission");

        rejecting.reject = false;
        ClientModelManager.clearConnectionState();
        Plan planB = plan(b, false);
        PLANS.put(id, planB);
        registerRemote(id, b);
        remember(id, "0/reload_rejected_b");
        ClientModelManager.markCatalogContentReloadable(id);
        ClientModelManager.ensureGeometry(id);
        await(planB.entered, "B2 rejected: B starts after the rejected round ended");
        planB.release.countDown();
        waitUntil(() -> ClientModelManager.catalogContentForTest(id) == b, "B2 rejected: B publishes");
        check(planA.calls.get() == 0, "B2 rejected: the rejected task never ran");
    }

    /** A lazy reload failure after the round completed drops the unreadable entry for the next round. */
    private static void lazyReloadFailureInvalidatesCache() throws Exception {
        reset("reload_invalidate");
        ResourceLocation id = id("reload_invalidate");
        ModelData data = model("reload_invalidate", "a_only");
        Path cacheFile = WORK.resolve("client").resolve("0").resolve("catalog_lifecycle_fixture.bin");
        Files.createDirectories(cacheFile.getParent());
        Files.write(cacheFile, new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9 });
        registerRemote(id, data);
        ClientModelManager.rememberOpenYsmModelCache(id, "0/catalog_lifecycle_fixture.bin", false);
        ClientModelManager.markCatalogContentReloadable(id);
        check(ClientModelManager.hasReloadableClientCache(id),
            "B2 invalidate: the fixture cache association resolves to the main id");

        Plan planA = plan(null, true);
        PLANS.put(id, planA);
        int completedBefore = ClientModelManager.catalogReloadCompletedForTest();
        ClientModelManager.ensureGeometry(id);
        await(planA.entered, "B2 invalidate: the reload started");
        planA.release.countDown();
        waitUntil(() -> ClientModelManager.catalogReloadCompletedForTest() > completedBefore,
            "B2 invalidate: the reload task finished");
        ClientModelManager.CatalogReloadProfileSnapshot failedProfile = ClientModelManager
            .lastCatalogReloadProfileForTest();
        check(failedProfile != null, "B2 profile: a failed reload records a profile");
        check("fail".equals(failedProfile.result()), "B2 profile: the failure result is reported");
        check("unknown".equals(failedProfile.source()), "B2 profile: a test loader reports no cache source");
        check(failedProfile.readNanos() == -1L && failedProfile.decryptNanos() == -1L,
            "B2 profile: an uninstrumented test read leaves read/decrypt at -1");
        check(failedProfile.deserializeNanos() == -1L && failedProfile.bridgeNanos() == -1L,
            "B2 profile: an uninstrumented test bridge leaves deserialize/bridge at -1");
        check(failedProfile.queueNanos() >= 0L && failedProfile.publishNanos() >= 0L,
            "B2 profile: queue and publish are still measured");
        check(failedProfile.totalNanos() == stageSum(failedProfile),
            "B2 profile: failed total equals the sum of its measured stages");
        check(ClientModelManager.catalogReloadFailedForTest(id), "B2 invalidate: failure is recorded");
        check(!Files.exists(cacheFile), "B2 invalidate: the unreadable cache entry is deleted");
        check(!ClientModelManager.hasReloadableClientCache(id), "B2 invalidate: the file association is dropped");
        int calls = planA.calls.get();
        int sent = SENT_PAYLOADS.get();
        for (int i = 0; i < 4; i++) {
            ClientModelManager.ensureGeometry(id);
        }
        Thread.sleep(100L);
        check(planA.calls.get() == calls, "B2 invalidate: a failed entry is not retried every frame");
        check(SENT_PAYLOADS.get() == sent, "B2 invalidate: no request is sent from the finished round");
    }

    /** The per-model binary profile is opt-in; enable it for the fixture that asserts its phases. */
    private static void catalogReloadProfilePhases() throws Exception {
        YSMBinaryDeserializer.installProfileTraceForTest(true);
        try {
            catalogReloadProfilePhasesTraced();
        } finally {
            YSMBinaryDeserializer.installProfileTraceForTest(null);
        }
    }

    /** A real OpenYSM cache re-read must report every phase and have total equal to the sum of those phases. */
    private static void catalogReloadProfilePhasesTraced() throws Exception {
        reset("reload_profile_success");
        String name = "reload_profile_success";
        ResourceLocation id = id(name);
        String path = registerLocalCatalogueModel(name, hash(151), hash(152), localPayload());
        ClientModelManager.rememberOpenYsmModelCache(id, path, true);
        ClientModelManager.markCatalogContentReloadable(id);
        ClientModelManager.installCatalogReloadHooksForTest(null, RELOADS);

        int completedBefore = ClientModelManager.catalogReloadCompletedForTest();
        ClientModelManager.ensureGeometry(id);
        waitUntil(() -> ClientModelManager.catalogReloadCompletedForTest() > completedBefore,
            "B2 profile: the real reload finished");
        waitUntil(() -> ClientModelManager.catalogHasContentForTest(id),
            "B2 profile: the real reload published content");

        ClientModelManager.CatalogReloadProfileSnapshot profile = ClientModelManager
            .lastCatalogReloadProfileForTest();
        check(profile != null, "B2 profile: a successful reload records a profile");
        check("ok".equals(profile.result()), "B2 profile: the success result is reported");
        check("openysm".equals(profile.source()), "B2 profile: the OpenYSM source is reported");
        check(profile.queueNanos() >= 0L, "B2 profile: queue time is measured");
        check(profile.identityNanos() >= 0L, "B2 profile: identity time is measured");
        check(profile.readNanos() >= 0L, "B2 profile: cache read time is measured");
        check(profile.decryptNanos() >= 0L, "B2 profile: decrypt time is measured");
        check(profile.deserializeNanos() >= 0L, "B2 profile: deserialization time is measured");
        check(profile.bridgeNanos() >= 0L, "B2 profile: bridge time is measured");
        check(profile.publishNanos() >= 0L, "B2 profile: publish time is measured");
        check(profile.bytes() > 0L, "B2 profile: the cache byte count is recorded");
        check(profile.totalNanos() == stageSum(profile), "B2 profile: success total equals the sum of its stages");

        YSMBinaryDeserializer.DeserializeProfileSnapshot binary = YSMBinaryDeserializer.lastProfileForTest();
        check(binary != null, "B2 binary profile: the real OpenYSM re-read records a deserialize profile");
        check(binary.bytes > 0, "B2 binary profile: input bytes are recorded");
        check(binary.format == FORMAT, "B2 binary profile: the sync format is recorded");
        check(binary.totalNanos >= 0L, "B2 binary profile: total time is measured");
        check(
            binary.stageSumNanos() == binary.totalNanos,
            "B2 binary profile: total equals the sum of its phases");
        NativeImages.ImageDiagnostics.Snapshot imageProfile = NativeImages.ImageDiagnostics.lastProfileForTest();
        if (imageProfile != null) {
            check(imageProfile.images > 0, "B2 image profile: at least one image was validated");
            check(imageProfile.totalNanos >= 0L, "B2 image profile: total image time is measured");
            boolean pngSample = false;
            for (NativeImages.ImageDiagnostics.Sample sample : imageProfile.samples) {
                if (sample.encoding == 2) {
                    pngSample = true;
                    String shape = sample.describeShape();
                    check(
                        shape.startsWith("chunks=") && shape.contains("IHDR") && shape.contains("crc=ok"),
                        "B2 image profile: PNG chunk summary is complete");
                    break;
                }
            }
            check(pngSample, "B2 image profile: the PNG fixture texture is recorded");
        } else {
            check(
                !NativeLoader.moduleUsable("model"),
                "B2 image profile: the native model path records a profile");
        }

        reset("reload_profile_fail");
        ResourceLocation failedId = id("reload_profile_fail");
        // readBoundCache checks the bound identity before attempting the instance read. A made-up
        // filename only exercises the invalid-name path, not a missing file for a valid identity.
        String missing = YSMClientCache.generateCacheFileName(hash(153), hash(154), localClientKeyBytes);
        check(missing != null && !Files.exists(WORK.resolve("client").resolve("0").resolve(missing)),
            "B2 profile: valid cache identity has no file");
        ClientModelManager.rememberOpenYsmModelCache(failedId, "0/" + missing, true);
        ClientModelManager.markCatalogContentReloadable(failedId);
        ClientModelManager.installCatalogReloadHooksForTest(null, RELOADS);
        int failedBefore = ClientModelManager.catalogReloadCompletedForTest();
        ClientModelManager.ensureGeometry(failedId);
        waitUntil(() -> ClientModelManager.catalogReloadCompletedForTest() > failedBefore,
            "B2 profile: the failing real reload finished");
        ClientModelManager.CatalogReloadProfileSnapshot failure = ClientModelManager
            .lastCatalogReloadProfileForTest();
        check(failure != null && "fail".equals(failure.result()), "B2 profile: a real failure is reported as fail");
        check("openysm".equals(failure.source()), "B2 profile: the failing real reload keeps its cache source");
        check(failure.readNanos() >= 0L && failure.bytes() == -1L && failure.decryptNanos() == -1L,
            "B2 profile: missing file measures a failed lookup without bytes or decryption");
        check(failure.deserializeNanos() == -1L && failure.bridgeNanos() == -1L,
            "B2 profile: a missing cache file leaves deserialize/bridge at -1");
        check(failure.queueNanos() >= 0L && failure.publishNanos() >= 0L,
            "B2 profile: a real failure still measures queue and publish");
        check(failure.totalNanos() == stageSum(failure),
            "B2 profile: failure total equals the sum of its measured stages");
    }

    private static long stageSum(ClientModelManager.CatalogReloadProfileSnapshot profile) {
        long total = 0L;
        long[] stages = { profile.queueNanos(), profile.identityNanos(), profile.readNanos(), profile.decryptNanos(),
            profile.deserializeNanos(), profile.bridgeNanos(), profile.publishNanos() };
        for (long stage : stages) {
            if (stage >= 0L) {
                total += stage;
            }
        }
        return total;
    }

    /**
     * P2-05: the per-model binary profile and its INFO line are opt-in. With the detail switch off a real decode only
     * updates the lightweight counters and leaves the detail snapshot alone; with it on the same payload records every
     * phase and a snapshot whose phases add up to the total.
     */
    private static void binaryProfileGating() throws Exception {
        byte[] payload = localPayload();
        YSMBinaryDeserializer.DeserializeProfileSnapshot before = YSMBinaryDeserializer.lastProfileForTest();
        YSMBinaryDeserializer.installProfileTraceForTest(false);
        try {
            YSMBinaryDeserializer.DeserializeSummary summaryBefore = YSMBinaryDeserializer.summary();
            RawYsmModel model;
            try (YSMBinaryDeserializer deserializer = new YSMBinaryDeserializer(payload, FORMAT)) {
                model = deserializer.deserialize();
            }
            check(model != null, "B2 binary profile: the payload still deserializes with the detail switch off");
            check(YSMBinaryDeserializer.lastProfileForTest() == before,
                "B2 binary profile: the detail switch off records no snapshot");
            YSMBinaryDeserializer.DeserializeSummary summaryAfter = YSMBinaryDeserializer.summary();
            check(summaryAfter.decodes() == summaryBefore.decodes() + 1L,
                "B2 binary profile: the light summary still counts the decode");
            check(summaryAfter.bytes() == summaryBefore.bytes() + payload.length,
                "B2 binary profile: the light summary counts the input bytes");
            check(summaryAfter.totalNanos() >= summaryBefore.totalNanos(),
                "B2 binary profile: the light summary accumulates the total time");
        } finally {
            YSMBinaryDeserializer.installProfileTraceForTest(null);
        }

        YSMBinaryDeserializer.installProfileTraceForTest(true);
        try {
            try (YSMBinaryDeserializer deserializer = new YSMBinaryDeserializer(payload, FORMAT)) {
                check(deserializer.deserialize() != null,
                    "B2 binary profile: the detail switch on still deserializes the payload");
            }
        } finally {
            YSMBinaryDeserializer.installProfileTraceForTest(null);
        }
        YSMBinaryDeserializer.DeserializeProfileSnapshot detail = YSMBinaryDeserializer.lastProfileForTest();
        check(detail != null && detail != before, "B2 binary profile: the detail switch on records a new snapshot");
        check(detail.bytes == payload.length, "B2 binary profile: the detail snapshot records the input bytes");
        check(detail.format == FORMAT, "B2 binary profile: the detail snapshot records the sync format");
        check(detail.totalNanos >= 0L && detail.stageSumNanos() == detail.totalNanos,
            "B2 binary profile: the detail snapshot total equals the sum of its phases");
    }

    /** A stale build's cleanup must not remove the replacement round's geometry request marker. */
    private static void staleBuildKeepsReplacementRequestMarker() throws Exception {
        reset("build_stale");
        ResourceLocation id = id("build_stale");
        ModelData a = model("build_stale", "a_only");
        ModelData b = model("build_stale", "b_only");
        long generationA = ClientModelManager.currentGeneration();
        ClientModelManager.registerAll(a, "o:build_stale_a", false, true);
        ClientModelManager.ensureGeometry(id);
        check(Long.valueOf(generationA).equals(ClientModelManager.geometryRequestGenerationForTest(id)),
            "B2 build: the first request carries A's generation");

        ClientModelManager.clearConnectionState();
        long generationB = ClientModelManager.currentGeneration();
        ClientModelManager.registerAll(b, "o:build_stale_b", false, true);
        ClientModelManager.ensureGeometry(id);
        check(Long.valueOf(generationB).equals(ClientModelManager.geometryRequestGenerationForTest(id)),
            "B2 build: B's request marker replaces A's");

        Object staleBuilt = builtModelConstructor.newInstance(id, new ArrayList<>(), new LinkedHashMap<>(),
            new LinkedHashMap<>(), new LinkedHashMap<>(), a, generationA);
        invoke(publishBuiltModelChecked, null, staleBuilt);
        check(Long.valueOf(generationB).equals(ClientModelManager.geometryRequestGenerationForTest(id)),
            "B2 build: A's stale cleanup keeps B's request marker");
    }

    /** A local model that was never drawn survives a disconnect and rebuilds from its own client cache. */
    private static void localModelRebuildsAfterReconnect() throws Exception {
        reset("local_pack/rebuild");
        String name = "local_pack/rebuild";
        ResourceLocation id = id(name);
        long h1 = hash(101);
        long h2 = hash(102);
        registerLocalCatalogueModel(name, h1, h2, localPayload());
        int registered = registerLocal();
        check(registered == 1, "B2 local: the local model registers from cache/client/0");
        check(ClientModelManager.isModelAvailable(id), "B2 local: the registered model is available");
        check(!ClientModelManager.pendingGeometryForTest(id), "B2 local: the model was never displayed");
        drainClientTasks();

        ClientModelManager.clearConnectionState();
        check(ClientModelManager.hasReloadableClientCache(id),
            "B2 local: the local cache association survives the disconnect");
        check(ClientModelManager.isModelAvailable(id), "B2 local: the lazy reload keeps it available");

        ClientModelManager.installCatalogReloadHooksForTest(null, RELOADS);
        ClientModelManager.ensureGeometry(id);
        waitUntil(() -> ClientModelManager.catalogHasContentForTest(id),
            "B2 local: the model is rebuilt from its own cache after the reconnect");
        ModelData rebuilt = ClientModelManager.catalogContentForTest(id);
        check(hasGeometry(rebuilt, "main"), "B2 local: the rebuilt content is the local model");
        check(!hasGeometry(rebuilt, "remote_only"), "B2 local: the rebuilt content is not a remote payload");
        ClientModelManager.ensureGeometry(id);
        check(ClientModelManager.pendingGeometryForTest(id), "B2 local: the rebuilt content can be built");
    }

    /** A remote payload for a local id must be withdrawn at disconnect, not reused as the local model. */
    private static void remoteSameNameIsNotInherited() throws Exception {
        reset("local_shared");
        String name = "local_shared";
        ResourceLocation id = id(name);
        long h1 = hash(111);
        long h2 = hash(112);
        registerLocalCatalogueModel(name, h1, h2, localPayload());
        check(registerLocal() == 1, "B2 shared: the local version registers first");
        drainClientTasks();
        check(ClientModelManager.matchesLocalCatalog(id), "B2 shared: the process catalog matches the local payload");
        long oldGeneration = ClientModelManager.currentGeneration();

        // The server then delivers a model with the same id and a different payload.
        var remoteLocation = CatalogLocation.parse("global:Remote/local_shared.YsM");
        ClientModelManager.registerAll(model(name, "remote_only"), "o:local_shared_remote", false, true, remoteLocation);
        ClientModelManager.rememberOpenYsmModelCache(id, "remote_folder/remote_payload", false);
        ClientModelManager.markCatalogContentReloadable(id);
        check(ClientModelManager.isModelRegisteredByConnection(id),
            "B2 shared: the remote payload owns the id while connected");
        check(remoteLocation.equals(ModelIdentities.location(id)) && !ClientModelManager.matchesLocalCatalog(id),
            "B2 shared: a remote payload replaces ownership and public address together");

        ClientModelManager.clearConnectionState();
        check(ModelIdentities.location(id) == null && !ClientModelManager.matchesLocalCatalog(id),
            "B2 shared: a stale render-table entry cannot count as a local catalog after disconnect");
        check(LocalModelLoader.registerLocalModels(oldGeneration)[0] == 0,
            "B2 shared: a queued local batch cannot adopt a new connection's generation");
        check(!ClientModelManager.hasReloadableClientCache(id),
            "B2 shared: the remote file association is not kept for the local id");
        check(!ClientModelManager.isModelAvailable(id),
            "B2 shared: the local model becomes re-registerable instead of inheriting the remote payload");
        check(ClientModelManager.ensureGeometry(id), "B2 shared: no reload is scheduled without a local association");
        check(!ClientModelManager.pendingGeometryForTest(id) && ClientModelManager.catalogContentForTest(id) == null,
            "B2 shared: the remote content is not published as local content");

        int sharedRegistered = registerLocal();
        check(sharedRegistered == 1, "B2 shared: LocalModelLoader re-registers the local version");
        drainClientTasks();
        check(ClientModelManager.matchesLocalCatalog(id) && !remoteLocation.equals(ModelIdentities.location(id)),
            "B2 shared: registration restores local ownership without an old remote address");
        ClientModelManager.installCatalogReloadHooksForTest(null, RELOADS);
        ClientModelManager.ensureGeometry(id);
        waitUntil(() -> ClientModelManager.catalogHasContentForTest(id),
            "B2 shared: the re-registered local model reloads");
        ModelData rebuilt = ClientModelManager.catalogContentForTest(id);
        check(hasGeometry(rebuilt, "main") && !hasGeometry(rebuilt, "remote_only"),
            "B2 shared: the rebuilt content is the local version");
    }

    /** A legacy-only disk member is loaded locally even with neither a network password nor an OpenYSM entry. */
    private static void localLegacyRegistration() throws Exception {
        String name = "local_legacy_only";
        reset(name);
        var id = id(name);
        EncryptTools.createRandomPassword();
        var source = model(name, "main");
        byte[] bytes = EncryptTools.assembleEncryptModels(source);
        String file = Md5Utils.md5Hex(bytes);
        var info = source.getInfo();
        info.setMd5(file);
        var path = WORK.resolve("server").resolve(file);
        Files.createDirectories(path.getParent());
        Files.write(path, bytes);
        ServerModelManager.registerModel(name, info, null, ServerModelManager.CUSTOM.resolve("Mixed.ysm"),
            ServerModelManager.CUSTOM);
        check(!ServerModelManager.OPEN_YSM_SYNC_INFO.containsKey(name),
            "LOCAL legacy: the fixture has no OpenYSM entry");
        registerLocal();
        check(ClientModelManager.matchesLocalCatalog(id) && ClientModelManager.hasReloadableClientCache(id)
            && !ClientModelManager.catalogHasContentForTest(id), "LOCAL legacy: reloadable registration");
        check(CatalogLocation.parse("local:Mixed.ysm").equals(ModelIdentities.location(id)),
            "LOCAL legacy: preserve the full published address");
        var main = ModelIdUtil.getMainId(id);
        var rebuilt = ClientModelManager.loadLegacyModelData(main);
        check(rebuilt != null && name.equals(rebuilt.getModelId()) && hasGeometry(rebuilt, "main"),
            "LOCAL legacy: reopens its own model without remote credentials");
        check(ClientModelManager.loadRawModelFromCache(main) == null,
            "LOCAL legacy: silent containers are never submitted to the OpenYSM audio reader");
        try {
            ClientModelAccess.update(List.of(name), List.of(), false);
            check(ClientModelManager.loadLegacyModelData(main) != null,
                "LOCAL legacy: a selection lock still permits runtime content");
            ClientModelAccess.update(List.of(name), List.of(), true);
            check(ClientModelManager.loadLegacyModelData(main) == null,
                "LOCAL legacy: strict runtime denial also covers lazy reads");
            ClientModelAccess.update(List.of(name), List.of(name), true);
            check(ClientModelManager.loadLegacyModelData(main) != null,
                "LOCAL legacy: a grant allows the same retained file again");
        } finally {
            ClientModelAccess.clear();
        }
        var replacement = model(name, "new_only");
        ClientModelManager.registerAll(replacement, "o:local_legacy_replaced", false, false);
        check(!ClientModelManager.hasReloadableClientCache(main) && ClientModelManager.loadLegacyModelData(main) == null,
            "LOCAL legacy: replacement detaches the old file before a new binding arrives");
        var audioPath = seedLocalClientCache(hash(139), hash(140), localPayload());
        ClientModelManager.rememberOpenYsmModelCache(id, audioPath, true);
        var sounds = new RawYsmModel();
        sounds.modelId = name;
        sounds.soundFiles.put("probe", new RawYsmModel.RawDataFile("probe", new byte[] { 1, 2, 3 }));
        YSMSoundManager.cacheModelSounds(main, sounds);
        check(YSMSoundManager.getSoundFiles().containsKey(main + "::probe"),
            "LOCAL legacy: the temporary OpenYSM representation has prepared sound");
        var position = ServerModelManager.registeredLocation(name);
        ClientModelManager.registerAll(rebuilt, "l:" + file, false, false, position);
        ClientModelManager.rememberLegacyModelCache(id, file, true);
        ClientModelManager.markCatalogContentReloadable(rebuilt);
        check(!YSMSoundManager.getSoundFiles().containsKey(main + "::probe")
            && ClientModelManager.loadRawModelFromCache(main) == null
            && ClientModelManager.loadLegacyModelData(main) != null,
            "LOCAL legacy: a silent replacement retires OpenYSM audio and reopens its own bytes");
        ClientModelManager.clearConnectionState();
        check(ClientModelManager.loadLegacyModelData(main) != null,
            "LOCAL legacy: the process's own cache remains readable after disconnect");
        Files.write(path, new byte[] { 1, 2, 3 });
        check(ClientModelManager.loadLegacyModelData(main) == null, "LOCAL legacy: changed bytes rejected");
    }

    /** A local task that started before a remote round must not publish after it. */
    private static void localRegistrationBoundToItsGeneration() throws Exception {
        reset("local_fence");
        String name = "local_fence";
        ResourceLocation id = id(name);
        long h1 = hash(121);
        long h2 = hash(122);
        byte[] payload = localPayload();
        registerLocalCatalogueModel(name, h1, h2, payload);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        installLocalFence.invoke(null, (Runnable) () -> {
            entered.countDown();
            await(release, "B2 fence: release");
        });
        OpenYsmSyncInfo info = new OpenYsmSyncInfo(name, "server_cache_" + name, h1, h2, FORMAT, false);
        Thread local = new Thread(() -> OpenYsmModelSyncClient.tryRegisterLocalModelFromClientCache(info),
            "catalog-lifecycle-local");
        local.setDaemon(true);
        local.start();
        await(entered, "B2 fence: the local registration started");

        ClientModelManager.clearConnectionState();
        ModelData remote = model(name, "remote_only");
        ClientModelManager.registerAll(remote, "o:local_fence_remote", false, true);
        release.countDown();
        local.join(WAIT_MS);
        check(!local.isAlive(), "B2 fence: the local registration completed");
        drainClientTasks();
        check(ClientModelManager.catalogContentForTest(id) == remote,
            "B2 fence: the stale local task does not override the remote catalog");
        check(ClientModelManager.isModelRegisteredByConnection(id),
            "B2 fence: the remote payload keeps ownership of the shared id");

        installLocalFence.invoke(null, new Object[] { null });
    }

    /**
     * The opt-in registration trace measures the local cache-hit path (verify/decrypt/parse/bridge/sidecar/publish)
     * and records whether the generation fence or a connection-owned payload dropped the publish. With the switch off
     * the same registration must still succeed and must produce no trace object.
     */
    private static void localRegistrationTraceStages() throws Exception {
        reset("local_trace");
        String name = "local_trace";
        registerLocalCatalogueModel(name, hash(141), hash(142), localPayload());

        ClientPerfTimeline.installPerfTraceForTest(true);
        ClientPerfTimeline.clearRegistrationTracesForTest();
        try {
            int registered = registerLocal();
            check(registered >= 1, "B2 trace: the local loader reports registrations");
            check(ClientModelManager.hasModelContent(id(name)), "B2 trace: the traced model has client content");
            ClientPerfTimeline.RegistrationTrace trace = ClientPerfTimeline.registrationTraceForTest(name);
            check(trace != null, "B2 trace: the cache-hit registration is traced");
            check("cache".equals(trace.path), "B2 trace: the verified client cache path is used");
            check(trace.cacheVerifyNanos >= 0L, "B2 trace: cache verification is measured");
            check(trace.decryptNanos >= 0L, "B2 trace: cache decryption is measured");
            check(trace.parseOpenNanos >= 0L, "B2 trace: the parser open is measured");
            check(trace.deserializeNanos >= 0L, "B2 trace: binary deserialization is measured");
            check(trace.footerNanos >= 0L, "B2 trace: footer parsing is measured");
            check(trace.bridgeNanos >= 0L, "B2 trace: the bridge to ModelData is measured");
            check(trace.sidecarNanos >= 0L, "B2 trace: the catalog sidecar write is measured");
            check(trace.queueWaitNanos >= 0L, "B2 trace: the client-task queue wait is measured");
            check(trace.publishNanos >= 0L, "B2 trace: the client-thread publish is measured");
            check(trace.registerAllNanos >= 0L, "B2 trace: registerAll is measured on the client thread");
            check(trace.generation >= 0L && trace.generation == trace.publishGeneration,
                "B2 trace: the captured and published generations match");
            check(!trace.generationStale, "B2 trace: the publish was not fenced by a newer generation");
            check(!trace.connectionOverridden, "B2 trace: no server payload claimed the shared id");
            check("registered".equals(trace.outcome), "B2 trace: the queued publish registered the model");
            check(trace.totalNanos >= trace.deserializeNanos, "B2 trace: the total covers the parse");
        } finally {
            ClientPerfTimeline.installPerfTraceForTest(null);
        }

        ClientPerfTimeline.RegistrationTrace traced = ClientPerfTimeline.registrationTraceForTest(name);
        check(traced != null, "B2 trace: the traced record survives the switch being turned off");
        ClientPerfTimeline.clearRegistrationTracesForTest();
        ClientPerfTimeline.installPerfTraceForTest(false);
        try {
            reset("local_trace_off");
            registerLocalCatalogueModel("local_trace_off", hash(143), hash(144), localPayload());
            check(registerLocal() >= 1, "B2 trace: the local loader still registers with tracing off");
            check(ClientModelManager.hasModelContent(id("local_trace_off")),
                "B2 trace: the untraced model has client content");
            check(ClientPerfTimeline.registrationTraceForTest("local_trace_off") == null,
                "B2 trace: no trace object is recorded while tracing is off");
        } finally {
            ClientPerfTimeline.installPerfTraceForTest(null);
        }
    }

    /** A directory hit cannot replace the backing cache, the generation fence, or the current model id. */
    private static void verifiedLocalDirectoryReuse() throws Exception {
        String source = "local_directory";
        String alias = "local_directory_alias";
        long h1 = hash(151);
        long h2 = hash(152);
        reset(source);
        byte[] payload = localPayload(true);
        String file = registerLocalCatalogueModel(source, h1, h2, payload);
        var sourceInfo = ServerModelManager.OPEN_YSM_SYNC_INFO.get(source);
        check(OpenYsmModelSyncClient.tryRegisterLocalModelFromClientCache(sourceInfo),
            "Directory: fixture first parses its verified file");
        drainClientTasks();
        Path catalog = WORK.resolve("client/catalog").resolve(String.format("%016x%016x.ysmc", h1, h2));
        Path backing = WORK.resolve("client").resolve(file);
        check(Files.size(catalog) > 0, "Directory: the complete registration published its directory");
        byte[] packet = Files.readAllBytes(backing);
        byte[] damaged = packet.clone();
        damaged[0] ^= 1;
        Files.write(backing, damaged);
        try {
            check(!OpenYsmModelSyncClient.tryRegisterLocalModelFromClientCache(sourceInfo),
                "Directory: a valid sidecar cannot mask same-size damage in the client file");
        } finally {
            Files.write(backing, packet);
        }

        ClientPerfTimeline.installPerfTraceForTest(true);
        try {
            registerLocalCatalogueModel(alias, h1, h2, payload);
            ResourceLocation id = id(alias);
            check(registerLocal() > 0, "Directory: re-register the same content under the current name");
            var hit = ClientPerfTimeline.registrationTraceForTest(alias);
            check(hit != null && "cache-sidecar".equals(hit.path) && "registered".equals(hit.outcome)
                && hit.cacheVerifyNanos >= 0L && hit.sidecarNanos >= 0L,
                "Directory: verified file and sidecar register together");
            check(hit.decryptNanos == -1L && hit.parseOpenNanos == -1L && hit.deserializeNanos == -1L
                && hit.footerNanos == -1L && hit.bridgeNanos == -1L && hit.serverReadNanos == -1L,
                "Directory: no complete decrypt, binary decode, bridge or server read on hit");
            check(ClientModelManager.matchesLocalCatalog(id) && ClientModelManager.hasReloadableClientCache(id)
                && !ClientModelManager.catalogHasContentForTest(id) && !ClientModelManager.isModelRegisteredByConnection(id),
                "Directory: the alias is a lazy local member, without a parked placeholder");
            check(ClientModelManager.PROJECTILE_MODEL_IDS.getOrDefault(id, List.of()).contains("arrow")
                && ClientModelManager.VEHICLE_MODEL_IDS.getOrDefault(id, List.of()).contains("boat"),
                "Directory: both replacement indexes survive registration before a draw");
            check(MolangScriptRegistry.functionScript(ModelIdUtil.getMainId(id), "pulse") != null,
                "Directory: the alias owns its function before geometry is requested");
            ClientModelManager.installCatalogReloadHooksForTest(null, RELOADS);
            ClientModelManager.ensureGeometry(id);
            waitUntil(() -> ClientModelManager.catalogHasContentForTest(id), "Directory: lazy read completes");
            var reopened = ClientModelManager.catalogContentForTest(id);
            check(hasGeometry(reopened, "main") && alias.equals(reopened.getModelId()),
                "Directory: lazy read uses the retained file and the alias id");

            Files.write(catalog, new byte[] { 1, 2, 3 });
            String repair = "local_directory_repair";
            registerLocalCatalogueModel(repair, h1, h2, payload);
            check(registerLocal() > 0, "Directory: unreadable directory falls back to the verified packet");
            var rebuilt = ClientPerfTimeline.registrationTraceForTest(repair);
            check(rebuilt != null && "cache".equals(rebuilt.path) && rebuilt.decryptNanos >= 0L
                && rebuilt.parseOpenNanos >= 0L && rebuilt.serverReadNanos == -1L && Files.size(catalog) > 3L,
                "Directory: local parse repairs the directory without a server read");

            String shared = "local_directory_shared";
            var sharedInfo = new OpenYsmSyncInfo(shared, "unused", h1, h2, FORMAT, false);
            ResourceLocation sharedId = id(shared);
            check(OpenYsmModelSyncClient.tryRegisterLocalModelFromClientCache(sharedInfo),
                "Directory: repaired directory queues local registration");
            ModelData remote = model(shared, "remote_only");
            ClientModelManager.registerAll(remote, "o:local_directory_remote", false, true);
            drainClientTasks();
            check(ClientModelManager.catalogContentForTest(sharedId) == remote
                && ClientModelManager.isModelRegisteredByConnection(sharedId)
                && !ClientModelManager.PROJECTILE_MODEL_IDS.containsKey(sharedId),
                "Directory: a remote owner wins before publication, including auxiliary indexes");
            String stale = "local_directory_stale";
            var staleInfo = new OpenYsmSyncInfo(stale, "unused", h1, h2, FORMAT, false);
            check(OpenYsmModelSyncClient.tryRegisterLocalModelFromClientCache(staleInfo),
                "Directory: a verified registration can outlive the requesting generation");
            ClientModelManager.clearConnectionState();
            drainClientTasks();
            check(!ClientModelManager.hasModelContent(id(stale))
                && !ClientModelManager.VEHICLE_MODEL_IDS.containsKey(id(stale)),
                "Directory: stale local publication cannot enter a newer generation");
        } finally {
            ClientPerfTimeline.installPerfTraceForTest(null);
            ClientPerfTimeline.clearRegistrationTracesForTest();
        }
    }

    /** A same-round replacement retires the old task before its success/null/throw can publish or invalidate. */
    private static void sameRoundReplacement(String mode) throws Exception {
        String name = "same_round_" + mode;
        reset(name);
        ResourceLocation id = id(name);
        ModelData a = model(name, "a_only");
        ModelData b = model(name, "b_only");
        Plan planA = plan("success".equals(mode) ? a : null, "throw".equals(mode));
        PLANS.put(id, planA);
        String pathA = seedCacheFile(name + "_a");
        bind(id, a, pathA, true);

        int completedBefore = ClientModelManager.catalogReloadCompletedForTest();
        ClientModelManager.ensureGeometry(id);
        await(planA.entered, "B2 same-round " + mode + ": A started");

        String pathB = seedCacheFile(name + "_b");
        bind(id, b, pathB, false);
        ResourceLocation alias = id(name + "_alias");
        bind(alias, model(alias.getResourcePath(), "b_only"), pathB, false);

        planA.release.countDown();
        waitUntil(() -> ClientModelManager.catalogReloadCompletedForTest() > completedBefore,
            "B2 same-round " + mode + ": A's reload task finished");

        check(ClientModelManager.catalogContentForTest(id) != a,
            "B2 same-round " + mode + ": the old result is not published");
        check(Files.exists(WORK.resolve("client").resolve(pathB)),
            "B2 same-round " + mode + ": the replacement file survives");
        check(ClientModelManager.hasReloadableClientCache(id)
            && ClientModelManager.hasReloadableClientCache(alias),
            "B2 same-round " + mode + ": the replacement and alias mappings survive");
        check(!ClientModelManager.catalogReloadFailedForTest(id),
            "B2 same-round " + mode + ": the old task does not mark the replacement failed");
    }

    /** A failed task must not delete a same-path file that was rewritten before it finished. */
    private static void samePathRewriteSkipsInvalidation() throws Exception {
        reset("same_path_rewrite");
        ResourceLocation id = id("same_path_rewrite");
        ModelData data = model("same_path_rewrite", "a_only");
        String path = seedCacheFile("same_path_rewrite");
        bind(id, data, path, true);
        Plan planA = plan(null, false);
        PLANS.put(id, planA);
        int completedBefore = ClientModelManager.catalogReloadCompletedForTest();
        ClientModelManager.ensureGeometry(id);
        await(planA.entered, "B2 rewrite: the reload started");

        Path file = WORK.resolve("client").resolve(path);
        var modified = Files.getLastModifiedTime(file);
        Files.write(file, new byte[] { 9, 8, 7 });
        Files.setLastModifiedTime(file, modified);
        planA.release.countDown();
        waitUntil(() -> ClientModelManager.catalogReloadCompletedForTest() > completedBefore,
            "B2 rewrite: the reload task finished");

        check(Files.exists(file) && Files.size(file) == 3L,
            "B2 rewrite: an equal-length rewrite with a restored mtime is not deleted by the failed old read");
        check(ClientModelManager.hasReloadableClientCache(id),
            "B2 rewrite: the rewritten binding keeps its association");
        check(ClientModelManager.catalogReloadFailedForTest(id),
            "B2 rewrite: the failure is still recorded for this binding");
    }

    /** A deletion IOException must not skip the association cleanup or delete a newer copy. */
    private static void cacheDeleteFailureStillClearsAssociations() throws Exception {
        reset("delete_failure");
        ResourceLocation id = id("delete_failure");
        ModelData data = model("delete_failure", "a_only");
        String path = seedCacheFile("delete_failure");
        bind(id, data, path, true);
        Plan planA = plan(null, false);
        PLANS.put(id, planA);
        int completedBefore = ClientModelManager.catalogReloadCompletedForTest();
        ClientModelManager.ensureGeometry(id);
        await(planA.entered, "B2 delete failure: the reload started");

        Path file = WORK.resolve("client").resolve(path);
        ClientModelManager.installCacheFileDeleterForTest(candidate -> {
            throw new IOException("fixture injected delete failure");
        });
        planA.release.countDown();
        waitUntil(() -> ClientModelManager.catalogReloadCompletedForTest() > completedBefore,
            "B2 delete failure: the reload task finished");

        check(Files.exists(file), "B2 delete failure: the unreadable file is left when deletion throws");
        check(!ClientModelManager.hasReloadableClientCache(id),
            "B2 delete failure: old associations are still cleared");
        check(ClientModelManager.catalogReloadFailedForTest(id),
            "B2 delete failure: the failure is still recorded");
        ClientModelManager.installCacheFileDeleterForTest(null);
    }

    /** A rebind of the same content clears the failure and grants exactly one new read attempt. */
    private static void sameIdentityRepairRetriesOnce() throws Exception {
        reset("repair");
        ResourceLocation id = id("repair");
        ModelData data = model("repair", "a_only");
        String path = seedCacheFile("repair");
        bind(id, data, path, true);

        AtomicInteger attempts = new AtomicInteger();
        ClientModelManager.installCatalogReloadHooksForTest(
            key -> attempts.incrementAndGet() == 1 ? null : data,
            RELOADS);
        int completedBefore = ClientModelManager.catalogReloadCompletedForTest();
        ClientModelManager.ensureGeometry(id);
        waitUntil(() -> attempts.get() == 1
            && ClientModelManager.catalogReloadCompletedForTest() > completedBefore,
            "B2 repair: the first attempt failed");
        check(ClientModelManager.catalogReloadFailedForTest(id),
            "B2 repair: the first failure is marked");

        int attemptsAfterFailure = attempts.get();
        for (int i = 0; i < 4; i++) {
            ClientModelManager.ensureGeometry(id);
        }
        Thread.sleep(100L);
        check(attempts.get() == attemptsAfterFailure,
            "B2 repair: a failed binding without a rebind is not retried every frame");

        seedCacheFile("repair");
        bind(id, data, path, true);
        int attemptsBeforeRepair = attempts.get();
        ClientModelManager.ensureGeometry(id);
        waitUntil(() -> attempts.get() == attemptsBeforeRepair + 1
            && ClientModelManager.catalogContentForTest(id) == data,
            "B2 repair: the rebound file is read a second time");
        check(attempts.get() == 2, "B2 repair: exactly one new attempt is granted");
        check(!ClientModelManager.catalogReloadFailedForTest(id),
            "B2 repair: a successful rebind clears the failure");
    }

    /** While a reload is in flight, per-frame ensureGeometry calls must not re-stat/re-hash the cache file. */
    private static void waitingFramesReadFileIdentityOnce() throws Exception {
        reset("identity_once");
        ResourceLocation id = id("identity_once");
        ModelData data = model("identity_once", "a_only");
        String path = seedCacheFile("identity_once");
        bind(id, data, path, true);
        Plan plan = plan(data, false);
        PLANS.put(id, plan);

        int readsBefore = ClientModelManager.cacheFileIdentityReadsForTest();
        int completedBefore = ClientModelManager.catalogReloadCompletedForTest();
        ClientModelManager.ensureGeometry(id);
        await(plan.entered, "B2 identity: the reload started");
        int readsAfterStart = ClientModelManager.cacheFileIdentityReadsForTest();
        check(readsAfterStart == readsBefore + 1,
            "B2 identity: the loader captured the file identity once");
        for (int frame = 0; frame < 600; frame++) {
            ClientModelManager.ensureGeometry(id);
        }
        check(ClientModelManager.cacheFileIdentityReadsForTest() == readsAfterStart,
            "B2 identity: 600 waiting frames do not repeat file identity queries");

        plan.release.countDown();
        waitUntil(() -> ClientModelManager.catalogReloadCompletedForTest() > completedBefore,
            "B2 identity: the reload task finished");
        check(ClientModelManager.cacheFileIdentityReadsForTest() == readsAfterStart,
            "B2 identity: completion does not add another identity query");
    }

    private static void reset(String name) {
        PLANS.clear();
        CLIENT_TASKS.clear();
        ClientModelManager.clearConnectionState();
        ClientModelManager.installCatalogReloadHooksForTest(CatalogLifecycleCheck::runPlan, RELOADS);
        ClientModelManager.installRawCacheReadFenceForTest(null);
        try {
            installLocalFence.invoke(null, new Object[] { null });
        } catch (Exception ignored) {
            // the fixture reports the missing seam when it is actually used
        }
    }

    /** A cache read that started for the old connection must not return content into the new one. */
    private static void rawCacheReadBindsGeneration() throws Exception {
        reset("raw_cache");
        String name = "raw_cache";
        ResourceLocation id = id(name);
        long h1 = hash(131);
        long h2 = hash(132);
        String path = registerLocalCatalogueModel(name, h1, h2, localPayload());
        ClientModelManager.rememberOpenYsmModelCache(id, path, true);
        ResourceLocation mainId = ModelIdUtil.getMainId(id);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ClientModelManager.installRawCacheReadFenceForTest(() -> {
            entered.countDown();
            await(release, "B2 raw cache: release");
        });
        Object[] result = new Object[1];
        Thread reader = new Thread(() -> result[0] = ClientModelManager.loadRawModelFromCache(mainId),
            "catalog-lifecycle-raw-cache");
        reader.setDaemon(true);
        reader.start();
        await(entered, "B2 raw cache: the read started");

        ClientModelManager.clearConnectionState();
        release.countDown();
        reader.join(WAIT_MS);
        check(!reader.isAlive(), "B2 raw cache: the read completed");
        check(result[0] == null, "B2 raw cache: the stale read does not return content for the new connection");
        ClientModelManager.installRawCacheReadFenceForTest(null);
    }

    /** A same-id replacement can arrive without a disconnect, including one whose sound table is empty. */
    private static void rawCacheReadBindsRepresentation() throws Exception {
        String name = "raw_sound_replacement";
        reset(name);
        ResourceLocation id = id(name);
        ResourceLocation mainId = ModelIdUtil.getMainId(id);
        ResourceLocation other = ModelIdUtil.getMainId(id(name + "_other"));
        String path = seedLocalClientCache(hash(137), hash(138), localPayload());
        ModelData original = model(name, "old_only");
        bind(id, original, path, true);
        check(ClientModelManager.loadRawModelFromCache(mainId) != null, "sound cache baseline reads the first payload");
        var sounds = new RawYsmModel();
        sounds.modelId = name;
        sounds.soundFiles.put("probe", new RawYsmModel.RawDataFile("probe", new byte[] { 1, 2, 3 }));
        YSMSoundManager.cacheModelSounds(mainId, sounds);
        YSMSoundManager.cacheModelSounds(other, sounds);
        ClientModelManager.registerAll(original, "o:" + path, false, false);
        check(YSMSoundManager.getSoundFiles().containsKey(mainId + "::probe"),
            "identical content preserves the prepared sound");
        long generation = ClientModelManager.currentGeneration();
        ClientModelManager.installRawCacheReadFenceForTest(() -> registerRemote(id, model(name, "new_only")));
        try {
            check(ClientModelManager.loadRawModelFromCache(mainId) == null,
                "read started under the previous registration is discarded");
        } finally {
            ClientModelManager.installRawCacheReadFenceForTest(null);
        }
        check(generation == ClientModelManager.currentGeneration(), "replacement ran within one connection");
        check(!YSMSoundManager.getSoundFiles().containsKey(mainId + "::probe")
            && YSMSoundManager.getSoundFiles().containsKey(other + "::probe"),
            "silent replacement retires only its own previous sounds");
        check(ClientModelManager.loadRawModelFromCache(mainId) == null,
            "a queued prefetch cannot use the superseded path before the new binding arrives");
        ClientModelManager.rememberOpenYsmModelCache(id, path, false);
        check(ClientModelManager.loadRawModelFromCache(mainId) != null,
            "the replacement can bind the existing cache file again");
    }

    private static void registerRemote(ResourceLocation id, ModelData data) {
        ClientModelManager.registerAll(data, "o:" + id.getResourcePath() + "_" + System.identityHashCode(data), false,
            true);
    }

    private static void bind(ResourceLocation id, ModelData data, String path, boolean local) {
        ClientModelManager.registerAll(data, "o:" + path, false, !local);
        ClientModelManager.rememberOpenYsmModelCache(id, path, local);
        ClientModelManager.markCatalogContentReloadable(id);
    }

    private static String seedCacheFile(String name) throws Exception {
        String path = "0/" + name;
        Path file = WORK.resolve("client").resolve(path);
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[] { 1, 2, 3 });
        return path;
    }

    private static void remember(ResourceLocation id, String path) {
        ClientModelManager.rememberOpenYsmModelCache(id, path, false);
        ClientModelManager.markCatalogContentReloadable(id);
    }

    private static Plan plan(ModelData result, boolean fail) {
        Plan plan = new Plan();
        plan.result = result;
        plan.fail = fail;
        return plan;
    }

    private static ModelData runPlan(ResourceLocation id) {
        Plan plan = PLANS.get(id);
        if (plan == null) {
            return null;
        }
        plan.calls.incrementAndGet();
        plan.entered.countDown();
        await(plan.release, "B2 plan release");
        try {
            if (plan.fail) {
                throw new IllegalStateException("fixture injected catalog reload failure");
            }
            return plan.result;
        } finally {
            plan.done.countDown();
        }
    }

    private static String registerLocalCatalogueModel(String name, long h1, long h2, byte[] payload) throws Exception {
        Path source = WORK.resolve("source").resolve(name);
        Files.createDirectories(source);
        ServerModelInfo info = new ServerModelInfo(Collections.singleton("skin.png"), Type.FOLDER);
        OpenYsmSyncInfo syncInfo = new OpenYsmSyncInfo(name, "server_cache_" + name, h1, h2, FORMAT, false);
        ServerModelManager.registerModel(name, info, syncInfo, source, ServerModelManager.CUSTOM);
        check(ServerModelManager.OPEN_YSM_SYNC_INFO.containsKey(name),
            "B2 local: " + name + " is part of the client catalogue");
        return seedLocalClientCache(h1, h2, payload);
    }

    private static String seedLocalClientCache(long h1, long h2, byte[] payload) throws Exception {
        byte[] serverKey = ServerModelManager.OPEN_YSM_SERVER_KEY;
        byte[] serverCache = YsmCrypt.encryptServerCache(payload, serverKey, h1, h2);
        YsmCrypt.TranscodeResult transcoded = YsmCrypt
            .transcodeServerDataToClientCacheWithClear(serverCache, serverKey, localClientKeyBytes, h1, h2);
        String fileName = YSMClientCache.generateCacheFileName(h1, h2, localClientKeyBytes);
        check(fileName != null, "B2 local: the client cache name derives from the local key");
        Path file = WORK.resolve("client").resolve("0").resolve(fileName);
        Files.createDirectories(file.getParent());
        Files.write(file, transcoded.clientCache());
        check(YSMClientCache.verifyFileContent(file.toFile(), h1, h2), "B2 local: the seeded local cache verifies");
        return "0/" + fileName;
    }

    private static int registerLocal() {
        int[] result = LocalModelLoader.registerLocalModels();
        drainClientTasks();
        return result[0];
    }

    private static byte[] localPayload() throws Exception {
        return localPayload(false);
    }

    private static byte[] localPayload(boolean auxiliary) throws Exception {
        Path fixture = Files.createTempDirectory("ysmu-catalog-lifecycle-");
        try {
            String geometry = "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":"
                + "{\"identifier\":\"geometry.lifecycle\",\"texture_width\":16,\"texture_height\":16},"
                + "\"bones\":[{\"name\":\"body\",\"pivot\":[0,0,0],\"cubes\":[{\"origin\":[-4,0,-2],"
                + "\"size\":[8,12,4],\"uv\":[0,0]}]}]}]}";
            Files.writeString(fixture.resolve("main.json"), geometry, StandardCharsets.UTF_8);
            Files.writeString(fixture.resolve("arm.json"), geometry, StandardCharsets.UTF_8);
            ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), "png",
                fixture.resolve("skin.png")
                    .toFile());
            RawYsmModel raw;
            try (YSMFolderDeserializer deserializer = new YSMFolderDeserializer(fixture)) {
                raw = deserializer.deserialize();
            }
            raw.modelId = "source";
            if (auxiliary) {
                raw.functionFiles.put("pulse.molang", new RawYsmModel.RawDataFile("pulse",
                    "return 2;".getBytes(StandardCharsets.UTF_8)));
                for (String match : List.of("arrow", "boat")) {
                    var replacement = new RawYsmModel.RawSubEntity();
                    replacement.identifier = match;
                    replacement.matchIds = new String[] { match };
                    replacement.model = raw.mainEntity.mainModel;
                    replacement.textures.putAll(raw.mainEntity.textures);
                    ("arrow".equals(match) ? raw.projectiles : raw.vehicles).put(match, replacement);
                }
            }
            try (YSMByteBuf buffer = YSMBinarySerializer.serialize(raw, FORMAT, true)) {
                return buffer.toArray();
            }
        } finally {
            deleteTree(fixture);
        }
    }

    private static ModelData model(String name, String marker) {
        Map<String, byte[]> geometry = new LinkedHashMap<>();
        geometry.put(marker, new byte[] { 1 });
        Map<String, byte[]> textures = new LinkedHashMap<>();
        textures.put("skin.png", new byte[] { 2 });
        return new ModelData(name, Type.FOLDER, geometry, textures, Collections.emptyMap());
    }

    /**
     * Whether a payload declares this geometry key. The OpenYSM binary channel bridges geometry through
     * {@link ModelData#getPreParsedGeometry()} (engine POJOs) and leaves the JSON map empty, while folder/legacy
     * payloads use {@link ModelData#getModel()}; a content assertion must accept both carriers.
     */
    private static boolean hasGeometry(@Nullable ModelData data, String key) {
        if (data == null || key == null) {
            return false;
        }
        return data.getModel()
            .containsKey(key) || data.getPreParsedGeometry()
                .containsKey(key);
    }

    private static void drainClientTasks() {
        Runnable task;
        while ((task = CLIENT_TASKS.poll()) != null) {
            task.run();
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, String label) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(5L);
        }
        throw new AssertionError(label + " (timed out)");
    }

    private static void await(CountDownLatch latch, String label) {
        try {
            if (!latch.await(WAIT_MS, TimeUnit.MILLISECONDS)) {
                throw new AssertionError(label + " (timed out)");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread()
                .interrupt();
            throw new AssertionError(label + " (interrupted)");
        }
    }

    private static void installTestTransport() throws Exception {
        installTransport.invoke(null, (Consumer<Runnable>) CLIENT_TASKS::add, (Consumer<byte[]>) payload -> {
            SENT_PAYLOADS.incrementAndGet();
        });
    }

    private static void resolveSeams() throws Exception {
        Class<?> sync = OpenYsmModelSyncClient.class;
        installTransport = sync.getDeclaredMethod("installTestTransportForTest", Consumer.class, Consumer.class);
        installTransport.setAccessible(true);
        localClientKey = sync.getDeclaredMethod("localClientKey");
        localClientKey.setAccessible(true);
        installLocalFence = sync.getDeclaredMethod("installLocalRegistrationFenceForTest", Runnable.class);
        installLocalFence.setAccessible(true);

        Class<?> built = Class.forName(ClientModelManager.class.getName() + "$BuiltModel");
        builtModelConstructor = built.getDeclaredConstructor(ResourceLocation.class, List.class, Map.class, Map.class,
            Map.class, ModelData.class, long.class);
        builtModelConstructor.setAccessible(true);
        publishBuiltModelChecked = ClientModelManager.class
            .getDeclaredMethod("publishBuiltModelChecked", built);
        publishBuiltModelChecked.setAccessible(true);
    }

    private static Object invoke(Method method, Object target, Object... args) throws Exception {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw wrapped;
        }
    }

    private static ResourceLocation id(String name) {
        return new ResourceLocation(ysmu.MODID, name);
    }

    private static long hash(int salt) {
        return 0x0b2c0de000000000L + salt;
    }

    private static byte[] key(int salt) {
        byte[] bytes = new byte[56];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i * 17 + salt);
        }
        return bytes;
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        passed++;
        System.out.println("PASS " + label);
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path item : paths.sorted(Comparator.reverseOrder())
                .toList()) {
                Files.deleteIfExists(item);
            }
        }
    }

    private static final class Plan {

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        volatile ModelData result;
        volatile boolean fail;
    }

    /** Captures geometry builds without running them; publishing needs GL and is not part of this check. */
    private static final class QueueingExecutor extends AbstractExecutorService {

        private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
        private volatile boolean shutdown;

        @Override
        public void execute(Runnable command) {
            if (shutdown) {
                throw new RejectedExecutionException("fixture loader is shut down");
            }
            tasks.add(command);
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            List<Runnable> drained = new ArrayList<>(tasks);
            tasks.clear();
            return drained;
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

    /** Lets one scenario reject submissions without replacing the shared reload pool. */
    private static final class SwitchableExecutor extends AbstractExecutorService {

        private final ExecutorService delegate;
        private volatile boolean reject;

        private SwitchableExecutor(ExecutorService delegate) {
            this.delegate = delegate;
        }

        @Override
        public void execute(Runnable command) {
            if (reject) {
                throw new RejectedExecutionException("fixture injected submission rejection");
            }
            delegate.execute(command);
        }

        @Override
        public void shutdown() {
            delegate.shutdown();
        }

        @Override
        public List<Runnable> shutdownNow() {
            return delegate.shutdownNow();
        }

        @Override
        public boolean isShutdown() {
            return delegate.isShutdown();
        }

        @Override
        public boolean isTerminated() {
            return delegate.isTerminated();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            return delegate.awaitTermination(timeout, unit);
        }
    }
}
