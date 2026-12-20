package com.fox.ysmu.model;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.ServerModelManager.Catalog;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.model.preview.PreviewAccess;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewSource;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.preview.ServerPreviewWork;
import com.fox.ysmu.model.upload.ServerModelUploadManager;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.PreviewPacket;
import com.fox.ysmu.network.message.PreviewPacket.Assembly;
import com.fox.ysmu.network.message.PreviewPacket.Clientbound;
import com.fox.ysmu.network.message.PreviewPacket.Frame;
import com.fox.ysmu.network.message.PreviewPacket.Kind;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Fragment;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;

/**
 * ServerModelService.java:607-619 and ServerAssetTransfers.java:385-735. Decisions and publication
 * belong to the server thread. Decode and image preparation run under the shared preview work budget.
 */
public final class ServerPreviews {

    private static final Map<NetHandlerPlayServer, Session> SESSIONS = new IdentityHashMap<>();
    private static ServerPreviewWork work;

    private ServerPreviews() {}

    /** Both 1.7 model transports publish independently. Bind each publication to its original catalog and handler. */
    public static Runnable publication(EntityPlayerMP player, boolean open) {
        var connection = player.playerNetServerHandler;
        var catalog = ServerModelManager.previewCatalog();
        return () -> DeferredWork.server(() -> {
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
        });
    }

    public static boolean start(EntityPlayerMP player) {
        Session owner = SESSIONS.get(player.playerNetServerHandler);
        if (owner == null || owner.player() != player || !owner.ready() || !owner.authorized()) return false;
        owner.send(new Frame(Kind.START, 0));
        return true;
    }

