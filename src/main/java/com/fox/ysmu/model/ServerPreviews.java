package com.fox.ysmu.model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;

import com.fox.ysmu.Config;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.ServerModelManager.Catalog;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.model.format.MxcCatalogSource;
import com.fox.ysmu.model.preview.PreviewAccess;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewSource;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.preview.ServerPreviewWork;
import com.fox.ysmu.model.resource.mxc.MxcPresentation;
import com.fox.ysmu.model.upload.ServerModelUploadManager;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.PresentationPacket;
import com.fox.ysmu.network.message.PresentationPacket.Delivery;
import com.fox.ysmu.network.message.PresentationPacket.Icon;
import com.fox.ysmu.network.message.PresentationPacket.Member;
import com.fox.ysmu.network.message.PresentationPacket.Page;
import com.fox.ysmu.network.message.PresentationPacket.Part;
import com.fox.ysmu.network.message.PreviewPacket;
import com.fox.ysmu.network.message.PreviewPacket.Assembly;
import com.fox.ysmu.network.message.PreviewPacket.Clientbound;
import com.fox.ysmu.network.message.PreviewPacket.Frame;
import com.fox.ysmu.network.message.PreviewPacket.Kind;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.network.message.S2CPreviewCatalog;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Fragment;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;
import com.google.common.base.Utf8;

/**
 * ServerModelService.java:607-619 and ServerAssetTransfers.java:385-735. Decisions and publication
 * belong to the server thread. Decode and image preparation run under the shared preview work budget.
 */
public final class ServerPreviews {

    private static final Map<NetHandlerPlayServer, Session> SESSIONS = new IdentityHashMap<>();
    private static ServerPreviewWork work;

    private ServerPreviews() {}

    /** Queue the original catalog and handler before handing packet 03 to Netty. */
    public static Runnable publication(EntityPlayerMP player, boolean open) {
        var connection = player.playerNetServerHandler;
        var catalog = ServerModelManager.previewCatalog();
        return () -> DeferredWork.server(() -> publish(connection, catalog, open));
    }

    /** The legacy dispatcher admits the catalog on the server thread, before processing another request. */
    public static void publishLegacy(EntityPlayerMP player) {
        publish(player.playerNetServerHandler, ServerModelManager.previewCatalog(), false);
    }

    // SessionProtocolHandler.java:422-431,437-445 and ServerModelSession.java:191-199,258-273. Display
    // access follows the committed catalog. Neither cache processing nor client feedback is a prerequisite.
    private static void publish(NetHandlerPlayServer connection, Catalog catalog, boolean open) {
        if (catalog != ServerModelManager.previewCatalog() || connection == null
            || !ModelSession.active(ServerModelManager.currentPlayerFor(connection))) return;
        var session = SESSIONS.get(connection);
        if (session == null || session.catalog != catalog) {
            if (session != null) session.close();
            session = new Session(connection, catalog);
            SESSIONS.put(connection, session);
        }
        if (open) session.open = true;
        else session.legacy = true;
        // ServerModelSession.java:191-199. A locked entry can request PREVIEW after publication.
        // Do not put its identity into either 1.7 cache offer, even when the file is cached locally.
        var player = session.player();
        var policy = ModelSession.contentPolicy(player);
        if (policy != null && !policy.denied()
            .isEmpty()) {
            var entries = new ArrayList<S2CPreviewCatalog.Entry>();
            for (var key : session.displayOnly(policy.denied(), open)) {
                var location = ServerModelManager.registeredLocation(catalog, key.model());
                if (location != null && location.value()
                    .getBytes(StandardCharsets.UTF_8).length <= PreviewKey.MAX_NAME_BYTES)
                    entries.add(new S2CPreviewCatalog.Entry(key, location));
            }
            for (var page : S2CPreviewCatalog.pages(entries)) {
                NetworkHandler.sendToClientPlayer(page, player);
            }
        }
    }

    public static boolean start(EntityPlayerMP player) {
        Session owner = SESSIONS.get(player.playerNetServerHandler);
        if (owner == null || owner.player() != player || !owner.ready() || !owner.authorized()) return false;
        owner.send(new Frame(Kind.START, 0));
        return true;
    }

