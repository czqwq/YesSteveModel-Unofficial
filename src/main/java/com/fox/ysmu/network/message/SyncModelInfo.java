package com.fox.ysmu.network.message;

import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientPerfTimeline;
import com.fox.ysmu.client.gui.overlay.DebugAnimationScreen;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.client.roaming.ClientRoamingSync;
import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.PlayerBinding;
import com.fox.ysmu.network.PlayerStateTrace;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.TickScheduler;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;

public class SyncModelInfo implements IMessage {

    /** N-03: a remote player can show up a little later, so retry for at most 60 ticks (~3 s). */
    private static final int MAX_APPLY_ATTEMPTS = 60;

    /**
     * Opt-in selection-boundary diagnostics. Off by default. The same three switches as
     * {@link ClientPerfTimeline#perfTraceEnabled()} are duplicated here because the enqueue half runs on a dedicated
     * server, which must not load the client-side timeline class. Nothing in the packet layout changes.
     */
    private static final String PERF_TRACE_PROPERTY = "ysmu.perf.registration";
    private static final boolean PERF_TRACE_ENV_ENABLED = "1".equals(System.getenv("YSMU_PERF_REGISTRATION"));
    private static final boolean PERF_TRACE_PROPERTY_ENABLED = Boolean
        .parseBoolean(System.getProperty(PERF_TRACE_PROPERTY, "false"));
    /** Deterministic seam for the offline check; {@code null} restores the env/property/config switch. */
    private static volatile Boolean perfTraceOverride;
    private static final long STARTED_MILLIS = ManagementFactory.getRuntimeMXBean()
        .getStartTime();
    /** Bound for the integrated-server send table; a few dozen tracked players is the realistic size. */
    private static final int SEND_TRACE_LIMIT = 128;
    /**
     * P3-01: connection generation for the send table. Records are stamped with the generation they were enqueued
     * under and only pair while that generation is still current; a connection/sync boundary increments it and drops
     * the table, so a packet from the previous connection can never be attributed as {@code same-jvm} to a packet
     * whose entity id and intent happen to match. Ambiguity (a record from another generation) reads as
     * {@code unavailable}, which is what a dedicated server already reports.
     */
    private static final AtomicLong SEND_TRACE_EPOCH = new AtomicLong();
    /** Enqueue records keyed by the entity the packet names; written on the server, read by a same-JVM client. */
    private static final Map<Integer, SendTrace> SEND_TRACES = new ConcurrentHashMap<>();

    private int entityId;
    private NBTTagCompound modelInfoNBT;
    private long intentId;
    private boolean parsed;
    /** Diagnostics only: the model id carried by this packet, extracted only while the boundary trace is on. */
    @Nullable
    private String traceModelId;

    public SyncModelInfo() {}

    /**
     * ServerModelService.java:284-305,327-338. Only the player's own assignment carries the original
     * binding and observation watermark. Do not copy the catalog address into a tracking packet.
     */
    public static SyncModelInfo forOwner(EntityPlayerMP player, ExtendedModelInfo info) {
        var message = new SyncModelInfo(player.getEntityId(), info);
        if (info != null && info.hasSelection()) {
            // A positive owner receipt also travels on this 1.7 channel. A late echo for the
            // preceding instance cannot acknowledge a producer after an S07PacketRespawn.
            message.modelInfoNBT.setLong("owner_instance", PlayerBinding.current(player.playerNetServerHandler));
            if (info.getSelectionIntent() != 0L) return message;
            message.modelInfoNBT.setLong("observed_intent", ModelSession.observedSelectionIntentId(player));
            if (info.getSelection() != null) message.modelInfoNBT.setString(
                "owner_selection",
                info.getSelection()
                    .toString());
        }
        return message;
    }

    // PlayerStateHandler.java:246-252 and ClientPlayerStateOwner.java:221-231. A flag-only update must
    // never commit, reject or retire a pending selection. The full tracking snapshot also contains this bit.
    public static SyncModelInfo flags(int entityId, boolean disabled) {
        SyncModelInfo message = new SyncModelInfo(entityId, null);
        message.modelInfoNBT.setBoolean("disabled", disabled);
        return message;
    }

    boolean flagsOnly() {
        return modelInfoNBT != null && modelInfoNBT.hasKey("disabled", 1);
    }

    boolean applyPresentationFlag(ExtendedModelInfo info) {
        if (flagsOnly()) {
            info.setDisabled(modelInfoNBT.getBoolean("disabled"));
            return true;
        }
        if (modelInfoNBT.hasKey(ExtendedModelInfo.EXT_PROP_NAME, 10)) {
            var properties = modelInfoNBT.getCompoundTag(ExtendedModelInfo.EXT_PROP_NAME);
            info.setDisabled(properties.getBoolean("disabled"));
        }
        return false;
    }

