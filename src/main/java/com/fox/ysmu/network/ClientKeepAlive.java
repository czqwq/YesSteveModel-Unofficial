package com.fox.ysmu.network;

import net.minecraft.network.NetworkManager;
import net.minecraft.network.play.client.C00PacketKeepAlive;
import net.minecraft.network.play.server.S00PacketKeepAlive;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

/**
 * Answers vanilla keepalives even while model publication/texture upload occupies the client thread.
 * This is the exact reply in 1.7.10 NetHandlerPlayClient.java:1377-1380. NetworkManager.java:107-118
 * otherwise queues this non-priority packet until a client tick. No world access or extra wire message.
 * Upstream 1.20 uses background catalog work (ReloadableModelCatalog.java:66-68); this is a 1.7.10
 * transport adaptation, requested by the owner, rather than a change to the model-sync protocol.
 */
@SideOnly(Side.CLIENT)
public final class ClientKeepAlive extends ChannelInboundHandlerAdapter {

    private static final String HANDLER = "ysmu_keepalive";

    public static void install(NetworkManager manager) {
        Channel channel = manager.channel();
        if (channel == null || manager.isLocalChannel()) {
            return;
        }
        channel.eventLoop()
            .execute(() -> {
                if (channel.isOpen() && channel.pipeline()
                    .get(HANDLER) == null) {
                    channel.pipeline()
                        .addBefore("packet_handler", HANDLER, new ClientKeepAlive());
                }
            });
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object message) throws Exception {
        if (message instanceof S00PacketKeepAlive) {
            S00PacketKeepAlive keepAlive = (S00PacketKeepAlive) message;
            ctx.channel()
                .writeAndFlush(new C00PacketKeepAlive(keepAlive.func_149134_c()))
                .addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
            return;
        }
        ctx.fireChannelRead(message);
    }
}
