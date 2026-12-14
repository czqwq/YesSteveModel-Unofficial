package com.fox.ysmu.network.sync;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.NetworkManager;

import com.fox.ysmu.Config;
import com.fox.ysmu.ysmu;

/**
 * One off-tick producer for both compatibility model channels. It dispatches one bounded fragment per visit and
 * round-robins exact player connections and yields when Netty reports a connection non-writable, so a slow peer
 * never owns a sleeping sender thread.
 *
 * <p>
 * Scheduling shape follows upstream ResourceDispatchWorker: daemon producer, per-connection bounded work,
 * round-robin visits, writable-state checks, and timed retry. The host's Netty 4.0 has no public pending-byte counter,
 * so this port uses its available channel-level back-pressure signal. See
 * tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/network/dispatch/ResourceDispatchWorker.java:39-64,
 * 137-153, 230-240, 282-312, 330-338 and forge/ForgeTransportPort.java:13-41. Compatibility jobs retain their existing
 * packet types, but expose a resumable fragment cursor because the upstream LogicalPacket contract is absent here.
 */
public final class ServerModelTransferExecutor {

    private static final Object LOCK = new Object();
    private static final int MAX_QUEUED_JOBS = 512;
    private static final int MAX_CONNECTION_JOBS = 48;
    private static final int MAX_FRAGMENT_BYTES = 1_900_000;
    private static final long WRITABLE_RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(10);
    private static final long CANCELLATION_CHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long EMPTY_POLL_MILLIS = 100L;
    private static final Map<EntityPlayerMP, PlayerQueue> BY_CONNECTION = new IdentityHashMap<>();
    private static final List<PlayerQueue> CONNECTIONS = new ArrayList<>();
    private static final ArrayDeque<PendingAdmission> PENDING_ADMISSIONS = new ArrayDeque<>();
    private static final Thread WORKER = createWorker();
    private static int roundRobinIndex;
    private static int queuedJobs;
    private static long nextGlobalSendNanos;

    static {
        WORKER.start();
    }

    private ServerModelTransferExecutor() {}

    /**
     * Admits a lazy transfer task. Admission is non-blocking: the caller only appends to a bounded pending list, and
     * the daemon dispatcher moves work into per-connection queues as capacity becomes available. This keeps the
     * shared model IO pool from being parked behind a slow peer.
     */
    public static void execute(EntityPlayerMP player, TransferJob job) throws InterruptedException {
        if (player == null || job == null) {
            throw new NullPointerException("player and transfer job are required");
        }
        synchronized (LOCK) {
            if (job.isCancelled() || !isChannelOpen(player)) {
                return;
            }
            if (queuedJobs >= MAX_QUEUED_JOBS) {
                throw new IllegalStateException("YSM model transfer queue is full");
            }
            PENDING_ADMISSIONS.addLast(new PendingAdmission(player, job));
            queuedJobs++;
            LOCK.notifyAll();
        }
    }

    private static Thread createWorker() {
        Thread thread = new Thread(ServerModelTransferExecutor::run, "YSM model transfer dispatcher");
        thread.setDaemon(true);
        return thread;
    }

    private static void run() {
        while (true) {
            PlayerQueue queue = awaitReadyQueue();
            if (queue == null) {
                continue;
            }
            TransferJob job;
            synchronized (LOCK) {
                if (!isRegistered(queue) || queue.jobs.isEmpty()) {
                    continue;
                }
                job = queue.jobs.peekFirst();
            }

            if (job.isCancelled() || !isChannelOpen(queue.player)) {
                finishHead(queue, job, true, null);
                continue;
            }

            int writableBytes = writablePayloadBytes(queue.player, MAX_FRAGMENT_BYTES);
            if (writableBytes <= 0) {
                defer(queue);
                continue;
            }

            long rateLimit = effectiveBandwidthLimit();
            long now = System.nanoTime();
            if (rateLimit > 0 && now < nextGlobalSendNanos) {
                deferUntil(queue, nextGlobalSendNanos);
                continue;
            }

            StepResult result;
            Exception failure = null;
            try {
                result = job.sendNextFragment(writableBytes);
            } catch (Exception thrown) {
                result = StepResult.complete();
                failure = thrown;
            }
            if (failure != null) {
                try {
                    job.failed(failure);
                } catch (Exception callbackFailure) {
                    ysmu.LOG.error("Failed to report a YSM model transfer failure", callbackFailure);
                }
            }

            if (result.bytesSent > 0 && rateLimit > 0) {
                scheduleNextGlobalSend(result.bytesSent, rateLimit);
            }
            if (result.complete || failure != null || job.isCancelled()) {
                finishHead(queue, job, true, failure);
            } else {
                finishHead(queue, job, false, null);
            }
        }
    }

