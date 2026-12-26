package com.fox.ysmu.network;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.network.NetworkManager;
import net.minecraft.network.PacketBuffer;
import net.minecraft.network.play.client.C00PacketKeepAlive;
import net.minecraft.network.play.server.S00PacketKeepAlive;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.MessageToByteEncoder;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.ReadTimeoutException;
import java.util.List;

/** Real loopback TCP with vanilla packet bodies and a deliberately undrained client game queue. */
public final class KeepAliveCheck {
    private static int passed;

    public static void main(String[] args) throws Exception {
        // Packet initializes the old Log4j plugin scanner. Keep classpath IO outside timed network assertions.
        S00PacketKeepAlive warmup = new S00PacketKeepAlive(1);
        C00PacketKeepAlive reply = new C00PacketKeepAlive(1);
        new NetworkManager(true);
        new ClientKeepAlive();
        ByteBuf buffer = Unpooled.buffer();
        try {
            warmup.writePacketData(new PacketBuffer(buffer));
            reply.readPacketData(new PacketBuffer(buffer));
        } finally {
            buffer.release();
        }
        exercise(false);
        exercise(true);
        System.out.println("KEEPALIVE_RESULT pass=" + passed + " fail=0");
    }

    private static void exercise(boolean enabled) throws Exception {
        var loops = new NioEventLoopGroup(2);
        CountDownLatch replies = new CountDownLatch(20), disconnected = new CountDownLatch(1), accepted = new CountDownLatch(1);
        AtomicInteger gameQueue = new AtomicInteger(), received = new AtomicInteger();
        Channel listener = null, client = null;
        try {
            listener = new ServerBootstrap().group(loops).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                        channel.pipeline().addLast(new ReadTimeoutHandler(1));
                        channel.pipeline().addLast(new MessageToByteEncoder<S00PacketKeepAlive>() {
                            @Override
                            protected void encode(ChannelHandlerContext ctx, S00PacketKeepAlive packet, ByteBuf out) throws Exception {
                                packet.writePacketData(new PacketBuffer(out));
                            }
                        });
                        channel.pipeline().addLast(new ByteToMessageDecoder() {
                            @Override
                            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                                if (in.readableBytes() < 4) return;
                                C00PacketKeepAlive packet = new C00PacketKeepAlive();
                                packet.readPacketData(new PacketBuffer(in));
                                if (packet.func_149460_c() != 0x1234ABCD) throw new AssertionError("reply id changed");
                                received.incrementAndGet();
                                replies.countDown();
                            }
                        });
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelActive(ChannelHandlerContext ctx) {
                                accepted.countDown();
                                var timer = ctx.executor().scheduleAtFixedRate(() -> ctx.writeAndFlush(
                                    new S00PacketKeepAlive(0x1234ABCD)), 0, 100, TimeUnit.MILLISECONDS);
                                ctx.channel().closeFuture().addListener(ignored -> timer.cancel(false));
                            }
                            @Override
                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable failure) {
                                if (!(failure instanceof ReadTimeoutException)) failure.printStackTrace();
                                ctx.close();
                            }
                        });
                    }
                }).bind("127.0.0.1", 0).sync().channel();
            client = new Bootstrap().group(loops).channel(NioSocketChannel.class)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) throws Exception {
                        channel.pipeline().addLast(new MessageToByteEncoder<C00PacketKeepAlive>() {
                            @Override
                            protected void encode(ChannelHandlerContext ctx, C00PacketKeepAlive packet, ByteBuf out) throws Exception {
                                packet.writePacketData(new PacketBuffer(out));
                            }
                        });
                        channel.pipeline().addLast(new ByteToMessageDecoder() {
                            @Override
                            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                                if (in.readableBytes() < 4) return;
                                S00PacketKeepAlive packet = new S00PacketKeepAlive();
                                packet.readPacketData(new PacketBuffer(in));
                                out.add(packet);
                            }
                        });
                        channel.pipeline().addLast("packet_handler", new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object packet) {
                                gameQueue.incrementAndGet();
                            }
                            @Override
                            public void channelInactive(ChannelHandlerContext ctx) {
                                disconnected.countDown();
                            }
                        });
                        if (enabled) {
                            NetworkManager manager = new NetworkManager(true);
                            Field field = NetworkManager.class.getDeclaredField("channel");
                            field.setAccessible(true);
                            field.set(manager, channel);
                            ClientKeepAlive.install(manager);
                            ClientKeepAlive.install(manager);
                        }
                    }
                }).connect(listener.localAddress()).sync().channel();
            check(accepted.await(10, TimeUnit.SECONDS), "server accepted the TCP connection");
            if (enabled) {
                check(replies.await(5, TimeUnit.SECONDS), "20 original-id heartbeats return without any client game tick");
                check(client.isActive() && disconnected.getCount() == 1, "TCP stays open beyond the one-second read timeout");
                check(gameQueue.get() == 0, "handled heartbeats never enter the game queue or get a second reply");
                Channel connected = client;
                client.eventLoop().submit(() -> connected.pipeline().fireChannelRead("ordinary packet")).sync();
                check(gameQueue.get() == 1, "ordinary packets retain their game-thread path");
                check(client.pipeline().names().stream().filter(name -> name.equals("ysmu_keepalive")).count() == 1,
                    "duplicate connection hooks install one responder");
            } else {
                boolean closed = disconnected.await(4, TimeUnit.SECONDS);
                check(closed && received.get() == 0 && gameQueue.get() > 0,
                    "control without responder times out while game queue is stalled (closed=" + closed
                        + ", replies=" + received.get() + ", queued=" + gameQueue.get() + ")");
            }
        } finally {
            if (client != null) client.close().sync();
            if (listener != null) listener.close().sync();
            loops.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
