package com.fox.ysmu.client.audio;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.model.resource.RawSoundFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;

import paulscode.sound.SoundBuffer;

/** Called by opusCheck. Exercises real Paulscode codec entry points and the production MXC fixture. */
final class OpusRetentionCheck {

    private static int passed;

    static int verify(RawSoundFile file, byte[] pcm) throws Exception {
        passed = 0;
        var asset = new ModelSoundAsset("a", file, 1);
        var source = ModelAudio.source(asset);
        check(ModelAudio.openOpus(source.url()).bytes() == file.data, "registered Opus borrows model bytes");
        var key = asset.completeKey();
        check(!key.equals(new ModelSoundAsset("b", file, 1).completeKey()),
            "same media in a different model has its own cache entry");
        var otherId = new RawSoundFile(file.hash, file.data,
            List.of(new RawSoundFile.Chunk(file.chunks.get(0).id() + 1, file.data.length - RawSoundFile.HEAD_SIZE)));
        check(!key.equals(new ModelSoundAsset("a", otherId, 1).completeKey()),
            "media signature includes original MXC blob identifiers");
        var media = asset.prepare(Runnable::run).join().media();
        var body = Arrays.copyOfRange(file.data, RawSoundFile.HEAD_SIZE, file.data.length);
        var descriptor = ByteBuffer.allocate(28 + RawSoundFile.HEAD_SIZE + 40);
        descriptor.putInt(media.channels()).putLong(media.frames()).putInt(media.preSkip()).putInt(media.outputGain())
            .putInt(RawSoundFile.HEAD_SIZE).put(file.data, 0, RawSoundFile.HEAD_SIZE).putInt(1)
            .putInt(body.length).putInt(("blob-" + file.chunks.get(0).id()).hashCode())
            .put(Blake3.initHash().update(body).doFinalize(32));
        check(Arrays.equals(media.identity(), Blake3.initHash().update(descriptor.array()).doFinalize(32)),
            "streaming chunk digest matches the full SoundMedia descriptor");

        policy();
        lifecycle(source, body.length, pcm);
        capacity(source, pcm);
        streaming(file, pcm);
        System.out.println("OPUS_RETENTION_RESULT pass=" + passed + " fail=0");
        return passed;
    }

    private static void policy() {
        var clock = new AtomicLong();
        var cache = new AudioRetentionCache(8, 30, clock::get);
        var a = new AudioCacheKey("a", "1", 1, 2, 0, 0, 1);
        var b = new AudioCacheKey("a", "2", 1, 2, 0, 0, 1);
        var c = new AudioCacheKey("a", "3", 1, 2, 0, 0, 1);
        var first = new PcmAudio(List.of(new byte[] { 1, 2 }, new byte[] { 3, 4 }));
        var second = new PcmAudio(List.of(new byte[] { 5, 6, 7, 8 }));
        var output = new byte[3];
        first.read(1, output, output.length);
        check(Arrays.equals(output, new byte[] { 2, 3, 4 }), "PCM cursor crosses segment boundaries");
        var slow = cache.begin(a).receipt();
        var current = cache.begin(a).receipt();
        check(!cache.publish(a, first, slow), "earlier unfinished lookup cannot overwrite a newer request");
        check(cache.publish(a, first, current) && cache.retainedBytes() == 4, "current PCM receipt retained");
        check(!cache.publish(a, second, current), "existing ready PCM cannot be replaced by another candidate");
        check(cache.publish(b, second, cache.begin(b).receipt()), "second media fits exact budget");
        clock.set(5);
        check(cache.begin(a).audio() == first, "hit refreshes recency");
        check(cache.publish(c, second, cache.begin(c).receipt()), "new candidate can evict oldest access");
        check(cache.begin(b).audio() == null && cache.retainedBytes() == 8, "recently hit media survives eviction");
        clock.set(34);
        cache.maintain();
        check(cache.entryCount() == 2, "recent media stays live until the TTL boundary");
        clock.set(35);
        cache.maintain();
        check(cache.retainedBytes() == 0 && cache.entryCount() == 0, "inactive PCM expires on the exact boundary");
        var expired = cache.begin(a).receipt();
        clock.set(65);
        check(!cache.publish(a, first, expired), "expired preparation cannot earn a fresh retention period");
        check(!cache.publish(a, new PcmAudio(List.of(new byte[10])), cache.begin(a).receipt()),
            "individual oversize candidate skipped");
        var pending = cache.begin(c).receipt();
        cache.close();
        cache.close();
        check(!cache.publish(c, first, pending), "late audio worker cannot republish after client shutdown");
    }

