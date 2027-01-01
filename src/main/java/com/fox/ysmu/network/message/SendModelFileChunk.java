package com.fox.ysmu.network.message;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.network.message.SendModelFile.Staging;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

public class SendModelFileChunk implements IMessage {

    public static final int MAX_CHUNK_BYTES = 512 * 1024;
    // ClientAssetTransfer.java:78,365-390 counts duplicate records against the same transfer limit.
    static final int MAX_FRAGMENT_RECORDS = 16_384;

    /** N-07: how long an interrupted transfer keeps its accumulator (and its `.part` file) before it is dropped. */
    private static final long ACCUMULATOR_TTL_MILLIS = 10 * 60 * 1000L;
    /** N-07: minimum interval between cleanup sweeps (the sweep runs on a pool thread, never on the handler). */
    private static final long SWEEP_INTERVAL_MILLIS = 60 * 1000L;

    // ClientAssetTransfer.java:365-390,414-432,568-584. The legacy wire has no transfer IDs. Use the
    // accumulator identity within the catalog generation. RequestLoadModel.class guards active ownership,
    // packet accounting and generation changes. Only workers take the accumulator's staging lock.
    private static final Map<String, ChunkAccumulator> ACCUMULATORS = new HashMap<>();
    private static long lastSweepMillis;

    private String fileName;
    private CatalogLocation location;
    private int totalLength;
    private int offset;
    /** null marks a malformed/truncated packet; the handler ignores it instead of throwing (N-10). */
    private byte[] data = new byte[0];

    public SendModelFileChunk() {}

    public SendModelFileChunk(String fileName, int totalLength, int offset, byte[] data) {
        this(fileName, totalLength, offset, data, null);
    }

    public SendModelFileChunk(String fileName, int totalLength, int offset, byte[] data, CatalogLocation location) {
        this.fileName = fileName;
        this.location = location;
        this.totalLength = totalLength;
        this.offset = offset;
        this.data = data == null ? new byte[0] : data;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        // N-06/N-10: soft-fail on a malformed chunk. Throwing here would make FMLProxyPacket.processPacket turn
        // the decode error into a disconnect (rejectHandshake) instead of dropping the packet.
        try {
            this.fileName = ByteBufUtils.readUTF8String(buf);
            this.totalLength = buf.readInt();
            this.offset = buf.readInt();
            int length = buf.readInt();
            if (!isValidChunkRange(this.totalLength, this.offset, length)) {
                ysmu.LOG.warn(
                    "Ignoring malformed YSM model chunk: total={}, offset={}, length={}",
                    this.totalLength,
                    this.offset,
                    length);
                this.data = null;
                return;
            }
            this.data = new byte[length];
            buf.readBytes(this.data);
            this.location = CatalogAddressCodec.read(buf);
        } catch (RuntimeException e) {
            ysmu.LOG.warn("Ignoring truncated YSM model chunk: {}", e.toString());
            this.data = null;
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        byte[] safeData = this.data == null ? new byte[0] : this.data;
        // The sending side stays strict: an out-of-range chunk is a bug in the caller and must surface locally.
        validateLengths(this.totalLength, this.offset, safeData.length);
        ByteBufUtils.writeUTF8String(buf, this.fileName);
        buf.writeInt(this.totalLength);
        buf.writeInt(this.offset);
        buf.writeInt(safeData.length);
        buf.writeBytes(safeData);
        CatalogAddressCodec.write(buf, this.location);
    }

    private static boolean isValidChunkRange(int totalLength, int offset, int length) {
        return totalLength > 0 && totalLength <= ServerModelInfo.MAX_CACHE_FILE_BYTES
            && offset >= 0
            && length > 0
            && length <= MAX_CHUNK_BYTES
            && offset <= totalLength - length;
    }

    private static void validateLengths(int totalLength, int offset, int length) {
        if (!isValidChunkRange(totalLength, offset, length)) {
            throw new IllegalArgumentException(
                "Invalid YSM model chunk: total=" + totalLength + ", offset=" + offset + ", length=" + length);
        }
    }

    public static class Handler implements IMessageHandler<SendModelFileChunk, IMessage> {

        @Override
        public IMessage onMessage(SendModelFileChunk message, MessageContext ctx) {
            if (ctx.side != Side.CLIENT || message.data == null) return null;
            long generation = ClientModelManager.currentGeneration();
            if (!ServerSwitchState.acceptsCatalog(
                ctx.getClientHandler()
                    .getNetworkManager()))
                return null;

            ChunkAccumulator accumulator = accept(message, generation);
            if (accumulator == null) return null;
            int offset = message.offset;
            try {
                ThreadTools.THREAD_POOL.submit(() -> receiveChunk(accumulator, offset));
            } catch (RuntimeException e) {
                synchronized (RequestLoadModel.class) {
                    if (ACCUMULATORS.remove(message.fileName, accumulator)) accumulator.discardLater();
                }
                ysmu.LOG.warn("Failed to schedule YSM model chunk write for " + message.fileName, e);
            }
            return null;
        }

        private void receiveChunk(ChunkAccumulator accumulator, int offset) {
            try {
                if (!accumulator.write(ServerModelManager.CACHE_CLIENT, offset)) return;
                RequestLoadModel.loadModel(accumulator.fileName, accumulator.location, accumulator.generation);
                if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SYNC) {
                    ysmu.LOG.info(
                        "Received chunked YSM model cache file {} ({} bytes)",
                        accumulator.fileName,
                        accumulator.totalLength);
                }
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to receive YSM model chunk for " + accumulator.fileName, e);
            } finally {
                sweepStaleAccumulatorsIfDue(System.currentTimeMillis());
            }
        }
    }

