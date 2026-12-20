package com.fox.ysmu.client.input;

import java.util.Collections;
import java.util.Set;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.RuntimePermissionPublication;
import com.fox.ysmu.network.RuntimePermissionPublication.WorldUse;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.ysmu;
import com.gtnewhorizon.gtnhlib.eventbus.EventBusSubscriber;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.network.FMLNetworkEvent;
import cpw.mods.fml.relauncher.Side;
import io.netty.util.AttributeKey;

/**
 * The client's copy of the settings upstream reads for its model screens and its roaming report policy:
 * whether a remote YSM channel is present, the server's {@code CanSwitchModel} value, and the server's roaming-sync
 * switch (upstream {@code ServerConfig.LOW_BANDWIDTH_USAGE}, delivered in {@code ServerHello.sync_roaming}).
 *
 * <h3>The upstream expressions this class serves</h3>
 * <ul>
 * <li>{@code client/input/PlayerModelScreenKey.java:41-44} - with a remote channel present and switching disabled,
 * the model-screen key opens {@code ConfigScreen} instead of {@code PlayerModelScreen};</li>
 * <li>{@code client/input/AnimationRouletteKey.java:45-46} - the roulette is allowed when there is no remote channel
 * <em>or</em> switching is allowed.</li>
 * <li>{@code network/forge/SessionProtocolHandler.java:63-75} - the client learns whether roaming is part of its report
 * policy from the server's {@code ServerHello.sync_roaming}, which the server derives from the server-side
 * {@code ServerConfig.LOW_BANDWIDTH_USAGE} ({@code config/ServerConfig.java:63};
 * {@code PlayerStateReportPolicy.java:23-28}). The port carries that roaming bit in
 * {@link com.fox.ysmu.network.message.S2CServerConfig} (review RB-6).</li>
 * </ul>
 * Those read {@code NetworkHandler.isRemoteChannelPresent()}, which on 1.20 is {@code CHANNEL.isRemotePresent(...)} -
 * a per-connection query of whether the other side registered the mod's channel. The server's switch policy is kept
 * separately in this class because 1.7.10 has no Forge server-config sync and client config is shared with the
 * integrated server.
 *
 * <h3>1.7.10 connection facts</h3>
 * FML does exchange channel registrations: ChannelRegistrationHandler.java:20-29 fires
 * CustomPacketRegistrationEvent on the FML bus. Its NetworkManager identifies the connection, and the channel's
 * attribute stores the registration fact with that same lifetime. This mirrors upstream
 * network/NetworkHandler.java:isRemoteChannelPresent without waiting for the mod's configuration reply.
 * Dimension changes and respawns replace WorldClient but keep NetworkManager, so they cannot temporarily select
 * the local-only settings path. A different connection has a different channel and never inherits registration.
 *
 * Configuration has no automatic server sync on 1.7.10, so S2CServerConfig still carries the two policy flags;
 * receivedFor ties those flags to their connection. The accepted reply also identifies a remote channel when the
 * integrated transport has not emitted a registration event. An explicit UNREGISTER always takes precedence.
 */
@EventBusSubscriber(side = Side.CLIENT)
public final class ServerSwitchState {

    // FML's REGISTER/UNREGISTER event is per connection, like upstream CHANNEL.isRemotePresent().
    // Host: ChannelRegistrationHandler.java:20-29; upstream network/NetworkHandler.java:isRemoteChannelPresent.
    private static final AttributeKey<Boolean> REMOTE_CHANNEL = new AttributeKey<>("ysmu:remote_channel");
    // ClientModelSession.java:65-87. Freeze the requested mode on the connection, including across world changes.
    private static final AttributeKey<Config.SessionMode> SESSION_MODE = new AttributeKey<>("ysmu:session_mode");
    private static final AttributeKey<RuntimePermissionPublication.Receiver> PERMISSIONS = new AttributeKey<>(
        "ysmu:runtime_permissions");

    /**
     * The connection the last {@link com.fox.ysmu.network.message.S2CServerConfig} reply arrived for, or {@code null}
     * when
     * no server has answered for the current connection.
     */
    private static volatile NetworkManager receivedFor;

