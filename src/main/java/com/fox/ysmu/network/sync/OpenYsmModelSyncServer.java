package com.fox.ysmu.network.sync;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.ServerPreviews;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.format.MxcCatalogSource;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.ServerPackData;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.C2SCompleteFeedback17;
import com.fox.ysmu.network.message.CatalogAddressCodec;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.S2CModelSyncPayload17;
import com.fox.ysmu.network.message.S2COpenYsmCacheFragment;
import com.fox.ysmu.network.message.SyncModelFiles;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Fragment;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;
import com.google.common.base.Utf8;
import com.google.common.collect.Maps;

import cpw.mods.fml.common.network.ByteBufUtils;
import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YsmCrypt;

public final class OpenYsmModelSyncServer {

    /** ServerAssetTransfers.java:78,1315-1332. Packet 04 requests model payloads, not metadata. */
    public static final int MAX_ACTION_MEMBERS = 256;
    private static final SecureRandom RANDOM = new SecureRandom();
    /**
     * One bounded packet per write. The 1.9 MB payload ceiling matches the legacy direct-send limit and leaves room
     * for the OpenYSM envelope and FML framing below the 2 MiB S2C custom-payload ceiling.
     */
    private static final int DEFAULT_CHUNK_SIZE = 1_900_000;
    private static final int LOW_BANDWIDTH_CHUNK_SIZE = 8192;
    private static final long MAX_CLIENT_MODEL_CACHE_BYTES = 64L * 1024L * 1024L;
    // The shared dispatcher paces each frame against BANDWIDTH_LIMIT (minimum 32 KiB/s). Keep a frame below that
    // minimum's two-second budget so a healthy transfer cannot look idle to the client between fragments.
    private static final int ON_DEMAND_FRAGMENT_BYTES = 64 * 1024;
    // Keep the 1.7 data slice boundary independent of the actual encoded model name.
    private static final int ON_DEMAND_RESERVE = 1024;
    // ServerAssetTransfers.java:84,1223-1247 and ResourceDispatchWorker.java:139-158. Keep the active
    // id ceiling separate from the dispatcher's configured queue limit. A 1.7 client can request four
    // whole caches at once. All of them must reach the same bounded queue as the other resources.
    private static final int MAX_ON_DEMAND_PER_PLAYER = 256;
    /**
     * N-11: packet 05 "the server has no cache file for this model" marker. The client decrements its pending
     * counter without counting the model as loaded or downloaded, so the round can finish instead of waiting for
     * {@link Config#PLAYER_SYNC_TIMEOUT} to expire.
     */
    static final int SKIP_LENGTH = -1;
    private static final Map<UUID, PlayerSyncState> SYNC_STATES = Maps.newConcurrentMap();
    /** The dispatcher reads the head job one bounded fragment at a time. No full payload is retained here. */
    private static final Map<UUID, Map<Long, OnDemandTransfer>> ON_DEMAND_TRANSFERS = new HashMap<>();
    /**
     * The last player-triggered {@code /ysm sync} per player, for the {@link Config#RESYNC_COOLDOWN_SECONDS} rate
     * limit. Ported from the reference branch's {@code network/sync/OpenYsmModelSyncServer.java:65}; the cooldown
     * applies only to the command, never to the join-time round ({@code C2SVersionCheck17} -> {@link #startSync}).
     * <p>
     * Both this map and {@link #SYNC_STATES} are per-session, so the logout hook drops them
     * ({@code event/CommonEventHandler#onPlayerLoggedOut} calls {@link #clear} and {@link #clearResyncCooldown}) -
     * the same place the reference clears its cooldown from its {@code CommonEventHandler}. A round that never
     * completes (the client's feedback never arrives) is therefore held at most until the player leaves, and a new
     * offer retires it before asking the client for a version reply.
     */
    private static final Map<UUID, Long> LAST_RESYNC = Maps.newConcurrentMap();

    private OpenYsmModelSyncServer() {}

    /**
     * Handles a matching OpenYSM version reply. Only the server's catalog offer can replace a live round.
     * SessionProtocolHandler.java:96-103 resolves the current player from the original connection.
     */
    public static boolean startSync(EntityPlayerMP player) {
        if (player == null || !Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL) return false;
        player = ServerModelManager.currentPlayerFor(player.playerNetServerHandler);
        if (!ModelSession.active(player) || ModelSession.contentPolicy(player) == null) return false;
        byte[] serverKey = ServerModelManager.OPEN_YSM_SERVER_KEY;
        if (serverKey == null || serverKey.length != 56) {
            ysmu.LOG.warn("Skipping OpenYSM model sync because server_index key is not initialized");
            return false;
        }

        UUID playerId = player.getUniqueID();
        // The 1.7 version reply carries no publication id. Two offers already in flight can yield two
        // replies after the latest reset. Replacing the first 01 would leave client and server on different ids.
        var existing = SYNC_STATES.get(playerId);
        if (existing != null && existing.player.playerNetServerHandler == player.playerNetServerHandler
            && isActive(playerId, existing)
            && !isTimedOut(existing)) return true;
        // N-11: one fresh session id per attempt. The client learns it from the S2C payload and echoes it in the
        // feedback, so a late payload or a late FAILED feedback from the previous attempt can no longer disturb
        // the attempt that is currently running.
        int sessionId = 1 + RANDOM.nextInt(Integer.MAX_VALUE);
        PlayerSyncState state = new PlayerSyncState(player, sessionId, createClientCacheKey(serverKey));
        state.allowedModels.addAll(snapshotAllowedModels(player));
        state.indexAllowedModels();
        SYNC_STATES.put(playerId, state);
        ysmu.LOG.info(
            "Starting OpenYSM model sync for {}: models={}, session={}",
            player.getCommandSenderName(),
            state.allowedModels.size(),
            state.sessionId);
        ThreadTools.THREAD_POOL.submit(() -> sendPacket01(playerId, state));
        return true;
    }

