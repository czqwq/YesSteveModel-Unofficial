package com.fox.ysmu.network.sync;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetworkManager;

import com.fox.ysmu.Config;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.message.S2CModelSyncPayload17;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.ysmu;

import io.netty.channel.ChannelOutboundBuffer;

/**
 * 9f11443 network/dispatch/ResourceDispatchWorker.java:39-80,93-158,230-370,441-481,582-616.
 * A server owns one producer and one FIFO per exact connection. Admission transfers every packet in
 * the request or none. The producer owns file cursors until the last fragment is submitted or retired.
 * Preview delivery alone needs a server-thread visit to revalidate its permission on this host.
 */
public final class ServerModelTransferExecutor {

    static final int MAX_FRAME_BYTES = S2CModelSyncPayload17.MAX_SYNC_PAYLOAD_BYTES;
    static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final Field PENDING_BYTES = findPendingBytes();
    private static volatile Worker current;

    private ServerModelTransferExecutor() {}

    public static synchronized void start() {
        if (current != null) return;
        var worker = new Worker(ServerModelTransferExecutor::settings, System::nanoTime, DeferredWork::server);
        worker.start();
        current = worker;
    }

    public static void stop() {
        Worker worker;
        synchronized (ServerModelTransferExecutor.class) {
            worker = current;
            current = null;
        }
        if (worker != null) worker.close();
    }

    public static void disconnect(EntityPlayerMP player) {
        var worker = current;
        if (worker != null && player != null && player.playerNetServerHandler != null)
            worker.disconnect(player.playerNetServerHandler.netManager);
    }

    /** On rejection the caller still owns every job, including any associated lease. */
    public static boolean enqueue(EntityPlayerMP player, List<? extends TransferJob> jobs) {
        var worker = current;
        if (worker == null || player == null || player.playerNetServerHandler == null) return false;
        return worker.enqueue(new ForgeTransport(player, player.playerNetServerHandler.netManager), jobs);
    }

    private static Settings settings() {
        synchronized (Config.class) {
            return new Settings(Config.DISPATCH_SOFT_LIMIT, Config.DISPATCH_HARD_LIMIT, Config.BANDWIDTH_LIMIT);
        }
    }

    record Settings(int softLimit, int hardLimit, long bytesPerSecond) {

        Settings {
            if (softLimit < 1 || softLimit >= hardLimit || hardLimit > 256)
                throw new IllegalArgumentException("Dispatch limits must satisfy 1 <= soft < hard <= 256");
            if (bytesPerSecond != 0 && bytesPerSecond < 32 * 1024)
                throw new IllegalArgumentException("Bandwidth must be 0 or at least 32 KiB/s");
        }
    }

    public interface TransferJob {

        boolean isCancelled();

        /** No I/O or cursor changes. Zero leaves sizing to the builder, negative means not yet ready. */
        default long estimateFrameBytes(int maxFrameBytes) {
            return 0;
        }

        /** May be called again with the same cursor. Only submission may advance it. Null means exhausted. */
        Fragment buildFragment(int maxFrameBytes) throws Exception;

        default boolean onServerThread() {
            return false;
        }

        void failed(Throwable failure);

        void close() throws Exception;
    }

    @FunctionalInterface
    public interface Submission {

        /** False retires this request without charging bandwidth, e.g. after permission was revoked. */
        boolean submit() throws Exception;
    }

    public record Fragment(int bytes, boolean last, Submission submission) {

        public Fragment {
            if (bytes <= 0 || bytes > MAX_FRAME_BYTES)
                throw new IllegalArgumentException("Invalid YSM transfer frame length " + bytes);
            Objects.requireNonNull(submission);
        }
    }

    interface Transport {

        Object identity();

        boolean open();

        boolean writable();

        int highWatermark();

        long pendingBytes();
    }

