package com.fox.ysmu.network.message;

import net.minecraft.network.NetworkManager;

import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/** One bounded fragment of an OpenYSM cache file requested on demand. */
public final class S2COpenYsmCacheFragment implements IMessage {

    public static final int STATUS_DATA = 0;
    public static final int STATUS_FAILED = 1;
    public static final int MAX_FRAGMENT_BYTES = 1024 * 1024;
    private static final int MAX_MODEL_ID_LENGTH = 256;

    private long transferId;
    private long hash1;
    private long hash2;
    private String modelId;
    private int status;
    private int totalLength;
    private int offset;
    private byte[] data = new byte[0];
    private boolean valid;

    public S2COpenYsmCacheFragment() {}

    public S2COpenYsmCacheFragment(long transferId, String modelId, long hash1, long hash2, int status, int totalLength,
        int offset, byte[] data) {
        this.transferId = transferId;
        this.modelId = modelId;
        this.hash1 = hash1;
        this.hash2 = hash2;
        this.status = status;
        this.totalLength = totalLength;
        this.offset = offset;
        this.data = data == null ? new byte[0] : data;
        this.valid = isValid();
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        try {
            if (buf.readableBytes() < 34) return;
            transferId = buf.readLong();
            hash1 = buf.readLong();
            hash2 = buf.readLong();
            status = buf.readUnsignedByte();
            totalLength = buf.readInt();
            offset = buf.readInt();
            modelId = ByteBufUtils.readUTF8String(buf);
            if (buf.readableBytes() < 4) return;
            int length = buf.readInt();
            if (length < 0 || length > MAX_FRAGMENT_BYTES || length > buf.readableBytes()) return;
            data = new byte[length];
            buf.readBytes(data);
            valid = !buf.isReadable() && isValid();
        } catch (RuntimeException malformed) {
            valid = false;
            data = new byte[0];
            ysmu.LOG.warn("Ignoring malformed on-demand OpenYSM cache fragment: {}", malformed.toString());
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        if (!isValid()) throw new IllegalArgumentException("Invalid on-demand OpenYSM cache fragment");
        buf.writeLong(transferId);
        buf.writeLong(hash1);
        buf.writeLong(hash2);
        buf.writeByte(status);
        buf.writeInt(totalLength);
        buf.writeInt(offset);
        ByteBufUtils.writeUTF8String(buf, modelId);
        buf.writeInt(data.length);
        buf.writeBytes(data);
    }

    private boolean isValid() {
        if (transferId == 0L || modelId == null
            || modelId.isEmpty()
            || modelId.length() > MAX_MODEL_ID_LENGTH
            || data == null
            || data.length > MAX_FRAGMENT_BYTES) return false;
        if (status == STATUS_FAILED) return totalLength == 0 && offset == 0 && data.length == 0;
        return status == STATUS_DATA && totalLength > 0
            && offset >= 0
            && data.length > 0
            && offset <= totalLength - data.length;
    }

    public long transferId() {
        return transferId;
    }

    public long hash1() {
        return hash1;
    }

    public long hash2() {
        return hash2;
    }

    public String modelId() {
        return modelId;
    }

    public int status() {
        return status;
    }

    public int totalLength() {
        return totalLength;
    }

    public int offset() {
        return offset;
    }

    public byte[] data() {
        return data;
    }

    public boolean valid() {
        return valid;
    }

    public static final class Handler implements IMessageHandler<S2COpenYsmCacheFragment, IMessage> {

        @Override
        public IMessage onMessage(S2COpenYsmCacheFragment message, MessageContext ctx) {
            if (ctx.side == Side.CLIENT && message.valid) {
                try {
                    NetworkManager connection = ctx.getClientHandler()
                        .getNetworkManager();
                    OpenYsmModelSyncClient.handleOnDemandFragment(connection, message);
                } catch (Exception failure) {
                    ysmu.LOG.warn("Failed to handle on-demand OpenYSM cache fragment", failure);
                }
            }
            return null;
        }
    }
}
