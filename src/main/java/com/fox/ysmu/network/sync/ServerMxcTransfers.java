package com.fox.ysmu.network.sync;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.format.MxcCatalogSource;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.resource.mxc.RenderTargetChunkPlan;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.network.message.MxcAssetPacket.Page;
import com.fox.ysmu.network.message.MxcAssetPacket.Part;
import com.fox.ysmu.network.message.MxcAssetPacket.Response;
import com.fox.ysmu.network.message.SyncModelFiles;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Fragment;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.TransferJob;
import com.fox.ysmu.ysmu;

/**
 * ServerAssetTransfers.java:158-297,794-814,1223-1247. Admission and permission checks belong to
 * the server thread. The 1.7 dispatcher holds a single job per page and opens its file on the producer.
 */
public final class ServerMxcTransfers {

    private static final int MAX_ACTIVE_TRANSFERS = 256;
    private static final Map<NetHandlerPlayServer, Session> SESSIONS = new IdentityHashMap<>();

    private ServerMxcTransfers() {}

    private static final class Session {

        final OpenYsmAssetChannel channel;
        final Map<Long, Transfer> active = new ConcurrentHashMap<>();
        long highWater;
        volatile boolean closed;

        Session(OpenYsmAssetChannel channel) {
            this.channel = channel;
        }

        void close() {
            closed = true;
            active.clear();
        }
    }

    private static synchronized Session session(NetHandlerPlayServer handler, OpenYsmAssetChannel channel) {
        var owner = SESSIONS.get(handler);
        if (owner == null || owner.channel != channel) {
            if (owner != null) owner.close();
            owner = new Session(channel);
            SESSIONS.put(handler, owner);
        }
        return owner;
    }

    public static synchronized void disconnect(EntityPlayerMP player) {
        if (player == null) return;
        var owner = SESSIONS.remove(player.playerNetServerHandler);
        if (owner != null) owner.close();
    }

    public static synchronized void clear() {
        SESSIONS.values()
            .forEach(Session::close);
        SESSIONS.clear();
    }

    public static synchronized void cancel(NetHandlerPlayServer handler, OpenYsmAssetChannel channel, long id) {
        var owner = SESSIONS.get(handler);
        if (owner == null || owner.channel != channel || ModelSession.assetChannel(handler.playerEntity) != channel)
            return;
        var transfer = owner.active.remove(id);
        if (transfer != null) transfer.cancelled = true;
    }

    /** ServerAssetTransfers.java:1223-1235,1273-1285. One monotonic stream for this publication. */
    public static void receive(NetHandlerPlayServer handler, OpenYsmAssetChannel channel, Page page) {
        var player = ServerModelManager.currentPlayerFor(handler);
        if (player == null || channel == null
            || !ModelSession.active(player)
            || ModelSession.assetChannel(player) != channel) return;
        var owner = session(handler, channel);
        if (Long.compareUnsigned(page.id(), owner.highWater) <= 0) {
            // ServerAssetTransfers.java:158-171,234-250,1223-1235 and ServerModelService.java:718-730
            // retire an invalid request with the upstream session. The 1.7 channel only has a per-page
            // failure. As for presentations, an exact active replay already has its original reply.
            var active = owner.active.get(page.id());
            if (active != null) {
                if (active.page.equals(page)) return;
                cancel(handler, channel, page.id());
            }
            fail(player, owner, page.id());
            return;
        }
        owner.highWater = page.id();
        if (owner.active.size() >= MAX_ACTIVE_TRANSFERS) {
            fail(player, owner, page.id());
            return;
        }
        Object catalog = ServerModelManager.catalogIdentity();
        var policy = ModelSession.contentPolicy(player);
        List<MxcCatalogSource> sources;
        try {
            sources = sourcesFor(player, policy, page);
        } catch (RuntimeException unavailable) {
            fail(player, owner, page.id());
            return;
        }
        if (sources.isEmpty()) {
            fail(player, owner, page.id());
            return;
        }

        var transfer = new Transfer(handler, player, owner, page, sources, catalog, policy);
        owner.active.put(page.id(), transfer);
        boolean admitted = false;
        try {
            admitted = ServerModelTransferExecutor.enqueue(player, List.of(transfer));
        } finally {
            // ServerModelTransferExecutor adopts the lease only after accepting the entire request.
            if (!admitted) {
                owner.active.remove(page.id(), transfer);
                fail(player, owner, page.id());
            }
        }
    }

