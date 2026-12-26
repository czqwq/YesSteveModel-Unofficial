package com.fox.ysmu.network.message;

import net.minecraft.entity.player.EntityPlayerMP;

import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

public class C2SCompleteFeedback17 implements IMessage {

    public static final int STATUS_SUCCESS = 0;
    public static final int STATUS_FAILED = 1;

    /**
     * N-11: the sync session this feedback belongs to. The server generates a fresh id for every
     * {@code startSync} and hands it to the client inside the S2C payload; the client echoes it here. Without it a
     * late FAILED feedback from a previous round could remove the state of the round that is currently running,
     * which left the new round with no packet 03 and no visible error.
     */
    private int sessionId;
    private int status;
    private int loaded;
    private int downloaded;
    private int cacheHits;
    private String message = "";

    public C2SCompleteFeedback17() {}

    public C2SCompleteFeedback17(int sessionId, int status, int loaded, int downloaded, int cacheHits, String message) {
        this.sessionId = sessionId;
        this.status = status;
        this.loaded = loaded;
        this.downloaded = downloaded;
        this.cacheHits = cacheHits;
        this.message = message == null ? "" : message;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        // N-10: a decode-time exception would be a disconnect; a truncated feedback is dropped (all-zero fields,
        // which the session-id check then rejects) instead.
        try {
            this.sessionId = buf.readInt();
            this.status = buf.readInt();
            this.loaded = buf.readInt();
            this.downloaded = buf.readInt();
            this.cacheHits = buf.readInt();
            this.message = ByteBufUtils.readUTF8String(buf);
        } catch (RuntimeException e) {
            ysmu.LOG.warn("Ignoring truncated YSM sync feedback: {}", e.toString());
            this.sessionId = 0;
            this.status = 0;
            this.loaded = 0;
            this.downloaded = 0;
            this.cacheHits = 0;
            this.message = "";
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.sessionId);
        buf.writeInt(this.status);
        buf.writeInt(this.loaded);
        buf.writeInt(this.downloaded);
        buf.writeInt(this.cacheHits);
        ByteBufUtils.writeUTF8String(buf, this.message == null ? "" : this.message);
    }

    public int getSessionId() {
        return sessionId;
    }

    public int getStatus() {
        return status;
    }

    public int getLoaded() {
        return loaded;
    }

    public int getDownloaded() {
        return downloaded;
    }

    public int getCacheHits() {
        return cacheHits;
    }

    public String getMessage() {
        return message;
    }

    public static class Handler implements IMessageHandler<C2SCompleteFeedback17, IMessage> {

        @Override
        public IMessage onMessage(C2SCompleteFeedback17 message, MessageContext ctx) {
            try {
                EntityPlayerMP sender = ctx.getServerHandler().playerEntity;
                if (ModelSession.active(sender)) {
                    OpenYsmModelSyncServer.complete(
                        message.sessionId,
                        sender.getUniqueID(),
                        message.status,
                        message.loaded,
                        message.downloaded,
                        message.cacheHits,
                        message.message);
                }
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to handle OpenYSM sync feedback", e);
            }
            return null;
        }
    }
}
