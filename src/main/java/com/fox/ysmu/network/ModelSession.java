package com.fox.ysmu.network;

import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import javax.annotation.Nullable;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetworkManager;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.network.sync.OpenYsmAssetChannel;
import com.gtnewhorizon.gtnhlib.eventbus.EventBusSubscriber;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.network.FMLNetworkEvent;
import cpw.mods.fml.relauncher.Side;
import io.netty.util.AttributeKey;

/**
 * Connection-owned negotiation, selection request ordering and DECLINE publication baseline.
 * See model/session/server/ServerModelSession.java:65-129 and network/forge/ModelSessionDelivery.java:122-132.
 * 1.7.10 keeps the NetworkManager when changing worlds or replacing the player, just like Forge's Connection.
 */
@EventBusSubscriber
public final class ModelSession {

    private static final AttributeKey<ModelSession> SESSION = new AttributeKey<>("ysmu:server_model_session");

    private enum State {
        PENDING,
        ACTIVE,
        DECLINED,
        CLOSED
    }

    // SessionProtocolHandler.java:62-73 and ServerModelSession.java:42-59 bind this fact to the offer.
    private final boolean syncRoaming = !Config.LOW_BANDWIDTH_USAGE;
    private volatile State state = State.PENDING;
    private long observedIntent;
    private long nextPublication = 1L;
    private Map<ModelId, Boolean> baseline;
    private volatile ContentPolicy contentPolicy;
    private volatile PublishedAssets assets;

    private record PublishedAssets(Object catalog, ContentPolicy policy, OpenYsmAssetChannel channel) {}

    ModelSession() {}

    @SubscribeEvent
    public static void onChannelRegistration(FMLNetworkEvent.CustomPacketRegistrationEvent<?> event) {
        if (event.side != Side.SERVER || !event.registrations.contains(NetworkHandler.CHANNEL_NAME)) return;
        var session = open(event.manager);
        if ("UNREGISTER".equals(event.operation)) session.close();
    }

    private static ModelSession open(NetworkManager manager) {
        var attr = manager.channel()
            .attr(SESSION);
        var session = attr.get();
        if (session != null) return session;
        var created = new ModelSession();
        var existing = attr.setIfAbsent(created);
        return existing != null ? existing : created;
    }

    @Nullable
    private static NetworkManager connection(EntityPlayer player) {
        if (!(player instanceof EntityPlayerMP serverPlayer)) return null;
        var handler = serverPlayer.playerNetServerHandler;
        return handler == null || handler.netManager == null || !handler.netManager.isChannelOpen() ? null
            : handler.netManager;
    }

    @Nullable
    static ModelSession find(EntityPlayer player) {
        var manager = connection(player);
        return manager == null ? null
            : manager.channel()
                .attr(SESSION)
                .get();
    }

    public static boolean channelPresent(EntityPlayer player) {
        var manager = connection(player);
        if (manager == null) return false;
        var session = manager.channel()
            .attr(SESSION)
            .get();
        return session != null ? session.state != State.CLOSED : manager.isLocalChannel();
    }

    public static boolean pending(EntityPlayer player) {
        var session = find(player);
        return session == null ? channelPresent(player) : session.state == State.PENDING;
    }

    public static boolean active(EntityPlayer player) {
        var session = find(player);
        return session != null && session.state == State.ACTIVE;
    }

    public static boolean syncRoaming(EntityPlayer player) {
        var session = find(player);
        return session != null && session.syncRoaming();
    }

    boolean syncRoaming() {
        return state == State.ACTIVE && syncRoaming;
    }

    public static boolean declined(EntityPlayer player) {
        var session = find(player);
        return session != null && session.state == State.DECLINED;
    }

    /** A repeated world join or a conflicting late offer cannot replace the original session. */
    public static boolean negotiate(EntityPlayerMP player, boolean local) {
        var manager = connection(player);
        return manager != null && open(manager).negotiate(local);
    }

    synchronized boolean negotiate(boolean local) {
        if (state != State.PENDING) return false;
        state = local ? State.DECLINED : State.ACTIVE;
        return true;
    }

    public static boolean observeSelectionRequest(EntityPlayer player, long intent) {
        var session = find(player);
        return session != null && session.observeSelectionRequest(intent);
    }

    synchronized boolean observeSelectionRequest(long intent) {
        if (state != State.ACTIVE || intent <= observedIntent || intent <= 0L) return false;
        observedIntent = intent;
        return true;
    }

    public static long observedSelectionIntentId(EntityPlayer player) {
        var session = find(player);
        return session == null ? 0L : session.observedSelectionIntentId();
    }

    synchronized long observedSelectionIntentId() {
        return observedIntent;
    }

    /** A transfer holds the exact published policy that admitted its index, including across rapid revoke/grant. */
    public record ContentPolicy(Set<String> denied) {

        public ContentPolicy {
            denied = Set.copyOf(denied);
        }
    }

    @Nullable
    public static ContentPolicy contentPolicy(EntityPlayer player) {
        var session = find(player);
        return session == null || session.state != State.ACTIVE ? null : session.contentPolicy;
    }

    /** ServerAssetTransfers.java:251-290. A channel can only be used with the index that admitted it. */
    public static boolean publishAssets(EntityPlayer player, Object catalog, ContentPolicy policy,
        OpenYsmAssetChannel channel) {
        var session = find(player);
        if (session == null || catalog == null || policy == null || channel == null) return false;
        synchronized (session) {
            if (session.state != State.ACTIVE || session.contentPolicy != policy
                || catalog != ServerModelManager.catalogIdentity()) return false;
            session.assets = new PublishedAssets(catalog, policy, channel);
            return true;
        }
    }

    public static void unpublishAssets(EntityPlayer player, OpenYsmAssetChannel channel) {
        var session = find(player);
        if (session == null) return;
        synchronized (session) {
            if (session.assets != null && session.assets.channel == channel) session.assets = null;
        }
    }

    @Nullable
    public static OpenYsmAssetChannel assetChannel(EntityPlayer player) {
        var session = find(player);
        var published = session == null ? null : session.assets;
        if (published == null || session.state != State.ACTIVE
            || session.contentPolicy != published.policy
            || published.catalog != ServerModelManager.catalogIdentity()) return null;
        return published.channel;
    }

    /**
     * SessionProtocolHandler.java:344-356 and SessionCollectionPublication.java:565-572. The two 1.7.10
     * indexes contain only allowed payloads. Compare the effective denial set so changing a selection grant in
     * unrestricted mode, a duplicate update or the first login publication cannot start another download round.
     */
    synchronized boolean updateContentPolicy(Collection<String> restricted, Collection<String> grants, boolean strict) {
        if (state != State.ACTIVE) return false;
        var denied = new HashSet<String>();
        if (strict) {
            denied.addAll(restricted);
            denied.removeAll(grants);
        }
        var previous = contentPolicy;
        if (previous != null && previous.denied.equals(denied)) return false;
        assets = null;
        contentPolicy = new ContentPolicy(denied);
        return previous != null;
    }

    /** All parts are submitted together on the server thread in connection order. Empty deltas do not spend an id. */
    synchronized void publish(Map<ModelId, Boolean> permissions, Consumer<RuntimePermissionPublication> send) {
        if (state != State.DECLINED) return;
        var fragments = RuntimePermissionPublication.fragments(baseline, permissions, nextPublication);
        if (fragments.isEmpty()) return;
        fragments.forEach(send);
        baseline = Map.copyOf(permissions);
        nextPublication++;
    }

    synchronized void close() {
        state = State.CLOSED;
        baseline = null;
        contentPolicy = null;
        assets = null;
    }
}
