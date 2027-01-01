package com.fox.ysmu.network.sync;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.network.message.MxcAssetPacket.Page;
import com.fox.ysmu.network.message.MxcAssetPacket.Part;
import com.fox.ysmu.network.message.MxcAssetPacket.Response;
import com.fox.ysmu.network.message.S2COpenYsmCacheFragment;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer.DemandAdmission;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Fragment;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Settings;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.TransferJob;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Transport;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Worker;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;

/** ResourceDispatchWorker.java:93-158,230-370,441-481,582-616. Visits exercise the production worker. */
public final class ResourceDispatchCheck {
    private static int passed;

    public static void main(String[] args) throws Exception {
        settings();
        resync();
        demandBurst();
        atomicAndFair();
        queuedBytes();
        mxcEstimates();
        ServerMxcPrefixCheck.run();
        openYsmEstimates();
        pressure();
        estimateAndRecheck();
        lifecycle();
        deferred();
        threaded();
        System.out.println("RESOURCE_DISPATCH_RESULT pass=" + passed + " fail=0");
    }

    private static void settings() {
        for (int[] invalid : List.of(new int[] {0, 3, 0}, new int[] {1, 1, 0}, new int[] {3, 2, 0},
            new int[] {1, 257, 0}, new int[] {1, 2, 32767}, new int[] {1, 2, -1})) {
            try {
                new Settings(invalid[0], invalid[1], invalid[2]);
                throw new AssertionError("Invalid limits accepted");
            } catch (IllegalArgumentException expected) {
                passed++;
            }
        }
        check(new Settings(255, 256, 32768).hardLimit() == 256, "Maximum supported settings");
    }

    private static void resync() {
        int previous = Config.RESYNC_COOLDOWN_SECONDS;
        UUID player = UUID.randomUUID();
        var offers = new ArrayList<UUID>();
        BooleanSupplier publish = () -> offers.add(player);
        try {
            Config.RESYNC_COOLDOWN_SECONDS = -1;
            check(OpenYsmModelSyncServer.requestResync(player, publish) == OpenYsmModelSyncServer.RESYNC_DISABLED
                && offers.isEmpty(), "disabled sync never submits a publication");
            Config.RESYNC_COOLDOWN_SECONDS = 600;
            check(OpenYsmModelSyncServer.requestResync(player, () -> false) == OpenYsmModelSyncServer.RESYNC_FAILED
                && OpenYsmModelSyncServer.resyncRemainingSeconds(player) == 0,
                "rejected connection cannot start a publication or consume the next session's cooldown");
            check(OpenYsmModelSyncServer.requestResync(player, publish) == OpenYsmModelSyncServer.RESYNC_OK
                && offers.size() == 1, "one accepted request publishes once");
            OpenYsmModelSyncServer.retireCatalogRound(player);
            check(OpenYsmModelSyncServer.requestResync(player, publish) == OpenYsmModelSyncServer.RESYNC_COOLDOWN
                && offers.size() == 1, "replacing a catalog cannot bypass the command cooldown");
            Config.RESYNC_COOLDOWN_SECONDS = 0;
            check(OpenYsmModelSyncServer.requestResync(player, publish) == OpenYsmModelSyncServer.RESYNC_OK
                && offers.size() == 2, "zero cooldown accepts another request immediately");
        } finally {
            OpenYsmModelSyncServer.clearResyncCooldown(player);
            Config.RESYNC_COOLDOWN_SECONDS = previous;
        }
    }

