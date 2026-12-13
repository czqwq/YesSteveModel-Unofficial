package com.fox.ysmu.client;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.texture.ModelTextureRegistry;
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
    private static final int FRAME_SAMPLE_LIMIT = 600;
    private static final long[] FRAME_SAMPLES = new long[FRAME_SAMPLE_LIMIT];
    private static volatile long firstDrawAt;
    private static volatile long frameStart;
    private static int frameSamples;
    private static boolean frameReported;
    private static final AtomicInteger SYNC_COMPLETIONS = new AtomicInteger();

    private ClientPerfTimeline() {}

    public static void markClientInit() {
        clientInitAt = System.nanoTime();
        ysmu.LOG.info("[YSMU-PERF] client init complete elapsedMs={}", millisSinceStart());
    }

    public static void markSyncComplete(int loaded, int downloaded, int cacheHits) {
        SYNC_COMPLETIONS.incrementAndGet();
        ysmu.LOG.info(
            "[YSMU-PERF] cache registration complete elapsedMs={} loaded={} downloaded={} cacheHits={}",
            millisSinceStart(),
            loaded,
            downloaded,
            cacheHits);
    }

    /** 诊断计数：本轮进程内完成的同步轮数；同会话断线重连夹具用它区分两次进服。 */
    public static int syncCompletionCount() {
        return SYNC_COMPLETIONS.get();
    }

    /**
     * 连接边界重置逐会话诊断：同一进程重连时应再次记录“首绘”和 600 帧统计，而不是被上一轮的
     * 去重集合吞掉。只影响日志，不参与加载决策。
     */
    public static void resetForConnection() {
        FIRST_DRAWS.clear();
        firstDrawAt = 0L;
        frameStart = 0L;
        frameSamples = 0;
        frameReported = false;
    }

    public static void markFirstDraw(ResourceLocation modelId) {
        if (modelId == null || !FIRST_DRAWS.add(modelId.toString())) {
            return;
        }
        if (firstDrawAt == 0L) {
            firstDrawAt = System.nanoTime();
        }
        long sinceInit = clientInitAt == 0L ? -1L : (System.nanoTime() - clientInitAt) / 1_000_000L;
        ysmu.LOG.info(
            "[YSMU-PERF] first correct draw model={} sinceInitMs={} elapsedMs={} gpuKb={}",
            modelId,
            sinceInit,
            millisSinceStart(),
            ModelTextureRegistry.residentGpuBytes() / 1024L);
    }

    /** Render tick START. */
    public static void beginFrame() {
        if (firstDrawAt != 0L && !frameReported && frameStart == 0L) {
            frameStart = System.nanoTime();
        }
    }

    /** Render tick END: keep the first 600 post-first-draw frames, then report p95/p99 once. */
    public static void endFrame() {
        long started = frameStart;
        if (started == 0L) {
            return;
        }
        frameStart = 0L;
        if (frameSamples >= FRAME_SAMPLE_LIMIT) {
            return;
        }
        FRAME_SAMPLES[frameSamples++] = System.nanoTime() - started;
        if (frameSamples >= FRAME_SAMPLE_LIMIT) {
            reportFrames();
        }
    }

    private static synchronized void reportFrames() {
        if (frameReported) {
            return;
        }
        frameReported = true;
        long[] sorted = Arrays.copyOf(FRAME_SAMPLES, frameSamples);
        Arrays.sort(sorted);
        long p95 = sorted[Math.min(sorted.length - 1, (int) Math.ceil(sorted.length * 0.95) - 1)];
        long p99 = sorted[Math.min(sorted.length - 1, (int) Math.ceil(sorted.length * 0.99) - 1)];
        Runtime runtime = Runtime.getRuntime();
        long heapUsed = runtime.totalMemory() - runtime.freeMemory();
        ysmu.LOG.info(
            "[YSMU-PERF] frames samples={} p95Ms={} p99Ms={} heapUsedMb={} gpuMb={}",
            sorted.length,
            p95 / 1_000_000.0,
            p99 / 1_000_000.0,
            heapUsed / (1024L * 1024L),
            ModelTextureRegistry.residentGpuBytes() / (1024L * 1024L));
    }

    private static long millisSinceStart() {
        return System.currentTimeMillis() - STARTED_MILLIS;
    }
}
