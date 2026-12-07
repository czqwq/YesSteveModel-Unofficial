package com.fox.ysmu.model;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.ServerPackData;
import com.fox.ysmu.model.format.Type;

/** Runs the production admission, candidate registration, publication and failure paths with a stalled scanner. */
public final class AsyncReloadCheck {
    private static int passed;

    public static void main(String[] args) throws Exception {
        Thread owner = Thread.currentThread();
        var worker = Executors.newSingleThreadExecutor();
        BlockingQueue<Runnable> completions = new LinkedBlockingQueue<>();
        CatalogReload<ServerModelManager.Catalog> reload = new CatalogReload<>(worker, completions::add);
        AtomicInteger failures = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        try {
            ServerModelManager.clearModelCaches();
            register("old", false);
            Set<Map.Entry<String, ServerModelInfo>> retained = ServerModelManager.CACHE_NAME_INFO.entrySet();
            check(reload.start(() -> ServerModelManager.prepareCatalog(() -> {
                check(Thread.currentThread() != owner, "scanner runs off owner thread");
                register("new", true);
                entered.countDown();
                await(release);
            }), candidate -> {
                check(Thread.currentThread() == owner, "publication runs on owner thread");
                ServerModelManager.publishCatalog(candidate);
            }, failure -> { throw new AssertionError(failure); }), "first reload accepted");
            check(entered.await(5, TimeUnit.SECONDS), "scanner reached simulated slow disk work");
            for (int i = 0; i < 1000; i++) {
                if (!ServerModelManager.hasModel(new ResourceLocation("ysmu", "old"))
                    || ServerModelManager.CACHE_NAME_INFO.containsKey("new")) {
                    throw new AssertionError("candidate leaked to online readers");
                }
            }
            check(true, "1000 owner reads proceed while scanner is blocked");
            check(!reload.start(() -> null, ignored -> {}, ignored -> {}), "overlapping reload is BUSY");
            release.countDown();
            Runnable ready = take(completions);
            check(ServerModelManager.CACHE_NAME_INFO.containsKey("old"), "finished scan waits for owner publication");
            check(!reload.start(() -> null, ignored -> {}, ignored -> {}), "queued publication still owns admission");
            ready.run();
            check(!ServerModelManager.CACHE_NAME_INFO.containsKey("old")
                && ServerModelManager.CACHE_NAME_INFO.containsKey("new"), "new catalog replaces old in one publication");
            check(ServerModelManager.OPEN_YSM_SYNC_INFO.containsKey("new")
                && ServerModelManager.CONFIG_DECLARATIONS.containsKey("new")
                && ServerModelManager.PACKS.containsKey("new/")
                && ServerModelManager.isAuthModel(new ResourceLocation("ysmu", "new")),
                "sync metadata, declarations, packs and authorization publish together");
            check(retained.iterator().next().getKey().equals("old"), "existing catalog iteration retains its generation");
            try {
                ServerModelManager.CACHE_NAME_INFO.clear();
                throw new AssertionError("published catalog view allowed mutation");
            } catch (UnsupportedOperationException expected) {
                check(true, "public catalog view cannot be cleared by a consumer");
            }

            check(reload.start(() -> ServerModelManager.prepareCatalog(() -> {
                register("broken", false);
                throw new IllegalStateException("fixture disk failure");
            }), ServerModelManager::publishCatalog, failure -> {
                check(Thread.currentThread() == owner && failure instanceof IllegalStateException, "failure is reported on owner");
                failures.incrementAndGet();
            }), "retry after success accepted");
            take(completions).run();
            check(failures.get() == 1 && ServerModelManager.CACHE_NAME_INFO.containsKey("new")
                && !ServerModelManager.CACHE_NAME_INFO.containsKey("broken"), "failed candidate retains complete old catalog");
            worker.submit(() -> check(ServerModelManager.CACHE_NAME_INFO.containsKey("new"),
                "failed scan removes worker's candidate context")).get(5, TimeUnit.SECONDS);

            check(reload.start(() -> ServerModelManager.prepareCatalog(() -> register("stale", false)),
                ignored -> { throw new AssertionError("stopped server published"); }, ignored -> {}), "cancel fixture accepted");
            Runnable stale = take(completions);
            reload.cancel();
            check(reload.start(() -> ServerModelManager.prepareCatalog(() -> register("retry", false)),
                ServerModelManager::publishCatalog, ignored -> {}), "new server can reload after cancellation");
            stale.run();
            check(!reload.start(() -> null, ignored -> {}, ignored -> {}), "stale completion cannot unlock newer job");
            take(completions).run();
            check(ServerModelManager.CACHE_NAME_INFO.containsKey("retry")
                && !ServerModelManager.CACHE_NAME_INFO.containsKey("stale"), "only current server result is published");

            CatalogReload<Object> rejected = new CatalogReload<>(task -> { throw new RejectedExecutionException(); }, completions::add);
            check(rejected.start(Object::new, ignored -> {}, failure -> failures.incrementAndGet()), "rejected worker gets a completion");
            take(completions).run();
            check(failures.get() == 2, "worker rejection reports failure and releases admission");
            check(rejected.start(Object::new, ignored -> {}, ignored -> {}), "worker rejection permits retry");
            take(completions).run();
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
        System.out.println("ASYNC_RELOAD_RESULT pass=" + passed + " fail=0");
    }

    private static void register(String id, boolean auth) {
        Path root = auth ? ServerModelManager.AUTH : ServerModelManager.CUSTOM;
        ServerModelInfo info = new ServerModelInfo(Set.of("skin"), Type.FOLDER);
        info.setMd5("0123456789ABCDEF0123456789ABCDEF");
        ServerModelManager.registerModel(id, info, new OpenYsmSyncInfo(id, info.getMd5(), 1, 2, 32, false),
            root.resolve(id), root, new ConfigDeclarations());
        ServerModelManager.registerPack(id + "/", new ServerPackData(id + "/", id, "", null, null, 0, 0, 0), root.resolve(id), root);
    }

    private static Runnable take(BlockingQueue<Runnable> queue) throws InterruptedException {
        Runnable task = queue.poll(5, TimeUnit.SECONDS);
        if (task == null) throw new AssertionError("completion timed out");
        return task;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("scanner release timed out");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private static synchronized void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
