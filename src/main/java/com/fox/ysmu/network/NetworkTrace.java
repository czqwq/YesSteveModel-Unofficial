package com.fox.ysmu.network;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import javax.annotation.Nullable;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;

import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.diagnostics.TraceCounter;

import cpw.mods.fml.common.network.FMLOutboundHandler;
import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.internal.FMLProxyPacket;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.SimpleIndexedCodec;
import cpw.mods.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import cpw.mods.fml.relauncher.Side;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;

/** NetworkTrace.java:15-75,142-168,195-223. FML assigns the frame discriminator at registerMessage. */
final class NetworkTrace {

    private static final TraceCategory CATEGORY = TraceCategory.NETWORK;
    static final NetworkTrace INSTANCE = new NetworkTrace();

    /** Keep the original FML channel, handler names, message classes and public field type. */
    static final class Channel extends SimpleNetworkWrapper {

        Channel(String name) {
            super(name);
        }

        @Override
        public <REQ extends IMessage, REPLY extends IMessage> void registerMessage(
            IMessageHandler<? super REQ, ? extends REPLY> handler, Class<REQ> type, int id, Side side) {
            super.registerMessage(handler, type, id, side);
            INSTANCE.register(type, id, side);
        }

        void observe(String name) {
            for (var side : Side.values()) {
                var channel = NetworkRegistry.INSTANCE.getChannel(name, side);
                INSTANCE.observe(
                    channel.pipeline(),
                    channel.findChannelHandlerNameForType(SimpleIndexedCodec.class),
                    side,
                    () -> enabled(side));
            }
        }
    }

    private final Map<Class<?>, Columns> messages = new HashMap<>();
    private final Columns[] ids = new Columns[256];
    private int next;
    private final Columns unknown = new Columns("unk", null);

    private NetworkTrace() {}

    // The logical client emits immediately. Only server-side stages consume summary columns.
    private final class Columns {

        final String id;
        final Side receiver;
        final TraceCounter received, parsed, dropped, attempt, submitted, failed;

        Columns(String id, Side receiver) {
            this.id = id;
            this.receiver = receiver;
            String incoming = "c2s_" + id + "_";
            String outgoing = "s2c_" + id + "_";
            received = TraceCounter.info(CATEGORY, next++, incoming + "rx");
            dropped = TraceCounter.info(CATEGORY, next++, incoming + "drop");
            parsed = receiver == Side.SERVER ? TraceCounter.info(CATEGORY, next++, incoming + "ok") : null;
            attempt = receiver != Side.SERVER ? TraceCounter.info(CATEGORY, next++, outgoing + "try") : null;
            submitted = receiver != Side.SERVER ? TraceCounter.info(CATEGORY, next++, outgoing + "sub") : null;
            failed = receiver != Side.SERVER ? TraceCounter.info(CATEGORY, next++, outgoing + "fail") : null;
        }

        void frame(TraceContext trace, @Nullable UUID peer, String stage, TraceCounter counter) {
            if (trace.isClient()) {
                trace.info(CATEGORY, stage + "=1");
            } else if (counter != null) {
                if (peer == null) trace.count(counter, 1);
                else trace.countFor(peer, counter, 1, null);
            }
        }
    }

    void register(Class<? extends IMessage> type, int id, Side receiver) {
        var columns = new Columns(Integer.toString(id), receiver);
        ids[id & 255] = columns;
        messages.put(type, columns);
    }

    @Nullable
    private static TraceContext enabled(Side side) {
        var scope = side == Side.CLIENT ? RuntimeTrace.clientIfStarted() : RuntimeTrace.server();
        return scope != null && scope.context()
            .enabled(CATEGORY) ? scope.context() : null;
    }

    @Nullable
    private static UUID sender(ChannelHandlerContext ctx) {
        var handler = ctx.channel()
            .attr(NetworkRegistry.NET_HANDLER)
            .get();
        return handler instanceof NetHandlerPlayServer server && server.playerEntity != null
            ? server.playerEntity.getUniqueID()
            : null;
    }

    @Nullable
    private static UUID recipient(ChannelHandlerContext ctx) {
        if (ctx.channel()
            .attr(FMLOutboundHandler.FML_MESSAGETARGET)
            .get() != FMLOutboundHandler.OutboundTarget.PLAYER) return null;
        var target = ctx.channel()
            .attr(FMLOutboundHandler.FML_MESSAGETARGETARGS)
            .get();
        return target instanceof EntityPlayerMP player ? player.getUniqueID() : null;
    }

    // FMLIndexedMessageToMessageCodec.java:65-78 reads the discriminator. Observe it without advancing the buffer.
    // SimpleNetworkWrapper.java:129-141 inserts handlers after the codec, so observe after registration finishes.
    void observe(ChannelPipeline pipeline, String codec, Side side, Supplier<TraceContext> context) {
        pipeline.addBefore(codec, "ysmu:frame", new ChannelInboundHandlerAdapter() {

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object message) throws Exception {
                var trace = context.get();
                if (trace != null && message instanceof FMLProxyPacket packet) {
                    var buffer = packet.payload();
                    var entry = buffer.isReadable() ? ids[buffer.getUnsignedByte(buffer.readerIndex())] : null;
                    if (entry == null) entry = unknown;
                    var peer = side == Side.SERVER ? sender(ctx) : null;
                    entry.frame(trace, peer, "s2c_" + entry.id + "_rx", entry.received);
                    if (entry.receiver != side) entry.frame(trace, peer, "s2c_" + entry.id + "_drop", entry.dropped);
                }
                ctx.fireChannelRead(message);
            }
        });
        pipeline.addAfter(codec, "ysmu:message", new ChannelDuplexHandler() {

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object message) throws Exception {
                var trace = context.get();
                if (trace != null) {
                    var entry = messages.get(message.getClass());
                    if (entry != null && entry.receiver == side) entry.frame(
                        trace,
                        side == Side.SERVER ? sender(ctx) : null,
                        "s2c_" + entry.id + "_ok",
                        entry.parsed);
                }
                ctx.fireChannelRead(message);
            }

            @Override
            public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) throws Exception {
                var trace = context.get();
                if (trace != null && message instanceof IMessage && promise != ctx.voidPromise()) {
                    var entry = messages.getOrDefault(message.getClass(), unknown);
                    var peer = side == Side.SERVER ? recipient(ctx) : null;
                    entry.frame(trace, peer, "c2s_" + entry.id + "_try", entry.attempt);
                    // NetworkHandler.java:138-157. Completion means submission to FML, not delivery to the peer.
                    promise.addListener(result -> {
                        if (result.isSuccess()) entry.frame(trace, peer, "c2s_" + entry.id + "_sub", entry.submitted);
                        else entry.frame(trace, peer, "c2s_" + entry.id + "_fail", entry.failed);
                    });
                }
                ctx.write(message, promise);
            }
        });
    }
}
