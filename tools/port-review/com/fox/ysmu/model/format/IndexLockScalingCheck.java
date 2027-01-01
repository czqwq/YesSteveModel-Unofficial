package com.fox.ysmu.model.format;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.fox.ysmu.model.format.ModelIndexCache.Scanner;
import com.fox.ysmu.util.Md5Utils;

/**
 * 评审 05：ModelIndexCache 的 record/hit 在 1/2/4/8 线程下的墙钟、锁等待和分配量。
 * 指纹和缓存校验在锁外做，锁内只合并记录/命中；这个夹具量化锁本身是否仍是扩展瓶颈。
 */
public final class IndexLockScalingCheck {

    private static final int MODEL_COUNT = 400;
    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("INDEX_LOCK_SCALING_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        Path temp = Files.createTempDirectory(Files.createDirectories(Path.of("tmp")), "index-lock-scaling-");
        Path root = Files.createDirectories(temp.resolve("custom"));
        Path cacheDir = Files.createDirectories(temp.resolve("cache").resolve("server"));
        List<ModelIndexCache.Source> sources = new ArrayList<>();
        List<String> md5s = new ArrayList<>();
        Random random = new Random(0x1D3E_5CA1L);
        for (int i = 0; i < MODEL_COUNT; i++) {
            String name = "model" + i + ".ysm";
            byte[] sourceBytes = new byte[64 * 1024];
            random.nextBytes(sourceBytes);
            Path sourceFile = root.resolve(name);
            Files.write(sourceFile, sourceBytes);
            byte[] cacheBytes = new byte[1024];
            random.nextBytes(cacheBytes);
            String md5 = Md5Utils.md5Hex(cacheBytes);
            Files.write(cacheDir.resolve(md5), cacheBytes);
            sources.add(ModelIndexCache.Source.of(Scanner.LEGACY_YSM, root, sourceFile));
            md5s.add(md5);
        }

        prepareIndex(cacheDir, sources, md5s);
        ModelIndexCache hitCache = new ModelIndexCache(cacheDir, "index-lock-check", "server-fp", "password-fp");
        hitCache.load();
        // Warm the fingerprint/cache-validity path so the timed runs measure the lock, not first-touch disk I/O.
        for (int i = 0; i < Math.min(32, sources.size()); i++) {
            hitCache.hit(sources.get(i), modelId(i));
        }

        for (int threads : new int[] { 1, 2, 4, 8 }) {
            measure("hit", threads, sources, md5s, cacheDir, false);
        }
        for (int threads : new int[] { 1, 2, 4, 8 }) {
            measure("record", threads, sources, md5s, cacheDir, true);
        }
    }

    private static void prepareIndex(Path cacheDir, List<ModelIndexCache.Source> sources, List<String> md5s) {
        ModelIndexCache cache = new ModelIndexCache(cacheDir, "index-lock-check", "server-fp", "password-fp");
        for (int i = 0; i < sources.size(); i++) {
            cache.record(sources.get(i), modelId(i), info(md5s.get(i)), null, null);
        }
        if (!cache.save()) {
            throw new AssertionError("could not prepare the index fixture");
        }
    }

    private static void measure(String path, int threads, List<ModelIndexCache.Source> sources, List<String> md5s,
        Path cacheDir, boolean record) throws Exception {
        ModelIndexCache cache;
        if (record) {
            cache = new ModelIndexCache(cacheDir, "index-lock-check", "server-fp", "password-fp");
        } else {
            cache = new ModelIndexCache(cacheDir, "index-lock-check", "server-fp", "password-fp");
            cache.load();
        }

        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        boolean contention = bean.isThreadContentionMonitoringSupported();
        if (contention && !bean.isThreadContentionMonitoringEnabled()) {
            bean.setThreadContentionMonitoringEnabled(true);
        }
        com.sun.management.ThreadMXBean allocationBean = bean instanceof com.sun.management.ThreadMXBean sun ? sun : null;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger hits = new AtomicInteger();
        AtomicLong blockedNanos = new AtomicLong();
        AtomicLong blockedCount = new AtomicLong();
        AtomicLong allocatedBytes = new AtomicLong();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        for (int worker = 0; worker < threads; worker++) {
            final int workerIndex = worker;
            pool.submit(() -> {
                long threadId = Thread.currentThread().getId();
                long allocatedBefore = allocationBean == null ? -1L : allocationBean.getThreadAllocatedBytes(threadId);
                ThreadInfo before = contention ? bean.getThreadInfo(threadId) : null;
                try {
                    start.await();
                    for (int i = workerIndex; i < sources.size(); i += threads) {
                        if (record) {
                            cache.record(sources.get(i), modelId(i), info(md5s.get(i)), null, null);
                        } else {
                            Optional<ModelIndexCache.Entry> hit = cache.hit(sources.get(i), modelId(i));
                            if (!hit.isPresent()) {
                                throw new AssertionError("index miss for " + modelId(i));
                            }
                            hits.incrementAndGet();
                        }
                    }
                } catch (Throwable failureSeen) {
                    failure.compareAndSet(null, failureSeen);
                } finally {
                    ThreadInfo after = contention ? bean.getThreadInfo(threadId) : null;
                    if (before != null && after != null) {
                        long blocked = after.getBlockedTime() - before.getBlockedTime();
                        if (blocked > 0L) {
                            blockedNanos.addAndGet(blocked);
                        }
                        long count = after.getBlockedCount() - before.getBlockedCount();
                        if (count > 0L) {
                            blockedCount.addAndGet(count);
                        }
                    }
                    if (allocatedBefore >= 0L) {
                        try {
                            allocatedBytes.addAndGet(allocationBean.getThreadAllocatedBytes(threadId) - allocatedBefore);
                        } catch (UnsupportedOperationException ignored) {
                            // Allocation accounting is diagnostic; the wall/lock data still stands.
                        }
                    }
                    done.countDown();
                }
            });
        }
        long started = System.nanoTime();
        start.countDown();
        if (!done.await(120, TimeUnit.SECONDS)) {
            pool.shutdownNow();
            throw new AssertionError("index lock scaling timed out path=" + path + " threads=" + threads);
        }
        long elapsed = System.nanoTime() - started;
        pool.shutdown();
        if (failure.get() != null) {
            throw new AssertionError("index lock scaling failed path=" + path + " threads=" + threads, failure.get());
        }
        if (!record && hits.get() != sources.size()) {
            throw new AssertionError("hit count " + hits.get() + " != " + sources.size());
        }
        System.out.println(
            "[YSMU-PERF] index lock scaling path=" + path
                + " threads=" + threads
                + " models=" + sources.size()
                + " wallMs=" + elapsed / 1_000_000L
                + " blockedMs=" + blockedNanos.get() / 1_000_000L
                + " blockedCount=" + blockedCount.get()
                + " allocatedBytes=" + allocatedBytes.get());
        passed++;
    }

    private static String modelId(int index) {
        return "model" + index;
    }

    private static ServerModelInfo info(String md5) {
        ServerModelInfo info = new ServerModelInfo(Collections.singleton("skin.png"), Type.FOLDER);
        info.setMd5(md5);
        return info;
    }
}
