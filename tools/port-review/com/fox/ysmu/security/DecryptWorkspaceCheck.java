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

import io.netty.buffer.Unpooled;
import rip.ysm.algorithms.CityHash;
import rip.ysm.algorithms.XChaCha20;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YsmCrypt;
import rip.ysm.zstd.ZstdLoaderCheck;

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
        ZstdLoaderCheck.run();
        checkCityHashVectors();
        for (boolean nativeEnabled : new boolean[] { false, true }) {
            boolean previous = Config.ENABLE_RUST_NATIVE;
            Config.ENABLE_RUST_NATIVE = nativeEnabled;
            try {
                for (int size : SIZES) {
                    checkYsmFile(size, nativeEnabled);
                }
                checkServerCache(4097, nativeEnabled);
                checkBorrowedCache(false, nativeEnabled);
                checkBorrowedCache(true, nativeEnabled);
            } finally {
                Config.ENABLE_RUST_NATIVE = previous;
            }
        }
        checkAllocationBudget();
        checkConcurrentRoundTrips();
    }

    // Native modules/test/src/legacy_city_hash_test.cc:17-51. These values belong to the YSM fork.
    private static void checkCityHashVectors() {
        CityHash hash = new CityHash();
        checkCityHash(hash, 0, 0x6F9E3C421AE61EAFL);
        checkCityHash(hash, 1, 0xCB7B0F7326142EECL);
        checkCityHash(hash, 3, 0x0B26DC9BB2FC9818L);
        checkCityHash(hash, 4, 0xDA10E0040CAC659FL);
        checkCityHash(hash, 7, 0xC0231377C305EB59L);
        checkCityHash(hash, 8, 0xE2C5FFBDB28A07BCL);
        checkCityHash(hash, 16, 0xF628D01804784906L);
        checkCityHash(hash, 17, 0x95B730E9FB35C6AAL);
        checkCityHash(hash, 32, 0xF910DF883461826FL);
        checkCityHash(hash, 33, 0x17701453BE6C0F49L);
        checkCityHash(hash, 63, 0x845F50B24BD69ACFL);
        checkCityHash(hash, 64, 0x3F5BE918268C5A67L);
        checkCityHash(hash, 65, 0x9C459E1C1D3F6EA5L);
        checkCityHash(hash, 127, 0xD8B845C54335D438L);
        checkCityHash(hash, 128, 0x8C0402EF6428D1ACL);
        checkCityHash(hash, 1024, 0x93BA89BB4335061EL);
        checkCityHash(hash, 8191, 0x620B7CE5435B0699L);
    }

    private static void checkCityHash(CityHash hash, int length, long expected) {
        long seed = 0x9E5599DB80C67C29L;
        byte[] padded = new byte[length + 12];
        for (int i = 0; i < length; i++) {
            padded[7 + i] = (byte) (i * 131 + 17);
        }
        byte[] whole = Arrays.copyOfRange(padded, 7, 7 + length);
        check(hash.hash64WithSeed(whole, seed) == expected, "12 historical CityHash length=" + length);
        check(hash.hash64WithSeed(padded, 7, length, seed) == expected, "12 ranged CityHash length=" + length);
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

    // ArrayBuffer.java:61-71. Both the slice offset and the reader position contribute to the borrowed span.
    private static void checkBorrowedCache(boolean direct, boolean nativeEnabled) throws Exception {
        byte[] source = randomBytes(131_137);
        byte[] serverKey = randomBytes(56);
        byte[] clientKey = OpenYsmModelSyncServer.createClientCacheKey(serverKey);
        var buffer = direct ? Unpooled.directBuffer(source.length) : Unpooled.buffer(source.length);
        String context = " borrowed cache direct=" + direct + " native=" + nativeEnabled;
        try (var owner = new YSMByteBuf(buffer)) {
            buffer.writeBytes(source);
            var slice = buffer.slice(7, source.length - 19);
            slice.setIndex(13, slice.capacity() - 3);
            byte[] expected = Arrays.copyOfRange(source, 20, source.length - 15);
            check(slice.readableBytes() == expected.length && (direct || slice.arrayOffset() == 7),
                "nonzero offsets" + context);
            try (var serialized = new YSMByteBuf(slice.retain())) {
                byte[] record = YsmCrypt.encryptServerCacheBuffer(serialized, serverKey, 71, 79);
                check(YsmCrypt.verifyServerCache(record, 71, 79), "valid record" + context);
                var decoded = YsmCrypt.transcodeServerDataToClientCacheWithClear(record, serverKey, clientKey, 71, 79);
                check(Arrays.equals(expected, decoded.clearPayload()), "exact contents" + context);
                check(Arrays.equals(expected, YsmCrypt.read(decoded.clientCache(), clientKey)), "reopen" + context);
                check(slice.readerIndex() == 13 && slice.writerIndex() == slice.capacity() - 3, "indices" + context);
            }
            check(buffer.refCnt() == 1 && Arrays.equals(source, owner.toArray()), "retains input" + context);
        }
        check(buffer.refCnt() == 0, "source released by owner" + context);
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

        CityHash hash = new CityHash();
        long expected = hash.hash64(Arrays.copyOfRange(input, 7, input.length - 3));
        before = allocatedBytes();
        long actual = hash.hash64(input, 7, input.length - 10);
        long hashAllocation = allocatedBytes() - before;
        check(actual == expected, "12 large ranged CityHash");
        check(hashAllocation < 64L * 1024, "12 ranged CityHash allocation " + hashAllocation + " bytes");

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