    /**
     * ServerAssetTransfers.java:177-224,1292-1313. Page already checks canonical order and wire bounds.
     * Check the byte budget against the winning catalog records before registering a single lease.
     * No partial list reaches the producer if a later entry is missing, denied or stale.
     */
    static List<MxcCatalogSource> sourcesFor(EntityPlayerMP player, ModelSession.ContentPolicy policy, Page page) {
        var prefixes = page.prefixes();
        if (prefixes.isEmpty()) {
            var source = sourceFor(player, policy, page.key(), page.identity());
            return source == null ? List.of() : List.of(source);
        }
        int remaining = MxcAssetPacket.MAX_BYTES;
        var sources = new ArrayList<MxcCatalogSource>(prefixes.size());
        for (var prefix : prefixes) {
            var source = sourceFor(player, policy, prefix.key(), prefix.identity());
            if (source == null || source.metadataPrefixLength() > remaining) return List.of();
            remaining -= source.metadataPrefixLength();
            sources.add(source);
        }
        return List.copyOf(sources);
    }

    // ServerAssetTransfers.java:177-207,256-282. The 1.7 index is permission filtered, so each
    // address must match both the published policy and the player's current grant at admission.
    private static MxcCatalogSource sourceFor(EntityPlayerMP player, ModelSession.ContentPolicy policy, PreviewKey key,
        Identity identity) {
        String id = key.model();
        if (!Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL || policy == null
            || policy.denied()
                .contains(id))
            return null;
        var model = ServerModelManager.CACHE_NAME_INFO.get(id);
        var open = ServerModelManager.OPEN_YSM_SYNC_INFO.get(id);
        if (model == null || open == null
            || !id.equals(open.getModelId())
            || !key.equals(PreviewKey.of(id, model, open))
            || !SyncModelFiles.mayTransferAssets(player, id)) return null;
        var source = model.getMxcSource();
        if (source == null || !source.allowedForTransfer()
            || !identity.modelId()
                .equals(source.modelId())
            || !identity.containerId()
                .equals(source.containerId())
            || identity.prefixLength() != source.metadataPrefixLength()) return null;
        return source;
    }

    private static void fail(EntityPlayerMP player, Session owner, long id) {
        if (owner.closed || ModelSession.assetChannel(player) != owner.channel) return;
        try {
            NetworkHandler.sendToClientPlayer(new Response(Part.failure(id), owner.channel), player);
        } catch (RuntimeException unavailable) {
            ysmu.LOG.debug("Failed to deliver MXC transfer failure {}", id, unavailable);
        }
    }

    private static int capacity(int maxFrameBytes) {
        return Math.min(MxcAssetPacket.FRAGMENT_BYTES, maxFrameBytes - MxcAssetPacket.REPLY_OVERHEAD);
    }

    // MetadataPrefixPacket.java:59-75 and RangePacket.java:98-115. Source identity bounds the prefix.
    // The chunk table is checked on first read. Reserve the longest random 1.7 envelope here, then use
    // Response.framedBytes() for the actual charge. Neither a read nor an encryption is needed to size it.
    static int estimateFrameBytes(Page page, int slot, int offset, int maxFrameBytes) {
        var chunks = page.chunks();
        int size = chunks.isEmpty() ? page.prefixes()
            .get(slot)
            .identity()
            .prefixLength()
            : chunks.get(slot)
                .size();
        int capacity = capacity(maxFrameBytes);
        return capacity <= 0 ? 0 : MxcAssetPacket.REPLY_OVERHEAD + Math.min(size - offset, capacity);
    }

    private static final class Transfer extends PagePacket {

        private final NetHandlerPlayServer handler;
        private final EntityPlayerMP player;
        private final Session owner;
        private final Object catalog;
        private final ModelSession.ContentPolicy policy;

        Transfer(NetHandlerPlayServer handler, EntityPlayerMP player, Session owner, Page page,
            List<MxcCatalogSource> sources, Object catalog, ModelSession.ContentPolicy policy) {
            super(page, sources, owner.channel);
            this.handler = handler;
            this.player = player;
            this.owner = owner;
            this.catalog = catalog;
            this.policy = policy;
        }

        @Override
        public boolean isCancelled() {
            return super.isCancelled() || owner.closed
                || player.playerNetServerHandler != handler
                || !ModelSession.active(player)
                || ModelSession.assetChannel(player) != owner.channel
                || policy != ModelSession.contentPolicy(player)
                || catalog != ServerModelManager.catalogIdentity();
        }

        @Override
        void send(Response packet) {
            NetworkHandler.sendToClientPlayer(packet, player);
        }

        /** ServerAssetTransfers.java:852-869,1210-1221. Every detached job returns its file and active slot. */
        @Override
        public void close() throws IOException {
            boolean unfinished = !completed && !cancelled;
            try {
                super.close();
            } finally {
                // A policy change can withdraw a member while this channel is still open. Explicit
                // cancellation and disconnect already removed their entries. Fail any remaining child.
                if (owner.active.remove(page.id(), this) && unfinished) fail(player, owner, page.id());
            }
        }
    }

