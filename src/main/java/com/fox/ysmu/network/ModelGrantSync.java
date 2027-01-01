package com.fox.ysmu.network;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.ModelAuthorization;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.network.message.S2CModelGrants;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;
import com.fox.ysmu.ysmu;

/**
 * Sends the authorization facts to clients - the port's sender half of upstream's
 * {@code SessionProtocolHandler.refreshGrants} ({@code network/forge/SessionProtocolHandler.java:339-341} for the
 * entry point, {@code :368-388} for the publish) and of the two collections it publishes
 * ({@code network/forge/SessionCollectionPublication.java:71-77} for the grants, {@code :749-759} for each entry's
 * access).
 * <p>
 * <b>When it is sent.</b> Upstream refreshes grants when a player joins the world
 * ({@code event/CapabilityEvent.java:177-178}) and whenever the grant set changes
 * ({@code SessionProtocolHandler.java:383-386}, which is what every {@code /ysm auth} mutation ends in). An active
 * session receives the full grant state. A declined session only gets per-identity usage permissions. The senders
 * are {@link #send(EntityPlayer)} (login, and one player after a grant change) and {@link #sendAll()} (every online
 * player, for a {@code /ysm reload} that moved models between scan roots).
 * <p>
 * <b>What is sent.</b> The restricted set is {@code ServerModelManager.authModelIds()} - every registered model whose
 * published entry requires a grant under RestrictedModelList or the legacy {@code auth} rule. The grant set is the
 * player's own table, filtered to models this server actually has: upstream publishes only grants the session's
 * catalog contains ({@code SessionProtocolHandler.java:377-378} intersects the capability with the catalog, and
 * {@code SessionCollectionPublication.java:190} filters again on the way out), so a stale grant for a model that was
 * deleted does not reach the client.
 * <p>
 * No file IO, no parsing and no encryption happens here - the payload is a few dozen short strings, built on the
 * caller's (server) thread from in-memory registries, which is what the packet-path rule requires.
 */
public final class ModelGrantSync {

    private ModelGrantSync() {}

    /**
     * Sends one player their current authorization state. Call on the server thread: it reads the player's EEP and
     * the model registry.
     */
    public static void send(EntityPlayer player) {
        send(player, false);
    }

    private static void send(EntityPlayer player, boolean catalogReload) {
        if (!(player instanceof EntityPlayerMP)) {
            return;
        }
        if (ServerModelManager.isStartupReloading()) {
            // The published catalog is still empty, so the restricted set would be incomplete. A login that lands
            // in this window is queued per connection by CommonEventHandler and its post-publication replay calls
            // this method again; ModelGrantSync.sendAll() is likewise re-run by /ysm reload's completion.
            return;
        }
        var session = ModelSession.find(player);
        if (session == null) return;
        if (ModelSession.active(player)) {
            var restricted = restrictedIds();
            var granted = grantedIds(player);
            boolean strict = Config.RESTRICTED_AUTH;
            boolean contentChanged = session.updateContentPolicy(restricted, granted, strict);
            if (contentChanged) OpenYsmModelSyncServer.clear(player.getUniqueID());
            NetworkHandler.sendToClientPlayer(new S2CModelGrants(restricted, granted, strict), player);
            // The grant delta can change both published indexes. Login and /ysm reload already request them.
            if (contentChanged && !catalogReload) ServerModelManager.sendRequestSyncModelMessage(player);
        } else if (ModelSession.declined(player)) {
            try {
                session.publish(runtimePermissions(player), part -> NetworkHandler.sendToClientPlayer(part, player));
            } catch (RuntimeException failure) {
                session.close();
                ysmu.LOG.warn("Retiring YSM runtime permissions for " + player.getCommandSenderName(), failure);
                if (NetworkHandler.isChannelOpen(player))
                    NetworkHandler.sendToClientPlayer(new RuntimePermissionPublication.Closed(), player);
            }
        }
    }

    /**
     * ModelSessionDelivery.java:216-220 / ServerModelSession.java:211-215. The path-keyed 1.7 legacy catalog
     * may have aliases. Use the same first canonical location as an id: selector, never the map iteration order.
     * The intrinsic default is separate from CatalogSnapshot.byModelId() (CatalogSnapshot.java:20-35).
     */
    private static Map<ModelId, Boolean> runtimePermissions(EntityPlayer player) {
        var positions = new TreeMap<CatalogLocation, String>();
        for (String name : ServerModelManager.CACHE_NAME_INFO.keySet()) {
            var location = ServerModelManager.registeredLocation(name);
            if (location != null) positions.put(location, name);
        }
        var grants = ModelAuthorization.grantsOf(player);
        var permissions = new HashMap<ModelId, Boolean>();
        var intrinsic = ExtendedModelInfo.intrinsicDefaultModelId();
        for (String name : positions.values()) {
            var model = new ResourceLocation(ysmu.MODID, name);
            if (model.equals(intrinsic)) continue;
            var id = ServerModelSelectors.identity(model);
            if (id != null)
                permissions.putIfAbsent(id, ModelAuthorization.canRequest(Config.RESTRICTED_AUTH, grants, model));
        }
        return permissions;
    }

    /**
     * Sends every online player their current state, for a reload that changed which models are restricted. Mirrors
     * the iteration {@code NetworkHandler.sendToTrackingPlayersExcept} uses for the same accessor.
     */
    public static void sendAll() {
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.getConfigurationManager() == null) {
            return;
        }
        for (EntityPlayerMP player : server.getConfigurationManager().playerEntityList) {
            send(player, true);
        }
    }

    /** The restricted internal model ids, recomputed at send time so a reload is reflected without extra state. */
    private static List<String> restrictedIds() {
        return new ArrayList<>(ServerModelManager.authModelIds());
    }

    /**
     * The player's granted ids as the wire's bare internal ids. {@link ModelAuthorization#grantsOf(EntityPlayer)} is
     * {@code null} when the table is not attached, which is not "no grants" (see {@code ModelAuthorization.canSelect})
     * but does mean there is nothing to publish.
     */
    private static List<String> grantedIds(EntityPlayer player) {
        Set<ResourceLocation> grants = ModelAuthorization.grantsOf(player);
        if (grants == null || grants.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> ids = new ArrayList<>(grants.size());
        for (ResourceLocation modelId : grants) {
            // hasModel() null-checks its argument itself (ServerModelManager.hasModel), so no guard is needed here.
            if (ServerModelManager.hasModel(modelId)) {
                ids.add(modelId.getResourcePath());
            }
        }
        return ids;
    }
}