    private static void demandBurst() {
        var active = new HashMap<Long, Job>();
        var test = new Fixture();
        var peer = new Port();
        test.settings.set(new Settings(2, 4, 0));
        try (var worker = test.worker()) {
            for (long id = 1; id <= 4; id++) {
                var job = test.job("model" + id, 1);
                check(OpenYsmModelSyncServer.beginOnDemand(active, id, job) == DemandAdmission.ACCEPTED,
                    "Client download slot " + id + " must reach the dispatcher");
                check(worker.enqueue(peer, List.of(job)), "Accept an available queue slot");
            }
            var original = active.get(2L);
            check(OpenYsmModelSyncServer.beginOnDemand(active, 2, test.job("other", 1)) == DemandAdmission.DUPLICATE
                && active.size() == 4 && active.get(2L) == original, "Duplicate ids cannot replace the active job");
            check(!worker.enqueue(peer, List.of(test.job("extra", 1))), "Configured hard limit still applies");
            for (int i = 0; i < 4 && worker.queued(peer) > 0; i++)
                check(worker.dispatchOnce(), "Demand queue drains");
            check(test.sent.equals(List.of("model1", "model2", "model3", "model4")), "One frame per request in order");
        }
        for (long id = 5; id <= 255; id++) active.put(id, test.job("queued", 1));
        check(OpenYsmModelSyncServer.beginOnDemand(active, 256, test.job("last", 1)) == DemandAdmission.ACCEPTED,
            "Last active id slot");
        check(OpenYsmModelSyncServer.beginOnDemand(active, 257, test.job("extra", 1)) == DemandAdmission.BUSY
            && active.size() == 256, "Upstream active transfer ceiling remains bounded");
    }

    private static void atomicAndFair() {
        var test = new Fixture();
        var a = new Port();
        var b = new Port();
        var prefix = test.job("password", 1);
        var files = test.job("files", 2);
        var other = test.job("other", 2);
        var denied = test.job("denied", 1);
        try (var worker = test.worker()) {
            check(!worker.enqueue(a, List.of()), "Empty admission");
            try {
                worker.enqueue(a, Arrays.asList(prefix, null));
                throw new AssertionError("Null job accepted");
            } catch (NullPointerException expected) {
                check(worker.queued(a) == 0, "Null job rejects entire batch");
            }
            check(worker.enqueue(a, List.of(prefix, files)), "Whole password + file batch");
            check(!worker.enqueue(a, List.of(denied, test.job("denied2", 1))), "No partial admission");
            check(worker.queued(a) == 2 && denied.closed == 0, "Rejected packet stays with caller");
            check(worker.enqueue(b, List.of(other)), "Another peer has its own capacity");
            check(worker.dispatchOnce() && test.sent.equals(List.of("password")), "Soft limit one fragment");
            check(prefix.closed == 1 && files.closed == 0 && worker.queued(a) == 1, "Release only completed head");
            check(worker.dispatchOnce() && other.sent == 2, "Under soft limit drains a writable connection");
            check(worker.dispatchOnce() && !worker.dispatchOnce(), "Drain the rest then idle");
            check(test.sent.equals(List.of("password", "other", "other", "files", "files")), "Visit order");
            check(other.closed == 1 && files.closed == 1, "Close submitted jobs once");
            check(worker.enqueue(a, List.of(test.job("a", 1), test.job("b", 1), test.job("c", 1))),
                "Exact hard limit");
            check(!worker.enqueue(a, List.of(denied)), "Reject over exact hard limit");
            test.settings.set(new Settings(1, 2, 0));
            check(!worker.enqueue(a, List.of(denied)), "A lowered hard limit does not evict accepted work");
            worker.dispatchOnce();
            check(worker.queued(a) == 2, "New soft limit applies to next visit");
        }
        check(denied.closed == 0 && denied.sent == 0, "Rejected jobs never sent or closed by worker");
    }

    // ForgeTransportPort.java:35-39. The 1.7 adapter must read queued bytes before isWritable changes.
    private static void queuedBytes() {
        var channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        try {
            var buffer = channel.unsafe().outboundBuffer();
            check(ServerModelTransferExecutor.pendingBytes(null) == 0
                && ServerModelTransferExecutor.pendingBytes(buffer) == 0, "Empty or detached outbound buffer");
            channel.write(Unpooled.buffer(1234).writeZero(1234));
            check(channel.isWritable() && ServerModelTransferExecutor.pendingBytes(buffer) >= 1234,
                "Unflushed bytes on the actual 1.7 transport");
            channel.flush();
            check(ServerModelTransferExecutor.pendingBytes(buffer) == 0, "Flush clears the pending count");
        } finally {
            channel.finish();
            Object item;
            while ((item = channel.readOutbound()) != null) ReferenceCountUtil.release(item);
        }
    }