    public static void receive(NetHandlerPlayServer connection, Frame frame) {
        Session owner = activeOwner(connection, frame.id());
        if (owner != null) owner.receive(frame);
    }

    public static void receive(NetHandlerPlayServer connection, Page page) {
        Session owner = activeOwner(connection, page.id());
        if (owner != null) owner.request(page);
    }

    private static Session activeOwner(NetHandlerPlayServer connection, long id) {
        Session owner = SESSIONS.get(connection);
        if (owner == null || !owner.active()) {
            var player = ServerModelManager.currentPlayerFor(connection);
            if (player != null && ModelSession.active(player) && ServerModelUploadManager.clientSupportsUpload(player))
                NetworkHandler
                    .sendToClientPlayer(new Clientbound(new Frame(Kind.RESULT, id, null, Status.STALE)), player);
            return null;
        }
        return owner;
    }

    public static void disconnected(EntityPlayerMP player) {
        var retired = SESSIONS.remove(player.playerNetServerHandler);
        if (retired != null) retired.close();
    }

    public static void sweep() {
        SESSIONS.values()
            .removeIf(owner -> {
                if (owner.catalog != ServerModelManager.previewCatalog() || !ModelSession.active(owner.player())) {
                    owner.close();
                    return true;
                }
                if (owner.management != null) owner.management.expire();
                if (owner.presentation != null) owner.presentation.expire();
                return false;
            });
    }

    public static void close() {
        SESSIONS.values()
            .forEach(Session::close);
        SESSIONS.clear();
        if (work != null) {
            work.close();
            work = null;
        }
    }

    static final class Session {

        final NetHandlerPlayServer connection;
        final Catalog catalog;
        boolean legacy, open;
        long highWater;
        Job management;
        PageJob presentation;

        Session(NetHandlerPlayServer connection, Catalog catalog) {
            this.connection = connection;
            this.catalog = catalog;
        }

        EntityPlayerMP player() {
            return ServerModelManager.currentPlayerFor(connection);
        }

        boolean active() {
            var player = player();
            return SESSIONS.get(connection) == this && catalog == ServerModelManager.previewCatalog()
                && !ServerModelManager.isStartupReloading()
                && player != null
                && ModelSession.active(player)
                && ServerModelUploadManager.clientSupportsUpload(player);
        }

        // Management lists every model and needs all enabled 1.7 catalogs. A page needs only its own members.
        boolean completeCatalog() {
            return legacy && (!Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL || open);
        }

        boolean ready() {
            return completeCatalog() && active();
        }

        boolean authorized() {
            var player = player();
            return player != null && player.canCommandSenderUseCommand(2, "ysm");
        }

        List<PreviewKey> displayOnly(Set<String> denied, boolean openChannel) {
            if (openChannel ? !open : !legacy) return List.of();
            var keys = new ArrayList<PreviewKey>();
            String intrinsic = ExtendedModelInfo.intrinsicDefaultModelId()
                .getResourcePath();
            for (String id : denied) {
                if (intrinsic.equals(id) || id.getBytes(StandardCharsets.UTF_8).length > PreviewKey.MAX_NAME_BYTES)
                    continue;
                boolean usesOpen = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL && catalog.syncModels.containsKey(id);
                if (usesOpen != openChannel) continue;
                var key = published(id);
                if (key != null) keys.add(key);
            }
            return keys;
        }

        PreviewKey published(String id) {
            var info = catalog.models.get(id);
            // ServerModelSession.java:191-214 permits PREVIEW independently of ordinary model access.
            // Source requests are separately level-2 checked on admission and at every delivery.
            if (info == null) return null;
            return PreviewKey.of(id, info, Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL ? catalog.syncModels.get(id) : null);
        }

        // ServerResourceRuntime.java:154-157. Consult this session's admitted catalog, never the
        // current scan, a client-supplied path, or a connection's advertised location.
        PreviewStore store(PreviewKey key) {
            return PreviewStore.server()
                .forCatalog(ServerModelManager.registeredLocation(catalog, key.model()));
        }

        byte[] read(PreviewKey key, boolean display) throws IOException {
            var info = catalog.models.get(key.model());
            if (info == null) throw new IOException("Missing preview catalog member");
            return store(key).readPublished(key, info.getThumbnail(), display);
        }