    private record PublishedModel(OpenYsmSyncInfo info, CatalogLocation location, ServerModelInfo modelInfo) {}

    /**
     * Snapshot of the model index this player may be offered. {@code OPEN_YSM_SYNC_INFO} is a plain HashMap that
     * {@code /ysm reload} clears and rebuilds, and an exception thrown while iterating it would reach FML's packet
     * handling and disconnect the player, so the copy is defensive: on a concurrent reload this round simply syncs
     * nothing.
     *
     * <p>
     * The copy is filtered through the asset gate ({@code SyncModelFiles.mayTransferAssets}), the same decision the
     * legacy channel applies to its md5 list. With {@code RestrictedAuth} on, advertising a
     * restricted model to a player who may not receive it is not harmless: packet 03 is what makes the client hash its
     * own cache and register a hit without asking the server for payload bytes
     * ({@code client/sync/OpenYsmModelSyncClient.handlePacket03}), so the index entry alone would hand that player the
     * model while the payload is refused. ServerPreviews publishes denied display keys separately after
     * catalog admission (ServerModelSession.java:191-199, SessionCollectionPublication.java:560-573).
     * With the switch off (the default) nothing is filtered.
     * </p>
     */
    private static List<PublishedModel> snapshotAllowedModels(EntityPlayerMP player) {
        try {
            List<PublishedModel> allowed = new ArrayList<>();
            for (OpenYsmSyncInfo info : ServerModelManager.OPEN_YSM_SYNC_INFO.values()) {
                if (SyncModelFiles.mayTransferAssets(player, info.getModelId())) {
                    ServerModelInfo modelInfo = ServerModelManager.CACHE_NAME_INFO.get(info.getModelId());
                    if (modelInfo != null) {
                        allowed.add(
                            new PublishedModel(
                                info,
                                ServerModelManager.registeredLocation(info.getModelId()),
                                modelInfo));
                    }
                }
            }
            return allowed;
        } catch (RuntimeException e) {
            ysmu.LOG.warn("Skipping OpenYSM model sync because the server model index is being reloaded", e);
            return new ArrayList<>();
        }
    }

    public static void handlePayload(int sessionId, UUID playerId, byte[] data) {
        if (playerId == null) {
            return;
        }
        if (data == null || data.length == 0) {
            clear(playerId);
            return;
        }
        ThreadTools.THREAD_POOL.submit(() -> handlePayloadAsync(sessionId, playerId, data));
    }

    public static void complete(int sessionId, UUID playerId, int status, int loaded, int downloaded, int cacheHits,
        String message) {
        PlayerSyncState state = playerId == null ? null : SYNC_STATES.get(playerId);
        if (state == null) {
            return;
        }
        if (sessionId != 0 && sessionId != state.sessionId) {
            // N-11: stale feedback belongs to a previous attempt; it must not clear the current state.
            ysmu.LOG.info(
                "Ignoring stale OpenYSM sync feedback for {} (session {} != current {})",
                state.playerName,
                sessionId,
                state.sessionId);
            return;
        }
        // Two-argument remove: never delete a state that was replaced in the meantime.
        if (!SYNC_STATES.remove(playerId, state)) {
            return;
        }
        if (status == C2SCompleteFeedback17.STATUS_SUCCESS) {
            ysmu.LOG.info(
                "OpenYSM model sync completed for {}: loaded={}, downloaded={}, cacheHits={}, session={}",
                state.playerName,
                loaded,
                downloaded,
                cacheHits,
                sessionId);
        } else {
            ysmu.LOG.warn(
                "OpenYSM model sync failed for {}: loaded={}, downloaded={}, cacheHits={}, message={}, session={}",
                state.playerName,
                loaded,
                downloaded,
                cacheHits,
                message,
                sessionId);
        }
    }

    /** Retire the index exchange and its packet-05 jobs only. Independent cache requests keep their slots. */
    public static void retireCatalogRound(UUID playerId) {
        var state = SYNC_STATES.get(playerId);
        if (state == null) return;
        // The 1.7 version offer has no round id. Finish an in-flight enqueue before the new offer
        // so an old packet 01 cannot arrive after the client's reset and claim its new round.
        synchronized (state) {
            SYNC_STATES.remove(playerId, state);
        }
    }

    public static void clear(UUID playerId) {
        if (playerId != null) {
            retireCatalogRound(playerId);
            synchronized (ON_DEMAND_TRANSFERS) {
                ON_DEMAND_TRANSFERS.remove(playerId);
            }
        }
    }

    enum DemandAdmission {
        ACCEPTED,
        DUPLICATE,
        BUSY
    }

    static <T> DemandAdmission beginOnDemand(Map<Long, T> active, long transferId, T job) {
        if (active.containsKey(transferId)) return DemandAdmission.DUPLICATE;
        if (active.size() >= MAX_ON_DEMAND_PER_PLAYER) return DemandAdmission.BUSY;
        active.put(transferId, job);
        return DemandAdmission.ACCEPTED;
    }

    // ServerAssetTransfers.java:794-814. Only the requesting connection may withdraw its own job.
    // The dispatch worker owns the file and closes it after observing the terminal flag.
    public static void cancelOnDemand(NetHandlerPlayServer handler, long transferId) {
        if (handler == null || transferId == 0L) return;
        DeferredWork.server(() -> {
            EntityPlayerMP player = ServerModelManager.currentPlayerFor(handler);
            if (player == null) return;
            synchronized (ON_DEMAND_TRANSFERS) {
                var active = ON_DEMAND_TRANSFERS.get(player.getUniqueID());
                var job = active == null ? null : active.get(transferId);
                if (job == null || job.handler != handler) return;
                job.terminal = true;
                job.releaseTransfer();
            }
        });
    }