    private static void mxcEstimates() {
        var key = new PreviewKey("fixture", "o:5:123abc");
        var identity = new Identity("Tester/Character@1.2.3", "a7".repeat(32), 2048);
        var prefix = new Page(1, key, identity, List.of());
        int header = MxcAssetPacket.REPLY_OVERHEAD;
        int limit = MxcAssetPacket.FRAGMENT_BYTES;
        check(ServerMxcTransfers.estimateFrameBytes(prefix, 0, 0, header + 50) == header + 50
            && ServerMxcTransfers.estimateFrameBytes(prefix, 0, 2047, header + 50) == header + 1,
            "Prefix sizing uses only the known metadata length and the current transport budget");
        var first = new Chunk("a", "", 0, limit + 9, 0, 0, 0, new byte[32]);
        var second = new Chunk("b", "", 0, 71, 0, 0, 0, new byte[32]);
        var page = new Page(2, key, identity, List.of(first, second));
        check(ServerMxcTransfers.estimateFrameBytes(page, 0, 0, 2 * limit) == header + limit
            && ServerMxcTransfers.estimateFrameBytes(page, 0, limit, 2 * limit) == header + 9,
            "MXC fragment cap and short last slice");
        int estimate = ServerMxcTransfers.estimateFrameBytes(page, 1, 0, 2 * limit);
        var packet = new Response(new Part(page.id(), 1, 0, true, new byte[71]), new OpenYsmAssetChannel(new byte[56]));
        check(estimate == header + 71 && packet.framedBytes() <= estimate && packet.framedBytes() > 71,
            "Next member reserves the longest possible random envelope");
        check(ServerMxcTransfers.estimateFrameBytes(page, 0, 0, header) == 0,
            "An unusable transport proceeds to the builder's terminal failure");
    }

    private static void openYsmEstimates() {
        int high = 65536;
        int payload = high - 1024;
        check(OpenYsmModelSyncServer.onDemandLength(high, 1_000_000) == payload
            && OpenYsmModelSyncServer.onDemandLength(high, 7) == 7
            && OpenYsmModelSyncServer.onDemandLength(high * 2, 1_000_000) == high
            && OpenYsmModelSyncServer.onDemandLength(1024, 7) == 0,
            "On-demand preflight preserves the original 1.7 slice reserve, cap and short tail");
        var wire = Unpooled.buffer();
        try {
            for (String id : List.of("a", "m".repeat(127), "m".repeat(128), "模".repeat(256), "🌸".repeat(128))) {
                for (int length : new int[] {0, 7, payload}) {
                    int status = length == 0 ? S2COpenYsmCacheFragment.STATUS_FAILED : S2COpenYsmCacheFragment.STATUS_DATA;
                    var message = new S2COpenYsmCacheFragment(1, id, 23, 45, status, length, 0, new byte[length]);
                    message.toBytes(wire.clear());
                    int actual = wire.readableBytes() + 1;
                    check(OpenYsmModelSyncServer.onDemandFrameBytes(id, length) == actual && actual <= high,
                        "On-demand charge includes discriminator, actual variable UTF-8 header and payload");
                }
            }
        } finally {
            wire.release();
        }
        boolean low = Config.LOW_BANDWIDTH_USAGE;
        try {
            Config.LOW_BANDWIDTH_USAGE = false;
            check(OpenYsmModelSyncServer.packet05Length(high, 1_000_000) == high - 118
                && OpenYsmModelSyncServer.packet05Length(high, 14) == 14
                && OpenYsmModelSyncServer.packet05Length(high, 0) == 0
                && OpenYsmModelSyncServer.packet05Length(118, 100) == 0
                && OpenYsmModelSyncServer.packet05Length(2_000_000, 3_000_000) == 1_900_000,
                "Packet 05 preserves the maximum random header reserve, remaining bytes and cap");
            Config.LOW_BANDWIDTH_USAGE = true;
            check(OpenYsmModelSyncServer.packet05Length(high, 1_000_000) == 8192,
                "Packet 05 uses a single low bandwidth slice before touching a file");
        } finally {
            Config.LOW_BANDWIDTH_USAGE = low;
        }
    }