        void send(Frame message) {
            if (SESSIONS.get(connection) != this) return;
            var player = player();
            if (player != null && ModelSession.active(player))
                NetworkHandler.sendToClientPlayer(new Clientbound(message), player);
        }

        void respond(long id, Status status) {
            send(new Frame(Kind.RESULT, id, null, status));
        }

        // ServerAssetTransfers.java:877-904. Use the authoritative channel, never the requested signature.
        // Preview display does not require the administrator permission used for repair and its tooltip.
        Status validatePreview(PreviewKey key) {
            var current = published(key.model());
            if (current == null && Config.RESTRICTED_AUTH) return Status.UNAUTHORIZED;
            boolean usesOpen = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL && catalog.syncModels.containsKey(key.model());
            if (!(usesOpen ? open : legacy)) return Status.STALE;
            return PreviewAccess.check(true, false, Kind.REQUEST, key, current);
        }

        // ServerAssetTransfers.java:299-377,877-947. All descriptors must match the admitted catalog before I/O.
        Status validate(Member member) {
            if (member.preview() != null) return validatePreview(member.preview());
            if (!open || !Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL) return Status.STALE;
            if (member.icon() != null) {
                var icon = member.icon();
                if (!catalog.models.containsKey(
                    icon.model()
                        .model()))
                    return Config.RESTRICTED_AUTH ? Status.UNAUTHORIZED : Status.NOT_FOUND;
                return iconSource(icon) == null ? Status.INVALID_REQUEST : Status.OK;
            }
            var pack = catalog.packs.get(
                member.cover()
                    .hierarchy());
            if (pack == null) return Status.NOT_FOUND;
            return member.cover()
                .equals(pack.cover) ? Status.OK : Status.INVALID_REQUEST;
        }

        // ServerModelSession.java:191-199 and ServerAssetTransfers.java:881-917. Published presentation
        // images need no runtime grant. Packet 03 advertises only direct sources eligible for transfer.
        MxcCatalogSource iconSource(Icon icon) {
            var key = icon.model();
            var id = key.model();
            var info = catalog.models.get(id);
            var sync = catalog.syncModels.get(id);
            if (info == null || sync == null
                || !id.equals(sync.getModelId())
                || !key.equals(PreviewKey.of(id, info, sync))) return null;
            var source = info.getMxcSource();
            var identity = icon.identity();
            if (source == null || !source.allowedForTransfer()
                || !identity.modelId()
                    .equals(source.modelId())
                || !identity.containerId()
                    .equals(source.containerId())
                || identity.prefixLength() != source.metadataPrefixLength()) return null;
            return source;
        }

        void request(Page page) {
            if (page.id() <= highWater) {
                // ServerAssetTransfers.java:299-315,1223-1234. A rejected id must be terminal.
                // An exact replay of the active 1.7 request still has its original reply coming.
                if (presentation != null && page.id() == presentation.page.id()) {
                    if (!page.equals(presentation.page)) presentation.finish(Status.INVALID_REQUEST);
                } else if (management != null && page.id() == management.id) management.finish(Status.INVALID_REQUEST);
                else respond(page.id(), Status.INVALID_REQUEST);
                return;
            }
            highWater = page.id();
            if (presentation != null) {
                respond(page.id(), Status.BUSY);
                return;
            }
            for (var member : page.members()) {
                var status = validate(member);
                if (status != Status.OK) {
                    respond(page.id(), status);
                    return;
                }
            }
            presentation = new PageJob(this, page);
            try {
                ThreadTools.THREAD_POOL.execute(presentation::prepare);
            } catch (RuntimeException rejected) {
                presentation.finish(Status.UNAVAILABLE);
            }
        }

