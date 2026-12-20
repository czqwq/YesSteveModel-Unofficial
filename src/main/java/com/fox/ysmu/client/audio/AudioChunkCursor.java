package com.fox.ysmu.client.audio;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.fox.ysmu.api.client.audio.AudioBackend.Chunk;
import com.fox.ysmu.api.client.audio.AudioBackend.ChunkAccess;
import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.util.Md5Utils;

/**
 * VerifiedChunkAccess.java:115-151 and ClientAudioRuntime.java:573-681. The 1.7 channel already delivers the
 * entire verified sound in memory, so a sequential interest is admitted synchronously. Two simultaneous chunk
 * borrows are allowed. Closing the cursor leaves every already transferred token valid.
 */
final class AudioChunkCursor implements ChunkAccess {

    private final TraceContext trace;
    private final byte[] mediaIdentity;
    private final String remoteContainer;
    private List<ByteBuffer> buffers;
    private int next;
    private int held;

    AudioChunkCursor(List<ByteBuffer> buffers) {
        this(buffers, null, null);
    }

    AudioChunkCursor(List<ByteBuffer> buffers, TraceContext trace, byte[] mediaIdentity) {
        this(buffers, trace, mediaIdentity, null);
    }

    AudioChunkCursor(List<ByteBuffer> buffers, TraceContext trace, byte[] mediaIdentity, String remoteContainer) {
        this.buffers = buffers;
        this.trace = trace;
        this.mediaIdentity = mediaIdentity;
        this.remoteContainer = remoteContainer;
    }

    @Override
    public synchronized int chunkCount() {
        requireOpen();
        return buffers.size();
    }

    @Override
    public synchronized CompletableFuture<Chunk> request(int index) {
        requireOpen();
        if (index != next || index >= buffers.size())
            throw new IllegalArgumentException("Expected sound chunk " + next + ", got " + index);
        if (held == 2) throw new IllegalStateException("Sound chunk window is full");
        var chunk = new Token(
            index,
            buffers.get(index)
                .asReadOnlyBuffer());
        held++;
        next++;
        if (trace != null && trace.enabled(TraceCategory.RESOURCE))
            AudioResourceTrace.LOCAL_CHUNK.count(trace, () -> Md5Utils.toHexString(mediaIdentity));
        // VerifiedChunkAccess.java:235-248. Preparation, cancellation and rejected borrows never count.
        if (remoteContainer != null) GlobalCache.recordUsage(remoteContainer);
        return CompletableFuture.completedFuture(chunk);
    }

    @Override
    public synchronized ChunkAccess restart() {
        requireOpen();
        if (held != 0 || next != buffers.size())
            throw new IllegalStateException("Sound chunk access can restart only after complete consumption");
        next = 0;
        return this;
    }

    @Override
    public synchronized void close() {
        buffers = null;
    }

    private void requireOpen() {
        if (buffers == null) throw new IllegalStateException("Sound chunk access is closed");
    }

    private final class Token implements Chunk {

        private final int index;
        private ByteBuffer bytes;

        private Token(int index, ByteBuffer bytes) {
            this.index = index;
            this.bytes = bytes;
        }

        @Override
        public int index() {
            return index;
        }

        @Override
        public synchronized ByteBuffer data() {
            if (bytes == null) throw new IllegalStateException("Sound chunk is closed");
            return bytes.asReadOnlyBuffer();
        }

        @Override
        public synchronized void close() {
            if (bytes == null) return;
            bytes = null;
            synchronized (AudioChunkCursor.this) {
                held--;
            }
        }
    }
}