    private static void pressure() {
        var test = new Fixture();
        var a = new Port();
        var b = new Port();
        var job = test.job("slow", 2);
        try (var worker = test.worker()) {
            a.writable = false;
            worker.enqueue(a, List.of(job));
            worker.enqueue(b, List.of(test.job("ok", 1)));
            check(worker.dispatchOnce() && job.built == 0, "No build on non-writable channel");
            check(worker.dispatchOnce() && test.sent.equals(List.of("ok")), "Blocked peer yields");
            check(!worker.dispatchOnce(), "No immediate busy retry");
            test.retry();
            a.writable = true;
            a.pending = a.high - 9;
            worker.dispatchOnce();
            check(job.built == 0 && job.sent == 0, "Pending bytes prevent a read or encoding");
            test.retry();
            worker.dispatchOnce();
            check(job.built == 0 && !worker.dispatchOnce(), "Repeated pressure cannot trigger busy encoding");
            test.retry();
            a.pending = a.high - 10;
            worker.dispatchOnce();
            check(job.sent == 2 && job.built == 2 && job.closed == 1, "Exact fit builds each cursor only once");
            a.high = 9;
            a.pending = 0;
            var over = test.job("oversize", 1);
            worker.enqueue(a, List.of(over));
            worker.dispatchOnce();
            check(over.failed == 1 && over.closed == 1 && over.sent == 0, "Frame exceeding high mark fails");
            a.high = 100;
            var limited = test.job("rate", 2);
            limited.estimate = 50;
            test.settings.set(new Settings(2, 3, 100000));
            worker.enqueue(a, List.of(limited));
            worker.enqueue(b, List.of(test.job("next", 1)));
            worker.dispatchOnce();
            worker.dispatchOnce();
            check(limited.sent == 1 && test.sent.size() == 4, "Global byte clock shared across peers");
            test.clock.addAndGet(99999);
            check(!worker.dispatchOnce(), "Byte clock too early");
            test.clock.incrementAndGet();
            check(worker.dispatchOnce() && limited.sent == 2, "Clock charges 10 actual bytes despite a 50-byte estimate");
        }
    }

    // ResourceDispatchWorker.java:279-324. Limits can change while a producer reads the current slice.
    private static void estimateAndRecheck() {
        var test = new Fixture();
        var port = new Port();
        try (var worker = test.worker()) {
            var job = test.job("head", 1);
            var tail = test.job("tail", 1);
            job.estimate = -1;
            worker.enqueue(port, List.of(job, tail));
            check(worker.dispatchOnce() && job.built == 0 && tail.built == 0 && !worker.dispatchOnce(),
                "Unavailable estimate yields and holds the FIFO");
            test.retry();
            job.estimate = 10;
            port.pending = -1;
            check(worker.dispatchOnce() && job.built == 0 && !worker.dispatchOnce(),
                "Invalid pending count cannot grant a write");
            test.retry();
            port.pending = 0;
            job.afterBuild = () -> port.pending = 91;
            worker.dispatchOnce();
            check(job.built == 1 && job.sent == 0 && job.closed == 0 && tail.built == 0,
                "Pressure rising during a build defers the same cursor");
            test.retry();
            job.afterBuild = null;
            worker.dispatchOnce();
            check(job.built == 1 && tail.built == 0, "Stable pressure skips subsequent builds");
            test.retry();
            port.pending = 90;
            job.estimate = Long.MAX_VALUE;
            check(worker.dispatchOnce() && job.sent == 1 && job.built == 2 && tail.built == 0,
                "An estimate above the entire water mark still gets a real check");
            check(worker.dispatchOnce() && test.sent.equals(List.of("head", "tail")), "Retry preserves FIFO order");

            var unknown = test.job("unknown", 1);
            unknown.estimate = 0;
            port.pending = 91;
            worker.enqueue(port, List.of(unknown));
            check(worker.dispatchOnce() && unknown.built == 1 && unknown.sent == 0,
                "Default unknown estimate still enforces the real frame size");
            unknown.cancelled = true;
            test.retry();
            check(worker.dispatchOnce() && unknown.closed == 1 && unknown.built == 1 && unknown.sent == 0,
                "Cancellation retires the retry without rebuilding or charging");

            var wide = test.job("wide", 1);
            port.high = ServerModelTransferExecutor.MAX_FRAME_BYTES + 100;
            port.pending = port.high - 10;
            worker.enqueue(port, List.of(wide));
            check(worker.dispatchOnce() && wide.sent == 1 && wide.limit == ServerModelTransferExecutor.MAX_FRAME_BYTES,
                "Protocol frame cap does not reduce a larger transport water mark");
        }
    }