        void receive(Frame frame) {
            if (frame.kind() == Kind.REQUEST) {
                request(new Page(frame.id(), List.of(new Member(0, frame.key()))));
                return;
            }
            if (presentation != null && presentation.page.id() == frame.id()) {
                if (frame.kind() == Kind.CANCEL) presentation.retire();
                else presentation.finish(Status.INVALID_REQUEST);
                return;
            }
            if (frame.kind() == Kind.CANCEL || frame.kind() == Kind.UPLOAD) {
                Job job = management;
                if (job == null || job.id != frame.id()) return;
                if (frame.kind() == Kind.CANCEL) job.close();
                else job.upload(frame);
                return;
            }
            if (frame.id() <= highWater) {
                // ServerAssetTransfers.java:462-473. A replay must describe the very same operation.
                var previous = management;
                if (previous != null && previous.id == frame.id()
                    && (previous.operation != frame.kind() || !Objects.equals(previous.key, frame.key())
                        || previous.requestedSize != frame.total()))
                    previous.finish(Status.INVALID_REQUEST);
                return;
            }
            highWater = frame.id();
            PreviewKey current = frame.key() == null ? null
                : published(
                    frame.key()
                        .model());
            var admission = PreviewAccess.check(ready(), authorized(), frame.kind(), frame.key(), current);
            if (admission != Status.OK) {
                respond(frame.id(), admission);
                return;
            }
            if (management != null) {
                respond(frame.id(), Status.BUSY);
                return;
            }
            // ServerAssetTransfers.java:1049-1087 serves ordinary display requests separately from management.
            if (work == null) work = new ServerPreviewWork();
            var lease = work.acquire(frame.kind() == Kind.QUERY, frame.total());
            if (lease == null) {
                respond(frame.id(), Status.BUSY);
                return;
            }
            var job = new Job(this, frame, lease);
            management = job;
            try {
                if (frame.kind() == Kind.QUERY) job.query();
                else job.probe();
            } catch (RuntimeException failure) {
                job.finish(Status.UNAVAILABLE);
            }
        }

        void close() {
            if (management != null) management.close();
            // ClientAssetTransfer.java:408-432. A catalog can be replaced while its client still
            // has the same connection. Complete the old page even if dispatch has not started yet.
            if (presentation != null) presentation.finish(Status.STALE);
        }
    }

    /**
     * ServerAssetTransfers.java:299-377,950-1005. Prepare a page off the game thread, then hand the
     * complete page to the existing paced dispatcher. No source path or upload lease comes from the client.
     */
    static final class PageJob implements ServerModelTransferExecutor.TransferJob {

        private final Session owner;
        private final Page page;
        private byte[][] images;
        private volatile boolean closed;
        private volatile long touched = System.nanoTime();
        private int index;
        private int offset;
        private int records;

        PageJob(Session owner, Page page) {
            this.owner = owner;
            this.page = page;
        }

        void prepare() {
            try {
                var prepared = new byte[page.members()
                    .size()][];
                var status = prepareImages(prepared);
                if (closed) return;
                if (status == Status.OK) DeferredWork.server(() -> dispatch(prepared));
                else DeferredWork.server(() -> finish(status));
            } catch (IOException | RuntimeException | LinkageError error) {
                DeferredWork.server(() -> finish(Status.UNAVAILABLE));
            }
        }

        // ServerAssetTransfers.java:318-355,907-933,1469-1478. On 1.7 each direct source reopens its
        // verified prefix on the worker. Group all its slots so one page reads each prefix and blob once.
        Status prepareImages(byte[][] prepared) throws IOException {
            var icons = new IdentityHashMap<MxcCatalogSource, List<Integer>>();
            long total = 0;
            for (int i = 0; i < prepared.length; i++) {
                var member = page.members()
                    .get(i);
                if (member.icon() == null) continue;
                var source = owner.iconSource(member.icon());
                if (source == null) return Status.INVALID_REQUEST;
                icons.computeIfAbsent(source, ignored -> new ArrayList<>())
                    .add(i);
                // Page has already bounded the sum of all declared icon and cover sizes.
                total += member.limit();
            }
            for (var entry : icons.entrySet()) {
                if (closed) return Status.STALE;
                try (var opened = entry.getKey()
                    .open()) {
                    var container = opened.container();
                    var declared = MxcPresentation.declarations(container);
                    for (int index : entry.getValue()) {
                        var requested = page.members()
                            .get(index)
                            .icon()
                            .chunk();
                        if (!declared.contains(requested.name())
                            || !MxcAssetPacket.matches(requested, container.chunkInfo(requested.name())))
                            return Status.INVALID_REQUEST;
                    }
                    var images = new HashMap<String, byte[]>();
                    for (int index : entry.getValue()) {
                        if (closed) return Status.STALE;
                        var name = page.members()
                            .get(index)
                            .icon()
                            .chunk()
                            .name();
                        var data = images.get(name);
                        if (data == null) {
                            data = container.storedForTransfer(container.chunkInfo(name));
                            images.put(name, data);
                        }
                        prepared[index] = data;
                        touched = System.nanoTime();
                    }
                }
            }
            for (int i = 0; i < prepared.length; i++) {
                if (closed) return Status.STALE;
                Member member = page.members()
                    .get(i);
                if (member.icon() != null) continue;
                byte[] data;
                if (member.preview() != null) {
                    data = owner.read(member.preview(), true);
                } else {
                    var pack = owner.catalog.packs.get(
                        member.cover()
                            .hierarchy());
                    if (pack == null || !member.cover()
                        .equals(pack.cover)) throw new IOException("Pack left the admitted catalog");
                    try {
                        data = pack.readCover();
                    } catch (IOException | SecurityException unavailable) {
                        data = null;
                    }
                }
                if (data != null && (data.length == 0 || data.length > member.limit()
                    || (total += data.length) > PresentationPacket.MAX_BYTES))
                    throw new IOException("Presentation exceeds transfer limits");
                prepared[i] = data;
                touched = System.nanoTime();
            }
            return Status.OK;
        }

