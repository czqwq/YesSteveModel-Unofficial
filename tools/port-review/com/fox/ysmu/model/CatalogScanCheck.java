package com.fox.ysmu.model;

import java.nio.file.Files;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.model.format.ModelIndexCache;

/** Runs startup and asynchronous rescanning against the actual bundled model corpus in a dedicated test directory. */
public final class CatalogScanCheck {
    private static int passed;

    public static void main(String[] args) throws Exception {
        Thread owner = Thread.currentThread();
        ServerModelManager.reloadPacks();
        Set<String> original = Set.copyOf(ServerModelManager.CACHE_NAME_INFO.keySet());
        check(!original.isEmpty(), "real built-in corpus was discovered and baked");
        byte[] password = Files.readAllBytes(ServerModelManager.PASSWORD_FILE);
        byte[] key = ServerModelManager.OPEN_YSM_SERVER_KEY.clone();
        var oldIteration = ServerModelManager.CACHE_NAME_INFO.entrySet();
        // Exercise parsing/baking on the worker too, rather than validating only the warm-index fast path.
        Files.delete(ServerModelManager.CACHE_SERVER.resolve(ModelIndexCache.INDEX_FILE_NAME));
        var retainedFile = ServerModelManager.CACHE_SERVER.resolve("00000000000000000000000000000000");
        Files.write(retainedFile, new byte[]{1, 2, 3});
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean completed = new AtomicBoolean();
        AtomicReference<Throwable> error = new AtomicReference<>();
        check(ServerModelManager.reloadPacksAsync(() -> {
            if (Thread.currentThread() == owner) throw new AssertionError("disk validation ran on owner");
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("release timed out");
            } catch (InterruptedException failure) {
                throw new AssertionError(failure);
            }
        }, elapsed -> {
            check(Thread.currentThread() == owner, "real scan completion runs on owner thread");
            completed.set(true);
        }, error::set), "production asynchronous reload accepted");
        check(entered.await(10, TimeUnit.SECONDS), "production validation runs on worker");
        check(ServerModelManager.CACHE_NAME_INFO.keySet().equals(original), "online catalog is intact during blocked validation");
        check(!ServerModelManager.reloadPacksAsync(() -> {}, ignored -> {}, error::set), "production reload rejects overlap");
        release.countDown();
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        int ownerTurns = 0;
        while (!completed.get() && error.get() == null && System.nanoTime() < deadline) {
            DeferredWork.drainServer();
            ownerTurns++;
            Thread.sleep(10);
        }
        if (error.get() != null) throw new AssertionError("real async scan failed", error.get());
        check(completed.get() && ownerTurns > 0, "owner continues processing while real corpus rescans");
        check(ServerModelManager.CACHE_NAME_INFO.keySet().equals(original), "real rescan publishes the complete same model set");
        check(oldIteration.size() == original.size(), "old iteration survives real rescan");
        check(Arrays.equals(password, Files.readAllBytes(ServerModelManager.PASSWORD_FILE))
            && Arrays.equals(key, ServerModelManager.OPEN_YSM_SERVER_KEY), "live reload keeps both session encryption keys stable");
        check(Files.exists(retainedFile), "live reload retains old cache files for in-flight transfers");
        System.out.println("CATALOG_SCAN_RESULT pass=" + passed + " fail=0 models=" + original.size() + " ownerTurns=" + ownerTurns);
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
