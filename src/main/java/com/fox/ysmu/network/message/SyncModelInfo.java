package com.fox.ysmu.network.message;

import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;

import javax.annotation.Nullable;

import com.fox.ysmu.client.ClientPerfTimeline;
import com.fox.ysmu.client.roaming.ClientRoamingSync;
import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

public class SyncModelInfo implements IMessage {

    /** N-03: a remote player can show up a little later, so retry for at most 60 ticks (~3 s). */
    private static final int MAX_APPLY_ATTEMPTS = 60;

    private int entityId;
    private NBTTagCompound modelInfoNBT;
    private long intentId;
    private boolean parsed;

    public SyncModelInfo() {}

    public SyncModelInfo(int entityId, ExtendedModelInfo modelInfo) {
        parsed = true;
        this.entityId = entityId;
        this.modelInfoNBT = new NBTTagCompound();
        if (modelInfo != null) {
            modelInfo.saveNBTData(this.modelInfoNBT);
            intentId = modelInfo.getSelectionIntent();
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
            }
        } catch (RuntimeException invalid) {
            ysmu.LOG.warn("Ignoring malformed YSM model-info packet", invalid);
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.entityId);
        ByteBufUtils.writeTag(buf, this.modelInfoNBT);
        buf.writeLong(intentId);
    }

    public static class Handler implements IMessageHandler<SyncModelInfo, IMessage> {

        @Override
        public IMessage onMessage(SyncModelInfo message, MessageContext ctx) {
            if (ctx.side == Side.CLIENT && message.parsed) {
                // Opt-in diagnostics: the receive timestamp is taken here on the network thread, and the client task
                // reports the queue and apply halves. 0 means tracing is off and no trace object is allocated.
                long receivedAt = perfTracing() ? System.nanoTime() : 0L;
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
            long generation = com.fox.ysmu.client.ClientModelManager.currentGeneration();
            Minecraft.getMinecraft()
                .func_152344_a(() -> {
                    ApplyTrace trace = receivedAt == 0L ? null
                        : new ApplyTrace(receivedAt, System.nanoTime());
                    Minecraft mc = Minecraft.getMinecraft();
                    if (generation != com.fox.ysmu.client.ClientModelManager.currentGeneration()
                        || mc.theWorld == null) {
                        if (trace != null) {
                            trace.outcome = generation != com.fox.ysmu.client.ClientModelManager.currentGeneration()
                                ? "stale-generation"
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
                    final net.minecraft.client.multiplayer.WorldClient world = mc.theWorld;
                    final long deadline = System.currentTimeMillis() + MAX_APPLY_ATTEMPTS * 50L;
                    com.fox.ysmu.util.TickScheduler.Handle[] retry = new com.fox.ysmu.util.TickScheduler.Handle[1];
                    retry[0] = com.fox.ysmu.util.TickScheduler.client()
                        .scheduleEvery(50L, () -> {
                            if (trace != null) {
                                trace.retries++;
                            }
                            Minecraft client = Minecraft.getMinecraft();
                            if (client.theWorld != world
                                || generation != com.fox.ysmu.client.ClientModelManager.currentGeneration()) {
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
                    if (player == Minecraft.getMinecraft().thePlayer && ClientSelectionOwner.isLocal()) {
                        if (trace != null) {
                            trace.outcome = "local-owner";
                        }
                        return;
                    }
                    if (player == Minecraft.getMinecraft().thePlayer && !ClientSelectionOwner.get()
                        .acceptAuthority(message.intentId)) {
                        if (trace != null) {
                            trace.outcome = "intent-rejected";
                        }
                        return;
                    }
                    ExtendedModelInfo eep = ExtendedModelInfo.get(player);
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
                        eep.loadNBTData(message.modelInfoNBT);
                        eep.setSelectionIntent(message.intentId);
                        ResourceLocation updatedModelId = eep.getModelId();
                        boolean modelChanged = previousModelId == null ? updatedModelId != null
                            : !previousModelId.equals(updatedModelId);
                        if (modelChanged) {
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
    }
}