    private static void lifecycle() {
        var test = new Fixture();
        var port = new Port();
        var worker = test.worker();
        var prefix = test.job("failure", 1);
        prefix.failOnSend = true;
        var tail = test.job("files", 1);
        var independent = test.job("preview", 1);
        worker.enqueue(port, List.of(prefix, tail));
        worker.enqueue(port, List.of(independent));
        worker.dispatchOnce();
        check(prefix.failed == 1 && prefix.closed == 1, "Submission failure closes and reports once");
        check(tail.closed == 1 && tail.built == 0, "No dependent packets after failed prefix");
        check(worker.queued(port) == 1 && independent.sent == 0, "Other request is preserved");
        worker.dispatchOnce();
        check(independent.sent == 1, "Independent request still runs");
        var cancel = test.job("cancel", 1);
        worker.enqueue(port, List.of(cancel));
        cancel.cancelled = true;
        worker.dispatchOnce();
        check(cancel.closed == 1 && cancel.built == 0 && cancel.failed == 0, "Cancellation");
        check(!worker.enqueue(port, List.of(cancel)), "Already-cancelled admission rejected");
        var lost = test.job("lost", 1);
        var lost2 = test.job("lost2", 1);
        worker.enqueue(port, List.of(lost, lost2));
        port.open = false;
        worker.dispatchOnce();
        check(lost.closed == 1 && lost2.closed == 1 && !worker.dispatchOnce(), "Disconnect drains all");
        check(!worker.enqueue(port, List.of(independent)), "No admission after channel close");
        port.open = true;
        var abandoned = test.job("abandoned", 1);
        worker.enqueue(port, List.of(abandoned));
        worker.disconnect(port);
        check(abandoned.closed == 1 && worker.queued(port) == 0, "Explicit disconnect");
        var stop = test.job("stop", 1);
        worker.enqueue(port, List.of(stop));
        worker.close();
        worker.close();
        check(stop.closed == 1 && !worker.enqueue(port, List.of(independent)), "Stop seals and releases once");
    }

    private static void deferred() {
        var test = new Fixture();
        var port = new Port();
        try (var worker = test.worker()) {
            var preview = test.job("preview", 2);
            preview.deferred = true;
            worker.enqueue(port, List.of(preview));
            worker.dispatchOnce();
            check(preview.built == 0 && !worker.dispatchOnce(), "One server visit awaiting permission check");
            preview.cancelled = true;
            test.server.removeFirst().run();
            check(preview.closed == 1 && preview.sent == 0, "Revoked before delivery");
            var reply = test.job("image", 2);
            reply.deferred = true;
            var files = test.job("file", 1);
            worker.enqueue(port, List.of(reply));
            worker.enqueue(port, List.of(files));
            port.pending = 91;
            worker.dispatchOnce();
            test.server.removeFirst().run();
            check(reply.built == 0 && files.built == 0 && !worker.dispatchOnce(),
                "A blocked server visit does not prepare a frame or let a file overtake it");
            test.retry();
            port.pending = 0;
            worker.dispatchOnce();
            test.server.removeFirst().run();
            check(reply.sent == 1 && files.built == 0, "Server visit honors soft limit");
            worker.dispatchOnce();
            test.server.removeFirst().run();
            check(files.built == 0 && reply.closed == 1, "Never produce files on the server thread");
            worker.dispatchOnce();
            check(files.sent == 1, "Ordinary worker resumes");
            var stale = test.job("stale", 1);
            stale.deferred = true;
            worker.enqueue(port, List.of(stale));
            worker.dispatchOnce();
            worker.disconnect(port);
            test.server.removeFirst().run();
            check(stale.closed == 1 && stale.built == 0, "Stale queued visit does nothing");
        }
    }