        // ServerAssetTransfers.java:1130-1147,1156-1190. Only the server thread owns submitted images.
        // A cancelled page can still be queued behind a large legacy download, so drop it on cancellation.
        private void dispatch(byte[][] prepared) {
            if (!current()) {
                finish(Status.STALE);
                return;
            }
            images = prepared;
            try {
                if (!ServerModelTransferExecutor.enqueue(owner.player(), List.of(this))) finish(Status.BUSY);
            } catch (RuntimeException rejected) {
                finish(Status.BUSY);
            }
        }

        private boolean current() {
            return !closed && owner.presentation == this && owner.active();
        }

        @Override
        public boolean onServerThread() {
            return true;
        }

        @Override
        public boolean isCancelled() {
            return closed || owner.catalog != ServerModelManager.previewCatalog()
                || !owner.connection.netManager.isChannelOpen();
        }

        // RangePacket.java:98-115, MissingPreviewPacket.java:78-95. A prepared 1.7 page already
        // owns the data and the envelope is fixed width, including an empty reply for a missing image.
        private int fragmentSize(int maxFrameBytes) {
            int header = PresentationPacket.REPLY_OVERHEAD;
            if (maxFrameBytes < header || records >= PresentationPacket.MAX_RECORDS)
                throw new IllegalStateException("Presentation cannot fit the transport budget");
            var data = images[index];
            if (data == null) return 0;
            int length = Math.min(data.length - offset, Math.min(PreviewPacket.FRAGMENT_BYTES, maxFrameBytes - header));
            if (length <= 0) throw new IllegalStateException("Cannot fit presentation payload");
            return length;
        }

        @Override
        public long estimateFrameBytes(int maxFrameBytes) {
            return PresentationPacket.REPLY_OVERHEAD + fragmentSize(maxFrameBytes);
        }

        @Override
        public Fragment buildFragment(int maxFrameBytes) {
            int length = fragmentSize(maxFrameBytes);
            var member = page.members()
                .get(index);
            var data = images[index];
            final int next;
            final boolean last;
            final Delivery delivery;
            if (data == null) {
                delivery = member.preview() == null ? Delivery.UNAVAILABLE : Delivery.ABSENT;
                last = true;
                next = 0;
            } else {
                delivery = Delivery.DATA;
                next = offset + length;
                last = next == data.length;
            }
            boolean finished = last && index + 1 == images.length;
            return new Fragment(PresentationPacket.REPLY_OVERHEAD + length, finished, () -> {
                if (!current() || owner.validate(member) != Status.OK) {
                    finish(Status.STALE);
                    return false;
                }
                // This 1.7 envelope has no variable header. Copy partial slices only after the final
                // water check. A complete image is already owned by this page and stays immutable.
                byte[] bytes = data == null ? new byte[0]
                    : offset == 0 && last ? data : Arrays.copyOfRange(data, offset, next);
                var part = new Part(
                    page.id(),
                    member.key(),
                    offset,
                    last,
                    delivery,
                    delivery == Delivery.ABSENT && owner.authorized(),
                    bytes);
                NetworkHandler.sendToClientPlayer(new PresentationPacket.Clientbound(part), owner.player());
                touched = System.nanoTime();
                records++;
                if (last) {
                    images[index++] = null;
                    offset = 0;
                } else offset = next;
                if (finished) retire();
                return true;
            });
        }

