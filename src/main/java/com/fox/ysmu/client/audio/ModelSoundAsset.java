package com.fox.ysmu.client.audio;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.api.client.audio.AudioBackend;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.format.AssetLoadException;
import com.fox.ysmu.model.resource.RawSoundFile;
import com.fox.ysmu.model.resource.SoundMediaGeneration;
import com.fox.ysmu.model.resource.SupportedAudioProbe;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.model.storage.ModelHashing;

/**
 * SoundMedia.java:43-104,253-264. MXC keeps its verified page boundaries and chunk identifiers. For unchunked
 * legacy sounds the port builds a private in-memory representation on first external playback. The same sound
 * can be playing more than once, so each request borrows immutable bytes through an independent cursor.
 */
final class ModelSoundAsset {

    record Prepared(AudioBackend.Media media, List<ByteBuffer> buffers, String remoteContainer) {

        AudioChunkCursor open() {
            return open(ResourceTrace.client());
        }

        AudioChunkCursor open(TraceContext trace) {
            return new AudioChunkCursor(buffers, trace, media.identity(), remoteContainer);
        }
    }

    private final String representation;
    private final String remoteContainer;
    private final RawDataFile source;
    private final int serial;
    private volatile SupportedAudioProbe.Inspection inspection;
    private volatile Prepared manifest;
    private CompletableFuture<Prepared> preparing;
    private int consumers;

    ModelSoundAsset(RawDataFile source, int serial) {
        this("", source, serial);
    }

    ModelSoundAsset(String representation, RawDataFile source, int serial) {
        this(representation, source, serial, null);
    }

    ModelSoundAsset(String representation, RawDataFile source, int serial, String remoteContainer) {
        this.representation = representation;
        this.remoteContainer = remoteContainer;
        this.source = source;
        this.serial = serial;
    }

    String remoteContainer() {
        return remoteContainer;
    }

    String traceIdentity() {
        return source.hash == null || source.hash.isEmpty() ? String.valueOf(representation) : source.hash;
    }

    byte[] bytes() {
        return source.data;
    }

    SupportedAudioProbe.Inspection inspect() {
        var result = inspection;
        if (result == null) {
            result = SupportedAudioProbe.inspect(ByteBuffer.wrap(bytes()));
            inspection = result;
        }
        return result;
    }

    List<RawSoundFile.Chunk> chunks() {
        return source instanceof RawSoundFile file ? file.chunks : List.of();
    }

    AudioCacheKey completeKey() throws IOException {
        // PlaybackAudioStream.java:419-421,560-579,606-617. A multi-chunk source can publish only a prefix and
        // a native decoder checkpoint. Concentus does not expose a compatible checkpoint.
        if (chunks().size() != 1) return null;
        return AudioCacheKey.from(representation, assemble().media());
    }

    // VerifiedChunkAccess.java:31-35,146-164,251-266. A 1.7 legacy conversion supplies a shared encoded
    // stream instead of one disk read. Keep it only for current consumers and cancel queued work on last release.
    synchronized CompletableFuture<Prepared> acquire(Executor workers) {
        consumers++;
        try {
            return prepare(workers);
        } catch (RuntimeException | Error failure) {
            consumers--;
            throw failure;
        }
    }

    void release() {
        CompletableFuture<Prepared> abandoned;
        synchronized (this) {
            if (consumers <= 0) throw new IllegalStateException("Audio preparation already released");
            if (--consumers != 0) return;
            abandoned = preparing;
            preparing = null;
        }
        // Cancellation callbacks are not run while holding the asset monitor. Already transferred chunks survive.
        if (abandoned != null) abandoned.cancel(false);
    }