    // Bookkeeping stays on the receiving thread in FML packet order. No worker IO lock is taken here.
    static ChunkAccumulator accept(SendModelFileChunk message, long generation) {
        if (message.data == null || !isValidChunkRange(message.totalLength, message.offset, message.data.length))
            return null;
        if (!ServerModelInfo.hasWellFormedCacheFileName(message.fileName)) {
            ysmu.LOG.warn("Ignoring YSM model chunk with invalid cache file name {}", message.fileName);
            return null;
        }
        synchronized (RequestLoadModel.class) {
            if (generation != ClientModelManager.currentGeneration()) return null;
            ChunkAccumulator accumulator = ACCUMULATORS.get(message.fileName);
            if (accumulator == null || accumulator.generation != generation
                || accumulator.totalLength != message.totalLength) {
                if (accumulator != null) accumulator.discardLater();
                accumulator = new ChunkAccumulator(message, generation);
                ACCUMULATORS.put(message.fileName, accumulator);
            }
            if (!Objects.equals(accumulator.location, message.location)) {
                ysmu.LOG.warn("Ignoring a model chunk with a conflicting catalog address for {}", message.fileName);
                return null;
            }
            if (accumulator.finished) return null;
            var decision = accumulator.acceptChunk(message.offset, message.data);
            if (decision == ChunkAccumulator.Decision.DUPLICATE) return null;
            if (decision == ChunkAccumulator.Decision.INVALID) {
                ACCUMULATORS.remove(message.fileName);
                accumulator.discardLater();
                ysmu.LOG.warn("Discarding YSM transfer with invalid fragment ranges for {}", message.fileName);
                return null;
            }
            return accumulator;
        }
    }

    /** ClientAssetTransfer.java:414-432. Detach first, then let workers retire the old session's private files. */
    static void clearPendingChunks() {
        synchronized (RequestLoadModel.class) {
            ACCUMULATORS.values()
                .forEach(ChunkAccumulator::discardLater);
            ACCUMULATORS.clear();
        }
    }

    /** N-07: expire idle transfers on the pool, without racing a new chunk or a replacement for the same name. */
    static void sweepStaleAccumulatorsIfDue(long now) {
        var expired = new ArrayList<ChunkAccumulator>();
        synchronized (RequestLoadModel.class) {
            if (now - lastSweepMillis < SWEEP_INTERVAL_MILLIS) return;
            lastSweepMillis = now;
            var iterator = ACCUMULATORS.values()
                .iterator();
            while (iterator.hasNext()) {
                var accumulator = iterator.next();
                if (now - accumulator.lastTouched < ACCUMULATOR_TTL_MILLIS) continue;
                iterator.remove();
                accumulator.ranges.clear();
                expired.add(accumulator);
            }
        }
        for (var accumulator : expired) {
            accumulator.discard();
            ysmu.LOG.warn(
                "Dropped stalled YSM model chunk transfer for {} (no chunk for {} ms)",
                accumulator.fileName,
                now - accumulator.lastTouched);
        }
    }

    static final class ChunkAccumulator {