    public SyncModelInfo(int entityId, ExtendedModelInfo modelInfo) {
        parsed = true;
        this.entityId = entityId;
        this.modelInfoNBT = new NBTTagCompound();
        if (modelInfo != null) {
            modelInfo.saveSyncData(this.modelInfoNBT);
            intentId = modelInfo.getSelectionIntent();
            if (perfTraceEnabled()) {
                ResourceLocation modelId = modelInfo.getModelId();
                traceModelId = modelId == null ? null : modelId.toString();
            }
        }
    }

    /** Whether the opt-in selection boundary trace is on; mirrors {@link ClientPerfTimeline#perfTraceEnabled()}. */
    public static boolean perfTraceEnabled() {
        Boolean override = perfTraceOverride;
        if (override != null) {
            return override;
        }
        return Config.DEBUG_MODEL_LOAD || PERF_TRACE_ENV_ENABLED || PERF_TRACE_PROPERTY_ENABLED;
    }

    /** Diagnostic seam for the offline check: force the trace switch; {@code null} restores it. */
    public static void installPerfTraceForTest(@Nullable Boolean enabled) {
        perfTraceOverride = enabled;
    }

    /** Diagnostics only: the model id this packet carried, or {@code null} while tracing is off. */
    @Nullable
    public String traceModelIdForTest() {
        return traceModelId;
    }

    /**
     * The model id lives in the EEP sub-tag, exactly where {@link ExtendedModelInfo#saveNBTData(NBTTagCompound)} put
     * it and where {@link ExtendedModelInfo#loadNBTData(NBTTagCompound)} reads it back. Reading the root tag (the old
     * shape) always found an empty string and made the selection boundary report {@code tick-other-model}.
     */
    @Nullable
    private static String readTraceModelId(NBTTagCompound tag) {
        return tag.getCompoundTag(ExtendedModelInfo.EXT_PROP_NAME)
            .getString("model_id");
    }

    /**
     * The enqueue record of the last packet sent for this entity in the current connection, or {@code null} when the
     * sender is a different JVM (a dedicated server) or the record belongs to a previous connection. Only the
     * intent-exact record of the current {@link #SEND_TRACE_EPOCH} is accepted so a stale send cannot be paired with
     * a newer receive.
     */
    @Nullable
    static SendTrace takeSendTrace(int entityId, long intentId) {
        SendTrace trace = SEND_TRACES.get(entityId);
        return trace == null || trace.intentId != intentId || trace.epoch != SEND_TRACE_EPOCH.get() ? null : trace;
    }

    /**
     * Connection boundary: forget every enqueue receipt and start a new generation. Called from the sync round
     * teardown and from the client disconnect cleanup; both are points where the next {@code toBytes} belongs to a
     * new connection. Safe to call more than once.
     */
    public static void resetSendTracesForConnection() {
        SEND_TRACE_EPOCH.incrementAndGet();
        SEND_TRACES.clear();
    }

    /** Diagnostics only: enqueue time of a send record usable by this connection, or {@code -1}. */
    public static long sendTraceEnqueuedAtForTest(int entityId, long intentId) {
        SendTrace trace = takeSendTrace(entityId, intentId);
        return trace == null ? -1L : trace.enqueuedAtNanos;
    }

    /** Diagnostics only: one server-side enqueue observation. */
    static final class SendTrace {

        private final long intentId;
        private final long enqueuedAtNanos;
        private final long epoch;

        private SendTrace(long intentId, long enqueuedAtNanos, long epoch) {
            this.intentId = intentId;
            this.enqueuedAtNanos = enqueuedAtNanos;
            this.epoch = epoch;
        }
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        parsed = false;
        try {
            int id = buf.readInt();
            NBTTagCompound tag = ByteBufUtils.readTag(buf);
            long intent = buf.readLong();
            if (id >= 0 && tag != null && intent >= 0L && !buf.isReadable()) {
                entityId = id;
                modelInfoNBT = tag;
                intentId = intent;
                parsed = true;
                if (perfTraceEnabled()) {
                    traceModelId = readTraceModelId(modelInfoNBT);
                }
            }
        } catch (RuntimeException invalid) {
            ysmu.LOG.warn("Ignoring malformed YSM model-info packet", invalid);
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        if (!flagsOnly() && perfTraceEnabled()) {
            noteSelectionEnqueued();
        }
        buf.writeInt(this.entityId);
        ByteBufUtils.writeTag(buf, this.modelInfoNBT);
        buf.writeLong(intentId);
    }

