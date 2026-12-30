package com.fox.ysmu.model;

import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicLong;

import com.fox.ysmu.model.ReloadProgress.Mode;
import com.fox.ysmu.ysmu;

/**
 * ReloadableModelCatalog.java:172-199 assigns a sequence at admission. This port has several command
 * routes and a separate index restore switch. Keep both visible without retaining the sender or the catalog.
 */
final class ReloadDiagnostics {

    private static final AtomicLong SEQUENCE = new AtomicLong();
    private final long id = SEQUENCE.incrementAndGet();
    private final long started = System.nanoTime();
    private final Sample before;

    ReloadDiagnostics(Mode mode, boolean restore, String source) {
        before = Sample.capture();
        ysmu.LOG.info(
            "[YSMU-RELOAD] start id={} mode={} restore={} source={} heapUsedBytes={} committedBytes={}",
            id,
            mode,
            restore,
            source,
            before.used,
            before.committed);
    }

    void finish(String result, long callbackStarted) {
        long now = System.nanoTime();
        Sample after = Sample.capture();
        ysmu.LOG.info(
            "[YSMU-RELOAD] end id={} result={} elapsedMs={} callbackMs={} heapUsedBytes={} committedBytes={}"
                + " jvmAllocatedBytes={} gcCount={} gcMs={}",
            id,
            result,
            (now - started) / 1_000_000L,
            callbackStarted == 0 ? 0 : (now - callbackStarted) / 1_000_000L,
            after.used,
            after.committed,
            delta(before.allocated, after.allocated),
            delta(before.collections, after.collections),
            delta(before.gcMillis, after.gcMillis));
    }

    private static long delta(long start, long end) {
        return start < 0 || end < start ? -1 : end - start;
    }

    // JVM-wide counters include unrelated server activity. Never enable tracking or trigger a GC.
    private record Sample(long used, long committed, long allocated, long collections, long gcMillis) {

        static Sample capture() {
            Runtime runtime = Runtime.getRuntime();
            long committed = runtime.totalMemory();
            long used = committed - runtime.freeMemory();
            long count = 0;
            long time = 0;
            try {
                for (var collector : ManagementFactory.getGarbageCollectorMXBeans()) {
                    long n = collector.getCollectionCount();
                    long ms = collector.getCollectionTime();
                    if (n < 0 || ms < 0) return new Sample(used, committed, allocatedBytes(), -1, -1);
                    count += n;
                    time += ms;
                }
            } catch (RuntimeException | LinkageError unavailable) {
                count = time = -1;
            }
            return new Sample(used, committed, allocatedBytes(), count, time);
        }

        // Optional HotSpot extension. Older Java 8 launchers do not provide this method.
        private static long allocatedBytes() {
            try {
                var bean = ManagementFactory.getThreadMXBean();
                return (long) Class.forName("com.sun.management.ThreadMXBean")
                    .getMethod("getTotalThreadAllocatedBytes")
                    .invoke(bean);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return -1;
            }
        }
    }
}