    // ForgeTransportPort.java:25-39. 1.7.10's Netty 4.0.10 has the same volatile counter but lacks
    // totalPendingWriteBytes(). Resolve it once, retaining isWritable() and the frame cap on other builds.
    private static Field findPendingBytes() {
        try {
            var field = ChannelOutboundBuffer.class.getDeclaredField("totalPendingSize");
            int modifiers = field.getModifiers();
            if (field.getType() != long.class || Modifier.isStatic(modifiers) || !Modifier.isVolatile(modifiers))
                return null;
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return null;
        }
    }

    static long pendingBytes(ChannelOutboundBuffer buffer) {
        if (buffer == null || PENDING_BYTES == null) return 0;
        try {
            return PENDING_BYTES.getLong(buffer);
        } catch (IllegalAccessException unavailable) {
            return 0;
        }
    }

    private record ForgeTransport(EntityPlayerMP player, NetworkManager manager) implements Transport {

        @Override
        public Object identity() {
            return manager;
        }

        @Override
        public boolean open() {
            return manager != null && manager.isChannelOpen()
                && player.playerNetServerHandler != null
                && player.playerNetServerHandler.netManager == manager
                && ModelSession.active(player);
        }

        @Override
        public boolean writable() {
            return manager.isLocalChannel() || manager.channel()
                .isWritable();
        }

        @Override
        public int highWatermark() {
            return manager.isLocalChannel() ? MAX_FRAME_BYTES
                : manager.channel()
                    .config()
                    .getWriteBufferHighWaterMark();
        }

        @Override
        public long pendingBytes() {
            return manager.isLocalChannel() ? 0
                : ServerModelTransferExecutor.pendingBytes(
                    manager.channel()
                        .unsafe()
                        .outboundBuffer());
        }
    }

    private static final class Batch {

        final List<TransferJob> jobs;
        int cursor;

        Batch(List<TransferJob> jobs) {
            this.jobs = jobs;
        }

        TransferJob head() {
            return jobs.get(cursor);
        }
    }

    private static final class Session {

        final Transport transport;
        final ArrayDeque<Batch> batches = new ArrayDeque<>();
        int count;
        long retryAt;
        boolean deferred;
        boolean visiting;
        volatile boolean closed;

        Session(Transport transport) {
            this.transport = transport;
        }

        TransferJob head() {
            return batches.getFirst()
                .head();
        }

        List<TransferJob> detach(boolean wholeBatch) {
            var batch = batches.getFirst();
            int first = batch.cursor;
            batch.cursor = wholeBatch ? batch.jobs.size() : first + 1;
            count -= batch.cursor - first;
            if (batch.cursor == batch.jobs.size()) batches.removeFirst();
            return batch.jobs.subList(first, batch.cursor);
        }

        List<TransferJob> detachAll() {
            var packets = new ArrayList<TransferJob>(count);
            while (!batches.isEmpty()) packets.addAll(detach(true));
            return packets;
        }
    }

    /** Package-private single visits also let the contract check exercise the real scheduler without a game. */
    static final class Worker implements AutoCloseable {

        private final Supplier<Settings> settings;
        private final LongSupplier nanos;
        private final Consumer<Runnable> server;
        private final Map<Object, Session> sessions = new IdentityHashMap<>();
        private final ArrayDeque<Session> ready = new ArrayDeque<>();
        private final Thread producer;
        private final Object pacing = new Object();
        private volatile long nextSend;
        private boolean closed;

        Worker(Supplier<Settings> settings, LongSupplier nanos, Consumer<Runnable> server) {
            this.settings = settings;
            this.nanos = nanos;
            this.server = server;
            producer = new Thread(this::run, "YSM model transfer dispatcher");
            producer.setDaemon(true);
        }

        synchronized void start() {
            if (!closed && producer.getState() == Thread.State.NEW) producer.start();
        }

        boolean enqueue(Transport transport, List<? extends TransferJob> offered) {
            List<TransferJob> jobs = List.copyOf(offered);
            if (jobs.isEmpty() || !transport.open()
                || jobs.stream()
                    .anyMatch(TransferJob::isCancelled))
                return false;
            var identity = Objects.requireNonNull(transport.identity());
            int hardLimit = settings.get()
                .hardLimit();
            synchronized (this) {
                if (closed || !transport.open()) return false;
                var session = sessions.get(identity);
                if (jobs.size() > hardLimit - (session == null ? 0 : session.count)) return false;
                if (session == null) {
                    session = new Session(transport);
                    sessions.put(identity, session);
                    ready.addLast(session);
                }
                session.batches.addLast(new Batch(jobs));
                session.count += jobs.size();
                notifyAll();
                return true;
            }
        }

