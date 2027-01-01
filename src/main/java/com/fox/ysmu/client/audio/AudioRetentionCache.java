package com.fox.ysmu.client.audio;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.TraceContext;

/**
 * AudioRetentionCache.java:12-181. Complete immutable model PCM only. Checkpoints require the native Opus
 * decoder, so playback of a multi-chunk file goes through the normal packet decoder on each pass.
 */
final class AudioRetentionCache implements AutoCloseable {

    static final long DEFAULT_BUDGET = 64L * 1024 * 1024;
    static final long DEFAULT_TTL_NANOS = 30_000_000_000L;

    private final long budget;
    private final long ttlNanos;
    private final LongSupplier clock;
    private final Map<AudioCacheKey, Entry> entries = new HashMap<>();
    private final Map<AudioCacheKey, Receipt> latestReceipts = new HashMap<>();
    private long retainedBytes;
    private long sequence;
    private boolean closed;

    AudioRetentionCache() {
        this(DEFAULT_BUDGET, DEFAULT_TTL_NANOS, System::nanoTime);
    }

    AudioRetentionCache(long budget, long ttlNanos, LongSupplier clock) {
        if (budget < 0 || ttlNanos < 0) {
            throw new IllegalArgumentException("Audio retention limits must not be negative");
        }
        this.budget = budget;
        this.ttlNanos = ttlNanos;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    synchronized Lookup begin(AudioCacheKey key) {
        return begin(key, ResourceTrace.client());
    }

    synchronized Lookup begin(AudioCacheKey key, TraceContext trace) {
        requireOpen();
        Objects.requireNonNull(key, "key");
        long now = clock.getAsLong();
        expire(now);
        var receipt = new Receipt(now, ++sequence);
        latestReceipts.put(key, receipt);
        var entry = entries.get(key);
        if (entry == null) {
            AudioResourceTrace.PCM_MISS.report(trace, key);
            return new Lookup(null, receipt);
        }
        entry.receipt = receipt;
        return new Lookup(entry.audio, receipt);
    }

    synchronized boolean publish(AudioCacheKey key, PcmAudio audio, Receipt candidateReceipt) {
        return publish(key, audio, candidateReceipt, ResourceTrace.client());
    }

    synchronized boolean publish(AudioCacheKey key, PcmAudio audio, Receipt candidateReceipt, TraceContext trace) {
        // ClientAudioRuntime.java:134-142 gates publication with runtime close. Paulscode may finish a read
        // while shutdownMinecraftApplet is retiring the cache, before the SoundSystem has shut down.
        if (closed) return false;
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(audio, "audio");
        Objects.requireNonNull(candidateReceipt, "candidateReceipt");
        long now = clock.getAsLong();
        expire(now);
        if (!candidateReceipt.equals(latestReceipts.get(key))) {
            AudioResourceTrace.PCM_NOT_RETAINED.report(trace, key);
            return false;
        }
        var existing = entries.get(key);
        if (existing != null) {
            if (existing.audio != audio) AudioResourceTrace.PCM_NOT_RETAINED.report(trace, key);
            return existing.audio == audio;
        }
        if (expired(candidateReceipt, now) || audio.size() > budget) {
            AudioResourceTrace.PCM_NOT_RETAINED.report(trace, key);
            return false;
        }
        entries.put(key, new Entry(audio, candidateReceipt, trace));
        retainedBytes = Math.addExact(retainedBytes, audio.size());
        evictToBudget();
        var retained = entries.get(key);
        var accepted = retained != null && retained.audio == audio;
        (accepted ? AudioResourceTrace.PCM_RETAINED : AudioResourceTrace.PCM_NOT_RETAINED).report(trace, key);
        return accepted;
    }

    synchronized void maintain() {
        if (!closed) {
            expire(clock.getAsLong());
        }
    }

    synchronized long retainedBytes() {
        return retainedBytes;
    }

    synchronized int entryCount() {
        return entries.size();
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        for (var entry : entries.entrySet())
            AudioResourceTrace.PCM_CACHE_CLOSED.count(entry.getValue().trace, entry.getKey());
        entries.clear();
        latestReceipts.clear();
        retainedBytes = 0;
    }

    private void expire(long now) {
        var iterator = entries.entrySet()
            .iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (!expired(entry.getValue().receipt, now)) {
                continue;
            }
            retainedBytes -= entry.getValue().audio.size();
            latestReceipts.remove(entry.getKey(), entry.getValue().receipt);
            iterator.remove();
            AudioResourceTrace.PCM_EXPIRED.count(entry.getValue().trace, entry.getKey());
        }
        latestReceipts.entrySet()
            .removeIf(entry -> !entries.containsKey(entry.getKey()) && expired(entry.getValue(), now));
    }

    private boolean expired(Receipt receipt, long now) {
        return now - receipt.acquiredAtNanos >= ttlNanos;
    }

    private void evictToBudget() {
        while (retainedBytes > budget) {
            Map.Entry<AudioCacheKey, Entry> oldest = null;
            for (var entry : entries.entrySet()) {
                if (oldest == null || entry.getValue().receipt.sequence < oldest.getValue().receipt.sequence) {
                    oldest = entry;
                }
            }
            if (oldest == null) {
                throw new IllegalStateException("Audio retention ledger is inconsistent");
            }
            entries.remove(oldest.getKey());
            latestReceipts.remove(oldest.getKey(), oldest.getValue().receipt);
            retainedBytes -= oldest.getValue().audio.size();
            AudioResourceTrace.PCM_EVICTED.count(oldest.getValue().trace, oldest.getKey());
        }
    }

    synchronized void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Audio runtime is closed");
        }
    }

    record Receipt(long acquiredAtNanos, long sequence) {}

    record Lookup(PcmAudio audio, Receipt receipt) {}

    private static final class Entry {

        private final PcmAudio audio;
        private final TraceContext trace;
        private Receipt receipt;

        private Entry(PcmAudio audio, Receipt receipt, TraceContext trace) {
            this.audio = audio;
            this.receipt = receipt;
            this.trace = trace;
        }
    }
}
