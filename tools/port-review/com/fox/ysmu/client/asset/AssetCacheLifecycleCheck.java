package com.fox.ysmu.client.asset;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.asset.provider.GeoModelProvider;
import com.fox.ysmu.client.model.locator.PlayerLocator;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ResourceDiagnostics;
import com.fox.ysmu.util.ResourceDiagnostics.Kind;

import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** Drive the worker and client queues separately so each ownership transfer can be checked without GL or JNI. */
public final class AssetCacheLifecycleCheck {

    private static final String KEY = "model/main";
    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("ASSET_CACHE_LIFECYCLE_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    public static void run() {
        passed = 0;
        installAndRelease();
        registerDuringReload();
        cancelDuringReload();
        failAndRetry();
        dispatchFailure();
        discardGeometry();
    }

    private static void installAndRelease() {
        var probe = new Probe();
        var cache = probe.cache;
        check(cache.get(KEY) == null && cache.get(KEY) == null && probe.worker.size() == 1, "one load per key");
        probe.worker.remove().run();
        check(probe.applied.isEmpty() && cache.isPending(KEY), "worker cannot publish");
        probe.client.remove().run();
        check(cache.get(KEY) == probe.value && probe.applied.equals(List.of(probe.value)), "client adopts once");
        cache.release(KEY);
        cache.release(KEY);
        check(cache.size() == 0 && probe.released.equals(List.of(probe.value)) && probe.discarded.isEmpty(),
            "only installed values go through release");
    }

    private static void registerDuringReload() {
        for (boolean missing : new boolean[] { false, true }) {
            var probe = new Probe();
            if (missing) probe.value = null;
            var installed = new Object();
            probe.cache.get(KEY);
            probe.worker.remove().run();
            probe.cache.register(KEY, installed);
            probe.client.remove().run();
            check(probe.cache.get(KEY) == installed && probe.worker.isEmpty() && probe.applied.isEmpty(),
                "late success or null cannot overwrite a synchronous registration");
            check(probe.discarded.equals(missing ? List.of() : List.of(probe.value)) && probe.released.isEmpty(),
                "only a distinct non-null candidate needs disposal");
        }
        var pinned = new Probe();
        pinned.cache.get(KEY);
        pinned.worker.remove().run();
        pinned.cache.register(KEY, pinned.value);
        pinned.cache.clearExcept(KEY::equals);
        pinned.client.remove().run();
        check(pinned.cache.get(KEY) == pinned.value && pinned.discarded.isEmpty() && pinned.released.isEmpty(),
            "a retained ready entry owns its exact value across generations");
    }

    private static void cancelDuringReload() {
        var probe = new Probe();
        probe.cache.get(KEY);
        probe.worker.remove().run();
        Object first = probe.value;
        probe.cache.release(KEY);
        check(probe.cache.size() == 0 && probe.released.isEmpty(), "cancelling never releases a key by itself");
        probe.value = new Object();
        probe.cache.get(KEY);
        probe.worker.remove().run();
        probe.client.remove().run();
        check(probe.cache.isPending(KEY) && probe.applied.isEmpty() && probe.discarded.equals(List.of(first)),
            "a revoked entry cannot replace another load with the same key and generation");
        probe.client.remove().run();
        check(probe.cache.get(KEY) == probe.value, "the newer load can still publish");

        var cleared = new Probe();
        cleared.onLoad = () -> cleared.cache.clearExcept(key -> true);
        cleared.cache.get(KEY);
        cleared.worker.remove().run();
        check(cleared.cache.size() == 0 && cleared.client.isEmpty() && cleared.discarded.equals(List.of(cleared.value)),
            "a load finishing after clear cannot queue a candidate even when its key would be retained");
    }

    private static void failAndRetry() {
        var unavailable = new Probe();
        unavailable.onLoad = () -> {
            throw new IllegalStateException("load failed");
        };
        var cooling = new AssetCache<>(unavailable, Long.MAX_VALUE, unavailable.worker::add, unavailable.client::add);
        cooling.get(KEY);
        unavailable.worker.remove().run();
        unavailable.client.remove().run();
        check(cooling.get(KEY) == null && unavailable.worker.isEmpty() && unavailable.discarded.isEmpty(),
            "a load exception has no candidate and observes the retry cooldown");

        var probe = new Probe();
        probe.rejectApply = true;
        probe.rejectDiscard = true;
        probe.cache.get(KEY);
        probe.worker.remove().run();
        probe.client.remove().run();
        check(probe.discarded.equals(List.of(probe.value)) && probe.released.isEmpty(),
            "publication failure rejects its candidate once even if cleanup reports an error");
        probe.rejectApply = false;
        probe.value = new Object();
        probe.cache.get(KEY);
        probe.worker.remove().run();
        probe.client.remove().run();
        check(probe.cache.get(KEY) == probe.value, "a failed publication remains retryable");
    }