    private static void lifecycle(ModelAudio.Source source, int bytes, byte[] pcm) throws Exception {
        var clock = new AtomicLong();
        var capacity = new AudioRuntimeCapacity();
        var cache = new AudioRetentionCache(pcm.length, 30, clock::get);
        try (var interrupted = new OpusPlayback(ModelAudio.openOpus(source.url()), capacity, cache)) {
            check(interrupted.read(new byte[2]) == 2 && capacity.snapshot().decodedBytes() == 2,
                "cold playback charges only the candidate read so far");
            check(capacity.snapshot().encodedBytes() == bytes && capacity.snapshot().preparing() == 0,
                "only the borrowed MXC chunk counts against encoded capacity");
        }
        check(idle(capacity) && cache.entryCount() == 0, "partial cancellation discards PCM and reservations");

        var first = new CodecOpus(capacity, cache);
        check(first.initialize(source.url()) && Arrays.equals(pcm, drain(first)), "first model decode matches fixture");
        check(cache.retainedBytes() == pcm.length && capacity.snapshot().decodedBytes() == 0
            && capacity.snapshot().encodedBytes() == 0, "EOF transfers a complete immutable PCM candidate");
        first.cleanup();
        check(idle(capacity), "natural cleanup releases the active slot");
        var left = new CodecOpus(capacity, cache);
        var right = new CodecOpus(capacity, cache);
        check(left.initialize(source.url()) && right.initialize(source.url())
            && capacity.snapshot().decodedBytes() == pcm.length * 2L && capacity.snapshot().encodedBytes() == 0,
            "two cache hits have independent cursors and active reservations");
        var mutable = left.read();
        Arrays.fill(mutable.audioData, (byte) 0);
        clock.set(30);
        cache.maintain();
        check(cache.entryCount() == 0 && Arrays.equals(pcm, drain(right)),
            "host buffer mutation and TTL expiry do not affect a borrowed cursor");
        right.cleanup();
        left.cleanup();
        left.cleanup();
        check(idle(capacity), "repeated cleanup releases cached bytes once");
        check(first.initialize(source.url()), "post-expiry cold start");
        cache.close();
        check(Arrays.equals(pcm, drain(first)) && cache.entryCount() == 0,
            "closing retention during playback prevents publication without truncation");
        first.cleanup();
        check(idle(capacity), "shutdown race releases all reservations");
    }

    private static void capacity(ModelAudio.Source source, byte[] pcm) throws Exception {
        try (var cache = new AudioRetentionCache()) {
            for (var budget : List.of(new AudioRuntimeCapacity(0, 1, 99999, 999999),
                new AudioRuntimeCapacity(1, 0, 99999, 999999), new AudioRuntimeCapacity(1, 1, 1, 999999))) {
                var codec = new CodecOpus(budget, cache);
                check(!codec.initialize(source.url()) && codec.endOfStream() && idle(budget),
                    "initial admission failure leaves no active, preparation or chunk reservation");
            }
            var budget = new AudioRuntimeCapacity(1, 1, 99999, 2);
            var low = new CodecOpus(budget, cache);
            check(low.initialize(source.url()) && Arrays.equals(pcm, drain(low)) && cache.entryCount() == 0,
                "candidate pressure still allows ordinary playback");
            low.cleanup();
            check(idle(budget), "low-budget cold playback has no leaked bytes");
            var warm = new CodecOpus(new AudioRuntimeCapacity(), cache);
            check(warm.initialize(source.url()) && Arrays.equals(pcm, drain(warm)), "second cold playback can retain");
            warm.cleanup();
            check(!low.initialize(source.url()) && idle(budget), "active cached PCM observes the shared decoded limit");
        }
    }

    private static void streaming(RawSoundFile file, byte[] pcm) throws Exception {
        int split = pageEnd(file.data, pageEnd(file.data, RawSoundFile.HEAD_SIZE));
        int first = split - RawSoundFile.HEAD_SIZE;
        int second = file.data.length - split;
        var chunked = new RawSoundFile(file.hash, file.data,
            List.of(new RawSoundFile.Chunk(5, first), new RawSoundFile.Chunk(9, second)));
        var multi = new ModelSoundAsset("a", chunked, 0);
        var legacy = new ModelSoundAsset("a", new RawDataFile("", file.data), 0);
        var budget = new AudioRuntimeCapacity(1, 1, Math.max(first, second), 0);
        try (var cache = new AudioRetentionCache()) {
            for (var asset : List.of(multi, legacy)) {
                var codec = new CodecOpus(budget, cache);
                var source = ModelAudio.source(asset);
                check(asset.completeKey() == null && codec.initialize(source.url()) && Arrays.equals(pcm, drain(codec)),
                    "multi-chunk and legacy sources keep their packet decoder");
                codec.cleanup();
                check(idle(budget) && cache.entryCount() == 0, "no invented complete cache entry for streamed audio");
            }
        }
    }

    private static int pageEnd(byte[] input, int offset) {
        int count = input[offset + 26] & 255;
        int end = offset + 27 + count;
        for (int i = 0; i < count; ++i) end += input[offset + 27 + i] & 255;
        return end;
    }

    private static byte[] drain(CodecOpus codec) {
        var output = new ByteArrayOutputStream();
        SoundBuffer buffer;
        while ((buffer = codec.read()) != null) output.write(buffer.audioData, 0, buffer.audioData.length);
        return output.toByteArray();
    }

    private static boolean idle(AudioRuntimeCapacity capacity) {
        return capacity.snapshot().equals(new AudioRuntimeCapacity.Snapshot(0, 0, 0, 0));
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }
}
