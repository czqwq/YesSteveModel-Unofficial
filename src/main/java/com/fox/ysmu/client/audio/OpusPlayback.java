package com.fox.ysmu.client.audio;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.format.AssetLoadException;
import com.fox.ysmu.model.resource.RawSoundFile;
import com.fox.ysmu.model.storage.GlobalCache;

/**
 * PlaybackAudioStream.java:123-162,358-435,469-480,511-618,696-737. The 1.7 SoundSystem owns the streaming thread,
 * the ready queue and rewinds. Each CodecOpus serializes read and cleanup for its own cursor. Only retention and
 * the runtime budget are shared. Source chunks are views of bytes already delivered by the 1.7 model channel.
 */
final class OpusPlayback implements AutoCloseable {

    private final AudioRuntimeCapacity capacity;
    private final AudioRetentionCache retention;
    private final TraceContext trace;
    private final String remoteContainer;
    private Object traceIdentity;
    private boolean active;
    private List<RawSoundFile.Chunk> chunks;
    private int nextChunk;
    private int encodedThrough = RawSoundFile.HEAD_SIZE;
    private int encodedReservation;
    private OpusPcmStream decoder;
    private long remainingFrames;
    private AudioCacheKey key;
    private AudioRetentionCache.Receipt receipt;
    private List<byte[]> candidate;
    private int decodedReservation;
    private PcmAudio cached;
    private int cachedOffset;

    OpusPlayback(ModelAudio.OpusInput input, AudioRuntimeCapacity capacity, AudioRetentionCache retention)
        throws IOException {
        this.capacity = capacity;
        this.retention = retention;
        trace = input.trace();
        var asset = input.asset();
        remoteContainer = asset == null ? null : asset.remoteContainer();
        if (asset == null) {
            // Path/local sound and the public byte[] helper have no qualified model identity.
            decoder = new OpusPcmStream(input.bytes());
            remainingFrames = decoder.frames();
            return;
        }
        traceIdentity = asset.traceIdentity();
        try {
            retention.requireOpen();
            if (!capacity.acquireActive()) throw new IOException("Model audio playback capacity is exhausted");
            active = true;
            if (!capacity.acquirePreparing()) throw new IOException("Model audio preparation capacity is exhausted");
            try {
                initialize(asset);
            } finally {
                capacity.releasePreparing();
            }
        } catch (IOException | RuntimeException | Error failure) {
            AudioResourceTrace.Failure.PREPARE.report(trace, traceIdentity, failure);
            close();
            throw failure;
        }
    }

    private void initialize(ModelSoundAsset asset) throws IOException {
        key = asset.completeKey();
        if (key != null) {
            traceIdentity = key;
            var lookup = retention.begin(key, trace);
            if (lookup.audio() != null) {
                int size = lookup.audio()
                    .size();
                if (!capacity.reserveDecoded(size)) throw new IOException("Active cached audio capacity is exhausted");
                decodedReservation = size;
                cached = lookup.audio();
                AudioResourceTrace.PCM_COMPLETE_HIT.report(trace, traceIdentity);
                return;
            }
            receipt = lookup.receipt();
            candidate = new ArrayList<>();
        }
        chunks = asset.chunks();
        decoder = new OpusPcmStream(asset.bytes(), asset.inspect(), chunks.isEmpty() ? null : this::requireThrough);
        remainingFrames = decoder.frames();
        AudioResourceTrace.DECODER_CREATED.count(trace, traceIdentity);
    }

    /** Header bytes are in the media descriptor. Charge only the current MXC chunk while reading its pages. */
    private void requireThrough(int pageEnd) throws IOException {
        while (encodedThrough < pageEnd) {
            releaseEncoded();
            if (nextChunk >= chunks.size()) throw AssetLoadException.content("Incomplete Opus chunk table");
            int size = chunks.get(nextChunk++)
                .size();
            if (!capacity.reserveEncoded(size)) throw new IOException("Active encoded audio capacity is exhausted");
            encodedReservation = size;
            encodedThrough += size;
            // VerifiedChunkAccess.java:235-248. Only newly accepted encoded chunks count as deliveries.
            if (remoteContainer != null) GlobalCache.recordUsage(remoteContainer);
            AudioResourceTrace.LOCAL_CHUNK.count(trace, traceIdentity);
        }
    }

    int read(byte[] output) throws IOException {
        try {
            return readPcm(output);
        } catch (IOException | RuntimeException | Error failure) {
            if (active) AudioResourceTrace.Failure.PREPARE.report(trace, traceIdentity, failure);
            throw failure;
        }
    }

    private int readPcm(byte[] output) throws IOException {
        if (cached != null) {
            int length = Math.min(output.length, cached.size() - cachedOffset);
            if (length == 0) return -1;
            cached.read(cachedOffset, output, length);
            cachedOffset += length;
            return length;
        }
        int count = decoder.read(output, 0, output.length);
        if (count > 0) {
            // Paulscode accepts the first non-empty buffer synchronously, with no separate prepared callback.
            if (active && remainingFrames == decoder.frames()) {
                // A legacy unchunked stream is delivered as one input to the decoder.
                if (chunks.isEmpty() && remoteContainer != null) GlobalCache.recordUsage(remoteContainer);
                AudioResourceTrace.PCM_PREPARED.report(trace, traceIdentity);
            }
            remainingFrames -= count / Short.BYTES;
            if (candidate != null) {
                if (capacity.reserveDecoded(count)) {
                    decodedReservation += count;
                    candidate.add(Arrays.copyOf(output, count));
                } else {
                    // PlaybackAudioStream.java:550-555. Cache pressure must not interrupt a cold playback.
                    releaseDecoded();
                }
            }
        }
        if (remainingFrames == 0) {
            if (active && count > 0) AudioResourceTrace.DECODE_COMPLETE.count(trace, traceIdentity);
            // OpusPcmStream verifies even the fully trimmed final packets before returning the final frames.
            releaseEncoded();
            if (candidate != null) {
                try {
                    if (decodedReservation != Math.multiplyExact(key.frames(), Short.BYTES))
                        throw AssetLoadException.content("Decoded PCM does not match model audio frame count");
                    retention.publish(key, new PcmAudio(candidate), receipt, trace);
                } finally {
                    releaseDecoded();
                }
            }
        }
        return count;
    }

    private void releaseEncoded() {
        if (encodedReservation != 0) {
            capacity.releaseEncoded(encodedReservation);
            encodedReservation = 0;
        }
    }

    private void releaseDecoded() {
        candidate = null;
        cached = null;
        if (decodedReservation != 0) {
            capacity.releaseDecoded(decodedReservation);
            decodedReservation = 0;
        }
    }

    @Override
    public void close() {
        if (active) AudioResourceTrace.STREAM_RETIRED.report(trace, traceIdentity);
        if (decoder != null) {
            decoder.close();
            decoder = null;
            if (active) AudioResourceTrace.DECODER_RELEASED.count(trace, traceIdentity);
        }
        chunks = null;
        releaseEncoded();
        releaseDecoded();
        if (active) {
            active = false;
            capacity.releaseActive();
            AudioResourceTrace.STREAM_RELEASED.report(trace, traceIdentity);
        }
    }
}
