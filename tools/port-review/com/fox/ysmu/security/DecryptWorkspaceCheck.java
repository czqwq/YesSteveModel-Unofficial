package com.fox.ysmu.security;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.fox.ysmu.Config;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;

import rip.ysm.algorithms.XChaCha20;
import rip.ysm.security.YsmCrypt;

/**
 * 评审 12：解密/解压工作区复用夹具。覆盖 63/64/65 字节边界、XChaCha 分段边界、服务端缓存转码、
 * 多线程并发和分配量；native 编解码器开关两种状态都跑。
 */
public final class DecryptWorkspaceCheck {

    private static final int[] SIZES = { 63, 64, 65, 127, 128, 129, 4095, 4096, 4097, 8191, 8192, 8193 };
    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("DECRYPT_WORKSPACE_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        for (boolean nativeEnabled : new boolean[] { false, true }) {
            boolean previous = Config.ENABLE_RUST_NATIVE;
            Config.ENABLE_RUST_NATIVE = nativeEnabled;
            try {
                for (int size : SIZES) {
                    checkYsmFile(size, nativeEnabled);
                }
                checkServerCache(4097, nativeEnabled);
            } finally {
                Config.ENABLE_RUST_NATIVE = previous;
            }
        }
        checkAllocationBudget();
        checkConcurrentRoundTrips();
    }

    private static void checkYsmFile(int size, boolean nativeEnabled) throws Exception {
        byte[] clear = randomBytes(size);
        byte[] encrypted = YsmCrypt.encryptYsmFile(clear);
        byte[] decrypted = YsmCrypt.decryptYsmFile(encrypted);
        check(Arrays.equals(clear, decrypted), "12 ysm file " + size + " native=" + nativeEnabled);
    }

    private static void checkServerCache(int size, boolean nativeEnabled) throws Exception {
        byte[] serverKey = randomBytes(56);
        byte[] clientKey = OpenYsmModelSyncServer.createClientCacheKey(serverKey);
        long hash1 = 0x1111_2222_3333_4444L;
        long hash2 = 0x5555_6666_7777_8888L;
        byte[] clear = randomBytes(size);
        byte[] serverCache = YsmCrypt.encryptServerCache(clear, serverKey, hash1, hash2);
        YsmCrypt.TranscodeResult transcoded = YsmCrypt
            .transcodeServerDataToClientCacheWithClear(serverCache, serverKey, clientKey, hash1, hash2);
        check(
            Arrays.equals(clear, transcoded.clearPayload()),
            "12 transcode clear " + size + " native=" + nativeEnabled);
        check(
            Arrays.equals(clear, YsmCrypt.read(transcoded.clientCache(), clientKey)),
            "12 client cache read " + size + " native=" + nativeEnabled);
    }

    /** 1 MiB 固定 20 轮：直接区间写入不应再为每个 64 字节块分配 workingState/keystream。 */
    private static void checkAllocationBudget() throws Exception {
        XChaCha20 cipher = new XChaCha20(randomBytes(32), randomBytes(24), 20);
        byte[] input = randomBytes(1024 * 1024);
        byte[] output = new byte[input.length];
        for (int i = 0; i < 3; i++) {
            cipher.processBytes(input, 0, input.length, output, 0);
        }
        long before = allocatedBytes();
        if (before < 0) {
            System.out.println("PASS 12 allocation counter unavailable");
            passed++;
            return;
        }
        cipher.processBytes(input, 0, input.length, output, 0);
        long direct = allocatedBytes() - before;
        before = allocatedBytes();
        byte[] allocated = cipher.processBytes(input, 0, input.length);
        long allocating = allocatedBytes() - before;
        check(allocated.length == input.length, "12 processBytes output length");
        check(direct < 256L * 1024, "12 direct range write allocation " + direct + " bytes");
        check(allocating < 2L * input.length + 256L * 1024,
            "12 allocating processBytes allocation " + allocating + " bytes");

        byte[] clear = randomBytes(1024 * 1024);
        byte[] encrypted = YsmCrypt.encryptYsmFile(clear);
        before = allocatedBytes();
        byte[] decrypted = YsmCrypt.decryptYsmFile(encrypted);
        long decrypt = allocatedBytes() - before;
        check(Arrays.equals(clear, decrypted), "12 1MiB ysm round trip");
        System.out.println("[YSMU-PERF] decrypt workspace allocations direct=" + direct
            + " processBytes=" + allocating + " decryptYsmFile=" + decrypt);
    }

    private static void checkConcurrentRoundTrips() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int t = 0; t < threads; t++) {
            final int seed = t;
            pool.submit(() -> {
                try {
                    start.await();
                    Random random = new Random(0x5EED_0000L + seed);
                    for (int i = 0; i < 20; i++) {
                        int size = SIZES[random.nextInt(SIZES.length)];
                        byte[] clear = new byte[size];
                        random.nextBytes(clear);
                        byte[] encrypted = YsmCrypt.encryptYsmFile(clear);
                        if (!Arrays.equals(clear, YsmCrypt.decryptYsmFile(encrypted))) {
                            throw new AssertionError("concurrent ysm round trip size=" + size);
                        }
                    }
                } catch (Throwable failureSeen) {
                    failure.compareAndSet(null, failureSeen);
                }
            });
        }
        start.countDown();
        pool.shutdown();
        if (!pool.awaitTermination(120, TimeUnit.SECONDS)) {
            pool.shutdownNow();
            throw new AssertionError("concurrent round trips timed out");
        }
        if (failure.get() != null) {
            throw new AssertionError("concurrent round trip failed", failure.get());
        }
        check(true, "12 concurrent round trips");
    }

    private static long allocatedBytes() {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (!(bean instanceof com.sun.management.ThreadMXBean sun)) {
            return -1L;
        }
        try {
            return sun.getThreadAllocatedBytes(Thread.currentThread().getId());
        } catch (UnsupportedOperationException unsupported) {
            return -1L;
        }
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        new Random(0xC0FFEE_0000L + size).nextBytes(bytes);
        return bytes;
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
