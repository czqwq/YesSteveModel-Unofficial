package com.fox.ysmu.client.sync;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongConsumer;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientFailedCatalogEntry;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.ClientPackInfo;
import com.fox.ysmu.client.ClientPackRegistry;
import com.fox.ysmu.client.ClientPerfTimeline;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.audio.YSMSoundManager;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.client.preview.ClientPreviews;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.format.MxcCatalogSource;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.preview.PackCover;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.model.resource.mxc.MxcPresentation;
import com.fox.ysmu.model.resource.mxc.RemoteModelStore;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.C2SCompleteFeedback17;
import com.fox.ysmu.network.message.C2SModelSyncPayload17;
import com.fox.ysmu.network.message.C2SOpenYsmCacheRequest;
import com.fox.ysmu.network.message.CatalogAddressCodec;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.PresentationPacket;
import com.fox.ysmu.network.message.S2COpenYsmCacheFragment;
import com.fox.ysmu.network.message.SyncModelInfo;
import com.fox.ysmu.network.sync.OpenYsmAssetChannel;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;
import com.google.common.collect.Maps;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YSMClientCache;
import rip.ysm.security.YsmCrypt;

@SideOnly(Side.CLIENT)
public final class OpenYsmModelSyncClient {

    private static final SecureRandom RANDOM = new SecureRandom();

    /** N-11: matches {@code OpenYsmModelSyncServer.SKIP_LENGTH}: "the server has no cache file for this model". */
    private static final int SKIP_LENGTH = -1;
    /** N-05: packet-04 header budget: garbage header (<=65) + type byte + count varInt + session id + slack. */
    private static final int PACKET04_HEADER_BUDGET = 96;
    /** N-06: sane upper bound for one model cache file, so a bogus declared size cannot exhaust the heap. */
    private static final int MAX_MODEL_CACHE_BYTES = 64 * 1024 * 1024;
    /** N-06: sane upper bound for the model count advertised in the server index. */
    private static final int MAX_SERVER_MODELS = 100_000;
    /** N-06: sane upper bound for the pack count advertised in the server index. */
    private static final int MAX_SERVER_PACKS = 4096;
    private static final int MAX_PACK_LANGUAGES = 64;
    private static final int MAX_PACK_TRANSLATIONS = 512;

    private static final Map<UUID, ServerModelContext> SERVER_MODELS = Maps.newConcurrentMap();
    /** Immutable catalog index retained after the handshake for geometry requests made later in the connection. */
    private static volatile Map<ResourceLocation, RemoteModelDescriptor> REMOTE_MODELS = Map.of();
    private static volatile ClientMxcTransfers remoteTransfers;
    private static volatile ClientMxcTransfers.Transport mxcTestTransport;
    private static volatile Function<PresentationPacket.Icon, CompletableFuture<byte[]>> testPresentationRequest;
    /** Serializes catalog replacement/connection teardown against first-use demand admission. */
    private static final Object ON_DEMAND_STATE_LOCK = new Object();
    private static final Map<Long, PendingOnDemandDownload> ON_DEMAND_DOWNLOADS = Maps.newConcurrentMap();
    private static final Map<ResourceLocation, Long> ON_DEMAND_BY_MODEL = Maps.newConcurrentMap();
    private static final Map<ResourceLocation, DemandBackoff> ON_DEMAND_BACKOFF = Maps.newConcurrentMap();
    private static final long ON_DEMAND_IDLE_TIMEOUT_MILLIS = 120_000L;
    private static final int MAX_ON_DEMAND_ATTEMPTS = 3;
    /** 评审 16：本轮用加密目录侧车登记、未解析内容的模型数。 */
    private static final AtomicInteger SIDECAR_HITS = new AtomicInteger();

    /**
     * Cache verification, decryption and model parsing can take seconds for a large catalog. Keep this work away
     * from packet ordering and give it a small bounded worker set. A cold catalog can also exceed the client
     * registration window, so its rows are queued from those same workers. Upstream's {@code ClientAssetTransfer} and
     * {@code RemoteCatalogActivation} use asynchronous requests and resource scheduling; this is the smallest 1.7.10
     * adaptation for a catalog supporting both encrypted cache files and direct MXC descriptors. The
     * worker count is capped at four because each admitted parse can temporarily retain a full decoded model graph.
     */
    private static final int CACHE_WORKER_COUNT = Math.max(
        1,
        Math.min(
            4,
            Runtime.getRuntime()
                .availableProcessors()));
    private static final ThreadPoolExecutor CACHE_LOAD_EXECUTOR = new ThreadPoolExecutor(
        CACHE_WORKER_COUNT,
        CACHE_WORKER_COUNT,
        0L,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(Math.max(CACHE_WORKER_COUNT, 16)),
        new ThreadFactory() {

            @Override
            public Thread newThread(Runnable task) {
                Thread thread = new Thread(task, "YSMU-model-cache-sync");
                thread.setDaemon(true);
                return thread;
            }
        },
        // Never let a saturated cache lane run parsing on the packet/session monitor.
        new ThreadPoolExecutor.AbortPolicy());