        // ServerAssetTransfers.java:1156-1191 and ResourceDispatchWorker.java:264-275,315-327.
        // Admission to the FIFO is not wire progress. Keep the 1.7 worker and in-flight idle
        // guards, but exclude the time a prepared page waits behind earlier transfers.
        static boolean timedOut(boolean dispatched, int records, long idleNanos) {
            return (!dispatched || records > 0) && Config.PLAYER_SYNC_TIMEOUT > 0
                && idleNanos > TimeUnit.SECONDS.toNanos(Config.PLAYER_SYNC_TIMEOUT);
        }

        void expire() {
            if (!current() || timedOut(images != null, records, System.nanoTime() - touched)) finish(Status.STALE);
        }

        void finish(Status status) {
            if (closed) return;
            retire();
            // ServerAssetTransfers.java:1277-1285. A closing channel cannot block session cleanup.
            try {
                owner.respond(page.id(), status);
            } catch (RuntimeException unavailable) {
                ysmu.LOG.warn("Could not send presentation failure for page {}", page.id(), unavailable);
            }
        }

        private void retire() {
            closed = true;
            images = null;
            if (owner.presentation == this) owner.presentation = null;
        }

        @Override
        public void failed(Throwable failure) {
            DeferredWork.server(() -> finish(Status.UNAVAILABLE));
        }

        @Override
        public void close() {
            // ServerAssetTransfers.java:1207-1220. A detached batch can close off-thread before
            // sending a fragment. Report the failure on its owner unless already cancelled or done.
            if (!closed) DeferredWork.server(() -> finish(Status.STALE));
        }
    }

    private static final class Job {

        final Session owner;
        final long id;
        final PreviewKey key;
        final PreviewStore store;
        final ServerPreviewWork.Lease lease;
        final Kind operation;
        final int requestedSize;
        final AtomicReference<PreviewStore.Staged> staged = new AtomicReference<>();
        volatile boolean closed;
        volatile long touched = System.nanoTime();
        Assembly assembly;

        Job(Session owner, Frame request, ServerPreviewWork.Lease lease) {
            this.owner = owner;
            this.id = request.id();
            this.key = request.key();
            this.store = key == null ? null : owner.store(key);
            this.lease = lease;
            this.operation = request.kind();
            this.requestedSize = request.total();
        }

        boolean current() {
            return !closed && PreviewAccess.check(
                owner.ready(),
                owner.authorized(),
                operation,
                key,
                key == null ? null : owner.published(key.model())) == Status.OK;
        }

        void query() {
            if (owner.catalog.models.size() > PreviewPacket.MAX_MEMBERS) {
                finish(Status.INVALID_REQUEST);
                return;
            }
            var records = new ArrayList<PreviewKey>();
            for (String id : owner.catalog.models.keySet()) {
                var member = owner.published(id);
                if (member != null) records.add(member);
            }
            // ServerAssetTransfers.java:395-399 orders by ModelId, then container identity. A path
            // is the only name available in older catalog entries without an identity declaration.
            records.sort(Comparator.comparing((PreviewKey row) -> {
                var declaration = owner.catalog.declarations.get(row.model());
                return declaration == null || declaration.stableModelId == null || declaration.stableModelId.isEmpty()
                    ? row.model()
                    : declaration.stableModelId;
            })
                .thenComparing(PreviewKey::signature)
                .thenComparing(PreviewKey::model));
            lease.execute(() -> {
                List<Frame> missing = new ArrayList<>();
                for (PreviewKey member : records) {
                    if (closed) return;
                    touched = System.nanoTime();
                    try {
                        if (owner.read(member, false) == null)
                            missing.add(new Frame(Kind.MISSING, id, member, Status.OK));
                    } catch (IOException | RuntimeException failure) {
                        missing.add(new Frame(Kind.MISSING, id, member, Status.UNAVAILABLE));
                    }
                }
                DeferredWork.server(() -> {
                    if (!current()) {
                        finish(Status.STALE);
                        return;
                    }
                    missing.removeIf(
                        row -> !row.key()
                            .equals(
                                owner.published(
                                    row.key()
                                        .model())));
                    missing.add(new Frame(Kind.END, id));
                    dispatch(missing, null);
                });
            });
        }