    public static void receive(NetHandlerPlayServer connection, Frame frame) {
        Session owner = SESSIONS.get(connection);
        if (owner == null || !owner.ready()) {
            var player = ServerModelManager.currentPlayerFor(connection);
            if (player != null && ModelSession.active(player) && ServerModelUploadManager.clientSupportsUpload(player))
                NetworkHandler.sendToClientPlayer(
                    new Clientbound(new Frame(Kind.RESULT, frame.id(), null, Status.STALE)),
                    player);
            return;
        }
        owner.receive(frame);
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

    private static final class Session {

        final NetHandlerPlayServer connection;
        final Catalog catalog;
        boolean legacy, open;
        long highWater;
        Job management, presentation;

        Session(NetHandlerPlayServer connection, Catalog catalog) {
            this.connection = connection;
            this.catalog = catalog;
        }

        EntityPlayerMP player() {
            return ServerModelManager.currentPlayerFor(connection);
        }

        boolean ready() {
            var player = player();
            return SESSIONS.get(connection) == this && legacy
                && (!Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL || open)
                && catalog == ServerModelManager.previewCatalog()
                && !ServerModelManager.isStartupReloading()
                && player != null
                && ModelSession.active(player)
                && ServerModelUploadManager.clientSupportsUpload(player);
        }

        boolean authorized() {
            var player = player();
            return player != null && player.canCommandSenderUseCommand(2, "ysm");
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
            var player = player();
            if (SESSIONS.get(connection) == this && player != null && ModelSession.active(player))
                NetworkHandler.sendToClientPlayer(new Clientbound(message), player);
        }

        void respond(long id, Status status) {
            send(new Frame(Kind.RESULT, id, null, status));
        }

        void receive(Frame frame) {
            if (frame.kind() == Kind.CANCEL || frame.kind() == Kind.UPLOAD) {
                Job job = frame.kind() == Kind.CANCEL && presentation != null && presentation.id == frame.id()
                    ? presentation
                    : management;
                if (job == null || job.id != frame.id()) return;
                if (frame.kind() == Kind.CANCEL) job.close();
                else job.upload(frame);
                return;
            }
            if (frame.id() <= highWater) {
                // ServerAssetTransfers.java:462-473. A replay must describe the very same operation.
                var previous = management != null && management.id == frame.id() ? management : presentation;
                if (previous != null && previous.id == frame.id()
                    && (previous.operation != frame.kind() || !Objects.equals(previous.key, frame.key())
                        || previous.requestedSize != frame.total()))
                    previous.finish(Status.INVALID_REQUEST);
                return;
            }
            highWater = frame.id();
            boolean display = frame.kind() == Kind.REQUEST;
            PreviewKey current = frame.key() == null ? null
                : published(
                    frame.key()
                        .model());
            var admission = PreviewAccess.check(ready(), authorized(), frame.kind(), frame.key(), current);
            if (admission != Status.OK) {
                respond(frame.id(), admission);
                return;
            }
            if ((display ? presentation : management) != null) {
                respond(frame.id(), Status.BUSY);
                return;
            }
            // ServerAssetTransfers.java:1049-1087 serves ordinary display requests separately from management.
            if (work == null && !display) work = new ServerPreviewWork();
            var lease = display ? null : work.acquire(frame.kind() == Kind.QUERY, frame.total());
            if (!display && lease == null) {
                respond(frame.id(), Status.BUSY);
                return;
            }
            var job = new Job(this, frame, lease);
            if (display) presentation = job;
            else management = job;
            try {
                if (frame.kind() == Kind.QUERY) job.query();
                else job.probe();
            } catch (RuntimeException failure) {
                job.finish(Status.UNAVAILABLE);
            }
        }

        void close() {
            if (management != null) management.close();
            if (presentation != null) presentation.close();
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
        final boolean display;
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
            this.display = operation == Kind.REQUEST;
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
                    byte[] cached = owner.read(key, display);
                    DeferredWork.server(() -> {
                        if (!current()) {
                            finish(Status.STALE);
                        } else if (display) {
                            if (cached == null) {
                                close();
                                // 1.7 EntityPlayerSP always answers level 0. Carry the server-side tooltip permission.
                                owner.send(
                                    new Frame(
                                        Kind.ABSENT,
                                        id,
                                        null,
                                        owner.authorized() ? Status.OK : Status.UNAUTHORIZED));
                            } else dispatch(null, cached);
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
            if (display) ThreadTools.THREAD_POOL.execute(read);
            else lease.execute(read);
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
                    if (!session.ready() || !key.equals(session.published(key.model()))) continue;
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
            if (display) owner.presentation = null;
            else owner.management = null;
            if (lease != null) lease.close();
        }
    }

    /** All large replies share the connection's ordinary 1.7 transfer and bandwidth budget. */
    private static final class Reply implements ServerModelTransferExecutor.TransferJob {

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

        @Override
        public Fragment buildFragment(int maxFrameBytes) {
            // PreviewPacket.toBytes writes 18 header bytes in addition to the FML discriminator.
            int header = 19;
            Frame frame;
            int next;
            int size;
            boolean last;
            if (image != null) {
                int length = Math
                    .min(image.length - offset, Math.min(PreviewPacket.FRAGMENT_BYTES, maxFrameBytes - header));
                if (length <= 0) throw new IllegalStateException("Channel cannot fit a preview fragment");
                next = offset + length;
                frame = new Frame(
                    job.display ? Kind.IMAGE : Kind.MAIN,
                    job.id,
                    null,
                    Status.OK,
                    image.length,
                    offset,
                    Arrays.copyOfRange(image, offset, next));
                size = header + length;
                last = next == image.length;
            } else {
                if (offset >= rows.size()) return null;
                next = offset + 1;
                frame = rows.get(offset);
                size = frame.key() == null ? header
                    : header + 4
                        + frame.key()
                            .model()
                            .getBytes(StandardCharsets.UTF_8).length
                        + frame.key()
                            .signature()
                            .getBytes(StandardCharsets.UTF_8).length;
                last = next == rows.size();
            }
            return new Fragment(size, last, () -> {
                // The worker moved this visit to the server thread. Re-resolve the exact connection,
                // catalog and permission at the last possible point, before touching the cursor.
                if (!job.current()) {
                    job.finish(Status.STALE);
                    return false;
                }
                job.owner.send(frame);
                job.touched = System.nanoTime();
                offset = next;
                return true;
            });
        }

        @Override
        public void failed(Throwable failure) {
            DeferredWork.server(() -> job.finish(Status.UNAVAILABLE));
        }

        @Override
        public void close() {
            DeferredWork.server(job::close);
        }
    }
}
