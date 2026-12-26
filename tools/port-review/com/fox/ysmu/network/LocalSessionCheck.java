package com.fox.ysmu.network;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.function.Consumer;

import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.PacketBuffer;
import net.minecraft.network.play.INetHandlerPlayClient;
import net.minecraft.network.play.INetHandlerPlayServer;
import net.minecraft.network.play.server.S3FPacketCustomPayload;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.client.sync.LocalModelLoader;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.network.RuntimePermissionPublication.Permission;
import com.fox.ysmu.network.RuntimePermissionPublication.Receiver;
import com.fox.ysmu.network.RuntimePermissionPublication.WorldUse;
import com.fox.ysmu.network.message.HandshakeMessage;
import com.fox.ysmu.network.message.S2CModelGrants;
import com.fox.ysmu.network.message.S2CServerConfig;
import com.fox.ysmu.network.message.S2CVersionCheck17;
import com.fox.ysmu.util.DeferredWork;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.FMLNetworkEvent;
import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.common.network.internal.FMLProxyPacket;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.SimpleChannelHandlerWrapper;
import cpw.mods.fml.common.network.simpleimpl.SimpleIndexedCodec;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.AttributeKey;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YsmCrypt;

/** Exercises the production 1.7.10 handshake and bounded DECLINE publications without starting a game. */
public final class LocalSessionCheck {

    private static final ModelId MODEL = ModelId.parse("local/entry@1.2.3");
    private static final ModelId HASH = ModelId.fromHash("a".repeat(64));
    private static int passed;

    public static void main(String[] args) throws Exception {
        checkHandshake();
        checkConfigTransport(32767, false);
        checkConfigTransport(0x1FFF9A, false);
        checkConnections();
        checkNegotiation();
        checkRoamingPolicy();
        checkActivePermissions();
        checkPublications();
        checkLimits();
        checkMalformed();
        checkWorldUses();
        System.out.println("LOCAL_SESSION_RESULT pass=" + passed + " fail=0");
    }

    /**
     * NetworkDispatcher.java:429-436 routes clientbound packets through S3FPacketCustomPayload.java:25-54.
     * Exercise Forge's VarShort boundary including the indexed codec's discriminator and the complete table
     * (SessionCollectionPublication.java:92-100). C17PacketCustomPayload.java:37-40 applies only to uploads.
     */
    private static S2CServerConfig checkConfigTransport(int payloadSize, boolean mismatch) throws Exception {
        var summary = DefaultAnimationProfile.currentSummary();
        check(summary.remaining() == 29061 && summary.getInt(0) == 407,
            "server hello uses the complete shipped default animation table");
        int remaining = payloadSize - 1 - 2 - Integer.BYTES - summary.remaining();
        var paths = new ArrayList<String>();
        while (remaining > 0) {
            int record = remaining > 250 ? 160 : remaining;
            String prefix = "global:目录/角色_" + paths.size() + "_";
            int padding = record - Integer.BYTES - prefix.getBytes(StandardCharsets.UTF_8).length - 4;
            paths.add(CatalogLocation.parse(prefix + "a".repeat(padding) + ".ysm").value());
            remaining -= record;
        }
        var codec = new SimpleIndexedCodec();
        codec.addDiscriminator(39, S2CServerConfig.class);
        var channel = new EmbeddedChannel(codec);
        channel.attr(NetworkRegistry.FML_CHANNEL).set(NetworkHandler.CHANNEL_NAME);
        var wire = new PacketBuffer(Unpooled.buffer());
        try {
            var message = new S2CServerConfig(false, true, paths.toArray(new String[0]));
            check(channel.writeOutbound(message), "FML encoded the server hello");
            var outbound = (FMLProxyPacket) channel.readOutbound();
            try {
                var payload = outbound.payload();
                check(payload.readableBytes() == payloadSize && payload.getUnsignedByte(0) == 39
                    && summary.equals(payload.nioBuffer(payloadSize - summary.remaining(), summary.remaining())),
                    "indexed server hello carries the entire canonical table at " + payloadSize);
                outbound.toS3FPacket().writePacketData(wire);
            } finally {
                outbound.payload().release();
            }
            check(NetworkHandler.CHANNEL_NAME.equals(wire.readStringFromBuffer(20)), "S3F retains the channel name");
            int start = wire.readerIndex();
            check(ByteBufUtils.readVarShort(wire) == payloadSize && wire.readableBytes() == payloadSize
                && wire.readerIndex() - start == (payloadSize > 32767 ? 3 : 2),
                "S3F uses the full Forge VarShort length at " + payloadSize);
            if (mismatch) {
                int last = wire.writerIndex() - 1;
                wire.setByte(last, wire.getByte(last) ^ 1);
            }
            wire.readerIndex(0);
            var received = new S3FPacketCustomPayload();
            received.readPacketData(wire);
            check(!wire.isReadable(), "the complete configuration fits a single S3F packet");
            var inbound = new FMLProxyPacket(received);
            try {
                check(channel.writeInbound(inbound), "FML decoded the server hello");
                var decoded = (S2CServerConfig) channel.readInbound();
                check(decoded.hasMatchingAnimations() == !mismatch && !decoded.isCanSwitchModel()
                    && decoded.isRoamingSyncEnabled()
                    && decoded.hiddenPaths().equals(mismatch ? Set.of() : message.hiddenPaths()),
                    "large server hello preserves policy and publishes paths only on an exact match");
                return decoded;
            } finally {
                inbound.payload().release();
            }
        } finally {
            wire.release();
            channel.finish();
        }
    }