    private static void threaded() throws InterruptedException {
        var test = new Fixture();
        var port = new Port();
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var job = test.job("concurrent", 1);
        job.entered = entered;
        job.resume = resume;
        var worker = test.worker();
        try {
            worker.start();
            worker.start();
            worker.enqueue(port, List.of(job));
            check(entered.await(5, TimeUnit.SECONDS), "Producer enters build");
            worker.disconnect(port);
            check(job.closed == 0, "Disconnect does not close an in-use file");
        } finally {
            resume.countDown();
            worker.close();
        }
        check(job.closed == 1 && job.sent == 0, "Concurrent disconnect closes before shutdown returns");
        ServerModelTransferExecutor.start();
        ServerModelTransferExecutor.stop();
        ServerModelTransferExecutor.start();
        ServerModelTransferExecutor.stop();
        passed++;
    }

    private static final class Fixture {
        final AtomicLong clock = new AtomicLong(100);
        final ArrayDeque<Runnable> server = new ArrayDeque<>();
        final AtomicReference<Settings> settings = new AtomicReference<>(new Settings(2, 3, 0));
        final List<String> sent = new ArrayList<>();

        Worker worker() {
            return new Worker(settings::get, clock::get, server::addLast);
        }

        Job job(String name, int count) {
            return new Job(this, name, count);
        }

        void retry() {
            clock.addAndGet(ServerModelTransferExecutor.RETRY_NANOS);
        }
    }

    private static final class Port implements Transport {
        boolean open = true;
        boolean writable = true;
        int high = 100;
        long pending;

        @Override public Object identity() { return this; }
        @Override public boolean open() { return open; }
        @Override public boolean writable() { return writable; }
        @Override public int highWatermark() { return high; }
        @Override public long pendingBytes() { return pending; }
    }

    private static final class Job implements TransferJob {
        final Fixture test;
        final String name;
        final int count;
        int sent, built, failed, closed, limit;
        long estimate = 10;
        Runnable afterBuild;
        boolean cancelled, deferred, failOnSend;
        CountDownLatch entered, resume;

        Job(Fixture test, String name, int count) {
            this.test = test;
            this.name = name;
            this.count = count;
        }

        @Override public boolean isCancelled() { return cancelled; }
        @Override public boolean onServerThread() { return deferred; }

        @Override public long estimateFrameBytes(int maxFrameBytes) {
            limit = maxFrameBytes;
            return estimate == 0 ? TransferJob.super.estimateFrameBytes(maxFrameBytes) : estimate;
        }

        @Override
        public Fragment buildFragment(int maxFrameBytes) throws Exception {
            built++;
            if (afterBuild != null) afterBuild.run();
            if (entered != null) {
                entered.countDown();
                if (!resume.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Blocked");
            }
            int cursor = sent;
            return new Fragment(10, cursor == count - 1, () -> {
                if (failOnSend) throw new IllegalStateException("Rejected submission");
                if (cursor != sent) throw new IllegalStateException("Cursor changed");
                sent++;
                test.sent.add(name);
                return true;
            });
        }

        @Override public void failed(Throwable failure) { failed++; }
        @Override public void close() { closed++; }
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }
}
