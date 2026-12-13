package com.fox.ysmu.client;

import java.lang.management.ManagementFactory;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.ysmu;

/**
 * 评审 00/16 实机验收用的三个客户端时间点。诊断只写日志，不参与任何加载决策：
 * 客户端 init 完成、同步/缓存登记完成、当前玩家模型首次真正绘制。
 */
public final class ClientPerfTimeline {

    private static final long STARTED_MILLIS = ManagementFactory.getRuntimeMXBean()
        .getStartTime();
    private static volatile long clientInitAt;
    private static final Set<String> FIRST_DRAWS = ConcurrentHashMap.newKeySet();

    private ClientPerfTimeline() {}

    public static void markClientInit() {
        clientInitAt = System.nanoTime();
        ysmu.LOG.info("[YSMU-PERF] client init complete elapsedMs={}", millisSinceStart());
    }

    public static void markSyncComplete(int loaded, int downloaded, int cacheHits) {
        ysmu.LOG.info(
            "[YSMU-PERF] cache registration complete elapsedMs={} loaded={} downloaded={} cacheHits={}",
            millisSinceStart(),
            loaded,
            downloaded,
            cacheHits);
    }

    public static void markFirstDraw(ResourceLocation modelId) {
        if (modelId == null || !FIRST_DRAWS.add(modelId.toString())) {
            return;
        }
        long sinceInit = clientInitAt == 0L ? -1L : (System.nanoTime() - clientInitAt) / 1_000_000L;
        ysmu.LOG.info(
            "[YSMU-PERF] first correct draw model={} sinceInitMs={} elapsedMs={}",
            modelId,
            sinceInit,
            millisSinceStart());
    }

    private static long millisSinceStart() {
        return System.currentTimeMillis() - STARTED_MILLIS;
    }
}
