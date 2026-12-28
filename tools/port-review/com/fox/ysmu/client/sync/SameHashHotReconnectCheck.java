package com.fox.ysmu.client.sync;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import javax.imageio.ImageIO;

import net.minecraft.network.NetworkManager;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientPackRegistry;
import com.fox.ysmu.client.ClientPerfTimeline;
import com.fox.ysmu.client.ModelTargetRetention;
import com.fox.ysmu.client.SidecarReplacementFixture;
import com.fox.ysmu.client.audio.YSMSoundManager;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.SoundMediaGenerationCheck;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcModelExporter;
import com.fox.ysmu.model.resource.mxc.MxcPresentation.Kind;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.network.message.C2SCompleteFeedback17;
import com.fox.ysmu.network.message.C2SOpenYsmCacheRequest;
import com.fox.ysmu.network.message.CatalogAddressCodec;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.S2COpenYsmCacheFragment;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.ByteBufUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YSMClientCache;
import rip.ysm.security.YsmCrypt;

/**
 * Two logical IDs share one content hash. A cold round supplies just the catalog. The first geometry request
 * fetches the payload and the encrypted sidecar then serves a hot reconnect. The old sidecar path queued a single
 * client-thread callback for the canonical ID only, so the alias's pending slot never settled and the round never
 * completed. The fixture drives the real packet-03 grouping, cache-candidate scheduling, client registration queue
 * and per-ID settlement through a controllable client-task queue instead of calling helper predicates directly.
 *
 * <p>No Minecraft client or GL context is started. Client-thread work, payloads and completion feedback are routed
 * to the fixture through {@code installTestTransportForTest}, and cache files live under the fixture's own
 * {@code config/ysmu/cache} working directory.
 */
public final class SameHashHotReconnectCheck {

    private static final long FOLDER_HASH = 0x5a5a5a5a5a5a5a5aL;
    private static final String FOLDER_HEX = Long.toHexString(FOLDER_HASH);
    private static final int FORMAT = 32;
    private static final long SETTLE_TIMEOUT_MS = 15_000L;

    private static final ConcurrentLinkedQueue<Runnable> CLIENT_TASKS = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger PAYLOAD_REQUESTS = new AtomicInteger();
    private static final ConcurrentLinkedQueue<C2SOpenYsmCacheRequest> DEMANDS = new ConcurrentLinkedQueue<>();

    private static byte[] clearPayload;
    private static byte[] serverKey;
    private static byte[] clientKey;

    private static Method handlePacket03;
    private static Method handlePacket05;
    private static Method acceptOnDemandFragment;
    private static Method parseModel;
    private static Class<?> contextType;
    private static Constructor<?> contextConstructor;

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("SAME_HASH_HOT_RECONNECT_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.out.println("SAME_HASH_HOT_RECONNECT_RESULT pass=" + passed + " fail=1");
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        Path cacheRoot = Path.of("config", "ysmu", "cache");
        deleteTree(cacheRoot);
        serverKey = key(11);
        clientKey = key(29);
        ServerModelManager.OPEN_YSM_SERVER_KEY = key(7);
        clearPayload = buildClearPayload();
        resolveSeams();

        OpenYsmModelSyncClient.clearConnectionState();
        OpenYsmModelSyncClient.beginConnection(null);
        installTransport();

        requestBatches();
        emptyAndStalePacks();
        catalogTransferIdentities();
        invalidFragments();
        deliveredFragments();
        intrinsicDefaultRound();
        coldRegistrationWindow();
        mainColdThenHotRound();
        withdrawnCardRound();
        demandSoundRound();
        staleDemandRound();
        grantSubsetRound();
        aliasSelectionPrioritization();
        boundedRegistrationRound();
        rejectedRegistrationRound();
        singleIdFailureRound();
        staleRoundCallbackRound();
        corruptContentRecoveryRounds();
        wrongSidecarVersionFallsBack();
        largePayloadHotRound();
        replacementReplayRound();
        sharedCacheRounds(cacheRoot);
        check(DEMANDS.isEmpty(), "no unconsumed on-demand requests");

        OpenYsmModelSyncClient.clearTestTransportForTest();
    }

    private static void installTransport() {
        OpenYsmModelSyncClient.installTestTransportForTest(CLIENT_TASKS::add,
            payload -> PAYLOAD_REQUESTS.incrementAndGet(), DEMANDS::add);
    }