    /**
     * Admits one model-cache download after the client first requests its geometry. The request supplies a model id
     * and content hash only. The server resolves its own cache path and rechecks both the currently published
     * catalog and the player's asset permission on the server thread.
     * ServerAssetTransfers.java:234-297 is the upstream authority and request-admission path.
     */
    public static void requestOnDemand(NetHandlerPlayServer handler, EntityPlayerMP packetPlayer, long transferId,
        String modelId, long hash1, long hash2) {
        if (handler == null || packetPlayer == null
            || transferId == 0L
            || modelId == null
            || modelId.isEmpty()
            || modelId.length() > 256) return;
        DeferredWork.server(() -> {
            EntityPlayerMP player = ServerModelManager.currentPlayerFor(handler);
            if (player == null || player != packetPlayer || !ModelSession.active(player)) return;
            OpenYsmSyncInfo info = ServerModelManager.OPEN_YSM_SYNC_INFO.get(modelId);
            String reason = null;
            if (!Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL) reason = "protocol disabled";
            else if (info == null) reason = "unknown model";
            else if (!info.matches(hash1, hash2)) reason = "catalog hash changed";
            else if (!SyncModelFiles.mayTransferAssets(player, modelId)) reason = "access denied";
            if (reason != null) {
                sendOnDemandFailure(player, transferId, modelId, hash1, hash2, reason);
                return;
            }

            Object catalog = ServerModelManager.catalogIdentity();
            ModelSession.ContentPolicy policy = ModelSession.contentPolicy(player);
            if (policy == null || catalog == null) {
                sendOnDemandFailure(player, transferId, modelId, hash1, hash2, "no active catalog or policy");
                return;
            }
            var transfer = new OnDemandTransfer(handler, player, transferId, info, catalog, policy);
            DemandAdmission admission;
            // Dispatch closes the previous job off-thread. Its last release must not detach a set
            // between the lookup and the reservation of the next id.
            synchronized (ON_DEMAND_TRANSFERS) {
                var active = ON_DEMAND_TRANSFERS.computeIfAbsent(player.getUniqueID(), ignored -> new HashMap<>());
                admission = beginOnDemand(active, transferId, transfer);
            }
            if (admission == DemandAdmission.DUPLICATE) return;
            if (admission == DemandAdmission.BUSY) {
                sendOnDemandFailure(player, transferId, modelId, hash1, hash2, "active transfer limit");
                return;
            }

            boolean admitted = false;
            try {
                admitted = ServerModelTransferExecutor.enqueue(player, List.of(transfer));
            } finally {
                if (!admitted) transfer.failAdmission();
            }
        });
    }

    private static void sendOnDemandFailure(EntityPlayerMP player, long transferId, String modelId, long hash1,
        long hash2, String reason) {
        if (player == null || modelId == null || transferId == 0L || !ModelSession.active(player)) return;
        ysmu.LOG.debug(
            "OpenYSM on-demand transfer={} player={} model={} failed: {}",
            transferId,
            player.getCommandSenderName(),
            modelId.replace('\r', ' ')
                .replace('\n', ' '),
            reason);
        NetworkHandler.sendToClientPlayer(
            new S2COpenYsmCacheFragment(
                transferId,
                modelId,
                hash1,
                hash2,
                S2COpenYsmCacheFragment.STATUS_FAILED,
                0,
                0,
                new byte[0]),
            player);
    }

    // RangePacket.java:98-115, ResourceDispatchWorker.java:279-324. S2COpenYsmCacheFragment.java:73-83
    // writes three longs, status, three ints and a Forge UTF-8 string for both data and failure.
    // Count the discriminator and the actual name prefix. The data slice reserve is not a wire charge.
    static int onDemandFrameBytes(String modelId, int length) {
        int nameBytes = Utf8.encodedLength(modelId);
        return 1 + 3 * Long.BYTES
            + 1
            + 3 * Integer.BYTES
            + ByteBufUtils.varIntByteCount(nameBytes)
            + nameBytes
            + length;
    }

    static int onDemandLength(int maxFrameBytes, long remaining) {
        int capacity = Math.min(ON_DEMAND_FRAGMENT_BYTES, maxFrameBytes - ON_DEMAND_RESERVE);
        return (int) Math.min(Math.max(0, capacity), remaining);
    }

    private static final class OnDemandTransfer implements ServerModelTransferExecutor.TransferJob {

        private final NetHandlerPlayServer handler;
        private final EntityPlayerMP player;
        private final long transferId;
        private final OpenYsmSyncInfo info;
        private final Object catalog;
        private final ModelSession.ContentPolicy policy;
        private RandomAccessFile input;
        private long fileLength;
        private int offset;
        private volatile boolean terminal;

        private OnDemandTransfer(NetHandlerPlayServer handler, EntityPlayerMP player, long transferId,
            OpenYsmSyncInfo info, Object catalog, ModelSession.ContentPolicy policy) {
            this.handler = handler;
            this.player = player;
            this.transferId = transferId;
            this.info = info;
            this.catalog = catalog;
            this.policy = policy;
        }

        @Override
        public boolean isCancelled() {
            return terminal || player.playerNetServerHandler != handler
                || !ModelSession.active(player)
                || catalog != ServerModelManager.catalogIdentity()
                || policy != ModelSession.contentPolicy(player);
        }

        @Override
        public long estimateFrameBytes(int maxFrameBytes) {
            long remaining = input == null ? MAX_CLIENT_MODEL_CACHE_BYTES : fileLength - offset;
            return onDemandFrameBytes(info.getModelId(), onDemandLength(maxFrameBytes, remaining));
        }

