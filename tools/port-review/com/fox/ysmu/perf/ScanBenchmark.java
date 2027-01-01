package com.fox.ysmu.perf;

import com.fox.ysmu.model.ServerModelManager;

/**
 * 启动扫描对照：同一个目录、同一个 JVM，先冷跑一次 {@code reloadPacks()}，再热跑一次。
 * 只用于离线基线/候选比较；保留原有单行 {@code SCAN_BENCH} 便于旧脚本解析，并追加
 * {@code SCAN_PHASES}/{@code SCAN_PHASE_TABLE} 阶段归因。
 * <p>
 * 详细模式（每个阶段一行）由 {@code -Dysmu.scanPhases.detail=true} 或环境变量
 * {@code YSMU_SCAN_PHASES_DETAIL=1} 打开；默认只输出摘要与固定阶段表。
 */
public final class ScanBenchmark {

    private static final String DETAIL_PROPERTY = "ysmu.scanPhases.detail";
    private static final String DETAIL_ENV = "YSMU_SCAN_PHASES_DETAIL";

    private ScanBenchmark() {}

    public static void main(String[] args) throws Exception {
        boolean detailed = Boolean.getBoolean(DETAIL_PROPERTY) || "1".equals(System.getenv(DETAIL_ENV));

        // A real mod is constructed and logged before ServerModelManager.reloadPacks(). Loading ysmu here keeps
        // the benchmark's cold number from charging Log4j2's first classpath scan to openYsmIndex.
        long preinitStart = System.nanoTime();
        Class.forName("com.fox.ysmu.ysmu", true, ScanBenchmark.class.getClassLoader());
        long classInitMs = (System.nanoTime() - preinitStart) / 1_000_000L;

        long coldStart = System.nanoTime();
        ServerModelManager.reloadPacks();
        long coldMs = (System.nanoTime() - coldStart) / 1_000_000L;
        int models = ServerModelManager.CACHE_NAME_INFO.size();
        int modern = ServerModelManager.OPEN_YSM_SYNC_INFO.size();
        String coldReport = ServerModelManager.scanPhaseReport(detailed);

        long hotStart = System.nanoTime();
        ServerModelManager.reloadPacks();
        long hotMs = (System.nanoTime() - hotStart) / 1_000_000L;
        String hotReport = ServerModelManager.scanPhaseReport(detailed);

        ScanPhaseProfile cold = ScanPhaseProfile.parse(coldReport);
        ScanPhaseProfile hot = ScanPhaseProfile.parse(hotReport);
        ScanPhaseProfile.print("cold", coldReport, detailed);
        ScanPhaseProfile.print("hot", hotReport, detailed);
        ScanPhaseProfile.printTable(cold, hot, detailed);

        System.out.println("SCAN_PREINIT classInitMs=" + classInitMs);
        System.out.println(
            "SCAN_BENCH coldMs=" + coldMs
                + " hotMs=" + hotMs
                + " models=" + models
                + " modern=" + modern
                + " reportedLoadMs=" + ServerModelManager.LAST_LOAD_TIME_MS);
    }
}