        private final String fileName;
        private final int totalLength;
        private final CatalogLocation location;
        private final long generation;
        private final TreeMap<Integer, Range> ranges = new TreeMap<>();
        private int receivedLength;
        private int recordCount;
        private int outstandingWrites;
        private boolean finished;
        private long lastTouched;
        private Staging staging;

        private ChunkAccumulator(SendModelFileChunk message, long generation) {
            this.fileName = message.fileName;
            this.totalLength = message.totalLength;
            this.location = message.location;
            this.generation = generation;
        }

        // ClientAssetTransfer.java:512-545,1132-1158. A 1.7 fragment has no final bit. Positive
        // disjoint ranges bounded by the advertised size are complete exactly when their sizes sum to it.
        // Unlike the upstream in-memory assembly, 1.7 spills ranges to disk. While a write or comparison
        // is queued, its own bytes can answer duplicates without queuing a second full payload. Release
        // that reference when the worker finishes, then use the private file to verify a later repeat.
        private enum Decision {
            WRITE,
            DUPLICATE,
            INVALID
        }

        private static final class Range {

            private final int end;
            private byte[] pending;
            private boolean written;

            private Range(int end) {
                this.end = end;
            }
        }

        private Decision acceptChunk(int offset, byte[] payload) {
            if (++recordCount > MAX_FRAGMENT_RECORDS) return Decision.INVALID;
            int end = offset + payload.length;
            var range = ranges.get(offset);
            if (range == null) {
                var lower = ranges.lowerEntry(offset);
                if (lower != null && lower.getValue().end > offset) return Decision.INVALID;
                var higher = ranges.higherKey(offset);
                if (higher != null && higher < end) return Decision.INVALID;
                range = new Range(end);
                ranges.put(offset, range);
                lastTouched = System.currentTimeMillis();
                receivedLength += payload.length;
            } else {
                if (range.end != end) return Decision.INVALID;
                if (range.pending != null)
                    return Arrays.equals(range.pending, payload) ? Decision.DUPLICATE : Decision.INVALID;
            }
            range.pending = payload;
            outstandingWrites++;
            return Decision.WRITE;
        }

        // Called with RequestLoadModel.class held, including by Staging.publish after validation.
        private boolean active() {
            return ACCUMULATORS.get(fileName) == this && generation == ClientModelManager.currentGeneration();
        }

        synchronized boolean write(Path directory, int offset) throws IOException {
            boolean pending = false;
            try {
                Range range;
                byte[] payload;
                synchronized (RequestLoadModel.class) {
                    if (!active()) return false;
                    range = ranges.get(offset);
                    payload = range.pending;
                }
                if (staging == null) staging = new Staging(directory);
                try (RandomAccessFile file = new RandomAccessFile(staging.path.toFile(), "rw")) {
                    file.seek(offset);
                    if (range.written) {
                        byte[] previous = new byte[payload.length];
                        file.readFully(previous);
                        if (!Arrays.equals(previous, payload)) return false;
                    } else {
                        file.write(payload);
                        range.written = true;
                    }
                }
                synchronized (RequestLoadModel.class) {
                    if (!active()) return false;
                    // Workers may run out of order. Only the last accepted write can seal the private file.
                    range.pending = null;
                    outstandingWrites--;
                    if (receivedLength < totalLength || outstandingWrites > 0) {
                        pending = true;
                        return false;
                    }
                    finished = true;
                }
                // N-07: check the whole payload before the rename to avoid a permanent corrupt cache hit.
                if (!ClientModelManager.verifyLegacyCache(staging.path, fileName, generation)) {
                    ysmu.LOG.warn(
                        "Discarding corrupted YSM chunked model cache {} because its content does not match its name",
                        fileName);
                    return false;
                }
                return staging.publish(fileName, generation, this::active);
            } finally {
                if (!pending) {
                    synchronized (RequestLoadModel.class) {
                        ACCUMULATORS.remove(fileName, this);
                        ranges.clear();
                    }
                    discard();
                }
            }
        }

        private void discardLater() {
            // The caller holds RequestLoadModel.class. Queued tasks retain only this owner and an offset.
            ranges.clear();
            try {
                ThreadTools.THREAD_POOL.execute(this::discard);
            } catch (RejectedExecutionException stopped) {
                // A pool shutting down must not force IO or a wait for a worker onto the packet thread.
                CompletableFuture.runAsync(this::discard);
            }
        }

        private synchronized void discard() {
            if (staging == null) return;
            staging.close();
            staging = null;
        }
    }
}