        @Override
        public Fragment buildFragment(int maxFrameBytes) throws Exception {
            if (isCancelled()) return null;
            try {
                if (maxFrameBytes <= ON_DEMAND_RESERVE) {
                    ysmu.LOG
                        .debug("OpenYSM on-demand transfer={} frame budget too small: {}", transferId, maxFrameBytes);
                    return failedFragment();
                }
                if (input == null && !openFile()) return failedFragment();
                int length = onDemandLength(maxFrameBytes, fileLength - offset);
                if (length <= 0) throw new IOException("No room for an on-demand OpenYSM cache fragment");
                byte[] bytes = new byte[length];
                input.seek(offset);
                input.readFully(bytes);
                if (offset + length == fileLength && input.read() != -1) {
                    throw new IOException("OpenYSM cache file grew during transfer: " + info.getCacheFileName());
                }
                int fragmentOffset = offset;
                int totalLength = (int) fileLength;
                boolean last = fragmentOffset + length == totalLength;
                var message = new S2COpenYsmCacheFragment(
                    transferId,
                    info.getModelId(),
                    info.getHash1(),
                    info.getHash2(),
                    S2COpenYsmCacheFragment.STATUS_DATA,
                    totalLength,
                    fragmentOffset,
                    bytes);
                return new Fragment(onDemandFrameBytes(info.getModelId(), length), last, () -> {
                    if (isCancelled()) return false;
                    NetworkHandler.sendToClientPlayer(message, player);
                    offset += length;
                    if (last) terminal = true;
                    return true;
                });
            } catch (Exception failure) {
                ysmu.LOG.warn("Failed to read on-demand OpenYSM cache for {}", info.getModelId(), failure);
                return failedFragment();
            }
        }

        private boolean openFile() throws IOException {
            String fileName = info.getCacheFileName();
            if (!ServerModelInfo.hasWellFormedCacheFileName(fileName)) {
                ysmu.LOG.warn("Refusing invalid OpenYSM cache file name for {}", info.getModelId());
                return false;
            }
            File file = ServerModelManager.CACHE_SERVER.resolve(fileName)
                .toFile();
            if (!file.isFile()) {
                ysmu.LOG.warn("Missing OpenYSM server cache file {} for {}", file, info.getModelId());
                return false;
            }
            fileLength = file.length();
            if (fileLength <= 0L || fileLength > MAX_CLIENT_MODEL_CACHE_BYTES) {
                ysmu.LOG.warn("Refusing OpenYSM cache file {} with invalid size {}", fileName, fileLength);
                return false;
            }
            input = new RandomAccessFile(file, "r");
            return true;
        }

        private Fragment failedFragment() {
            var message = new S2COpenYsmCacheFragment(
                transferId,
                info.getModelId(),
                info.getHash1(),
                info.getHash2(),
                S2COpenYsmCacheFragment.STATUS_FAILED,
                0,
                0,
                new byte[0]);
            return new Fragment(onDemandFrameBytes(info.getModelId(), 0), true, () -> {
                if (isCancelled()) return false;
                NetworkHandler.sendToClientPlayer(message, player);
                terminal = true;
                return true;
            });
        }

        private void failAdmission() {
            terminal = true;
            try {
                sendOnDemandFailure(
                    player,
                    transferId,
                    info.getModelId(),
                    info.getHash1(),
                    info.getHash2(),
                    "dispatcher rejected job");
            } finally {
                releaseTransfer();
            }
        }

        @Override
        public void failed(Throwable failure) {
            ysmu.LOG.warn("On-demand OpenYSM cache transfer failed for {}", info.getModelId(), failure);
            if (!isCancelled()) {
                terminal = true;
                sendOnDemandFailure(
                    player,
                    transferId,
                    info.getModelId(),
                    info.getHash1(),
                    info.getHash2(),
                    "dispatch failed");
            }
        }

        @Override
        public void close() throws IOException {
            try {
                if (input != null) {
                    input.close();
                    input = null;
                }
            } finally {
                // ServerAssetTransfers.java:1207-1221,1277-1285. A queued request may be withdrawn by
                // a catalog or policy change before it sends its first byte. Only its original connection
                // may receive the failure. Do not rely on a delivery timeout to return either reservation.
                try {
                    if (!terminal && player.playerNetServerHandler == handler) {
                        terminal = true;
                        sendOnDemandFailure(
                            player,
                            transferId,
                            info.getModelId(),
                            info.getHash1(),
                            info.getHash2(),
                            "transfer retired before completion");
                    }
                } finally {
                    releaseTransfer();
                }
            }
        }

        private void releaseTransfer() {
            synchronized (ON_DEMAND_TRANSFERS) {
                UUID id = player.getUniqueID();
                var active = ON_DEMAND_TRANSFERS.get(id);
                if (active != null && active.remove(transferId, this) && active.isEmpty())
                    ON_DEMAND_TRANSFERS.remove(id);
            }
        }
    }

    /**
     * {@link #requestResync} answer codes. Ported verbatim from the reference branch's
     * {@code network/sync/OpenYsmModelSyncServer.java:68-71}.
     */
    public static final int RESYNC_OK = 0;
    public static final int RESYNC_COOLDOWN = 1;
    public static final int RESYNC_DISABLED = 2;
    public static final int RESYNC_FAILED = 3;

    /**
     * A player's own {@code /ysm sync} request: start one fresh model-sync round, rate limited by
     * {@link Config#RESYNC_COOLDOWN_SECONDS} (-1 refuses the command outright, 0 disables the limit, &gt;0 is a
     * per-player cooldown).
     * <p>
     * Ported from the reference branch's {@code network/sync/OpenYsmModelSyncServer.java:74-96}. The limit lives on
     * the server because the client is not trusted - a player can spam the command, and each round is server uplink.
     * The answer codes let {@code YsmCommand.processSync} name the reason in chat.
     *
     * @return {@link #RESYNC_OK}, {@link #RESYNC_COOLDOWN}, {@link #RESYNC_DISABLED} or {@link #RESYNC_FAILED}
     */
    public static int requestResync(EntityPlayerMP player) {
        if (player == null) return RESYNC_FAILED;
        return requestResync(player.getUniqueID(), () -> {
            if (!ModelSession.active(player) || !ServerModelManager.isCurrentConnection(player)) return false;
            // ModelSessionDelivery.java:94-108 and SessionCollectionPublication.java:58-87. This 1.7
            // command retries the same authorized catalog as login, including legacy-only servers.
            ServerModelManager.sendRequestSyncModelMessage(player);
            return true;
        });
    }