        synchronized int queued(Object identity) {
            var session = sessions.get(identity);
            return session == null ? 0 : session.count;
        }

        void disconnect(Object identity) {
            List<TransferJob> retired;
            synchronized (this) {
                var session = sessions.remove(identity);
                if (session == null) return;
                session.closed = true;
                ready.remove(session);
                // A live visit can be in a file read. Its finally block takes the close duty instead.
                retired = session.visiting ? List.of() : session.detachAll();
                notifyAll();
            }
            closeDetached(retired);
        }

        private Session select() {
            if (closed) return null;
            long now = nanos.getAsLong();
            for (int remaining = ready.size(); remaining > 0; remaining--) {
                var session = ready.removeFirst();
                if (session.retryAt == 0 || now - session.retryAt >= 0) {
                    session.retryAt = 0;
                    session.visiting = true;
                    return session;
                }
                ready.addLast(session);
            }
            return null;
        }

        boolean dispatchOnce() {
            var limits = settings.get();
            Session session;
            synchronized (this) {
                session = select();
                if (session == null) return false;
                if (session.head()
                    .onServerThread()) {
                    session.visiting = false;
                    session.deferred = true;
                    server.accept(() -> {
                        synchronized (this) {
                            if (session.closed || !session.deferred) return;
                            session.deferred = false;
                            session.visiting = true;
                        }
                        visit(session, limits, true);
                    });
                    return true;
                }
            }
            visit(session, limits, false);
            return true;
        }

        private void visit(Session session, Settings limits, boolean onServerThread) {
            try {
                int budget;
                synchronized (this) {
                    budget = session.count >= limits.softLimit() ? 1 : Integer.MAX_VALUE;
                }
                while (budget > 0) {
                    TransferJob job;
                    synchronized (this) {
                        if (session.closed || session.count == 0) return;
                        job = session.head();
                        if (job.onServerThread() != onServerThread) return;
                    }
                    var port = session.transport;
                    try {
                        if (!port.open()) {
                            retire(session);
                            return;
                        }
                        if (job.isCancelled()) {
                            detach(session, true);
                            continue;
                        }
                        if (paced(session, limits)) return;
                        if (!port.writable()) {
                            retry(session);
                            return;
                        }
                        // ResourceDispatchWorker.java:279-324,404-406. Avoid reading and encoding a slice
                        // that cannot fit. A conservative estimate larger than the entire channel still
                        // gets a real size check, and only the submitted frame spends bandwidth.
                        int high = port.highWatermark();
                        if (high <= 0) throw new IllegalStateException("Invalid channel high water mark " + high);
                        int maxFrameBytes = Math.min(MAX_FRAME_BYTES, high);
                        long estimate = job.estimateFrameBytes(maxFrameBytes);
                        if (estimate < 0 || estimate <= high && wouldExceed(port.pendingBytes(), estimate, high)) {
                            retry(session);
                            return;
                        }
                        var frame = job.buildFragment(maxFrameBytes);
                        if (frame == null) {
                            detach(session, false);
                            continue;
                        }
                        if (session.closed) return;
                        // Preview visits and ordinary visits share the same submission clock.
                        boolean submitted;
                        synchronized (pacing) {
                            if (session.closed) return;
                            if (!port.open()) {
                                retire(session);
                                return;
                            }
                            if (job.isCancelled()) {
                                submitted = false;
                            } else {
                                if (paced(session, limits)) return;
                                high = port.highWatermark();
                                long pending = port.pendingBytes();
                                if (frame.bytes() > high || pending < 0)
                                    throw new IllegalStateException("Resource frame exceeds channel capacity");
                                if (!port.writable() || pending > high - frame.bytes()) {
                                    retry(session);
                                    return;
                                }
                                submitted = frame.submission()
                                    .submit();
                                if (submitted && limits.bytesPerSecond() != 0) {
                                    long delay = (long) Math
                                        .ceil(frame.bytes() * 1_000_000_000D / limits.bytesPerSecond());
                                    nextSend = nanos.getAsLong() + delay;
                                }
                            }
                        }
                        if (!submitted || frame.last()) detach(session, !submitted);
                        if (submitted) budget--;
                    } catch (Exception failure) {
                        // Only the failed request's remaining packets depend on this missing prefix.
                        // Report before the preview lease queues its close on the game thread.
                        try {
                            job.failed(failure);
                        } catch (RuntimeException callbackFailure) {
                            ysmu.LOG.error("Failed to report resource dispatch failure", callbackFailure);
                        }
                        detach(session, true);
                        return;
                    }
                }
            } finally {
                finishVisit(session);
            }
        }