    /**
     * Diagnostics only: the last in-scope point before the channel writes the selection packet. FML encodes the
     * message on the connection's event loop, so this timestamp is the enqueue/encode boundary rather than the
     * earlier {@code new SyncModelInfo(...)} call site (which lives outside this class). The record is what an
     * integrated server's client reads to compute send-to-receive; a dedicated client's table is empty.
     */
    private void noteSelectionEnqueued() {
        try {
            long now = System.nanoTime();
            long wall = System.currentTimeMillis();
            long sinceSyncRequest = ServerModelManager.perfSyncRequestedAt(entityId);
            if (SEND_TRACES.size() >= SEND_TRACE_LIMIT) {
                resetSendTracesForConnection();
            }
            SEND_TRACES.put(entityId, new SendTrace(intentId, now, SEND_TRACE_EPOCH.get()));
            String sinceRequest = sinceSyncRequest < 0L ? "-1"
                : String.format(Locale.ROOT, "%.3f", (now - sinceSyncRequest) / 1_000_000.0D);
            ysmu.LOG.info(
                "[YSMU-PERF] selection packet enqueue entity={} intent={} model={} epochMs={} uptimeMs={} sinceSyncRequestMs={}",
                entityId,
                intentId,
                traceModelId == null || traceModelId.isEmpty() ? "none" : traceModelId,
                wall,
                wall - STARTED_MILLIS,
                sinceRequest);
        } catch (Throwable ignored) {
            // Diagnostics must never change whether the packet is sent.
        }
    }

    public static class Handler implements IMessageHandler<SyncModelInfo, IMessage> {

        @Override
        public IMessage onMessage(SyncModelInfo message, MessageContext ctx) {
            if (ctx.side == Side.CLIENT && message.parsed) {
                if (!ServerSwitchState.acceptsCatalog(
                    ctx.getClientHandler()
                        .getNetworkManager()))
                    return null;
                // Opt-in diagnostics: the receive timestamp is taken here on the network thread, and the client task
                // reports the queue and apply halves. 0 means tracing is off and no trace object is allocated.
                long receivedAt = 0L;
                if (!message.flagsOnly() && perfTracing()) {
                    receivedAt = System.nanoTime();
                    noteSelectionReceived(message, receivedAt);
                }
                try {
                    handleEEP(message, receivedAt);
                } catch (Exception e) {
                    ysmu.LOG.warn("Failed to apply synced YSM model info for entity " + message.entityId, e);
                }
            }
            return null;
        }

        private static boolean perfTracing() {
            return ClientPerfTimeline.perfTraceEnabled();
        }

        /**
         * Diagnostics only: hands the netty-side receipt to the client timeline, together with the server enqueue
         * record when the sender ran in this JVM. On a dedicated server that record is absent and the timeline logs
         * only this side's own timestamps.
         */
        private static void noteSelectionReceived(SyncModelInfo message, long receivedAt) {
            try {
                long receivedWallMillis = System.currentTimeMillis();
                SendTrace send = takeSendTrace(message.entityId, message.intentId);
                ClientPerfTimeline.noteSelectionPacketReceived(
                    message.entityId,
                    message.intentId,
                    message.traceModelId,
                    receivedAt,
                    receivedWallMillis,
                    send == null ? -1L : send.enqueuedAtNanos);
            } catch (Throwable ignored) {
                // Diagnostics must never change whether the packet is applied.
            }
        }

        /**
         * N-03: both the entity lookup and {@link ExtendedModelInfo#loadNBTData} must happen on the client thread.
         * This used to run on the shared pool: a worker read {@code world.loadedEntityList} and rewrote four EEP
         * fields that the renderer reads on the client thread without synchronisation, so a frame could observe a
         * half-applied state (new model id, old texture). The wait is driven by the client tick, which also keeps
         * the shared pool free.
         */
        private void handleEEP(SyncModelInfo message, long receivedAt) {
            scheduleApply(message, receivedAt);
        }

