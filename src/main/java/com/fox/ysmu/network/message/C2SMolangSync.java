package com.fox.ysmu.network.message;

import net.minecraft.entity.player.EntityPlayerMP;

import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/** PlayerStateHandler.java:120-147. Only the committed selection can forward a sync event. */
public class C2SMolangSync implements IMessage {

    /**
     * The most values one call may synchronise. Upstream caps the same message by bytes
     * ({@code ProtocolLimits.MAX_MOLANG_SYNC_BYTES}); this is the local guard, so a script cannot make one packet
     * arbitrarily large.
     */
    public static final int MAX_VALUES = 16;

    private double[] values = new double[0];
    private long intentId;
    private boolean parsed;

    public C2SMolangSync() {}

    public C2SMolangSync(double[] values) {
        this.values = values.clone();
        this.intentId = ClientSelectionOwner.get()
            .intentId();
        parsed = true;
    }

    public double[] getValues() {
        return values;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        parsed = false;
        intentId = 0L;
        values = new double[0];
        // N-10: a decode-time exception is turned into a disconnect by FMLProxyPacket.processPacket, so a truncated
        // call becomes an empty one (the handler then echoes nothing meaningful) instead.
        try {
            long intent = buf.readLong();
            int count = buf.readInt();
            if (intent <= 0 || count < 0 || count > MAX_VALUES || buf.readableBytes() != count * 8) {
                return;
            }
            double[] decoded = new double[count];
            for (int i = 0; i < count; i++) {
                decoded[i] = (float) buf.readDouble();
                if (!Double.isFinite(decoded[i])) {
                    return;
                }
            }
            intentId = intent;
            values = decoded;
            this.parsed = true;
        } catch (RuntimeException e) {
            ysmu.LOG.warn("Ignoring truncated YSM molang-sync call: {}", e.toString());
        } finally {
            if (buf.readableBytes() > 0) {
                buf.skipBytes(buf.readableBytes());
            }
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeLong(intentId);
        int count = Math.min(values.length, MAX_VALUES);
        buf.writeInt(count);
        for (int i = 0; i < count; i++) {
            buf.writeDouble(values[i]);
        }
    }

    public static class Handler implements IMessageHandler<C2SMolangSync, IMessage> {

        @Override
        public IMessage onMessage(C2SMolangSync message, MessageContext ctx) {
            // N-10: guard the handler body; an exception here would be turned into a disconnect by FML.
            try {
                EntityPlayerMP sender = ctx.getServerHandler().playerEntity;
                if (sender == null || !message.parsed || message.getValues() == null) {
                    return null;
                }
                // The echo walks the entity's world player list, which is a plain ArrayList in 1.7.10 and is only
                // stable on the server thread (the listener also sends packets, which is normal from there), so the
                // whole broadcast is deferred like the other world-touching handlers.
                double[] values = message.getValues()
                    .clone();
                long intent = message.intentId;
                DeferredWork.server(() -> {
                    if (!ModelSession.active(sender) || !ServerModelManager.isCurrentConnection(sender)) return;
                    ExtendedModelInfo selection = ExtendedModelInfo.get(sender);
                    if (selection != null && selection.getSelectionIntent() == intent) {
                        echo(sender, values);
                    }
                });
            } catch (Exception e) {
                ysmu.LOG.warn("Ignoring malformed YSM molang-sync packet", e);
            }
            return null;
        }

        /** Server thread: echo the call to every player in the sender's world. */
        private static void echo(EntityPlayerMP sender, double[] values) {
            try {
                if (sender.isDead || sender.worldObj == null) {
                    return;
                }
                // ServerModelService.java:342-346 includes the subject. Only remote owners replay the packet.
                ExtendedModelInfo selection = ExtendedModelInfo.get(sender);
                if (selection == null) {
                    return;
                }
                S2CMolangSync echo = new S2CMolangSync(
                    sender.getEntityId(),
                    selection.getSelectionIntent(),
                    selection.getModelId(),
                    values);
                NetworkHandler.sendTrackedState(echo, sender, true);
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to echo a YSM molang-sync call", e);
            }
        }
    }
}