        void probe() {
            Runnable read = () -> {
                if (closed) return;
                try {
                    byte[] cached = owner.read(key, false);
                    DeferredWork.server(() -> {
                        if (!current()) {
                            finish(Status.STALE);
                        } else if (cached != null) {
                            finish(Status.ALREADY_AVAILABLE);
                        } else if (operation == Kind.MAIN_REQUEST) {
                            preparePrimary();
                        } else {
                            assembly = new Assembly(requestedSize);
                            owner.send(new Frame(Kind.ADMITTED, id));
                        }
                    });
                } catch (IOException | RuntimeException failure) {
                    DeferredWork.server(() -> finish(Status.UNAVAILABLE));
                }
            };
            lease.execute(read);
        }

        // A management request is fixed to the player target and the effective default texture.
        // The worker never consults a client-provided path, selection, grant or alternative texture.
        void preparePrimary() {
            var info = owner.catalog.models.get(key.model());
            var open = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL ? owner.catalog.syncModels.get(key.model()) : null;
            var identity = ServerModelSelectors.identity(owner.catalog.declarations.get(key.model()));
            var player = owner.player()
                .getUniqueID();
            try {
                lease.execute(() -> {
                    if (closed) return;
                    try {
                        byte[] payload = PreviewSource.read(key, info, open, player, identity)
                            .encode(key);
                        DeferredWork.server(() -> {
                            if (!current()) finish(Status.STALE);
                            else dispatch(null, payload);
                        });
                    } catch (Exception | LinkageError failure) {
                        ysmu.LOG.warn("Cannot prepare the player preview for {}", key.model(), failure);
                        DeferredWork.server(() -> finish(Status.UNAVAILABLE));
                    }
                });
            } catch (RuntimeException rejected) {
                finish(Status.BUSY);
            }
        }

        void dispatch(List<Frame> rows, byte[] image) {
            try {
                var reply = new Reply(this, rows, image);
                if (!ServerModelTransferExecutor.enqueue(owner.player(), List.of(reply))) finish(Status.BUSY);
            } catch (RuntimeException rejected) {
                finish(Status.BUSY);
            }
        }

        void upload(Frame fragment) {
            // ServerAssetTransfers.java:631-650 also checks duplicates while the worker is staging the image.
            boolean started = assembly != null && assembly.completed() != null;
            if (!current() || assembly == null || !assembly.accept(fragment)) {
                finish(Status.INVALID_REQUEST);
                return;
            }
            if (started) return;
            touched = System.nanoTime();
            byte[] data = assembly.completed();
            if (data == null) return;
            try {
                lease.execute(() -> {
                    try {
                        staged.set(store.stage(key, data));
                        if (closed) discard();
                        else DeferredWork.server(this::commit);
                    } catch (IOException | RuntimeException failure) {
                        // ServerAssetTransfers.java:655-665,684-691. Storage failure is an unavailable
                        // upload, distinct from rejecting malformed fragments during assembly.
                        ysmu.LOG.warn("Preview upload failed for {}", key.model(), failure);
                        DeferredWork.server(() -> finish(Status.UNAVAILABLE));
                    }
                });
            } catch (RuntimeException rejected) {
                finish(Status.BUSY);
            }
        }

        void commit() {
            var proposal = staged.getAndSet(null);
            if (proposal == null) return;
            try (proposal) {
                if (!proposal.commit(this::current)) {
                    finish(Status.STALE);
                    return;
                }
                finish(Status.COMMITTED);
                for (Session session : SESSIONS.values()) {
                    if (!session.active() || session.validatePreview(key) != Status.OK) continue;
                    if (session.management != null && key.equals(session.management.key))
                        session.management.finish(Status.ALREADY_AVAILABLE);
                    session.send(new Frame(Kind.AVAILABLE, 0, key, Status.OK));
                }
            } catch (IOException | RuntimeException failure) {
                ysmu.LOG.warn("Preview commit failed for {}", key.model(), failure);
                finish(Status.UNAVAILABLE);
            }
        }