        private static void scheduleApply(SyncModelInfo message, long receivedAt) {
            long generation = ClientModelManager.currentGeneration();
            Minecraft.getMinecraft()
                .func_152344_a(() -> {
                    ApplyTrace trace = receivedAt == 0L ? null : new ApplyTrace(receivedAt, System.nanoTime());
                    Minecraft mc = Minecraft.getMinecraft();
                    if (generation != ClientModelManager.currentGeneration() || mc.theWorld == null) {
                        if (trace != null) {
                            trace.outcome = generation != ClientModelManager.currentGeneration() ? "stale-generation"
                                : "world-missing";
                            logApply(message, trace);
                        }
                        return;
                    }
                    Entity entity = mc.theWorld.getEntityByID(message.entityId);
                    if (entity != null) {
                        applyAndLog(message, entity, trace, trace == null ? 0L : trace.taskStartAt);
                        return;
                    }
                    // Reference SyncModelInfo.java:65-79 waits through TickScheduler. In 1.7.10,
                    // Minecraft.java:2993-2997 calls client-thread callbacks inline, so recursion burns all attempts
                    // now.
                    final WorldClient world = mc.theWorld;
                    final long deadline = System.currentTimeMillis() + MAX_APPLY_ATTEMPTS * 50L;
                    TickScheduler.Handle[] retry = new TickScheduler.Handle[1];
                    retry[0] = TickScheduler.client()
                        .scheduleEvery(50L, () -> {
                            if (trace != null) {
                                trace.retries++;
                            }
                            Minecraft client = Minecraft.getMinecraft();
                            if (client.theWorld != world || generation != ClientModelManager.currentGeneration()) {
                                retry[0].cancel();
                                if (trace != null) {
                                    trace.outcome = "retry-abandoned";
                                    logApply(message, trace);
                                }
                                return;
                            }
                            Entity found = client.theWorld == null ? null
                                : client.theWorld.getEntityByID(message.entityId);
                            if (found == null && client.theWorld != null && System.currentTimeMillis() < deadline) {
                                return;
                            }
                            retry[0].cancel();
                            applyAndLog(message, found, trace, trace == null ? 0L : System.nanoTime());
                        });
                });
        }

        /**
         * Applies one packet and, when tracing, emits the single line for this message: the netty-to-client-task
         * delay, the entity wait (including retry count), the EEP apply cost and the total. 1.7.10 has no pool hop
         * between the network thread and the client task queue, so that is the whole transport delay.
         */
        private static void applyAndLog(SyncModelInfo message, Entity entity, ApplyTrace trace, long entityFoundAt) {
            long applyStart = trace == null ? 0L : System.nanoTime();
            applyToEntity(message, entity, trace);
            if (trace != null) {
                trace.entityFoundAt = entityFoundAt;
                trace.applyNanos = System.nanoTime() - applyStart;
                logApply(message, trace);
            }
        }

        private static void logApply(SyncModelInfo message, ApplyTrace trace) {
            if (trace == null || trace.logged) {
                return;
            }
            trace.logged = true;
            try {
                long now = System.nanoTime();
                long entityWait = trace.entityFoundAt == 0L ? -1L : trace.entityFoundAt - trace.taskStartAt;
                ysmu.LOG.info(
                    "[YSMU-PERF] model info apply entity={} intent={} model={} outcome={} nettyToTaskMs={} entityWaitMs={} retries={} applyMs={} totalMs={}",
                    message.entityId,
                    message.intentId,
                    trace.modelId == null ? "none" : trace.modelId,
                    trace.outcome,
                    millis(trace.taskStartAt - trace.receivedAt),
                    millis(entityWait),
                    trace.retries,
                    millis(trace.applyNanos),
                    millis(now - trace.receivedAt));
                ClientPerfTimeline.noteSelectionApplyOutcome(message.entityId, message.intentId, trace.outcome);
            } catch (Throwable ignored) {
                // Diagnostics must never change whether the packet is applied.
            }
        }

        private static String millis(long nanos) {
            return nanos < 0L ? "-1" : String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0D);
        }

        /** Tracing off means {@code null}, so the normal path allocates nothing. */
        private static final class ApplyTrace {

            private final long receivedAt;
            private final long taskStartAt;
            private long entityFoundAt;
            private long applyNanos = -1L;
            private int retries;
            private String outcome = "pending";
            @Nullable
            private ResourceLocation modelId;
            private boolean logged;

            private ApplyTrace(long receivedAt, long taskStartAt) {
                this.receivedAt = receivedAt;
                this.taskStartAt = taskStartAt;
            }
        }

