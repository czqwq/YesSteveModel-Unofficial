package com.fox.ysmu.network.message;

import net.minecraft.entity.player.EntityPlayerMP;

import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/** Requests one OpenYSM cache file after the client first needs that model. */
public final class C2SOpenYsmCacheRequest implements IMessage {

    private static final int MAX_MODEL_ID_LENGTH = 256;
    // ClientAssetTransfer.java:587-598. Whole-cache transfers use their own 1.7 id space,
    // independent of MXC pages. A short cancel frame leaves the original request layout intact.
    private static final int CANCEL = 2;

    private long transferId;
    private long hash1;
    private long hash2;
    private String modelId;
    private boolean valid;
    private boolean cancel;

    public C2SOpenYsmCacheRequest() {}

    public static C2SOpenYsmCacheRequest cancel(long transferId) {
        if (transferId == 0L) throw new IllegalArgumentException("Invalid cache transfer id");
        var request = new C2SOpenYsmCacheRequest();
        request.transferId = transferId;
        request.cancel = true;
        request.valid = true;
        return request;
    }

    public C2SOpenYsmCacheRequest(long transferId, String modelId, long hash1, long hash2) {
        this.transferId = transferId;
        this.modelId = modelId;
        this.hash1 = hash1;
        this.hash2 = hash2;
        this.valid = transferId != 0L && modelId != null
            && !modelId.isEmpty()
            && modelId.length() <= MAX_MODEL_ID_LENGTH;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        valid = false;
        cancel = false;
        try {
            if (buf.readableBytes() == 1 + Long.BYTES) {
                if (buf.readUnsignedByte() != CANCEL) return;
                transferId = buf.readLong();
                cancel = true;
                valid = transferId != 0L;
                return;
            }
            if (buf.readableBytes() < 3 * Long.BYTES + 2) return;
            transferId = buf.readLong();
            hash1 = buf.readLong();
            hash2 = buf.readLong();
            modelId = ByteBufUtils.readUTF8String(buf);
            valid = transferId != 0L && modelId != null
                && !modelId.isEmpty()
                && modelId.length() <= MAX_MODEL_ID_LENGTH
                && !buf.isReadable();
        } catch (RuntimeException malformed) {
            valid = false;
            ysmu.LOG.warn("Ignoring malformed on-demand OpenYSM cache request: {}", malformed.toString());
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        if (valid && cancel) {
            buf.writeByte(CANCEL)
                .writeLong(transferId);
            return;
        }
        if (transferId == 0L || modelId == null || modelId.isEmpty() || modelId.length() > MAX_MODEL_ID_LENGTH) {
            throw new IllegalArgumentException("Invalid on-demand OpenYSM cache request");
        }
        buf.writeLong(transferId);
        buf.writeLong(hash1);
        buf.writeLong(hash2);
        ByteBufUtils.writeUTF8String(buf, modelId);
    }

    public static final class Handler implements IMessageHandler<C2SOpenYsmCacheRequest, IMessage> {

        @Override
        public IMessage onMessage(C2SOpenYsmCacheRequest message, MessageContext ctx) {
            if (!message.valid || ctx.getServerHandler() == null) return null;
            try {
                if (message.cancel) {
                    OpenYsmModelSyncServer.cancelOnDemand(ctx.getServerHandler(), message.transferId);
                    return null;
                }
                EntityPlayerMP player = ctx.getServerHandler().playerEntity;
                OpenYsmModelSyncServer.requestOnDemand(
                    ctx.getServerHandler(),
                    player,
                    message.transferId,
                    message.modelId,
                    message.hash1,
                    message.hash2);
            } catch (Exception failure) {
                ysmu.LOG.warn("Failed to handle on-demand OpenYSM cache request", failure);
            }
            return null;
        }
    }
}
