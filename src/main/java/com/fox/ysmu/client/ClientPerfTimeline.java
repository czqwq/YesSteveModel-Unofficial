package com.fox.ysmu.client;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import javax.annotation.Nullable;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.texture.ModelTextureRegistry;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

/**
 * Client-side loading measurements for the review 00/16 and B3 acceptance runs. Diagnostics only: nothing here is
 * consulted by a loading, rendering or scheduling decision.
 *
 * <p>
 * The old shape kept every measurement in an independent static field: packet 03 set the sync start, the render
 * thread set the first-draw flag, and {@code beginFrame}/{@code endFrame} stretched a single "load frame" start across
 * frames when a render tick END was missed. A round could therefore be read half-old/half-new, the default model and
 * an applied model both counted as "first correct draw", and a player who never got the selected model produced no
 * terminal result at all.
 *
 * <p>
 * This version keeps all mutable state of one sync round in a single {@link Round} object, swapped under
 * {@link #LOCK}. Packet 03 starts a round; the render thread only ever sees the round it was handed at frame START.
 * A round always ends with one explicit {@link Outcome}: {@code TARGET_DRAWN}, {@code TARGET_TEXTURE_MISMATCH},
 * {@code NO_SELECTION}, {@code TIMEOUT}, {@code CONNECTION_RESET} or {@code SUPERSEDED}.
 *
 * <p>
 * <b>Selection and target windows.</b> The built-in {@code ysmu:default/main} model is a fallback, never a selected
 * target, and the local selection can arrive later than the first world frame. The loading measurement therefore has
 * two phases:
 *
 * <ul>
 * <li><b>waiting</b> (sync to the first non-default {@code requested}): null requests and default-model frames are
 * sampled here, capped at 600 frames. The cap reports {@code NO_SELECTION} and marks the window {@code truncated} but
 * does <b>not</b> close the round: a selection arriving after the cap revives the target phase and the round's final
 * outcome becomes {@code TARGET_DRAWN} or {@code TIMEOUT}. If no selection ever arrives, the cap result stands and a
 * boundary keeps it as {@code NO_SELECTION}.</li>
 * <li><b>target</b> (first non-default {@code requested} to its first successful draw): this phase gets its own 600
 * frame budget, so default waiting frames can never consume it. Reaching the cap without the target is
 * {@code TIMEOUT}.</li>
 * </ul>
 *
 * Both phases retain {@code framesSeen}, {@code truncated}, the raw frame arrays and GC/heap samples. The post-target
 * window is 600 frames after the target, as before. The log line for an outcome reports the phase that ended
 * ({@code waiting} or {@code target}). A waiting cap milestone is logged separately when it is reached.
 */
public final class ClientPerfTimeline {

    private static final long STARTED_MILLIS = ManagementFactory.getRuntimeMXBean()
        .getStartTime();
    private static final int WINDOW_LIMIT = 600;
    private static final Object LOCK = new Object();
    private static final List<GarbageCollectorMXBean> GC_BEANS = ManagementFactory.getGarbageCollectorMXBeans();
    private static final GcSource SYSTEM_GC = ClientPerfTimeline::systemGcSnapshot;
    private static final NanoClock SYSTEM_CLOCK = System::nanoTime;
    private static final AtomicInteger SYNC_COMPLETIONS = new AtomicInteger();

    /**
     * Opt-in registration/sync stage tracing. Off by default, so a normal client allocates no trace objects and emits
     * no lines. Enable with {@code YSMU_PERF_REGISTRATION=1}, {@code -Dysmu.perf.registration=true} or
     * {@code Config.DEBUG_MODEL_LOAD}. The env var and the property are read once because neither can change at
     * runtime; {@link #installPerfTraceForTest} is the deterministic seam for the offline checks.
     */
    private static final String PERF_TRACE_PROPERTY = "ysmu.perf.registration";
    private static final boolean PERF_TRACE_ENV_ENABLED = "1".equals(System.getenv("YSMU_PERF_REGISTRATION"));
    private static final boolean PERF_TRACE_PROPERTY_ENABLED = Boolean
        .parseBoolean(System.getProperty(PERF_TRACE_PROPERTY, "false"));
    private static volatile Boolean perfTraceOverride;

    /** Local registrations whose stages were traced, keyed by model id; only written while tracing is enabled. */
    private static final Map<String, RegistrationTrace> REGISTRATION_TRACES = new ConcurrentHashMap<>();

    /** Sampling cost of the tick-END local-selection read; aggregated so the per-tick path stays line-free. */
    private static final int SELECTION_SAMPLE_REPORT_INTERVAL = 200;
    private static long selectionSampleCount;
    private static long selectionSampleNanosTotal;
    private static long selectionSampleNanosMax;
    @Nullable
    private static ResourceLocation lastSelectionSampleModel;

    /**
     * Receipts of clientbound selection ({@link com.fox.ysmu.network.message.SyncModelInfo}) packets, keyed by the
     * entity id the packet names, while the opt-in boundary trace is on. The map is bounded by the number of tracked
     * players (a newer packet for the same entity replaces the older receipt) and is empty while tracing is off.
     */
    private static final Map<Integer, SelectionReceipt> SELECTION_RECEIPTS = new ConcurrentHashMap<>();

    /** The local player's selection as last read at tick END, so the tick that first observes a change can be named. */
    @Nullable
    private static ResourceLocation lastTickSelectionModel;
    @Nullable
    private static SelectionBoundary lastSelectionBoundary;

    /**
     * The built-in fallback main model. This mirrors {@code CustomPlayerModel.DEFAULT_MAIN_MODEL}; it is duplicated
     * here because that class extends the engine renderer and this diagnostics-only class must stay loadable by the
     * offline check without GeckoLib or Minecraft classes.
     */
    static final ResourceLocation DEFAULT_MAIN_MODEL = ModelIdUtil
        .getMainId(new ResourceLocation(ysmu.MODID, "default"));

    private static final ResourceLocation DEFAULT_BASE_MODEL = ModelIdUtil
        .getParentModelId(DEFAULT_MAIN_MODEL);

    /** What a frame drew; mirrors {@code CustomPlayerRenderer.Drawn} without exposing the renderer's decision. */
    public enum DrawnKind {
        REQUESTED,
        APPLIED,
        FALLBACK,
        NONE
    }

    /** One world-pass draw report; the renderer fills this only after {@code super.doRender} returned. */
    public record DrawReport(@Nullable ResourceLocation requestedModel,
        @Nullable ResourceLocation drawnModel, DrawnKind kind, boolean preview, boolean textureMatched,
        boolean rendered) {}

    /** Terminal result of one sync round. */
    enum Outcome {
        TARGET_DRAWN,
        TARGET_TEXTURE_MISMATCH,
        NO_SELECTION,
        TIMEOUT,
        CONNECTION_RESET,
        SUPERSEDED
    }

    /** Which sampling window a render frame belongs to; chosen once at frame START. */
    private enum FrameWindow {
        NONE,
        WAITING,
        LOAD,
        POST
    }

    /** A single GC/heap observation; the injected seam makes the offline check deterministic. */
    record GcSnapshot(long usedHeapBytes, long collectionCount, long collectionTimeMillis) {}

    @FunctionalInterface
    interface GcSource {

        GcSnapshot snapshot();
    }

    @FunctionalInterface
    interface NanoClock {

        long nanoTime();
    }

    /**
     * One 600-frame window, frozen into an immutable view for the offline check. For the waiting window
     * {@code complete} means a non-default request was observed and {@code truncated} means the 600-frame selection
     * cap was reached first; both can be true when a late selection arrives after the cap. For the target window
     * {@code complete} means the target was drawn and {@code truncated}
     * means its own 600-frame budget was reached first. For the post-target window {@code complete} means 600 frames
     * were collected and {@code truncated} means a 601st frame existed. {@code framesSeen} never exceeds 600.
     */
    record WindowSnapshot(int framesSeen, boolean truncated, boolean complete, long p95Nanos, long p99Nanos,
        long maxNanos, long intervalP95Nanos, long intervalP99Nanos, long intervalMaxNanos, long peakHeapBytes,
        long gcCountDelta, long gcTimeDeltaMillis) {}

    /** Read-only view of the current (or last closed) round. */
    record Snapshot(long roundId, Outcome outcome, @Nullable ResourceLocation target, boolean syncCompleted,
        long sinceSyncNanos, long sinceTargetNanos, WindowSnapshot waitingWindow, WindowSnapshot loadWindow,
        WindowSnapshot postWindow, long publishCalls, long publishedTotal, long publishNanosTotal,
        long publishNanosMax, long uploadCalls, long uploadsTotal, long uploadNanosTotal, long uploadNanosMax,
        int pendingModelsMax, long peakHeapBytes, long gcCountDelta, long gcTimeDeltaMillis) {}