    static int requestResync(UUID playerId, BooleanSupplier request) {
        int cooldownSeconds = Config.RESYNC_COOLDOWN_SECONDS;
        if (cooldownSeconds < 0) {
            return RESYNC_DISABLED;
        }
        long now = System.currentTimeMillis();
        if (cooldownSeconds > 0) {
            Long last = LAST_RESYNC.get(playerId);
            if (last != null && now - last < cooldownSeconds * 1000L) {
                return RESYNC_COOLDOWN;
            }
        }
        if (!request.getAsBoolean()) return RESYNC_FAILED;
        LAST_RESYNC.put(playerId, now);
        return RESYNC_OK;
    }

    /**
     * Seconds left of a player's resync cooldown, for the command's message; 0 when not on cooldown. Ported from the
     * reference branch's {@code network/sync/OpenYsmModelSyncServer.java:98-110}.
     */
    public static long resyncRemainingSeconds(UUID playerId) {
        int cooldownSeconds = Config.RESYNC_COOLDOWN_SECONDS;
        if (cooldownSeconds <= 0 || playerId == null) {
            return 0L;
        }
        Long last = LAST_RESYNC.get(playerId);
        if (last == null) {
            return 0L;
        }
        long remaining = cooldownSeconds - (System.currentTimeMillis() - last) / 1000L;
        return Math.max(0L, remaining);
    }

    /**
     * Drops a player's resync cooldown. Called from the logout hook
     * ({@code event/CommonEventHandler#onPlayerLoggedOut}) beside {@link #clear}, so a relog does not inherit the
     * cooldown of the session that ended - the reference clears it from its own logout handler
     * ({@code network/sync/OpenYsmModelSyncServer.java:112-117}).
     */
    public static void clearResyncCooldown(UUID playerId) {
        if (playerId != null) {
            LAST_RESYNC.remove(playerId);
        }
    }

    /**
     * Derives the per-client cache key from the server key. Public so the client's
     * local-model loader ({@code LocalModelLoader} / {@code registerLocalModel}) can
     * compute the same key for its own local cache files. Same widening as the
     * reference branch:
     * {@code tmp/YesSteveModel-Unofficial-perf-previewUI/.../network/sync/OpenYsmModelSyncServer.java:205}.
     */
    public static byte[] createClientCacheKey(byte[] serverKey) {
        byte[] key = Arrays.copyOf(serverKey, 56);
        for (int i = 0; i < key.length; i++) {
            key[i] ^= (byte) (0x5A + i * 31);
        }
        return key;
    }

    private static void handlePayloadAsync(int sessionId, UUID playerId, byte[] packetBytes) {
        PlayerSyncState state = SYNC_STATES.get(playerId);
        if (state == null) {
            return;
        }
        if (isTimedOut(state)) {
            // The round died on the server side; drop it so a late payload cannot revive it. Delivery does not
            // depend on this round: the legacy channel runs independently and already carries the model set.
            SYNC_STATES.remove(playerId, state);
            return;
        }
        if (sessionId != 0 && sessionId != state.sessionId) {
            // N-11: a payload from a previous attempt; drop it without touching the current state.
            return;
        }

        try {
            state.touch();
            if (state.step == 1) {
                handlePacket02(playerId, state, packetBytes);
            } else if (state.step == 2 || state.step == 3) {
                // N-05: the request list can be split over several packet-04 messages when it does not fit the C2S
                // payload budget, so keep accepting them after the first one moved the state to step 3.
                handlePacket04(playerId, state, packetBytes);
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread()
                    .interrupt();
            }
            // This round can no longer finish; drop it. The legacy channel is unaffected.
            SYNC_STATES.remove(playerId, state);
            ysmu.LOG.warn("OpenYSM server sync error for " + state.playerName, e);
        }
    }

    private static void handlePacket02(UUID playerId, PlayerSyncState state, byte[] packetBytes) throws Exception {
        byte[] decrypted = YsmCrypt.decrypt(packetBytes, state.key1);
        if (decrypted == null || decrypted.length < 56) {
            return;
        }

        state.clientNextKey = Arrays.copyOfRange(decrypted, decrypted.length - 56, decrypted.length);
        byte[] payload = Arrays.copyOfRange(decrypted, 0, decrypted.length - 56);
        try (YSMByteBuf buf = new YSMByteBuf(Unpooled.wrappedBuffer(payload))) {
            buf.skipGarbageHeader();
            if (buf.getRawBuf()
                .readByte() != 0x02) {
                return;
            }
        }

        state.step = 2;
        sendPacket03(playerId, state);
    }

    private static void handlePacket04(UUID playerId, PlayerSyncState state, byte[] packetBytes) throws Exception {
        byte[] decrypted = YsmCrypt.decrypt(packetBytes, state.key1);
        if (decrypted == null) {
            return;
        }

        List<OpenYsmSyncInfo> requested = new ArrayList<>();
        try (YSMByteBuf buf = new YSMByteBuf(Unpooled.wrappedBuffer(decrypted))) {
            buf.skipGarbageHeader();
            if (buf.getRawBuf()
                .readByte() != 0x04) {
                return;
            }
            var hashes = readModelRequest(buf);
            if (hashes.isEmpty()) return;
            for (UUID hash : hashes) {
                OpenYsmSyncInfo info = state.allowedByHash.get(hash);
                if (info != null) {
                    requested.add(info);
                }
            }
        }

        if (requested.isEmpty()) return;
        state.step = 3;
        sendPacket05(playerId, state, requested);
    }