    /**
     * The server's roaming-sync switch, as delivered for {@link #receivedFor}. Default {@code true}: a server that
     * never answered has no roaming state to sync, and the "no remote channel" gate already stops the reporter.
     */
    private static volatile boolean roamingSyncEnabled = true;

    /** The server's model-selection policy, scoped to the connection that supplied {@link #receivedFor}. */
    private static volatile boolean canSwitchModel = true;
    private static volatile Set<String> hiddenPaths = Collections.emptySet();

    private ServerSwitchState() {}

    public static void beginConnection(NetworkManager connection) {
        var channel = connection.channel();
        channel.attr(SESSION_MODE)
            .setIfAbsent(Config.SESSION_MODE);
        if (channel.attr(SESSION_MODE)
            .get() == Config.SessionMode.LOCAL)
            channel.attr(PERMISSIONS)
                .setIfAbsent(new RuntimePermissionPublication.Receiver());
    }

    public static boolean explicitLocal() {
        return explicitLocal(currentConnection());
    }

    public static boolean explicitLocal(@Nullable NetworkManager connection) {
        var mode = connection == null ? null
            : connection.channel()
                .attr(SESSION_MODE)
                .get();
        return (mode == null ? Config.SESSION_MODE : mode) == Config.SessionMode.LOCAL;
    }

    /** Both 1.7 download channels and all server-player business reports belong to this exact AUTO connection. */
    public static boolean acceptsCatalog(@Nullable NetworkManager connection) {
        return connection != null && connection == currentConnection()
            && connection.isChannelOpen()
            && !explicitLocal(connection)
            && isRemoteChannelPresent(connection);
    }

    public static void acceptRuntimePermissions(NetworkManager connection, RuntimePermissionPublication packet) {
        if (connection != currentConnection() || !connection.isChannelOpen()
            || !explicitLocal()
            || Boolean.FALSE.equals(
                connection.channel()
                    .attr(REMOTE_CHANNEL)
                    .get()))
            return;
        var receiver = connection.channel()
            .attr(PERMISSIONS)
            .get();
        if (receiver != null && !receiver.accept(packet))
            ysmu.LOG.warn("Invalid YSM runtime permissions, retiring server-assigned model use");
    }

    public static void retireRuntimePermissions(NetworkManager connection) {
        if (connection == null || connection != currentConnection()) return;
        var receiver = connection.channel()
            .attr(PERMISSIONS)
            .get();
        if (receiver != null) receiver.retire();
    }

    /**
     * DECLINE receives no remote addresses. Only non-player snapshots can ask for an allowed model in the local
     * catalog by stable id. A missing model must not fall through to a different file at the server's old path.
     * Upstream docs/standards/protocol-v1/README.md:153-159, WorldEntityUpdates.java:135-148.
     */
    @Nullable
    public static ResourceLocation resolveServerModel(@Nullable ResourceLocation serverPath,
        @Nullable String stableModelId, WorldUse use) {
        if (!explicitLocal()) return ClientModelAccess.permitsRuntimeContent(serverPath) ? serverPath : null;
        var connection = currentConnection();
        if (connection == null || !connection.isChannelOpen()
            || stableModelId == null
            || stableModelId.isEmpty()
            || Boolean.FALSE.equals(
                connection.channel()
                    .attr(REMOTE_CHANNEL)
                    .get()))
            return null;
        var receiver = connection.channel()
            .attr(PERMISSIONS)
            .get();
        if (receiver == null) return null;
        final ModelId id;
        try {
            id = ModelId.parse(stableModelId);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        return use.permits(receiver, id) ? ModelIdentities.resolve(stableModelId) : null;
    }

    @SubscribeEvent
    public static void onChannelRegistration(FMLNetworkEvent.CustomPacketRegistrationEvent<?> event) {
        if (event.side == Side.CLIENT && event.registrations.contains(NetworkHandler.CHANNEL_NAME)) {
            var channel = event.manager.channel();
            boolean registered = "REGISTER".equals(event.operation);
            channel.attr(REMOTE_CHANNEL)
                .set(registered);
            if (!registered) {
                // FML can post this on the network thread. World uses are owned by the client thread.
                var receiver = channel.attr(PERMISSIONS)
                    .get();
                if (receiver != null) DeferredWork.client(receiver::retire);
            }
        }
    }

    private static NetworkManager currentConnection() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc == null || mc.getNetHandler() == null ? null
            : mc.getNetHandler()
                .getNetworkManager();
    }

