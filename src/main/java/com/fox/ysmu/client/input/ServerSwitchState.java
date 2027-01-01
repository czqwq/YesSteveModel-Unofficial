package com.fox.ysmu.client.input;

import java.util.Collections;
import java.util.Set;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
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
 * sessionConnection ties those flags to their connection. The accepted reply also identifies a remote channel when the
 * integrated transport has not emitted a registration event. An explicit UNREGISTER always takes precedence.
 */
@EventBusSubscriber(side = Side.CLIENT)
public final class ServerSwitchState {

    // FML's REGISTER/UNREGISTER event is per connection, like upstream CHANNEL.isRemotePresent().
    // Host: ChannelRegistrationHandler.java:20-29; upstream network/NetworkHandler.java:isRemoteChannelPresent.
    private static final AttributeKey<Boolean> REMOTE_CHANNEL = new AttributeKey<>("ysmu:remote_channel");
    // ClientModelSession.java:65-87. Freeze the requested mode on the connection, including across world changes.
    private static final AttributeKey<Config.SessionMode> SESSION_MODE = new AttributeKey<>("ysmu:session_mode");

    // ClientModelSession.java:65-71,109-121,256-271,496-512,529-539. Only a remote AUTO connection has a
    // catalog state. ACCEPTED is NEGOTIATING with an admitted player session, before the first full offer.
    private enum CatalogState {
        NEGOTIATING,
        ACCEPTED,
        ACTIVE,
        INTRINSIC_DEFAULT_ONLY
    }

    private static final AttributeKey<CatalogState> CATALOG_STATE = new AttributeKey<>("ysmu:catalog_state");
    private static final AttributeKey<RuntimePermissionPublication.Receiver> PERMISSIONS = new AttributeKey<>(
        "ysmu:runtime_permissions");

    /** ClientModelService.java:365-381,614-618. LOCAL and negotiating connections also own their teardown. */
    private static volatile NetworkManager sessionConnection;

    /**
     * The server's roaming-sync switch, as delivered for {@link #sessionConnection}. Default {@code true}: a server
     * that
     * never answered has no roaming state to sync, and the "no remote channel" gate already stops the reporter.
     */
    private static volatile boolean roamingSyncEnabled = true;

    /** The server's model-selection policy for {@link #sessionConnection}. */
    private static volatile boolean canSwitchModel = true;
    private static volatile Set<String> hiddenPaths = Collections.emptySet();

    private ServerSwitchState() {}

    /** Returns the previous owner only when a new connection replaces one whose logout is still pending. */
    @Nullable
    public static synchronized NetworkManager beginConnection(NetworkManager connection) {
        var previous = sessionConnection;
        if (previous == connection) return null;
        reset();
        var channel = connection.channel();
        channel.attr(SESSION_MODE)
            .setIfAbsent(Config.SESSION_MODE);
        if (channel.attr(SESSION_MODE)
            .get() == Config.SessionMode.LOCAL)
            channel.attr(PERMISSIONS)
                .setIfAbsent(new RuntimePermissionPublication.Receiver());
        sessionConnection = connection;
        // FML can deliver REGISTER before ClientConnectedToServerEvent. Both can run on Netty, so only
        // the client FIFO (or the join event, if earlier) may withdraw the previous render tables.
        if (isNegotiating()) DeferredWork.client(() -> beginCatalogNegotiation(connection));
        return previous;
    }