    private static void sendPacket01(UUID playerId, PlayerSyncState state) {
        if (!isActive(playerId, state)) {
            return;
        }
        try {
            byte[] garbage = randomGarbage();
            try (YSMByteBuf out = new YSMByteBuf(Unpooled.buffer())) {
                out.writeGarbageHeader(garbage.length, garbage);
                out.writeByte((byte) 0x01);
                YsmCrypt.EncryptedPacket encrypted = YsmCrypt.encrypt(out.toArray(), YsmCrypt.publicKey, true);
                state.key1 = encrypted.nextKey();
                sendPayload(playerId, state, encrypted.data());
            }
        } catch (Exception e) {
            // The very first packet never made it, so this 17 round cannot start; drop it.
            SYNC_STATES.remove(playerId, state);
            ysmu.LOG.warn("Failed to send OpenYSM packet 01 to " + state.playerName, e);
        }
    }

    private static void sendPacket03(UUID playerId, PlayerSyncState state) {
        if (!isActive(playerId, state)) {
            return;
        }
        try {
            byte[] garbage = randomGarbage();
            try (YSMByteBuf out = new YSMByteBuf(Unpooled.buffer())) {
                out.writeGarbageHeader(garbage.length, garbage);
                out.writeVarInt(3);
                out.writeVarLong(0L);
                out.getRawBuf()
                    .writeBytes(ServerModelManager.OPEN_YSM_SERVER_KEY);
                out.getRawBuf()
                    .writeBytes(state.clientCacheKey);

                out.writeVarInt(state.allowedModels.size());
                int catalogTextureBudget = 256 * 1024;
                for (var entry : state.allowedModels) {
                    var model = entry.info();
                    out.writeVarLong(model.getHash1());
                    out.writeVarLong(model.getHash2());
                    out.writeString(model.getModelId());
                    out.writeVarInt(model.isCustomSkinModel() ? 1 : 0);
                    out.writeVarInt(model.getFormat());
                    CatalogAddressCodec.write(out.getRawBuf(), entry.location());
                    Type catalogType = entry.modelInfo()
                        .getType();
                    out.writeVarInt((catalogType == null ? Type.UNKNOWN : catalogType).ordinal());
                    catalogTextureBudget -= writeCatalogTextureNames(out, entry.modelInfo(), catalogTextureBudget);
                    writeCatalogSource(
                        out,
                        entry.modelInfo()
                            .getMxcSource());
                }

                writePackData(out);
                // Reserved trailing varint (always 0); see OpenYsmModelSyncClient.readPackData.
                out.writeVarInt(0);

                YsmCrypt.EncryptedPacket encrypted = YsmCrypt.encrypt(out.toArray(), state.clientNextKey, false);
                synchronized (state) {
                    var channel = new OpenYsmAssetChannel(state.key1);
                    if (!isActive(playerId, state)
                        || !ModelSession.publishAssets(state.player, state.catalog, state.policy, channel)) return;
                    // SessionProtocolHandler.java:419-445. The first visible card may request an image
                    // immediately after packet 03, before cache probes and final feedback finish.
                    try {
                        state.published.run();
                        NetworkHandler.sendToClientPlayer(
                            new S2CModelSyncPayload17(state.sessionId, encrypted.data()),
                            state.player);
                    } catch (RuntimeException | Error sendFailure) {
                        ModelSession.unpublishAssets(state.player, channel);
                        throw sendFailure;
                    }
                }
            }
        } catch (Exception e) {
            // The model index never reached the client; this 17 round is dead, so drop it.
            SYNC_STATES.remove(playerId, state);
            ysmu.LOG.warn("Failed to send OpenYSM packet 03 to " + state.playerName, e);
        }
    }

    /**
     * SessionCollectionPublication.java:560-573 publishes the model and its current container together.
     * Converted folders and ZIPs also keep the original file-table revision for 1.7 roaming and settings.
     */
    static void writeCatalogSource(YSMByteBuf out, MxcCatalogSource source) {
        if (source == null || !source.allowedForTransfer()) {
            out.writeVarInt(0);
            return;
        }
        var production = source.production();
        out.writeVarInt(production == null ? 1 : 2);
        MxcAssetPacket.writeIdentity(
            out.getRawBuf(),
            new MxcAssetPacket.Identity(source.modelId(), source.containerId(), source.metadataPrefixLength()));
        if (production != null) out.writeString(production.sourceRevision());
    }

    /** Keep the initial index bounded while supplying texture names to browse and select remote models. */
    private static int writeCatalogTextureNames(YSMByteBuf out, ServerModelInfo modelInfo, int remainingBudget) {
        final int maxNames = 64;
        final int maxNameChars = 256;
        List<String> names = new ArrayList<>();
        int usedBytes = 0;
        Set<String> textures = modelInfo.getTextures();
        if (textures != null) {
            for (String name : textures) {
                if (name == null || name.isEmpty() || name.length() > maxNameChars || names.size() >= maxNames) {
                    continue;
                }
                int encodedBytes = name.getBytes(StandardCharsets.UTF_8).length;
                if (usedBytes + encodedBytes + 5 > remainingBudget) break;
                names.add(name);
                usedBytes += encodedBytes + 5;
            }
        }
        out.writeVarInt(names.size());
        for (String name : names) out.writeString(name);
        return usedBytes;
    }

    /** ModelPackDescriptor.java:7-22. Transfer descriptors in packet 03, fetch remote covers on page demand. */
    private static void writePackData(YSMByteBuf out) {
        List<ServerPackData> packs = new ArrayList<>(ServerModelManager.PACKS.values());
        out.writeVarInt(packs.size());
        for (ServerPackData pack : packs) {
            out.writeString(pack.hierarchy);

            if (pack.cover != null) {
                out.writeVarInt(1);
                out.writeString(pack.cover.hash());
                out.writeVarInt(pack.cover.size());
                out.writeString(pack.cover.format());
            } else {
                out.writeVarInt(0);
            }

            if (!pack.name.isEmpty() || !pack.description.isEmpty()) {
                out.writeVarInt(1);
                out.writeString(pack.name);
                out.writeString(pack.description);
            } else {
                out.writeVarInt(0);
            }

            out.writeVarInt(pack.lang.size());
            for (Map.Entry<String, Map<String, String>> locale : pack.lang.entrySet()) {
                out.writeString(locale.getKey());
                Map<String, String> translations = locale.getValue();
                out.writeVarInt(translations.size());
                for (Map.Entry<String, String> translation : translations.entrySet()) {
                    out.writeString(translation.getKey());
                    out.writeString(translation.getValue());
                }
            }
        }
    }

