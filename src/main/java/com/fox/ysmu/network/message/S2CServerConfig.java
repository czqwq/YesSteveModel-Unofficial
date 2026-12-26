package com.fox.ysmu.network.message;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import net.minecraft.network.NetworkManager;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * Server-side selection, reporting and catalog display settings for this connection.
 * <ul>
 * <li>{@link Config#CAN_SWITCH_MODEL} - the server's switch flag, retained by the client in
 * {@code ServerSwitchState} for the model-screen key, roulette, and selection owner
 * ({@code client/input/PlayerModelScreenKey.java:41-44}, {@code client/input/AnimationRouletteKey.java:45-46});</li>
 * <li>{@link Config#LOW_BANDWIDTH_USAGE} - the server's roaming-report switch. Upstream registers
 * {@code ServerConfig.LOW_BANDWIDTH_USAGE} as a {@code ModConfig.Type.SERVER}
 * ({@code tmp/YesSteveModel-dev-1.20/.../config/ServerConfig.java:63}) and the client learns it from
 * {@code ServerHello.sync_roaming} ({@code network/forge/SessionProtocolHandler.java:63-75}); the client-side reporter
 * then skips the roaming segment. 1.7.10 has neither a server config sync nor a session hello, so this packet carries
 * the same fact (inverted: {@code roamingSyncEnabled == !LOW_BANDWIDTH_USAGE}). Review RB-6
 * ({@code .agent/phase78-review.md}): before this field the port let the <em>client's own</em> config file stop
 * roaming persistence, which is the wrong side of the wire.</li>
 * <li>{@link Config#CLIENT_NOT_DISPLAY_MODEL_PATHS} from ServerConfig.java:48-50, compared by exact
 * published path only in the picker (CatalogBrowserState.java:92-107).</li>
 * </ul>
 *
 * <h3>Wire layout</h3>
 * Protocol 19 sends two flags, a count and length-prefixed UTF-8 paths, then the current default animation
 * table. This is the shared AUTO publication before 1.7 starts either legacy or OpenYSM transfers. A LOCAL
 * connection only receives runtime permissions. Upstream SessionCollectionPublication.java:64-100,204-206.
 *
 * <h3>What upstream this stands in for</h3>
 * Upstream has no such packet, and that is the point: it registers {@code ServerConfig} as
 * {@code ModConfig.Type.SERVER}
 * ({@code tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/YesSteveModel.java:54})
 * and Forge ships the server config file to each client on login, which is why
 * {@code client/input/PlayerModelScreenKey.java:41} and {@code client/input/AnimationRouletteKey.java:46} can read a
 * <em>server</em> value locally. 1.7.10's {@code Configuration} has no exchange of any kind, so the port's minimal
 * slice of that mechanism is this packet: the flags those consumers read, sent at the same moment Forge's
 * config sync happens (login), and retained in {@code ServerSwitchState} for that connection rather than written into
 * {@link Config#CAN_SWITCH_MODEL}. This keeps the local or integrated server's configuration intact. The transport is
 * port-specific (1.7.10 only); the behaviour it carries is upstream's exactly.
 *
 * <h3>Why the handshake answers it</h3>
 * {@link HandshakeMessage} is the client's one "I run YSMU and speak this wire format" statement, sent once per join
 * ({@code client/ClientEventHandler.onClientPlayerJoinWorld:234}) and once more after every world load or dimension
 * change, because both create a fresh local player entity. A matching handshake therefore also means "a YSMU peer is
 * on the other end of this connection", which is the port's stand-in for upstream's
 * {@code NetworkHandler.isRemoteChannelPresent()} - see {@code client/input/ServerSwitchState}.
 */
public class S2CServerConfig implements IMessage {

    private boolean matchingAnimations;
    private boolean canSwitchModel = true;
    /** {@code true} = the server allows roaming reports ({@code !ServerConfig.LOW_BANDWIDTH_USAGE}). */
    private boolean roamingSyncEnabled = true;
    private Set<String> hiddenPaths = Collections.emptySet();

    public S2CServerConfig() {}

    /** 旧构造器（phase78 评审 RB-6 之前的唯一字段）；roaming 按上游默认允许。 */
    public S2CServerConfig(boolean canSwitchModel) {
        this(canSwitchModel, true);
    }

    public S2CServerConfig(boolean canSwitchModel, boolean roamingSyncEnabled) {
        this.canSwitchModel = canSwitchModel;
        this.roamingSyncEnabled = roamingSyncEnabled;
    }

    public S2CServerConfig(boolean canSwitchModel, boolean roamingSyncEnabled, String[] paths) {
        this(canSwitchModel, roamingSyncEnabled);
        Set<String> unique = new LinkedHashSet<>();
        for (String path : paths) {
            if (path != null && !path.isEmpty()) unique.add(path);
        }
        hiddenPaths = Collections.unmodifiableSet(unique);
    }

    public Set<String> hiddenPaths() {
        return hiddenPaths;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        // N-10 (NetworkHandler.java:98-107): a decoder that throws is turned into a disconnect by FML, so a truncated
        // payload is read as the upstream default (true) instead. The second byte is the phase78 addition: a peer that
        // sends only the old one-boolean layout (impossible across the protocol-13 fence, but the rule is soft-fail,
        // not "trust the peer") keeps the default "roaming enabled" rather than losing the switch to false.
        canSwitchModel = !buf.isReadable() || buf.readBoolean();
        roamingSyncEnabled = !buf.isReadable() || buf.readBoolean();
        matchingAnimations = false;
        hiddenPaths = Collections.emptySet();
        if (buf.readableBytes() < Integer.BYTES) return;
        int count = buf.readInt();
        if (count < 0 || count > buf.readableBytes() / (Integer.BYTES + 1)) return;
        Set<String> paths = new LinkedHashSet<>();
        for (int i = 0; i < count; i++) {
            if (buf.readableBytes() < Integer.BYTES) return;
            int length = buf.readInt();
            if (length <= 0 || length > buf.readableBytes()) return;
            paths.add(buf.toString(buf.readerIndex(), length, StandardCharsets.UTF_8));
            buf.skipBytes(length);
        }
        // ClientModelSession.java:256-271. Compare the whole canonical table, including order, names and hashes.
        // Never allocate or iterate using animation lengths or counts supplied by a peer.
        var expected = DefaultAnimationProfile.currentSummary();
        if (!expected.hasRemaining() || buf.readableBytes() != expected.remaining()
            || !expected.equals(buf.nioBuffer())) return;
        buf.skipBytes(expected.remaining());
        matchingAnimations = true;
        hiddenPaths = Collections.unmodifiableSet(paths);
    }

    public boolean hasMatchingAnimations() {
        return matchingAnimations;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeBoolean(this.canSwitchModel);
        buf.writeBoolean(this.roamingSyncEnabled);
        buf.writeInt(hiddenPaths.size());
        for (String path : hiddenPaths) {
            byte[] encoded = path.getBytes(StandardCharsets.UTF_8);
            buf.writeInt(encoded.length);
            buf.writeBytes(encoded);
        }
        buf.writeBytes(DefaultAnimationProfile.currentSummary());
    }

    /**
     * Whether the server allows model switching. The reference declares no getter; this one exists so the
     * payload can be pinned by a round-trip test, the same reason {@code SetWelcomeConfig.isShow()}
     * carries its own.
     */
    public boolean isCanSwitchModel() {
        return this.canSwitchModel;
    }

    /** Whether the server allows roaming reports ({@code !ServerConfig.LOW_BANDWIDTH_USAGE}, review RB-6). */
    public boolean isRoamingSyncEnabled() {
        return this.roamingSyncEnabled;
    }

    public static class Handler implements IMessageHandler<S2CServerConfig, IMessage> {

        @Override
        public IMessage onMessage(S2CServerConfig message, MessageContext ctx) {
            // The server instantiates every registered handler; this one is client-only work.
            if (ctx.side == Side.SERVER) {
                return null;
            }
            try {
                boolean canSwitchModel = message.canSwitchModel;
                boolean roamingSyncEnabled = message.roamingSyncEnabled;
                Set<String> paths = message.hiddenPaths;
                boolean matchingAnimations = message.hasMatchingAnimations();
                NetworkManager connection = ctx.getClientHandler()
                    .getNetworkManager();
                // S2CVersionCheck17, S2CModelGrants and RequestSyncModel share this FIFO.
                DeferredWork.client(
                    () -> ServerSwitchState
                        .accept(connection, canSwitchModel, roamingSyncEnabled, paths, matchingAnimations));
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to handle YSM server-config packet", e);
            }
            return null;
        }
    }
}