    /**
     * Stage attribution for the startup/first-draw profile. Every timestamp is {@code 0} when the event never
     * happened; the derived fields report {@code -1} in that case. This is a diagnostic view only.
     */
    record StartupProfile(long roundId, Outcome outcome, @Nullable ResourceLocation model, int geometryCount,
        int textureCount, boolean syncCompleted, int downloaded, int cacheHits, boolean cacheHit,
        long syncToSelectionNanos, long selectionToRequestNanos, long requestToBuildStartNanos, long buildNanos,
        long publishQueueNanos, long requestToPublishNanos, long publishToUploadNanos, long uploadQueueNanos,
        long uploadNanos, long uploadToDrawNanos, long syncToDrawNanos, long syncToCacheRegistrationNanos,
        long nativeLoadNanos, long scanNanos, long localRegistrationNanos, long clientInitNanos, long preInitNanos,
        long preSyncNanos) {}

    /**
     * One local model registration's measured stages. Diagnostics only: created by
     * {@link #beginRegistrationTrace(String)} when tracing is enabled (otherwise {@code null}, so the off path
     * allocates nothing), mutated by the registering thread and, for the publish half, by the client thread that runs
     * the queued registration. Every field is {@code -1} when that stage did not run. No value here is read by a
     * loading, rendering or scheduling decision.
     */
    public static final class RegistrationTrace {

        public final String modelId;
        public final long startedNanos;
        /** Which read path this attempt used: {@code cache}, {@code server}, {@code skip} or {@code none}. */
        public String path = "none";
        /** Terminal local outcome, e.g. {@code queued-cache}, {@code skipped-available}, {@code registered}. */
        public String outcome = "pending";
        /** Generation captured before the read; {@link #publishGeneration} is the one seen by the client task. */
        public long generation = -1L;
        public long publishGeneration = -1L;
        public long cacheVerifyNanos = -1L;
        public long decryptNanos = -1L;
        public long serverReadNanos = -1L;
        public long transcodeNanos = -1L;
        public long cacheWriteNanos = -1L;
        public long parseOpenNanos = -1L;
        public long deserializeNanos = -1L;
        public long footerNanos = -1L;
        public long bridgeNanos = -1L;
        public long sidecarNanos = -1L;
        /** Queue time from submitting the client task to its first instruction (a client-tick boundary). */
        public long queueWaitNanos = -1L;
        /** Time inside the client-thread publish section (registerAll plus the auxiliary registries). */
        public long publishNanos = -1L;
        /** The {@code ClientModelManager.registerAll} call alone, which is where the payload becomes visible. */
        public long registerAllNanos = -1L;
        public long totalNanos = -1L;
        /** The generation fence discarded this publication. */
        public boolean generationStale;
        /** A server payload had already claimed this shared id, so the local publish was dropped. */
        public boolean connectionOverridden;

        private RegistrationTrace(String modelId) {
            this.modelId = modelId;
            this.startedNanos = System.nanoTime();
        }
    }

    private static volatile long clientInitAt;
    private static volatile long clientInitStartedAt;
    private static volatile long localRegistrationStartedAt;
    private static volatile long localRegistrationFinishedAt;
    private static volatile long latestSelectionAt;
    @Nullable
    private static volatile ResourceLocation latestSelectionModel;
    private static volatile long processStartNanos;
    private static volatile NanoClock clock = SYSTEM_CLOCK;
    private static volatile GcSource gcSource = SYSTEM_GC;

    /** The whole per-round state; replaced under {@link #LOCK} by {@link #markSyncStart()}. */
    private static Round round;
    private static Snapshot lastClosedSnapshot;
    @Nullable
    private static StartupProfile lastClosedProfile;
    private static long nextRoundId;

    // Frame state is render-thread only, but it is read by the connection boundary, so it lives under LOCK too.
    private static long frameStart;
    private static long lastFrameStart;
    private static long frameStartInterval;
    private static Round frameRound;
    private static FrameWindow frameWindow = FrameWindow.NONE;

    private ClientPerfTimeline() {}

    private static boolean isDefaultModel(@Nullable ResourceLocation modelId) {
        return modelId != null && (DEFAULT_BASE_MODEL.equals(modelId)
            || DEFAULT_BASE_MODEL.equals(ModelIdUtil.getParentModelId(modelId)));
    }

    public static void markClientInitStart() {
        if (clientInitStartedAt == 0L) {
            clientInitStartedAt = System.nanoTime();
        }
        ensureProcessStart();
    }

    public static void markLocalRegistrationStart() {
        if (localRegistrationStartedAt == 0L) {
            localRegistrationStartedAt = System.nanoTime();
        }
    }

    public static void markLocalRegistrationFinished() {
        localRegistrationFinishedAt = System.nanoTime();
    }

    public static void markClientInit() {
        clientInitAt = System.nanoTime();
        ensureProcessStart();
        ysmu.LOG.info("[YSMU-PERF] client init complete elapsedMs={}", millisSinceStart());
        logStartupProfile(null, "startup");
    }

    /**
     * The local player's selected model reached the client. Called from the client tick; only the first non-null
     * selection of a round is used for the stage attribution.
     * <p>
     * Change-driven on purpose: the caller reads the EEP every tick, so this method must not repeat the clock read,
     * the volatile writes and the lock for a selection it already recorded. A null or default selection clears the
     * snapshot, because carrying the previous A into a later round would prefill that round's selection timestamp and
     * hide the real B (A → empty → new round → B).
     */
    public static void markSelection(@Nullable ResourceLocation modelId) {
        if (modelId == null) {
            clearSelectionSnapshot();
            return;
        }
        if (modelId.equals(latestSelectionModel)) {
            return;
        }
        if (isDefaultModel(modelId)) {
            clearSelectionSnapshot();
            return;
        }
        long now = clock.nanoTime();
        latestSelectionModel = modelId;
        latestSelectionAt = now;
        synchronized (LOCK) {
            Round current = round;
            if (current == null || current.selectionAt != 0L) {
                return;
            }
            current.selectionAt = now;
            current.selectionModel = modelId;
            if (current.firstRequestModel != null && current.firstRequestModel.equals(modelId)) {
                current.targetRequestAt = current.firstRequestAt;
                current.geometryCount = current.pendingGeometryCount;
                current.textureCount = current.pendingTextureCount;
            }
        }
    }