    private static PlayerQueue awaitReadyQueue() {
        synchronized (LOCK) {
            while (true) {
                promotePendingAdmissions();
                if (CONNECTIONS.isEmpty()) {
                    waitOnLock(EMPTY_POLL_MILLIS);
                    continue;
                }

                long now = System.nanoTime();
                long earliestRetry = Long.MAX_VALUE;
                int count = CONNECTIONS.size();
                for (int checked = 0; checked < count; checked++) {
                    if (roundRobinIndex >= CONNECTIONS.size()) {
                        roundRobinIndex = 0;
                    }
                    PlayerQueue queue = CONNECTIONS.get(roundRobinIndex++);
                    if (queue.jobs.isEmpty()) {
                        removeQueue(queue);
                        checked--;
                        count--;
                        if (count == 0) {
                            break;
                        }
                        continue;
                    }
                    if (queue.retryAtNanos <= now) {
                        return queue;
                    }
                    earliestRetry = Math.min(earliestRetry, queue.retryAtNanos);
                }

                long wakeAt = earliestRetry;
                long bandwidthLimit = effectiveBandwidthLimit();
                if (bandwidthLimit > 0) {
                    wakeAt = Math.min(wakeAt, nextGlobalSendNanos);
                }
                if (wakeAt == Long.MAX_VALUE) {
                    waitOnLock(EMPTY_POLL_MILLIS);
                } else {
                    long waitNanos = Math.max(TimeUnit.MILLISECONDS.toNanos(1), wakeAt - System.nanoTime());
                    waitOnLock(Math.min(EMPTY_POLL_MILLIS, TimeUnit.NANOSECONDS.toMillis(waitNanos) + 1));
                }
            }
        }
    }

    private static void waitOnLock(long millis) {
        try {
            LOCK.wait(Math.max(1L, millis));
        } catch (InterruptedException ignored) {
            // This is a daemon lifetime worker; an incidental interrupt should not discard accepted transfers.
        }
    }

    private static void defer(PlayerQueue queue) {
        deferUntil(queue, System.nanoTime() + WRITABLE_RETRY_NANOS);
    }

    private static void deferUntil(PlayerQueue queue, long timeNanos) {
        synchronized (LOCK) {
            if (isRegistered(queue)) {
                long now = System.nanoTime();
                long earliestRetry = Math.max(now + TimeUnit.MILLISECONDS.toNanos(1), timeNanos);
                queue.retryAtNanos = Math.min(earliestRetry, now + CANCELLATION_CHECK_NANOS);
                LOCK.notifyAll();
            }
        }
    }

    private static void finishHead(PlayerQueue queue, TransferJob job, boolean complete, Throwable failure) {
        boolean close = false;
        synchronized (LOCK) {
            if (!isRegistered(queue) || queue.jobs.peekFirst() != job) {
                return;
            }
            if (complete) {
                queue.jobs.removeFirst();
                queuedJobs--;
                close = true;
            } else {
                queue.jobs.removeFirst();
                queue.jobs.addLast(job);
            }
            queue.retryAtNanos = 0;
            if (queue.jobs.isEmpty()) {
                removeQueue(queue);
            }
            LOCK.notifyAll();
        }
        if (close) {
            try {
                job.close();
            } catch (Exception closeFailure) {
                ysmu.LOG.warn("Failed to close a YSM model transfer", closeFailure);
            }
        }
    }

    private static boolean isRegistered(PlayerQueue queue) {
        return BY_CONNECTION.get(queue.player) == queue;
    }

    private static void removeQueue(PlayerQueue queue) {
        BY_CONNECTION.remove(queue.player, queue);
        int index = CONNECTIONS.indexOf(queue);
        if (index >= 0) {
            CONNECTIONS.remove(index);
            if (index < roundRobinIndex) {
                roundRobinIndex--;
            }
            if (roundRobinIndex >= CONNECTIONS.size()) {
                roundRobinIndex = 0;
            }
        }
    }