    /**
     * MetadataPrefixPacket.java:31-52,59-78,105-132. One transfer spans ordered members. In 1.7
     * catalog sources reopen a verified prefix lazily, so only the current member occupies memory.
     * The connection lease above owns the Forge submission and the lifetime of the publication.
     */
    static abstract class PagePacket implements TransferJob {

        final Page page;
        private final List<MxcCatalogSource> sources;
        private final OpenYsmAssetChannel channel;
        private final boolean acceptSounds = Config.ACCEPT_SOUND_FX;
        private MxcCatalogSource.Opened opened;
        private byte[] member;
        private int slot;
        private int offset;
        private int records;
        volatile boolean cancelled;
        boolean completed;

        PagePacket(Page page, List<MxcCatalogSource> sources, OpenYsmAssetChannel channel) {
            this.page = page;
            this.sources = sources;
            this.channel = channel;
        }

        abstract void send(Response packet);

        private MxcCatalogSource source() {
            return sources.get(
                page.prefixes()
                    .isEmpty() ? 0 : slot);
        }

        @Override
        public boolean isCancelled() {
            return cancelled || completed
                || !Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL
                || acceptSounds && !Config.ACCEPT_SOUND_FX
                || !source().allowedForTransfer();
        }

        /**
         * ServerAssetTransfers.java:271-291,1017-1077. Match the entire page before sending its first byte.
         * The dispatcher borrows one verified stored member at a time. Only the server table supplies offsets.
         */
        private byte[] readMember() throws IOException {
            var source = source();
            if (page.chunks()
                .isEmpty()) return source.metadataPrefix();
            if (opened == null) {
                opened = source.open();
                var container = opened.container();
                // ModelCacheWriter.java:286-291 strips audio on 1.7. Sources with declared sound
                // already take that path. With sound disabled, also keep unreferenced blobs outside
                // the direct channel. ModelFileView.java:119-154,332-368 lists the published assets.
                var published = acceptSounds ? null : new HashSet<String>();
                if (published != null) {
                    for (var chunk : RenderTargetChunkPlan.publicationChunks(container)) published.add(chunk.name());
                }
                for (var requested : page.chunks()) {
                    if (published != null && !published.contains(requested.name())
                        || !MxcAssetPacket.matches(requested, container.chunkInfo(requested.name())))
                        throw new IOException("MXC descriptor mismatch");
                }
            }
            return opened.container()
                .storedForTransfer(
                    page.chunks()
                        .get(slot));
        }

        @Override
        public long estimateFrameBytes(int maxFrameBytes) {
            if (completed || records >= MxcAssetPacket.MAX_RECORDS) return 0;
            return ServerMxcTransfers.estimateFrameBytes(page, slot, offset, maxFrameBytes);
        }

        @Override
        public Fragment buildFragment(int maxFrameBytes) throws IOException {
            if (isCancelled()) return null;
            int capacity = capacity(maxFrameBytes);
            if (capacity <= 0 || records >= MxcAssetPacket.MAX_RECORDS)
                throw new IOException("MXC fragment exceeds transport bounds");
            if (member == null) {
                member = readMember();
                if (isCancelled()) return null;
            }
            int next = Math.min(member.length, offset + capacity);
            boolean endOfMember = next == member.length;
            var chunks = page.chunks();
            int count = chunks.isEmpty() ? sources.size() : chunks.size();
            boolean last = endOfMember && slot + 1 == count;
            var bytes = offset == 0 && endOfMember ? member : Arrays.copyOfRange(member, offset, next);
            var part = new Part(page.id(), slot, offset, endOfMember, bytes);
            var packet = new Response(part, channel);
            // ResourceDispatchWorker.java:230-370. A paced or unwritable visit may build the same slice
            // again. Only successful submission advances either cursor or spends the fragment budget.
            return new Fragment(packet.framedBytes(), last, () -> {
                if (isCancelled()) return false;
                send(packet);
                records++;
                offset = next;
                if (endOfMember) {
                    member = null;
                    offset = 0;
                    slot++;
                }
                completed = last;
                return true;
            });
        }

        @Override
        public void failed(Throwable failure) {
            ysmu.LOG.debug(
                "Cannot produce MXC page {} for {}",
                page.id(),
                page.key()
                    .model(),
                failure);
        }

        // MetadataPrefixPacket.java:96-103. A built but unsent fragment cannot outlive this packet.
        @Override
        public void close() throws IOException {
            cancelled = true;
            member = null;
            try {
                if (opened != null) opened.close();
            } finally {
                opened = null;
            }
        }
    }
}
