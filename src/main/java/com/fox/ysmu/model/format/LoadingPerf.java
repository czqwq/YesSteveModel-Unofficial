package com.fox.ysmu.model.format;

import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

/**
 * 启动/进服加载链路的分段计数（评审 00）。
 *
 * <p>
 * 只记整数计数与耗时，不记路径、模型名或载荷内容；所有方法都是无锁的 {@link LongAdder} 加法，热路径上可以忽略。
 * 计数按进程累计，{@link #snapshotAndReset()} 由测试与每轮 reload 的收尾日志取走，避免逐模型刷屏。
 * </p>
 */
public final class LoadingPerf {

    private static final LongAdder SOURCE_FULL_READS = new LongAdder();
    private static final LongAdder SOURCE_FULL_READ_BYTES = new LongAdder();
    private static final LongAdder SOURCE_HEADER_READS = new LongAdder();
    private static final LongAdder INDEX_HITS = new LongAdder();
    private static final LongAdder INDEX_MISSES = new LongAdder();
    private static final LongAdder INDEX_SOURCE_READ_BYTES = new LongAdder();

    private LoadingPerf() {}

    /** 一次完整的源文件读取（指纹或解析路径）。 */
    public static void sourceFullRead(long bytes) {
        SOURCE_FULL_READS.increment();
        SOURCE_FULL_READ_BYTES.add(bytes);
    }

    /** 只为识别容器格式而读取的短文件头。 */
    public static void sourceHeaderRead() {
        SOURCE_HEADER_READS.increment();
    }

    /** 源指纹读取的字节数；与 {@link #sourceFullRead(long)} 分开，便于区分索引热路径和解析冷路径。 */
    public static void indexSourceRead(long bytes) {
        INDEX_SOURCE_READ_BYTES.add(bytes);
    }

    public static void indexHit() {
        INDEX_HITS.increment();
    }

    public static void indexMiss() {
        INDEX_MISSES.increment();
    }

    public static Snapshot snapshotAndReset() {
        return new Snapshot(
            SOURCE_FULL_READS.sumThenReset(),
            SOURCE_FULL_READ_BYTES.sumThenReset(),
            SOURCE_HEADER_READS.sumThenReset(),
            INDEX_HITS.sumThenReset(),
            INDEX_MISSES.sumThenReset(),
            INDEX_SOURCE_READ_BYTES.sumThenReset());
    }

    public static Snapshot snapshot() {
        return new Snapshot(
            SOURCE_FULL_READS.sum(),
            SOURCE_FULL_READ_BYTES.sum(),
            SOURCE_HEADER_READS.sum(),
            INDEX_HITS.sum(),
            INDEX_MISSES.sum(),
            INDEX_SOURCE_READ_BYTES.sum());
    }

    public static final class Snapshot {

        public final long sourceFullReads;
        public final long sourceFullReadBytes;
        public final long sourceHeaderReads;
        public final long indexHits;
        public final long indexMisses;
        public final long indexSourceReadBytes;

        private Snapshot(long sourceFullReads, long sourceFullReadBytes, long sourceHeaderReads, long indexHits,
            long indexMisses, long indexSourceReadBytes) {
            this.sourceFullReads = sourceFullReads;
            this.sourceFullReadBytes = sourceFullReadBytes;
            this.sourceHeaderReads = sourceHeaderReads;
            this.indexHits = indexHits;
            this.indexMisses = indexMisses;
            this.indexSourceReadBytes = indexSourceReadBytes;
        }

        @Override
        public String toString() {
            return String.format(
                Locale.ROOT,
                "fullReads=%d fullReadBytes=%d headerReads=%d indexHits=%d indexMisses=%d indexReadBytes=%d",
                sourceFullReads,
                sourceFullReadBytes,
                sourceHeaderReads,
                indexHits,
                indexMisses,
                indexSourceReadBytes);
        }
    }
}