    /** Drops the cached selection so an empty/default selection does not prefill the next round. */
    private static void clearSelectionSnapshot() {
        if (latestSelectionModel == null && latestSelectionAt == 0L) {
            return;
        }
        synchronized (LOCK) {
            latestSelectionModel = null;
            latestSelectionAt = 0L;
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Opt-in stage tracing (registration / model-info / selection sampling). Everything below is diagnostics only.
    // ---------------------------------------------------------------------------------------------------------------

    /** Whether the opt-in registration/sync stage tracing is on (the env var/property, or the model-load debug switch). */
    public static boolean perfTraceEnabled() {
        Boolean override = perfTraceOverride;
        if (override != null) {
            return override;
        }
        return Config.DEBUG_MODEL_LOAD || PERF_TRACE_ENV_ENABLED || PERF_TRACE_PROPERTY_ENABLED;
    }

    /**
     * Starts one local registration trace, or returns {@code null} when tracing is off so the normal path allocates
     * nothing and behaves exactly as before.
     */
    @Nullable
    public static RegistrationTrace beginRegistrationTrace(String modelId) {
        if (!perfTraceEnabled()) {
            return null;
        }
        return new RegistrationTrace(modelId == null ? "unknown" : modelId);
    }

    /** Emits one per-model registration stage line and records the trace for the offline check. */
    public static void logRegistrationTrace(RegistrationTrace trace) {
        if (trace == null) {
            return;
        }
        trace.totalNanos = System.nanoTime() - trace.startedNanos;
        REGISTRATION_TRACES.put(trace.modelId, trace);
        try {
            ysmu.LOG.info(
                "[YSMU-PERF] local registration model={} path={} outcome={} totalMs={} verifyMs={} decryptMs={} readMs={} transcodeMs={} writeMs={} parseOpenMs={} deserializeMs={} footerMs={} bridgeMs={} sidecarMs={} generation={}",
                trace.modelId,
                trace.path,
                trace.outcome,
                nanosToMillis(trace.totalNanos),
                nanosToMillis(trace.cacheVerifyNanos),
                nanosToMillis(trace.decryptNanos),
                nanosToMillis(trace.serverReadNanos),
                nanosToMillis(trace.transcodeNanos),
                nanosToMillis(trace.cacheWriteNanos),
                nanosToMillis(trace.parseOpenNanos),
                nanosToMillis(trace.deserializeNanos),
                nanosToMillis(trace.footerNanos),
                nanosToMillis(trace.bridgeNanos),
                nanosToMillis(trace.sidecarNanos),
                trace.generation);
        } catch (Throwable ignored) {
            // Diagnostics must never change the registration result.
        }
    }

    /** Emits the client-thread half of a traced local registration (queue wait and publish cost). */
    public static void logRegistrationPublish(RegistrationTrace trace) {
        if (trace == null) {
            return;
        }
        REGISTRATION_TRACES.put(trace.modelId, trace);
        try {
            ysmu.LOG.info(
                "[YSMU-PERF] local registration publish model={} outcome={} queueWaitMs={} publishMs={} registerAllMs={} generation={} publishGeneration={} stale={} overridden={}",
                trace.modelId,
                trace.outcome,
                nanosToMillis(trace.queueWaitNanos),
                nanosToMillis(trace.publishNanos),
                nanosToMillis(trace.registerAllNanos),
                trace.generation,
                trace.publishGeneration,
                trace.generationStale,
                trace.connectionOverridden);
        } catch (Throwable ignored) {
            // Diagnostics must never change the registration result.
        }
    }

    /**
     * Tick-END cost of reading the local player's selection, plus the selection-phase deltas of the current round.
     * One line per selection change and one every {@link #SELECTION_SAMPLE_REPORT_INTERVAL} samples, so enabling the
     * trace does not turn the per-tick path into a log flood.
     */
    public static void noteSelectionSample(long nanos, @Nullable ResourceLocation modelId) {
        if (!perfTraceEnabled() || nanos < 0L) {
            return;
        }
        long samples;
        long maximum;
        double average;
        long syncToSelection;
        long selectionToRequest;
        boolean changed;
        synchronized (LOCK) {
            selectionSampleCount++;
            selectionSampleNanosTotal += nanos;
            selectionSampleNanosMax = Math.max(selectionSampleNanosMax, nanos);
            changed = modelId == null ? lastSelectionSampleModel != null
                : !modelId.equals(lastSelectionSampleModel);
            lastSelectionSampleModel = modelId;
            if (!changed && selectionSampleCount % SELECTION_SAMPLE_REPORT_INTERVAL != 0L) {
                return;
            }
            samples = selectionSampleCount;
            maximum = selectionSampleNanosMax;
            average = selectionSampleNanosTotal / (double) selectionSampleCount / 1_000_000.0D;
            Round current = round;
            syncToSelection = current == null ? -1L
                : nanosBetween(current.syncStartedAt, current.selectionAt, true);
            selectionToRequest = current == null ? -1L
                : nanosBetween(current.selectionAt, current.targetRequestAt, true);
        }
        try {
            ysmu.LOG.info(
                "[YSMU-PERF] selection sampling ticks={} changed={} model={} sampleMs={} avgSampleMs={} maxSampleMs={} syncToSelectionMs={} selectionToRequestMs={}",
                samples,
                changed,
                modelId == null ? "none" : modelId,
                nanosToMillis(nanos),
                average,
                nanosToMillis(maximum),
                nanosToMillis(syncToSelection),
                nanosToMillis(selectionToRequest));
        } catch (Throwable ignored) {
            // Diagnostics only.
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Selection packet boundary tracing: server enqueue -> netty receive -> the client tick that first reads the
    // selection. The 1.1 s "sync -> selection" gap was outside the packet apply itself, so these timestamps split it
    // into "when did the server enqueue", "when did netty see it" and "when did the client tick observe it". Every
    // entry point returns before allocating while tracing is off; nothing here is read by a scheduling decision.
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * One receipt for a clientbound selection packet, recorded on the network thread. The server-side timestamps
     * stay {@code -1} unless the sender runs in this JVM (integrated server): a dedicated server's {@code nanoTime}
     * has a different origin, so the two clocks must not be subtracted from each other.
     */
    private static final class SelectionReceipt {

        private final int entityId;
        private final long intentId;
        @Nullable
        private final String modelId;
        private final long receivedAtNanos;
        private final long sentAtNanos;
        private final long sendToReceiveNanos;
        /** Terminal EEP apply result reported by the client task, or {@code null} while it is still pending. */
        @Nullable
        private volatile String applyOutcome;
        /** Whether this receipt already produced its one "arrived but the tick has not seen it" line. */
        private volatile boolean tickNoted;

        private SelectionReceipt(int entityId, long intentId, @Nullable String modelId, long receivedAtNanos,
            long sentAtNanos) {
            this.entityId = entityId;
            this.intentId = intentId;
            this.modelId = modelId;
            this.receivedAtNanos = receivedAtNanos;
            this.sentAtNanos = sentAtNanos;
            this.sendToReceiveNanos = sentAtNanos < 0L ? -1L : receivedAtNanos - sentAtNanos;
        }
    }

    /**
     * One measured selection boundary, recorded for the offline check and the summary line. Every timing field is
     * {@code -1} when that half could not be observed (no packet, no round, or a dedicated server whose send side
     * cannot be compared). {@code syncCompleteToSendNanos} is signed: a negative value means the packet was enqueued
     * before the client's cache registration completed.
     */
    record SelectionBoundary(String outcome, int entityId, long intentId, @Nullable String modelId, long roundId,
        @Nullable String applyOutcome, long syncCompleteToSendNanos, long sendToReceiveNanos, long receiveToTickNanos,
        long tickSampleNanos, long syncToSelectionNanos, long syncToReceiveNanos, long syncCompleteToReceiveNanos) {}

    /**
     * The network thread received a clientbound selection packet. Called from
     * {@code SyncModelInfo.Handler#onMessage} only while tracing is on. {@code sentAtNanos} is {@code -1} on a
     * dedicated server; the same-JVM case adds the send-to-receive delta.
     */
    public static void noteSelectionPacketReceived(int entityId, long intentId, @Nullable String modelId,
        long receivedAtNanos, long receivedWallMillis, long sentAtNanos) {
        if (!perfTraceEnabled()) {
            return;
        }
        long sinceSyncPacket03 = -1L;
        long sinceSyncComplete = -1L;
        long roundId = -1L;
        synchronized (LOCK) {
            Round current = round;
            if (current != null) {
                roundId = current.id;
                sinceSyncPacket03 = signedNanosSince(receivedAtNanos, current.syncStartedAt);
                sinceSyncComplete = signedNanosSince(receivedAtNanos, current.syncCompletedAt);
            }
        }
        SELECTION_RECEIPTS
            .put(entityId, new SelectionReceipt(entityId, intentId, modelId, receivedAtNanos, sentAtNanos));
        try {
            ysmu.LOG.info(
                "[YSMU-PERF] selection packet received entity={} intent={} model={} round={} epochMs={} uptimeMs={} sinceSyncPacket03Ms={} sinceSyncCompleteMs={} sendToReceiveMs={} sendToReceiveSource={}",
                entityId,
                intentId,
                modelId == null || modelId.isEmpty() ? "none" : modelId,
                roundId,
                receivedWallMillis,
                receivedWallMillis - STARTED_MILLIS,
                optionalMillis(sinceSyncPacket03),
                optionalMillis(sinceSyncComplete),
                optionalMillis(sentAtNanos < 0L ? -1L : receivedAtNanos - sentAtNanos),
                sentAtNanos < 0L ? "unavailable" : "same-jvm");
        } catch (Throwable ignored) {
            // Diagnostics only.
        }
    }

    /** The client task applied (or deliberately did not apply) the packet; {@code outcome} is the apply trace result. */
    public static void noteSelectionApplyOutcome(int entityId, long intentId, @Nullable String outcome) {
        if (!perfTraceEnabled() || outcome == null) {
            return;
        }
        SelectionReceipt receipt = SELECTION_RECEIPTS.get(entityId);
        if (receipt != null && receipt.intentId == intentId) {
            receipt.applyOutcome = outcome;
        }
    }

    /**
     * Tick END, after the local selection was read. Distinguishes the four possible boundaries for the local player:
     * the packet and the tick agree ({@code packet-then-tick}); the packet was applied but the next tick still shows
     * the old model ({@code packet-arrived-tick-not-yet}); the model changed without any traced packet
     * ({@code tick-without-packet}); or the tick changed to a different model than the traced packet
     * ({@code tick-other-model}). A receipt may first report the not-yet state and later the resolving
     * packet-then-tick line; each state is logged once.
     */
    public static void noteSelectionTickBoundary(int localEntityId, @Nullable ResourceLocation selectedModelId,
        long tickSampleNanos) {
        if (!perfTraceEnabled()) {
            return;
        }
        long now = clock.nanoTime();
        SelectionBoundary boundary = null;
        synchronized (LOCK) {
            boolean changed = selectedModelId == null ? lastTickSelectionModel != null
                : !selectedModelId.equals(lastTickSelectionModel);
            lastTickSelectionModel = selectedModelId;
            Round current = round;
            SelectionReceipt receipt = localEntityId < 0 ? null : SELECTION_RECEIPTS.get(localEntityId);
            if (receipt != null) {
                String outcome = receipt.applyOutcome;
                // Only a changed EEP is something the next tick must observe; "applied" means the packet named the
                // model the client already had, so there is no tick boundary to wait for.
                boolean applied = "applied-model-changed".equals(outcome);
                boolean reportable = selectedModelId != null && !isDefaultModel(selectedModelId);
                boolean matches = selectedModelId != null && receipt.modelId != null
                    && receipt.modelId.equals(selectedModelId.toString());
                if (changed && matches) {
                    receipt.tickNoted = true;
                    if (reportable) {
                        boundary = buildSelectionBoundary("packet-then-tick", receipt, current, now, tickSampleNanos);
                    }
                    SELECTION_RECEIPTS.remove(localEntityId, receipt);
                } else if (changed) {
                    receipt.tickNoted = true;
                    if (reportable) {
                        boundary = buildSelectionBoundary("tick-other-model", receipt, current, now, tickSampleNanos);
                    }
                    SELECTION_RECEIPTS.remove(localEntityId, receipt);
                } else if (!receipt.tickNoted && applied && reportable) {
                    // The EEP write already happened but this tick still reads the old model. Keep the receipt so a
                    // later tick that finally shows it can still report the full packet-to-tick delta.
                    receipt.tickNoted = true;
                    boundary = buildSelectionBoundary(
                        "packet-arrived-tick-not-yet",
                        receipt,
                        current,
                        now,
                        tickSampleNanos);
                } else if (!receipt.tickNoted && outcome != null && !"pending".equals(outcome)) {
                    // The packet was applied for someone else, was rejected, or lost its world; it will never change
                    // the local EEP, so it cannot produce a boundary.
                    receipt.tickNoted = true;
                    SELECTION_RECEIPTS.remove(localEntityId, receipt);
                }
            } else if (changed && selectedModelId != null && !isDefaultModel(selectedModelId)) {
                boundary = buildSelectionBoundary("tick-without-packet", null, current, now, tickSampleNanos);
            }
        }
        if (boundary == null) {
            return;
        }
        lastSelectionBoundary = boundary;
        try {
            ysmu.LOG.info(
                "[YSMU-PERF] selection boundary outcome={} entity={} intent={} model={} round={} apply={} syncCompleteToSendMs={} sendToReceiveMs={} receiveToTickMs={} tickSampleMs={} syncToSelectionMs={} syncToReceiveMs={} syncCompleteToReceiveMs={}",
                boundary.outcome(),
                boundary.entityId(),
                boundary.intentId(),
                boundary.modelId() == null ? "none" : boundary.modelId(),
                boundary.roundId(),
                boundary.applyOutcome() != null ? boundary.applyOutcome()
                    : boundary.entityId() < 0 ? "none" : "pending",
                optionalMillis(boundary.syncCompleteToSendNanos()),
                optionalMillis(boundary.sendToReceiveNanos()),
                optionalMillis(boundary.receiveToTickNanos()),
                optionalMillis(boundary.tickSampleNanos()),
                optionalMillis(boundary.syncToSelectionNanos()),
                optionalMillis(boundary.syncToReceiveNanos()),
                optionalMillis(boundary.syncCompleteToReceiveNanos()));
        } catch (Throwable ignored) {
            // Diagnostics only.
        }
    }

    private static SelectionBoundary buildSelectionBoundary(String outcome, @Nullable SelectionReceipt receipt,
        @Nullable Round current, long tickAt, long tickSampleNanos) {
        long receiveToTick = receipt == null ? -1L : Math.max(0L, tickAt - receipt.receivedAtNanos);
        // Same convention as the startup profile and selection sampling: a selection observed before the round
        // started (it was already on the client) reports 0, not a negative duration.
        long syncToSelection = current == null ? -1L
            : nanosBetween(current.syncStartedAt, current.selectionAt, true);
        long syncToReceive = receipt == null || current == null ? -1L
            : signedNanosSince(receipt.receivedAtNanos, current.syncStartedAt);
        long syncCompleteToReceive = receipt == null || current == null ? -1L
            : signedNanosSince(receipt.receivedAtNanos, current.syncCompletedAt);
        long syncCompleteToSend = receipt == null || current == null || receipt.sentAtNanos < 0L ? -1L
            : signedNanosSince(receipt.sentAtNanos, current.syncCompletedAt);
        return new SelectionBoundary(
            outcome,
            receipt == null ? -1 : receipt.entityId,
            receipt == null ? -1L : receipt.intentId,
            receipt == null ? null : receipt.modelId,
            current == null ? -1L : current.id,
            receipt == null ? null : receipt.applyOutcome,
            syncCompleteToSend,
            receipt == null ? -1L : receipt.sendToReceiveNanos,
            receiveToTick,
            tickSampleNanos,
            syncToSelection,
            syncToReceive,
            syncCompleteToReceive);
    }

    /** Signed interval, or {@code -1} when {@code from} was never recorded. Negative means {@code to} lies before it. */
    private static long signedNanosSince(long to, long from) {
        return from == 0L ? -1L : to - from;
    }

    /** Formats a boundary delta without clamping negatives away; {@code -1} is the explicit "not observed" value. */
    private static String optionalMillis(long nanos) {
        return nanos == -1L ? "-1" : String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0D);
    }

    /** Package-private seam for the offline check: the most recent boundary record, or {@code null}. */
    @Nullable
    static SelectionBoundary lastSelectionBoundaryForTest() {
        return lastSelectionBoundary;
    }

    /** Package-private seam for the offline check: how many packets the receipt table currently holds. */
    static int selectionReceiptCountForTest() {
        return SELECTION_RECEIPTS.size();
    }

    /** A build request passed admission and was handed to the loader (or is about to be submitted). */
    public static void markBuildQueued(ResourceLocation modelId, int geometryCount, int textureCount) {
        if (modelId == null || isDefaultModel(modelId)) {
            return;
        }
        long now = clock.nanoTime();
        synchronized (LOCK) {
            Round current = round;
            if (current == null) {
                return;
            }
            if (current.selectionModel == null) {
                if (current.firstRequestAt == 0L) {
                    current.firstRequestAt = now;
                    current.firstRequestModel = modelId;
                    current.pendingGeometryCount = geometryCount;
                    current.pendingTextureCount = textureCount;
                }
                return;
            }
            if (modelId.equals(current.selectionModel) && current.targetRequestAt == 0L) {
                current.targetRequestAt = now;
                current.geometryCount = geometryCount;
                current.textureCount = textureCount;
            }
        }
    }

    public static void markBuildStarted(ResourceLocation modelId) {
        markPipelineTimestamp(modelId, 1);
    }

    public static void markBuildFinished(ResourceLocation modelId) {
        markPipelineTimestamp(modelId, 2);
    }

    public static void markGeometryPublished(ResourceLocation modelId) {
        markPipelineTimestamp(modelId, 3);
    }

    public static void markUploadQueued(ResourceLocation modelId) {
        markPipelineTimestamp(modelId, 4);
    }

    public static void markUploadComplete(ResourceLocation modelId) {
        markPipelineTimestamp(modelId, 5);
    }

    private static void markPipelineTimestamp(ResourceLocation modelId, int stage) {
        if (modelId == null) {
            return;
        }
        long now = clock.nanoTime();
        synchronized (LOCK) {
            Round current = round;
            if (current == null || current.selectionModel == null
                || !modelId.equals(current.selectionModel)) {
                return;
            }
            switch (stage) {
                case 1:
                    if (current.buildStartedAt == 0L) current.buildStartedAt = now;
                    return;
                case 2:
                    current.buildFinishedAt = now;
                    return;
                case 3:
                    if (current.publishAt == 0L) current.publishAt = now;
                    return;
                case 4:
                    if (current.uploadQueuedAt == 0L) current.uploadQueuedAt = now;
                    return;
                case 5:
                    current.uploadCompleteAt = now;
                    return;
                default:
                    return;
            }
        }
    }

    /**
     * Packet 03 received: start a new measurement round. A previous round that never reached a terminal outcome is
     * reported as {@code SUPERSEDED} instead of being silently dropped.
     */
    public static void markSyncStart() {
        synchronized (LOCK) {
            long now = clock.nanoTime();
            closeOpenFrame(now);
            Round previous = round;
            if (previous != null) {
                if (previous.outcome == null) {
                    // A full waiting window with no non-default request is the no-selection conclusion. Until a
                    // boundary, the round is still allowed to accept a late selection after the sample cap.
                    previous.outcome = !previous.selectionSeen && previous.waitingTruncated
                        ? Outcome.NO_SELECTION
                        : Outcome.SUPERSEDED;
                    clearPhaseCompletion(previous);
                    finishOutcome(previous, now);
                } else if (previous.outcome == Outcome.TARGET_DRAWN && !previous.postReported) {
                    reportPost(previous);
                }
                closeRound(previous, now);
            }
            Round next = new Round(++nextRoundId, now, gcSource.snapshot());
            if (latestSelectionModel != null) {
                next.selectionAt = latestSelectionAt;
                next.selectionModel = latestSelectionModel;
            }
            round = next;
            ysmu.LOG.info("[YSMU-PERF] sync round started round={}", next.id);
        }
    }

    /**
     * Cache registration finished. This is a marker, not a terminal condition: the selected model may still be
     * building or uploading, so the round keeps waiting for its target draw, timeout or connection boundary.
     */
    public static void markSyncComplete(int loaded, int downloaded, int cacheHits) {
        int completions;
        synchronized (LOCK) {
            // Semantics unchanged: every completed sync increments exactly once, regardless of the measurement
            // round. The increment and the round marker are one step so a sync start cannot slip between them.
            completions = SYNC_COMPLETIONS.incrementAndGet();
            if (round != null) {
                round.syncCompleted = true;
                round.syncCompletedAt = clock.nanoTime();
                round.syncDownloaded = downloaded;
                round.syncCacheHits = cacheHits;
            }
        }
        ysmu.LOG.info(
            "[YSMU-PERF] cache registration complete elapsedMs={} loaded={} downloaded={} cacheHits={} completions={}",
            millisSinceStart(),
            loaded,
            downloaded,
            cacheHits,
            completions);
    }

    /** Diagnostic count of completed syncs in this process; same meaning and lifetime as before. */
    public static int syncCompletionCount() {
        return SYNC_COMPLETIONS.get();
    }

    /**
     * Connection boundary: report whatever the current round was doing and reset the per-connection frame state.
     * The process-wide sync completion count is deliberately not reset.
     */
    public static void resetForConnection() {
        synchronized (LOCK) {
            long now = clock.nanoTime();
            closeOpenFrame(now);
            Round current = round;
            if (current != null) {
                if (current.outcome == null) {
                    current.outcome = !current.selectionSeen && current.waitingTruncated
                        ? Outcome.NO_SELECTION
                        : Outcome.CONNECTION_RESET;
                    clearPhaseCompletion(current);
                    finishOutcome(current, now);
                } else if (current.outcome == Outcome.TARGET_DRAWN && !current.postReported) {
                    reportPost(current);
                }
                closeRound(current, now);
            }
            round = null;
            frameStart = 0L;
            lastFrameStart = 0L;
            frameStartInterval = 0L;
            frameRound = null;
            frameWindow = FrameWindow.NONE;
            latestSelectionAt = 0L;
            latestSelectionModel = null;
            lastSelectionSampleModel = null;
            SELECTION_RECEIPTS.clear();
            lastTickSelectionModel = null;
        }
    }

    /**
     * One world-pass draw result. A default or null request is a waiting frame, not a terminal result: the local
     * selection can be applied after the first world frame. Only a non-default requested model that was really drawn
     * with a matching skin after the engine's render call returned can complete the round.
     */
    public static void markDrawnModel(DrawReport report) {
        if (report == null || report.preview()) {
            return;
        }
        synchronized (LOCK) {
            Round current = round;
            if (current == null) {
                return;
            }
            boolean provisionalNoSelection = current.outcome == Outcome.NO_SELECTION && !current.selectionSeen;
            if (current.outcome != null && !provisionalNoSelection) {
                return;
            }
            long now = clock.nanoTime();
            ResourceLocation requested = report.requestedModel();
            if (requested == null || DEFAULT_MAIN_MODEL.equals(requested)) {
                // The default model (or no request at all) can be drawn for as long as the real selection is
                // pending. Its frame stays in the waiting window and can never start the post-target window.
                return;
            }
            if (provisionalNoSelection) {
                reviveAfterNoSelection(current, requested);
            }
            if (!current.selectionSeen) {
                beginTargetPhase(current);
                // The frame that first reports a non-default request belongs to the target window even when its
                // draw was a fallback/applied substitute or failed: the request itself is what starts the budget.
                // NONE is the overflow frame after the waiting sample cap; it is reclassified the same way.
                if (frameStart != 0L && frameRound == current
                    && (frameWindow == FrameWindow.WAITING || frameWindow == FrameWindow.NONE)) {
                    frameWindow = FrameWindow.LOAD;
                }
            }
            if (!report.rendered()) {
                return;
            }
            if (report.kind() != DrawnKind.REQUESTED
                || !requested.equals(report.drawnModel())) {
                // A fallback or an applied model is normal while the target is pending; keep waiting without
                // pretending a frame was the target.
                return;
            }
            if (!report.textureMatched()) {
                conclude(current, Outcome.TARGET_TEXTURE_MISMATCH, requested, now);
                return;
            }
            current.drawAt = now;
            conclude(current, Outcome.TARGET_DRAWN, requested, now);
        }
    }

    /** Render tick START. Always overwrites the previous start, so a missing END cannot accumulate into this frame. */
    public static void beginFrame() {
        synchronized (LOCK) {
            long now = clock.nanoTime();
            long interval = lastFrameStart == 0L ? -1L : now - lastFrameStart;
            frameStart = now;
            lastFrameStart = now;
            frameStartInterval = interval;

            Round current = round;
            FrameWindow window = FrameWindow.NONE;
            if (current != null) {
                if (current.outcome == null) {
                    if (!current.selectionSeen) {
                        if (current.waitingFrames < WINDOW_LIMIT) {
                            window = FrameWindow.WAITING;
                        }
                    } else if (current.loadFrames < WINDOW_LIMIT) {
                        window = FrameWindow.LOAD;
                    }
                } else if (current.outcome == Outcome.TARGET_DRAWN && !current.postReported) {
                    if (current.postFrames < WINDOW_LIMIT) {
                        window = FrameWindow.POST;
                    } else {
                        current.postTruncated = true;
                        current.postComplete = true;
                        reportPost(current);
                    }
                }
            }
            frameRound = current;
            frameWindow = window;
            if (current != null && window != FrameWindow.NONE) {
                sample(current, window);
            }
        }
    }

    /** Render tick END: attribute the frame to the window chosen at START and close/publish windows when due. */
    public static void endFrame() {
        synchronized (LOCK) {
            if (frameStart == 0L) {
                return;
            }
            long now = clock.nanoTime();
            long duration = now - frameStart;
            Round current = frameRound;
            FrameWindow window = frameWindow;
            frameStart = 0L;
            frameRound = null;
            frameWindow = FrameWindow.NONE;
            if (current == null || window == FrameWindow.NONE) {
                return;
            }
            recordFrame(current, window, duration, frameStartInterval);
            if (window == FrameWindow.WAITING) {
                if (!current.selectionSeen && current.waitingFrames >= WINDOW_LIMIT) {
                    // The sample window is full. Report NO_SELECTION now, but keep the round open: the real client
                    // can select its model after this cap, and losing that target is exactly the failure this
                    // measurement must avoid. A later non-default request revives the round into the target phase
                    // and the final outcome becomes TARGET_DRAWN or TIMEOUT.
                    current.outcome = Outcome.NO_SELECTION;
                    current.target = null;
                    current.targetAt = 0L;
                    current.waitingComplete = false;
                    current.waitingTruncated = true;
                    current.loadComplete = false;
                    current.loadTruncated = false;
                    finishOutcome(current, now);
                }
            } else if (window == FrameWindow.LOAD) {
                if (current.outcome == null && current.loadFrames >= WINDOW_LIMIT) {
                    current.outcome = Outcome.TIMEOUT;
                    current.target = null;
                    current.targetAt = 0L;
                    current.waitingComplete = true;
                    current.loadComplete = false;
                    current.loadTruncated = true;
                    finishOutcome(current, now);
                } else if (current.loadReportPending) {
                    finishOutcome(current, now);
                }
            }
        }
    }

    /**
     * B3b seam: a publish step finished. Diagnostics only; it never changes a round's outcome or the publish policy.
     */
    public static void markPublish(long nanos, int published) {
        synchronized (LOCK) {
            Round current = round;
            if (current == null) {
                return;
            }
            current.publishCalls++;
            current.publishedTotal += Math.max(0, published);
            if (nanos >= 0L) {
                current.publishNanosTotal += nanos;
                current.publishNanosMax = Math.max(current.publishNanosMax, nanos);
            }
        }
    }

    /**
     * B3b seam: a texture upload batch finished. {@code pendingModels} is the number of models still waiting for
     * uploads after this batch; it is only recorded, never used to schedule anything.
     */
    public static void markTextureUploads(long nanos, int uploads, int pendingModels) {
        synchronized (LOCK) {
            Round current = round;
            if (current == null) {
                return;
            }
            current.uploadCalls++;
            current.uploadsTotal += Math.max(0, uploads);
            current.pendingModelsMax = Math.max(current.pendingModelsMax, Math.max(0, pendingModels));
            if (nanos >= 0L) {
                current.uploadNanosTotal += nanos;
                current.uploadNanosMax = Math.max(current.uploadNanosMax, nanos);
            }
        }
    }

    /** Package-private seam for {@code ClientPerfTimelineCheck}: deterministic time. */
    static void installTestClock(NanoClock testClock) {
        clock = testClock == null ? SYSTEM_CLOCK : testClock;
    }

    /** Package-private seam for {@code ClientPerfTimelineCheck}: deterministic heap/GC observations. */
    static void installTestGcSource(GcSource testSource) {
        gcSource = testSource == null ? SYSTEM_GC : testSource;
    }

    /** Package-private seam for the offline checks: force the opt-in stage trace; {@code null} restores the switch. */
    static void installPerfTraceForTest(@Nullable Boolean enabled) {
        perfTraceOverride = enabled;
    }

    /** The trace recorded for one model id while tracing was on, or {@code null}. */
    @Nullable
    static RegistrationTrace registrationTraceForTest(String modelId) {
        return REGISTRATION_TRACES.get(modelId);
    }

    static void clearRegistrationTracesForTest() {
        REGISTRATION_TRACES.clear();
    }

    static long selectionSampleCountForTest() {
        synchronized (LOCK) {
            return selectionSampleCount;
        }
    }

    /** Read-only startup/first-draw attribution for the current round (or startup-only when no round is active). */
    static StartupProfile startupProfile() {
        synchronized (LOCK) {
            return round != null ? buildStartupProfile(round)
                : lastClosedProfile != null ? lastClosedProfile : buildStartupProfile(null);
        }
    }

    private static StartupProfile buildStartupProfile(@Nullable Round current) {
        ResourceLocation model = current == null ? latestSelectionModel : current.selectionModel;
        long syncAt = current == null ? 0L : current.syncStartedAt;
        long selectionAt = current == null ? latestSelectionAt : current.selectionAt;
        long requestAt = current == null ? 0L : current.targetRequestAt;
        long buildStart = current == null ? 0L : current.buildStartedAt;
        long buildFinish = current == null ? 0L : current.buildFinishedAt;
        long publishAt = current == null ? 0L : current.publishAt;
        long uploadQueuedAt = current == null ? 0L : current.uploadQueuedAt;
        long uploadCompleteAt = current == null ? 0L : current.uploadCompleteAt;
        long drawAt = current == null || current.selectionModel == null ? 0L : current.drawAt;
        int downloaded = current == null ? 0 : current.syncDownloaded;
        int cacheHits = current == null ? 0 : current.syncCacheHits;
        boolean syncCompleted = current != null && current.syncCompleted;
        boolean cacheHit = syncCompleted && downloaded == 0 && cacheHits > 0;
        return new StartupProfile(
            current == null ? -1L : current.id,
            current == null ? null : current.outcome,
            model,
            current == null ? 0 : current.geometryCount,
            current == null ? 0 : current.textureCount,
            syncCompleted,
            downloaded,
            cacheHits,
            cacheHit,
            nanosBetween(syncAt, selectionAt, true),
            nanosBetween(selectionAt, requestAt, true),
            nanosBetween(requestAt, buildStart, true),
            nanosBetween(buildStart, buildFinish, true),
            nanosBetween(buildFinish, publishAt, true),
            nanosBetween(requestAt, publishAt, true),
            nanosBetween(publishAt, uploadCompleteAt, true),
            nanosBetween(publishAt, uploadQueuedAt, true),
            uploadCompleteAt == 0L ? -1L
                : nanosBetween(uploadQueuedAt != 0L ? uploadQueuedAt : publishAt, uploadCompleteAt, true),
            nanosBetween(uploadCompleteAt, drawAt, true),
            nanosBetween(syncAt, drawAt, true),
            nanosBetween(syncAt, current == null ? 0L : current.syncCompletedAt, true),
            -1L,
            -1L,
            localRegistrationStartedAt > 0L && localRegistrationFinishedAt > 0L
                ? Math.max(0L, localRegistrationFinishedAt - localRegistrationStartedAt)
                : -1L,
            clientInitAt > 0L && processStartNanos > 0L ? Math.max(0L, clientInitAt - processStartNanos) : -1L,
            clientInitStartedAt > 0L && processStartNanos > 0L
                ? Math.max(0L, clientInitStartedAt - processStartNanos)
                : -1L,
            current != null && clientInitAt > 0L && syncAt > 0L ? Math.max(0L, syncAt - clientInitAt) : -1L);
    }

    /** Positive interval when both endpoints exist; {@code -1} when either is missing. */
    private static long nanosBetween(long from, long to, boolean allowZero) {
        if (from == 0L || to == 0L) {
            return -1L;
        }
        long delta = to - from;
        if (delta < 0L) {
            return allowZero ? 0L : -1L;
        }
        return delta;
    }

    private static void logStartupProfile(@Nullable Round current, String phase) {
        StartupProfile profile = buildStartupProfile(current);
        ysmu.LOG.info(
            "[YSMU-PERF] startup profile phase={} round={} outcome={} model={} skin=unknown builds={} textures={} cacheHit={} downloaded={} cacheHits={} syncToSelectionMs={} selectionToRequestMs={} requestToBuildStartMs={} buildMs={} publishQueueMs={} requestToPublishMs={} publishToUploadMs={} uploadQueueMs={} uploadMs={} uploadToDrawMs={} syncToDrawMs={} syncToCacheRegistrationMs={} nativeLoadMs={} scanMs={} localRegistrationMs={} clientInitMs={} preInitMs={} preSyncMs={}",
            phase,
            profile.roundId(),
            profile.outcome() == null ? "unresolved" : profile.outcome(),
            profile.model() == null ? "none" : profile.model(),
            profile.geometryCount(),
            profile.textureCount(),
            profile.syncCompleted() ? (profile.cacheHit() ? "yes" : "no") : "unknown",
            profile.downloaded(),
            profile.cacheHits(),
            nanosToMillis(profile.syncToSelectionNanos()),
            nanosToMillis(profile.selectionToRequestNanos()),
            nanosToMillis(profile.requestToBuildStartNanos()),
            nanosToMillis(profile.buildNanos()),
            nanosToMillis(profile.publishQueueNanos()),
            nanosToMillis(profile.requestToPublishNanos()),
            nanosToMillis(profile.publishToUploadNanos()),
            nanosToMillis(profile.uploadQueueNanos()),
            nanosToMillis(profile.uploadNanos()),
            nanosToMillis(profile.uploadToDrawNanos()),
            nanosToMillis(profile.syncToDrawNanos()),
            nanosToMillis(profile.syncToCacheRegistrationNanos()),
            nanosToMillis(profile.nativeLoadNanos()),
            nanosToMillis(profile.scanNanos()),
            nanosToMillis(profile.localRegistrationNanos()),
            nanosToMillis(profile.clientInitNanos()),
            nanosToMillis(profile.preInitNanos()),
            nanosToMillis(profile.preSyncNanos()));
    }

    private static void ensureProcessStart() {
        if (processStartNanos == 0L) {
            long elapsedMillis = System.currentTimeMillis() - STARTED_MILLIS;
            processStartNanos = System.nanoTime() - elapsedMillis * 1_000_000L;
        }
    }

    /** Package-private seam: clear the measurement round and the test seams. The sync count keeps its semantics. */
    static void resetTestState() {
        synchronized (LOCK) {
            round = null;
            lastClosedSnapshot = null;
            lastClosedProfile = null;
            nextRoundId = 0L;
            clientInitAt = 0L;
            clientInitStartedAt = 0L;
            localRegistrationStartedAt = 0L;
            localRegistrationFinishedAt = 0L;
            latestSelectionAt = 0L;
            latestSelectionModel = null;
            processStartNanos = 0L;
            frameStart = 0L;
            lastFrameStart = 0L;
            frameStartInterval = 0L;
            frameRound = null;
            frameWindow = FrameWindow.NONE;
            clock = SYSTEM_CLOCK;
            gcSource = SYSTEM_GC;
            perfTraceOverride = null;
            REGISTRATION_TRACES.clear();
            selectionSampleCount = 0L;
            selectionSampleNanosTotal = 0L;
            selectionSampleNanosMax = 0L;
            lastSelectionSampleModel = null;
            SELECTION_RECEIPTS.clear();
            lastTickSelectionModel = null;
            lastSelectionBoundary = null;
        }
    }

    /** Package-private read-only view of the current round, or {@code null} when no round is active. */
    @Nullable
    static Snapshot snapshot() {
        synchronized (LOCK) {
            return round == null ? null : buildSnapshot(round, clock.nanoTime());
        }
    }

    /** Package-private read-only view of the last round closed by a sync start or a connection reset. */
    @Nullable
    static Snapshot lastClosedSnapshot() {
        synchronized (LOCK) {
            return lastClosedSnapshot;
        }
    }

    /**
     * A non-default request arrived after the waiting cap reported NO_SELECTION. Keep the capped waiting samples,
     * clear the provisional outcome, and let the target phase measure the late selection. The earlier
     * NO_SELECTION log remains as the cap milestone; the round's final outcome is the target-phase one.
     */
    private static void reviveAfterNoSelection(Round current, ResourceLocation requested) {
        current.outcome = null;
        current.outcomeReported = false;
        current.target = null;
        current.targetAt = 0L;
        current.loadComplete = false;
        current.loadTruncated = false;
        ysmu.LOG.info(
            "[YSMU-PERF] late selection after NO_SELECTION round={} model={}; target phase started",
            current.id,
            requested);
    }

    /** Starts the target phase on the first non-default requested model. */
    private static void beginTargetPhase(Round current) {
        current.selectionSeen = true;
        current.waitingComplete = true;
        if (!current.waitingWindowReported && current.waitingFrames > 0) {
            // The default/null render segment is part of the loading measurement; report it when the target phase
            // starts, including the common case where the waiting window is far below its cap.
            current.waitingWindowReported = true;
            logWindow("waiting", current.id, windowSnapshot(current, FrameWindow.WAITING));
        }
        GcSnapshot gc = gcSource.snapshot();
        current.loadGcBaselineCount = gc.collectionCount();
        current.loadGcBaselineTime = gc.collectionTimeMillis();
        current.loadPeakHeap = gc.usedHeapBytes();
        current.loadGcCount = 0L;
        current.loadGcTime = 0L;
    }

    /**
     * Ends the current round with an explicit target-phase outcome. If a target frame is still open, the outcome line
     * and window are deferred to END so that frame's duration is part of the target window.
     */
    private static void conclude(Round current, Outcome outcome, @Nullable ResourceLocation target, long now) {
        if (current.outcome != null) {
            return;
        }
        current.outcome = outcome;
        current.target = target;
        current.targetAt = target == null ? 0L : now;
        current.waitingComplete = true;
        current.loadComplete = outcome == Outcome.TARGET_DRAWN;
        current.loadTruncated = false;
        sample(current, FrameWindow.LOAD);
        if (frameStart != 0L && frameRound == current && frameWindow == FrameWindow.LOAD) {
            current.loadReportPending = true;
        } else {
            finishOutcome(current, now);
        }
    }

    /** Emits the outcome and the window that ended it exactly once. */
    private static void finishOutcome(Round current, long now) {
        if (current.outcomeReported) {
            return;
        }
        current.outcomeReported = true;
        current.loadReportPending = false;
        boolean targetPhase = current.selectionSeen;
        FrameWindow phase = targetPhase ? FrameWindow.LOAD : FrameWindow.WAITING;
        sample(current, phase);
        WindowSnapshot window = windowSnapshot(current, phase);
        long eventAt = current.targetAt != 0L ? current.targetAt : now;
        long sinceSyncMs = (eventAt - current.syncStartedAt) / 1_000_000L;
        long sinceInitMs = clientInitAt == 0L ? -1L : (eventAt - clientInitAt) / 1_000_000L;
        ysmu.LOG.info(
            "[YSMU-PERF] load outcome={} round={} phase={} model={} framesSeen={} truncated={} windowComplete={} syncComplete={} sinceSyncMs={} sinceInitMs={} skinMatched={} gpuKb={}",
            current.outcome,
            current.id,
            targetPhase ? "target" : "waiting",
            current.target == null ? "none" : current.target,
            window.framesSeen(),
            window.truncated(),
            window.complete(),
            current.syncCompleted,
            sinceSyncMs,
            sinceInitMs,
            current.outcome == Outcome.TARGET_DRAWN,
            ModelTextureRegistry.residentGpuBytes() / 1024L);
        if (targetPhase || !current.waitingWindowReported) {
            logWindow(targetPhase ? "load" : "waiting", current.id, window);
            if (!targetPhase) {
                current.waitingWindowReported = true;
            }
        }
        if (current.outcome == Outcome.TARGET_DRAWN) {
            GcSnapshot baseline = gcSource.snapshot();
            current.postGcBaselineCount = baseline.collectionCount();
            current.postGcBaselineTime = baseline.collectionTimeMillis();
            current.postPeakHeap = baseline.usedHeapBytes();
            current.postGcCount = 0L;
            current.postGcTime = 0L;
        }
        logStartupProfile(current, "round");
    }

    /** Emits the post-target window once (at the 601st frame or when the round closes earlier). */
    private static void reportPost(Round current) {
        if (current.postReported) {
            return;
        }
        current.postReported = true;
        if (current.postFrames >= WINDOW_LIMIT) {
            current.postComplete = true;
        }
        logWindow("post", current.id, windowSnapshot(current, FrameWindow.POST));
    }

    /** Records one completed frame; END is the only place a frame count and a duration are committed. */
    private static void recordFrame(Round current, FrameWindow window, long duration, long interval) {
        if (window == FrameWindow.WAITING) {
            if (current.waitingFrames < WINDOW_LIMIT) {
                int index = current.waitingFrames++;
                current.waitingDurations[index] = duration;
                current.waitingIntervals[index] = interval;
            }
        } else if (window == FrameWindow.LOAD) {
            if (current.loadFrames < WINDOW_LIMIT) {
                int index = current.loadFrames++;
                current.loadDurations[index] = duration;
                current.loadIntervals[index] = interval;
            }
        } else if (window == FrameWindow.POST) {
            if (current.postFrames < WINDOW_LIMIT) {
                int index = current.postFrames++;
                current.postDurations[index] = duration;
                current.postIntervals[index] = interval;
            }
            if (current.postFrames >= WINDOW_LIMIT) {
                current.postComplete = true;
            }
        }
        sample(current, window);
    }

    /** Samples heap and GC counters for a window and for the round total. */
    private static void sample(Round current, FrameWindow window) {
        GcSnapshot gc = gcSource.snapshot();
        current.totalPeakHeap = Math.max(current.totalPeakHeap, gc.usedHeapBytes());
        current.totalGcCount = Math.max(0L, gc.collectionCount() - current.syncGcBaselineCount);
        current.totalGcTime = Math.max(0L, gc.collectionTimeMillis() - current.syncGcBaselineTime);
        if (window == FrameWindow.WAITING) {
            current.waitingPeakHeap = Math.max(current.waitingPeakHeap, gc.usedHeapBytes());
            current.waitingGcCount = Math.max(0L, gc.collectionCount() - current.syncGcBaselineCount);
            current.waitingGcTime = Math.max(0L, gc.collectionTimeMillis() - current.syncGcBaselineTime);
        } else if (window == FrameWindow.LOAD) {
            current.loadPeakHeap = Math.max(current.loadPeakHeap, gc.usedHeapBytes());
            current.loadGcCount = Math.max(0L, gc.collectionCount() - current.loadGcBaselineCount);
            current.loadGcTime = Math.max(0L, gc.collectionTimeMillis() - current.loadGcBaselineTime);
        } else if (window == FrameWindow.POST) {
            current.postPeakHeap = Math.max(current.postPeakHeap, gc.usedHeapBytes());
            current.postGcCount = Math.max(0L, gc.collectionCount() - current.postGcBaselineCount);
            current.postGcTime = Math.max(0L, gc.collectionTimeMillis() - current.postGcBaselineTime);
        }
    }

    /** Next sync start or connection reset while a frame is open: commit that frame, then leave END a no-op. */
    private static void closeOpenFrame(long now) {
        if (frameStart == 0L) {
            return;
        }
        long duration = now - frameStart;
        Round current = frameRound;
        FrameWindow window = frameWindow;
        frameStart = 0L;
        frameRound = null;
        frameWindow = FrameWindow.NONE;
        if (current == null || window == FrameWindow.NONE) {
            return;
        }
        recordFrame(current, window, duration, frameStartInterval);
        if (window == FrameWindow.WAITING && !current.selectionSeen && current.waitingFrames >= WINDOW_LIMIT) {
            // The boundary closed the 600th waiting frame. The round is about to end, so the full waiting window
            // is the NO_SELECTION condition rather than an unfinished connection.
            current.waitingTruncated = true;
        } else if (window == FrameWindow.LOAD && current.loadReportPending) {
            finishOutcome(current, now);
        }
    }

    /** Clears both phase-completion flags before a boundary outcome; the active phase is then reported incomplete. */
    private static void clearPhaseCompletion(Round current) {
        if (current.selectionSeen) {
            current.waitingComplete = true;
            current.loadComplete = false;
            current.loadTruncated = false;
        } else {
            // waitingTruncated is kept: it is what makes a boundary after a full waiting window NO_SELECTION.
            current.waitingComplete = false;
            current.loadComplete = false;
            current.loadTruncated = false;
        }
    }

    private static void closeRound(Round current, long now) {
        lastClosedSnapshot = buildSnapshot(current, now);
        lastClosedProfile = buildStartupProfile(current);
        ysmu.LOG.info(
            "[YSMU-PERF] round stats round={} publishCalls={} published={} publishTotalMs={} publishMaxMs={} uploadCalls={} uploaded={} uploadTotalMs={} uploadMaxMs={} pendingMax={}",
            current.id,
            current.publishCalls,
            current.publishedTotal,
            current.publishNanosTotal / 1_000_000.0,
            current.publishNanosMax / 1_000_000.0,
            current.uploadCalls,
            current.uploadsTotal,
            current.uploadNanosTotal / 1_000_000.0,
            current.uploadNanosMax / 1_000_000.0,
            current.pendingModelsMax);
    }

    private static Snapshot buildSnapshot(Round current, long now) {
        return new Snapshot(
            current.id,
            current.outcome,
            current.target,
            current.syncCompleted,
            now - current.syncStartedAt,
            current.targetAt == 0L ? -1L : Math.max(0L, now - current.targetAt),
            windowSnapshot(current, FrameWindow.WAITING),
            windowSnapshot(current, FrameWindow.LOAD),
            windowSnapshot(current, FrameWindow.POST),
            current.publishCalls,
            current.publishedTotal,
            current.publishNanosTotal,
            current.publishNanosMax,
            current.uploadCalls,
            current.uploadsTotal,
            current.uploadNanosTotal,
            current.uploadNanosMax,
            current.pendingModelsMax,
            current.totalPeakHeap,
            current.totalGcCount,
            current.totalGcTime);
    }

    private static WindowSnapshot windowSnapshot(Round current, FrameWindow window) {
        return switch (window) {
            case WAITING -> new WindowSnapshot(
                current.waitingFrames,
                current.waitingTruncated,
                current.waitingComplete,
                percentile(current.waitingDurations, current.waitingFrames, 0.95D),
                percentile(current.waitingDurations, current.waitingFrames, 0.99D),
                maximum(current.waitingDurations, current.waitingFrames),
                percentile(current.waitingIntervals, current.waitingFrames, 0.95D),
                percentile(current.waitingIntervals, current.waitingFrames, 0.99D),
                maximum(current.waitingIntervals, current.waitingFrames),
                current.waitingPeakHeap,
                current.waitingGcCount,
                current.waitingGcTime);
            case LOAD -> new WindowSnapshot(
                current.loadFrames,
                current.loadTruncated,
                current.loadComplete,
                percentile(current.loadDurations, current.loadFrames, 0.95D),
                percentile(current.loadDurations, current.loadFrames, 0.99D),
                maximum(current.loadDurations, current.loadFrames),
                percentile(current.loadIntervals, current.loadFrames, 0.95D),
                percentile(current.loadIntervals, current.loadFrames, 0.99D),
                maximum(current.loadIntervals, current.loadFrames),
                current.loadPeakHeap,
                current.loadGcCount,
                current.loadGcTime);
            case POST -> new WindowSnapshot(
                current.postFrames,
                current.postTruncated,
                current.postComplete,
                percentile(current.postDurations, current.postFrames, 0.95D),
                percentile(current.postDurations, current.postFrames, 0.99D),
                maximum(current.postDurations, current.postFrames),
                percentile(current.postIntervals, current.postFrames, 0.95D),
                percentile(current.postIntervals, current.postFrames, 0.99D),
                maximum(current.postIntervals, current.postFrames),
                current.postPeakHeap,
                current.postGcCount,
                current.postGcTime);
            default -> new WindowSnapshot(0, false, false, -1L, -1L, -1L, -1L, -1L, -1L, 0L, 0L, 0L);
        };
    }

    private static long percentile(long[] values, int count, double percentile) {
        if (count <= 0) {
            return -1L;
        }
        long[] sorted = Arrays.copyOf(values, count);
        Arrays.sort(sorted);
        int index = (int) Math.ceil(sorted.length * percentile) - 1;
        if (index < 0) {
            index = 0;
        }
        if (index >= sorted.length) {
            index = sorted.length - 1;
        }
        return sorted[index];
    }

    private static long maximum(long[] values, int count) {
        long max = -1L;
        for (int i = 0; i < count; i++) {
            max = Math.max(max, values[i]);
        }
        return max;
    }

    private static void logWindow(String label, long roundId, WindowSnapshot window) {
        ysmu.LOG.info(
            "[YSMU-PERF] {} window round={} samples={} truncated={} complete={} p95Ms={} p99Ms={} maxMs={} startIntervalP95Ms={} startIntervalP99Ms={} startIntervalMaxMs={} peakHeapMb={} gcCount={} gcTimeMs={} gpuMb={}",
            label,
            roundId,
            window.framesSeen(),
            window.truncated(),
            window.complete(),
            nanosToMillis(window.p95Nanos()),
            nanosToMillis(window.p99Nanos()),
            nanosToMillis(window.maxNanos()),
            nanosToMillis(window.intervalP95Nanos()),
            nanosToMillis(window.intervalP99Nanos()),
            nanosToMillis(window.intervalMaxNanos()),
            window.peakHeapBytes() / (1024L * 1024L),
            window.gcCountDelta(),
            window.gcTimeDeltaMillis(),
            ModelTextureRegistry.residentGpuBytes() / (1024L * 1024L));
    }

    private static double nanosToMillis(long nanos) {
        return nanos < 0L ? -1.0D : nanos / 1_000_000.0D;
    }

    private static GcSnapshot systemGcSnapshot() {
        long count = 0L;
        long time = 0L;
        for (GarbageCollectorMXBean bean : GC_BEANS) {
            if (bean.getCollectionCount() > 0L) {
                count += bean.getCollectionCount();
            }
            if (bean.getCollectionTime() > 0L) {
                time += bean.getCollectionTime();
            }
        }
        Runtime runtime = Runtime.getRuntime();
        return new GcSnapshot(runtime.totalMemory() - runtime.freeMemory(), count, time);
    }

    private static long millisSinceStart() {
        return System.currentTimeMillis() - STARTED_MILLIS;
    }

    /** All mutable state of one sync round. Only touched while {@link #LOCK} is held. */
    private static final class Round {

        private final long id;
        private final long syncStartedAt;
        private final long[] waitingDurations = new long[WINDOW_LIMIT];
        private final long[] waitingIntervals = new long[WINDOW_LIMIT];
        private final long[] loadDurations = new long[WINDOW_LIMIT];
        private final long[] loadIntervals = new long[WINDOW_LIMIT];
        private final long[] postDurations = new long[WINDOW_LIMIT];
        private final long[] postIntervals = new long[WINDOW_LIMIT];

        private boolean syncCompleted;
        private Outcome outcome;
        private ResourceLocation target;
        private long targetAt;
        private boolean outcomeReported;

        private boolean selectionSeen;
        private int waitingFrames;
        private boolean waitingComplete;
        private boolean waitingTruncated;
        private boolean waitingWindowReported;
        private long waitingPeakHeap;
        private long waitingGcCount;
        private long waitingGcTime;

        private int loadFrames;
        private boolean loadComplete;
        private boolean loadTruncated;
        private boolean loadReportPending;
        private long loadGcBaselineCount;
        private long loadGcBaselineTime;
        private long loadPeakHeap;
        private long loadGcCount;
        private long loadGcTime;

        private int postFrames;
        private boolean postComplete;
        private boolean postTruncated;
        private boolean postReported;
        private long postGcBaselineCount;
        private long postGcBaselineTime;
        private long postPeakHeap;
        private long postGcCount;
        private long postGcTime;

        private long syncGcBaselineCount;
        private long syncGcBaselineTime;
        private long totalPeakHeap;
        private long totalGcCount;
        private long totalGcTime;

        private long selectionAt;
        @Nullable
        private ResourceLocation selectionModel;
        private long firstRequestAt;
        @Nullable
        private ResourceLocation firstRequestModel;
        private int geometryCount;
        private int textureCount;
        private int pendingGeometryCount;
        private int pendingTextureCount;
        private long targetRequestAt;
        private long buildStartedAt;
        private long buildFinishedAt;
        private long publishAt;
        private long uploadQueuedAt;
        private long uploadCompleteAt;
        private long drawAt;
        private int syncDownloaded;
        private int syncCacheHits;
        private long syncCompletedAt;

        private long publishCalls;
        private long publishedTotal;
        private long publishNanosTotal;
        private long publishNanosMax;
        private long uploadCalls;
        private long uploadsTotal;
        private long uploadNanosTotal;
        private long uploadNanosMax;
        private int pendingModelsMax;

        private Round(long id, long syncStartedAt, GcSnapshot gc) {
            this.id = id;
            this.syncStartedAt = syncStartedAt;
            this.syncGcBaselineCount = gc.collectionCount();
            this.syncGcBaselineTime = gc.collectionTimeMillis();
            this.waitingPeakHeap = gc.usedHeapBytes();
            this.totalPeakHeap = gc.usedHeapBytes();
        }
    }
}