    private static void checkHandshake() throws Exception {
        var protocol = HandshakeMessage.class.getDeclaredField("protocol");
        protocol.setAccessible(true);
        int version = NetworkHandler.NETWORK_PROTOCOL;
        var buffer = Unpooled.buffer();
        try {
            // Version 19 embeds pack images and has no MXC identity after each catalog row.
            new HandshakeMessage(19, true).toBytes(buffer);
            var old = new HandshakeMessage();
            old.fromBytes(buffer);
            check(version >= 20 && protocol.getInt(old) == 19 && !old.isLocalSession(),
                "the old packet 03 layout is refused before interpreting its session decision");
            for (boolean local : new boolean[] { false, true }) {
                new HandshakeMessage(version, local).toBytes(buffer.clear());
                check(buffer.readableBytes() == 5, "protocol and one decision");
                var decoded = new HandshakeMessage();
                decoded.fromBytes(buffer);
                check(protocol.getInt(decoded) == version && decoded.isLocalSession() == local, "handshake round trip");
            }
            for (int decision : new int[] { 2, 255, -1, 0 }) {
                buffer.clear().writeInt(version);
                if (decision >= 0) buffer.writeByte(decision);
                if (decision == 0) buffer.writeByte(0);
                var decoded = new HandshakeMessage();
                decoded.fromBytes(buffer);
                check(protocol.getInt(decoded) != version, "invalid, missing or trailing decision rejected");
            }
        } finally {
            buffer.release();
        }
    }

    /**
     * SessionCollectionPublication.java:58-87. AUTO receives all offered entries. On 1.7 the server's
     * OpenYSM offer covers entries missing from its legacy list, even when the client's own server uses
     * legacy only. Exercise the real FML handler up to its client-thread admission check.
     */
    private static void queueRemoteOpenOffer(NetworkManager connection) throws Exception {
        var field = DeferredWork.class.getDeclaredField("CLIENT");
        field.setAccessible(true);
        var queued = (Queue<?>) field.get(null);
        int before = queued.size();
        boolean localSetting = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL;
        var codec = new SimpleIndexedCodec();
        codec.addDiscriminator(18, S2CVersionCheck17.class);
        var channel = new EmbeddedChannel(codec, new SimpleChannelHandlerWrapper<S2CVersionCheck17, IMessage>(
            new S2CVersionCheck17.Handler(), Side.CLIENT, S2CVersionCheck17.class));
        channel.attr(NetworkRegistry.FML_CHANNEL).set(NetworkHandler.CHANNEL_NAME);
        channel.attr(NetworkRegistry.NET_HANDLER).set(new NetHandlerPlayClient(null, null, connection));
        try {
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = true;
            check(channel.writeOutbound(new S2CVersionCheck17(NetworkHandler.PROTOCOL_VERSION)),
                "OpenYSM-enabled server issues a version offer");
            var offer = (FMLProxyPacket) channel.readOutbound();
            try {
                Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = false;
                channel.writeInbound(offer);
                check(queued.size() == before + 1, "AUTO queues the server's offer even with local OpenYSM disabled");
            } finally {
                offer.payload().release();
            }
        } finally {
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = localSetting;
            channel.finish();
        }
    }