        void expire() {
            if (!current() || Config.PLAYER_SYNC_TIMEOUT > 0
                && System.nanoTime() - touched > TimeUnit.SECONDS.toNanos(Config.PLAYER_SYNC_TIMEOUT))
                finish(Status.STALE);
        }

        void finish(Status result) {
            if (closed) return;
            close();
            owner.respond(id, result);
        }

        void discard() {
            var proposal = staged.getAndSet(null);
            if (proposal == null) return;
            try {
                proposal.close();
            } catch (IOException failure) {
                ysmu.LOG.warn("Could not remove temporary preview", failure);
            }
        }

        void close() {
            if (closed) return;
            closed = true;
            discard();
            assembly = null;
            owner.management = null;
            lease.close();
        }
    }

    /** All large replies share the connection's ordinary 1.7 transfer and bandwidth budget. */
    private static final class Reply implements ServerModelTransferExecutor.TransferJob {

        // PreviewPacket.java:153-169 writes 18 header bytes in addition to the FML discriminator.
        private static final int HEADER = 19;
        private final Job job;
        private final List<Frame> rows;
        private final byte[] image;
        private final EntityPlayerMP player;
        private int offset;

        Reply(Job job, List<Frame> rows, byte[] image) {
            this.job = job;
            this.rows = rows;
            this.image = image;
            this.player = job.owner.player();
        }

        @Override
        public boolean isCancelled() {
            return job.closed || job.owner.catalog != ServerModelManager.previewCatalog()
                || !NetworkHandler.isChannelOpen(player);
        }

        @Override
        public boolean onServerThread() {
            return true;
        }

        // MissingPreviewPacket.java:78-95, RangePacket.java:98-115 and ResourceDispatchWorker.java:279-324.
        // A 1.7 query sends one keyed row at a time followed by END. A MAIN reply owns the prepared image.
        private int frameBytes(int maxFrameBytes) {
            if (image != null) {
                int length = Math
                    .min(image.length - offset, Math.min(PreviewPacket.FRAGMENT_BYTES, maxFrameBytes - HEADER));
                if (length <= 0) throw new IllegalStateException("Channel cannot fit a preview fragment");
                return HEADER + length;
            }
            if (offset >= rows.size()) return 0;
            var key = rows.get(offset)
                .key();
            return key == null ? HEADER
                : HEADER + 4 + Utf8.encodedLength(key.model()) + Utf8.encodedLength(key.signature());
        }

        @Override
        public long estimateFrameBytes(int maxFrameBytes) {
            return frameBytes(maxFrameBytes);
        }

        @Override
        public Fragment buildFragment(int maxFrameBytes) {
            int size = frameBytes(maxFrameBytes);
            if (size == 0) return null;
            int next = offset + (image == null ? 1 : size - HEADER);
            boolean last = next == (image == null ? rows.size() : image.length);
            return new Fragment(size, last, () -> {
                // The worker moved this visit to the server thread. Re-resolve the exact connection,
                // catalog and permission at the last possible point, before touching the cursor.
                if (!job.current()) {
                    job.finish(Status.STALE);
                    return false;
                }
                // Delay slicing until both the real water check and the permission check passed.
                var frame = image == null ? rows.get(offset)
                    : new Frame(
                        Kind.MAIN,
                        job.id,
                        null,
                        Status.OK,
                        image.length,
                        offset,
                        offset == 0 && last ? image : Arrays.copyOfRange(image, offset, next));
                job.owner.send(frame);
                job.touched = System.nanoTime();
                offset = next;
                // ServerAssetTransfers.java:1193-1204. End the management operation with its final
                // successful submission. The client can immediately ask for the next preview.
                if (last) job.close();
                return true;
            });
        }

        @Override
        public void failed(Throwable failure) {
            DeferredWork.server(() -> job.finish(Status.UNAVAILABLE));
        }

        @Override
        public void close() {
            if (!job.closed) DeferredWork.server(job::close);
        }
    }
}
