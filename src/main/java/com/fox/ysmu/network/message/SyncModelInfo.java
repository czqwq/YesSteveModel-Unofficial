package com.fox.ysmu.network.message;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;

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
                try {
                    handleEEP(message);
                } catch (Exception e) {
                    ysmu.LOG.warn("Failed to apply synced YSM model info for entity " + message.entityId, e);
                }
            }
            return null;
        }

        /**
         * N-03: both the entity lookup and {@link ExtendedModelInfo#loadNBTData} must happen on the client thread.
         * This used to run on the shared pool: a worker read {@code world.loadedEntityList} and rewrote four EEP
         * fields that the renderer reads on the client thread without synchronisation, so a frame could observe a
         * half-applied state (new model id, old texture). The wait is driven by the client tick, which also keeps
         * the shared pool free.
         */
        private void handleEEP(SyncModelInfo message) {
            scheduleApply(message);
        }

        private static void scheduleApply(SyncModelInfo message) {
            long generation = com.fox.ysmu.client.ClientModelManager.currentGeneration();
            Minecraft.getMinecraft()
                .func_152344_a(() -> {
                    Minecraft mc = Minecraft.getMinecraft();
                    if (generation != com.fox.ysmu.client.ClientModelManager.currentGeneration()
                        || mc.theWorld == null) {
                        return;
                    }
                    Entity entity = mc.theWorld.getEntityByID(message.entityId);
                    if (entity != null) {
                        applyToEntity(message, entity);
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
                            Minecraft client = Minecraft.getMinecraft();
                            if (client.theWorld != world
                                || generation != com.fox.ysmu.client.ClientModelManager.currentGeneration()) {
                                retry[0].cancel();
                                return;
                            }
                            Entity found = client.theWorld == null ? null
                                : client.theWorld.getEntityByID(message.entityId);
                            if (found == null && client.theWorld != null && System.currentTimeMillis() < deadline) {
                                return;
                            }
                            retry[0].cancel();
                            applyToEntity(message, found);
                        });
                });
        }

        private static void applyToEntity(SyncModelInfo message, Entity entity) {
            try {
                if (entity instanceof EntityPlayer player) {
                    if (player == Minecraft.getMinecraft().thePlayer && ClientSelectionOwner.isLocal()) {
                        return;
                    }
                    if (player == Minecraft.getMinecraft().thePlayer && !ClientSelectionOwner.get()
                        .acceptAuthority(message.intentId)) {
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
                    }
                }
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to apply synced YSM model info for entity " + message.entityId, e);
            }
        }
    }
}
