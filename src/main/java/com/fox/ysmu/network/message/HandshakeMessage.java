package com.fox.ysmu.network.message;

import net.minecraft.entity.player.EntityPlayerMP;

import com.fox.ysmu.Config;
import com.fox.ysmu.event.CommonEventHandler;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.upload.ServerModelUploadManager;
import com.fox.ysmu.network.ModelGrantSync;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * Client to server: the client's network protocol version.
 * <p>
 * 1.7.10's {@code SimpleNetworkWrapper} performs no version negotiation, so a client and server running
 * different YSMU builds would connect happily and then decode packets using the wrong layout. This message is
 * sent once per join; a mismatch disconnects the client with a readable reason instead of misbehaving later.
 */
public class HandshakeMessage implements IMessage {

    private int protocol;
    private boolean localSession;

    public HandshakeMessage() {}

    public HandshakeMessage(int protocol) {
        this(protocol, false);
    }

    public HandshakeMessage(int protocol, boolean localSession) {
        this.protocol = protocol;
        this.localSession = localSession;
    }

    public boolean isLocalSession() {
        return localSession;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        // N-10: a decode-time exception is turned into a disconnect by FMLProxyPacket.processPacket, so a truncated
        // handshake becomes a sentinel version that fails the comparison below instead.
        try {
            this.protocol = buf.readInt();
            if (protocol != NetworkHandler.NETWORK_PROTOCOL) return;
            int decision = buf.readUnsignedByte();
            if (decision > 1 || buf.isReadable()) {
                protocol = -1;
                return;
            }
            this.localSession = decision == 1;
        } catch (RuntimeException e) {
            ysmu.LOG.warn("Ignoring truncated YSM network handshake: {}", e.toString());
            this.protocol = -1;
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.protocol);
        buf.writeBoolean(this.localSession);
    }

    /** SessionProtocolHandler.java:62-74. This port advertises its session options in S2CServerConfig. */
    public static void sendServerHello(EntityPlayerMP player) {
        if (!ModelSession.active(player)) return;
        NetworkHandler.sendToClientPlayer(
            new S2CServerConfig(
                Config.CAN_SWITCH_MODEL,
                ModelSession.syncRoaming(player),
                Config.CLIENT_NOT_DISPLAY_MODEL_PATHS),
            player);
    }

    public static class Handler implements IMessageHandler<HandshakeMessage, IMessage> {

        @Override
        public IMessage onMessage(HandshakeMessage message, MessageContext ctx) {
            // N-10: the kick itself runs through DeferredWork (whose drain catches Throwable); guard onMessage too.
            try {
                var connection = ctx.getServerHandler();
                int protocol = message.protocol;
                boolean local = message.isLocalSession();
                // SessionProtocolHandler.java:412-435. Only an initial response enters a business session. A
                // dimension change can replace the EntityPlayerMP while this task is queued, not the connection.
                DeferredWork.server(() -> {
                    EntityPlayerMP sender = ServerModelManager.currentPlayerFor(connection);
                    if (sender == null) return;
                    if (protocol != NetworkHandler.NETWORK_PROTOCOL) {
                        connection.kickPlayerFromServer(
                            "YSMU network protocol mismatch (server " + NetworkHandler.NETWORK_PROTOCOL
                                + ", client "
                                + protocol
                                + "). Install matching Yes Steve Model Unofficial versions.");
                        return;
                    }
                    if (!ModelSession.negotiate(sender, local)) return;
                    ServerModelUploadManager.markClientHandshake(sender);
                    if (local) {
                        ModelGrantSync.send(sender);
                    } else {
                        sendServerHello(sender);
                        CommonEventHandler.onModelSessionActivated(sender);
                    }
                    if (!ServerModelManager.isStartupReloading()) S2CVehicleModelState.replayTo(sender);
                });
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to handle YSMU network handshake", e);
            }
            return null;
        }
    }
}
