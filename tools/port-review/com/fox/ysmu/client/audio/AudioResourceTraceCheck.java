package com.fox.ysmu.client.audio;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import com.fox.ysmu.diagnostics.TraceContext;

/** Exercise the real 1.7 PCM cache without Paulscode, an audio device or model files. */
public final class AudioResourceTraceCheck {
    private AudioResourceTraceCheck() {}

    public static void verify(TraceContext trace) {
        var cursor = new AudioChunkCursor(List.of(ByteBuffer.allocate(4)), trace, new byte[] { 1, 2 });
        try (var chunk = cursor.request(0).join()) {
            cursor.close();
            if (chunk.data().remaining() != 4) throw new AssertionError("Transferred chunk was lost");
        }
        var clock = new AtomicLong();
        var first = new AudioCacheKey("model", "a", 1, 2, 0, 0, 1);
        var second = new AudioCacheKey("model", "b", 1, 2, 0, 0, 1);
        var audio = new PcmAudio(List.of(new byte[] { 1, 2, 3, 4 }));
        try (var cache = new AudioRetentionCache(4, 10, clock::get)) {
            var stale = cache.begin(first, trace);
            var current = cache.begin(first, trace);
            if (cache.publish(first, audio, stale.receipt(), trace))
                throw new AssertionError("A stale receipt was published");
            if (!cache.publish(first, audio, current.receipt(), trace) || cache.begin(first, trace).audio() != audio)
                throw new AssertionError("PCM was not retained");
            if (!cache.publish(second, audio, cache.begin(second, trace).receipt(), trace) || cache.entryCount() != 1)
                throw new AssertionError("Budget eviction failed");
            clock.set(10);
            cache.maintain();
            if (cache.entryCount() != 0 || !cache.publish(first, audio, cache.begin(first, trace).receipt(), trace))
                throw new AssertionError("TTL eviction failed");
        }
    }
}