    /**
     * Records the server's answer. Called on the client thread from
     * {@link com.fox.ysmu.network.message.S2CServerConfig.Handler}, using this client's current NetworkManager.
     *
     * @param canSwitchModel     upstream {@code ServerConfig.CAN_SWITCH_MODEL}
     * @param roamingSyncEnabled upstream's "roaming is part of the report policy" bit
     *                           ({@code ServerHello.sync_roaming} = {@code !LOW_BANDWIDTH_USAGE})
     */
    public static void accept(NetworkManager connection, boolean canSwitchModel, boolean roamingSyncEnabled) {
        accept(connection, canSwitchModel, roamingSyncEnabled, Collections.emptySet());
    }

    public static void accept(NetworkManager connection, boolean canSwitchModel, boolean roamingSyncEnabled,
        Set<String> hiddenPaths) {
        if (connection == null || connection != currentConnection() || explicitLocal()) {
            return;
        }
        receivedFor = connection;
        ServerSwitchState.canSwitchModel = canSwitchModel;
        ServerSwitchState.roamingSyncEnabled = roamingSyncEnabled;
        ServerSwitchState.hiddenPaths = Set.copyOf(hiddenPaths);
    }

    /** PlayerModelScreen.java:76-82 receives the remote configuration only while its channel is present. */
    public static Set<String> hiddenModelPaths() {
        return receivedFor != null && receivedFor == currentConnection() && isRemoteChannelPresent() ? hiddenPaths
            : Collections.emptySet();
    }

    /**
     * Returns the current connection's server policy. Remote values are never copied into the local configuration,
     * which is also the integrated server's authoritative configuration in single-player.
     */
    public static boolean canSwitchModel() {
        NetworkManager connection = currentConnection();
        return connection == null || connection != receivedFor || canSwitchModel;
    }

    /** Whether the model picker should route to settings for the active, non-local selection session. */
    public static boolean isModelSwitchBlocked() {
        return !explicitLocal() && isServerModelSwitchBlocked();
    }

    /** Preserve the remote permission gate for actions which are always submitted to the server, such as animations. */
    public static boolean isServerModelSwitchBlocked() {
        return !explicitLocal() && isRemoteChannelPresent() && !canSwitchModel();
    }

    /** Retire connection-scoped server policy when that connection closes. */
    public static void reset() {
        receivedFor = null;
        hiddenPaths = Collections.emptySet();
        canSwitchModel = true;
        roamingSyncEnabled = true;
    }

    /**
     * The port's {@code NetworkHandler.isRemoteChannelPresent()}: true when the server this client is currently
     * attached to registered the YSMU channel (or answered the mod handshake).
     */
    public static boolean isRemoteChannelPresent() {
        return isRemoteChannelPresent(currentConnection());
    }

    public static boolean isRemoteChannelPresent(@Nullable NetworkManager connection) {
        if (connection == null) {
            return false;
        }
        Boolean registered = connection.channel()
            .attr(REMOTE_CHANNEL)
            .get();
        return registered != null ? registered : connection == receivedFor || connection.isLocalChannel();
    }

    /**
     * The port's {@code ServerHello.sync_roaming} bit: whether the server wants roaming reports from this connection.
     * <p>
     * Reads {@code true} when no answer has arrived for the current connection (default), so the value of a previous
     * server
     * is never consulted and the immutable default is the permissive one - the "no remote channel" gate already keeps
     * the reporter quiet in that window. Upstream's reader is
     * {@code network/forge/SessionProtocolHandler.java:63-75} / {@code PlayerStateReportPolicy.java:23-28}; this is the
     * 1.7.10 carrier for the same server-side {@code LOW_BANDWIDTH_USAGE} value (review RB-6).
     */
    public static boolean isRoamingSyncEnabled() {
        NetworkManager connection = currentConnection();
        return connection == null || connection != receivedFor || roamingSyncEnabled;
    }
}