    /** Simulate a queued network worker crossing the same connection's next catalog offer. */
    private static void checkQueuedOpenPackets() throws Exception {
        var client = OpenYsmModelSyncClient.class;
        var process = client.getDeclaredMethod("processRoundPacket", long.class, int.class, byte[].class);
        var install = client.getDeclaredMethod("installTestTransportForTest", Consumer.class, Consumer.class);
        var clear = client.getDeclaredMethod("clearTestTransportForTest");
        var token = client.getDeclaredField("syncToken");
        var step = client.getDeclaredField("syncStep");
        var nextKey = client.getDeclaredField("lastKey");
        process.setAccessible(true);
        install.setAccessible(true);
        clear.setAccessible(true);
        token.setAccessible(true);
        step.setAccessible(true);
        nextKey.setAccessible(true);
        var queued = new ArrayList<Runnable>();
        var replies = new ArrayList<byte[]>();
        install.invoke(null, (Consumer<Runnable>) queued::add, (Consumer<byte[]>) replies::add);
        try (var input = new YSMByteBuf(Unpooled.buffer())) {
            long retired = token.getLong(null);
            byte[] hello = YsmCrypt.encrypt(new byte[] { (byte) 0x80, 0, 1 }, YsmCrypt.publicKey, true).data();
            OpenYsmModelSyncClient.resetConnectionState();
            long offer = token.getLong(null);
            process.invoke(null, retired, 17, hello);
            check(!OpenYsmModelSyncClient.isSyncInProgress() && token.getLong(null) == offer && replies.isEmpty(),
                "an old queued packet 01 cannot claim the new offer on the same connection");
            process.invoke(null, offer, 18, hello);
            long round = token.getLong(null);
            check(round != offer && step.getInt(null) == 2 && replies.size() == 1,
                "a fresh packet 01 establishes the round before sending 02");
            process.invoke(null, round, 17, new byte[0]);
            check(round == token.getLong(null) && step.getInt(null) == 2,
                "empty data from another session cannot reset the current round");
            input.writeGarbageHeader(0, new byte[0]);
            input.writeVarInt(3);
            input.writeVarLong(0L);
            input.getRawBuf().writeZero(2 * 56);
            input.writeVarInt(0);
            input.writeVarInt(0);
            input.writeVarInt(0);
            byte[] index = YsmCrypt.encrypt(input.toArray(), (byte[]) nextKey.get(null), false).data();
            process.invoke(null, round, 18, index);
            check(step.getInt(null) == 3 && !queued.isEmpty(), "packet 03 reaches the new empty catalog");
        } finally {
            OpenYsmModelSyncClient.resetConnectionState();
            clear.invoke(null);
        }
    }

