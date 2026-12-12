package com.fox.ysmu.perf;

import com.fox.ysmu.model.ServerModelManager;

/**
 * 启动扫描对照：同一个目录、同一个 JVM，先冷跑一次 {@code reloadPacks()}，再热跑一次。
 * 只用于离线基线/候选比较；输出固定为单行，便于脚本解析。
 */
public final class ScanBenchmark {

    private ScanBenchmark() {}

    public static void main(String[] args) throws Exception {
        long coldStart = System.nanoTime();
        ServerModelManager.reloadPacks();
        long coldMs = (System.nanoTime() - coldStart) / 1_000_000L;
        int models = ServerModelManager.CACHE_NAME_INFO.size();
        int modern = ServerModelManager.OPEN_YSM_SYNC_INFO.size();

        long hotStart = System.nanoTime();
        ServerModelManager.reloadPacks();
        long hotMs = (System.nanoTime() - hotStart) / 1_000_000L;

        System.out.println(
            "SCAN_BENCH coldMs=" + coldMs
                + " hotMs=" + hotMs
                + " models=" + models
                + " modern=" + modern
                + " reportedLoadMs=" + ServerModelManager.LAST_LOAD_TIME_MS);
    }
}