        private static boolean wouldExceed(long pending, long estimate, long high) {
            return pending < 0 || pending > high - estimate;
        }

        private void retry(Session session) {
            session.retryAt = nanos.getAsLong() + RETRY_NANOS;
        }

        private boolean paced(Session session, Settings limits) {
            if (limits.bytesPerSecond() == 0 || nextSend == 0) return false;
            long now = nanos.getAsLong();
            long remaining = nextSend - now;
            if (remaining <= 0) return false;
            session.retryAt = now + Math.min(RETRY_NANOS, remaining);
            return true;
        }

        private void detach(Session session, boolean batch) {
            List<TransferJob> detached;
            synchronized (this) {
                detached = session.detach(batch);
            }
            closeDetached(detached);
        }

        private synchronized void retire(Session session) {
            session.closed = true;
            sessions.remove(session.transport.identity(), session);
        }

        private void finishVisit(Session session) {
            List<TransferJob> retired;
            synchronized (this) {
                session.visiting = false;
                if (session.closed || session.count == 0) {
                    retire(session);
                    retired = session.detachAll();
                } else {
                    ready.addLast(session);
                    retired = List.of();
                }
                notifyAll();
            }
            closeDetached(retired);
        }

        private void run() {
            while (true) {
                synchronized (this) {
                    if (closed) return;
                }
                try {
                    if (dispatchOnce()) continue;
                } catch (IllegalArgumentException invalidHotConfig) {
                    // ResourceDispatchWorker.java:204-218 waits for a consistent configuration snapshot.
                    synchronized (this) {
                        if (closed) return;
                        try {
                            TimeUnit.NANOSECONDS.timedWait(this, RETRY_NANOS);
                        } catch (InterruptedException ignored) {
                            // The next loop observes close().
                        }
                    }
                    continue;
                }
                synchronized (this) {
                    if (closed) return;
                    long wait = RETRY_NANOS;
                    long now = nanos.getAsLong();
                    for (var session : ready) wait = Math.min(wait, session.retryAt == 0 ? 0 : session.retryAt - now);
                    if (wait <= 0) continue;
                    try {
                        if (ready.isEmpty()) wait();
                        else TimeUnit.NANOSECONDS.timedWait(this, wait);
                    } catch (InterruptedException ignored) {
                        // close() owns shutdown. A spurious interruption does not discard accepted packets.
                    }
                }
            }
        }

        @Override
        public void close() {
            var retired = new ArrayList<TransferJob>();
            synchronized (this) {
                closed = true;
                for (var session : sessions.values()) {
                    session.closed = true;
                    if (!session.visiting) retired.addAll(session.detachAll());
                }
                sessions.clear();
                ready.clear();
                notifyAll();
            }
            closeDetached(retired);
            boolean interrupted = false;
            while (producer.isAlive()) {
                try {
                    producer.join();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread()
                .interrupt();
        }

        private static void closeDetached(List<? extends TransferJob> retired) {
            for (var job : retired) {
                try {
                    job.close();
                } catch (Exception failure) {
                    ysmu.LOG.warn("Failed to close YSM resource transfer", failure);
                }
            }
        }
    }
}