    private static void intrinsicDefaultRound() throws Exception {
        var fallback = new ResourceLocation(ysmu.MODID, "default");
        String before = ClientModelManager.previewContentKey(fallback);
        var group = new Group(hash(62), hash(63), "default", "ordinary_sibling");
        int completions = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completions);
        check(lastCompletion().total == 2 && lastCompletion().loaded == 2,
            "an intrinsic row settles without changing the catalog total");
        check(!OpenYsmModelSyncClient.isRemoteModel(fallback) && !ClientModelManager.hasReloadableClientCache(fallback)
            && (before == null ? ClientModelManager.previewContentKey(fallback) == null
                : before.equals(ClientModelManager.previewContentKey(fallback))),
            "the remote catalog cannot replace or bind a cache to the intrinsic default");
        check(OpenYsmModelSyncClient.isRemoteModel(new ResourceLocation(ysmu.MODID, "ordinary_sibling")),
            "a same-hash non-default sibling stays independently selectable");
    }

    private static void coldRegistrationWindow() throws Exception {
        var group = new Group(hash(64), hash(65), "cold_a", "cold_b", "cold_c", "cold_d", "cold_e", "cold_f");
        int completions = ClientPerfTimeline.syncCompletionCount();
        var packet = new FutureTask<Void>(() -> {
            receiveIndex(group);
            return null;
        });
        var thread = new Thread(packet, "packet03-cold-catalog");
        thread.setDaemon(true);
        thread.start();
        packet.get(SETTLE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        check(CLIENT_TASKS.size() <= 5, "packet 03 returns without waiting for more than four catalog callbacks");
        drainOneRound(completions);
        check(lastCompletion().loaded == group.declaredIds.length && lastCompletion().cacheHits == 0,
            "every cold alias settles after registration capacity returns");
        assertCatalogOnly(group, "cold window");
    }

    private static void withdrawnCardRound() throws Exception {
        var group = new Group(hash(182), hash(183), "withdrawn_card");
        int before = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(before);
        String name = group.canonical();
        var id = new ResourceLocation(ysmu.MODID, name);
        long transfer;
        var bytes = new byte[32];
        try (var binding = new ModelTargetRetention.Binding()) {
            binding.bind(id);
            check(OpenYsmModelSyncClient.requestModelCache(id, true), "visible card requests its cache");
            var request = DEMANDS.remove();
            ByteBuf wire = Unpooled.buffer();
            try {
                request.toBytes(wire);
                transfer = wire.readLong();
            } finally {
                wire.release();
            }
            deliver(group, name, transfer, bytes, 0, 16);
            check(DEMANDS.isEmpty(), "a partial cache with a visible card remains active");
        }
        OpenYsmModelSyncClient.tickOnDemandDownloads();
        OpenYsmModelSyncClient.tickOnDemandDownloads();
        var cancel = DEMANDS.remove();
        ByteBuf wire = Unpooled.buffer();
        try {
            cancel.toBytes(wire);
            var decoded = new C2SOpenYsmCacheRequest();
            decoded.fromBytes(wire);
            check(!wire.isReadable() && field(decoded.getClass(), "valid").getBoolean(decoded)
                && field(decoded.getClass(), "cancel").getBoolean(decoded)
                && field(decoded.getClass(), "transferId").getLong(decoded) == transfer,
                "withdrawal sends one cancellation for the original whole-cache transfer");
        } finally {
            wire.release();
        }
        deliver(group, name, transfer, bytes, 16, 32);
        check(DEMANDS.isEmpty() && CLIENT_TASKS.isEmpty(), "late fragment after a page change cannot publish");
        fetchOnDemand(group, name);
    }

    private static void staleDemandRound() throws Exception {
        var old = new Group(hash(66), hash(67), "late_demand");
        var replacement = new Group(hash(68), hash(69), old.canonical());
        int completions = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(old);
        drainOneRound(completions);
        Runnable stale = demandPublication(old, old.canonical());
        OpenYsmModelSyncClient.clearConnectionState();
        OpenYsmModelSyncClient.beginConnection(null);
        completions = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(replacement);
        drainOneRound(completions);
        stale.run();
        assertCatalogOnly(replacement, "delayed demand after reconnect");
        fetchOnDemand(replacement, replacement.canonical());
    }

    /** ModelRenderTargetLoader.java:442-446,561-564. Audio follows the consumer of the prepared target. */
    private static void demandSoundRound() throws Exception {
        var live = new Group(hash(1810), hash(1811), "audio_live");
        var closed = new Group(hash(1812), hash(1813), "audio_closed");
        var silent = new Group(hash(1814), hash(1815), "audio_silent");
        int completions = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(live, closed, silent);
        drainOneRound(completions);
        var audio = SoundMediaGenerationCheck.silenceFixture();
        var raw = buildRawFixture(1);
        raw.soundFiles.put("probe", new RawYsmModel.RawDataFile("", audio));
        byte[] withSound;
        try (var buffer = YSMBinarySerializer.serialize(raw, FORMAT, true)) {
            withSound = buffer.toArray();
        }
        var liveId = new ResourceLocation(ysmu.MODID, live.canonical());
        var closedId = new ResourceLocation(ysmu.MODID, closed.canonical());
        var silentId = new ResourceLocation(ysmu.MODID, silent.canonical());
        var liveMain = ModelIdUtil.getMainId(liveId);
        var closedMain = ModelIdUtil.getMainId(closedId);
        var silentMain = ModelIdUtil.getMainId(silentId);
        String liveKey = liveMain + "::probe";
        String closedKey = closedMain + "::probe";
        String silentKey = silentMain + "::probe";
        var lookup = YSMSoundManager.class.getDeclaredMethod("getSoundBytes", String.class);
        lookup.setAccessible(true);
        Runnable late;
        try (var binding = new ModelTargetRetention.Binding()) {
            binding.bind(liveId);
            Runnable publish = demandPublication(live, live.canonical(), withSound);
            check(!YSMSoundManager.getSoundFiles().containsKey(liveKey),
                "queued transfer has not published audio");
            publish.run();
            check(Arrays.equals(audio, YSMSoundManager.getSoundFiles().get(liveKey)),
                "live demand publishes the original sound with the target before playback");
            binding.bind(silentId);
            fetchOnDemand(silent, silent.canonical());
            for (int i = 0; i < 3; i++) {
                YSMSoundManager.prefetchModelSounds(silentMain);
                YSMSoundManager.prefetchModelSounds(liveMain);
            }
            var requests = (Set<?>) field(YSMSoundManager.class, "PREFETCHED").get(null);
            check(!requests.contains(silentMain) && !requests.contains(liveMain),
                "repeated explicit prefetch does not submit a full read for absent or ready sounds");
            check(invoke(lookup, null, silentKey) == null && Arrays.equals(audio, (byte[]) invoke(lookup, null, liveKey)),
                "a silent target has no sound and leaves the previous model available by exact key");
            binding.bind(closedId);
            late = demandPublication(closed, closed.canonical(), withSound);
        }
        late.run();
        check(!YSMSoundManager.getSoundFiles().containsKey(closedKey),
            "a closed preview keeps the catalog declaration without warming the media");
        check(invoke(lookup, null, closedMain + "::missing") == null
            && !YSMSoundManager.getSoundFiles().containsKey(closedKey),
            "an unknown sound does not open the model");
        byte[] direct = (byte[]) invoke(lookup, null, closedKey);
        check(Arrays.equals(audio, direct) && direct == invoke(lookup, null, closedKey),
            "direct playback opens an undrawn target once and reuses its own sound");
    }

    /** A/B one group: one requested model, then the sidecar hot reconnect must settle both logical IDs. */
    private static void mainColdThenHotRound() throws Exception {
        Group group = new Group(hash(1), hash(2), "model_a", "model_b");

        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        int requestsBefore = PAYLOAD_REQUESTS.get();
        receiveIndex(group);
        drainOneRound(completionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback cold = lastCompletion();
        check(cold.status == C2SCompleteFeedback17.STATUS_SUCCESS, "B1 cold round completes successfully");
        check(cold.loaded == 2, "B1 cold round registers both catalog rows (loaded=" + cold.loaded + ")");
        check(cold.downloaded == 0 && cold.cacheHits == 0, "B1 cold catalog does not transfer model data");
        check(PAYLOAD_REQUESTS.get() == requestsBefore && DEMANDS.isEmpty(),
            "B1 cold catalog sends neither packet 04 nor a demand request");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == 0 && CatalogSidecar.read(group.h1, group.h2) == null,
            "B1 cold catalog needs no parsed sidecar");
        assertCatalogOnly(group, "B1 cold");
        var alias = new ResourceLocation(ysmu.MODID, "model_b");
        var preview = new PreviewKey(alias.getResourcePath(), ClientModelManager.previewContentKey(alias));
        var advertised = new OpenYsmSyncInfo("model_b", "", group.h1, group.h2, FORMAT, false);
        check(preview.equals(PreviewKey.of("model_b", null, advertised))
            && DEMANDS.isEmpty() && PAYLOAD_REQUESTS.get() == requestsBefore,
            "B1 a cold alias can request its server preview without downloading model data");
        // Request the alias, not the canonical id. Its own grant and address must be used for the transfer.
        fetchOnDemand(group, "model_b");
        check(preview.signature().equals(ClientModelManager.previewContentKey(alias)),
            "B1 installing the model preserves the preview identity");
        check(CatalogSidecar.read(group.h1, group.h2) != null, "B1 demand writes the sidecar");
        var first = new ResourceLocation(ysmu.MODID, group.canonical());
        var previous = ModelIdentities.location(first);
        check(previous.value().equals("local:Mixed Case/model_a.MXC"), "cold address uses the remote local namespace");

        int hotCompletionsBefore = ClientPerfTimeline.syncCompletionCount();
        int hotRequestsBefore = PAYLOAD_REQUESTS.get();
        OpenYsmModelSyncClient.clearConnectionState();
        OpenYsmModelSyncClient.beginConnection(null);
        moved = true;
        receiveIndex(group);
        check(OpenYsmModelSyncClient.requestModelCache(alias, true) && DEMANDS.isEmpty(),
            "a visible model waits for the pending local cache probe without downloading again");
        drainOneRound(hotCompletionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback hot = lastCompletion();
        check(hot.status == C2SCompleteFeedback17.STATUS_SUCCESS,
            "B1 hot reconnect completes instead of waiting forever");
        check(hot.loaded == 2, "B1 hot reconnect registers both logical IDs (loaded=" + hot.loaded + ")");
        check(hot.downloaded == 0, "B1 hot reconnect requests no download");
        check(hot.cacheHits == 2, "B1 hot reconnect counts two logical cache hits");
        check(PAYLOAD_REQUESTS.get() == hotRequestsBefore && DEMANDS.isEmpty(),
            "B1 hot reconnect sends no transfer request");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == 1,
            "B1 hot reconnect reads the sidecar once per content group");
        assertIdsRegistered(group, "B1 hot");
        check(!ModelIdentities.positions().containsKey(previous)
            && ModelIdentities.location(first).value().equals("global:Moved/model_a.YsM"),
            "same-content hot reconnect replaces a moved public address");
        moved = false;
    }

    /**
     * ModelRenderTargetCache.java:164-175,210-219. Reusing the same target must keep its installed
     * materials and the outcome of animation admission. A disconnect drops that registration.
     */
    private static void replacementReplayRound() throws Exception {
        var group = new Group(hash(1820), hash(1821), "sidecar_live", "sidecar_other");
        var target = new ResourceLocation(ysmu.MODID, group.canonical());
        var alias = new ResourceLocation(ysmu.MODID, group.declaredIds[1]);
        var raw = buildRawFixture(1);
        for (String match : List.of("arrow", "boat")) {
            var sub = new RawYsmModel.RawSubEntity();
            sub.identifier = match;
            sub.matchIds = new String[] { match };
            sub.model = raw.mainEntity.mainModel;
            sub.textures.putAll(raw.mainEntity.textures);
            ("arrow".equals(match) ? raw.projectiles : raw.vehicles).put(match, sub);
        }
        // The MXC loader writes the sidecar from the named images before the v32 file is reopened.
        var original = RawYsmModelAdapter.toLegacyModelData(raw, group.canonical(), true);
        CatalogSidecar.write(group.h1, group.h2, original, List.of(), Map.of(), Map.of());
        try (var buffer = YSMBinarySerializer.serialize(raw, FORMAT, true)) {
            seedCacheAndSidecar(group, buffer.toArray());
        }
        int requests = PAYLOAD_REQUESTS.get();
        int completions = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completions);
        assertIdsRegistered(group, "initial replacement catalog");
        var named = List.copyOf(ClientModelManager.PROJECTILE_TEXTURE_IDS.get(target));
        var aliasNames = List.copyOf(ClientModelManager.PROJECTILE_TEXTURE_IDS.get(alias));
        check(named.size() == 1 && List.of("boat").equals(ClientModelManager.VEHICLE_MODEL_IDS.get(target)),
            "a fresh sidecar installs the declared replacement names");
        var uploads = SidecarReplacementFixture.reopen(target);
        var published = List.copyOf(ClientModelManager.PROJECTILE_TEXTURE_IDS.get(target));
        // ModelRenderTargetLoader.java:498-503. The missing domain rejects the requested target
        // when it is used. The catalog still declares the vehicle across a sidecar replay.
        var boat = ModelIdUtil.getSubModelId(target, "vehicle_boat");
        check(published.size() == 1 && !published.equals(named) && uploads.containsAll(published)
            && List.of("arrow").equals(ClientModelManager.PROJECTILE_MODEL_IDS.get(target))
            && List.of("boat").equals(ClientModelManager.VEHICLE_MODEL_IDS.get(target))
            && !ClientModelManager.prepareReplacement(target, boat, ClientModelManager.VEHICLE_MODEL_IDS.get(target), "boat"),
            "v32 publication installs the arrow texture and rejects a boat missing its default domain on use");
        try {
            moved = true;
            completions = ClientPerfTimeline.syncCompletionCount();
            receiveIndex(group);
            drainOneRound(completions);
            assertIdsRegistered(group, "same identity replacement replay");
            check(OpenYsmModelSyncClient.sidecarHitsForTest() == 1 && ClientModelManager.isModelReady(target)
                && published.equals(ClientModelManager.PROJECTILE_TEXTURE_IDS.get(target))
                && List.of("boat").equals(ClientModelManager.VEHICLE_MODEL_IDS.get(target))
                && !ClientModelManager.prepareReplacement(target, boat, ClientModelManager.VEHICLE_MODEL_IDS.get(target), "boat"),
                "replaying a moved sidecar leaves the installed texture and rejected target untouched");
            check(aliasNames.equals(ClientModelManager.PROJECTILE_TEXTURE_IDS.get(alias))
                && List.of("boat").equals(ClientModelManager.VEHICLE_MODEL_IDS.get(alias)),
                "another alias retains its independent catalog entries");
        } finally {
            moved = false;
        }
        ClientModelManager.clearConnectionState();
        OpenYsmModelSyncClient.beginConnection(null);
        completions = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completions);
        assertIdsRegistered(group, "replacement reconnect");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == 1 && !ClientModelManager.isModelPublished(target)
            && named.equals(ClientModelManager.PROJECTILE_TEXTURE_IDS.get(target))
            && List.of("boat").equals(ClientModelManager.VEHICLE_MODEL_IDS.get(target))
            && PAYLOAD_REQUESTS.get() == requests && DEMANDS.isEmpty(),
            "a real disconnect restores the fresh catalog declarations from disk without a download");
    }

    /** Only the first ID is granted: the second must not appear anywhere. */
    private static void grantSubsetRound() throws Exception {
        Group group = new Group(hash(3), hash(4), "grant_a", "grant_b");
        Group granted = new Group(group.h1, group.h2, "grant_a");

        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        int requestsBefore = PAYLOAD_REQUESTS.get();
        receiveIndex(granted);
        drainOneRound(completionsBefore);
        check(PAYLOAD_REQUESTS.get() == requestsBefore && DEMANDS.isEmpty(), "B1 granted subset starts cold");
        fetchOnDemand(granted, granted.canonical());
        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback.loaded == 1, "B1 subset registers only the granted ID (loaded=" + feedback.loaded + ")");
        check(feedback.total == 1, "B1 subset keeps the logical total at one");
        ResourceLocation grantedId = new ResourceLocation(ysmu.MODID, "grant_a");
        ResourceLocation withheldId = new ResourceLocation(ysmu.MODID, "grant_b");
        check(ClientModelManager.hasModelContent(grantedId), "B1 subset keeps granted content");
        check(!ClientModelManager.hasModelContent(withheldId), "B1 subset never registers the withheld alias");
        check(!OpenYsmModelSyncClient.requestModelCache(withheldId) && DEMANDS.isEmpty(),
            "B1 the withheld alias cannot request even the same content hash");
        check(ModelIdentities.location(withheldId) == null, "B1 a withheld alias has no command address");
        check(!ClientModelManager.hasReloadableClientCache(withheldId),
            "B1 subset never records a cache relation for the withheld alias");
    }

    /** Selecting an alias must mark the whole content group as the current player's group. */
    private static void aliasSelectionPrioritization() throws Exception {
        Group group = new Group(hash(5), hash(6), "prio_a", "prio_b");
        OpenYsmModelSyncClient.updateLocalPlayerSelection(new ResourceLocation(ysmu.MODID, "prio_b"));
        receiveIndex(group);
        check(OpenYsmModelSyncClient.localPlayerGroupSelectedForTest(group.h1, group.h2),
            "B1 selecting alias B prioritizes the group that owns it");
        OpenYsmModelSyncClient.updateLocalPlayerSelection(null);
        check(!OpenYsmModelSyncClient.localPlayerGroupSelectedForTest(group.h1, group.h2),
            "B1 clearing the local selection drops the group priority");

        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        drainOneRound(completionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback.loaded == 2, "B1 prioritized group still registers both IDs");
    }

    /** Five sidecar-hot groups: at most four registration tasks may wait for the client thread. */
    private static void boundedRegistrationRound() throws Exception {
        Group[] groups = new Group[5];
        for (int i = 0; i < groups.length; i++) {
            groups[i] = new Group(hash(10 + i), hash(30 + i), "bound_" + i + "_a", "bound_" + i + "_b");
            seedCacheAndSidecar(groups[i]);
        }

        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(groups);
        int maxPending = 0;
        long observeUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500L);
        while (System.nanoTime() < observeUntil) {
            maxPending = Math.max(maxPending, OpenYsmModelSyncClient.pendingRegistrationsForTest());
            Thread.sleep(5L);
        }
        check(maxPending > 0, "B1 sidecar hot registrations actually queue for the client thread");
        check(maxPending <= 4, "B1 at most four registration tasks wait for the client thread (was " + maxPending + ")");
        drainOneRound(completionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback.loaded == 10, "B1 bounded round registers all ten logical IDs (loaded=" + feedback.loaded + ")");
        check(feedback.cacheHits == 10, "B1 bounded round counts ten logical sidecar hits");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == 5,
            "B1 bounded round reads one sidecar per content group (was "
                + OpenYsmModelSyncClient.sidecarHitsForTest() + ")");
        for (Group group : groups) {
            assertIdsRegistered(group, "B1 bounded");
        }
    }

    /** Two rejected client-thread tasks: each rejected ID must settle once and the round must still end. */
    private static void rejectedRegistrationRound() throws Exception {
        Group group = new Group(hash(20), hash(21), "reject_a", "reject_b");
        seedCacheAndSidecar(group);

        AtomicInteger dispatches = new AtomicInteger();
        OpenYsmModelSyncClient.installTestTransportForTest(task -> {
            int call = dispatches.incrementAndGet();
            if (call == 2 || call == 3) {
                throw new RuntimeException("fixture injected registration queue rejection");
            }
            CLIENT_TASKS.add(task);
        }, payload -> PAYLOAD_REQUESTS.incrementAndGet(), DEMANDS::add);
        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback != null && feedback.status == C2SCompleteFeedback17.STATUS_SUCCESS,
            "B1 rejected registration tasks still settle the round");
        check(feedback.loaded == 0, "B1 rejected IDs are not counted as loaded (loaded=" + feedback.loaded + ")");
        check(!ClientModelManager.hasModelContent(new ResourceLocation(ysmu.MODID, "reject_a")),
            "B1 rejected canonical ID is not registered");
        check(!ClientModelManager.hasModelContent(new ResourceLocation(ysmu.MODID, "reject_b")),
            "B1 rejected alias ID is not registered");
        check(OpenYsmModelSyncClient.activationFailures().size() == 2, "rejected alias and canonical both get cards");
        OpenYsmModelSyncClient.clearConnectionState();
        check(OpenYsmModelSyncClient.activationFailures().isEmpty(), "disconnect retires failed entries");
        installTransport();
    }

    /** One ID throws inside its client-thread task: it settles alone, the sibling still publishes. */
    private static void singleIdFailureRound() throws Exception {
        Group group = new Group(hash(22), hash(23), "fail_a", "fail_b");
        seedCacheAndSidecar(group);

        OpenYsmModelSyncClient.failRegistrationForTest("fail_b");
        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback != null && feedback.status == C2SCompleteFeedback17.STATUS_SUCCESS,
            "B1 one injected registration failure does not strand the round");
        check(feedback.loaded == 1, "B1 the sibling ID still registers (loaded=" + feedback.loaded + ")");
        ResourceLocation canonical = new ResourceLocation(ysmu.MODID, "fail_a");
        ResourceLocation failedAlias = new ResourceLocation(ysmu.MODID, "fail_b");
        check(ClientModelManager.hasModelContent(canonical), "B1 the working ID keeps its content");
        check(ClientModelManager.isModelAvailable(canonical), "B1 the working ID stays selectable");
        check(!ClientModelManager.hasModelContent(failedAlias), "B1 the failing alias is not registered");
        check(!ClientModelManager.hasReloadableClientCache(failedAlias),
            "B1 the failing alias records no cache relation");
        var failures = OpenYsmModelSyncClient.activationFailures();
        check(failures.size() == 1 && failures.get(0).modelId().equals(failedAlias)
            && failures.get(0).error().equals("Content validation failed"), "only the failed alias gets a card");
        try {
            ClientModelAccess.update(Set.of("fail_b"), Set.of(), true);
            check(OpenYsmModelSyncClient.activationFailures().isEmpty(), "strict revocation hides an existing failure");
        } finally {
            ClientModelAccess.clear();
        }
        OpenYsmModelSyncClient.failRegistrationForTest(null);
        completionsBefore = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completionsBefore);
        check(OpenYsmModelSyncClient.activationFailures().isEmpty() && ClientModelManager.hasModelContent(failedAlias),
            "subsequent successful activation removes the failure card");
    }

    /** Work queued by round A must not register into round B after a disconnect/reconnect. */
    private static void staleRoundCallbackRound() throws Exception {
        Group stale = new Group(hash(24), hash(25), "stale_a", "stale_b");
        seedCacheAndSidecar(stale);
        Group fresh = new Group(hash(26), hash(27), "fresh_a", "fresh_b");
        seedCacheAndSidecar(fresh);

        receiveIndex(stale);
        long waitUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_000L);
        while (System.nanoTime() < waitUntil) {
            if (OpenYsmModelSyncClient.sidecarHitsForTest() > 0
                && OpenYsmModelSyncClient.pendingRegistrationsForTest() > 0) {
                break;
            }
            Thread.sleep(2L);
        }
        check(OpenYsmModelSyncClient.sidecarHitsForTest() > 0
            && OpenYsmModelSyncClient.pendingRegistrationsForTest() > 0,
            "B1 stale round queued client-thread work before it was torn down");

        OpenYsmModelSyncClient.clearConnectionState();
        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(fresh);
        drainOneRound(completionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback != null && feedback.status == C2SCompleteFeedback17.STATUS_SUCCESS,
            "B1 the replacement round completes");
        check(feedback.loaded == 2, "B1 the replacement round registers both of its IDs (loaded=" + feedback.loaded
            + ")");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == 1,
            "B1 the replacement round reads its own sidecar once (was "
                + OpenYsmModelSyncClient.sidecarHitsForTest() + ")");
        check(!ClientModelManager.hasModelContent(new ResourceLocation(ysmu.MODID, "stale_a"))
            && !ClientModelManager.hasModelContent(new ResourceLocation(ysmu.MODID, "stale_b")),
            "B1 stale callbacks never publish into the replacement round");
        assertIdsRegistered(fresh, "B1 replacement");
    }

    /**
     * B2: a valid sidecar no longer proves that the payload file is still usable. Truncated, same-length damaged and
     * deleted files must become a cache miss and be replaced on first demand. The old sidecar-first return
     * registered them as loaded and left the content permanently unreadable.
     */
    private static void corruptContentRecoveryRounds() throws Exception {
        corruptContentRound("trunc", Corruption.TRUNCATED, 40);
        corruptContentRound("same_len", Corruption.EQUAL_LENGTH, 43);
        corruptContentRound("deleted", Corruption.DELETED, 46);
    }

    private static void corruptContentRound(String label, Corruption corruption, int salt) throws Exception {
        Group group = new Group(hash(salt), hash(salt + 1), label + "_a", label + "_b");
        seedCacheAndSidecar(group);
        corruptPayload(group, corruption);

        int requestsBefore = PAYLOAD_REQUESTS.get();
        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback != null && feedback.status == C2SCompleteFeedback17.STATUS_SUCCESS,
            "B2 " + label + ": the catalog completes");
        check(feedback.loaded == 2, "B2 " + label + ": both logical IDs register (loaded=" + feedback.loaded + ")");
        check(feedback.downloaded == 0 && feedback.cacheHits == 0,
            "B2 " + label + ": no eager download or false cache hit");
        check(PAYLOAD_REQUESTS.get() == requestsBefore && DEMANDS.isEmpty(), "B2 " + label + ": waits for demand");
        assertCatalogOnly(group, "B2 " + label);
        fetchOnDemand(group, group.canonical());
        String fileName = YSMClientCache.generateCacheFileName(group.h1, group.h2, clientKey);
        check(fileName != null && YSMClientCache.verifyFileContent(new File(cacheDir(), fileName), group.h1, group.h2),
            "B2 " + label + ": the replacement payload verifies");
        check(CatalogSidecar.read(group.h1, group.h2) != null,
            "B2 " + label + ": the recovered content rewrites the sidecar");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == 0, "B2 no sidecar trusted before replacement");
    }

    /** A sidecar written by an incompatible version falls back to the full verified read without a download. */
    private static void wrongSidecarVersionFallsBack() throws Exception {
        Group group = new Group(hash(50), hash(51), "sidecar_v1_a", "sidecar_v1_b");
        seedCacheAndSidecar(group);
        OpenYsmModelSyncClient.clearProjectionsForTest();
        writeSidecarVersion(group, 1);

        int requestsBefore = PAYLOAD_REQUESTS.get();
        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completionsBefore);

        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback != null && feedback.status == C2SCompleteFeedback17.STATUS_SUCCESS,
            "B2 sidecar-v1: the round completes");
        check(feedback.loaded == 2, "B2 sidecar-v1: both IDs register from the full payload");
        check(feedback.cacheHits == 2, "B2 sidecar-v1: the payload still counts as a cache hit");
        check(feedback.downloaded == 0, "B2 sidecar-v1: no download is needed");
        check(PAYLOAD_REQUESTS.get() == requestsBefore, "B2 sidecar-v1: no packet 04 is sent");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == 0,
            "B2 sidecar-v1: the incompatible sidecar is not counted as a hit");
        assertIdsRegistered(group, "B2 sidecar-v1");
    }

    /** A legitimate large payload still takes the sidecar hot path under the bounded verification. */
    private static void largePayloadHotRound() throws Exception {
        Group group = new Group(hash(60), hash(61), "large_hot_a", "large_hot_b");
        byte[] large = buildClearPayload(512);
        seedCacheAndSidecar(group, large);
        check(!Arrays.equals(large, clearPayload), "B2 large: the fixture payload is a separate large model");
        long cacheBytes = new File(cacheDir(), YSMClientCache.generateCacheFileName(group.h1, group.h2, clientKey)).length();

        int requestsBefore = PAYLOAD_REQUESTS.get();
        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completionsBefore);

        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback != null && feedback.status == C2SCompleteFeedback17.STATUS_SUCCESS,
            "B2 large: the hot round completes");
        check(feedback.loaded == 2 && feedback.cacheHits == 2 && feedback.downloaded == 0,
            "B2 large: both IDs register as sidecar hits");
        check(PAYLOAD_REQUESTS.get() == requestsBefore, "B2 large: a valid large payload sends no packet 04");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == 1,
            "B2 large: the sidecar is reused");
        check(cacheBytes > 512L * 1024L,
            "B2 large: the verified cache entry really is large (" + cacheBytes + " bytes)");
        assertIdsRegistered(group, "B2 large");
    }

    private static void sharedCacheRounds(Path cacheRoot) throws Exception {
        if (!NativeLoader.moduleUsable("cache_index")) {
            System.out.println("SKIP remote SQLite integration: " + NativeLoader.status());
            return;
        }
        GlobalCache.initialize(DirectoryAccess.ensureDirectory(cacheRoot.resolve("shared")));
        if (!GlobalCache.enabled() && !NativeLoader.moduleUsable("cache_index")) {
            System.out.println("SKIP remote SQLite integration: unsupported cache index ABI");
            return;
        }
        check(GlobalCache.enabled(), "fixture opened its own shared SQLite cache");
        var group = new Group(hash(70), hash(71), "shared_one", "shared_two");
        int completions = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completions);
        assertCatalogOnly(group, "empty SQLite");
        fetchOnDemand(group, group.canonical());
        String key = YSMClientCache.generateCacheFileName(group.h1, group.h2, clientKey);
        check(GlobalCache.contains(Role.REMOTE, GlobalCache.REMOTE_MODEL, key, GlobalCache.FORMAT),
            "on-demand delivery published the shared file");
        var file = new File(cacheDir(), key);
        var main = new ResourceLocation(ysmu.MODID, group.canonical() + "/main");
        corruptPayload(group, Corruption.DELETED);
        ClientModelAccess.update(Set.of(group.canonical()), Set.of(), true);
        try {
            check(ClientModelManager.loadRawModelFromCache(main) == null && !file.exists(),
                "revocation prevents a bound OpenYSM reader from restoring the working copy");
        } finally {
            ClientModelAccess.clear();
        }
        Files.createDirectory(file.toPath());
        try {
            check(ClientModelManager.loadRawModelFromCache(main) == null && file.isDirectory(),
                "shared restoration cannot replace a non-file at the registered path");
        } finally {
            Files.delete(file.toPath());
        }
        for (var corruption : Corruption.values()) {
            if (file.exists()) corruptPayload(group, corruption);
            var raw = ClientModelManager.loadRawModelFromCache(main);
            check(raw != null && group.canonical().equals(raw.modelId)
                && YSMClientCache.verifyFileContent(file, group.h1, group.h2) && DEMANDS.isEmpty(),
                "lazy OpenYSM reader verifies and restores the working copy after " + corruption);
        }
        for (var corruption : Corruption.values()) {
            corruptPayload(group, corruption);
            OpenYsmModelSyncClient.clearProjectionsForTest();
            completions = ClientPerfTimeline.syncCompletionCount();
            receiveIndex(group);
            drainOneRound(completions);
            check(lastCompletion().cacheHits == 2 && lastCompletion().downloaded == 0 && DEMANDS.isEmpty(),
                "shared file repairs " + corruption + " without a download");
            check(YSMClientCache.verifyFileContent(file, group.h1, group.h2), "repaired file verifies for " + corruption);
            assertIdsRegistered(group, "shared " + corruption);
        }

        // Valid shared-file digest and valid sidecar, but the bytes belong to a different descriptor.
        var mismatch = new Group(hash(72), hash(74), "wrong_identity");
        seedCacheAndSidecar(mismatch);
        corruptPayload(mismatch, Corruption.DELETED);
        String otherKey = YSMClientCache.generateCacheFileName(mismatch.h1, mismatch.h2, clientKey);
        check(GlobalCache.publish(Role.REMOTE, GlobalCache.REMOTE_MODEL, otherKey, GlobalCache.FORMAT, file.toPath()),
            "fixture seeded a shared entry under the wrong identity");
        completions = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(mismatch);
        drainOneRound(completions);
        check(lastCompletion().cacheHits == 0 && !new File(cacheDir(), otherKey).exists(),
            "a wrong-identity shared hit cannot become the working copy");
        assertCatalogOnly(mismatch, "wrong SQLite identity");
        fetchOnDemand(mismatch, mismatch.canonical());
        corruptPayload(mismatch, Corruption.DELETED);
        completions = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(mismatch);
        drainOneRound(completions);
        check(lastCompletion().cacheHits == 1 && YSMClientCache.verifyFileContent(
            new File(cacheDir(), otherKey), mismatch.h1, mismatch.h2), "demand replaced the incorrect SQLite row");
    }

    private static void corruptPayload(Group group, Corruption corruption) throws Exception {
        File file = new File(cacheDir(), YSMClientCache.generateCacheFileName(group.h1, group.h2, clientKey));
        check(file.isFile(), "B2 fixture cache entry exists for " + corruption);
        if (corruption == Corruption.DELETED) {
            Files.delete(file.toPath());
            return;
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            long length = raf.length();
            if (corruption == Corruption.TRUNCATED) {
                raf.setLength(Math.max(8L, length / 2L));
            } else {
                raf.seek(Math.max(1L, length / 2L));
                int original = raf.read();
                raf.seek(Math.max(1L, length / 2L));
                raf.write(original ^ 0x5A);
            }
        }
    }

    private static void writeSidecarVersion(Group group, int version) throws Exception {
        byte[] key = OpenYsmModelSyncClient.localClientKey();
        check(key != null, "B2 fixture local key is available");
        String json = "{\"version\":" + version + ",\"modelId\":\"" + group.canonical() + "\",\"textures\":[]}";
        byte[] encrypted = YsmCrypt.encrypt(json.getBytes(StandardCharsets.UTF_8), key, false)
            .data();
        Path sidecar = ServerModelManager.CACHE_CLIENT.resolve("catalog")
            .resolve(String.format("%016x%016x.ysmc", group.h1, group.h2));
        Files.createDirectories(sidecar.getParent());
        Files.write(sidecar, encrypted);
    }

    private static void assertCatalogOnly(Group group, String label) {
        assertCatalogOnly(group, label, Set.of());
    }

    private static void assertCatalogOnly(Group group, String label, Set<String> directIds) {
        for (String name : group.declaredIds) {
            var id = new ResourceLocation(ysmu.MODID, name);
            check(ClientModelManager.hasModelContent(id) && ClientModelManager.isModelAvailable(id),
                label + " keeps " + id + " selectable");
            check(address(name).equals(ModelIdentities.location(id)), label + " publishes the address for " + id);
            check(!ClientModelManager.hasReloadableClientCache(id), label + " binds no unverified file for " + id);
            var skin = new ResourceLocation(ysmu.MODID, name + (directIds.contains(name) ? "/skin.png" : "/skin"));
            check(ClientModelManager.MODELS.get(id).contains(skin),
                label + " preserves packet 03 skin names for " + id);
            if (directIds.contains(name)) {
                check(skin.equals(ClientModelManager.DECLARED_DEFAULT_TEXTURES.get(id)),
                    label + " publishes the verified manifest's default texture for " + id);
            }
        }
    }

    private static long beginDemand(Group group, String name) {
        var id = new ResourceLocation(ysmu.MODID, name);
        check(DEMANDS.isEmpty() && OpenYsmModelSyncClient.isRemoteModel(id), "remote descriptor for " + id);
        check(!ClientModelManager.ensureGeometry(id) && !ClientModelManager.ensureGeometry(id),
            "geometry waits for the transfer of " + id);
        var request = DEMANDS.poll();
        check(request != null && DEMANDS.isEmpty(), "repeated frames request " + id + " only once");
        ByteBuf wire = Unpooled.buffer();
        try {
            request.toBytes(wire);
            long transferId = wire.readLong();
            check(transferId != 0 && wire.readLong() == group.h1 && wire.readLong() == group.h2
                && ByteBufUtils.readUTF8String(wire).equals(name) && !wire.isReadable(),
                "request carries the advertised identity for " + id);
            return transferId;
        } finally {
            wire.release();
        }
    }

    private static void deliver(Group group, String name, long transferId, byte[] payload, int start, int end)
        throws Exception {
        var fragment = new S2COpenYsmCacheFragment(transferId, name, group.h1, group.h2,
            S2COpenYsmCacheFragment.STATUS_DATA, payload.length, start, Arrays.copyOfRange(payload, start, end));
        ByteBuf wire = Unpooled.buffer();
        try {
            fragment.toBytes(wire);
            var decoded = new S2COpenYsmCacheFragment();
            decoded.fromBytes(wire);
            check(decoded.valid(), "fragment round-trips for " + name);
            invoke(acceptOnDemandFragment, null, null, decoded);
        } finally {
            wire.release();
        }
    }

    private static Runnable demandPublication(Group group, String name) throws Exception {
        return demandPublication(group, name, clearPayload);
    }

    private static Runnable demandPublication(Group group, String name, byte[] payload) throws Exception {
        long transferId = beginDemand(group, name);
        OpenYsmModelSyncClient.tickOnDemandDownloads(Long.MAX_VALUE);
        check(OpenYsmModelSyncClient.requestModelCache(new ResourceLocation(ysmu.MODID, name)) && DEMANDS.isEmpty(),
            "waiting in the paced FIFO cannot expire an unstarted whole-file request");
        byte[] bytes = YsmCrypt.encryptServerCache(payload, serverKey, group.h1, group.h2);
        int middle = bytes.length / 2;
        deliver(group, name, transferId, bytes, middle, bytes.length);
        deliver(group, name, transferId, bytes, middle, bytes.length);
        check(CLIENT_TASKS.isEmpty(), "a duplicate tail cannot publish a partial model");
        deliver(group, name, transferId, bytes, 0, middle);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SETTLE_TIMEOUT_MS);
        Runnable task;
        while ((task = CLIENT_TASKS.poll()) == null) {
            if (System.nanoTime() >= deadline) throw new AssertionError("timed out waiting for " + name);
            Thread.sleep(5L);
        }
        OpenYsmModelSyncClient.tickOnDemandDownloads(Long.MAX_VALUE);
        check(!ClientModelManager.ensureGeometry(new ResourceLocation(ysmu.MODID, name)) && DEMANDS.isEmpty(),
            "a queued client publication still owns its transfer");
        return task;
    }

    private static void fetchOnDemand(Group group, String name) throws Exception {
        int completions = ClientPerfTimeline.syncCompletionCount();
        demandPublication(group, name).run();
        var id = new ResourceLocation(ysmu.MODID, name);
        check(ClientModelManager.hasReloadableClientCache(id) && address(name).equals(ModelIdentities.location(id)),
            "demand binds the verified file to its current catalog address for " + name);
        check(ClientPerfTimeline.syncCompletionCount() == completions, "demand does not complete the catalog twice");
    }

    private enum Corruption {
        TRUNCATED,
        EQUAL_LENGTH,
        DELETED
    }

    private static void requestBatches() throws Exception {
        check(requestHashes(0, false).isEmpty(), "packet 04 rejects an empty batch");
        check(requestHashes(257, false).isEmpty(), "packet 04 refuses batches above the action limit");
        check(requestHashes(256, true).isEmpty(), "packet 04 rejects even a last-member duplicate atomically");
        var full = requestHashes(256, false);
        check(full.size() == 256 && full.iterator().next().equals(new UUID(256, 1)),
            "packet 04 accepts the exact bound and preserves selection priority");
    }

    private static Set<?> requestHashes(int count, boolean duplicate) throws Exception {
        Method read = OpenYsmModelSyncServer.class.getDeclaredMethod("readModelRequest", YSMByteBuf.class);
        read.setAccessible(true);
        try (YSMByteBuf out = new YSMByteBuf(Unpooled.buffer())) {
            out.writeVarInt(count);
            for (int i = 0; i < count; i++) {
                out.writeVarLong(duplicate && i == count - 1 ? count : count - i);
                out.writeVarLong(1);
            }
            return (Set<?>) invoke(read, null, out);
        }
    }

    private static void emptyAndStalePacks() throws Exception {
        int before = ClientPackRegistry.version();
        int completions = ClientPerfTimeline.syncCompletionCount();
        receiveIndex();
        OpenYsmModelSyncClient.clearConnectionState();
        receiveIndex();
        drainOneRound(completions);
        check(ClientPackRegistry.version() == before + 1,
            "only the replacement empty catalog publishes its packs before completion");
    }

    /** RemoteCatalogActivation.java:59-169. A shared cache hash still has a separate source identity per row. */
    private static void catalogTransferIdentities() throws Exception {
        var direct = catalogSource("Fixture/Direct@1.2.3");
        var identity = catalogIdentity(direct);
        var declarations = Map.of("default", catalogIdentity(catalogSource("Fixture/Fallback@1.2.3")),
            "direct_alias", identity, "direct_twin", identity);
        var mixed = new Group(hash(1700), hash(1701), "default", "whole_cache", "direct_alias", "direct_twin");
        var published = new Group(mixed.h1, mixed.h2, "whole_cache", "direct_alias", "direct_twin");
        int completions = ClientPerfTimeline.syncCompletionCount();
        int requests = PAYLOAD_REQUESTS.get();
        var pages = new ConcurrentLinkedQueue<MxcAssetPacket.Page>();
        var cancels = new ConcurrentLinkedQueue<Long>();
        OpenYsmModelSyncClient.installMxcTransportForTest(pages::add, cancels::add);
        try {
            receivePacket03(buildPacket03(declarations.keySet(), (out, id) -> {
                var declared = declarations.get(id);
                out.writeVarInt(declared == null ? 0 : 1);
                if (declared != null) MxcAssetPacket.writeIdentity(out.getRawBuf(), declared);
            }, mixed));
            var info = new OpenYsmSyncInfo("direct_alias", "", mixed.h1, mixed.h2, FORMAT, false);
            var expected = new MxcAssetPacket.Prefix(PreviewKey.of("direct_alias", null, info), identity);
            deliverCatalogPrefix(pages, expected, direct.metadataPrefix(), completions);
            drainOneRound(completions);
            var result = lastCompletion();
            check(result.status == C2SCompleteFeedback17.STATUS_SUCCESS && result.loaded == 4 && result.total == 4
                && result.downloaded == 0 && result.cacheHits == 0,
                "packet 03 settles both direct aliases, the ordinary row and the intrinsic default");
            assertCatalogOnly(published, "mixed packet 03", declarations.keySet());
            check(pages.isEmpty() && cancels.isEmpty() && PAYLOAD_REQUESTS.get() == requests && DEMANDS.isEmpty(),
                "one verified prefix activates both aliases without geometry, a whole cache or the default");
        } finally {
            OpenYsmModelSyncClient.clearTestTransportForTest();
            installTransport();
        }
        var remote = (Map<?, ?>) field(OpenYsmModelSyncClient.class, "REMOTE_MODELS").get(null);
        check(remote.size() == published.declaredIds.length
            && !remote.containsKey(new ResourceLocation(ysmu.MODID, "default")),
            "only non-intrinsic rows retain remote descriptors after feedback");
        var source = field(contextType, "mxc");
        for (String id : published.declaredIds) {
            var descriptor = remote.get(new ResourceLocation(ysmu.MODID, id));
            var context = field(descriptor.getClass(), "context").get(descriptor);
            var actual = source.get(context);
            check("whole_cache".equals(id) ? actual == null : declarations.get(id).equals(actual),
                "packet 03 preserves the per-row transfer identity for " + id);
        }
        check(OpenYsmModelSyncClient.requestPresentation(new ResourceLocation(ysmu.MODID, "whole_cache"),
            Kind.MODEL_ICON, 0) == null, "whole-cache rows retain the existing presentation path");
        invalidIndex((out, id) -> out.writeVarInt(2), "unknown MXC marker");
        invalidIndex((out, id) -> out.writeVarInt(1), "truncated MXC identity");
        invalidIndex((out, id) -> {
            out.writeVarInt(1);
            MxcAssetPacket.writeIdentity(out.getRawBuf(), identity);
            out.getRawBuf().setInt(out.getRawBuf().writerIndex() - Integer.BYTES, 0);
        }, "zero metadata prefix length");
    }

    private static MxcContainer catalogSource(String modelId) throws Exception {
        var raw = buildRawFixture(1);
        raw.properties.stableModelId = modelId;
        var output = Files.createTempFile(Path.of("."), "catalog-", ".mxc");
        try {
            MxcModelExporter.export(raw, raw.mainEntity.textures.get("skin").data, output, null, action -> action.run());
            return new MxcContainer(Files.readAllBytes(output));
        } finally {
            Files.deleteIfExists(output);
        }
    }

    private static MxcAssetPacket.Identity catalogIdentity(MxcContainer source) {
        return new MxcAssetPacket.Identity(source.modelId(), source.containerId(), source.metadataPrefixLength());
    }

    /** ClientAssetTransfer.java:327-363 and RemoteModelStore.java:177-226. Only a complete prefix can publish. */
    private static void deliverCatalogPrefix(ConcurrentLinkedQueue<MxcAssetPacket.Page> pages,
        MxcAssetPacket.Prefix expected, byte[] prefix, int completions) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SETTLE_TIMEOUT_MS);
        while (pages.isEmpty() && ClientPerfTimeline.syncCompletionCount() == completions
            && System.nanoTime() < deadline) {
            Runnable task = CLIENT_TASKS.poll();
            if (task != null) task.run();
            else Thread.sleep(5L);
        }
        var page = pages.poll();
        var channel = ClientMxcTransfers.channel(null);
        check(channel != null && page != null && page.chunks().isEmpty() && page.prefixes().equals(List.of(expected))
            && pages.isEmpty(), "the two direct aliases share one prefix request on their own catalog key");
        int split = prefix.length / 2;
        ClientMxcTransfers.receive(null, channel,
            new MxcAssetPacket.Part(page.id(), 0, split, true, Arrays.copyOfRange(prefix, split, prefix.length)));
        for (Runnable task; (task = CLIENT_TASKS.poll()) != null;) task.run();
        check(ClientPerfTimeline.syncCompletionCount() == completions
            && !OpenYsmModelSyncClient.cacheProcessingCompleteForTest()
            && OpenYsmModelSyncClient.pendingModelsForTest() == 2
            && !ClientModelManager.hasModelContent(new ResourceLocation(ysmu.MODID, "direct_alias"))
            && !ClientModelManager.hasModelContent(new ResourceLocation(ysmu.MODID, "direct_twin")),
            "the terminal range alone cannot publish either direct alias or complete the catalog");
        ClientMxcTransfers.receive(null, channel,
            new MxcAssetPacket.Part(page.id(), 0, 0, false, Arrays.copyOf(prefix, split)));
    }

    private static void invalidIndex(BiConsumer<YSMByteBuf, String> writeBadRow, String label) throws Exception {
        var group = new Group(hash(1702), hash(1703), "unpublished_row", "malformed_row");
        var packet = buildPacket03((out, id) -> {
            if (id.equals(group.canonical())) out.writeVarInt(0);
            else writeBadRow.accept(out, id);
        }, group);
        int tasks = CLIENT_TASKS.size();
        try {
            receivePacket03(packet);
            throw new AssertionError("packet 03 accepted " + label);
        } catch (IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException rejected) {
            check(!OpenYsmModelSyncClient.isRemoteModel(new ResourceLocation(ysmu.MODID, group.canonical()))
                && CLIENT_TASKS.size() == tasks, label + " prevents partial catalog publication");
        } finally {
            OpenYsmModelSyncClient.resetConnectionState();
        }
    }

    private static void invalidFragments() throws Exception {
        invalidFragment(1100, 8, 2, new byte[] { 1, 3 }, "conflicting duplicate");
        invalidFragment(1110, 8, 2, new byte[] { 1 }, "shortened duplicate");
        invalidFragment(1120, 8, 1, new byte[] { 0, 1 }, "overlap from left");
        invalidFragment(1130, 8, 3, new byte[] { 2, 3 }, "overlap from right");
        invalidFragment(1140, 9, 4, new byte[] { 3, 4 }, "changed total length");
        invalidFragment(1150, 8, 4, new byte[0], "empty fragment");
        invalidFragment(1160, 8, 7, new byte[] { 3, 4 }, "out of range");
        Group group = new Group(hash(1170), hash(1171), "record_bound");
        int before = ClientPerfTimeline.syncCompletionCount();
        receiveLegacyTransfer(group);
        byte[] first = { 1 };
        for (int i = 0; i < 16_384; i++) fragment(group, 2, 0, first);
        check(OpenYsmModelSyncClient.pendingModelsForTest() == 1, "identical retransmits do not fill a gap");
        fragment(group, 2, 0, first);
        check(OpenYsmModelSyncClient.pendingModelsForTest() == 0, "repeat traffic counts against the record bound");
        drainOneRound(before);
    }

    private static void invalidFragment(int salt, int total, int offset, byte[] bytes, String label) throws Exception {
        Group group = new Group(hash(salt), hash(salt + 1), "bad_a", "bad_b");
        int before = ClientPerfTimeline.syncCompletionCount();
        receiveLegacyTransfer(group);
        fragment(group, 8, 2, new byte[] { 1, 2 });
        fragment(group, total, offset, bytes);
        check(OpenYsmModelSyncClient.pendingModelsForTest() == 0, label + " retires both aliases");
        drainOneRound(before);
        var result = lastCompletion();
        check(result.loaded == 0 && result.downloaded == 0, label + " is never published or counted as downloaded");
    }

    private static void deliveredFragments() throws Exception {
        Group group = new Group(hash(1200), hash(1201), "fragment_a", "fragment_b");
        byte[] bytes = YsmCrypt.encryptServerCache(clearPayload, serverKey, group.h1, group.h2);
        int split = bytes.length / 2;
        int before = ClientPerfTimeline.syncCompletionCount();
        receiveLegacyTransfer(group);
        byte[] tail = new byte[bytes.length - split];
        System.arraycopy(bytes, split, tail, 0, tail.length);
        fragment(group, bytes.length, split, tail);
        fragment(group, bytes.length, split, tail);
        check(OpenYsmModelSyncClient.pendingModelsForTest() == 2, "duplicate tail leaves the gap outstanding");
        byte[] head = new byte[split];
        System.arraycopy(bytes, 0, head, 0, split);
        fragment(group, bytes.length, 0, head);
        fragment(group, 0, 0, null);
        drainOneRound(before);
        var result = lastCompletion();
        check(result.loaded == 2 && result.downloaded == 2,
            "out-of-order packet 05 completes both aliases once despite a late skip");
        assertIdsRegistered(group, "packet 05");
    }

    private static void fragment(Group group, int total, int offset, byte[] bytes) throws Exception {
        try (YSMByteBuf out = new YSMByteBuf(Unpooled.buffer())) {
            out.writeGarbageHeader(4, new byte[4]);
            out.writeVarInt(5);
            out.writeVarLong(group.h1);
            out.writeVarLong(group.h2);
            out.writeVarInt(total);
            out.writeVarInt(offset);
            out.writeVarInt(bytes == null ? -1 : bytes.length);
            if (bytes != null) out.getRawBuf().writeBytes(bytes);
            invoke(handlePacket05, null, out);
        }
    }

    private static void receiveIndex(Group... groups) throws Exception {
        receivePacket03(buildPacket03((out, id) -> out.writeVarInt(0), groups));
    }

    private static void receivePacket03(byte[] packet) throws Exception {
        OpenYsmModelSyncClient.preparePacket03ForTest();
        field(OpenYsmModelSyncClient.class, "key1").set(null, key(17));
        try (YSMByteBuf buffer = new YSMByteBuf(Unpooled.wrappedBuffer(packet))) {
            invoke(handlePacket03, null, buffer);
            check(!buffer.getRawBuf().isReadable(), "packet 03 consumes every row and the pack trailer");
        }
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field result = owner.getDeclaredField(name);
        result.setAccessible(true);
        return result;
    }

    /**
     * Packet 03 no longer issues packet 04. Exercise the compatibility parser in a separate round with a real
     * request permit, so the new cold catalog cannot race packet 05 or make its fragment tests pass spuriously.
     */
    @SuppressWarnings("unchecked")
    private static void receiveLegacyTransfer(Group group) throws Exception {
        OpenYsmModelSyncClient.resetConnectionState();
        OpenYsmModelSyncClient.preparePacket03ForTest();
        Class<?> client = OpenYsmModelSyncClient.class;
        Class<?> progressType = Class.forName(client.getName() + "$SyncProgress");
        var constructor = progressType.getDeclaredConstructor(int.class, long.class, int.class);
        constructor.setAccessible(true);
        Object progress = constructor.newInstance(0, field(client, "syncToken").getLong(null), group.declaredIds.length);
        field(client, "currentProgress").set(null, progress);
        field(client, "currentCacheFolderName").set(null, FOLDER_HEX);
        field(client, "serverKey").set(null, serverKey);
        field(client, "clientKey").set(null, clientKey);
        var remote = contextType.getDeclaredConstructor(long.class, long.class, String.class, int.class, int.class,
            CatalogLocation.class);
        remote.setAccessible(true);
        Object canonical = remote.newInstance(group.h1, group.h2, group.canonical(), 0, FORMAT, address(group.canonical()));
        var aliases = (List<Object>) field(contextType, "aliases").get(canonical);
        for (int i = 1; i < group.declaredIds.length; i++) {
            String name = group.declaredIds[i];
            aliases.add(remote.newInstance(group.h1, group.h2, name, 0, FORMAT, address(name)));
        }
        var models = (Map<UUID, Object>) field(client, "SERVER_MODELS").get(null);
        models.put(new UUID(group.h1, group.h2), canonical);
        Method request = client.getDeclaredMethod("enqueueDownloadRequests", progressType, List.class, byte[].class);
        request.setAccessible(true);
        int before = PAYLOAD_REQUESTS.get();
        invoke(request, null, progress, List.of(canonical), key(41));
        check(PAYLOAD_REQUESTS.get() == before + 1, "packet 04 reserves one transfer before packet 05");
        Method complete = client.getDeclaredMethod("markCacheProcessingComplete", progressType);
        complete.setAccessible(true);
        invoke(complete, null, progress);
    }

    private static void seedCacheAndSidecar(Group group) throws Exception {
        seedCacheAndSidecar(group, clearPayload);
    }

    private static void seedCacheAndSidecar(Group group, byte[] payload) throws Exception {
        byte[] serverCache = YsmCrypt.encryptServerCache(payload, serverKey, group.h1, group.h2);
        YsmCrypt.TranscodeResult transcoded = YsmCrypt
            .transcodeServerDataToClientCacheWithClear(serverCache, serverKey, clientKey, group.h1, group.h2);
        String cacheFileName = YSMClientCache.generateCacheFileName(group.h1, group.h2, clientKey);
        check(cacheFileName != null, "B1 fixture cache file name derives from the client key");
        File cacheFile = new File(cacheDir(), cacheFileName);
        File parent = cacheFile.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        Files.write(cacheFile.toPath(), transcoded.clientCache());
        Object context = contextConstructor.newInstance(group.h1, group.h2, group.canonical(), 0, FORMAT);
        Object projection = invoke(parseModel, null, payload, context);
        check(projection != null, "B1 fixture payload parses");
        check(CatalogSidecar.read(group.h1, group.h2) != null, "B1 fixture sidecar is seeded");
    }

    private static boolean moved;

    private static CatalogLocation address(String modelId) {
        return CatalogLocation.parse(moved ? "global:Moved/" + modelId + ".YsM" : "local:Mixed Case/" + modelId + ".MXC");
    }

    private static byte[] buildPacket03(BiConsumer<YSMByteBuf, String> transfer, Group... groups) throws Exception {
        return buildPacket03(Set.of(), transfer, groups);
    }

    private static byte[] buildPacket03(Set<String> directIds, BiConsumer<YSMByteBuf, String> transfer, Group... groups)
        throws Exception {
        try (YSMByteBuf out = new YSMByteBuf(Unpooled.buffer())) {
            byte[] garbage = new byte[4];
            out.writeGarbageHeader(garbage.length, garbage);
            out.writeVarInt(3);
            out.writeVarLong(FOLDER_HASH);
            out.getRawBuf()
                .writeBytes(serverKey);
            out.getRawBuf()
                .writeBytes(clientKey);
            int entryCount = 0;
            for (Group group : groups) {
                entryCount += group.declaredIds.length;
            }
            out.writeVarInt(entryCount);
            for (Group group : groups) {
                for (String modelId : group.declaredIds) {
                    out.writeVarLong(group.h1);
                    out.writeVarLong(group.h2);
                    out.writeString(modelId);
                    out.writeVarInt(0);
                    out.writeVarInt(FORMAT);
                    CatalogAddressCodec.write(out.getRawBuf(), address(modelId));
                    boolean direct = directIds.contains(modelId);
                    out.writeVarInt((direct ? Type.YSM : Type.FOLDER).ordinal());
                    out.writeVarInt(1);
                    out.writeString(direct ? "skin.png" : "skin");
                    transfer.accept(out, modelId);
                }
            }
            out.writeVarInt(0); // Empty pack list.
            out.writeVarInt(0); // Reserved trailer, as in OpenYsmModelSyncServer.sendPacket03.
            return out.toArray();
        }
    }

    private static void drainOneRound(int completionsBefore) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SETTLE_TIMEOUT_MS);
        while (System.nanoTime() < deadline) {
            Runnable task = CLIENT_TASKS.poll();
            if (task != null) {
                task.run();
                continue;
            }
            if (ClientPerfTimeline.syncCompletionCount() >= completionsBefore + 1
                && OpenYsmModelSyncClient.pendingModelsForTest() == 0
                && OpenYsmModelSyncClient.pendingRegistrationsForTest() == 0) {
                // The final task may still be queued by the thread that just settled the last ID.
                Thread.sleep(20L);
                task = CLIENT_TASKS.poll();
                if (task != null) {
                    task.run();
                    continue;
                }
                return;
            }
            Thread.sleep(5L);
        }
        throw new AssertionError(
            "round did not settle within " + SETTLE_TIMEOUT_MS + " ms: completions="
                + (ClientPerfTimeline.syncCompletionCount() - completionsBefore)
                + " pendingModels=" + OpenYsmModelSyncClient.pendingModelsForTest()
                + " pendingRegistrations=" + OpenYsmModelSyncClient.pendingRegistrationsForTest()
                + " sidecarHits=" + OpenYsmModelSyncClient.sidecarHitsForTest());
    }

    private static OpenYsmModelSyncClient.CompletionFeedback lastCompletion() {
        return OpenYsmModelSyncClient.lastCompletionForTest();
    }

    private static void assertIdsRegistered(Group group, String label) {
        for (String modelId : group.declaredIds) {
            ResourceLocation id = new ResourceLocation(ysmu.MODID, modelId);
            check(ClientModelManager.hasModelContent(id), label + " registers " + modelId);
            check(address(modelId).equals(ModelIdentities.location(id)), label + " preserves the address of " + modelId);
            check(ClientModelManager.isModelAvailable(id), label + " keeps " + modelId + " selectable");
            check(ClientModelManager.hasReloadableClientCache(id), label + " records the cache relation of " + modelId);
        }
    }

    private static byte[] buildClearPayload() throws Exception {
        return buildClearPayload(1);
    }

    private static byte[] buildClearPayload(int imageSize) throws Exception {
        var raw = buildRawFixture(imageSize);
        try (YSMByteBuf buffer = YSMBinarySerializer.serialize(raw, FORMAT, true)) {
            return buffer.toArray();
        }
    }

    /** Shared input for the legacy encrypted cache and the direct MXC transfer fixtures. */
    static RawYsmModel buildRawFixture(int imageSize) throws Exception {
        Path fixture = Files.createTempDirectory("ysmu-same-hash-");
        try {
            String geometry = "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":"
                + "{\"identifier\":\"geometry.samehash\",\"texture_width\":16,\"texture_height\":16},"
                + "\"bones\":[{\"name\":\"body\",\"pivot\":[0,0,0],\"cubes\":[{\"origin\":[-4,0,-2],"
                + "\"size\":[8,12,4],\"uv\":[0,0]}]}]}]}";
            Files.writeString(fixture.resolve("main.json"), geometry, StandardCharsets.UTF_8);
            Files.writeString(fixture.resolve("arm.json"), geometry, StandardCharsets.UTF_8);
            BufferedImage image = new BufferedImage(Math.max(1, imageSize), Math.max(1, imageSize),
                BufferedImage.TYPE_INT_ARGB);
            if (imageSize > 1) {
                Random random = new Random(42L + imageSize);
                for (int y = 0; y < image.getHeight(); y++) {
                    for (int x = 0; x < image.getWidth(); x++) {
                        image.setRGB(x, y, random.nextInt());
                    }
                }
            }
            ImageIO.write(image, "png", fixture.resolve("skin.png")
                .toFile());
            RawYsmModel raw;
            try (YSMFolderDeserializer deserializer = new YSMFolderDeserializer(fixture)) {
                raw = deserializer.deserialize();
            }
            raw.modelId = "source";
            return raw;
        } finally {
            deleteTree(fixture);
        }
    }

    private static void resolveSeams() throws Exception {
        Class<?> client = OpenYsmModelSyncClient.class;
        handlePacket03 = client.getDeclaredMethod("handlePacket03", YSMByteBuf.class);
        handlePacket03.setAccessible(true);
        handlePacket05 = client.getDeclaredMethod("handlePacket05", YSMByteBuf.class);
        handlePacket05.setAccessible(true);
        contextType = Class.forName(client.getName() + "$ServerModelContext");
        contextConstructor = contextType
            .getDeclaredConstructor(long.class, long.class, String.class, int.class, int.class);
        contextConstructor.setAccessible(true);
        acceptOnDemandFragment = client.getDeclaredMethod("acceptOnDemandFragment", NetworkManager.class,
            S2COpenYsmCacheFragment.class);
        acceptOnDemandFragment.setAccessible(true);
        parseModel = client.getDeclaredMethod("parseModel", byte[].class, contextType);
        parseModel.setAccessible(true);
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

    private static File cacheDir() {
        return ServerModelManager.CACHE_CLIENT.resolve(FOLDER_HEX)
            .toFile();
    }

    private static long hash(int salt) {
        return 0x5ca1ab1e00000000L + salt;
    }

    private static byte[] key(int salt) {
        byte[] bytes = new byte[56];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i * 31 + salt);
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

    private static final class Group {

        final long h1;
        final long h2;
        final String[] declaredIds;

        Group(long h1, long h2, String... declaredIds) {
            this.h1 = h1;
            this.h2 = h2;
            this.declaredIds = declaredIds;
        }

        String canonical() {
            return declaredIds[0];
        }
    }
}
