package com.fox.ysmu.client.sync;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Map;

import net.minecraft.util.ResourceLocation;

import org.apache.commons.io.FileUtils;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientPerfTimeline;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * 客户端本地模型加载（仅自己可见）。
 *
 * 由客户端命令 /ysmclient load 触发（{@code CommandYsmClient}），并在客户端 init 阶段由
 * {@code ClientProxy#startLocalModelRegistration} 先跑一次；把客户端本地扫描到的模型
 * （config/ysmu/custom + builtin，由 {@code ServerModelManager.reloadPacks()} 在客户端也构建）
 * 注册为客户端模型，仅自己可见——其他玩家没有这些模型，看到你仍为默认模型。这也是连上一个
 * **没有装 YSMU 的服务器**时唯一的模型来源：对端不会发任何同步包，客户端能画的只有自己这份目录。
 *
 * 隔离性：
 * - 完全复用真实同步的「转码/解密/解析/apply」路径
 * （{@link OpenYsmModelSyncClient#registerLocalModel(OpenYsmSyncInfo, byte[])}），不经过网络；
 * - 已经有**可构建内容**的模型（已发布或已停放）跳过不覆盖，避免本地/服务端同名版本混淆；
 * - 本地注册与真实同步通过 OpenYsmModelSyncClient 的类锁隔离，绝不污染同步状态；
 * - 懒加载通过 {@code readClientCacheToClearBytes} 的本地密钥回退保持可用（不白模）。
 *
 * <p>
 * <b>跳过条件问的是「这个客户端手上还有没有可构建的负载」，不是「这个 id 在不在
 * {@link ClientModelManager#MODELS} 里」。</b>两者在正常路径上等价，但在一个方向上不等价，而那个方向正是本方法
 * 唯一有用的地方：连接边界（{@code ClientModelManager#clearConnectionState}）会把对端投递的负载状态丢掉，而
 * {@code MODELS} 是渲染线程读的普通 HashMap、由下一次同步在客户端线程上整体清掉——所以「还在列表里、但已经没有
 * 任何可构建负载」是一个真实状态。{@code ClientModelManager#ensureGeometry} 把「没有 PENDING_GEOMETRY 条目」读作
 * 「这个 id 我根本不认识，别再等」，因此那种模型永远不会再被构建、每帧都退到内置兜底；按 id 跳过的旧条件又让
 * 本方法帮不上忙（重新注册才是让它重新可画的唯一途径）。上游对应物是目录索引保持可重新打开的背衬
 * （{@code CatalogIndexSnapshot}）加「显式 retry/reload 才给被拒内容新的尝试资格」
 * （{@code docs/architecture/model-management/failure-and-recovery.md:13,28}），这里就是「凡是没有可构建内容的
 * 都重新登记一次」；与被拒模型的对应关系由 {@code clearConnectionState} 对 {@code GEOMETRY_FAILED} 的处理承担。
 */
@SideOnly(Side.CLIENT)
public final class LocalModelLoader {

    private LocalModelLoader() {}

    /**
     * 把本地扫描索引中的模型全部注册为客户端模型（后台线程，渐进式）。
     *
     * @return int[3] = { 新注册数, 已存在跳过数, 失败数 }
     */
    public static int[] registerLocalModels() {
        return registerLocalModels(ClientModelManager.currentGeneration());
    }

    /** A single local catalog publication owns every cache read and fallback in this batch. */
    public static int[] registerLocalModels(long generation) {
        // ClientModelSession.java:529-539. A new local pass must not repopulate a rejected AUTO catalog.
        // A pass that was already running when rejection arrived is retired by the generation checks below.
        if (ServerSwitchState.isIntrinsicDefaultOnly() || generation != ClientModelManager.currentGeneration())
            return new int[3];
        int registered = 0, skipped = 0, failed = 0;
        int cacheHits = 0, serverReads = 0;
        long started = System.nanoTime();
        boolean tracing = ClientPerfTimeline.perfTraceEnabled();
        LocalRegistrationSummary summary = tracing ? new LocalRegistrationSummary() : null;
        // Process-wide counters sampled around this pass; a concurrent server sync would be included too.
        long sidecarWritesBefore = tracing ? CatalogSidecar.writeCount() : 0L;
        long sidecarReusesBefore = tracing ? CatalogSidecar.reuseCount() : 0L;
        Map<String, OpenYsmSyncInfo> index = ServerModelManager.OPEN_YSM_SYNC_INFO;
        for (OpenYsmSyncInfo info : index.values()) {
            if (generation != ClientModelManager.currentGeneration()) break;
            ClientPerfTimeline.RegistrationTrace trace = tracing
                ? ClientPerfTimeline.beginRegistrationTrace(info.getModelId())
                : null;
            // 已经有可构建内容的模型（服务器同名模型 / default / 之前已加载的本地模型）跳过：重新登记只会让
            // 停放负载与贴图再走一遍，还可能让同名的本地版本顶掉对端已经发布的那一份。
            ResourceLocation mainId = ModelIdUtil.getMainId(new ResourceLocation(ysmu.MODID, info.getModelId()));
            // BuiltinModelCatalog.java:57-70. Only the intrinsic loader may install the default, even at startup.
            if (ClientModelManager.isDefaultModelId(mainId) || ClientModelManager.isModelAvailable(mainId)) {
                skipped++;
                if (trace != null) {
                    trace.path = "skip";
                    trace.outcome = "skipped-available";
                    ClientPerfTimeline.logRegistrationTrace(trace);
                    summary.add(trace);
                }
                continue;
            }
            // 评审 06a：先试已经验签的 cache/client/0。有效命中时不再读服务端缓存、不再转码、不再写盘。
            if (OpenYsmModelSyncClient.tryRegisterLocalModelFromClientCache(info, trace, generation)) {
                cacheHits++;
                registered++;
                if (trace != null) {
                    trace.outcome = "queued-cache";
                    ClientPerfTimeline.logRegistrationTrace(trace);
                    summary.add(trace);
                }
                continue;
            }
            if (generation != ClientModelManager.currentGeneration()) break;
            File serverCache = ServerModelManager.CACHE_SERVER.resolve(info.getCacheFileName())
                .toFile();
            if (!serverCache.isFile()) {
                failed++;
                if (trace != null) {
                    markFailure(trace, "missing-server-cache");
                    ClientPerfTimeline.logRegistrationTrace(trace);
                    summary.add(trace);
                }
                continue;
            }
            try {
                serverReads++;
                long readStart = trace == null ? 0L : System.nanoTime();
                byte[] serverBytes = FileUtils.readFileToByteArray(serverCache);
                if (trace != null) {
                    trace.serverReadNanos = System.nanoTime() - readStart;
                }
                if (OpenYsmModelSyncClient.registerLocalModel(info, serverBytes, trace, generation)) {
                    registered++;
                    if (trace != null) {
                        trace.outcome = "queued-server";
                        ClientPerfTimeline.logRegistrationTrace(trace);
                        summary.add(trace);
                    }
                } else {
                    failed++;
                    if (trace != null) {
                        markFailure(trace, "failed-server");
                        ClientPerfTimeline.logRegistrationTrace(trace);
                        summary.add(trace);
                    }
                }
            } catch (Exception e) {
                failed++;
                if (trace != null) {
                    markFailure(trace, "failed-exception");
                    ClientPerfTimeline.logRegistrationTrace(trace);
                    summary.add(trace);
                }
                ysmu.LOG.warn("[YSMU-LOCAL] Failed to register local model {}: {}", info.getModelId(), e.getMessage());
            }
        }
        // ClientCatalogProjection.java:136-164. The local publication also includes the old 1.7 folder and
        // YSGP containers, for which there is no OpenYSM index entry. Only the local process owns these files.
        for (var entry : ServerModelManager.CACHE_NAME_INFO.entrySet()) {
            if (generation != ClientModelManager.currentGeneration()) break;
            String name = entry.getKey();
            if (index.containsKey(name)) continue;
            var model = new ResourceLocation(ysmu.MODID, name);
            if (ClientModelManager.isDefaultModelId(model)) continue;
            if (ClientModelManager.isModelAvailable(ModelIdUtil.getMainId(model))) {
                skipped++;
                continue;
            }
            String file = entry.getValue()
                .getMd5();
            if (!ServerModelInfo.hasWellFormedCacheFileName(file)) continue;
            var location = ServerModelManager.registeredLocation(name);
            try {
                serverReads++;
                var data = readLocalLegacy(name, file);
                OpenYsmModelSyncClient.scheduleOnClientThread(() -> {
                    if (generation != ClientModelManager.currentGeneration()
                        || ClientModelManager.isModelRegisteredByConnection(model)
                        || !isLocalLegacy(name, file)) return;
                    ClientModelManager.registerAll(data, "l:" + file, false, false, location);
                    ClientModelManager.rememberLegacyModelCache(model, file, true);
                    ClientModelManager.markCatalogContentReloadable(data);
                });
                registered++;
            } catch (IOException | RuntimeException failure) {
                failed++;
                ysmu.LOG.warn("[YSMU-LOCAL] Failed to register legacy model {}: {}", name, failure.getMessage());
            }
        }
        ysmu.LOG.info(
            "[YSMU-LOCAL] Local model load complete: registered={}, skipped={}, failed={} cacheHits={}, serverReads={}, elapsedMs={}",
            registered,
            skipped,
            failed,
            cacheHits,
            serverReads,
            (System.nanoTime() - started) / 1_000_000L);
        if (summary != null) {
            summary.log(
                System.nanoTime() - started,
                registered,
                skipped,
                failed,
                cacheHits,
                serverReads,
                CatalogSidecar.writeCount() - sidecarWritesBefore,
                CatalogSidecar.reuseCount() - sidecarReusesBefore);
        }
        return new int[] { registered, skipped, failed };
    }

    private static boolean isLocalLegacy(String name, String file) {
        var current = ServerModelManager.CACHE_NAME_INFO.get(name);
        return current != null && !ServerModelManager.OPEN_YSM_SYNC_INFO.containsKey(name)
            && ServerModelInfo.hasWellFormedCacheFileName(file)
            && file.equals(current.getMd5());
    }

    /** Same source validation as PreviewSource.read, with the local process's existing cache reader. */
    public static ModelData readLocalLegacy(String name, String file) throws IOException {
        if (!isLocalLegacy(name, file)) throw new IOException("Retired local catalog member");
        var path = ServerModelManager.CACHE_SERVER.resolve(file);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing legacy model");
        byte[] bytes;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readAllBytes();
        }
        if (!ServerModelInfo.matchesCacheContent(file, bytes)) throw new IOException("Legacy cache content changed");
        var data = EncryptTools.readLocalModel(bytes);
        if (data == null || !name.equals(data.getModelId())) throw new IOException("Mismatched legacy model");
        data.setBakeIdentity("l:" + file);
        return data;
    }

    /** Keeps a specific in-stage reason (e.g. {@code not-bridgeable}) instead of overwriting it with the fallback. */
    private static void markFailure(ClientPerfTimeline.RegistrationTrace trace, String fallback) {
        if (trace != null && "pending".equals(trace.outcome)) {
            trace.outcome = fallback;
        }
    }

    /**
     * One-line aggregate of the opt-in per-model stage lines. Diagnostics only; it never feeds a loading decision.
     * Stages that did not run on any model stay {@code -1}.
     */
    private static final class LocalRegistrationSummary {

        private int models;
        private int traced;
        private long modelSumNanos;
        private long modelMaxNanos = -1L;
        private long cacheVerifyNanos = -1L;
        private long decryptNanos = -1L;
        private long serverReadNanos = -1L;
        private long transcodeNanos = -1L;
        private long cacheWriteNanos = -1L;
        private long parseOpenNanos = -1L;
        private long deserializeNanos = -1L;
        private long footerNanos = -1L;
        private long bridgeNanos = -1L;
        private long sidecarNanos = -1L;
        private int sidecarHits;

        private void add(ClientPerfTimeline.RegistrationTrace trace) {
            if (trace == null) {
                return;
            }
            models++;
            if (trace.totalNanos >= 0L) {
                traced++;
                modelSumNanos += trace.totalNanos;
                modelMaxNanos = Math.max(modelMaxNanos, trace.totalNanos);
            }
            cacheVerifyNanos = add(cacheVerifyNanos, trace.cacheVerifyNanos);
            decryptNanos = add(decryptNanos, trace.decryptNanos);
            serverReadNanos = add(serverReadNanos, trace.serverReadNanos);
            transcodeNanos = add(transcodeNanos, trace.transcodeNanos);
            cacheWriteNanos = add(cacheWriteNanos, trace.cacheWriteNanos);
            parseOpenNanos = add(parseOpenNanos, trace.parseOpenNanos);
            deserializeNanos = add(deserializeNanos, trace.deserializeNanos);
            footerNanos = add(footerNanos, trace.footerNanos);
            bridgeNanos = add(bridgeNanos, trace.bridgeNanos);
            sidecarNanos = add(sidecarNanos, trace.sidecarNanos);
            if ("cache-sidecar".equals(trace.path)) sidecarHits++;
        }

        private static long add(long current, long value) {
            return value < 0L ? current : current < 0L ? value : current + value;
        }

        private void log(long totalNanos, int registered, int skipped, int failed, int cacheHits, int serverReads,
            long sidecarWrites, long sidecarReuses) {
            double modelAverage = traced == 0 ? -1.0D : modelSumNanos / (double) traced / 1_000_000.0D;
            ysmu.LOG.info(
                "[YSMU-PERF] local registration stages models={} traced={} registered={} skipped={} failed={}"
                    + " cacheHits={} serverReads={} totalMs={} modelSumMs={} modelAvgMs={} modelMaxMs={}"
                    + " cacheVerifyMs={} decryptMs={} readMs={} transcodeMs={} writeMs={} parseOpenMs={}"
                    + " deserializeMs={} footerMs={} bridgeMs={} sidecarMs={} sidecarWrites={} sidecarReuses={}"
                    + " sidecarHits={}",
                models,
                traced,
                registered,
                skipped,
                failed,
                cacheHits,
                serverReads,
                totalNanos / 1_000_000.0D,
                modelSumNanos / 1_000_000.0D,
                modelAverage,
                modelMaxNanos < 0L ? -1.0D : modelMaxNanos / 1_000_000.0D,
                millis(cacheVerifyNanos),
                millis(decryptNanos),
                millis(serverReadNanos),
                millis(transcodeNanos),
                millis(cacheWriteNanos),
                millis(parseOpenNanos),
                millis(deserializeNanos),
                millis(footerNanos),
                millis(bridgeNanos),
                millis(sidecarNanos),
                sidecarWrites,
                sidecarReuses,
                sidecarHits);
        }

        private static double millis(long nanos) {
            return nanos < 0L ? -1.0D : nanos / 1_000_000.0D;
        }
    }
}