    /** Completed downloads use separate workers so model parsing cannot starve packet ingestion or server work. */
    private static final int DOWNLOAD_PARSE_WORKER_COUNT = Math.max(
        1,
        Math.min(
            4,
            Math.min(
                Runtime.getRuntime()
                    .availableProcessors(),
                Config.THREAD_COUNT)));
    // A slot owns a complete encrypted download until its parse task finishes. Keep one payload per parser worker;
    // allowing a second full payload to queue behind each worker multiplies the heap peak without increasing parse
    // throughput, which is especially costly on the 1.7.10 client.
    private static final Semaphore DOWNLOAD_PARSE_SLOTS = new Semaphore(DOWNLOAD_PARSE_WORKER_COUNT);
    private static final AtomicInteger DOWNLOAD_PARSE_THREAD_ID = new AtomicInteger();
    private static final ThreadPoolExecutor DOWNLOAD_PARSE_EXECUTOR = new ThreadPoolExecutor(
        DOWNLOAD_PARSE_WORKER_COUNT,
        DOWNLOAD_PARSE_WORKER_COUNT,
        0L,
        TimeUnit.MILLISECONDS,
        new ArrayBlockingQueue<>(DOWNLOAD_PARSE_WORKER_COUNT),
        task -> {
            Thread thread = new Thread(task, "YSMU-model-download-parse-" + DOWNLOAD_PARSE_THREAD_ID.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        },
        new ThreadPoolExecutor.AbortPolicy());

    private static volatile int syncStep = 1;
    /**
     * 行 46 SHOW_MODEL_LOAD_CHAT：本轮同步的聊天统计。{@code syncStartMs} 在 packet03 索引到达时打点，
     * {@code syncTotalModels} 是本轮索引条目数（packet03 的 serverModelCount）。参考分支把这两个值放在
     * {@code ClientModelManager}（{@code SYNC_TOTAL} / 会话级 {@code syncStartTimeMs}）；它们只被这条聊天消息
     * 读，所以本仓按最小改动留在本类，不动 ClientModelManager。
     */
    private static volatile long syncStartMs;
    private static volatile int syncTotalModels;
    /** N-11: session of the round in progress, learned from the server payload. */
    private static volatile int currentSessionId;
    /** Local fence also distinguishes two compatibility rounds whose wire session id is 0. */
    private static volatile long syncToken;
    /** Per-round callback fence and bounded admission for client-thread model registrations. */
    private static volatile SyncProgress currentProgress;

    private record ActivationFailures(long generation, List<ClientFailedCatalogEntry> entries) {}

    private static volatile ActivationFailures activationFailures;

    /** ClientCatalogProjection.java:122-133. Publish failures together, after retries and alias registration settle. */
    public static List<ClientFailedCatalogEntry> activationFailures() {
        ActivationFailures snapshot = activationFailures;
        if (snapshot == null || snapshot.generation() != ClientModelManager.currentGeneration()
            || !isTestTransport() && !ServerSwitchState.acceptsCatalog(currentConnection)) return List.of();
        return snapshot.entries()
            .stream()
            .filter(entry -> ClientModelAccess.permitsRuntimeContent(entry.modelId()))
            .filter(entry -> !ClientModelManager.MODELS.containsKey(entry.modelId()))
            .toList();
    }

    /** N-11: session that already ended, used to drop payloads that arrive after the round finished. */
    private static volatile int lastCompletedSessionId;
    private static byte[] key1;
    private static byte[] lastKey;
    // volatile: serverKey/clientKey are written by the packet-processing (pool) thread and read back from other
    // threads - clientKey by readClientCacheToClearBytes (ClientModelManager.loadRawModelFromCache, playback
    // thread), the two folder/key fields by resetConnectionState on the disconnect thread. The publish path itself
    // reads neither any more: it carries the values in a CacheContext. Same field modifiers as the reference branch.
    private static volatile byte[] serverKey;
    private static volatile byte[] clientKey;
    private static volatile String currentCacheFolderName;
    /** 评审 16：当前连接的受信来源标识；同一地址重连才允许复用内容投影。 */
    private static volatile String currentSourceKey = "unbound";
    // A reconnect may reuse the same projection source, never the former connection's pending sync messages.
    private static volatile NetworkManager currentConnection;
    private static final String LOCAL_SOURCE_KEY = "local";

    static String currentSourceKeyForTest() {
        return currentSourceKey;
    }

    /**
     * Test seam for {@code SameHashHotReconnectCheck}: when set, client-thread work items (model registration and
     * round completion) and client-to-server payloads are routed to the fixture instead of Minecraft/Netty.
     * Production never sets it, so {@link #scheduleOnClientThread} and {@link #sendPayload} keep the exact original
     * call sites.
     */
    private static volatile Consumer<Runnable> clientTaskDispatcher;
    private static volatile Consumer<byte[]> payloadSink;
    private static volatile Consumer<C2SOpenYsmCacheRequest> demandSink;
    /**
     * Test seam: a logical ID whose client-thread registration throws on purpose, so a fixture can prove that one
     * failed ID settles only itself and leaves the other IDs of the same content group untouched.
     */
    private static volatile String registerFailureForTest;
    /**
     * Test seam: runs after a local registration has bound its generation and before it reads/transcodes its cache.
     * A fixture uses it to switch connections while the local task is suspended, which is the ordering the generation
     * fence has to survive.
     */
    @Nullable
    private static volatile Runnable localRegistrationFenceForTest;
    /**
     * Test seam: counts of the last finished round, captured before {@link #finalizeCompletion} resets the progress.
     * Guarded by the progress lock; this field only lets a headless fixture assert the round's final numbers.
     */
    private static volatile CompletionFeedback lastCompletion;

    static void installTestTransportForTest(Consumer<Runnable> dispatcher, Consumer<byte[]> sink) {
        installTestTransportForTest(dispatcher, sink, null);
    }

    static void installTestTransportForTest(Consumer<Runnable> dispatcher, Consumer<byte[]> sink,
        Consumer<C2SOpenYsmCacheRequest> requests) {
        clientTaskDispatcher = dispatcher;
        payloadSink = sink;
        demandSink = requests;
        registerFailureForTest = null;
        lastCompletion = null;
    }

    /** Test seam: make the registration of exactly this logical ID fail inside its client-thread task. */
    static void failRegistrationForTest(@Nullable String modelId) {
        registerFailureForTest = modelId;
    }

    static void installLocalRegistrationFenceForTest(@Nullable Runnable fence) {
        localRegistrationFenceForTest = fence;
    }

    private static void passLocalRegistrationFenceForTest() {
        Runnable fence = localRegistrationFenceForTest;
        if (fence != null) {
            fence.run();
        }
    }

    static void installMxcTransportForTest(Consumer<MxcAssetPacket.Page> requests, LongConsumer cancels) {
        mxcTestTransport = new ClientMxcTransfers.Transport(requests, cancels);
    }

    static void installPresentationTransportForTest(
        Function<PresentationPacket.Icon, CompletableFuture<byte[]>> request) {
        testPresentationRequest = request;
    }

    static void clearTestTransportForTest() {
        clientTaskDispatcher = null;
        payloadSink = null;
        demandSink = null;
        mxcTestTransport = null;
        testPresentationRequest = null;
    }

    /** Test seam: enter the packet-03 stage without the encrypted handshake, as {@code handlePacket01} leaves it. */
    static void preparePacket03ForTest() {
        syncStep = 3;
    }

    static int sidecarHitsForTest() {
        return SIDECAR_HITS.get();
    }

    static int pendingModelsForTest() {
        SyncProgress progress = currentProgress;
        return progress == null ? 0 : progress.pendingModels;
    }

    static int pendingRegistrationsForTest() {
        SyncProgress progress = currentProgress;
        return progress == null ? 0 : progress.pendingRegistrations.get();
    }

    static boolean cacheProcessingCompleteForTest() {
        SyncProgress progress = currentProgress;
        if (progress == null) {
            return false;
        }
        synchronized (progress) {
            return progress.cacheProcessingComplete;
        }
    }

    static Object currentProgressForTest() {
        return currentProgress;
    }

    static Object serverModelForTest(long hash1, long hash2) {
        return SERVER_MODELS.get(new UUID(hash1, hash2));
    }

    static boolean localPlayerGroupSelectedForTest(long hash1, long hash2) {
        ServerModelContext context = SERVER_MODELS.get(new UUID(hash1, hash2));
        return context != null && localPlayerSelectionMatches(context);
    }

    static CompletionFeedback lastCompletionForTest() {
        return lastCompletion;
    }

    /** Returns a download permit the fixture claimed through a simulated packet 04. */
    static void releaseDownloadSlotForTest(long hash1, long hash2) {
        releaseDownloadSlot(SERVER_MODELS.get(new UUID(hash1, hash2)));
    }

    /** Drops the in-process content projections without changing the trusted source (fixture isolation). */
    static void clearProjectionsForTest() {
        synchronized (PROJECTIONS) {
            PROJECTIONS.clear();
            projectionBytes = 0L;
        }
    }

    static void scheduleOnClientThread(Runnable task) {
        Consumer<Runnable> dispatcher = clientTaskDispatcher;
        if (dispatcher != null) {
            dispatcher.accept(task);
            return;
        }
        Minecraft.getMinecraft()
            .func_152344_a(task);
    }

    private static boolean isTestTransport() {
        return payloadSink != null;
    }

    private static boolean acceptsDemand(NetworkManager connection) {
        return connection == null ? isTestTransport() && demandSink != null
            : ServerSwitchState.acceptsCatalog(connection);
    }

    /** Headless snapshot of one finished round; production behavior is unchanged by recording it. */
    static final class CompletionFeedback {

        final int status;
        final int loaded;
        final int downloaded;
        final int cacheHits;
        final int total;

        CompletionFeedback(int status, int loaded, int downloaded, int cacheHits, int total) {
            this.status = status;
            this.loaded = loaded;
            this.downloaded = downloaded;
            this.cacheHits = cacheHits;
            this.total = total;
        }
    }

    /** 内容身份 -> 已解析、不可变的客户端投影；按来源隔离，处处有界。 */
    private static final int MAX_PROJECTIONS = 256;
    private static final long MAX_PROJECTION_BYTES = 128L * 1024 * 1024;
    private static final Map<String, ParsedProjection> PROJECTIONS = new LinkedHashMap<>(16, 0.75f, true);
    private static long projectionBytes;

    private OpenYsmModelSyncClient() {}

    public static void handlePayload(NetworkManager connection, int sessionId, byte[] data) {
        // ClientAssetTransfer.java:414-432. A new offer on this same 1.7 connection retires queued work too.
        // Packet 01 resets the owner before sending 02, so the subsequent 03 already belongs to that new owner.
        long token = syncToken;
        if (connection != currentConnection || !ServerSwitchState.acceptsCatalog(connection)) return;
        ThreadTools.THREAD_POOL.submit(() -> processServerData(connection, token, sessionId, data));
    }

    /**
     * 评审 16：连接建立时冻结“受信来源”。同一远端地址视为同一来源，允许下次同步复用内容投影；
     * 换服务器则清空，避免把上一个服务器的内容当成当前服务器的授权结果。
     */
    public static synchronized void beginConnection(@Nullable NetworkManager manager) {
        if (currentConnection != manager) {
            if (currentConnection != null) clearConnectionState();
            currentConnection = manager;
        }
        // P3-01: a new connection starts a new send-record generation. The disconnect path clears it too; this covers a
        // switch that reaches the new server without the old connection's cleanup having run to completion.
        SyncModelInfo.resetSendTracesForConnection();
        String next;
        if (manager == null) {
            next = "unknown";
        } else {
            Object remote = manager.getSocketAddress();
            next = remote == null ? "connection:" + System.identityHashCode(manager) : remote.toString();
        }
        if (!next.equals(currentSourceKey)) {
            synchronized (PROJECTIONS) {
                PROJECTIONS.clear();
                projectionBytes = 0L;
            }
            currentSourceKey = next;
            ysmu.LOG.info("YSM content projection source set to {}", next);
        }
    }

    public static synchronized void resetConnectionState() {
        resetConnectionState(false);
    }

    private static void resetConnectionState(boolean keepPublishedCatalog) {
        SyncProgress previousProgress = currentProgress;
        if (previousProgress != null) {
            synchronized (previousProgress) {
                previousProgress.downloadRequests.clear();
                previousProgress.downloadRequestKey = null;
                previousProgress.downloadPumpRequested = false;
            }
        }
        // Return requests that were still waiting on network data. A completed payload transfers ownership of its
        // reservation to the parse task, which must retain it until its large byte arrays and decoded graph are gone.
        for (ServerModelContext context : SERVER_MODELS.values()) {
            if (!context.downloadParseTaskSubmitted) releaseDownloadSlot(context);
        }
        syncToken++;
        syncStep = 1;
        syncStartMs = 0L;
        syncTotalModels = 0;
        currentSessionId = 0;
        currentProgress = null;
        key1 = null;
        lastKey = null;
        serverKey = null;
        // NOTE: clientKey is intentionally KEPT — the model's own sound bytes are
        // re-read from the encrypted client cache after the sync teardown (which also
        // calls resetConnectionState) and are decrypted with it
        // (ClientModelManager.loadRawModelFromCache → readClientCacheToClearBytes).
        // It is only cleared on disconnect (clearConnectionState). Same split as the
        // reference branch's resetConnectionState/clearConnectionState.
        currentCacheFolderName = null;
        localPlayerModelPath = null;
        // P2-07: clear the timeline snapshot at the boundary itself, not only when the next tick observes null. The
        // reset (packet 01) and markSyncStart (packet 03) can both complete before that tick, and markSyncStart would
        // then prefill the previous round's A and treat the new B as an already-seen selection.
        // updateLocalPlayerSelection(null) forwards the same clear; this closes the window before it runs.
        ClientPerfTimeline.markSelection(null);
        SyncModelInfo.resetSendTracesForConnection();
        SERVER_MODELS.clear();
        // RemoteCatalogActivation.java:279-286. Only a successful round hands its active content
        // channel to later runtime requests. Retire a pending metadata page after invalidating its token.
        if (!keepPublishedCatalog && previousProgress != null) {
            replaceRemoteCatalog(Map.of(), ClientModelManager.currentGeneration());
        }
    }

    public static synchronized void clearConnectionState() {
        resetConnectionState();
        synchronized (ON_DEMAND_STATE_LOCK) {
            clearOnDemandDownloads();
            if (remoteTransfers != null) remoteTransfers.close();
            REMOTE_MODELS = Map.of();
            remoteTransfers = null;
            currentConnection = null;
        }
        activationFailures = null;
        lastCompletedSessionId = 0;
        clientKey = null;
    }

    /** True when this connection advertised an OpenYSM model whose full cache can be fetched on first use. */
    public static boolean isRemoteModel(ResourceLocation modelId) {
        if (modelId == null) return false;
        RemoteModelDescriptor descriptor = remoteDescriptor(modelId);
        return descriptor != null && descriptor.context.activation != Activation.FAILED
            && descriptor.generation == ClientModelManager.currentGeneration()
            && descriptor.connection == currentConnection
            && acceptsDemand(descriptor.connection);
    }

    /**
     * Starts or keeps waiting for one cache transfer. Called from the shared geometry request point, so repeated frame
     * requests collapse to one transfer and never block the render thread.
     * ClientAssetTransfer.java:161-184 is the upstream model-file demand point. Direct MXC sources fetch
     * missing chunks by page. Other sources still use bounded fragments of an encrypted model cache.
     *
     * @return true while the caller should keep waiting for this connection-owned model
     */
    public static boolean requestModelCache(ResourceLocation modelId) {
        return requestModelCache(modelId, false);
    }

    /**
     * ModelRenderTargetCache.java:220-247,416-443. The 1.7 target owner counts bound interests for
     * all parts of one catalog id. A direct request has no lease to release and shares the same flight
     * through delivery, even if the last entity or preview goes away.
     */
    public static boolean requestModelCache(ResourceLocation modelId, boolean bound) {
        if (modelId == null) return false;
        PendingOnDemandDownload pending;
        synchronized (ON_DEMAND_STATE_LOCK) {
            RemoteModelDescriptor descriptor = remoteDescriptor(modelId);
            if (!isCurrentRemoteDescriptor(descriptor)) return false;
            ResourceLocation mainId = descriptor.modelId;
            if (!ClientModelAccess.permitsRuntimeContent(mainId)) return false;
            // ActivationSnapshot.java:56-68. Packet 03 also probes whole-cache entries. Wait for
            // their local file association before allowing a selected model to request a download.
            Activation activation = descriptor.context.activation;
            if (activation != Activation.READY) return activation == Activation.PENDING;

            long now = System.currentTimeMillis();
            Long currentId = ON_DEMAND_BY_MODEL.get(mainId);
            if (currentId != null) {
                PendingOnDemandDownload current = ON_DEMAND_DOWNLOADS.get(currentId);
                if (current == null) {
                    ON_DEMAND_BY_MODEL.remove(mainId, currentId);
                } else if (!expireOnDemand(current, now)) {
                    if (!bound) current.boundOnly = false;
                    return true;
                }
            }
            DemandBackoff backoff = ON_DEMAND_BACKOFF.get(mainId);
            if (backoff != null) {
                if (backoff.terminal) return false;
                if (now < backoff.retryAt) return true;
            }
            if (!DOWNLOAD_PARSE_SLOTS.tryAcquire()) return true;

            long transferId;
            do {
                transferId = RANDOM.nextLong();
            } while (transferId == 0L || ON_DEMAND_DOWNLOADS.containsKey(transferId));
            pending = new PendingOnDemandDownload(transferId, descriptor, bound);
            ON_DEMAND_DOWNLOADS.put(transferId, pending);
            ON_DEMAND_BY_MODEL.put(mainId, transferId);
            try {
                if (descriptor.context.mxc != null) {
                    var owner = mxcTransfers(descriptor.connection);
                    if (owner == null) throw new IllegalStateException("MXC request outside the published catalog");
                    pending.mxc = owner.new Fetch(descriptor.images.key, descriptor.context.mxc,
                        () -> isCurrentOnDemand(pending), DOWNLOAD_PARSE_EXECUTOR);
                    pending.processing = true;
                } else {
                    var request = new C2SOpenYsmCacheRequest(
                        transferId,
                        descriptor.context.modelId,
                        descriptor.context.hash1,
                        descriptor.context.hash2);
                    sendDemand(descriptor, request);
                    return true;
                }
            } catch (RuntimeException sendFailure) {
                failOnDemand(pending, "request could not be sent");
                ysmu.LOG.warn("Could not request OpenYSM cache for {}", mainId, sendFailure);
                return true;
            }
        }
        // A failed prefix can invoke its completion inline. The permit already belongs to this Fetch,
        // including if cancellation wins between admission and start.
        startMxcDownload(pending);
        return true;
    }

    private static void sendDemand(RemoteModelDescriptor descriptor, C2SOpenYsmCacheRequest request) {
        var sink = demandSink;
        if (descriptor.connection == null && sink != null) sink.accept(request);
        else NetworkHandler.CHANNEL.sendToServer(request);
    }

    public static void handleOnDemandFragment(NetworkManager connection, S2COpenYsmCacheFragment message) {
        if (connection == null || connection != currentConnection
            || !ServerSwitchState.acceptsCatalog(connection)
            || message == null
            || !message.valid()) return;
        try {
            ThreadTools.THREAD_POOL.submit(() -> acceptOnDemandFragment(connection, message));
        } catch (RuntimeException rejected) {
            PendingOnDemandDownload pending = ON_DEMAND_DOWNLOADS.get(message.transferId());
            if (pending != null) failOnDemand(pending, "client could not queue a cache fragment");
            ysmu.LOG.warn("Could not queue on-demand OpenYSM cache fragment", rejected);
        }
    }

    /** Client-tick timeout cleanup also covers a model that stopped being visible during its transfer. */
    public static void tickOnDemandDownloads() {
        tickOnDemandDownloads(System.currentTimeMillis());
    }

    static void tickOnDemandDownloads(long now) {
        var owner = remoteTransfers;
        if (owner != null && !owner.matches(currentConnection)) retireSupersededCatalog(owner);
        // ModelRenderTargetCache.java:316-342,407-443. Release interests before processing results.
        // A withdrawn request must not be charged as a stalled transfer, even after its first range.
        for (PendingOnDemandDownload pending : ON_DEMAND_DOWNLOADS.values()) {
            if (!retainOnDemand(pending)) continue;
            if (pending.descriptor.generation != ClientModelManager.currentGeneration()) {
                failOnDemand(pending, "catalog superseded");
            } else expireOnDemand(pending, now);
        }
        if (owner != null && owner.matches(currentConnection)) owner.expire(now, ON_DEMAND_IDLE_TIMEOUT_MILLIS);
    }

    private static boolean retainOnDemand(PendingOnDemandDownload pending) {
        if (ON_DEMAND_DOWNLOADS.get(pending.transferId) != pending) return false;
        var id = pending.descriptor.modelId;
        boolean permitted = ClientModelAccess.permitsRuntimeContent(id);
        // Ask the actual target owner outside the network locks. A direct caller may meanwhile have
        // joined this request, so check that interest again under the same lock as admission.
        if (permitted && (!pending.boundOnly || ClientModelManager.hasModelTargetInterest(id))) return true;
        synchronized (ON_DEMAND_STATE_LOCK) {
            if (permitted && !pending.boundOnly) return ON_DEMAND_DOWNLOADS.get(pending.transferId) == pending;
            if (!removeOnDemand(pending)) return false;
        }
        // ClientAssetTransfer.java:587-598,714-736. Unlink before notifying the server. A running
        // parser or MXC worker returns its own permit when it exits.
        ClientMxcTransfers.Fetch transfer;
        boolean cancelCache;
        synchronized (pending) {
            transfer = pending.mxc;
            cancelCache = !pending.processing && pending.descriptor.context.mxc == null;
            if (!pending.processing) pending.releaseSlot();
        }
        if (transfer != null) transfer.cancel();
        if (cancelCache && isCurrentRemoteDescriptor(pending.descriptor)) {
            try {
                sendDemand(pending.descriptor, C2SOpenYsmCacheRequest.cancel(pending.transferId));
            } catch (RuntimeException unavailable) {
                ysmu.LOG.debug("Could not cancel OpenYSM cache request {}", pending.transferId, unavailable);
            }
        }
        return false;
    }

    // ClientAssetTransfer.java:414-432. A legacy publication can advance the shared 1.7 generation
    // without closing the connection. Its predecessor can no longer receive even a first range.
    private static synchronized void retireSupersededCatalog(ClientMxcTransfers owner) {
        if (owner != remoteTransfers || owner.matches(currentConnection)) return;
        if (currentProgress != null && syncStep >= 3) resetConnectionState();
        else replaceRemoteCatalog(Map.of(), ClientModelManager.currentGeneration());
    }

    // ResourceDispatchWorker.java:244-268,315-327. A whole-file transfer also waits in the FIFO.
    // MXC owns an idle clock per page, including a prefix shared with independent image readers.
    private static boolean expireOnDemand(PendingOnDemandDownload pending, long now) {
        synchronized (pending) {
            if (pending.processing || pending.fragments.received == 0
                || now - pending.lastProgressAt < ON_DEMAND_IDLE_TIMEOUT_MILLIS) return false;
            failOnDemand(pending, "timed out");
            return true;
        }
    }

    private static void acceptOnDemandFragment(NetworkManager connection, S2COpenYsmCacheFragment message) {
        if (connection != currentConnection || !acceptsDemand(connection)) return;
        PendingOnDemandDownload pending = ON_DEMAND_DOWNLOADS.get(message.transferId());
        if (pending == null || pending.processing || pending.descriptor.context.mxc != null) return;
        if (!retainOnDemand(pending)) return;
        RemoteModelDescriptor descriptor = pending.descriptor;
        if (descriptor.connection != connection || descriptor.generation != ClientModelManager.currentGeneration()
            || descriptor.context.hash1 != message.hash1()
            || descriptor.context.hash2 != message.hash2()
            || !descriptor.context.modelId.equals(message.modelId())) {
            failOnDemand(pending, "response identity did not match the request");
            return;
        }
        if (message.status() == S2COpenYsmCacheFragment.STATUS_FAILED) {
            failOnDemand(pending, "server refused or could not read the cache");
            return;
        }

        byte[] fragmentBytes = message.data();
        ByteBuf fragment = Unpooled.wrappedBuffer(fragmentBytes);
        final byte[] encryptedCache;
        synchronized (pending) {
            if (ON_DEMAND_DOWNLOADS.get(pending.transferId) != pending || pending.processing) {
                fragment.release();
                return;
            }
            int receivedBefore = pending.fragments.received;
            boolean accepted;
            try {
                accepted = pending.fragments
                    .accept(message.totalLength(), message.offset(), fragmentBytes.length, fragment);
            } finally {
                fragment.release();
            }
            if (!accepted) {
                failOnDemand(pending, "server sent an invalid cache fragment");
                return;
            }
            if (pending.fragments.received > receivedBefore) pending.lastProgressAt = System.currentTimeMillis();
            if (!pending.fragments.complete()) return;
            pending.processing = true;
            encryptedCache = pending.fragments.payload;
            pending.fragments.payload = null;
        }
        try {
            DOWNLOAD_PARSE_EXECUTOR.execute(() -> processOnDemandCache(pending, encryptedCache, null));
        } catch (RejectedExecutionException rejected) {
            // A concurrent disconnect already removed this transfer. No parser will run to return its permit.
            pending.releaseSlot();
            failOnDemand(pending, "client could not queue the cache parse");
            ysmu.LOG.warn("OpenYSM on-demand cache parse queue rejected {}", descriptor.modelId, rejected);
        }
    }

    private static void startMxcDownload(PendingOnDemandDownload pending) {
        var descriptor = pending.descriptor;
        pending.mxc.start(descriptor.images, (prepared, failure) -> {
            pending.mxc = null;
            if (failure == null) {
                processOnDemandCache(pending, null, prepared);
                return;
            }
            try {
                if (retainOnDemand(pending) && isCurrentOnDemand(pending)) {
                    ysmu.LOG.warn("Could not prepare remote MXC for {}", descriptor.modelId, failure);
                }
                // An explicit cancellation already unlinked the pending download, possibly under its own lock.
                if (ON_DEMAND_DOWNLOADS.get(pending.transferId) == pending) finishOnDemand(pending, false);
            } finally {
                pending.releaseSlot();
            }
        });
    }

    private static void processOnDemandCache(PendingOnDemandDownload pending, @Nullable byte[] serverCacheBytes,
        @Nullable MxcContainer prepared) {
        RemoteModelDescriptor descriptor = pending.descriptor;
        boolean registrationQueued = false;
        try {
            if (!retainOnDemand(pending) || !isCurrentOnDemand(pending)) return;
            byte[] clientCache;
            ParsedProjection projection;
            if (prepared != null) {
                var raw = MxcModelReader.readRuntime(prepared);
                raw.modelId = descriptor.context.modelId;
                // ConvertedContainerAdmission.java:36-50. Only after verifying the container
                // restore the published 1.7 revision for config, roaming and the reopenable v32 file.
                if (descriptor.context.sourceRevision != null)
                    raw.properties.sha256 = descriptor.context.sourceRevision;
                if (!isCurrentOnDemand(pending)) return;
                // RemoteModelContent.java:182-203. The verified chunks are already the source for this draw.
                // 1.7.10 reopens an encrypted v32 file for sound and after eviction. Its client and server
                // files share a codec, so encode directly for this client without a second model parse.
                try (var serialized = YSMBinarySerializer.serialize(raw, 32, true)) {
                    clientCache = YsmCrypt.encryptServerCacheBuffer(
                        serialized,
                        descriptor.cacheContext.contextClientKey,
                        descriptor.context.hash1,
                        descriptor.context.hash2);
                }
                if (clientCache.length > MAX_MODEL_CACHE_BYTES) throw new IOException("MXC client cache exceeds limit");
                if (!isCurrentOnDemand(pending)) return;
                projection = projectModel(raw, descriptor.context, null, pending);
            } else {
                var transcoded = YsmCrypt.transcodeServerDataToClientCacheWithClear(
                    serverCacheBytes,
                    descriptor.serverKey,
                    descriptor.cacheContext.contextClientKey,
                    descriptor.context.hash1,
                    descriptor.context.hash2);
                if (!isCurrentOnDemand(pending)) return;
                clientCache = transcoded.clientCache();
                projection = parseModel(transcoded.clearPayload(), descriptor.context, null, pending);
            }
            String cacheFileName = descriptor.cacheContext
                .cacheFileName(descriptor.context.hash1, descriptor.context.hash2);
            if (cacheFileName == null) throw new IOException("Could not derive the client cache file name");
            if (projection == null || !isCurrentOnDemand(pending)) return;
            File outFile = new File(descriptor.cacheContext.cacheDir(), cacheFileName);
            writeCacheAtomically(outFile, clientCache);
            if (!isCurrentOnDemand(pending)) return;
            publishRemoteCache(cacheFileName, clientCache, descriptor.context.hash1, descriptor.context.hash2);
            if (!isCurrentOnDemand(pending)) return;
            cacheProjection(descriptor.sourceKey, descriptor.context, projection);
            // RemoteModelStore.java:480-495,791-802. Keep the transfer current through delivery. A disconnect
            // or catalog replacement can retire it while the client-thread callback is still queued.
            registrationQueued = registerParsedProjection(
                projection,
                descriptor.context,
                descriptor.cacheContext,
                descriptor.generation,
                registered -> finishOnDemand(pending, registered),
                null,
                false,
                null,
                pending);
        } catch (Throwable failure) {
            if (isCurrentOnDemand(pending)) {
                ysmu.LOG.warn("OpenYSM client failed to process on-demand cache for {}", descriptor.modelId, failure);
            }
        } finally {
            if (!registrationQueued) finishOnDemand(pending, false);
            pending.releaseSlot();
        }
    }

    private static void finishOnDemand(PendingOnDemandDownload pending, boolean registered) {
        if (!registered && !retainOnDemand(pending)) return;
        synchronized (ON_DEMAND_STATE_LOCK) {
            RemoteModelDescriptor descriptor = pending.descriptor;
            if (!removeOnDemand(pending) || !isCurrentRemoteDescriptor(descriptor)) return;
            if (registered) {
                ON_DEMAND_BACKOFF.remove(descriptor.modelId);
                ysmu.LOG.info("OpenYSM client fetched model cache on demand for {}", descriptor.modelId);
            } else if (ClientModelAccess.permitsRuntimeContent(descriptor.modelId)) {
                noteOnDemandFailure(descriptor.modelId);
            }
        }
    }

    private static boolean isCurrentOnDemand(PendingOnDemandDownload pending) {
        return pending != null && ON_DEMAND_DOWNLOADS.get(pending.transferId) == pending
            && isCurrentRemoteDescriptor(pending.descriptor)
            && ClientModelAccess.permitsRuntimeContent(pending.descriptor.modelId);
    }

    private static boolean isCurrentRemoteDescriptor(RemoteModelDescriptor descriptor) {
        return descriptor != null && REMOTE_MODELS.get(descriptor.modelId) == descriptor
            && descriptor.generation == ClientModelManager.currentGeneration()
            && descriptor.connection == currentConnection
            && acceptsDemand(descriptor.connection);
    }

    @Nullable
    private static RemoteModelDescriptor remoteDescriptor(ResourceLocation modelId) {
        RemoteModelDescriptor descriptor = REMOTE_MODELS.get(modelId);
        return descriptor != null ? descriptor : REMOTE_MODELS.get(ModelIdUtil.getParentModelId(modelId));
    }

    private static void failOnDemand(PendingOnDemandDownload pending, String reason) {
        synchronized (pending) {
            if (!removeOnDemand(pending)) return;
            if (isCurrentRemoteDescriptor(pending.descriptor)
                && ClientModelAccess.permitsRuntimeContent(pending.descriptor.modelId))
                noteOnDemandFailure(pending.descriptor.modelId);
            var transfer = pending.mxc;
            if (transfer != null) transfer.cancel();
            // A cancelled parser may still be unwinding from transcode or disk IO. Keep its memory permit until its
            // finally block runs, so another download cannot exceed the parser's bounded full-payload budget.
            if (!pending.processing) pending.releaseSlot();
        }
        if (isCurrentRemoteDescriptor(pending.descriptor)) {
            ysmu.LOG.warn("OpenYSM on-demand cache request for {} {}", pending.descriptor.modelId, reason);
        }
    }

    private static boolean removeOnDemand(PendingOnDemandDownload pending) {
        if (!ON_DEMAND_DOWNLOADS.remove(pending.transferId, pending)) return false;
        ON_DEMAND_BY_MODEL.remove(pending.descriptor.modelId, pending.transferId);
        return true;
    }

    private static void noteOnDemandFailure(ResourceLocation modelId) {
        ON_DEMAND_BACKOFF.compute(modelId, (ignored, previous) -> {
            int attempts = previous == null ? 1 : previous.attempts + 1;
            long delay = Math.min(30_000L, 1_000L << Math.min(attempts, 5));
            return new DemandBackoff(attempts, System.currentTimeMillis() + delay, attempts >= MAX_ON_DEMAND_ATTEMPTS);
        });
    }

    private static void clearOnDemandDownloads() {
        synchronized (ON_DEMAND_STATE_LOCK) {
            for (PendingOnDemandDownload pending : ON_DEMAND_DOWNLOADS.values()) {
                synchronized (pending) {
                    ON_DEMAND_DOWNLOADS.remove(pending.transferId, pending);
                    ON_DEMAND_BY_MODEL.remove(pending.descriptor.modelId, pending.transferId);
                    var transfer = pending.mxc;
                    if (transfer != null) transfer.cancel();
                    if (!pending.processing) pending.releaseSlot();
                }
            }
            ON_DEMAND_DOWNLOADS.clear();
            ON_DEMAND_BY_MODEL.clear();
            ON_DEMAND_BACKOFF.clear();
        }
    }

    private static void addRemoteDescriptor(Map<ResourceLocation, RemoteModelDescriptor> target,
        ServerModelContext context, long generation, byte[] sessionServerKey, CacheContext cacheContext,
        NetworkManager connection) {
        ResourceLocation modelId = new ResourceLocation(ysmu.MODID, context.modelId);
        target.put(
            modelId,
            new RemoteModelDescriptor(
                modelId,
                context,
                generation,
                Arrays.copyOf(sessionServerKey, sessionServerKey.length),
                cacheContext,
                connection,
                currentSourceKey));
    }

    static ClientMxcTransfers mxcTransfers(NetworkManager connection) {
        var owner = remoteTransfers;
        return owner != null && connection == currentConnection
            && owner.matches(connection)
            && acceptsDemand(connection) ? owner : null;
    }

    /** ClientAssetRepository.java:313-364. An image belongs to one catalog entry, including across reloads. */
    @Nullable
    public static Object presentationIdentity(ResourceLocation modelId) {
        var descriptor = modelId == null ? null : remoteDescriptor(modelId);
        return isCurrentRemoteDescriptor(descriptor) && descriptor.images != null
            && descriptor.context.activation == Activation.READY
            && ClientModelAccess.permitsRuntimeContent(descriptor.modelId) ? descriptor : null;
    }

    @Nullable
    public static CompletableFuture<RawYsmModel.RawImage> requestPresentation(ResourceLocation modelId,
        MxcPresentation.Kind kind, int index) {
        var descriptor = modelId == null ? null : remoteDescriptor(modelId);
        if (!isCurrentRemoteDescriptor(descriptor) || descriptor.images == null
            || descriptor.context.activation != Activation.READY
            || !ClientModelAccess.permitsRuntimeContent(descriptor.modelId)) return null;
        var owner = mxcTransfers(descriptor.connection);
        if (owner == null) return null;
        var test = testPresentationRequest;
        return descriptor.images
            .request(owner, kind, index, isTestTransport() && test != null ? test : ClientPreviews.INSTANCE::icon);
    }

    @Nullable
    private static RemoteModelDescriptor thumbnailDescriptor(PreviewKey key) {
        if (key == null) return null;
        var entry = REMOTE_MODELS.get(new ResourceLocation(ysmu.MODID, key.model()));
        return isCurrentRemoteDescriptor(entry) && entry.images != null && key.equals(entry.images.key) ? entry : null;
    }

    public static boolean pendingLocalThumbnail(PreviewKey key) {
        var entry = thumbnailDescriptor(key);
        return entry != null && entry.context.activation == Activation.PENDING
            && ClientModelAccess.permitsRuntimeContent(entry.modelId);
    }

    /** ClientPreviewGenerator.java:256-284. Read the bound container's own thumbnail on the preview worker. */
    @Nullable
    public static PreviewStore.Embedded localThumbnail(PreviewKey key) throws IOException {
        var entry = thumbnailDescriptor(key);
        if (entry == null) return null;
        if (entry.context.activation != Activation.READY || !ClientModelAccess.permitsRuntimeContent(entry.modelId))
            throw new IOException("MXC thumbnail is unavailable");
        var source = entry.images.localSource();
        if (source == null || !source.hasThumbnail()) return null;
        return () -> source.readThumbnail(
            () -> !isCurrentRemoteDescriptor(entry) || !ClientModelAccess.permitsRuntimeContent(entry.modelId)
                || !source.allowedForTransfer());
    }

    private static void replaceRemoteCatalog(Map<ResourceLocation, RemoteModelDescriptor> snapshot, long generation) {
        var transfers = snapshot.values()
            .stream()
            .anyMatch(entry -> entry.context.mxc != null)
                ? new ClientMxcTransfers(
                    currentConnection,
                    generation,
                    new OpenYsmAssetChannel(key1),
                    isTestTransport() ? mxcTestTransport : null)
                : null;
        synchronized (ON_DEMAND_STATE_LOCK) {
            clearOnDemandDownloads();
            if (remoteTransfers != null) remoteTransfers.close();
            remoteTransfers = transfers;
            REMOTE_MODELS = Collections.unmodifiableMap(new LinkedHashMap<>(snapshot));
        }
    }

    /**
     * 行 45 {@code SHOW_LOADING_PROGRESS}: the read-only view the HUD progress overlay draws
     * ({@code com.fox.ysmu.client.ClientEventHandler#renderSyncProgress}).
     * <p>
     * The reference keeps this state on {@code ClientModelManager} ({@code SYNC_IN_PROGRESS} / {@code SYNC_TOTAL} /
     * {@code SYNC_LOADED} / {@code SYNC_CURRENT_MODEL}, reference {@code client/ClientModelManager.java:85-93},
     * written from reference {@code client/sync/OpenYsmModelSyncClient.java:236-239}), but this port's counters
     * already live in this class ({@code syncStep} / {@code syncTotalModels}); the loaded count belongs to the
     * current session's {@link SyncProgress}.
     * Copying the reference's declaration site would produce a second copy of the same state, so only these
     * read-only outlets were added and the sync logic itself is untouched.
     * <p>
     * "A round is in flight" is {@code syncStep >= 2}: {@code syncStep} starts at 1, becomes 2 in
     * {@code handlePacket01}, becomes 3 in {@code sendPacket04}, and {@code sendComplete} ->
     * {@code resetConnectionState} puts it back to 1 - so 1 is idle (including just-finished) and 2/3 are a round in
     * flight. It is <b>not</b> a percentage; the overlay uses it only as the gate, exactly as the reference uses
     * {@code SYNC_IN_PROGRESS}.
     */
    public static boolean isSyncInProgress() {
        return syncStep >= 2;
    }

    /**
     * 行 45: the model count this round's index declared ({@code handlePacket03}'s {@code serverModelCount}), or 0
     * while it is still unknown - the state the reference spells {@code SYNC_TOTAL = -1} and the overlay draws as an
     * indeterminate bar. It is the total, not the remaining count: {@code pendingModelsCount} only covers the cache
     * misses still downloading, while the cache hits were already registered inside {@code handlePacket03}.
     */
    public static int syncTotal() {
        return syncTotalModels;
    }

    /**
     * 行 45: models registered by this round so far (cache hits in {@code handlePacket03} plus downloads completed
     * in {@code handlePacket05}), i.e. the same counter {@code sendComplete} reports as {@code loaded}.
     * <p>
     * A model the client cannot bridge ({@code parseAndRegisterModel} answers false) is not counted, so the bar can
     * disappear below 100% - the reference's {@code SYNC_LOADED} has the same property, and the completion message
     * is where the failure count is reported (row 46).
     * <p>
     * <b>What is deliberately absent:</b> the reference's fourth item, the name of the model being loaded
     * ({@code SYNC_CURRENT_MODEL}). This port has no such field - {@code handlePacket03}/{@code handlePacket05} only
     * put {@code context.modelId} in log lines - and the owner's ruling was to <b>not</b> add tracking for it, so the
     * overlay degrades to the counter without a name (see {@code ClientEventHandler#renderSyncProgress}).
     */
    public static int syncLoaded() {
        SyncProgress progress = currentProgress;
        return progress == null ? 0 : progress.loadedCount();
    }

    private static synchronized void processServerData(NetworkManager connection, long token, int sessionId,
        byte[] packetBytes) {
        if (connection != currentConnection || !ServerSwitchState.acceptsCatalog(connection)) return;
        processRoundPacket(token, sessionId, packetBytes);
    }

    /** Called under the session monitor after validating the live Minecraft connection. */
    private static void processRoundPacket(long token, int sessionId, byte[] packetBytes) {
        if (token != syncToken) return;
        if (isStaleSession(sessionId)) {
            // N-11: a payload that belongs to a session which already ended (or to a different, still running one)
            // is dropped before decryption. Decrypting it would fail with the wrong key and the failure handler
            // would send a FAILED feedback that tears down the round that is actually in progress.
            return;
        }
        if (packetBytes == null || packetBytes.length == 0) {
            resetConnectionState();
            return;
        }
        SyncProgress activeProgress = currentProgress;
        if (activeProgress != null && activeProgress.completionStarted) {
            return;
        }

        try {
            if (syncStep == 1) {
                byte[] decrypted = YsmCrypt.decrypt(packetBytes, YsmCrypt.publicKey);
                if (decrypted != null) {
                    handlePacket01(sessionId, decrypted);
                    currentSessionId = sessionId;
                    currentProgress = new SyncProgress(sessionId, syncToken, 0);
                }
            } else if (syncStep == 2) {
                byte[] decrypted = YsmCrypt.decrypt(packetBytes, lastKey);
                if (decrypted != null) {
                    try (YSMByteBuf buf = new YSMByteBuf(Unpooled.wrappedBuffer(decrypted))) {
                        handlePacket03(buf);
                    }
                }
            } else if (syncStep == 3) {
                byte[] decrypted = YsmCrypt.decrypt(packetBytes, key1);
                if (decrypted != null) {
                    try (YSMByteBuf buf = new YSMByteBuf(Unpooled.wrappedBuffer(decrypted))) {
                        handlePacket05(buf);
                    }
                }
            }
        } catch (Exception e) {
            SyncProgress progress = currentProgress;
            if (progress == null || progress.sessionToken != syncToken || progress.sessionId != sessionId) {
                progress = new SyncProgress(sessionId, syncToken, 0);
                currentSessionId = sessionId;
                currentProgress = progress;
            }
            sendComplete(
                progress,
                C2SCompleteFeedback17.STATUS_FAILED,
                e.getClass()
                    .getSimpleName() + ": "
                    + e.getMessage());
            ysmu.LOG.warn("OpenYSM client sync error at step " + syncStep, e);
        }
    }

    private static boolean isStaleSession(int sessionId) {
        if (sessionId == 0) {
            // 0 means "unknown" (a peer that does not stamp its payloads); accept it rather than dropping data.
            return false;
        }
        if (sessionId == lastCompletedSessionId) {
            return true;
        }
        return currentSessionId != 0 && sessionId != currentSessionId;
    }

    private static void handlePacket01(int sessionId, byte[] decryptedBuffer) throws Exception {
        replaceRemoteCatalog(Map.of(), ClientModelManager.currentGeneration());
        resetConnectionState();
        if (decryptedBuffer.length < 56) {
            return;
        }
        key1 = Arrays.copyOfRange(decryptedBuffer, decryptedBuffer.length - 56, decryptedBuffer.length);
        syncStep = 2;

        byte[] garbage = randomGarbage();
        try (YSMByteBuf out = new YSMByteBuf(Unpooled.buffer())) {
            out.writeGarbageHeader(garbage.length, garbage);
            out.writeByte((byte) 0x02);
            out.writeByte((byte) 0x00);
            YsmCrypt.EncryptedPacket encrypted = YsmCrypt.encrypt(out.toArray(), key1, true);
            lastKey = encrypted.nextKey();
            sendPayload(sessionId, encrypted.data());
        }
    }

    private static void handlePacket03(YSMByteBuf buf) throws Exception {
        buf.skipGarbageHeader();
        int type = buf.readVarInt();
        if (type != 3) {
            return;
        }
        ClientPerfTimeline.markSyncStart();

        long folderHash = buf.readVarLong();
        currentCacheFolderName = Long.toHexString(folderHash);
        serverKey = new byte[56];
        buf.getRawBuf()
            .readBytes(serverKey);
        clientKey = new byte[56];
        buf.getRawBuf()
            .readBytes(clientKey);

        SERVER_MODELS.clear();
        List<ServerModelContext> cacheCandidates = new ArrayList<>();
        int serverModelCount = buf.readVarInt();
        // N-06: the advertised count comes from the peer; bound it before allocating or looping.
        if (serverModelCount < 0 || serverModelCount > MAX_SERVER_MODELS) {
            throw new IllegalStateException("Invalid OpenYSM model index size: " + serverModelCount);
        }
        ysmu.LOG.info("OpenYSM client received sync index: models={}", serverModelCount);
        // 行 46：完成时聊天统计的两个输入（参考分支 :236 / :245 在同一步骤打点）。
        syncTotalModels = serverModelCount;
        syncStartMs = System.currentTimeMillis();
        SIDECAR_HITS.set(0);
        SyncProgress progress = currentProgress;
        if (progress == null || progress.sessionToken != syncToken || progress.sessionId != currentSessionId) {
            progress = new SyncProgress(currentSessionId, syncToken, serverModelCount);
            currentProgress = progress;
        }
        synchronized (progress) {
            progress.totalModels = serverModelCount;
            progress.pendingModels = serverModelCount;
            progress.startedMs = syncStartMs;
            progress.catalogGeneration = ClientModelManager.currentGeneration();
        }

        for (int i = 0; i < serverModelCount; i++) {
            long hash1 = buf.readVarLong();
            long hash2 = buf.readVarLong();
            String modelId = buf.readString();
            int customSkinModel = buf.readVarInt();
            int version = buf.readVarInt();
            CatalogLocation location = CatalogAddressCodec.read(buf.getRawBuf());
            int typeOrdinal = buf.readVarInt();
            Type catalogType = typeOrdinal >= 0 && typeOrdinal < Type.values().length ? Type.values()[typeOrdinal]
                : Type.UNKNOWN;
            int textureCount = buf.readVarInt();
            if (textureCount < 0 || textureCount > 64) {
                throw new IllegalStateException("Invalid OpenYSM catalog texture count: " + textureCount);
            }
            List<String> textureNames = new ArrayList<>(textureCount);
            for (int textureIndex = 0; textureIndex < textureCount; textureIndex++) {
                String textureName = buf.readString();
                if (textureName == null || textureName.isEmpty() || textureName.length() > 256) {
                    throw new IllegalStateException("Invalid OpenYSM catalog texture name");
                }
                textureNames.add(textureName);
            }
            int marker = buf.readVarInt();
            MxcAssetPacket.Identity mxc = switch (marker) {
                case 0 -> null;
                case 1, 2 -> MxcAssetPacket.readIdentity(buf.getRawBuf());
                default -> throw new IllegalStateException("Invalid OpenYSM catalog MXC marker");
            };
            String sourceRevision = marker == 2 ? buf.readString() : null;
            if (marker == 2 && !ServerModelInfo.hasWellFormedCacheFileName(sourceRevision))
                throw new IllegalStateException("Invalid converted model source revision");
            // ClientModelSession.java:71,529-539, BuiltinModelCatalog.java:57-70. The intrinsic fallback is
            // supplied locally. Consume its complete wire row and settle it without a descriptor, file or sidecar.
            if (ClientModelManager.isDefaultModelId(new ResourceLocation(ysmu.MODID, modelId))) {
                synchronized (progress) {
                    progress.loadedModels++;
                    progress.pendingModels--;
                }
                continue;
            }
            ServerModelContext context = new ServerModelContext(
                hash1,
                hash2,
                modelId,
                customSkinModel,
                version,
                location,
                catalogType,
                textureNames,
                mxc,
                sourceRevision);
            ServerModelContext canonical = SERVER_MODELS.get(context.uuid);
            if (canonical != null) {
                if (canonical.mxc != null && mxc != null && !Objects.equals(canonical.sourceRevision, sourceRevision))
                    throw new IllegalStateException("Inconsistent converted model cache revisions");
                // 评审 01：同一内容哈希在同一轮出现两个 ID。只下载/读取一份，登记时按每个 ID 各解析一次；
                // 旧路径把后者覆盖进 SERVER_MODELS，先前的 context 永远等不到完成，许可也无法归还。
                canonical.aliases.add(context);
                continue;
            }
            SERVER_MODELS.put(context.uuid, context);

            cacheCandidates.add(context);
        }

        // 评审 09：本地玩家已选中的模型排到本轮候选最前面。选择尚未到达时顺序不变；
        // 不取消已执行的任务、不改变服务端目录语义，只让最该先出现的模型先拿缓存 worker/下载许可。
        prioritizeLocalPlayerModel(cacheCandidates, OpenYsmModelSyncClient::selectionMatchId);
        List<ClientPackInfo> packs = readPackData(buf);
        syncStep = 3;
        final SyncProgress roundProgress = currentProgress;
        final long generation = ClientModelManager.currentGeneration();
        final CacheContext cacheContext = currentCacheContext();
        final Map<ResourceLocation, RemoteModelDescriptor> remoteSnapshot = new LinkedHashMap<>();
        byte[] remoteServerKey = Arrays.copyOf(serverKey, serverKey.length);
        for (ServerModelContext context : SERVER_MODELS.values()) {
            addRemoteDescriptor(remoteSnapshot, context, generation, remoteServerKey, cacheContext, currentConnection);
            for (ServerModelContext alias : context.aliases) {
                addRemoteDescriptor(
                    remoteSnapshot,
                    alias,
                    generation,
                    remoteServerKey,
                    cacheContext,
                    currentConnection);
            }
        }
        replaceRemoteCatalog(remoteSnapshot, generation);
        // ClientAssetTransfer.java:414-432,685-692. Publish before even an empty round can queue completion.
        // completionStarted may already be true when the client thread runs this task.
        scheduleOnClientThread(() -> {
            if (currentProgress == roundProgress && syncToken == roundProgress.sessionToken
                && generation == ClientModelManager.currentGeneration()
                && (isTestTransport() || ServerSwitchState.acceptsCatalog(currentConnection))) {
                ClientPackRegistry.accept(packs, currentConnection, generation);
            }
        });
        // RemoteModelStore.java:294-305,333-342,575-605. Keep index probes AND registration backpressure off the
        // packet/session monitor. One worker owns each distinct content hash, including all its advertised aliases.
        processCacheCandidates(roundProgress, generation, cacheCandidates, cacheContext);
    }

    private static void handlePacket05(YSMByteBuf buf) throws Exception {
        buf.skipGarbageHeader();
        int type = buf.readVarInt();
        if (type != 5) {
            return;
        }

        long hash1 = buf.readVarLong();
        long hash2 = buf.readVarLong();
        UUID uuid = new UUID(hash1, hash2);
        ServerModelContext context = SERVER_MODELS.get(uuid);
        if (context == null) {
            ysmu.LOG.warn("OpenYSM client received unexpected chunk for {}", uuid);
            return;
        }
        // Once submitted, the parser owns the permit. Late data and skip frames cannot settle it again.
        if (context.downloadParseTaskSubmitted) return;
        if (!context.downloadSlotReserved.get()) {
            ysmu.LOG.warn("OpenYSM client received an unrequested chunk for {}; dropping it", context.modelId);
            return;
        }

        int totalSize = buf.readVarInt();
        int chunkOffset = buf.readVarInt();
        int chunkLength = buf.readVarInt();
        if (chunkLength == SKIP_LENGTH) {
            // N-11: the server has no cache file for this model. It counts as neither loaded nor downloaded, but
            // the pending counter has to move so the round can finish.
            ysmu.LOG.warn("OpenYSM server skipped model {} ({})", context.modelId, uuid);
            context.fragments = null;
            releaseDownloadSlot(context);
            finishModelGroup(currentProgress, context, false, false, false);
            pumpDownloadRequests(currentProgress);
            return;
        }
        if (context.fragments == null) context.fragments = new ModelFragments();
        if (!context.fragments.accept(totalSize, chunkOffset, chunkLength, buf.getRawBuf())) {
            context.fragments = null;
            ysmu.LOG.warn(
                "Ignoring malformed OpenYSM model chunk for {}: total={}, offset={}, length={}",
                context.modelId,
                totalSize,
                chunkOffset,
                chunkLength);
            releaseDownloadSlot(context);
            finishModelGroup(currentProgress, context, false, false, false);
            pumpDownloadRequests(currentProgress);
            return;
        }
        if (context.fragments.complete()) {
            final byte[] serverCacheBytes = context.fragments.payload;
            context.fragments = null;
            final long generation = ClientModelManager.currentGeneration();
            final byte[] sessionServerKey = Arrays.copyOf(serverKey, serverKey.length);
            final CacheContext cacheContext = currentCacheContext();
            final SyncProgress progress = currentProgress;
            // The request was admitted against DOWNLOAD_PARSE_SLOTS before packet 04 was sent, so packet ingestion
            // never waits for parser capacity while holding the session monitor.
            // From here, resetConnectionState must leave this permit to the task's finally block.
            context.downloadParseTaskSubmitted = true;
            Runnable parseTask = () -> {
                try {
                    processDownloadedModel(
                        progress,
                        generation,
                        hash1,
                        hash2,
                        serverCacheBytes,
                        sessionServerKey,
                        context,
                        cacheContext);
                } finally {
                    releaseDownloadSlot(context);
                    // 评审 02：旧轮任务归还许可后，必须唤醒"当前有效"的轮次。旧 progress 可能已经被新轮替换，
                    // 而新轮正卡在取不到许可返回；只推进旧 progress 会让新轮没有额外事件就永远不再发请求。
                    pumpDownloadRequests(currentProgress);
                }
            };
            try {
                DOWNLOAD_PARSE_EXECUTOR.execute(parseTask);
            } catch (RuntimeException rejected) {
                // Admission windows keep normal traffic below executor capacity. A rejection is explicit rather
                // than sending a payload-sized parse task to a shared pool or running it on this packet thread.
                context.downloadParseTaskSubmitted = false;
                releaseDownloadSlot(context);
                ysmu.LOG.warn("OpenYSM download parse queue rejected {}", context.modelId, rejected);
                if (progress != null && isCurrentSync(progress.sessionId, progress.sessionToken)) {
                    sendComplete(
                        progress,
                        C2SCompleteFeedback17.STATUS_FAILED,
                        rejected.getClass()
                            .getSimpleName() + ": "
                            + rejected.getMessage());
                }
            }
        }
    }

    private static void processDownloadedModel(SyncProgress progress, long generation, long hash1, long hash2,
        byte[] serverCacheBytes, byte[] sessionServerKey, ServerModelContext context, CacheContext cacheContext) {
        if (progress == null || !isCurrentSync(progress.sessionId, progress.sessionToken)) {
            return;
        }
        try {
            YsmCrypt.TranscodeResult transcoded = YsmCrypt.transcodeServerDataToClientCacheWithClear(
                serverCacheBytes,
                sessionServerKey,
                cacheContext.contextClientKey,
                hash1,
                hash2);
            byte[] clientCacheBytes = transcoded.clientCache();
            String cacheFileName = YSMClientCache.generateCacheFileName(hash1, hash2, cacheContext.contextClientKey);
            if (!isCurrentSync(progress.sessionId, progress.sessionToken)) return;
            File outFile = new File(cacheContext.cacheDir(), cacheFileName);
            writeCacheAtomically(outFile, clientCacheBytes);
            if (!isCurrentSync(progress.sessionId, progress.sessionToken)) return;
            publishRemoteCache(cacheFileName, clientCacheBytes, hash1, hash2);
            // 评审 06b：转码已经得到清楚载荷，不再重新解密刚写出的客户端密文。
            byte[] clearBytes = transcoded.clearPayload();
            // Do not retain the encrypted copies while parsing the clear payload. The file is the durable copy;
            // retaining all three arrays multiplies the peak for every concurrent download.
            clientCacheBytes = null;
            serverCacheBytes = null;
            boolean queued = parseAndQueueModel(clearBytes, context, cacheContext, generation, progress, false, true);
            if (!queued) {
                finishModelGroup(progress, context, false, false, true);
            }
            ysmu.LOG.info("OpenYSM client downloaded and cached {} to {}", context.modelId, outFile);
        } catch (Throwable e) {
            if (isCurrentSync(progress.sessionId, progress.sessionToken)) {
                ysmu.LOG.warn("OpenYSM client download processing failed for {}", context.modelId, e);
                sendComplete(
                    progress,
                    C2SCompleteFeedback17.STATUS_FAILED,
                    e.getClass()
                        .getSimpleName() + ": "
                        + e.getMessage());
            }
        }
    }

    private static void processCacheCandidates(SyncProgress progress, long generation,
        List<ServerModelContext> candidates, CacheContext cacheContext) {
        if (candidates.isEmpty()) {
            markCacheProcessingComplete(progress);
            return;
        }

        int workerCount = Math.min(CACHE_WORKER_COUNT, candidates.size());
        var activation = new RemoteCatalogActivation(progress, generation, remoteTransfers);
        AtomicInteger nextCandidate = new AtomicInteger();
        AtomicInteger remainingWorkers = new AtomicInteger(workerCount);
        for (int worker = 0; worker < workerCount; worker++) {
            try {
                CACHE_LOAD_EXECUTOR.execute(() -> {
                    try {
                        int index;
                        while ((index = nextCandidate.getAndIncrement()) < candidates.size()) {
                            if (!isCurrentSync(progress.sessionId, progress.sessionToken)) {
                                return;
                            }
                            ServerModelContext candidate = candidates.get(index);
                            try {
                                processCacheCandidate(progress, generation, candidate, cacheContext, activation);
                            } catch (Throwable e) {
                                if (isCurrentSync(progress.sessionId, progress.sessionToken)) {
                                    ysmu.LOG
                                        .warn("OpenYSM client cache processing failed for {}", candidate.modelId, e);
                                    sendComplete(
                                        progress,
                                        C2SCompleteFeedback17.STATUS_FAILED,
                                        e.getClass()
                                            .getSimpleName() + ": "
                                            + e.getMessage());
                                }
                            }
                        }
                    } finally {
                        if (remainingWorkers.decrementAndGet() == 0) {
                            activation.start();
                        }
                    }
                });
            } catch (RejectedExecutionException rejected) {
                int neverSubmitted = workerCount - worker;
                ysmu.LOG.warn("OpenYSM cache parse queue rejected this sync round", rejected);
                sendComplete(
                    progress,
                    C2SCompleteFeedback17.STATUS_FAILED,
                    rejected.getClass()
                        .getSimpleName() + ": "
                        + rejected.getMessage());
                if (remainingWorkers.addAndGet(-neverSubmitted) == 0) {
                    markCacheProcessingComplete(progress);
                }
                return;
            }
        }
    }

    private static void processCacheCandidate(SyncProgress progress, long generation, ServerModelContext context,
        CacheContext cacheContext, RemoteCatalogActivation activation) {
        if (!isCurrentSync(progress.sessionId, progress.sessionToken)) {
            return;
        }
        // A sidecar or an in-memory projection proves that this content was readable when it was parsed; neither
        // proves that the payload file in this round's cache folder still is. Truncation, equal-length damage or a
        // file removed between catalog enumeration and this worker all leave the catalog structure intact, so the
        // existing bounded verification runs first. Only read+hash happens here: decryption and deserialization stay
        // lazy for the first actual draw.
        String filename = cacheContext.cacheFileName(context.hash1, context.hash2);
        File file = filename == null ? null : new File(cacheContext.cacheDir(), filename);
        byte[] cachedBytes = YSMClientCache.readVerifiedFileContent(file, context.hash1, context.hash2);
        if (cachedBytes == null && file != null && isCurrentSync(progress.sessionId, progress.sessionToken)) {
            cachedBytes = restoreRemoteCache(
                file,
                context.hash1,
                context.hash2,
                () -> isCurrentSync(progress.sessionId, progress.sessionToken));
        }
        if (!isCurrentSync(progress.sessionId, progress.sessionToken)) return;
        if (cachedBytes == null) {
            if (file != null && file.isFile()) discardUnreadableCacheEntry(progress, context);
            activation.addGroup(context);
            return;
        }
        // The v32 runtime cache omits independent MXC images. Even a hot sidecar hit needs the
        // selected local source for those images and for recovery if the v32 file disappears.
        activation.bindCached(context);
        for (var alias : context.aliases) activation.bindCached(alias);
        // 评审 16：优先使用加密目录侧车；贴图/预览/语言/作者/脚本/声音名称都在侧车里，内容留到首次展示。
        CatalogSidecar.StoredCatalog catalog = CatalogSidecar.read(context.hash1, context.hash2);
        if (!isCurrentSync(progress.sessionId, progress.sessionToken)) return;
        if (catalog != null) {
            // The verified encrypted bytes are not needed for a catalog-only registration.
            cachedBytes = null;
            SIDECAR_HITS.incrementAndGet();
            boolean queued = queueCatalogOnly(catalog, context, cacheContext, generation, progress, true, false);
            if (!queued) {
                finishModelGroup(progress, context, false, false, false);
            }
            return;
        }
        // 同一受信来源已经解析/验证过的内容投影直接复用，不重读/解密/反序列化文件。
        ParsedProjection projection = projectionFor(progress.sourceKey, context);
        if (projection != null) {
            cachedBytes = null;
            boolean queued = queueProjectedModel(projection, context, cacheContext, generation, progress, true, false);
            if (!queued) {
                finishModelGroup(progress, context, false, false, false);
            }
            return;
        }

        final byte[] clearBytes;
        try {
            clearBytes = YsmCrypt.read(cachedBytes, cacheContext.contextClientKey);
            // The verified encrypted bytes are only an intermediate representation. Drop the reference before the
            // decoded model graph is built so concurrent cache hits do not retain both copies.
            cachedBytes = null;
        } catch (Exception e) {
            // A signed entry can still be unreadable after a partial disk write or an incompatible cache
            // version. Keep its pending slot alive and let the server replace it; one bad local entry must not
            // abort the remaining catalog or strand every other model behind a FAILED feedback.
            ysmu.LOG.warn(
                "OpenYSM client cache decrypt failed for {}; deferring replacement until first use",
                context.modelId,
                e);
            discardUnreadableCacheEntry(progress, context);
            activation.addGroup(context);
            return;
        }

        boolean queued = parseAndQueueModel(clearBytes, context, cacheContext, generation, progress, true, false);
        if (!queued) {
            // Parsing/bridging failures are content failures. The downloaded payload would be identical, so
            // count this slot as completed rather than retrying it indefinitely.
            finishModelGroup(progress, context, false, false, false);
            ysmu.LOG.warn("OpenYSM client cached model {} could not be registered", context.modelId);
        }
    }

    private static void markCacheProcessingComplete(SyncProgress progress) {
        synchronized (progress) {
            if (isCurrentSync(progress.sessionId, progress.sessionToken)) {
                progress.cacheProcessingComplete = true;
            }
        }
        completeIfDrained(progress);
    }

    // RemoteModelStore.java:278-292,358-386,411-419. Both workers borrow the client storage trace.
    private static void publishRemoteCache(String name, byte[] bytes, long hash1, long hash2) {
        try (var binding = StorageTrace.use(ResourceTrace.client())) {
            GlobalCache.publishBytes(
                Role.REMOTE,
                GlobalCache.REMOTE_MODEL,
                name,
                GlobalCache.FORMAT,
                bytes,
                "o:" + Long.toHexString(hash1) + ":" + Long.toHexString(hash2));
        }
    }

    /**
     * RemoteModelStore.java:67-77,188-201,563-566. A shared index hit only locates bytes. Check the advertised
     * identity before replacing the instance file, even if a sidecar or parsed projection already exists.
     */
    @Nullable
    private static byte[] restoreRemoteCache(File target, long hash1, long hash2, BooleanSupplier active) {
        if (!GlobalCache.enabled() || !active.getAsBoolean()
            || Thread.currentThread()
                .isInterrupted())
            return null;
        Path path = target.toPath();
        Path staged = path.resolveSibling("ysmu-" + UUID.randomUUID() + ".tmp");
        try (var binding = StorageTrace.use(ResourceTrace.client())) {
            if (!GlobalCache.restore(
                Role.REMOTE,
                GlobalCache.REMOTE_MODEL,
                target.getName(),
                GlobalCache.FORMAT,
                staged,
                MAX_MODEL_CACHE_BYTES)) return null;
        }
        try {
            if (!active.getAsBoolean()) return null;
            byte[] verified = YSMClientCache.readVerifiedFileContent(staged.toFile(), hash1, hash2);
            if (verified == null) return null;
            synchronized (ClientModelManager.cacheFileLockFor(path)) {
                if (!active.getAsBoolean()) return null;
                // A concurrent transfer may already have replaced the missing or damaged file.
                byte[] current = YSMClientCache.readVerifiedFileContent(target, hash1, hash2);
                if (current != null) return current;
                if (!active.getAsBoolean() || Thread.currentThread()
                    .isInterrupted()) return null;
                replaceCacheFile(target, staged);
            }
            return verified;
        } catch (IOException failure) {
            ysmu.LOG.debug("Could not install shared OpenYSM cache", failure);
            return null;
        } finally {
            try {
                Files.deleteIfExists(staged);
            } catch (IOException failure) {
                ysmu.LOG.debug("Could not remove temporary OpenYSM cache {}", staged, failure);
            }
        }
    }

    /**
     * RemoteModelStore.java:551-566,575-606. Reopening a bound model must verify its exact representation
     * again. The 1.7 local cache names already carry the pair, but only remote content has a shared copy.
     */
    @Nullable
    public static byte[] readBoundCache(File target, @Nullable UUID remoteIdentity, BooleanSupplier active) {
        if (!active.getAsBoolean() || Thread.currentThread()
            .isInterrupted()) return null;
        if (remoteIdentity == null) {
            UUID pair = YSMClientCache.getModelUUIDFromFileName(target.getName(), localClientKey());
            return pair == null ? null
                : YSMClientCache
                    .readVerifiedFileContent(target, pair.getMostSignificantBits(), pair.getLeastSignificantBits());
        }
        long hash1 = remoteIdentity.getMostSignificantBits();
        long hash2 = remoteIdentity.getLeastSignificantBits();
        byte[] verified = YSMClientCache.readVerifiedFileContent(target, hash1, hash2);
        return verified != null ? verified : restoreRemoteCache(target, hash1, hash2, active);
    }

    /** Keep the old file for atomic replacement. A stale verification must never delete a concurrent download. */
    private static void discardUnreadableCacheEntry(SyncProgress progress, ServerModelContext context) {
        synchronized (PROJECTIONS) {
            if (!isCurrentSync(progress.sessionId, progress.sessionToken)) return;
            ParsedProjection removed = PROJECTIONS.remove(projectionKey(progress.sourceKey, context));
            if (removed != null) projectionBytes -= removed.estimatedBytes;
        }
    }

    private static void finishModel(SyncProgress progress, ServerModelContext context, boolean loaded, boolean cacheHit,
        boolean downloaded) {
        if (progress == null || context == null) return;
        synchronized (progress) {
            if (context.activation != Activation.PENDING || !isCurrentSync(progress.sessionId, progress.sessionToken)
                || progress.pendingModels <= 0) {
                return;
            }
            context.activation = loaded ? Activation.READY : Activation.FAILED;
            if (loaded) {
                progress.loadedModels++;
            } else {
                var id = new ResourceLocation(ysmu.MODID, context.modelId);
                if (ClientModelAccess.permitsRuntimeContent(id)) {
                    String path = context.location == null ? ModelIdUtil.getModelDisplayName(id)
                        : context.location.value();
                    progress.failures.add(new ClientFailedCatalogEntry(id, path, context.activationError));
                }
            }
            if (cacheHit) {
                progress.cacheHits++;
            }
            if (downloaded) {
                progress.downloadedModels++;
            }
            progress.pendingModels--;
        }
        completeIfDrained(progress);
    }

    /** 评审 01：同一物理载荷命中的每个逻辑 ID 都有独立终态，不能只结算规范 context。 */
    private static void finishModelGroup(SyncProgress progress, ServerModelContext context, boolean loaded,
        boolean cacheHit, boolean downloaded) {
        finishModel(progress, context, loaded, cacheHit, downloaded);
        if (context != null) {
            for (ServerModelContext alias : context.aliases) {
                finishModel(progress, alias, loaded, cacheHit, downloaded);
            }
        }
    }

    private static void completeIfDrained(SyncProgress progress) {
        if (progress == null) {
            return;
        }
        boolean drained;
        synchronized (progress) {
            drained = currentProgress == progress && !progress.completionStarted
                && progress.cacheProcessingComplete
                && progress.pendingModels <= 0
                && progress.pendingRegistrations.get() == 0
                && syncStep >= 3;
        }
        if (drained) {
            sendComplete(progress, C2SCompleteFeedback17.STATUS_SUCCESS, "");
        }
    }

    private static boolean isCurrentSync(int sessionId, long sessionToken) {
        // Session 0 is the compatibility value used by older peers. It still owns a real round; only a
        // nonzero session is required to match an explicitly stamped server attempt.
        SyncProgress progress = currentProgress;
        return progress != null && !progress.completionStarted
            && progress.sessionToken == sessionToken
            && progress.sessionId == sessionId
            && syncToken == sessionToken
            && syncStep >= 3
            && (sessionId == 0 ? currentSessionId == 0 : currentSessionId == sessionId);
    }

    /**
     * Admits only a small number of decoded ModelData objects to the Minecraft-thread registration queue. The
     * background lanes can parse concurrently, but they pause when four registrations are awaiting the client tick;
     * this bounds retained model graphs without serializing every cache hit on a per-model tick rendezvous.
     */
    private static boolean parseAndQueueModel(byte[] clearBytes, ServerModelContext context, CacheContext cacheContext,
        long generation, SyncProgress progress, boolean cacheHit, boolean downloaded) {
        if (progress == null) return false;
        if (!isCurrentSync(progress.sessionId, progress.sessionToken)) return false;
        ParsedProjection projection = parseModel(clearBytes, context);
        if (projection == null) {
            for (var alias : context.aliases) alias.activationError = context.activationError;
            return false;
        }
        if (!isCurrentSync(progress.sessionId, progress.sessionToken)) return false;
        cacheProjection(progress.sourceKey, context, projection);
        return queueParsedProjection(projection, context, cacheContext, generation, progress, cacheHit, downloaded);
    }

    /** 评审 16：命中的内容投影不重新解密/反序列化，但仍走当前轮的登记槽和 per-ID 终态结算。 */
    private static boolean queueProjectedModel(ParsedProjection projection, ServerModelContext context,
        CacheContext cacheContext, long generation, SyncProgress progress, boolean cacheHit, boolean downloaded) {
        if (progress == null || projection == null) return false;
        return queueParsedProjection(projection, context, cacheContext, generation, progress, cacheHit, downloaded);
    }

    /**
     * RemoteCatalogActivation.java:59-169,195-247,289-330. One activation belongs to one packet 03.
     * Only misses of both the 1.7 runtime cache and the local catalog need a remote metadata probe.
     * Different catalog paths may share one manifest, even across OpenYSM cache hash groups.
     */
    private static final class RemoteCatalogActivation {

        private final SyncProgress progress;
        private final long generation;
        private final ClientMxcTransfers owner;
        private final LocalMxcCandidates local = new LocalMxcCandidates();
        private final Map<String, List<RemoteModelDescriptor>> pending = new TreeMap<>();

        private RemoteCatalogActivation(SyncProgress progress, long generation, ClientMxcTransfers owner) {
            this.progress = progress;
            this.generation = generation;
            this.owner = owner;
        }

        private void bindCached(ServerModelContext context) {
            if (context.mxc == null || !current()) return;
            var id = new ResourceLocation(ysmu.MODID, context.modelId);
            var entry = REMOTE_MODELS.get(id);
            if (entry == null || entry.context != context || !ClientModelAccess.permitsRuntimeContent(id)) return;
            try {
                var match = local.open(context.mxc);
                if (match != null) entry.images.install(match.metadata(), match.source());
            } catch (IOException | RuntimeException failure) {
                fail(List.of(entry), failure);
            }
        }

        private void addGroup(ServerModelContext context) {
            add(context);
            for (var alias : context.aliases) add(alias);
        }

        private void add(ServerModelContext context) {
            if (context.activation != Activation.PENDING) return;
            if (context.mxc == null) {
                queueRemoteCatalogSingle(context, generation, progress, null);
                return;
            }
            var id = new ResourceLocation(ysmu.MODID, context.modelId);
            var descriptor = REMOTE_MODELS.get(id);
            if (descriptor == null || descriptor.context != context || !ClientModelAccess.permitsRuntimeContent(id)) {
                finishModel(progress, context, false, false, false);
                return;
            }
            synchronized (pending) {
                pending.computeIfAbsent(context.mxc.containerId(), ignored -> new ArrayList<>())
                    .add(descriptor);
            }
        }

        private boolean current() {
            return isCurrentSync(progress.sessionId, progress.sessionToken) && owner != null
                && owner == mxcTransfers(currentConnection)
                && generation == ClientModelManager.currentGeneration();
        }

        // The last cache worker owns the map from this point. Network stages run serially and never
        // wait on another future. Registration backpressure only applies on the cache worker.
        private void start() {
            if (pending.isEmpty() || !isCurrentSync(progress.sessionId, progress.sessionToken)) {
                markCacheProcessingComplete(progress);
                return;
            }
            try (var binding = StorageTrace.use(ResourceTrace.client())) {
                List<MxcAssetPacket.Prefix> missing = new ArrayList<>();
                var iterator = pending.values()
                    .iterator();
                while (iterator.hasNext()) {
                    if (!current()) throw new IOException("MXC catalog channel is unavailable");
                    var entries = iterator.next();
                    entries.removeIf(entry -> {
                        if (isCurrentRemoteDescriptor(entry) && ClientModelAccess.permitsRuntimeContent(entry.modelId))
                            return false;
                        finishModel(progress, entry.context, false, false, false);
                        return true;
                    });
                    if (entries.isEmpty()) {
                        iterator.remove();
                        continue;
                    }
                    var source = entries.get(0).images;
                    var identity = source.identity;
                    try {
                        for (var entry : entries) {
                            if (!identity.equals(entry.images.identity))
                                throw new IOException("Conflicting MXC catalog identities");
                        }
                        var match = local.open(identity);
                        if (match != null) {
                            publish(entries, match.metadata(), match.manifest(), match.source());
                            iterator.remove();
                            continue;
                        }
                        var cached = RemoteModelStore
                            .probeMetadata(identity.modelId(), identity.containerId(), () -> !current());
                        if (cached.isEmpty()) {
                            missing.add(new MxcAssetPacket.Prefix(source.key, identity));
                            continue;
                        }
                        publish(entries, cached.get());
                    } catch (IOException | RuntimeException failure) {
                        fail(entries, failure);
                    }
                    iterator.remove();
                }
                // ClientAssetTransfer.java:75-81,148-160,917-945. The 1.7 index can exceed a single
                // action. Admit the next one only after all pages of the preceding action have drained.
                CompletableFuture<Void> transfer = CompletableFuture.completedFuture(null);
                for (int i = 0; i < missing.size(); i += MxcAssetPacket.MAX_METADATA_MEMBERS) {
                    var action = missing.subList(i, Math.min(missing.size(), i + MxcAssetPacket.MAX_METADATA_MEMBERS));
                    transfer = transfer.thenCompose(
                        ignored -> owner.fetchPrefixes(action, this::current, CACHE_LOAD_EXECUTOR, this::receive));
                }
                transfer.whenComplete((ignored, failure) -> {
                    if (failure == null) markCacheProcessingComplete(progress);
                    else if (isCurrentSync(progress.sessionId, progress.sessionToken)) {
                        // A refusal can arrive on the packet thread. Settle the remaining rows off that thread.
                        try {
                            CACHE_LOAD_EXECUTOR.execute(() -> failPending(failure));
                        } catch (RejectedExecutionException rejected) {
                            sendComplete(progress, C2SCompleteFeedback17.STATUS_FAILED, "MXC activation unavailable");
                        }
                    }
                });
            } catch (IOException | RuntimeException failure) {
                failPending(failure);
            } catch (Error fatal) {
                sendComplete(progress, C2SCompleteFeedback17.STATUS_FAILED, "MXC activation unavailable");
                throw fatal;
            }
        }

        private void receive(MxcAssetPacket.Prefix prefix, byte[] bytes) throws IOException {
            var identity = prefix.identity();
            List<RemoteModelDescriptor> entries;
            synchronized (pending) {
                // Claim all aliases before doing I/O. A concurrent cancellation cannot settle their
                // queued client registrations, even if it completes the transfer future immediately.
                entries = pending.remove(identity.containerId());
            }
            if (entries == null) throw new IOException("Unexpected MXC catalog member");
            try {
                var metadata = RemoteModelStore
                    .commitMetadataPrefix(identity.modelId(), identity.containerId(), bytes, () -> !current());
                publish(entries, metadata);
            } catch (IOException | RuntimeException failure) {
                fail(entries, failure);
            }
        }

        private void publish(List<RemoteModelDescriptor> entries, MxcContainer metadata) throws IOException {
            publish(entries, metadata, MxcModelReader.readCatalog(metadata), null);
        }

        private void publish(List<RemoteModelDescriptor> entries, MxcContainer metadata, RawYsmModel raw,
            @Nullable MxcCatalogSource source) throws IOException {
            if (metadata.metadataPrefixLength() != entries.get(0).images.identity.prefixLength())
                throw new IOException("MXC metadata length differs from catalog");
            for (var descriptor : entries) {
                if (!current() || !isCurrentRemoteDescriptor(descriptor)
                    || !ClientModelAccess.permitsRuntimeContent(descriptor.modelId)) {
                    finishModel(progress, descriptor.context, false, false, false);
                    continue;
                }
                descriptor.images.install(metadata, source);
                queueRemoteCatalogSingle(descriptor.context, generation, progress, raw);
            }
        }

        private void fail(List<RemoteModelDescriptor> entries, Throwable failure) {
            ysmu.LOG.warn("Could not activate MXC catalog member {}", entries.get(0).modelId, failure);
            settleFailure(entries, failure);
        }

        private void settleFailure(List<RemoteModelDescriptor> entries, Throwable failure) {
            String error = ClientFailedCatalogEntry.message(failure);
            for (var entry : entries) {
                entry.context.activationError = error;
                finishModel(progress, entry.context, false, false, false);
            }
        }

        private void failPending(Throwable failure) {
            if (!isCurrentSync(progress.sessionId, progress.sessionToken)) return;
            // RemoteCatalogActivation.java:267-276. Transport futures wrap the original cause.
            while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
            if (failure instanceof Error fatal) {
                sendComplete(progress, C2SCompleteFeedback17.STATUS_FAILED, "MXC activation unavailable");
                throw fatal;
            }
            List<List<RemoteModelDescriptor>> remaining;
            synchronized (pending) {
                remaining = List.copyOf(pending.values());
                pending.clear();
            }
            ysmu.LOG.warn("Could not finish MXC catalog activation for {} containers", remaining.size(), failure);
            for (var entries : remaining) settleFailure(entries, failure);
            markCacheProcessingComplete(progress);
        }
    }

    // ClientCatalogProjection.java:79-91. The 1.7 renderer indexes by the original match spelling.
    // Keep declaration order and give each alias its own mutable list for animation-domain withdrawal.
    private static List<String> catalogMatches(Map<String, RawYsmModel.RawSubEntity> targets) {
        if (targets.isEmpty()) return List.of();
        var matches = new LinkedHashSet<String>();
        for (var target : targets.values()) {
            for (String match : target.matchIds) {
                if (!match.isBlank()) matches.add(match);
            }
        }
        return new ArrayList<>(matches);
    }

    /** A catalog prefix has no runtime bytes. Keep its identity distinct from a later full cache registration. */
    private static void queueRemoteCatalogSingle(ServerModelContext context, long generation, SyncProgress progress,
        @Nullable RawYsmModel manifest) {
        if (!acquireRegistrationSlot(progress)) {
            finishModel(progress, context, false, false, false);
            return;
        }
        if (!isCurrentSync(progress.sessionId, progress.sessionToken)) {
            progress.registrationSlots.release();
            finishModel(progress, context, false, false, false);
            return;
        }
        progress.pendingRegistrations.incrementAndGet();
        boolean queued = false;
        try {
            ModelData catalogRow;
            if (manifest == null) {
                Map<String, byte[]> textureNames = new LinkedHashMap<>();
                for (String textureName : context.textureNames) textureNames.put(textureName, new byte[0]);
                catalogRow = new ModelData(
                    context.modelId,
                    context.catalogType,
                    Collections.emptyMap(),
                    textureNames,
                    Collections.emptyMap());
            } else {
                catalogRow = RawYsmModelAdapter.toCatalogModelData(
                    manifest,
                    context.modelId,
                    context.catalogType,
                    context.textureNames,
                    context.sourceRevision);
            }
            var projectiles = manifest == null ? List.<String>of() : catalogMatches(manifest.projectiles);
            var vehicles = manifest == null ? List.<String>of() : catalogMatches(manifest.vehicles);
            scheduleOnClientThread(() -> {
                boolean registered = false;
                try {
                    if (generation != ClientModelManager.currentGeneration()
                        || !isCurrentSync(progress.sessionId, progress.sessionToken)) return;
                    ResourceLocation modelId = new ResourceLocation(ysmu.MODID, context.modelId);
                    if (!ClientModelAccess.permitsRuntimeContent(modelId)) return;
                    boolean indexed = ClientModelManager.registerCatalogRow(
                        catalogRow,
                        "op:" + Long.toHexString(context.hash1) + ":" + Long.toHexString(context.hash2),
                        false,
                        true,
                        context.location);
                    if (manifest != null) {
                        // registerAll clears both indices for an empty geometry map, as for a catalog sidecar.
                        // Only the subsequent full registration owns texture ids and geometry.
                        if (indexed && !projectiles.isEmpty())
                            ClientModelManager.PROJECTILE_MODEL_IDS.put(modelId, projectiles);
                        if (indexed && !vehicles.isEmpty()) ClientModelManager.VEHICLE_MODEL_IDS.put(modelId, vehicles);
                        ClientModelMetadataRegistry.acceptStructuredAuthors(modelId, manifest.metadata.authors);
                    }
                    // A miss has no verified file to bind. ensureGeometry must go directly to requestModelCache,
                    // never let the lazy audio/geometry reader open a file that failed this round's verification.
                    registered = true;
                } catch (Exception failure) {
                    context.activationError = ClientFailedCatalogEntry.message(failure);
                    ysmu.LOG.warn("Failed to register on-demand catalog row for {}", context.modelId, failure);
                } finally {
                    progress.pendingRegistrations.decrementAndGet();
                    progress.registrationSlots.release();
                    finishModel(progress, context, registered, false, false);
                    completeIfDrained(progress);
                }
            });
            queued = true;
        } catch (RuntimeException rejected) {
            context.activationError = ClientFailedCatalogEntry.message(rejected);
            ysmu.LOG.warn("Could not prepare or queue on-demand catalog row {}", context.modelId, rejected);
        } finally {
            if (!queued) {
                progress.pendingRegistrations.decrementAndGet();
                progress.registrationSlots.release();
                finishModel(progress, context, false, false, false);
                completeIfDrained(progress);
            }
        }
    }

    /** 评审 16：只把加密目录侧车登记成目录；内容载荷在第一次 ensureGeometry 时从缓存重读。 */
    private static boolean queueCatalogOnly(CatalogSidecar.StoredCatalog catalog, ServerModelContext context,
        CacheContext cacheContext, long generation, SyncProgress progress, boolean cacheHit, boolean downloaded) {
        if (catalog == null || context == null || progress == null) return false;
        // Review B1: every logical ID of one content hash needs its own registration task and terminal state.
        // The sidecar hit used to queue one callback and settle the canonical ID only, so the other ID's pending
        // count never moved; each ID now walks the same bounded registration gate.
        boolean anyQueued = queueCatalogSingle(
            catalog,
            context,
            cacheContext,
            generation,
            progress,
            cacheHit,
            downloaded);
        for (ServerModelContext alias : context.aliases) {
            // |= rather than &=: one rejected ID must not stop the remaining IDs from registering.
            anyQueued |= queueCatalogSingle(catalog, alias, cacheContext, generation, progress, cacheHit, downloaded);
        }
        // The caller settles the whole group only when no ID was queued; on partial success the failed IDs already
        // settled themselves inside queueCatalogSingle.
        return anyQueued;
    }

    /** Catalog-only registration for one logical ID: bounded permit, client-thread publish, per-ID terminal state. */
    private static boolean queueCatalogSingle(CatalogSidecar.StoredCatalog catalog, ServerModelContext context,
        CacheContext cacheContext, long generation, SyncProgress progress, boolean cacheHit, boolean downloaded) {
        if (context.activation != Activation.PENDING) return false;
        boolean acquired = acquireRegistrationSlot(progress);
        if (!acquired) {
            finishModel(progress, context, false, false, downloaded);
            return false;
        }
        if (!isCurrentSync(progress.sessionId, progress.sessionToken)) {
            // A suspended or disconnected round: return the permit and give this ID a failed terminal state so the
            // shared worker never waits on a client thread that is gone.
            progress.registrationSlots.release();
            finishModel(progress, context, false, false, downloaded);
            return false;
        }
        progress.pendingRegistrations.incrementAndGet();
        boolean queued = false;
        try {
            queued = registerCatalog(catalog, context, cacheContext, generation, progress, registered -> {
                try {
                    // Release registration admission before completion can schedule a reset.
                    progress.pendingRegistrations.decrementAndGet();
                    progress.registrationSlots.release();
                    finishModel(progress, context, registered, registered && cacheHit, downloaded);
                } finally {
                    completeIfDrained(progress);
                }
            });
            return queued;
        } finally {
            if (!queued) {
                progress.pendingRegistrations.decrementAndGet();
                progress.registrationSlots.release();
                finishModel(progress, context, false, false, downloaded);
                completeIfDrained(progress);
            }
        }
    }

    /**
     * Publishes one ID's catalog-only profile on the client thread. The callback always runs exactly once, so the
     * caller's admission permit and pending count are returned even when the client-task queue rejects the task.
     */
    private static boolean registerCatalog(CatalogSidecar.StoredCatalog catalog, ServerModelContext context,
        CacheContext cacheContext, long generation, SyncProgress progress, Consumer<Boolean> onRegistered) {
        try {
            scheduleOnClientThread(() -> {
                boolean registered = false;
                try {
                    if (generation != ClientModelManager.currentGeneration()
                        || !isCurrentSync(progress.sessionId, progress.sessionToken)) {
                        return;
                    }
                    if (registerFailureForTest != null && registerFailureForTest.equals(context.modelId)) {
                        throw new RuntimeException("fixture injected catalog registration failure");
                    }
                    ResourceLocation modelId = new ResourceLocation(ysmu.MODID, context.modelId);
                    if (!ClientModelAccess.permitsRuntimeContent(modelId)) return;
                    ModelData data = catalog.toCatalogData()
                        .withModelId(context.modelId);
                    boolean indexed = ClientModelManager.registerCatalogRow(
                        data,
                        "o:" + Long.toHexString(context.hash1) + ":" + Long.toHexString(context.hash2),
                        false,
                        true,
                        context.location);
                    catalog.applyAuxiliary(context.modelId, indexed, data);
                    String cacheFileName = YSMClientCache
                        .generateCacheFileName(context.hash1, context.hash2, cacheContext.contextClientKey);
                    if (cacheFileName != null) {
                        String folder = cacheContext.cacheFolderName == null ? "0" : cacheContext.cacheFolderName;
                        ClientModelManager.rememberOpenYsmModelCache(modelId, folder + "/" + cacheFileName);
                        ClientModelManager.markCatalogContentReloadable(modelId);
                    }
                    registered = true;
                } catch (Exception failure) {
                    context.activationError = ClientFailedCatalogEntry.message(failure);
                    ysmu.LOG.warn("Failed to apply catalog sidecar for {}", context.modelId, failure);
                } finally {
                    onRegistered.accept(registered);
                }
            });
            return true;
        } catch (RuntimeException rejected) {
            ysmu.LOG.warn("Catalog sidecar registration queue rejected {}", context.modelId, rejected);
            return false;
        }
    }

    private static boolean queueParsedProjection(ParsedProjection projection, ServerModelContext context,
        CacheContext cacheContext, long generation, SyncProgress progress, boolean cacheHit, boolean downloaded) {
        boolean anyQueued = queueProjectionSingle(
            projection,
            context,
            cacheContext,
            generation,
            progress,
            cacheHit,
            downloaded);
        for (ServerModelContext alias : context.aliases) {
            anyQueued |= queueProjectionSingle(
                projection,
                alias,
                cacheContext,
                generation,
                progress,
                cacheHit,
                downloaded);
        }
        return anyQueued;
    }

    private static boolean queueProjectionSingle(ParsedProjection projection, ServerModelContext context,
        CacheContext cacheContext, long generation, SyncProgress progress, boolean cacheHit, boolean downloaded) {
        if (progress == null || context.activation != Activation.PENDING) return false;
        boolean acquired = acquireRegistrationSlot(progress);
        if (!acquired) {
            // When this ID cannot enter the gate it settles alone; other IDs already queued wait for their own
            // callbacks instead of being settled early as a group.
            finishModel(progress, context, false, false, downloaded);
            return false;
        }
        if (!isCurrentSync(progress.sessionId, progress.sessionToken)) {
            progress.registrationSlots.release();
            finishModel(progress, context, false, false, downloaded);
            return false;
        }
        progress.pendingRegistrations.incrementAndGet();
        boolean queued = false;
        try {
            queued = registerParsedProjection(projection, context, cacheContext, generation, registered -> {
                try {
                    // Release registration admission before completion can schedule a reset.
                    progress.pendingRegistrations.decrementAndGet();
                    progress.registrationSlots.release();
                    finishModel(progress, context, registered, registered && cacheHit, downloaded);
                } finally {
                    completeIfDrained(progress);
                }
            }, progress);
            return queued;
        } catch (RuntimeException rejected) {
            ysmu.LOG.warn("OpenYSM registration queue rejected {}", context.modelId, rejected);
            return false;
        } finally {
            if (!queued) {
                progress.pendingRegistrations.decrementAndGet();
                progress.registrationSlots.release();
                finishModel(progress, context, false, false, downloaded);
                completeIfDrained(progress);
            }
        }
    }

    /**
     * Admits one client-thread registration. Background lanes may block here while up to four decoded payloads wait
     * for the client tick; the packet thread never calls this, so packet ingestion is never blocked by a permit.
     */
    private static boolean acquireRegistrationSlot(SyncProgress progress) {
        try {
            // An obsolete round must not pin every shared cache worker waiting for client-thread publications that
            // belong to a round the client has already left.
            while (isCurrentSync(progress.sessionId, progress.sessionToken)) {
                if (progress.registrationSlots.tryAcquire(50L, TimeUnit.MILLISECONDS)) {
                    return true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread()
                .interrupt();
        }
        return false;
    }

    private static final class SyncProgress {

        final int sessionId;
        final long sessionToken;
        final String sourceKey = currentSourceKey;
        int totalModels;
        int pendingModels;
        volatile int loadedModels;
        volatile int downloadedModels;
        volatile int cacheHits;
        boolean cacheProcessingComplete;
        volatile boolean completionStarted;
        long catalogGeneration;
        final List<ClientFailedCatalogEntry> failures = new ArrayList<>();
        long startedMs;
        final AtomicInteger pendingRegistrations = new AtomicInteger();
        final Semaphore registrationSlots = new Semaphore(4);
        final ArrayDeque<ServerModelContext> downloadRequests = new ArrayDeque<>();
        byte[] downloadRequestKey;
        boolean downloadPumpActive;
        boolean downloadPumpRequested;

        SyncProgress(int sessionId, long sessionToken, int totalModels) {
            this.sessionId = sessionId;
            this.sessionToken = sessionToken;
            this.totalModels = totalModels;
            this.pendingModels = totalModels;
        }

        int loadedCount() {
            return loadedModels;
        }
    }

    /**
     * 评审 16：一个内容身份对应的不可变客户端投影。只含内容（ModelData/作者/函数/音效名称），
     * 不含渲染绑定、玩家变量、权限或会话状态；复用前由当前同步轮重新登记。
     */
    private static final class ParsedProjection {

        final ModelData data;
        final List<RawYsmModel.RawMetadata.Author> authors;
        final Map<String, Integer> soundNamesAndSizes;
        final Map<String, RawYsmModel.RawDataFile> functionFiles;
        @Nullable
        final CatalogSidecar.StoredCatalog catalog;
        final long estimatedBytes;

        /** Local directory-only registration. Geometry keys are absent, so restore the saved sub-entity indexes. */
        ParsedProjection(CatalogSidecar.StoredCatalog catalog) {
            this.catalog = catalog;
            data = catalog.toCatalogData();
            authors = catalog.authors;
            soundNamesAndSizes = catalog.soundNames;
            functionFiles = catalog.functionFiles;
            estimatedBytes = 0L; // Never admitted to the remote projection cache.
        }

        ParsedProjection(ModelData data, List<RawYsmModel.RawMetadata.Author> authors,
            Map<String, Integer> soundNamesAndSizes, Map<String, RawYsmModel.RawDataFile> functionFiles) {
            this.catalog = null;
            this.data = data;
            this.authors = authors;
            this.soundNamesAndSizes = soundNamesAndSizes;
            this.functionFiles = functionFiles;
            long bytes = estimateModelBytes(data);
            for (Map.Entry<String, RawYsmModel.RawDataFile> entry : functionFiles.entrySet()) {
                RawYsmModel.RawDataFile file = entry.getValue();
                if (file != null && file.data != null) bytes += file.data.length;
            }
            for (RawYsmModel.RawMetadata.Author author : authors) {
                if (author != null && author.avatarImage != null && author.avatarImage.data != null) {
                    bytes += author.avatarImage.data.length;
                }
            }
            this.estimatedBytes = bytes;
        }

        ModelData dataFor(String modelId) {
            return data.withModelId(modelId);
        }
    }

    private static long estimateModelBytes(ModelData data) {
        long bytes = sumBytes(data.getModel());
        bytes += sumBytes(data.getTexture());
        bytes += sumBytes(data.getAnimation());
        bytes += sumBytes(data.getGuiImages());
        for (Map<Integer, byte[]> roles : data.getPbrComponents()
            .values()) {
            bytes += sumBytes(roles);
        }
        return bytes;
    }

    private static long sumBytes(Map<?, byte[]> files) {
        long bytes = 0L;
        for (byte[] file : files.values()) {
            if (file != null) bytes += file.length;
        }
        return bytes;
    }

    private static String projectionKey(String sourceKey, ServerModelContext context) {
        return sourceKey + '\0' + context.hash1 + ':' + context.hash2;
    }

    @Nullable
    private static ParsedProjection projectionFor(String sourceKey, ServerModelContext context) {
        if (context == null) {
            return null;
        }
        synchronized (PROJECTIONS) {
            return PROJECTIONS.get(projectionKey(sourceKey, context));
        }
    }

    private static void cacheProjection(String sourceKey, ServerModelContext context, ParsedProjection projection) {
        if (projection == null || projection.estimatedBytes > MAX_PROJECTION_BYTES) {
            return;
        }
        String key = projectionKey(sourceKey, context);
        synchronized (PROJECTIONS) {
            ParsedProjection previous = PROJECTIONS.remove(key);
            if (previous != null) projectionBytes -= previous.estimatedBytes;
            PROJECTIONS.put(key, projection);
            projectionBytes += projection.estimatedBytes;
            while (PROJECTIONS.size() > MAX_PROJECTIONS || projectionBytes > MAX_PROJECTION_BYTES) {
                var oldest = PROJECTIONS.entrySet()
                    .iterator();
                if (!oldest.hasNext()) break;
                ParsedProjection removed = oldest.next()
                    .getValue();
                oldest.remove();
                projectionBytes -= removed.estimatedBytes;
            }
        }
    }

    /**
     * N-05: the request list grows by two var-longs per model and one packet may not exceed the C2S budget
     * ({@link C2SModelSyncPayload17#MAX_SYNC_PAYLOAD_BYTES}), so it is split into as many packet-04 messages as
     * needed. The server accepts every one of them (see {@code handlePayloadAsync}).
     */
    private static List<List<ModelHash>> splitRequests(List<ModelHash> modelsToRequest) {
        List<List<ModelHash>> batches = new ArrayList<>();
        List<ModelHash> current = new ArrayList<>();
        int size = PACKET04_HEADER_BUDGET;
        for (ModelHash hash : modelsToRequest) {
            int entrySize = varLongSize(hash.hash1) + varLongSize(hash.hash2);
            if (current.size() >= OpenYsmModelSyncServer.MAX_ACTION_MEMBERS
                || !current.isEmpty() && size + entrySize > C2SModelSyncPayload17.MAX_SYNC_PAYLOAD_BYTES) {
                batches.add(current);
                current = new ArrayList<>();
                size = PACKET04_HEADER_BUDGET;
            }
            current.add(hash);
            size += entrySize;
        }
        if (!current.isEmpty()) {
            batches.add(current);
        }
        return batches;
    }

    private static int varLongSize(long value) {
        int size = 1;
        while ((value & -128L) != 0L) {
            value >>>= 7;
            size++;
        }
        return size;
    }

    /** 当前玩家模型 id 的 {@code ResourceLocation} path（内部 id），由客户端 tick 写入，包线程只读。 */
    private static volatile String localPlayerModelPath;

    /**
     * 客户端 tick 在本地玩家选择变化后调用；包线程不直接读 Minecraft/EEP。
     * <p>
     * Change-driven: the tick already reads the EEP every tick for the packet-priority cache, so the per-tick work
     * here is one path comparison. A steady non-null selection therefore costs no clock read, volatile write, lock or
     * parent-id allocation; the null case forwards a clear that is itself a no-op once the snapshot is empty. The
     * recording itself is not trace-gated: it feeds the always-on startup profile.
     */
    public static void updateLocalPlayerSelection(@Nullable ResourceLocation modelId) {
        String path = modelId == null ? null : modelId.getResourcePath();
        String previous = localPlayerModelPath;
        if (path == null) {
            // P2-07: null must always reach the timeline. After a sync/connection reset the path cache is already null,
            // so a plain "changed?" test would skip this clear while ClientPerfTimeline still holds the previous
            // round's
            // model; markSyncStart would then prefill it and ignore the next real selection. The timeline's clear is
            // cheap and idempotent (two volatile reads once the snapshot is empty).
            localPlayerModelPath = null;
            ClientPerfTimeline.markSelection(null);
            return;
        }
        if (path.equals(previous)) {
            return;
        }
        localPlayerModelPath = path;
        ClientPerfTimeline.markSelection(modelId);
    }

    private static String localPlayerModelPath() {
        return localPlayerModelPath;
    }

    /**
     * Connection boundary: forget the cached selection. Without this, a reconnect that keeps the same model would see
     * "no change" and never re-record it after {@link ClientPerfTimeline#resetForConnection()} cleared the snapshot.
     * <p>
     * The timeline snapshot is cleared in the same step: this method is the disconnect path, and a path-only clear
     * would leave {@code latestSelectionModel} pointing at the previous connection's model, which the next round would
     * prefill (P2-07). {@link ClientPerfTimeline#resetForConnection()} already clears it on a full disconnect; this
     * keeps the two resets equivalent for callers that only reset the selection.
     */
    public static void resetLocalPlayerSelection() {
        localPlayerModelPath = null;
        ClientPerfTimeline.markSelection(null);
    }

    /**
     * Whether the local player's selection names this content group, including an ID that arrived as an alias of
     * the group's canonical ID. Selecting an alias must lift the whole group (B1), otherwise only a model that
     * happens to own the canonical ID would be prioritized.
     */
    private static boolean localPlayerSelectionMatches(ServerModelContext context) {
        String selected = localPlayerModelPath();
        if (selected == null || selected.isEmpty() || context == null) {
            return false;
        }
        if (selected.equals(context.modelId)) {
            return true;
        }
        for (ServerModelContext alias : context.aliases) {
            if (selected.equals(alias.modelId)) {
                return true;
            }
        }
        return false;
    }

    /** The selected id when it names this group (canonical or alias), otherwise the canonical id. */
    private static String selectionMatchId(ServerModelContext context) {
        String selected = localPlayerModelPath();
        return selected != null && localPlayerSelectionMatches(context) ? selected : context.modelId;
    }

    /**
     * 把本地玩家当前选择稳定地排到列表前面（评审 09）。列表来自服务端目录，顺序本身不是协议语义；
     * 用稳定排序保留其余条目的原有相对顺序，因而未选中时的行为与旧路径完全一致。
     */
    private static <T> void prioritizeLocalPlayerModel(List<T> models, Function<T, String> idOf) {
        String selected = localPlayerModelPath();
        if (selected == null || selected.isEmpty() || models.size() < 2) {
            return;
        }
        boolean anyMatch = false;
        for (T model : models) {
            if (selected.equals(idOf.apply(model))) {
                anyMatch = true;
                break;
            }
        }
        if (!anyMatch) {
            return;
        }
        models.sort(
            (left, right) -> Boolean.compare(!selected.equals(idOf.apply(left)), !selected.equals(idOf.apply(right))));
        ysmu.LOG.info("[YSMU-PERF] prioritized current player model {} in this sync round", selected);
    }

    private static void sendPacket04(List<ModelHash> modelsToRequest, int sessionId, byte[] requestKey)
        throws Exception {
        for (List<ModelHash> batch : splitRequests(modelsToRequest)) {
            sendPacket04Batch(batch, sessionId, requestKey);
        }
    }

    /**
     * Admits downloads before requesting them, so complete encrypted files can never accumulate outside the bounded
     * parse lane and packet handlers never wait for a semaphore. This mirrors upstream ClientAssetTransfer's
     * asynchronous, request-owned children (tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/network/forge/
     * ClientAssetTransfer.java:147-184, 651-674): requests advance only when capacity is available.
     */
    private static void enqueueDownloadRequests(SyncProgress progress, List<ServerModelContext> requests,
        byte[] requestKey) {
        if (progress == null || requests == null || requests.isEmpty()) return;
        synchronized (progress) {
            if (!isCurrentSync(progress.sessionId, progress.sessionToken)) return;
            if (progress.downloadRequestKey == null)
                progress.downloadRequestKey = Arrays.copyOf(requestKey, requestKey.length);
            for (ServerModelContext context : requests) {
                if (context != null && context.activation == Activation.PENDING
                    && context.downloadRequestQueued.compareAndSet(false, true)) {
                    progress.downloadRequests.addLast(context);
                }
            }
        }
        pumpDownloadRequests(progress);
    }

    private static void pumpDownloadRequests(SyncProgress progress) {
        if (progress == null) return;
        synchronized (progress) {
            if (!isCurrentSync(progress.sessionId, progress.sessionToken)) return;
            progress.downloadPumpRequested = true;
            if (progress.downloadPumpActive) return;
            progress.downloadPumpActive = true;
        }

        while (true) {
            List<ServerModelContext> admitted = new ArrayList<>();
            byte[] requestKey;
            synchronized (progress) {
                if (!isCurrentSync(progress.sessionId, progress.sessionToken)) {
                    progress.downloadPumpActive = false;
                    return;
                }
                progress.downloadPumpRequested = false;
                while (!progress.downloadRequests.isEmpty() && DOWNLOAD_PARSE_SLOTS.tryAcquire()) {
                    ServerModelContext context = progress.downloadRequests.removeFirst();
                    if (context.activation != Activation.PENDING
                        || !context.downloadSlotReserved.compareAndSet(false, true)) {
                        DOWNLOAD_PARSE_SLOTS.release();
                        continue;
                    }
                    admitted.add(context);
                }
                if (admitted.isEmpty()) {
                    if (progress.downloadPumpRequested) continue;
                    progress.downloadPumpActive = false;
                    return;
                }
                requestKey = progress.downloadRequestKey;
            }

            List<ModelHash> hashes = new ArrayList<>(admitted.size());
            for (ServerModelContext context : admitted) hashes.add(new ModelHash(context.hash1, context.hash2));
            try {
                sendPacket04(hashes, progress.sessionId, requestKey);
            } catch (Exception failure) {
                for (ServerModelContext context : admitted) releaseDownloadSlot(context);
                synchronized (progress) {
                    progress.downloadPumpActive = false;
                }
                if (isCurrentSync(progress.sessionId, progress.sessionToken)) {
                    ysmu.LOG.warn("Failed to request OpenYSM model downloads", failure);
                    sendComplete(
                        progress,
                        C2SCompleteFeedback17.STATUS_FAILED,
                        failure.getClass()
                            .getSimpleName() + ": "
                            + failure.getMessage());
                }
                return;
            }
        }
    }

    private static boolean releaseDownloadSlot(ServerModelContext context) {
        if (context != null && context.downloadSlotReserved.compareAndSet(true, false)) {
            DOWNLOAD_PARSE_SLOTS.release();
            return true;
        }
        return false;
    }

    private static void sendPacket04Batch(List<ModelHash> batch, int sessionId, byte[] requestKey) throws Exception {
        byte[] garbage = randomGarbage();
        try (YSMByteBuf out = new YSMByteBuf(Unpooled.buffer())) {
            out.writeGarbageHeader(garbage.length, garbage);
            out.writeByte((byte) 0x04);
            out.writeVarInt(batch.size());
            for (ModelHash hash : batch) {
                out.writeVarLong(hash.hash1);
                out.writeVarLong(hash.hash2);
            }
            sendPayload(
                sessionId,
                YsmCrypt.encrypt(out.toArray(), requestKey, false)
                    .data());
        }
    }

    private static boolean parseAndRegisterModel(byte[] clearBytes, ServerModelContext context,
        CacheContext cacheContext) {
        return parseAndRegisterModel(clearBytes, context, cacheContext, ClientModelManager.currentGeneration());
    }

    private static boolean parseAndRegisterModel(byte[] clearBytes, ServerModelContext context,
        CacheContext cacheContext, long generation) {
        return parseAndRegisterModel(clearBytes, context, cacheContext, generation, registered -> {});
    }

    private static boolean parseAndRegisterModel(byte[] clearBytes, ServerModelContext context,
        CacheContext cacheContext, long generation, Consumer<Boolean> onRegistered) {
        return parseAndRegisterModel(clearBytes, context, cacheContext, generation, onRegistered, null);
    }

    private static boolean parseAndRegisterModel(byte[] clearBytes, ServerModelContext context,
        CacheContext cacheContext, long generation, Consumer<Boolean> onRegistered, SyncProgress publicationProgress) {
        return parseAndRegisterModel(
            clearBytes,
            context,
            cacheContext,
            generation,
            onRegistered,
            publicationProgress,
            currentSourceKey);
    }

    private static boolean parseAndRegisterModel(byte[] clearBytes, ServerModelContext context,
        CacheContext cacheContext, long generation, Consumer<Boolean> onRegistered, SyncProgress publicationProgress,
        String sourceKey) {
        return parseAndRegisterModel(
            clearBytes,
            context,
            cacheContext,
            generation,
            onRegistered,
            publicationProgress,
            sourceKey,
            null);
    }

    /**
     * Traced variant used by the local registration path; {@code trace == null} keeps the production path unchanged.
     */
    private static boolean parseAndRegisterModel(byte[] clearBytes, ServerModelContext context,
        CacheContext cacheContext, long generation, Consumer<Boolean> onRegistered, SyncProgress publicationProgress,
        String sourceKey, @Nullable ClientPerfTimeline.RegistrationTrace trace) {
        ParsedProjection projection = parseModel(clearBytes, context, trace);
        if (projection == null) {
            return false;
        }
        // Only a remote sync ever looks up a parsed projection. A local catalog can reopen its verified client
        // file on demand, so retaining the full parsed geometry in this LRU defeats catalog-only registration.
        boolean local = LOCAL_SOURCE_KEY.equals(sourceKey);
        if (!local) cacheProjection(sourceKey, context, projection);
        return registerParsedProjection(
            projection,
            context,
            cacheContext,
            generation,
            onRegistered,
            publicationProgress,
            local,
            trace);
    }

    /**
     * 评审 16 的只读解析半边：把 clear payload 变成不可变投影，不碰客户端线程、Minecraft 或 GL。
     * 失败返回 {@code null}，调用方保持原来的“这一条无法桥接”结局。
     */
    @Nullable
    private static ParsedProjection parseModel(byte[] clearBytes, ServerModelContext context) {
        return parseModel(clearBytes, context, null);
    }

    /** Traced variant: splits constructor/deserialize/footer/bridge/sidecar when {@code trace} is non-null. */
    @Nullable
    private static ParsedProjection parseModel(byte[] clearBytes, ServerModelContext context,
        @Nullable ClientPerfTimeline.RegistrationTrace trace) {
        return parseModel(clearBytes, context, trace, null);
    }

    @Nullable
    private static ParsedProjection parseModel(byte[] clearBytes, ServerModelContext context,
        @Nullable ClientPerfTimeline.RegistrationTrace trace, @Nullable PendingOnDemandDownload demand) {
        long openStart = trace == null ? 0L : System.nanoTime();
        try (YSMBinaryDeserializer deserializer = new YSMBinaryDeserializer(clearBytes, 32)) {
            if (trace != null) {
                trace.parseOpenNanos = System.nanoTime() - openStart;
            }
            long deserializeStart = trace == null ? 0L : System.nanoTime();
            RawYsmModel raw = deserializer.deserializeKeepOpen();
            if (trace != null) {
                trace.deserializeNanos = System.nanoTime() - deserializeStart;
            }
            long footerStart = trace == null ? 0L : System.nanoTime();
            deserializer.parseYSMFooter(raw);
            if (trace != null) {
                trace.footerNanos = System.nanoTime() - footerStart;
            }
            return projectModel(raw, context, trace, demand);
        } catch (Exception | LinkageError failure) {
            context.activationError = ClientFailedCatalogEntry.message(failure);
            ysmu.LOG.warn("Failed to parse OpenYSM synced model " + context.modelId, failure);
            return null;
        }
    }

    private static ParsedProjection projectModel(RawYsmModel raw, ServerModelContext context,
        @Nullable ClientPerfTimeline.RegistrationTrace trace, @Nullable PendingOnDemandDownload demand)
        throws Exception {
        raw.modelId = context.modelId;
        long bridgeStart = trace == null ? 0L : System.nanoTime();
        if (!RawYsmModelAdapter.isBridgeable(raw)) {
            if (trace != null) {
                trace.bridgeNanos = System.nanoTime() - bridgeStart;
                trace.outcome = "not-bridgeable";
            }
            ysmu.LOG.warn("OpenYSM synced model {} is not bridgeable to legacy ModelData", context.modelId);
            return null;
        }
        // structured=true: this payload is the binary form, so its geometry is handed to the client as engine
        // POJOs instead of being flattened to pretty-printed JSON and parsed back (see
        // RawYsmModelAdapter.toLegacyModelData's three-argument overload). The legacy container and the folder
        // reader keep the two-argument call, because their payload really is JSON.
        ModelData data = RawYsmModelAdapter.toLegacyModelData(raw, context.modelId, true);
        List<RawYsmModel.RawMetadata.Author> authors = raw.metadata == null ? Collections.emptyList()
            : new ArrayList<>(raw.metadata.authors);
        Map<String, Integer> soundNamesAndSizes = new LinkedHashMap<>();
        if (raw.soundFiles != null) {
            for (Map.Entry<String, RawYsmModel.RawDataFile> sound : raw.soundFiles.entrySet()) {
                RawYsmModel.RawDataFile soundFile = sound.getValue();
                if (soundFile != null && soundFile.data != null && soundFile.data.length > 0) {
                    soundNamesAndSizes.put(sound.getKey(), soundFile.data.length);
                }
            }
        }
        // ModelRenderTargetLoader.java:442-446,561-564. Only a requested target takes the already
        // decoded sounds. Catalog-only registration and the shared projection keep names and sizes.
        if (demand != null && !soundNamesAndSizes.isEmpty()) demand.sounds = new YSMSoundManager.TargetSounds(raw);
        Map<String, RawYsmModel.RawDataFile> functionFiles = new LinkedHashMap<>(raw.functionFiles);
        if (trace != null) {
            trace.bridgeNanos = System.nanoTime() - bridgeStart;
        }
        long sidecarStart = trace == null ? 0L : System.nanoTime();
        CatalogSidecar.write(context.hash1, context.hash2, data, authors, soundNamesAndSizes, functionFiles);
        if (trace != null) {
            trace.sidecarNanos = Math.max(0L, trace.sidecarNanos) + (System.nanoTime() - sidecarStart);
        }
        return new ParsedProjection(data, authors, soundNamesAndSizes, functionFiles);
    }

    /**
     * 评审 16 的登记半边：每次都从当前轮 context/cacheContext 重新登记 ID、声音、作者、函数和控制脚本；
     * 投影本身不含权限、渲染绑定或玩家变量，复用不会跳过当前服务端已经做出的授权筛选。
     */
    private static boolean registerParsedProjection(ParsedProjection projection, ServerModelContext context,
        CacheContext cacheContext, long generation, Consumer<Boolean> onRegistered, SyncProgress publicationProgress) {
        return registerParsedProjection(
            projection,
            context,
            cacheContext,
            generation,
            onRegistered,
            publicationProgress,
            false,
            null);
    }

    private static boolean registerParsedProjection(ParsedProjection projection, ServerModelContext context,
        CacheContext cacheContext, long generation, Consumer<Boolean> onRegistered, SyncProgress publicationProgress,
        boolean clientLocal) {
        return registerParsedProjection(
            projection,
            context,
            cacheContext,
            generation,
            onRegistered,
            publicationProgress,
            clientLocal,
            null);
    }

    private static boolean registerParsedProjection(ParsedProjection projection, ServerModelContext context,
        CacheContext cacheContext, long generation, Consumer<Boolean> onRegistered, SyncProgress publicationProgress,
        boolean clientLocal, @Nullable ClientPerfTimeline.RegistrationTrace trace) {
        return registerParsedProjection(
            projection,
            context,
            cacheContext,
            generation,
            onRegistered,
            publicationProgress,
            clientLocal,
            trace,
            null);
    }

    private static boolean registerParsedProjection(ParsedProjection projection, ServerModelContext context,
        CacheContext cacheContext, long generation, Consumer<Boolean> onRegistered, SyncProgress publicationProgress,
        boolean clientLocal, @Nullable ClientPerfTimeline.RegistrationTrace trace,
        @Nullable PendingOnDemandDownload demand) {
        ModelData data = projection.dataFor(context.modelId);
        List<RawYsmModel.RawMetadata.Author> authors = projection.authors;
        Map<String, Integer> soundNamesAndSizes = projection.soundNamesAndSizes;
        Map<String, RawYsmModel.RawDataFile> functionFiles = projection.functionFiles;
        CatalogSidecar.StoredCatalog catalog = projection.catalog;
        ResourceLocation modelId = new ResourceLocation(ysmu.MODID, context.modelId);
        ResourceLocation mainModelId = ModelIdUtil.getMainId(modelId);
        final long queuedAt = trace == null ? 0L : System.nanoTime();
        scheduleOnClientThread(() -> {
            final long taskStart = trace == null ? 0L : System.nanoTime();
            boolean registered = false;
            try {
                // This payload was parsed off the client thread, which takes long enough to outlive a
                // disconnect
                // and the join that follows. Registering after that would put the previous server's model into
                // the
                // new server's catalogue, where a build requested from it carries the new generation and passes
                // every guard, so the generation it was parsed on is checked first.
                if (generation != ClientModelManager.currentGeneration()
                    || publicationProgress != null
                        && !isCurrentSync(publicationProgress.sessionId, publicationProgress.sessionToken)
                    || demand != null && (!retainOnDemand(demand) || !isCurrentOnDemand(demand))) {
                    if (trace != null) {
                        trace.generationStale = true;
                        trace.publishGeneration = ClientModelManager.currentGeneration();
                        trace.outcome = "stale-generation";
                    }
                    return;
                }
                if (!ClientModelAccess.permitsRuntimeContent(modelId)) return;
                if (clientLocal && ClientModelManager.isModelRegisteredByConnection(modelId)) {
                    // The server registered a payload for this shared id after the local task bound its
                    // generation. The remote catalog is authoritative while connected; overwriting it here
                    // would make the next draw show the local copy of a server model.
                    if (trace != null) {
                        trace.connectionOverridden = true;
                        trace.outcome = "connection-owned";
                    }
                    return;
                }
                if (registerFailureForTest != null && registerFailureForTest.equals(context.modelId)) {
                    throw new RuntimeException("fixture injected payload registration failure");
                }
                long publishStart = trace == null ? 0L : System.nanoTime();
                // The server-derived hash pair is this payload's content identity: a hash of the model itself
                // plus the bake version. It replaces the whole-payload MD5 this funnel used to compute on the
                // client thread, and it keys the client's baked-geometry cache.
                boolean indexed = ClientModelManager.registerCatalogRow(
                    data,
                    "o:" + Long.toHexString(context.hash1) + ":" + Long.toHexString(context.hash2),
                    false,
                    !clientLocal,
                    context.location);
                if (indexed && catalog != null) catalog.applySubEntityIndices(context.modelId, data);
                if (trace != null) {
                    trace.registerAllNanos = System.nanoTime() - publishStart;
                }
                YSMSoundManager.registerModelSoundNames(mainModelId, soundNamesAndSizes);
                ClientModelMetadataRegistry.acceptStructuredAuthors(modelId, authors);
                // A direct sound request can precede any render target. Keep the same encrypted file
                // available for that case and for later target reloads after eviction.
                String cacheFileName = YSMClientCache
                    .generateCacheFileName(context.hash1, context.hash2, cacheContext.contextClientKey);
                if (cacheFileName != null) {
                    String folder = cacheContext.cacheFolderName == null ? "0" : cacheContext.cacheFolderName;
                    ClientModelManager.rememberOpenYsmModelCache(modelId, folder + "/" + cacheFileName, clientLocal);
                    // 评审 16：内容已有可重读的客户端缓存，目录态可以丢掉压缩载荷。
                    ClientModelManager.markCatalogContentReloadable(modelId);
                }
                // The pack's functions/*.molang bodies travel in this same payload; register them so the
                // model's
                // own scripts (fn.<name>) can be evaluated while it renders.
                PackUserFunctions.register(modelId, functionFiles);
                // The same bodies are also what AnimationManager reads as *animation control scripts*
                // (Config.MOLANG_CONTROL_SCRIPTS -> AnimationManager.applyControlScript ->
                // AnimationControlScripts.evaluate -> MolangScriptRegistry.controlScript), and until this
                // call MolangScriptRegistry had no writer at all in src/main, so hasScripts(animId) was
                // always false and that path was never reached. This is the reference branch's routing,
                // copied from ClientModelManager.collectMolangScript
                // (tmp/YesSteveModel-Unofficial-perf-previewUI .../client/ClientModelManager.java:967-994):
                // it decides the bucket by file name. `<anything>@player_ctrl_<slot>.molang` is the control
                // script for that slot; `name@<event>` is the function `name` subscribed to that event;
                // anything else is a plain `fn.<name>` function. The reference registers under the *main*
                // model id, which is the id CustomPlayerEntity.getAnimation() answers with - and therefore
                // the id AnimationManager.applyControlScript looks the registry up by.
                Map<String, String> scriptFunctions = new LinkedHashMap<>();
                Map<String, List<String>> scriptEvents = new LinkedHashMap<>();
                Map<String, String> scriptControls = new LinkedHashMap<>();
                for (Map.Entry<String, RawYsmModel.RawDataFile> functionFile : functionFiles.entrySet()) {
                    RawYsmModel.RawDataFile functionData = functionFile.getValue();
                    if (functionData == null || functionData.data == null) {
                        continue;
                    }
                    String controlSlot = MolangScriptRegistry.controlSlotOf(functionFile.getKey());
                    if (controlSlot != null) {
                        // @player_ctrl_<槽位>.molang：动画控制脚本，按槽位登记（每帧由求值器执行）。
                        String controlBody = MolangScriptRegistry.decode(functionData.data);
                        if (controlBody != null && !controlBody.trim()
                            .isEmpty()) {
                            scriptControls.putIfAbsent(controlSlot, controlBody);
                        }
                        continue;
                    }
                    String functionName = MolangScriptRegistry.functionNameOf(functionFile.getKey());
                    if (functionName == null) {
                        continue;
                    }
                    String functionBody = MolangScriptRegistry.decode(functionData.data);
                    if (functionBody == null || functionBody.trim()
                        .isEmpty()) {
                        continue;
                    }
                    scriptFunctions.put(functionName, functionBody);
                    String event = MolangScriptRegistry.eventOf(functionFile.getKey());
                    if (event != null) {
                        scriptEvents.computeIfAbsent(event, key -> new ArrayList<>())
                            .add(functionName);
                    }
                }
                MolangScriptRegistry.register(mainModelId, scriptFunctions, scriptEvents, scriptControls);
                // RemoteModelContent.java:182-203. Keep the just-projected input for a target still
                // waiting on this demand. It can reopen the normal encrypted file after eviction.
                if (demand != null && isCurrentOnDemand(demand)) {
                    ClientModelManager.acceptDemandedCatalogContent(modelId, data, demand.sounds);
                }
                if (trace != null) {
                    trace.publishNanos = System.nanoTime() - publishStart;
                }
                // The model's preview_animation and its disable_preview_rotation are registered by the
                // registration funnel itself (ClientModelManager.registerAll above), because they now ride in
                // the
                // ModelData this payload bridged to - the same carrier the wheel/settings declarations and
                // their
                // roaming namespace already used. So the GUI gets all of them whichever channel delivered the
                // model, and none of them is registered a second time here.
                registered = true;
                if (trace != null) {
                    trace.outcome = "registered";
                }
            } catch (Exception e) {
                if (trace != null) {
                    trace.outcome = "publish-failed";
                }
                context.activationError = ClientFailedCatalogEntry.message(e);
                ysmu.LOG.warn("Failed to register OpenYSM synced model " + context.modelId, e);
            } finally {
                if (trace != null) {
                    trace.publishGeneration = ClientModelManager.currentGeneration();
                    trace.queueWaitNanos = queuedAt == 0L ? -1L : taskStart - queuedAt;
                    ClientPerfTimeline.logRegistrationPublish(trace);
                }
                onRegistered.accept(registered);
            }
        });
        return true;
    }

    /** ModelPackDescriptor.java:7-22. No images are allocated when admitting a catalog. */
    private static List<ClientPackInfo> readPackData(YSMByteBuf buf) {
        int packCount = buf.readVarInt();
        if (packCount < 0 || packCount > MAX_SERVER_PACKS) {
            throw new IllegalStateException("Invalid OpenYSM pack index size: " + packCount);
        }
        List<ClientPackInfo> packs = new ArrayList<>(packCount);
        for (int i = 0; i < packCount; i++) {
            String hierarchy = buf.readString();

            int present = buf.readVarInt();
            if (present != 0 && present != 1) throw new IllegalStateException("Invalid pack cover flag");
            PackCover cover = present == 0 ? null
                : new PackCover(hierarchy, buf.readString(), buf.readVarInt(), buf.readString());

            String name = "";
            String description = "";
            if (buf.readVarInt() != 0) {
                name = buf.readString();
                description = buf.readString();
            }

            Map<String, Map<String, String>> lang = Maps.newHashMap();
            int languageCount = buf.readVarInt();
            if (languageCount < 0 || languageCount > MAX_PACK_LANGUAGES) {
                throw new IllegalStateException("Invalid OpenYSM pack language count: " + languageCount);
            }
            for (int language = 0; language < languageCount; language++) {
                String locale = buf.readString();
                int translationCount = buf.readVarInt();
                if (translationCount < 0 || translationCount > MAX_PACK_TRANSLATIONS) {
                    throw new IllegalStateException("Invalid OpenYSM pack translation count: " + translationCount);
                }
                Map<String, String> translations = Maps.newHashMap();
                for (int entry = 0; entry < translationCount; entry++) {
                    translations.put(buf.readString(), buf.readString());
                }
                lang.put(locale, translations);
            }
            packs.add(new ClientPackInfo(hierarchy, name, description, lang, null, cover));
        }
        if (buf.getRawBuf()
            .readableBytes() > 0) {
            // Reserved trailing varint written by the server (always 0). The legacy channel no longer needs to be
            // signalled through it: ServerModelManager sends the legacy request unconditionally.
            buf.readVarInt();
        }
        return packs;
    }

    /**
     * 发布点这一次同步的目录名 + 客户端密钥，**按值**捕获：包处理路径在设置这两个静态字段之后
     * 立即调用它，所以取到的就是这批字节所属那一轮的值；{@code registerLocalModel} 用自己那一族
     * 值构造 {@link CacheContext}。见该类注释。
     */
    private static CacheContext currentCacheContext() {
        return new CacheContext(currentCacheFolderName, clientKey);
    }

    /**
     * Decrypts a client cache file written by this session's OpenYSM sync into
     * clear bytes using the session client key. Returns null on failure. Used by
     * {@code ClientModelManager.loadRawModelFromCache} to re-read a model's own
     * sound bytes on first play, after the parsed payload that carried them is gone.
     * <p>
     * Falls back to the client's own local key so locally-registered models
     * ({@link LocalModelLoader}) stay readable even after a real server sync
     * overwrote {@link #clientKey}: those files live under folder {@code "0"} and are
     * written with the key {@link #localClientKey()} derives from the local
     * server_index key ({@link #registerLocalModel}). A file the session key cannot
     * open makes {@link YsmCrypt#read} throw, which is what selects the fallback -
     * the same rule the reference branch uses
     * ({@code tmp/YesSteveModel-Unofficial-perf-previewUI/.../client/sync/OpenYsmModelSyncClient.java:1094-1111}).
     */
    public static byte[] readClientCacheToClearBytes(byte[] cacheBytes) {
        if (cacheBytes == null) return null;
        if (clientKey != null) {
            try {
                return YsmCrypt.read(cacheBytes, clientKey);
            } catch (Exception ignored) {
                // fall through to the local key below
            }
        }
        byte[] localKey = localClientKey();
        if (localKey != null && localKey != clientKey) {
            try {
                return YsmCrypt.read(cacheBytes, localKey);
            } catch (Exception ignored) {
                // fall through: neither key opens this file
            }
        }
        return null;
    }

    /**
     * The client's own local cache key (derived from the local server_index key),
     * used for local model fallback registration.
     */
    static byte[] localClientKey() {
        byte[] serverKey = ServerModelManager.OPEN_YSM_SERVER_KEY;
        if (serverKey == null || serverKey.length != 56) return null;
        return OpenYsmModelSyncServer.createClientCacheKey(serverKey);
    }

    /**
     * 评审 06a：本地注册先尝试已验证的 {@code cache/client/0} 命中。
     * <p>
     * 命中时零服务端缓存读取、零转码、零重写。先复用目录，目录缺失或无效时才解密并解析已校验的同一份字节。
     * 客户端缓存缺失、校验不符或解析失败时返回
     * {@code false}，调用方再走原来的"读服务端缓存 → 转码 → 写客户端缓存"路径。方法故意不加类锁：它不读写任何
     * 同步会话字段，真实同步的 packet 03/reset 不必等本地注册，本地注册也不必等握手。
     * </p>
     *
     * @return 客户端缓存有效且模型注册路径已受理；{@code false} 表示需要回退到服务端缓存重建
     */
    public static boolean tryRegisterLocalModelFromClientCache(OpenYsmSyncInfo info) {
        return tryRegisterLocalModelFromClientCache(info, null);
    }

    /**
     * Instrumented overload used by {@link LocalModelLoader}: records verify/decrypt/parse/publish stages into
     * {@code trace} when the opt-in registration trace is on. {@code trace == null} is the production path and keeps
     * every decision and log line identical to the untraced method.
     */
    static boolean tryRegisterLocalModelFromClientCache(OpenYsmSyncInfo info,
        @Nullable ClientPerfTimeline.RegistrationTrace trace) {
        return tryRegisterLocalModelFromClientCache(info, trace, ClientModelManager.currentGeneration());
    }

    static boolean tryRegisterLocalModelFromClientCache(OpenYsmSyncInfo info,
        @Nullable ClientPerfTimeline.RegistrationTrace trace, long generation) {
        if (info == null || generation != ClientModelManager.currentGeneration()) {
            return false;
        }
        if (ClientModelManager.isDefaultModelId(new ResourceLocation(ysmu.MODID, info.getModelId()))) return true;
        // Bind the generation before the expensive read. A remote sync can replace this catalog while the cache is
        // being read and parsed; sampling the generation afterwards would stamp the stale local payload as if it
        // belonged to the new round and let it overwrite a model the server just delivered.
        if (trace != null) {
            trace.generation = generation;
        }
        passLocalRegistrationFenceForTest();
        byte[] localKey = localClientKey();
        if (localKey == null) {
            if (trace != null) {
                trace.outcome = "no-local-key";
            }
            return false;
        }
        CacheContext ctx = new CacheContext("0", localKey);
        byte[] packet = readVerifiedLocalPacket(info, localKey, ctx.cacheDir(), trace);
        if (packet == null) {
            if (trace != null && trace.outcome.equals("pending")) {
                trace.outcome = "cache-unusable";
            }
            return false;
        }
        if (trace != null) {
            trace.path = "cache";
        }
        try {
            ServerModelContext context = new ServerModelContext(
                info.getHash1(),
                info.getHash2(),
                info.getModelId(),
                info.isCustomSkinModel() ? 1 : 0,
                info.getFormat());
            // ClientCatalogProjection.java:146-166 reuses a published local member with unchanged content.
            // 1.7 persists the directory separately. Verify its backing file first (RemoteModelStore.java:695-718)
            // and use the same local publication fence as the complete payload, including connection ownership.
            long sidecarStart = trace == null ? 0L : System.nanoTime();
            CatalogSidecar.StoredCatalog catalog = CatalogSidecar.read(context.hash1, context.hash2);
            if (trace != null) trace.sidecarNanos = System.nanoTime() - sidecarStart;
            boolean registered;
            if (catalog != null) {
                if (trace != null) trace.path = "cache-sidecar";
                registered = registerParsedProjection(
                    new ParsedProjection(catalog),
                    context,
                    ctx,
                    generation,
                    registeredModel -> {},
                    null,
                    true,
                    trace);
            } else {
                byte[] clearBytes = decryptLocalPacket(packet, localKey, info, trace);
                if (clearBytes == null) return false;
                registered = parseAndRegisterModel(
                    clearBytes,
                    context,
                    ctx,
                    generation,
                    registeredModel -> {},
                    null,
                    LOCAL_SOURCE_KEY,
                    trace);
            }
            if (registered) {
                ysmu.LOG.info(
                    "[YSMU-LOCAL] Reused verified client cache for {} ({})",
                    info.getModelId(),
                    ctx.cacheFileName(info.getHash1(), info.getHash2()));
            }
            return registered;
        } catch (Exception failure) {
            ysmu.LOG.warn(
                "[YSMU-LOCAL] Verified client cache for {} could not be parsed; rebuilding from server cache: {}",
                info.getModelId(),
                failure.getMessage());
            return false;
        }
    }

    /**
     * 06a 的纯读取半边（包内可见，便于独立夹具验证）：按 hash 对算出文件名，验签并解密，返回干净载荷。
     * 不读服务端缓存、不写盘、不碰 Minecraft；失败统一返回 {@code null} 让调用方回退。
     */
    public static byte[] readVerifiedLocalClientCache(OpenYsmSyncInfo info, byte[] localKey, File cacheDir) {
        return readVerifiedLocalClientCache(info, localKey, cacheDir, null);
    }

    /** Instrumented overload: records the verify and decrypt halves when {@code trace} is non-null. */
    public static byte[] readVerifiedLocalClientCache(OpenYsmSyncInfo info, byte[] localKey, File cacheDir,
        @Nullable ClientPerfTimeline.RegistrationTrace trace) {
        byte[] packet = readVerifiedLocalPacket(info, localKey, cacheDir, trace);
        return packet == null ? null : decryptLocalPacket(packet, localKey, info, trace);
    }

    @Nullable
    private static byte[] readVerifiedLocalPacket(OpenYsmSyncInfo info, byte[] localKey, File cacheDir,
        @Nullable ClientPerfTimeline.RegistrationTrace trace) {
        if (info == null || localKey == null || localKey.length != 56 || cacheDir == null) {
            return null;
        }
        String cacheFileName = YSMClientCache.generateCacheFileName(info.getHash1(), info.getHash2(), localKey);
        if (cacheFileName == null) {
            return null;
        }
        long verifyStart = trace == null ? 0L : System.nanoTime();
        byte[] cachedBytes = YSMClientCache
            .readVerifiedFileContent(new File(cacheDir, cacheFileName), info.getHash1(), info.getHash2());
        if (trace != null) {
            trace.cacheVerifyNanos = System.nanoTime() - verifyStart;
        }
        return cachedBytes;
    }

    @Nullable
    private static byte[] decryptLocalPacket(byte[] cachedBytes, byte[] localKey, OpenYsmSyncInfo info,
        @Nullable ClientPerfTimeline.RegistrationTrace trace) {
        long decryptStart = trace == null ? 0L : System.nanoTime();
        try {
            return YsmCrypt.read(cachedBytes, localKey);
        } catch (Exception unreadable) {
            ysmu.LOG.warn(
                "[YSMU-LOCAL] Verified client cache {} could not be decrypted: {}",
                info.getModelId(),
                unreadable.getMessage());
            return null;
        } finally {
            if (trace != null) {
                trace.decryptNanos = System.nanoTime() - decryptStart;
            }
        }
    }

    /**
     * 注册单个本地模型（仅自己可见），由 {@link LocalModelLoader} 调用。
     * 复用真实同步的「服务端缓存 → transcode → 写客户端缓存 → 解密 → 解析 → apply」
     * 路径，不经过网络。
     *
     * <p>
     * 评审 06c：方法不再持类锁。它只读 volatile 的本地密钥值并把它们冻结进 {@link CacheContext}，
     * 文件 I/O 与解析都在锁外；真实同步的 packet 03/reset 不需要等本地重建，本地重建也不需要等握手。
     * 发布时仍由 {@code parseAndRegisterModel} 的 generation 栅栏拒绝过期结果。
     * </p>
     *
     * <p>
     * 本地注册取自己那一族状态**值**：目录 {@code "0"}、由本地 server_index 密钥派生的
     * {@link #localClientKey()}、以及 {@link ServerModelManager#OPEN_YSM_SERVER_KEY} 作服务端密钥。
     * 它们随 {@link CacheContext} 传给解析路径，**不改写** {@code clientKey}/
     * {@code currentCacheFolderName}：这两个字段是「最近一次同步发布的会话上下文」，懒加载重解密
     * （{@link #readClientCacheToClearBytes}）还要用；而模型真正的注册是在
     * {@code Minecraft.func_152344_a} 里稍后于客户端线程执行的。
     * </p>
     *
     * @return 模型主体注册成功（不可桥接的模型也会注册投射物/轮盘，返回 false）
     */
    public static boolean registerLocalModel(OpenYsmSyncInfo info, byte[] serverCacheBytes) {
        return registerLocalModel(info, serverCacheBytes, null);
    }

    /**
     * Instrumented overload used by {@link LocalModelLoader}: records transcode/write/parse/publish stages into
     * {@code trace} when the opt-in trace is on. {@code trace == null} keeps the production path unchanged.
     */
    static boolean registerLocalModel(OpenYsmSyncInfo info, byte[] serverCacheBytes,
        @Nullable ClientPerfTimeline.RegistrationTrace trace) {
        return registerLocalModel(info, serverCacheBytes, trace, ClientModelManager.currentGeneration());
    }

    static boolean registerLocalModel(OpenYsmSyncInfo info, byte[] serverCacheBytes,
        @Nullable ClientPerfTimeline.RegistrationTrace trace, long generation) {
        if (info == null || serverCacheBytes == null
            || serverCacheBytes.length == 0
            || generation != ClientModelManager.currentGeneration()) {
            return false;
        }
        if (ClientModelManager.isDefaultModelId(new ResourceLocation(ysmu.MODID, info.getModelId()))) return true;
        // Same rule as tryRegisterLocalModelFromClientCache: the generation belongs to the attempt, not to the
        // moment the transcode happens to finish. A remote round that starts during the transcode must win.
        if (trace != null) {
            trace.generation = generation;
            trace.path = "server";
        }
        passLocalRegistrationFenceForTest();
        byte[] localKey = localClientKey();
        if (localKey == null) {
            if (trace != null) {
                trace.outcome = "no-local-key";
            }
            return false;
        }
        byte[] localServerKey = ServerModelManager.OPEN_YSM_SERVER_KEY;
        if (localServerKey == null || localServerKey.length != 56) {
            if (trace != null) {
                trace.outcome = "no-server-key";
            }
            return false;
        }
        final CacheContext ctx = new CacheContext("0", localKey);
        try {
            long transcodeStart = trace == null ? 0L : System.nanoTime();
            YsmCrypt.TranscodeResult transcoded = YsmCrypt.transcodeServerDataToClientCacheWithClear(
                serverCacheBytes,
                localServerKey,
                ctx.contextClientKey,
                info.getHash1(),
                info.getHash2());
            if (trace != null) {
                trace.transcodeNanos = System.nanoTime() - transcodeStart;
            }
            File outFile = new File(ctx.cacheDir(), ctx.cacheFileName(info.getHash1(), info.getHash2()));
            long writeStart = trace == null ? 0L : System.nanoTime();
            writeCacheAtomically(outFile, transcoded.clientCache());
            if (trace != null) {
                trace.cacheWriteNanos = System.nanoTime() - writeStart;
            }
            byte[] clearBytes = transcoded.clearPayload();
            ServerModelContext context = new ServerModelContext(
                info.getHash1(),
                info.getHash2(),
                info.getModelId(),
                info.isCustomSkinModel() ? 1 : 0,
                info.getFormat());
            return parseAndRegisterModel(
                clearBytes,
                context,
                ctx,
                generation,
                registeredModel -> {},
                null,
                LOCAL_SOURCE_KEY,
                trace);
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to register local model {}: {}", info.getModelId(), e.getMessage());
            return false;
        }
    }

    /**
     * 客户端缓存写入：同目录唯一临时文件 → 原子替换。旧路径直接写目标文件，崩溃/断电会留下半截密文；
     * 下一次 join 会先把它当候选做签名校验并失败，再补传，虽然能恢复但白读一份坏文件。Windows 上文件被占用
     * （杀毒/索引器）时短暂重试，最终失败仍抛给调用方，行为与旧路径一致。
     */
    private static void writeCacheAtomically(File target, byte[] bytes) throws IOException {
        Path directory = target.toPath()
            .toAbsolutePath()
            .getParent();
        if (directory == null) {
            throw new IOException("Client cache target has no parent: " + target);
        }
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, target.getName(), ".tmp");
        try {
            Files.write(temporary, bytes);
            replaceCacheFile(target, temporary);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void replaceCacheFile(File target, Path temporary) throws IOException {
        // Share the target's per-path lock with ClientModelManager's cache invalidation. Identity reads and the
        // delete see either the old or the new complete file, never a version change between check and delete.
        Path path = target.toPath();
        synchronized (ClientModelManager.cacheFileLockFor(path)) {
            for (int attempt = 0;; attempt++) {
                // DirectoryAccess.java:326-332,342-350. Never replace a directory or link with a cache file.
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Unexpected file type for client cache " + target);
                }
                try {
                    try {
                        Files
                            .move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException atomicUnsupported) {
                        Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
                    }
                    return;
                } catch (IOException occupied) {
                    if (attempt >= 3) throw occupied;
                    try {
                        Thread.sleep(20L << attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread()
                            .interrupt();
                        throw new IOException("Interrupted while replacing client cache " + target, interrupted);
                    }
                }
            }
        }
    }

    private static void sendPayload(int sessionId, byte[] payload) {
        Consumer<byte[]> sink = payloadSink;
        if (sink != null) {
            sink.accept(payload);
            return;
        }
        if (ServerSwitchState.acceptsCatalog(currentConnection))
            NetworkHandler.CHANNEL.sendToServer(new C2SModelSyncPayload17(sessionId, payload));
    }

    private static void sendComplete(SyncProgress progress, int status, String message) {
        if (progress == null) {
            return;
        }
        synchronized (progress) {
            if (currentProgress != progress || syncToken != progress.sessionToken || progress.completionStarted) {
                return;
            }
            if (status == C2SCompleteFeedback17.STATUS_SUCCESS
                && (!progress.cacheProcessingComplete || progress.pendingModels > 0
                    || progress.pendingRegistrations.get() > 0
                    || syncStep < 3)) {
                return;
            }
            progress.completionStarted = true;
        }

        // Parsing, cache IO and packet handling run on workers. Minecraft player/chat state and connection teardown
        // are finalized on the client executor, like the queued registerAll publication above. Capturing the
        // progress object fences this task from a disconnect/rejoin or a newer round.
        Runnable completion = () -> finalizeCompletion(progress, status, message);
        if (clientTaskDispatcher != null) {
            scheduleOnClientThread(completion);
        } else {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null) {
                mc.func_152344_a(completion);
            } else {
                ysmu.LOG.warn("Cannot schedule OpenYSM sync completion without a Minecraft client");
            }
        }
    }

    private static void finalizeCompletion(SyncProgress progress, int status, String message) {
        synchronized (progress) {
            if (currentProgress != progress || syncToken != progress.sessionToken || !progress.completionStarted) {
                return;
            }
        }
        int finishedSession = progress.sessionId;
        int loaded;
        int downloaded;
        int cacheHits;
        int total;
        long startedMs;
        synchronized (progress) {
            loaded = progress.loadedModels;
            downloaded = progress.downloadedModels;
            cacheHits = progress.cacheHits;
            total = progress.totalModels;
            startedMs = progress.startedMs;
        }
        lastCompletion = new CompletionFeedback(status, loaded, downloaded, cacheHits, total);
        if (!isTestTransport()) {
            if (!ServerSwitchState.acceptsCatalog(currentConnection)) return;
            NetworkHandler.CHANNEL.sendToServer(
                new C2SCompleteFeedback17(finishedSession, status, loaded, downloaded, cacheHits, message));
        }
        if (status == C2SCompleteFeedback17.STATUS_SUCCESS) {
            ysmu.LOG.info(
                "OpenYSM client sync complete: loaded={}, downloaded={}, cacheHits={}, catalogSidecars={}, session={}",
                loaded,
                downloaded,
                cacheHits,
                SIDECAR_HITS.get(),
                finishedSession);
            ClientPerfTimeline.markSyncComplete(loaded, downloaded, cacheHits);
            // SHOW_MODEL_LOAD_CHAT: report the completed catalog only after every client-thread registration callback.
            long elapsed = startedMs == 0L ? 0L : System.currentTimeMillis() - startedMs;
            int failed = Math.max(0, total - loaded);
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.thePlayer != null) {
                // ChatComponentTranslation in 1.7.10 uses %s, so format elapsed/count arguments before dispatch.
                if (Config.SHOW_MODEL_LOAD_CHAT) {
                    mc.thePlayer.addChatMessage(
                        new ChatComponentTranslation(
                            "message.yes_steve_model.sync.complete",
                            String.format(Locale.ROOT, "%.2f", (double) elapsed)));
                    mc.thePlayer.addChatMessage(
                        new ChatComponentTranslation(
                            "message.yes_steve_model.sync.complete_models",
                            String.valueOf(loaded),
                            String.valueOf(failed),
                            String.valueOf(total)));
                } else if (failed > 0) {
                    mc.thePlayer.addChatMessage(
                        new ChatComponentTranslation(
                            "message.yes_steve_model.sync.complete_models",
                            String.valueOf(loaded),
                            String.valueOf(failed),
                            String.valueOf(total)));
                }
            }
        }
        synchronized (OpenYsmModelSyncClient.class) {
            if (currentProgress != progress || syncToken != progress.sessionToken) return;
            activationFailures = status == C2SCompleteFeedback17.STATUS_SUCCESS && !progress.failures.isEmpty()
                ? new ActivationFailures(progress.catalogGeneration, List.copyOf(progress.failures))
                : null;
            lastCompletedSessionId = finishedSession;
            resetConnectionState(status == C2SCompleteFeedback17.STATUS_SUCCESS);
        }
    }

    private static byte[] randomGarbage() {
        byte[] garbage = new byte[16 + RANDOM.nextInt(48)];
        RANDOM.nextBytes(garbage);
        return garbage;
    }

    /**
     * 一次同步 / 一次本地注册的**不可变**缓存上下文：客户端缓存目录名 + 这批字节所用的客户端密钥。
     *
     * <p>
     * 为什么必须随工作项传递而不是在发布点读静态字段：{@link #parseAndRegisterModel} 把模型真正的
     * 注册交给 {@code Minecraft.func_152344_a}，稍后在客户端线程上执行；而目录名/密钥的所有者可能已经
     * 不是这一轮了 —— 同一轮里 {@code sendComplete} → {@code resetConnectionState} 会把
     * {@code currentCacheFolderName} 置 null，下一轮同步会换掉 {@code clientKey}，本地注册则用的是
     * 另一族值（目录 {@code "0"} 与 {@link #localClientKey()}）。读静态字段就会把别人的目录/密钥写进
     * 模型自己的 {@code CACHED_MODEL_MD5} 记录，懒加载（{@link #readClientCacheToClearBytes}）随后
     * 找不到这个文件。
     * </p>
     *
     * <p>
     * 较参考分支的 {@code CacheContext}
     * （{@code tmp/YesSteveModel-Unofficial-perf-previewUI/.../client/sync/OpenYsmModelSyncClient.java:76-107}）
     * 少两个字段：这一树的发布闸门是 {@code ClientModelManager.currentGeneration()} 在
     * {@code parseAndRegisterModel} 内部就地采样的（{@code :417-426}），服务端密钥也由
     * {@link #registerLocalModel} 在类锁内直接读取，所以这里只需要目录名与客户端密钥。
     * </p>
     */
    private static final class CacheContext {

        final String cacheFolderName;
        final byte[] contextClientKey;

        CacheContext(String cacheFolderName, byte[] contextClientKey) {
            this.cacheFolderName = cacheFolderName;
            this.contextClientKey = contextClientKey == null ? null
                : Arrays.copyOf(contextClientKey, contextClientKey.length);
        }

        File cacheDir() {
            return ServerModelManager.CACHE_CLIENT.resolve(cacheFolderName == null ? "0" : cacheFolderName)
                .toFile();
        }

        String cacheFileName(long hash1, long hash2) {
            return YSMClientCache.generateCacheFileName(hash1, hash2, contextClientKey);
        }
    }

    private static final class RemoteModelDescriptor {

        private final ResourceLocation modelId;
        private final ServerModelContext context;
        private final long generation;
        private final byte[] serverKey;
        private final CacheContext cacheContext;
        private final NetworkManager connection;
        private final String sourceKey;
        private final RemoteModelImages images;

        private RemoteModelDescriptor(ResourceLocation modelId, ServerModelContext context, long generation,
            byte[] serverKey, CacheContext cacheContext, NetworkManager connection, String sourceKey) {
            this.modelId = modelId;
            this.context = context;
            this.generation = generation;
            this.serverKey = serverKey;
            this.cacheContext = cacheContext;
            this.connection = connection;
            this.sourceKey = sourceKey;
            this.images = context.mxc == null ? null
                : new RemoteModelImages(
                    new PreviewKey(
                        context.modelId,
                        "o:" + Long.toHexString(context.hash1) + ":" + Long.toHexString(context.hash2)),
                    context.mxc,
                    () -> isCurrentRemoteDescriptor(this) && ClientModelAccess.permitsRuntimeContent(modelId));
        }
    }

    private record DemandBackoff(int attempts, long retryAt, boolean terminal) {}

    private static final class PendingOnDemandDownload {

        private final long transferId;
        private final RemoteModelDescriptor descriptor;
        private final ModelFragments fragments = new ModelFragments();
        private final AtomicBoolean slotReleased = new AtomicBoolean();
        private volatile boolean boundOnly;
        private long lastProgressAt;
        private volatile boolean processing;
        private volatile ClientMxcTransfers.Fetch mxc;
        @Nullable
        private YSMSoundManager.TargetSounds sounds;

        private PendingOnDemandDownload(long transferId, RemoteModelDescriptor descriptor, boolean boundOnly) {
            this.transferId = transferId;
            this.descriptor = descriptor;
            this.boundOnly = boundOnly;
        }

        private void releaseSlot() {
            if (slotReleased.compareAndSet(false, true)) DOWNLOAD_PARSE_SLOTS.release();
        }
    }

    private static final class ModelHash {

        private final long hash1;
        private final long hash2;

        private ModelHash(long hash1, long hash2) {
            this.hash1 = hash1;
            this.hash2 = hash2;
        }
    }

    /**
     * ClientAssetTransfer.java:78,366-390,512-545,1132-1158. Packet 05 repeats the exact file length
     * instead of sending a final flag. Keep disjoint ranges directly in the destination buffer so an
     * out-of-order transfer does not require a second full-size allocation at assembly.
     */
    private static final class ModelFragments {

        private static final int MAX_FRAGMENT_RECORDS = 16_384;
        private final TreeMap<Integer, Integer> ends = new TreeMap<>();
        private int records;
        private int received;
        private byte[] payload;

        private boolean accept(int size, int offset, int length, ByteBuf data) {
            if (++records > MAX_FRAGMENT_RECORDS || size <= 0
                || size > MAX_MODEL_CACHE_BYTES
                || offset < 0
                || length <= 0
                || offset > size - length
                || length > data.readableBytes()) {
                return false;
            }
            if (payload == null) payload = new byte[size];
            if (payload.length != size) return false;
            int end = offset + length;
            Integer previous = ends.get(offset);
            if (previous != null) {
                if (previous != end) return false;
                for (int i = 0; i < length; i++) {
                    if (payload[offset + i] != data.getByte(data.readerIndex() + i)) return false;
                }
                return true;
            }
            var lower = ends.lowerEntry(offset);
            if (lower != null && lower.getValue() > offset) return false;
            Integer higher = ends.higherKey(offset);
            if (higher != null && end > higher) return false;
            data.readBytes(payload, offset, length);
            ends.put(offset, end);
            received += length;
            return true;
        }

        private boolean complete() {
            // All accepted ranges are disjoint and bounded by payload.length.
            return received == payload.length;
        }
    }

    // RemoteCatalogActivation.java:156-169, state/ActivationSnapshot.java:56-94. One terminal state
    // per published id, including aliases. Only finishModel transitions it, under the round monitor.
    private enum Activation {
        PENDING,
        READY,
        FAILED
    }

    private static final class ServerModelContext {

        private final long hash1;
        private final long hash2;
        private final UUID uuid;
        private final String modelId;
        private final CatalogLocation location;
        private final Type catalogType;
        private final List<String> textureNames;
        private final MxcAssetPacket.Identity mxc;
        @Nullable
        private final String sourceRevision;
        @SuppressWarnings("unused")
        private final int customSkinModel;
        @SuppressWarnings("unused")
        private final int version;
        private volatile Activation activation = Activation.PENDING;
        private final AtomicBoolean downloadRequestQueued = new AtomicBoolean();
        private final AtomicBoolean downloadSlotReserved = new AtomicBoolean();
        /** Same content hash, different advertised model IDs (评审 01); completed from the canonical payload. */
        private final List<ServerModelContext> aliases = new ArrayList<>();
        private volatile boolean downloadParseTaskSubmitted;
        private String activationError = "Content validation failed";
        private ModelFragments fragments;

        /** The local loader reads the actual source record. A remote publication always passes its own address. */
        private ServerModelContext(long hash1, long hash2, String modelId, int customSkinModel, int version) {
            this(hash1, hash2, modelId, customSkinModel, version, ServerModelManager.registeredLocation(modelId));
        }

        private ServerModelContext(long hash1, long hash2, String modelId, int customSkinModel, int version,
            @Nullable CatalogLocation location) {
            this(hash1, hash2, modelId, customSkinModel, version, location, Type.UNKNOWN, List.of());
        }

        private ServerModelContext(long hash1, long hash2, String modelId, int customSkinModel, int version,
            @Nullable CatalogLocation location, Type catalogType, List<String> textureNames) {
            this(hash1, hash2, modelId, customSkinModel, version, location, catalogType, textureNames, null);
        }

        private ServerModelContext(long hash1, long hash2, String modelId, int customSkinModel, int version,
            @Nullable CatalogLocation location, Type catalogType, List<String> textureNames,
            @Nullable MxcAssetPacket.Identity mxc) {
            this(hash1, hash2, modelId, customSkinModel, version, location, catalogType, textureNames, mxc, null);
        }

        private ServerModelContext(long hash1, long hash2, String modelId, int customSkinModel, int version,
            @Nullable CatalogLocation location, Type catalogType, List<String> textureNames,
            @Nullable MxcAssetPacket.Identity mxc, @Nullable String sourceRevision) {
            this.hash1 = hash1;
            this.hash2 = hash2;
            this.uuid = new UUID(hash1, hash2);
            this.modelId = modelId;
            this.location = location;
            this.catalogType = catalogType == null ? Type.UNKNOWN : catalogType;
            this.textureNames = textureNames == null ? List.of() : List.copyOf(textureNames);
            this.mxc = mxc;
            this.sourceRevision = sourceRevision;
            this.customSkinModel = customSkinModel;
            this.version = version;
        }
    }
}
