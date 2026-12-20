package com.fox.ysmu.network;

import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.diagnostics.TraceScope;

import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.internal.FMLProxyPacket;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.SimpleIndexedCodec;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

/** Drive the same indexed codec and non-consuming observers that sit on the Forge channel. */
public final class NetworkTraceCheck {
    private NetworkTraceCheck() {}

    public static class Incoming implements IMessage {
        int value;

        @Override
        public void fromBytes(ByteBuf buf) {
            value = buf.readInt();
        }

        @Override
        public void toBytes(ByteBuf buf) {
            buf.writeInt(value);
        }
    }

    public static final class Outgoing extends Incoming {}

    public static void run(TraceScope client) {
        var frames = NetworkTrace.INSTANCE;
        var codec = new SimpleIndexedCodec();
        codec.addDiscriminator(120, Incoming.class);
        codec.addDiscriminator(121, Outgoing.class);
        frames.register(Incoming.class, 120, Side.CLIENT);
        frames.register(Outgoing.class, 121, Side.SERVER);
        var channel = new EmbeddedChannel(codec);
        channel.attr(NetworkRegistry.FML_CHANNEL).set("trace-check");
        frames.observe(channel.pipeline(), channel.pipeline().context(codec).name(), Side.CLIENT,
            () -> client.setting(TraceCategory.NETWORK) ? client.context() : null);
        try {
            exchange(channel);
            client.set(TraceCategory.NETWORK, true);
            exchange(channel);
            var input = Unpooled.buffer().writeByte(121).writeInt(19);
            try {
                channel.writeInbound(new FMLProxyPacket(input, "trace-check"));
                if (!(channel.readInbound() instanceof Outgoing)) throw new AssertionError("diagnostics changed routing");
            } finally {
                input.release();
            }
        } finally {
            channel.finish();
            client.set(TraceCategory.NETWORK, false);
        }
        client.set(TraceCategory.ENTITY, true);
        client.set(TraceCategory.ANIMATION, true);
        PlayerStateTrace.remote(client.context(), 7, "default", 0, "skin", true, true);
        PlayerStateTrace.remote(client.context(), 7, "default", 0, "skin2", false, true);
        client.set(TraceCategory.ENTITY, false);
    }

    private static void exchange(EmbeddedChannel channel) {
        var input = Unpooled.buffer().writeByte(0).writeByte(120).writeInt(17);
        input.readByte();
        try {
            channel.writeInbound(new FMLProxyPacket(input, "trace-check"));
            if (!(channel.readInbound() instanceof Incoming decoded) || decoded.value != 17)
                throw new AssertionError("frame observer changed decoder input");
        } finally {
            input.release();
        }
        var reply = new Outgoing();
        reply.value = 23;
        channel.writeOutbound(reply);
        var output = ((FMLProxyPacket) channel.readOutbound()).payload();
        try {
            if (output.readUnsignedByte() != 121 || output.readInt() != 23 || output.isReadable())
                throw new AssertionError("frame observer changed encoder output");
        } finally {
            output.release();
        }
    }
}