    private static void sendPacket05(UUID playerId, PlayerSyncState state, List<OpenYsmSyncInfo> requested) {
        // Upstream rechecks asset authorization when a requested chunk is admitted. This packet handler runs on a
        // worker, so snapshot the player-owned grant decision on the server thread once per packet-04 batch; the file
        // reads, encryption, and every outgoing chunk remain on the dispatcher without per-fragment tick waits.
        DeferredWork.server(() -> {
            if (!isActive(playerId, state)) return;
            var sender = ServerModelManager.currentPlayerFor(state.player.playerNetServerHandler);
            if (sender == null || !ModelSession.active(sender)) return;
            Set<String> currentlyAllowed = new HashSet<>();
            for (OpenYsmSyncInfo model : requested) {
                if (SyncModelFiles.mayTransferAssets(sender, model.getModelId())) {
                    currentlyAllowed.add(model.getModelId());
                }
            }
            try {
                var transfer = new OpenYsmTransfer(playerId, state, requested, currentlyAllowed);
                if (!ServerModelTransferExecutor.enqueue(state.player, List.of(transfer))) {
                    SYNC_STATES.remove(playerId, state);
                    ysmu.LOG.debug("OpenYSM chunk request was not admitted for {}", state.playerName);
                }
            } catch (RuntimeException failure) {
                SYNC_STATES.remove(playerId, state);
                ysmu.LOG.warn("Failed to queue OpenYSM model chunks for " + state.playerName, failure);
            }
        });
    }

    // FML discriminator, session and payload length, random prefix, type, two variable-length
    // hashes, total/offset/length and the trailing packet signature. See createPacket05 below.
    private static final int PACKET_05_MAX_HEADER = 9 + 65 + 1 + 20 + 15 + 8;

    static int packet05Length(int maxFrameBytes, long remaining) {
        int capacity = Math.min(getChunkSize(), maxFrameBytes - PACKET_05_MAX_HEADER);
        return (int) Math.min(Math.max(0, capacity), remaining);
    }

    private static final class OpenYsmTransfer implements ServerModelTransferExecutor.TransferJob {

        private final UUID playerId;
        private final PlayerSyncState state;
        private final List<OpenYsmSyncInfo> requested;
        private final Set<String> currentlyAllowed;
        private int modelIndex;
        private int offset;
        private File currentFile;
        private long fileLength;
        private RandomAccessFile input;

        private OpenYsmTransfer(UUID playerId, PlayerSyncState state, List<OpenYsmSyncInfo> requested,
            Set<String> currentlyAllowed) {
            this.playerId = playerId;
            this.state = state;
            this.requested = new ArrayList<>(requested);
            this.currentlyAllowed = new HashSet<>(currentlyAllowed);
        }

        @Override
        public boolean isCancelled() {
            return !isActive(playerId, state);
        }

        // ResourceDispatchWorker.java:279-324,404-406 and RangePacket.java:98-115. Until the 1.7
        // file opens, reserve at most one slice. A denied model can only send a skip marker.
        // The random prefix is produced once in the builder and charged using packet.length below.
        @Override
        public long estimateFrameBytes(int maxFrameBytes) {
            if (modelIndex >= requested.size()) return 0;
            if (!currentlyAllowed.contains(
                requested.get(modelIndex)
                    .getModelId()))
                return PACKET_05_MAX_HEADER;
            long remaining = input == null ? MAX_CLIENT_MODEL_CACHE_BYTES : fileLength - offset;
            return PACKET_05_MAX_HEADER + packet05Length(maxFrameBytes, remaining);
        }

        @Override
        public Fragment buildFragment(int maxFrameBytes) throws Exception {
            if (modelIndex >= requested.size()) return null;
            var model = requested.get(modelIndex);
            // Grants are server-thread-owned. Revoked requests receive the protocol's terminal skip marker.
            if (!currentlyAllowed.contains(model.getModelId())) return skipped(model);
            if (maxFrameBytes <= PACKET_05_MAX_HEADER)
                throw new IllegalStateException("Channel cannot fit an OpenYSM fragment");
            try {
                if (input == null && !openModel(model)) return skipped(model);
                int length = packet05Length(maxFrameBytes, fileLength - offset);
                byte[] buffer = new byte[length];
                input.seek(offset);
                input.readFully(buffer);
                byte[] packet = createPacket05(state, model, (int) fileLength, offset, buffer, length);
                return fragment(packet, length, offset + length == fileLength);
            } catch (Exception failure) {
                ysmu.LOG.warn("Cannot produce OpenYSM model {}, sending a skip marker", model.getModelId(), failure);
                return skipped(model);
            }
        }

        private Fragment skipped(OpenYsmSyncInfo model) throws Exception {
            return fragment(createPacket05Skipped(state, model), 0, true);
        }

        private Fragment fragment(byte[] packet, int length, boolean endOfModel) {
            boolean last = endOfModel && modelIndex + 1 == requested.size();
            return new Fragment(packet.length + 9, last, () -> {
                if (!sendPayload(playerId, state, packet)) return false;
                state.touch();
                offset += length;
                if (endOfModel) advanceModel();
                if (last) ysmu.LOG.info(
                    "OpenYSM server sent {} requested model cache files to {}",
                    requested.size(),
                    state.playerName);
                return true;
            });
        }