    private static void promotePendingAdmissions() {
        int count = PENDING_ADMISSIONS.size();
        for (int i = 0; i < count; i++) {
            PendingAdmission pending = PENDING_ADMISSIONS.removeFirst();
            if (pending.job.isCancelled() || !isChannelOpen(pending.player)) {
                queuedJobs--;
                closeQuietly(pending.job);
                continue;
            }
            PlayerQueue queue = BY_CONNECTION.get(pending.player);
            if (queue == null) {
                queue = new PlayerQueue(pending.player);
                BY_CONNECTION.put(pending.player, queue);
                CONNECTIONS.add(queue);
            }
            if (queue.jobs.size() < MAX_CONNECTION_JOBS) {
                queue.jobs.addLast(pending.job);
            } else {
                PENDING_ADMISSIONS.addLast(pending);
            }
        }
    }

    private static void closeQuietly(TransferJob job) {
        try {
            job.close();
        } catch (Exception closeFailure) {
            ysmu.LOG.debug("Failed to close an unadmitted YSM transfer", closeFailure);
        }
    }

    private static int writablePayloadBytes(EntityPlayerMP player, int desiredBytes) {
        NetworkManager manager = getNetworkManager(player);
        if (manager == null || !manager.isChannelOpen()) {
            return 0;
        }
        if (manager.isLocalChannel()) {
            return desiredBytes;
        }
        if (manager.channel() == null || !manager.channel()
            .isWritable()) {
            return 0;
        }
        // Netty 4.0 in the 1.7.10 host exposes only the channel-level water-mark signal; unlike upstream's Netty
        // version it has no public pending-byte counter. isWritable() is therefore the available back-pressure gate.
        return desiredBytes;
    }

    private static boolean isChannelOpen(EntityPlayerMP player) {
        NetworkManager manager = getNetworkManager(player);
        return manager != null && manager.isChannelOpen();
    }

    private static NetworkManager getNetworkManager(EntityPlayerMP player) {
        NetHandlerPlayServer handler = player.playerNetServerHandler;
        return handler == null ? null : handler.netManager;
    }

    private static long effectiveBandwidthLimit() {
        int limit = Config.BANDWIDTH_LIMIT;
        if (Config.LOW_BANDWIDTH_USAGE && limit <= 0) {
            return 64L * 1024L;
        }
        return Math.max(0, limit);
    }

    private static void scheduleNextGlobalSend(long sentBytes, long bytesPerSecond) {
        long now = System.nanoTime();
        long delay = (long) Math.ceil((double) sentBytes * TimeUnit.SECONDS.toNanos(1) / bytesPerSecond);
        synchronized (LOCK) {
            nextGlobalSendNanos = saturatingAdd(Math.max(nextGlobalSendNanos, now), delay);
            LOCK.notifyAll();
        }
    }

    private static long saturatingAdd(long left, long right) {
        return right > 0 && left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    public interface TransferJob {

        boolean isCancelled();

        StepResult sendNextFragment(int writablePayloadBytes) throws Exception;

        void failed(Throwable failure);

        void close() throws Exception;
    }

    public static final class StepResult {

        private static final StepResult COMPLETE = new StepResult(true, 0);
        private static final StepResult YIELD = new StepResult(false, 0);
        private final boolean complete;
        private final int bytesSent;

        private StepResult(boolean complete, int bytesSent) {
            this.complete = complete;
            this.bytesSent = bytesSent;
        }

        public static StepResult sent(int bytes) {
            return new StepResult(false, Math.max(1, bytes));
        }

        public static StepResult complete() {
            return COMPLETE;
        }

        public static StepResult yield() {
            return YIELD;
        }
    }

    private static final class PlayerQueue {

        private final EntityPlayerMP player;
        private final java.util.ArrayDeque<TransferJob> jobs = new java.util.ArrayDeque<>();
        private long retryAtNanos;

        private PlayerQueue(EntityPlayerMP player) {
            this.player = player;
        }
    }

    private static final class PendingAdmission {

        private final EntityPlayerMP player;
        private final TransferJob job;

        private PendingAdmission(EntityPlayerMP player, TransferJob job) {
            this.player = player;
            this.job = job;
        }
    }
}
