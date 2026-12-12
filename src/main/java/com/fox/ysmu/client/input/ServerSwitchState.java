package com.fox.ysmu.client.input;

import net.minecraft.client.Minecraft;
import net.minecraft.network.NetworkManager;

import com.fox.ysmu.Config;
import com.fox.ysmu.network.NetworkHandler;
import com.gtnewhorizon.gtnhlib.eventbus.EventBusSubscriber;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.network.FMLNetworkEvent;
import cpw.mods.fml.relauncher.Side;
import io.netty.util.AttributeKey;

/**
 * The client's copy of the three facts upstream reads for its model screens and its roaming report policy:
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
 * {@code PlayerStateReportPolicy.java:23-28}). The port cannot read that server config, so the same bit travels in
 * {@link com.fox.ysmu.network.message.S2CServerConfig} (review RB-6).</li>
 * </ul>
 * Those read {@code NetworkHandler.isRemoteChannelPresent()}, which on 1.20 is {@code CHANNEL.isRemotePresent(...)} -
 * a per-connection query of whether the other side registered the mod's channel - plus
 * {@code ServerConfig.CAN_SWITCH_MODEL.get()}, a value Forge synced from the server's config file
 * ({@link Config#CAN_SWITCH_MODEL} carries the same reasoning).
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

    private ServerSwitchState() {}

    @SubscribeEvent
    public static void onChannelRegistration(FMLNetworkEvent.CustomPacketRegistrationEvent<?> event) {
        if (event.side == Side.CLIENT && event.registrations.contains(NetworkHandler.CHANNEL_NAME)) {
            event.manager.channel()
                .attr(REMOTE_CHANNEL)
                .set("REGISTER".equals(event.operation));
        }
    }

    private static NetworkManager currentConnection() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc == null || mc.getNetHandler() == null ? null
            : mc.getNetHandler()
                .getNetworkManager();
    }

    /** Kept for callers that only carry the switch flag; equivalent to {@code accept(canSwitchModel, true)}. */
    public static void accept(boolean canSwitchModel) {
        accept(canSwitchModel, true);
    }

    /**
     * Records the server's answer. Called on the client thread from
     * {@link com.fox.ysmu.network.message.S2CServerConfig.Handler}, using this client's current NetworkManager.
     *
     * @param canSwitchModel     upstream {@code ServerConfig.CAN_SWITCH_MODEL}
     * @param roamingSyncEnabled upstream's "roaming is part of the report policy" bit
     *                           ({@code ServerHello.sync_roaming} = {@code !LOW_BANDWIDTH_USAGE})
     */
    public static void accept(boolean canSwitchModel, boolean roamingSyncEnabled) {
        receivedFor = currentConnection();
        Config.CAN_SWITCH_MODEL = canSwitchModel;
        ServerSwitchState.roamingSyncEnabled = roamingSyncEnabled;
    }

    /**
     * The port's {@code NetworkHandler.isRemoteChannelPresent()}: true when the server this client is currently
     * attached to registered the YSMU channel (or answered the mod handshake).
     */
    public static boolean isRemoteChannelPresent() {
        NetworkManager connection = currentConnection();
        if (connection == null) {
            return false;
        }
        Boolean registered = connection.channel()
            .attr(REMOTE_CHANNEL)
            .get();
        return registered != null ? registered : connection == receivedFor;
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