        private static void applyToEntity(SyncModelInfo message, Entity entity, @Nullable ApplyTrace trace) {
            try {
                if (entity == null) {
                    if (trace != null) {
                        trace.outcome = "entity-missing";
                    }
                    return;
                }
                if (entity instanceof EntityPlayer player) {
                    ExtendedModelInfo eep = ExtendedModelInfo.get(player);
                    boolean local = player == Minecraft.getMinecraft().thePlayer;
                    if (message.modelInfoNBT.hasKey("owner_instance")
                        && (!local || message.modelInfoNBT.getLong("owner_instance") != PlayerBinding.current(
                            Minecraft.getMinecraft()
                                .getNetHandler())))
                        return;
                    if (eep != null && message.applyPresentationFlag(eep)) return;
                    if (local) {
                        if (ClientSelectionOwner.isLocal()) {
                            if (trace != null) {
                                trace.outcome = "local-owner";
                            }
                            return;
                        }
                        NBTTagCompound incomingInfo = message.modelInfoNBT
                            .getCompoundTag(ExtendedModelInfo.EXT_PROP_NAME);
                        ResourceLocation incomingModel = readLocation(incomingInfo, "model_id");
                        ResourceLocation incomingTexture = readLocation(incomingInfo, "select_texture");
                        boolean accepted = message.intentId == 0L
                            ? message.modelInfoNBT.hasKey("observed_intent", 4) && ClientSelectionOwner.get()
                                .acceptDirective(
                                    incomingModel,
                                    incomingTexture,
                                    message.modelInfoNBT.getString("owner_selection"),
                                    message.modelInfoNBT.getLong("owner_instance"),
                                    message.modelInfoNBT.getLong("observed_intent"))
                            : ClientSelectionOwner.get()
                                .acceptAuthority(message.intentId, incomingModel, incomingTexture);
                        if (!accepted) {
                            if (trace != null) {
                                trace.outcome = "intent-rejected";
                            }
                            return;
                        }
                        // An ordinary assignment takes effect only after its identity and initial settings
                        // have been prepared. Forced intrinsic default takes effect immediately.
                        if (message.intentId == 0L
                            && !"default".equals(message.modelInfoNBT.getString("owner_selection"))) return;
                    }
                    if (eep != null) {
                        // RB-4b: a model change on the server reaches an observer twice and out of order - the roaming
                        // FULL for the new model key is pushed first, while this EEP still names the old model, so
                        // S2CRoamingState.Handler's "packet key == current model" gate drops it and nothing re-seeds
                        // the
                        // engine. Re-install the retained snapshot from ClientRoamingStore here, after the EEP really
                        // changed its model id. Upstream does the same at installation time
                        // (capability/ClientRoamingSession.java:32-62); the stale values would otherwise survive up to
                        // the observed player's 30 s periodic FULL.
                        ResourceLocation previousModelId = eep.getModelId();
                        var previousSelection = eep.getSelection();
                        long previousIntent = eep.getSelectionIntent();
                        eep.loadNBTData(message.modelInfoNBT);
                        eep.setSelectionIntent(message.intentId);
                        ResourceLocation updatedModelId = eep.getModelId();
                        if (!local) {
                            var identity = eep.getSelection();
                            boolean same = identity != null ? identity.equals(previousSelection)
                                : previousSelection == null && updatedModelId != null
                                    && updatedModelId.equals(previousModelId);
                            PlayerStateTrace.remote(
                                DebugAnimationScreen.syncTrace(player),
                                message.entityId,
                                identity == null ? updatedModelId : identity,
                                message.intentId,
                                eep.getSelectTexture(),
                                !same || previousIntent != message.intentId,
                                message.intentId == 0L && identity == PublishedModelId.INTRINSIC_DEFAULT);
                        }
                        boolean modelChanged = previousModelId == null ? updatedModelId != null
                            : !previousModelId.equals(updatedModelId);
                        if (modelChanged
                            || previousIntent != message.intentId && player != Minecraft.getMinecraft().thePlayer) {
                            if (updatedModelId != null)
                                MolangPhysicsRuntime.retireScope(player, ModelIdUtil.getMainId(updatedModelId));
                            ClientRoamingSync.reseedFromStore(player);
                        }
                        if (trace != null) {
                            trace.modelId = updatedModelId;
                            trace.outcome = modelChanged ? "applied-model-changed" : "applied";
                        }
                    } else if (trace != null) {
                        trace.outcome = "no-eep";
                    }
                } else if (trace != null) {
                    trace.outcome = "not-player";
                }
            } catch (Exception e) {
                if (trace != null) {
                    trace.outcome = "apply-failed";
                }
                ysmu.LOG.warn("Failed to apply synced YSM model info for entity " + message.entityId, e);
            }
        }

        @Nullable
        private static ResourceLocation readLocation(NBTTagCompound tag, String key) {
            if (!tag.hasKey(key)) return null;
            String value = tag.getString(key);
            if (value.isEmpty()) return null;
            try {
                return new ResourceLocation(value);
            } catch (RuntimeException invalid) {
                return null;
            }
        }
    }
}