    @SuppressWarnings("unchecked")
    private static void checkConnections() throws Exception {
        var modeField = ServerSwitchState.class.getDeclaredField("SESSION_MODE");
        var receiverField = ServerSwitchState.class.getDeclaredField("PERMISSIONS");
        var catalogField = ServerSwitchState.class.getDeclaredField("CATALOG_STATE");
        var transport = OpenYsmModelSyncClient.class.getDeclaredField("currentConnection");
        var record = ServerSwitchState.class
            .getDeclaredMethod("recordAnimationContract", NetworkManager.class, boolean.class);
        var permits = ClientSelectionOwner.class.getDeclaredMethod("permitsSelection", ResourceLocation.class);
        var admitted = ServerSwitchState.class.getDeclaredMethod("receivedFor", NetworkManager.class);
        catalogField.setAccessible(true);
        transport.setAccessible(true);
        record.setAccessible(true);
        permits.setAccessible(true);
        admitted.setAccessible(true);
        var sessionField = ModelSession.class.getDeclaredField("SESSION");
        var networkField = NetworkManager.class.getDeclaredField("channel");
        modeField.setAccessible(true);
        receiverField.setAccessible(true);
        sessionField.setAccessible(true);
        networkField.setAccessible(true);
        var mode = (AttributeKey<Config.SessionMode>) modeField.get(null);
        var permissions = (AttributeKey<Receiver>) receiverField.get(null);
        var catalog = (AttributeKey<?>) catalogField.get(null);
        var session = (AttributeKey<ModelSession>) sessionField.get(null);
        var first = new NetworkManager(true);
        var next = new NetworkManager(true);
        var early = new NetworkManager(true);
        var server = new NetworkManager(false);
        var a = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        var b = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        var c = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        var d = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        var before = Config.SESSION_MODE;
        var channels = Set.of(NetworkHandler.CHANNEL_NAME);
        var old = new ResourceLocation("ysmu", "previous_catalog");
        try {
            networkField.set(first, a);
            networkField.set(next, b);
            networkField.set(server, c);
            networkField.set(early, d);
            Config.SESSION_MODE = Config.SessionMode.LOCAL;
            ServerSwitchState.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(first,
                channels, "REGISTER", Side.CLIENT, INetHandlerPlayClient.class));
            ServerSwitchState.beginConnection(first);
            long generation = ClientModelManager.currentGeneration();
            ClientModelManager.MODELS.put(old, List.of());
            ServerSwitchState.beginCatalogNegotiation(first);
            DeferredWork.drainClient();
            check(!ServerSwitchState.isIntrinsicDefaultOnly() && ClientModelManager.MODELS.containsKey(old)
                && generation == ClientModelManager.currentGeneration(), "explicit LOCAL retains its own catalog");
            var receiver = a.attr(permissions).get();
            check(receiver != null, "LOCAL connection owns permissions");
            Config.SESSION_MODE = Config.SessionMode.AUTO;
            check(ServerSwitchState.beginConnection(first) == null, "same connection retains its session");
            check(ServerSwitchState.beginConnection(next) == first && !ServerSwitchState.disconnect(first),
                "replaced connection is retired once and its delayed logout cannot close the next session");
            check(a.attr(mode).get() == Config.SessionMode.LOCAL && a.attr(permissions).get() == receiver,
                "config change or world rejoin cannot replace a session");
            check(b.attr(mode).get() == Config.SessionMode.AUTO && b.attr(permissions).get() == null,
                "next connection observes new setting and has no inherited permission view");
            check(a.attr(catalog).get() == null && b.attr(catalog).get() == null,
                "LOCAL and unconfirmed AUTO do not admit a remote catalog");
            ServerSwitchState.beginCatalogNegotiation(next);
            check(!ServerSwitchState.isIntrinsicDefaultOnly() && !ServerSwitchState.acceptsCatalog(next)
                && ClientModelManager.MODELS.containsKey(old) && generation == ClientModelManager.currentGeneration(),
                "AUTO without a registered channel retains local models");
            OpenYsmModelSyncClient.beginConnection(next);
            ServerSwitchState.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(next,
                channels, "REGISTER", Side.CLIENT, INetHandlerPlayClient.class));
            check(ServerSwitchState.isNegotiating() && ServerSwitchState.isIntrinsicDefaultOnly()
                && ClientModelManager.MODELS.containsKey(old), "REGISTER leaves render tables to the client thread");
            ServerSwitchState.beginCatalogNegotiation(next);
            DeferredWork.drainClient();
            ServerSwitchState.beginCatalogNegotiation(next);
            check(!ClientModelManager.MODELS.containsKey(old) && ClientModelManager.currentGeneration() == generation + 1
                && transport.get(null) == next, "AUTO retires the previous catalog once and keeps its new transport");
            check(!(boolean) admitted.invoke(null, next) && !ServerSwitchState.acceptsCatalog(next)
                && !(boolean) permits.invoke(null, old), "negotiating admits neither player state nor ordinary models");
            var pending = LocalModelLoader.registerLocalModels(ClientModelManager.currentGeneration());
            check(pending[0] == 0 && pending[1] == 0 && pending[2] == 0, "manual loads wait for the remote catalog");
            ServerSwitchState.acceptCatalogPublication(next);
            check(!(boolean) admitted.invoke(null, next), "an offer cannot precede the matching hello");
            var matching = checkConfigTransport(32768, false);
            check((boolean) record.invoke(null, next, matching.hasMatchingAnimations())
                && (boolean) admitted.invoke(null, next)
                && ServerSwitchState.isNegotiating() && ServerSwitchState.isIntrinsicDefaultOnly(),
                "matching hello admits player state while the server is still scanning");
            check(ClientModelManager.MODELS.isEmpty(), "picker can open while default installation is pending");
            ClientModelManager.sendSyncModelMessage();
            ClientModelManager.sendSyncModelMessage(next);
            check(ServerSwitchState.isNegotiating() && ServerSwitchState.isIntrinsicDefaultOnly()
                && !(boolean) permits.invoke(null, old) && ClientModelManager.currentGeneration() == generation + 1,
                "a GUI retry cannot impersonate an empty server offer or clear the current catalog");
            ServerSwitchState.acceptCatalogPublication(next);
            check(!ServerSwitchState.isNegotiating() && !ServerSwitchState.isIntrinsicDefaultOnly(),
                "the first catalog offer ends AUTO negotiation");
            ClientModelManager.MODELS.put(old, List.of());
            ServerSwitchState.beginCatalogNegotiation(next);
            check(ClientModelManager.MODELS.containsKey(old) && ClientModelManager.currentGeneration() == generation + 1,
                "world rejoin cannot retire the accepted catalog");
            ClientModelManager.MODELS.remove(old);
            check((boolean) record.invoke(null, next, true) && !ServerSwitchState.isIntrinsicDefaultOnly(),
                "repeating a matching hello does not restart negotiation");
            synchronized (OpenYsmModelSyncClient.class) {
                checkQueuedOpenPackets();
            }
            queueRemoteOpenOffer(next);
            var mismatch = checkConfigTransport(65537, true);
            check((boolean) record.invoke(null, next, mismatch.hasMatchingAnimations())
                && !ServerSwitchState.isNegotiating(),
                "mismatch retires the catalog");
            check((boolean) admitted.invoke(null, next) && ServerSwitchState.isIntrinsicDefaultOnly(),
                "mismatch retains the player session and removes ordinary model authority");
            var token = OpenYsmModelSyncClient.class.getDeclaredField("syncToken");
            token.setAccessible(true);
            long beforeReject = token.getLong(null);
            DeferredWork.drainClient();
            check(token.getLong(null) == beforeReject, "a queued version offer cannot restart a rejected catalog");
            ClientModelManager.sendSyncModelMessage();
            check(ServerSwitchState.isIntrinsicDefaultOnly() && ClientModelManager.currentGeneration() == generation + 1,
                "a GUI retry cannot reopen a rejected catalog");
            check(!(boolean) permits.invoke(null, new ResourceLocation("ysmu", "ordinary"))
                && (boolean) permits.invoke(null, ExtendedModelInfo.intrinsicDefaultModelId()),
                "a rejected publication admits only an intrinsic selection even with an empty grant view");
            int[] registrations = LocalModelLoader.registerLocalModels(ClientModelManager.currentGeneration());
            check(registrations[0] == 0 && registrations[1] == 0 && registrations[2] == 0,
                "manual loads cannot refill a rejected catalog");
            ServerSwitchState.beginConnection(next);
            ServerSwitchState.acceptCatalogPublication(next);
            check(!(boolean) record.invoke(null, next, false) && !(boolean) record.invoke(null, next, true)
                && ServerSwitchState.isIntrinsicDefaultOnly() && a.attr(catalog).get() == null,
                "repeated hello or world change cannot revive a rejected catalog or affect another connection");
            var applied = new ArrayList<String>();
            ServerSwitchState.submitPlayerState(next, () -> applied.add("old"));
            ServerSwitchState.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(early,
                channels, "REGISTER", Side.CLIENT, INetHandlerPlayClient.class));
            check(ServerSwitchState.beginConnection(early) == next && ServerSwitchState.isNegotiating(),
                "AUTO observes REGISTER even if it arrived before the connection event");
            check(ServerSwitchState.beginConnection(first) == early && !ServerSwitchState.isIntrinsicDefaultOnly(),
                "a replacement LOCAL session never inherits a rejected remote catalog");
            ClientModelManager.MODELS.put(old, List.of());
            check(!ServerSwitchState.disconnect(next) && !(boolean) record.invoke(null, next, true),
                "late AUTO logout and late hello leave the replacement untouched");
            DeferredWork.drainClient();
            check(ClientModelManager.MODELS.containsKey(old) && ClientModelManager.currentGeneration() == generation + 1,
                "a queued AUTO withdrawal cannot clear the replacement LOCAL catalog");
            check(applied.isEmpty() && !ServerSwitchState.isIntrinsicDefaultOnly()
                && !ServerSwitchState.acceptsCatalog(next) && !(boolean) admitted.invoke(null, next),
                "disconnect retires queued snapshots and releases the next local catalog");
            ServerSwitchState.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(first,
                channels, "UNREGISTER", Side.CLIENT, INetHandlerPlayClient.class));
            ServerSwitchState.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(first,
                channels, "REGISTER", Side.CLIENT, INetHandlerPlayClient.class));
            DeferredWork.drainClient();
            check(receiver.permission(MODEL) == Permission.DENIED
                && !ServerSwitchState.isRemoteChannelPresent(first),
                "UNREGISTER retires client permissions even after a repeated REGISTER");
            check(ServerSwitchState.disconnect(first) && !ServerSwitchState.disconnect(first),
                "duplicate disconnect and close retire one session only");
            ModelSession.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(server,
                channels, "REGISTER", Side.SERVER, INetHandlerPlayServer.class));
            var current = c.attr(session).get();
            check(current != null && current.negotiate(true), "server REGISTER creates one session");
            ModelSession.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(server,
                channels, "UNREGISTER", Side.SERVER, INetHandlerPlayServer.class));
            ModelSession.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(server,
                channels, "REGISTER", Side.SERVER, INetHandlerPlayServer.class));
            var sent = new ArrayList<RuntimePermissionPublication>();
            current.publish(Map.of(), sent::add);
            check(c.attr(session).get() == current && !current.negotiate(false) && sent.isEmpty(),
                "unregistered connection cannot restart publications");
        } finally {
            ClientModelManager.MODELS.remove(old);
            OpenYsmModelSyncClient.clearConnectionState();
            ServerSwitchState.disconnect(first);
            ServerSwitchState.disconnect(next);
            ServerSwitchState.disconnect(early);
            Config.SESSION_MODE = before;
            a.finish();
            b.finish();
            c.finish();
            d.finish();
        }
    }

    private static void checkNegotiation() {
        var session = new ModelSession();
        check(!session.observeSelectionRequest(1), "pending has no selection authority");
        check(session.negotiate(false) && !session.negotiate(true) && !session.negotiate(false),
            "only first offer takes effect");
        check(!session.observeSelectionRequest(0) && !session.observeSelectionRequest(-1), "positive intent required");
        check(session.observeSelectionRequest(5) && !session.observeSelectionRequest(5)
            && !session.observeSelectionRequest(4), "observed intents cannot replay");
        check(session.observeSelectionRequest(9) && session.observedSelectionIntentId() == 9, "later intent accepted");
        var sent = new ArrayList<RuntimePermissionPublication>();
        session.publish(Map.of(), sent::add);
        check(sent.isEmpty(), "ACTIVE does not publish DECLINE permissions");
        session.close();
        check(!session.observeSelectionRequest(10) && !session.negotiate(true), "closed session is terminal");
        var local = new ModelSession();
        check(local.negotiate(true) && !local.negotiate(false) && !local.observeSelectionRequest(1),
            "DECLINE cannot enter player business");
        var reconnect = new ModelSession();
        check(reconnect.negotiate(false) && reconnect.observeSelectionRequest(1), "fresh intent sequence on reconnect");
    }

    private static void checkRoamingPolicy() {
        boolean previous = Config.LOW_BANDWIDTH_USAGE;
        try {
            Config.LOW_BANDWIDTH_USAGE = false;
            var session = new ModelSession();
            check(!session.syncRoaming(), "pending session cannot report");
            Config.LOW_BANDWIDTH_USAGE = true;
            check(session.negotiate(false) && session.syncRoaming(), "offer retains roaming policy");
            var next = new ModelSession();
            Config.LOW_BANDWIDTH_USAGE = false;
            check(next.negotiate(false) && !next.syncRoaming(), "new connection observes changed policy");
            var local = new ModelSession();
            check(local.negotiate(true) && !local.syncRoaming(), "declined session cannot report");
            session.close();
            check(!session.syncRoaming(), "closed session cannot report");
        } finally {
            Config.LOW_BANDWIDTH_USAGE = previous;
        }
    }

    private static void checkPublications() {
        var session = new ModelSession();
        var receiver = new Receiver();
        var sent = new ArrayList<RuntimePermissionPublication>();
        session.negotiate(true);
        session.publish(Map.of(), sent::add);
        check(sent.size() == 1 && receiver.accept(roundTrip(sent.get(0))) && receiver.permission(MODEL) == Permission.ABSENT,
            "empty FULL commits in one frame");
        sent.clear();
        session.publish(Map.of(), sent::add);
        check(sent.isEmpty(), "empty DELTA suppressed");
        var before = catalog(0, 129);
        session.publish(before, sent::add);
        check(sent.size() == 2, "129 changes span two frames");
        var first = encode(sent.get(0));
        check(first.getLong(0) == 2L && first.getInt(8) == 0 && first.getUnsignedByte(14) == 128,
            "suppressed delta spends no transfer id");
        check(receiver.accept(decode(first)) && receiver.permission(entry(0)) == Permission.ABSENT,
            "partial DELTA leaves committed view intact");
        check(receiver.accept(roundTrip(sent.get(1))) && receiver.permission(entry(0)) == Permission.ALLOWED,
            "last frame publishes additions");
        sent.clear();
        before.clear();
        session.publish(Map.of(MODEL, false, HASH, true), sent::add);
        check(sent.size() == 2 && receiver.accept(roundTrip(sent.get(0)))
            && receiver.permission(entry(0)) == Permission.ALLOWED, "snapshot baseline and removals are atomic");
        check(receiver.accept(roundTrip(sent.get(1))) && receiver.permission(entry(0)) == Permission.ABSENT
            && receiver.permission(MODEL) == Permission.DENIED && receiver.permission(HASH) == Permission.ALLOWED,
            "hash, named and removed permissions are distinct");
        var full = RuntimePermissionPublication.fragments(null, catalog(0, 129), 1);
        var fresh = new Receiver();
        check(fresh.accept(roundTrip(full.get(0))) && fresh.permission(entry(0)) == Permission.PENDING,
            "partial FULL leaves permission pending");
        check(fresh.accept(roundTrip(full.get(1))) && fresh.permission(entry(128)) == Permission.ALLOWED,
            "FULL complete");
        check(fresh.accept(decode(change(Long.MIN_VALUE, 0, false, true, MODEL, 1))),
            "transfer comparison is unsigned");
        reject(fresh, change(Long.MAX_VALUE, 0, false, true, MODEL, 0), "unsigned transfer rollback");
    }

    private static void checkActivePermissions() {
        var session = new ModelSession();
        var locked = new ResourceLocation("ysmu", "example");
        var restricted = Set.of(locked.getResourcePath());
        var empty = Set.<String>of();
        check(session.negotiate(false), "active permission session");
        check(!session.updateContentPolicy(restricted, empty, true), "login already requests both indexes");
        check(session.updateContentPolicy(restricted, restricted, true), "new strict grant requires asset refresh");
        check(!session.updateContentPolicy(restricted, restricted, true), "identical grants keep the installed catalog");
        check(session.updateContentPolicy(restricted, empty, true), "strict revocation withdraws previous content");
        check(session.updateContentPolicy(restricted, empty, false), "disabling strict policy restores viewing");
        check(!session.updateContentPolicy(restricted, restricted, false), "selection-only grant needs no refresh");
        var local = new ModelSession();
        local.negotiate(true);
        check(!local.updateContentPolicy(restricted, empty, true)
            && !local.updateContentPolicy(restricted, restricted, true), "DECLINE never refreshes server indexes");
        var buffer = Unpooled.buffer();
        try {
            var message = new S2CModelGrants(restricted, empty, true);
            message.toBytes(buffer);
            var read = new S2CModelGrants();
            read.fromBytes(buffer);
            check(read.isValid() && read.isStrict(), "strict runtime policy survives the wire");
            ClientModelAccess.update(read.getRestrictedIds(), read.getGrantedIds(), read.isStrict());
            Object denied = ClientModelAccess.snapshot();
            check(ClientModelAccess.needsAuth(locked) && !ClientModelAccess.permitsRuntimeContent(locked),
                "strict content locked");
            check(!ClientModelAccess.permitsRuntimeContent(new ResourceLocation("ysmu", "example/main"))
                && !ClientModelAccess.permitsRuntimeContent(new ResourceLocation("ysmu", "example/arm"))
                && ClientModelAccess.permitsRuntimeContent(new ResourceLocation("ysmu", "other/main")),
                "all sub-targets inherit the owner's policy without affecting other owners");
            ClientModelAccess.update(restricted, restricted, true);
            check(ClientModelAccess.snapshot() != denied && !ClientModelAccess.needsAuth(locked)
                && ClientModelAccess.permitsRuntimeContent(locked), "grant changes browser and runtime together");
            ClientModelAccess.update(restricted, empty, false);
            check(ClientModelAccess.needsAuth(locked) && ClientModelAccess.permitsRuntimeContent(locked),
                "selection and runtime access differ when strict policy is disabled");
            message.toBytes(buffer.clear());
            buffer.setByte(buffer.writerIndex() - 1, 2);
            read.fromBytes(buffer);
            check(!read.isValid(), "malformed strict policy cannot unlock");
            message.toBytes(buffer.clear());
            buffer.writerIndex(buffer.writerIndex() - 1);
            read.fromBytes(buffer);
            check(!read.isValid(), "missing strict policy cannot unlock");
        } finally {
            buffer.release();
            ClientModelAccess.clear();
        }
        check(ClientModelAccess.snapshot() == null && ClientModelAccess.permitsRuntimeContent(locked),
            "disconnect clears remote permissions");
    }

    private static void checkLimits() {
        int limit = RuntimePermissionPublication.MAX_MODELS;
        var before = catalog(0, limit);
        var after = catalog(limit, limit);
        var full = RuntimePermissionPublication.fragments(null, before, 1);
        var delta = RuntimePermissionPublication.fragments(before, after, 2);
        check(full.size() == 128 && delta.size() == 256, "additions and removals have separate limits");
        var receiver = new Receiver();
        for (var message : full) check(receiver.accept(roundTrip(message)), "maximum FULL");
        for (var message : delta) check(receiver.accept(roundTrip(message)), "maximum DELTA");
        check(receiver.permission(entry(0)) == Permission.ABSENT && receiver.permission(entry(limit)) == Permission.ALLOWED,
            "full replacement at the limit");
        reject(receiver, change(3, 0, false, true, MODEL, 1), "merged catalog above limit");
        before.put(MODEL, true);
        try {
            RuntimePermissionPublication.fragments(null, before, 1);
            throw new AssertionError("excessive catalog accepted");
        } catch (IllegalArgumentException expected) {
            passed++;
        }
        var longest = new HashMap<ModelId, Boolean>();
        for (int i = 0; i < 128; i++) {
            String family = "x".repeat(32) + "/" + "y".repeat(32);
            String version = "1.2.3+" + "a".repeat(122 - Integer.toString(i).length()) + i;
            longest.put(ModelId.parse(family + "@" + version), true);
        }
        var wire = encode(RuntimePermissionPublication.fragments(null, longest, 1).get(0));
        check(wire.readableBytes() == 15 + 128 * (ModelId.MAX_LENGTH + 2) && wire.readableBytes() < 30 * 1024,
            "maximum length ModelIds fit the 1.7.10 frame");
        check(new Receiver().accept(decode(wire)), "maximum length round trip");
    }

    private static void checkMalformed() {
        reject(new Receiver(), change(0, 0, true, true, MODEL, 1), "zero transfer id");
        reject(new Receiver(), change(2, 0, true, true, MODEL, 1), "first transfer must be one");
        reject(new Receiver(), change(1, 0, false, true, MODEL, 1), "first transfer must be FULL");
        reject(new Receiver(), change(1, 1, true, true, MODEL, 1), "sequence must start at zero");
        reject(new Receiver(), change(1, 0, true, true, MODEL, 2), "FULL removal");
        reject(new Receiver(), change(1, 0, true, true, MODEL, 3), "unknown kind");
        reject(new Receiver(), change(1, 0, true, true, MODEL, 1).setByte(12, 2), "invalid flag");
        reject(new Receiver(), change(1, 0, true, true, MODEL, 1).setByte(14, 129), "excessive changes");
        reject(new Receiver(), change(1, 0, true, true, MODEL, 1).setByte(15, 0), "empty id");
        reject(new Receiver(), change(1, 0, true, true, MODEL, 1).setByte(16, 255), "non-ASCII id");
        reject(new Receiver(), change(1, 0, true, true, MODEL, 1).writeByte(0), "trailing bytes");
        reject(new Receiver(), change(1, 0, true, true, MODEL, 1).writerIndex(16), "truncated entry");
        reject(new Receiver(), Unpooled.buffer().writeLong(1), "truncated header");
        reject(started(false), change(1, 2, true, true, HASH, 1), "skipped sequence");
        reject(started(false), change(2, 1, true, true, HASH, 1), "interleaved transfers");
        reject(started(false), change(1, 1, false, true, HASH, 1), "changed transfer kind");
        reject(started(false), change(1, 1, true, true, MODEL, 0), "duplicate id across frames");
        reject(started(true), change(1, 0, false, true, HASH, 1), "transfer replay");
        reject(started(true), change(2, 0, true, true, HASH, 1), "second FULL");
        reject(started(true), change(2, 0, false, true, HASH, 2), "unknown removal");
        reject(started(true), change(2, 0, false, true, HASH, 1).setByte(14, 0).writerIndex(15), "empty DELTA");
        var pending = started(true);
        check(pending.accept(decode(change(2, 0, false, false, MODEL, 2))), "removal pending");
        reject(pending, change(2, 1, false, true, MODEL, 1), "remove and add same id");
    }

    private static void checkWorldUses() {
        var receiver = new Receiver();
        var use = new WorldUse();
        check(!use.permits(receiver, MODEL), "pending cannot acquire");
        check(receiver.accept(decode(change(1, 0, true, true, MODEL, 1))) && use.permits(receiver, MODEL),
            "permission allows acquisition");
        use.installed();
        var uninstalled = new WorldUse();
        check(uninstalled.permits(receiver, MODEL), "permitted but not installed");
        check(receiver.accept(decode(change(2, 0, false, true, MODEL, 2))) && use.permits(receiver, MODEL)
            && !uninstalled.permits(receiver, MODEL) && !new WorldUse().permits(receiver, MODEL),
            "removal preserves only installed use");
        check(receiver.accept(decode(change(3, 0, false, true, MODEL, 0)))
            && receiver.accept(decode(change(4, 0, false, true, MODEL, 1))) && !use.permits(receiver, MODEL),
            "reauthorization does not resurrect a revoked use");
        check(use.permits(receiver, MODEL), "new acquisition after retirement");
        use.installed();
        check(receiver.accept(decode(change(5, 0, false, true, MODEL, 0)))
            && receiver.accept(decode(change(6, 0, false, true, MODEL, 2))) && !use.permits(receiver, MODEL)
            && !use.permits(receiver, MODEL), "removal cannot erase a previous denial");
        var replacement = started(true);
        check(use.permits(replacement, MODEL), "new connection has its own view");
        use.installed();
        check(!use.permits(new Receiver(), MODEL), "installation cannot cross connections");
        replacement.retire();
        check(!use.permits(replacement, MODEL), "closed publication denies every use");
    }

    private static Receiver started(boolean complete) {
        var receiver = new Receiver();
        check(receiver.accept(decode(change(1, 0, true, complete, MODEL, 1))), "valid initial frame");
        return receiver;
    }

    private static void reject(Receiver receiver, ByteBuf wire, String label) {
        check(!receiver.accept(decode(wire)) && receiver.permission(MODEL) == Permission.DENIED
            && !receiver.accept(decode(change(1, 0, true, true, MODEL, 1))), label);
    }

    private static ByteBuf change(long id, int sequence, boolean full, boolean last, ModelId model, int kind) {
        var bytes = model.bytes();
        return Unpooled.buffer().writeLong(id).writeInt(sequence).writeBoolean(full).writeBoolean(last)
            .writeByte(1).writeByte(bytes.length).writeBytes(bytes).writeByte(kind);
    }

    private static ModelId entry(int index) {
        return ModelId.parse("local/entry_" + index);
    }

    private static Map<ModelId, Boolean> catalog(int start, int count) {
        var entries = new HashMap<ModelId, Boolean>();
        for (int i = start; i < start + count; i++) entries.put(entry(i), true);
        return entries;
    }

    private static ByteBuf encode(RuntimePermissionPublication message) {
        var bytes = Unpooled.buffer();
        message.toBytes(bytes);
        return bytes;
    }

    private static RuntimePermissionPublication decode(ByteBuf bytes) {
        try {
            var message = new RuntimePermissionPublication();
            message.fromBytes(bytes);
            return message;
        } finally {
            bytes.release();
        }
    }

    private static RuntimePermissionPublication roundTrip(RuntimePermissionPublication message) {
        return decode(encode(message));
    }

    private static void check(boolean valid, String label) {
        if (!valid) throw new AssertionError(label);
        passed++;
    }
}