    private static boolean receivedFor(@Nullable NetworkManager connection) {
        if (connection == null || connection != sessionConnection) return false;
        var state = connection.channel()
            .attr(CATALOG_STATE)
            .get();
        return state != null && state != CatalogState.NEGOTIATING;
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

    /** Gate both 1.7 download channels, including cache hits, on one accepted default animation table. */
    public static boolean acceptsCatalog(@Nullable NetworkManager connection) {
        if (!acceptsPlayerState(connection)) return false;
        var state = connection.channel()
            .attr(CATALOG_STATE)
            .get();
        return state == CatalogState.ACCEPTED || state == CatalogState.ACTIVE;
    }

    /**
     * ClientModelSession.java:65-71,529-539. On the client thread, before the first AUTO hello, replace
     * the previous projection with the intrinsic model. A world change keeps the same connection and state.
     */
    public static synchronized void beginCatalogNegotiation(NetworkManager connection) {
        if (connection == null || connection != sessionConnection || !negotiating(connection)) return;
        if (connection.channel()
            .attr(CATALOG_STATE)
            .setIfAbsent(CatalogState.NEGOTIATING) == null) ClientModelManager.beginRemoteCatalog();
    }

    // ClientModelSession.java:255-280,302-312. The server may finish scanning long after its hello.
    // On 1.7 both transports share the first RequestSyncModel as the publication boundary.
    public static void acceptCatalogPublication(NetworkManager connection) {
        if (connection == sessionConnection && connection != null) connection.channel()
            .attr(CATALOG_STATE)
            .compareAndSet(CatalogState.ACCEPTED, CatalogState.ACTIVE);
    }

    public static boolean isNegotiating() {
        var connection = sessionConnection;
        return connection != null && negotiating(connection);
    }

    private static boolean negotiating(NetworkManager connection) {
        if (!connection.isChannelOpen() || explicitLocal(connection) || !isRemoteChannelPresent(connection))
            return false;
        var state = connection.channel()
            .attr(CATALOG_STATE)
            .get();
        return state == null || state == CatalogState.NEGOTIATING || state == CatalogState.ACCEPTED;
    }

    /** ClientModelSession.java:529-539. Neither negotiating nor rejected sessions expose ordinary models. */
    public static boolean isIntrinsicDefaultOnly() {
        var connection = sessionConnection;
        return connection != null && connection.isChannelOpen()
            && (connection.channel()
                .attr(CATALOG_STATE)
                .get() == CatalogState.INTRINSIC_DEFAULT_ONLY || negotiating(connection));
    }

    /** ClientModelSession.java:496-512 keeps the admitted player-state session alive after a catalog rejection. */
    public static boolean acceptsPlayerState(@Nullable NetworkManager connection) {
        return receivedFor(connection) && connection == currentConnection()
            && connection.isChannelOpen()
            && !explicitLocal(connection)
            && isRemoteChannelPresent(connection);
    }

    /**
     * ClientNetworkIngress.java:100-125 and ClientSessionScope.java:169-174. The server sends the AUTO
     * configuration before the first player snapshot. Drain both on the same client FIFO and check the
     * originating connection there, even when the snapshot arrived before the client processed the hello.
     */
    public static void submitPlayerState(NetworkManager connection, Runnable apply) {
        DeferredWork.client(() -> { if (acceptsPlayerState(connection)) apply.run(); });
    }

    public static void acceptRuntimePermissions(NetworkManager connection, RuntimePermissionPublication packet) {
        if (connection != sessionConnection || connection != currentConnection()
            || !connection.isChannelOpen()
            || !explicitLocal(connection)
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
        if (connection == null || connection != sessionConnection || connection != currentConnection()) return;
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
        var connection = currentConnection();
        // ClientModelSession.java:155-166. Pending and intrinsic-default-only sessions have no ordinary
        // server model authority. An empty grant view after retirement cannot grant a vehicle or projectile.
        if (!explicitLocal(connection)) {
            return acceptsPlayerState(connection) && connection.channel()
                .attr(CATALOG_STATE)
                .get() == CatalogState.ACTIVE && ClientModelAccess.permitsRuntimeContent(serverPath) ? serverPath
                    : null;
        }
        if (connection == null || connection != sessionConnection
            || !connection.isChannelOpen()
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
            var connection = event.manager;
            var channel = connection.channel();
            var present = channel.attr(REMOTE_CHANNEL);
            // ClientModelSession.java:550-560. The 1.7 server closes ModelSession on UNREGISTER.
            // A second registration on that physical connection cannot restart the retired publication.
            if ("REGISTER".equals(event.operation)) {
                if (present.setIfAbsent(true) == null && connection == sessionConnection && negotiating(connection))
                    DeferredWork.client(() -> beginCatalogNegotiation(connection));
                return;
            }
            if (!"UNREGISTER".equals(event.operation) || Boolean.FALSE.equals(present.getAndSet(false))) return;
            // FML can post this on the network thread. World uses and catalog retirement belong to the client.
            var receiver = channel.attr(PERMISSIONS)
                .get();
            if (receiver != null) DeferredWork.client(receiver::retire);
            else DeferredWork.client(() -> {
                if (connection != sessionConnection) return;
                var state = channel.attr(CATALOG_STATE);
                if (state.compareAndSet(CatalogState.ACTIVE, null) || state.compareAndSet(CatalogState.ACCEPTED, null))
                    ClientModelManager.retireRemoteCatalog();
            });
        }
    }

    private static NetworkManager currentConnection() {
        Minecraft mc = Minecraft.getMinecraft();
        var handler = mc == null ? null : mc.getNetHandler();
        return handler == null ? null : handler.getNetworkManager();
    }

    /**
     * Records the server's answer. Called on the client thread from
     * {@link com.fox.ysmu.network.message.S2CServerConfig.Handler}, using this client's current NetworkManager.
     *
     * @param canSwitchModel     upstream {@code ServerConfig.CAN_SWITCH_MODEL}
     * @param roamingSyncEnabled upstream's "roaming is part of the report policy" bit
     *                           ({@code ServerHello.sync_roaming} = {@code !LOW_BANDWIDTH_USAGE})
     */
    public static synchronized void accept(NetworkManager connection, boolean canSwitchModel,
        boolean roamingSyncEnabled, Set<String> hiddenPaths, boolean matchingAnimations) {
        if (connection == null || connection != sessionConnection
            || connection != currentConnection()
            || !connection.isChannelOpen()
            || explicitLocal(connection)
            || Boolean.FALSE.equals(
                connection.channel()
                    .attr(REMOTE_CHANNEL)
                    .get())) {
            return;
        }
        ServerSwitchState.canSwitchModel = canSwitchModel;
        ServerSwitchState.roamingSyncEnabled = roamingSyncEnabled;
        // A hello can itself establish remote presence on transports which never posted REGISTER.
        boolean firstContact = connection.channel()
            .attr(CATALOG_STATE)
            .get() == null;
        if (!recordAnimationContract(connection, matchingAnimations)) return;
        if (firstContact && matchingAnimations) ClientModelManager.beginRemoteCatalog();
        ServerSwitchState.hiddenPaths = matchingAnimations ? Set.copyOf(hiddenPaths) : Collections.emptySet();
        if (!matchingAnimations) {
            ysmu.LOG.warn("Rejecting remote YSM catalog: missing or mismatched default animation table");
            ClientModelManager.retireRemoteCatalog();
            var player = Minecraft.getMinecraft().thePlayer;
            if (player != null) player
                .addChatMessage(new ChatComponentTranslation("message.yes_steve_model.client.catalog_delta_invalid"));
        }
    }

    // A later /ysm ping also returns the hello. ClientSessionScope.java:103-134,200-210 retires the
    // catalog once and never reactivates it on the same connection after an invalid publication.
    private static boolean recordAnimationContract(NetworkManager connection, boolean matchingAnimations) {
        if (connection != sessionConnection) return false;
        var state = connection.channel()
            .attr(CATALOG_STATE);
        if (state.get() == CatalogState.INTRINSIC_DEFAULT_ONLY) return false;
        if (!matchingAnimations) state.set(CatalogState.INTRINSIC_DEFAULT_ONLY);
        else if (state.get() != CatalogState.ACTIVE) state.set(CatalogState.ACCEPTED);
        return true;
    }

    /** PlayerModelScreen.java:76-82 receives the remote configuration only while its channel is present. */
    public static Set<String> hiddenModelPaths() {
        return acceptsCatalog(currentConnection()) ? hiddenPaths : Collections.emptySet();
    }

    /**
     * Returns the current connection's server policy. Remote values are never copied into the local configuration,
     * which is also the integrated server's authoritative configuration in single-player.
     */
    public static boolean canSwitchModel() {
        NetworkManager connection = currentConnection();
        return !receivedFor(connection) || canSwitchModel;
    }

    /** Whether the model picker should route to settings for the active, non-local selection session. */
    public static boolean isModelSwitchBlocked() {
        return !explicitLocal() && isServerModelSwitchBlocked();
    }

    /** Preserve the remote permission gate for actions which are always submitted to the server, such as animations. */
    public static boolean isServerModelSwitchBlocked() {
        return !explicitLocal() && isRemoteChannelPresent() && !canSwitchModel();
    }

    /** ClientModelService.java:614-618. A late logout must never dispose a replacement session. */
    public static synchronized boolean disconnect(NetworkManager connection) {
        if (connection == null || connection != sessionConnection) return false;
        reset();
        return true;
    }

    private static void reset() {
        sessionConnection = null;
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
        return registered != null ? registered : receivedFor(connection) || connection.isLocalChannel();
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
        return !receivedFor(connection) || roamingSyncEnabled;
    }
}
