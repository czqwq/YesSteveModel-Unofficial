package com.fox.ysmu.model.storage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fox.ysmu.client.ModelRetentionCheck;
import com.fox.ysmu.client.audio.ExternalAudioCheck;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.DirectoryAccess.ObservedDirectory;
import com.fox.ysmu.util.ThreadTools;

/** RemoteUsageBufferTest.java:35-182. Exercise the JNI index directly in GlobalCacheCheck's isolated process. */
public final class RemoteUsageCheck {

    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final String LEGACY = "l:" + "C".repeat(32);
    private static int checks;
    private static long tick;

    private RemoteUsageCheck() {}

    public static void main(String[] args) throws Exception {
        var root = DirectoryAccess.ensureDirectory(Files.createTempDirectory(Path.of("."), "remote-usage-"));
        NativeLoader.ensureLoaded();
        GlobalCache.initialize(root);
        try {
            run(root);
        } finally {
            ThreadTools.THREAD_POOL.shutdownNow();
        }
    }

    public static void run(ObservedDirectory root) throws Exception {
        check(GlobalCache.enabled(), "isolated global storage enabled");
        var directory = DirectoryAccess.ensureDirectory(root.label().resolve("usage"));
        try (var index = new NativeCacheIndex(directory, Role.REMOTE)) {
            thresholds(index);
            slowWrite(index);
            bounded(index);
        }
        try (var reopened = new NativeCacheIndex(directory, Role.REMOTE)) {
            check(reopened.readUsage(LEGACY) == 725, "reopen preserves newest usage");
        }
        var shared = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
        try (var probe = new NativeCacheIndex(shared, Role.REMOTE)) {
            ModelRetentionCheck.checkRemoteDelivery(probe);
            ExternalAudioCheck.checkRemoteDelivery(probe);
        }
        System.out.println("REMOTE_USAGE_RESULT pass=" + checks + " fail=0");
    }

    private static void thresholds(NativeCacheIndex index) throws Exception {
        try (var buffer = new RemoteUsageBuffer(index)) {
            try {
                buffer.record(LEGACY, -1);
                throw new AssertionError("accepted a negative timestamp");
            } catch (IllegalArgumentException expected) {
                check(index.readUsage(LEGACY) == -1, "negative timestamp rejected");
            }
            buffer.record(LEGACY, 500);
            buffer.tick(SECOND - 1);
        }
        check(index.readUsage(LEGACY) == -1, "subsecond page remains pending until dropped on shutdown");
        try (var buffer = new RemoteUsageBuffer(index)) {
            buffer.record(LEGACY, 725);
            buffer.record(LEGACY, 510);
            buffer.tick(SECOND);
        }
        check(index.readUsage(LEGACY) == 725, "one second releases partial page and newest time wins");
        try (var buffer = new RemoteUsageBuffer(index)) {
            for (int i = 0; i < NativeCacheIndex.MAXIMUM_ROWS; i++) {
                buffer.record(container(1, i), 600 + i);
                buffer.record(container(1, i), 500);
            }
            buffer.tick(0);
        }
        for (int i = 0; i < NativeCacheIndex.MAXIMUM_ROWS; i++)
            check(index.readUsage(container(1, i)) == 600 + i, "full page flushed immediately");
    }

    private static void slowWrite(NativeCacheIndex index) throws Exception {
        try (var buffer = new RemoteUsageBuffer(index)) {
            CompletableFuture<Void> closing;
            // Hold the real JNI handle's monitor so the worker is known to be waiting outside the transaction.
            synchronized (index) {
                buffer.record(container(2, 0), 801);
                buffer.tick(SECOND);
                buffer.record(container(2, 1), 802);
                for (int i = 2; i < 12; i++) buffer.tick(i * SECOND);
                var started = new CountDownLatch(1);
                closing = CompletableFuture.runAsync(() -> {
                    started.countDown();
                    buffer.close();
                });
                check(started.await(5, TimeUnit.SECONDS), "close started");
                try {
                    closing.get(100, TimeUnit.MILLISECONDS);
                    throw new AssertionError("close returned while the admitted page was still blocked");
                } catch (TimeoutException expected) {
                    check(index.readUsage(container(2, 0)) == -1, "tick never writes inline");
                }
            }
            closing.get(10, TimeUnit.SECONDS);
            buffer.record(container(2, 2), 803);
            buffer.tick(15 * SECOND);
        }
        check(index.readUsage(container(2, 0)) == 801, "shutdown waits for the admitted transaction");
        check(index.readUsage(container(2, 1)) == -1, "only one blocked batch in flight");
        check(index.readUsage(container(2, 2)) == -1, "closed buffer does not accept a new batch");
    }

    private static void bounded(NativeCacheIndex index) throws Exception {
        try (var buffer = new RemoteUsageBuffer(index)) {
            for (int i = 0; i < 2112; i++) buffer.record(container(3, i), 17);
            buffer.record(container(3, 511), 901);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (index.readUsage(container(3, 511)) < 0 && System.nanoTime() < deadline) {
                buffer.tick(0);
                Thread.sleep(5);
            }
            check(index.readUsage(container(3, 511)) == 901, "existing entries still advance at capacity");
            buffer.record(container(4, 0), 42);
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (index.readUsage(container(4, 0)) < 0 && System.nanoTime() < deadline) {
                buffer.tick(SECOND);
                Thread.sleep(5);
            }
            check(index.readUsage(container(4, 0)) == 42, "subsequent batch accepted after capacity is available");
        }
        check(index.readUsage(container(3, 512)) == -1, "more than 512 distinct pending keys dropped");
    }

    /** A later key in the ordered buffer makes absence checks independent of worker scheduling. */
    public static void awaitBatch(NativeCacheIndex probe) throws Exception {
        String marker = "o:feed:" + Long.toHexString(++tick);
        GlobalCache.recordUsage(marker);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (probe.readUsage(marker) < 0 && System.nanoTime() < deadline) {
            GlobalCache.tick(tick * SECOND);
            Thread.sleep(5);
        }
        check(probe.readUsage(marker) >= 0, "client tick committed marker " + marker);
    }

    private static String container(int group, int item) {
        return "o:" + group + ":" + Integer.toHexString(item);
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
    }
}