    synchronized CompletableFuture<Prepared> prepare(Executor workers) {
        if (manifest != null) return CompletableFuture.completedFuture(manifest);
        if (preparing != null) return preparing;
        var pending = CompletableFuture.supplyAsync(() -> {
            try {
                return assemble();
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }, workers);
        preparing = pending;
        // TargetSoundResources.java:76-130 and ClientAudioRuntime.java:517-528. The 1.7 channel already owns
        // the original model bytes. Share concurrent conversions, but never pin a second legacy stream or failure
        // to that connection. A delivered cursor retains its chunks until closed independently of this field.
        pending.whenComplete((value, error) -> {
            synchronized (this) {
                if (preparing == pending && (error != null || consumers == 0)) preparing = null;
            }
        });
        return pending;
    }

    private Prepared assemble() throws IOException {
        if (source instanceof RawSoundFile file) {
            var known = manifest;
            if (known != null) return known;
            var inspection = inspect();
            var info = inspection.media();
            if (!inspection.playable() || info.encoding() != SupportedAudioProbe.Encoding.OGG_OPUS
                || info.frames() <= 0) throw AssetLoadException.content("Invalid model Opus stream");
            int offset = RawSoundFile.HEAD_SIZE;
            var parts = new ByteBuffer[file.chunks.size()];
            for (int i = 0; i < parts.length; i++) {
                int size = file.chunks.get(i)
                    .size();
                // describe hashes the original array range before exposing a read-only view.
                parts[i] = ByteBuffer.wrap(file.data, offset, size);
                offset += size;
            }
            // All payload buffers are zero-copy views of the original MXC representation.
            var result = describe(
                info.channels(),
                info.frames(),
                info.preSkip(),
                info.outputGain(),
                ByteBuffer.wrap(file.data, 0, RawSoundFile.HEAD_SIZE),
                parts,
                file.chunks);
            manifest = result;
            return result;
        }
        var encoded = SoundMediaGeneration.normalizeLegacy(source.data, serial);
        return describe(
            encoded.channels(),
            encoded.frames(),
            encoded.preSkip(),
            encoded.outputGain(),
            encoded.firstPage(),
            encoded.chunks(),
            null);
    }

    private Prepared describe(int channels, long frames, int preSkip, int gain, ByteBuffer header, ByteBuffer[] parts,
        List<RawSoundFile.Chunk> manifest) {
        var buffers = new ArrayList<ByteBuffer>(parts.length);
        var sizes = new ArrayList<Integer>(parts.length);
        var identity = ByteBuffer.allocate(Math.addExact(28 + header.remaining(), Math.multiplyExact(parts.length, 40)))
            .order(ByteOrder.BIG_ENDIAN);
        identity.putInt(channels)
            .putLong(frames)
            .putInt(preSkip)
            .putInt(gain)
            .putInt(header.remaining())
            .put(header.duplicate())
            .putInt(parts.length);
        byte[] scratch = null;
        for (int i = 0; i < parts.length; i++) {
            var data = parts[i].slice();
            var id = manifest == null ? i + 1
                : manifest.get(i)
                    .id();
            var size = data.remaining();
            buffers.add(data.asReadOnlyBuffer());
            sizes.add(size);
            identity.putInt(size)
                .putInt(("blob-" + Integer.toUnsignedLong(id)).hashCode());
            // SoundMedia.java:253-264 and BufferHash.java:12-25. Legacy buffers may hide their backing array.
            if (data.hasArray()) {
                identity.put(ModelHashing.blake3(data.array(), data.arrayOffset(), size));
            } else {
                if (scratch == null) scratch = new byte[8192];
                var digest = Blake3.initHash();
                while (data.hasRemaining()) {
                    int length = Math.min(data.remaining(), scratch.length);
                    data.get(scratch, 0, length);
                    digest.update(scratch, 0, length);
                }
                identity.put(digest.doFinalize(32));
            }
        }
        var hash = ModelHashing.blake3(identity.array());
        var media = new AudioBackend.Media(hash, channels, frames, preSkip, gain, header, sizes);
        return new Prepared(media, List.copyOf(buffers), remoteContainer);
    }
}