    private static void dispatchFailure() {
        var probe = new Probe();
        var rejected = new AssetCache<>(probe, 0L, task -> {
            throw new RejectedExecutionException("worker stopped");
        }, probe.client::add);
        rejected.get(KEY);
        check(!rejected.isPending(KEY) && probe.client.isEmpty(), "worker rejection cannot leave a pending load");

        var cache = new AssetCache<>(probe, 0L, probe.worker::add, task -> {
            probe.client.add(task);
            throw new RejectedExecutionException("client stopped");
        });
        cache.get(KEY);
        probe.worker.remove().run();
        check(!cache.isPending(KEY) && probe.discarded.equals(List.of(probe.value)),
            "a failed client handoff disposes its own result");
        cache.get(KEY);
        probe.client.remove().run();
        check(cache.isPending(KEY) && probe.applied.isEmpty() && probe.discarded.size() == 1,
            "a rejected callback cannot claim the next attempt on the same entry");
        cache.clear();
        probe.worker.remove().run();
        check(probe.client.isEmpty() && probe.discarded.size() == 1 && probe.loads == 1,
            "a worker still in the queue at clear skips the obsolete bake");

        var inline = new Probe();
        var accepted = new AssetCache<>(inline, 0L, inline.worker::add, task -> {
            task.run();
            throw new RejectedExecutionException("client stopped after completion");
        });
        accepted.get(KEY);
        inline.worker.remove().run();
        check(accepted.get(KEY) == inline.value && inline.applied.size() == 1 && inline.discarded.isEmpty(),
            "dispatch failure after inline adoption cannot dispose the installed value");
    }

    private static void discardGeometry() {
        PlayerLocator.init(ignored -> {});
        var base = new ResourceLocation("ysmu", "asset_cache_lifecycle_check");
        var id = ModelIdUtil.getMainId(base);
        var models = GeckoLibCache.getInstance().getGeoModels();
        var installed = new GeoModel();
        var candidate = new GeoModel();
        var provider = new GeoModelProvider();
        var previous = models.put(id, installed);
        var textures = ClientModelManager.MODELS.put(base, new ArrayList<>() {
            @Override
            public String toString() {
                throw new IllegalStateException("publication diagnostic failed");
            }
        });
        try {
            ResourceDiagnostics.track(Kind.GEO, candidate, "unpublished geometry");
            for (int attempt = 0; attempt < 2; ++attempt) {
                if (attempt == 1) models.remove(id);
                try {
                    provider.apply(id, candidate);
                    throw new AssertionError("diagnostic fault did not reach publication");
                } catch (IllegalStateException failure) {
                    check("publication diagnostic failed".equals(failure.getMessage()), "expected publication fault");
                }
                check(models.get(id) == (attempt == 0 ? installed : null), "restore the previous engine binding");
            }
            models.put(id, installed);
            provider.discard(id, candidate);
            check(models.get(id) == installed && ResourceDiagnostics.untrack(Kind.GEO, candidate) == null,
                "real geometry discard retires the candidate while preserving another publication");
        } finally {
            ResourceDiagnostics.untrack(Kind.GEO, candidate);
            if (textures == null) ClientModelManager.MODELS.remove(base);
            else ClientModelManager.MODELS.put(base, textures);
            if (previous == null) models.remove(id);
            else models.put(id, previous);
        }
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
        ++passed;
    }

    private static final class Probe implements AssetProvider<String, Object> {

        final ArrayDeque<Runnable> worker = new ArrayDeque<>();
        final ArrayDeque<Runnable> client = new ArrayDeque<>();
        final AssetCache<String, Object> cache = new AssetCache<>(this, 0L, worker::add, client::add);
        final List<Object> applied = new ArrayList<>();
        final List<Object> released = new ArrayList<>();
        final List<Object> discarded = new ArrayList<>();
        Object value = new Object();
        Runnable onLoad = () -> {};
        int loads;
        boolean rejectApply;
        boolean rejectDiscard;

        @Override
        public Object load(String key) {
            ++loads;
            onLoad.run();
            return value;
        }

        @Override
        public void apply(String key, Object candidate) {
            if (rejectApply) throw new IllegalStateException("apply failed");
            applied.add(candidate);
        }

        @Override
        public void discard(String key, Object candidate) {
            discarded.add(candidate);
            if (rejectDiscard) throw new IllegalStateException("discard failed");
        }

        @Override
        public void release(String key, Object installed, ReleaseMode mode) {
            released.add(installed);
        }

        @Override
        public ReleaseMode defaultReleaseMode() {
            return ReleaseMode.DROP_HEAP;
        }

        @Override
        public long weight(String key, Object installed) {
            return 0L;
        }
    }
}