        private boolean openModel(OpenYsmSyncInfo model) throws IOException {
            currentFile = ServerModelManager.CACHE_SERVER.resolve(model.getCacheFileName())
                .toFile();
            if (!currentFile.isFile()) {
                ysmu.LOG.warn("Missing OpenYSM server cache file {}", currentFile);
                return false;
            }
            fileLength = currentFile.length();
            if (fileLength <= 0 || fileLength > MAX_CLIENT_MODEL_CACHE_BYTES) {
                ysmu.LOG.warn(
                    "Skipping OpenYSM server cache file {} because its size is invalid: {}",
                    currentFile,
                    fileLength);
                return false;
            }
            input = new RandomAccessFile(currentFile, "r");
            offset = 0;
            return true;
        }

        private void advanceModel() {
            if (input != null) {
                try {
                    input.close();
                } catch (IOException closeFailure) {
                    ysmu.LOG.warn("Failed to close OpenYSM model cache file {}", currentFile, closeFailure);
                }
                input = null;
            }
            currentFile = null;
            fileLength = 0;
            offset = 0;
            modelIndex++;
        }

        @Override
        public void failed(Throwable failure) {
            if (SYNC_STATES.remove(playerId, state)) {
                ysmu.LOG.warn("Failed to send OpenYSM model chunks to " + state.playerName, failure);
            }
        }

        @Override
        public void close() throws IOException {
            if (input != null) {
                input.close();
                input = null;
            }
        }
    }

    private static byte[] createPacket05(PlayerSyncState state, OpenYsmSyncInfo model, int totalLength, int offset,
        byte[] chunk, int length) throws Exception {
        byte[] garbage = randomGarbage();
        try (YSMByteBuf out = new YSMByteBuf(Unpooled.buffer())) {
            out.writeGarbageHeader(garbage.length, garbage);
            out.writeVarInt(5);
            out.writeVarLong(model.getHash1());
            out.writeVarLong(model.getHash2());
            out.writeVarInt(totalLength);
            out.writeVarInt(offset);
            out.writeVarInt(length);
            out.getRawBuf()
                .writeBytes(chunk, 0, length);
            return YsmCrypt.encrypt(out.toArray(), state.key1, false)
                .data();
        }
    }

    /** N-11: packet 05 with {@link #SKIP_LENGTH} as the chunk length; no payload bytes follow. */
    private static byte[] createPacket05Skipped(PlayerSyncState state, OpenYsmSyncInfo model) throws Exception {
        byte[] garbage = randomGarbage();
        try (YSMByteBuf out = new YSMByteBuf(Unpooled.buffer())) {
            out.writeGarbageHeader(garbage.length, garbage);
            out.writeVarInt(5);
            out.writeVarLong(model.getHash1());
            out.writeVarLong(model.getHash2());
            out.writeVarInt(0);
            out.writeVarInt(0);
            out.writeVarInt(SKIP_LENGTH);
            return YsmCrypt.encrypt(out.toArray(), state.key1, false)
                .data();
        }
    }

    private static boolean sendPayload(UUID playerId, PlayerSyncState state, byte[] payload) {
        synchronized (state) {
            if (!isActive(playerId, state)) return false;
            NetworkHandler.sendToClientPlayer(new S2CModelSyncPayload17(state.sessionId, payload), state.player);
            return true;
        }
    }

    // ServerAssetTransfers.java:1315-1332. Preserve Packet 04's selected-model priority while enforcing
    // unique members before looking up permissions or scheduling any work from the batch.
    private static Set<UUID> readModelRequest(YSMByteBuf buf) {
        int count = buf.readVarInt();
        if (count < 1 || count > MAX_ACTION_MEMBERS) return Set.of();
        Set<UUID> hashes = new LinkedHashSet<>(count);
        for (int i = 0; i < count; i++) {
            if (!hashes.add(new UUID(buf.readVarLong(), buf.readVarLong()))) return Set.of();
        }
        return hashes;
    }

    static byte[] randomGarbage() {
        byte[] garbage = new byte[16 + RANDOM.nextInt(48)];
        RANDOM.nextBytes(garbage);
        return garbage;
    }

    private static int getChunkSize() {
        return Config.LOW_BANDWIDTH_USAGE ? LOW_BANDWIDTH_CHUNK_SIZE : DEFAULT_CHUNK_SIZE;
    }

    private static boolean isActive(UUID playerId, PlayerSyncState state) {
        return SYNC_STATES.get(playerId) == state && state.catalog == ServerModelManager.catalogIdentity()
            && state.policy != null
            && state.policy == ModelSession.contentPolicy(state.player);
    }

    private static boolean isTimedOut(PlayerSyncState state) {
        long timeoutMillis = Config.PLAYER_SYNC_TIMEOUT * 1000L;
        return timeoutMillis > 0L && System.currentTimeMillis() - state.lastTouched > timeoutMillis;
    }

    private static final class PlayerSyncState {

        private final EntityPlayerMP player;
        private final String playerName;
        private final int sessionId;
        private final byte[] clientCacheKey;
        private final Object catalog = ServerModelManager.catalogIdentity();
        private final ModelSession.ContentPolicy policy;
        private final Runnable published;
        private final List<PublishedModel> allowedModels = new ArrayList<>();
        /** 评审 15：hash 对 → 已授权模型；chunk 请求只查表，不再线性扫描。 */
        private final Map<UUID, OpenYsmSyncInfo> allowedByHash = new HashMap<>();
        private byte[] key1;
        private byte[] clientNextKey;
        private volatile int step = 1;
        private volatile long lastTouched = System.currentTimeMillis();

        private PlayerSyncState(EntityPlayerMP player, int sessionId, byte[] clientCacheKey) {
            this.player = player;
            this.playerName = player.getCommandSenderName();
            this.sessionId = sessionId;
            this.clientCacheKey = clientCacheKey;
            this.policy = ModelSession.contentPolicy(player);
            this.published = ServerPreviews.publication(player, true);
        }

        private void touch() {
            this.lastTouched = System.currentTimeMillis();
        }

        private void indexAllowedModels() {
            allowedByHash.clear();
            for (var entry : allowedModels) {
                var info = entry.info();
                allowedByHash.put(new UUID(info.getHash1(), info.getHash2()), info);
            }
        }
    }
}
