package com.fox.ysmu.client.sync;

import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientPackRegistry;
import com.fox.ysmu.client.ClientPerfTimeline;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.network.message.CatalogAddressCodec;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.network.message.C2SCompleteFeedback17;
import com.fox.ysmu.ysmu;

import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YSMClientCache;
import rip.ysm.security.YsmCrypt;

/**
 * Review B1 regression fixture: two logical IDs share one content hash, the first round downloads the payload
 * once, and the encrypted catalog sidecar v2 then serves a hot reconnect. The old sidecar path queued a single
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

    private static byte[] clearPayload;
    private static byte[] serverKey;
    private static byte[] clientKey;

    private static Method handlePacket03;
    private static Method handlePacket05;
    private static Method processDownloadedModel;
    private static Method parseModel;
    private static Field key1Field;
    private static Class<?> contextType;
    private static Constructor<?> contextConstructor;
    private static Class<?> cacheContextType;
    private static Constructor<?> cacheContextConstructor;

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
        OpenYsmModelSyncClient.installTestTransportForTest(CLIENT_TASKS::add,
            payload -> PAYLOAD_REQUESTS.incrementAndGet());

        requestBatches();
        emptyAndStalePacks();
        invalidFragments();
        deliveredFragments();
        mainColdThenHotRound();
        grantSubsetRound();
        aliasSelectionPrioritization();
        boundedRegistrationRound();
        rejectedRegistrationRound();
        singleIdFailureRound();
        staleRoundCallbackRound();
        corruptContentRecoveryRounds();
        wrongSidecarVersionFallsBack();
        largePayloadHotRound();

        OpenYsmModelSyncClient.clearTestTransportForTest();
    }

    /** A/B one group: download once, then the sidecar hot reconnect must settle both logical IDs. */
    private static void mainColdThenHotRound() throws Exception {
        Group group = new Group(hash(1), hash(2), "model_a", "model_b");

        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        int requestsBefore = PAYLOAD_REQUESTS.get();
        receiveIndex(group);
        check(PAYLOAD_REQUESTS.get() - requestsBefore == 1,
            "B1 cold round requests exactly one physical download for the group");
        simulateDownload(group);
        drainOneRound(completionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback cold = lastCompletion();
        check(cold.status == C2SCompleteFeedback17.STATUS_SUCCESS, "B1 cold round completes successfully");
        check(cold.loaded == 2, "B1 cold round registers both logical IDs (loaded=" + cold.loaded + ")");
        check(cold.downloaded == 2, "B1 cold round counts two logical completions over one download");
        check(cold.cacheHits == 0, "B1 cold round is not a cache hit");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == 0, "B1 cold round reads no sidecar");
        check(CatalogSidecar.read(group.h1, group.h2) != null, "B1 cold round writes the v2 sidecar");
        assertIdsRegistered(group, "B1 cold");
        var first = new ResourceLocation(ysmu.MODID, group.canonical());
        var previous = ModelIdentities.location(first);
        check(previous.value().equals("local:Mixed Case/model_a.MXC"), "cold address uses the remote local namespace");

        int hotCompletionsBefore = ClientPerfTimeline.syncCompletionCount();
        int hotRequestsBefore = PAYLOAD_REQUESTS.get();
        moved = true;
        receiveIndex(group);
        drainOneRound(hotCompletionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback hot = lastCompletion();
        check(hot.status == C2SCompleteFeedback17.STATUS_SUCCESS,
            "B1 hot reconnect completes instead of waiting forever");
        check(hot.loaded == 2, "B1 hot reconnect registers both logical IDs (loaded=" + hot.loaded + ")");
        check(hot.downloaded == 0, "B1 hot reconnect requests no download");
        check(hot.cacheHits == 2, "B1 hot reconnect counts two logical cache hits");
        check(PAYLOAD_REQUESTS.get() - hotRequestsBefore == 0, "B1 hot reconnect sends no packet 04");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == 1,
            "B1 hot reconnect reads the sidecar once per content group");
        assertIdsRegistered(group, "B1 hot");
        check(!ModelIdentities.positions().containsKey(previous)
            && ModelIdentities.location(first).value().equals("global:Moved/model_a.YsM"),
            "same-content hot reconnect replaces a moved public address");
        moved = false;
    }

    /** Only the first ID is granted: the second must not appear anywhere. */
    private static void grantSubsetRound() throws Exception {
        Group group = new Group(hash(3), hash(4), "grant_a", "grant_b");
        Group granted = new Group(group.h1, group.h2, "grant_a");

        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        int requestsBefore = PAYLOAD_REQUESTS.get();
        receiveIndex(granted);
        check(PAYLOAD_REQUESTS.get() - requestsBefore == 1, "B1 subset round requests the granted group once");
        simulateDownload(group);
        drainOneRound(completionsBefore);
        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback.loaded == 1, "B1 subset registers only the granted ID (loaded=" + feedback.loaded + ")");
        check(feedback.total == 1, "B1 subset keeps the logical total at one");
        ResourceLocation grantedId = new ResourceLocation(ysmu.MODID, "grant_a");
        ResourceLocation withheldId = new ResourceLocation(ysmu.MODID, "grant_b");
        check(ClientModelManager.hasModelContent(grantedId), "B1 subset keeps granted content");
        check(!ClientModelManager.hasModelContent(withheldId), "B1 subset never registers the withheld alias");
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
        simulateDownload(group);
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
        }, payload -> PAYLOAD_REQUESTS.incrementAndGet());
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
     * deleted files must become a cache miss for this round and be downloaded anew; the old sidecar-first return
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
        if (corruption == Corruption.DELETED) {
            // The candidate list already ran: a file removed before this round is a plain miss.
            check(
                PAYLOAD_REQUESTS.get() - requestsBefore == 1,
                "B2 " + label + ": a missing payload is requested in this round");
        } else {
            waitForRequests(requestsBefore + 1, 5_000L,
                "B2 " + label + ": the damaged payload is requested instead of trusting the sidecar");
        }
        simulateDownload(group);
        OpenYsmModelSyncClient.releaseDownloadSlotForTest(group.h1, group.h2);
        drainOneRound(completionsBefore);

        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback != null && feedback.status == C2SCompleteFeedback17.STATUS_SUCCESS,
            "B2 " + label + ": the recovered round completes");
        check(feedback.loaded == 2, "B2 " + label + ": both logical IDs register (loaded=" + feedback.loaded + ")");
        check(feedback.downloaded == 2, "B2 " + label + ": the fresh copy is counted as a download");
        check(feedback.cacheHits == 0, "B2 " + label + ": the damaged entry is not counted as a cache hit");
        String fileName = YSMClientCache.generateCacheFileName(group.h1, group.h2, clientKey);
        check(fileName != null && YSMClientCache.verifyFileContent(new File(cacheDir(), fileName), group.h1, group.h2),
            "B2 " + label + ": the replacement payload verifies");
        check(CatalogSidecar.read(group.h1, group.h2) != null,
            "B2 " + label + ": the recovered content rewrites the sidecar");
        assertIdsRegistered(group, "B2 " + label);
    }

    /** A sidecar written by an incompatible version falls back to the full verified read without a download. */
    private static void wrongSidecarVersionFallsBack() throws Exception {
        Group group = new Group(hash(50), hash(51), "sidecar_v1_a", "sidecar_v1_b");
        seedCacheAndSidecar(group);
        OpenYsmModelSyncClient.clearProjectionsForTest();
        writeSidecarVersion(group, 1);

        int requestsBefore = PAYLOAD_REQUESTS.get();
        int sidecarHitsBefore = OpenYsmModelSyncClient.sidecarHitsForTest();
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
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == sidecarHitsBefore,
            "B2 sidecar-v1: the incompatible sidecar is not counted as a hit");
        assertIdsRegistered(group, "B2 sidecar-v1");
    }

    /** A legitimate large payload still takes the sidecar hot path under the bounded verification. */
    private static void largePayloadHotRound() throws Exception {
        Group group = new Group(hash(60), hash(61), "large_hot_a", "large_hot_b");
        byte[] large = buildClearPayload(512);
        seedCacheAndSidecar(group, large);
        check(!java.util.Arrays.equals(large, clearPayload), "B2 large: the fixture payload is a separate large model");
        long cacheBytes = new File(cacheDir(), YSMClientCache.generateCacheFileName(group.h1, group.h2, clientKey)).length();

        int requestsBefore = PAYLOAD_REQUESTS.get();
        int sidecarHitsBefore = OpenYsmModelSyncClient.sidecarHitsForTest();
        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        receiveIndex(group);
        drainOneRound(completionsBefore);

        OpenYsmModelSyncClient.CompletionFeedback feedback = lastCompletion();
        check(feedback != null && feedback.status == C2SCompleteFeedback17.STATUS_SUCCESS,
            "B2 large: the hot round completes");
        check(feedback.loaded == 2 && feedback.cacheHits == 2 && feedback.downloaded == 0,
            "B2 large: both IDs register as sidecar hits");
        check(PAYLOAD_REQUESTS.get() == requestsBefore, "B2 large: a valid large payload sends no packet 04");
        check(OpenYsmModelSyncClient.sidecarHitsForTest() == sidecarHitsBefore + 1,
            "B2 large: the sidecar is reused");
        check(cacheBytes > 512L * 1024L,
            "B2 large: the verified cache entry really is large (" + cacheBytes + " bytes)");
        assertIdsRegistered(group, "B2 large");
    }

    private static void corruptPayload(Group group, Corruption corruption) throws Exception {
        File file = new File(cacheDir(), YSMClientCache.generateCacheFileName(group.h1, group.h2, clientKey));
        check(file.isFile(), "B2 fixture cache entry exists for " + corruption);
        if (corruption == Corruption.DELETED) {
            Files.delete(file.toPath());
            return;
        }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "rw")) {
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

    private static void waitForRequests(int expected, long timeoutMs, String label) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (PAYLOAD_REQUESTS.get() >= expected) {
                check(PAYLOAD_REQUESTS.get() == expected, label);
                return;
            }
            Thread.sleep(5L);
        }
        throw new AssertionError(
            label + " (timed out: requests=" + PAYLOAD_REQUESTS.get() + ", expected=" + expected + ")");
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
        receiveIndex(group);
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
        receiveIndex(group);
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
        receiveIndex(group);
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
        key1Field.set(null, key(41));
        OpenYsmModelSyncClient.preparePacket03ForTest();
        byte[] packet = buildPacket03(groups);
        try (YSMByteBuf buffer = new YSMByteBuf(Unpooled.wrappedBuffer(packet))) {
            invoke(handlePacket03, null, buffer);
        }
    }

    private static void simulateDownload(Group group) throws Exception {
        simulateDownload(group, clearPayload);
    }

    private static void simulateDownload(Group group, byte[] payload) throws Exception {
        byte[] serverCache = YsmCrypt.encryptServerCache(payload, serverKey, group.h1, group.h2);
        Object progress = OpenYsmModelSyncClient.currentProgressForTest();
        Object context = OpenYsmModelSyncClient.serverModelForTest(group.h1, group.h2);
        Object cacheContext = cacheContextConstructor.newInstance(FOLDER_HEX, clientKey);
        invoke(processDownloadedModel,
            null,
            progress,
            ClientModelManager.currentGeneration(),
            group.h1,
            group.h2,
            serverCache,
            serverKey,
            context,
            cacheContext);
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

    private static byte[] buildPacket03(Group... groups) throws Exception {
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
                }
            }
            out.writeVarInt(0);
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
                java.util.Random random = new java.util.Random(42L + imageSize);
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
            try (YSMByteBuf buffer = YSMBinarySerializer.serialize(raw, FORMAT, true)) {
                return buffer.toArray();
            }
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
        cacheContextType = Class.forName(client.getName() + "$CacheContext");
        cacheContextConstructor = cacheContextType.getDeclaredConstructor(String.class, byte[].class);
        cacheContextConstructor.setAccessible(true);
        Class<?> progressType = Class.forName(client.getName() + "$SyncProgress");
        processDownloadedModel = client.getDeclaredMethod("processDownloadedModel", progressType, long.class,
            long.class, long.class, byte[].class, byte[].class, contextType, cacheContextType);
        processDownloadedModel.setAccessible(true);
        parseModel = client.getDeclaredMethod("parseModel", byte[].class, contextType);
        parseModel.setAccessible(true);
        key1Field = client.getDeclaredField("key1");
        key1Field.setAccessible(true);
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
