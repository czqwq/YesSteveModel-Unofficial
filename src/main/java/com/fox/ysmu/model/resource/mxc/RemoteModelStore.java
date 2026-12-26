package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Verified;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.model.upload.ModelFileValidator;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;

/**
 * RemoteModelStore.java:148-237,506-540,575-607. Probes run on the requesting worker, verified chunk
 * writes on the process-owned queue. Prepared containers retain no connection or network callback.
 */
public final class RemoteModelStore {

    static final String METADATA = "metadata";
    static final String CHUNK = GlobalCache.REMOTE_CHUNK;
    private static final RemoteChunkWrites WRITES = new RemoteChunkWrites();
    private static final BooleanSupplier NEVER_CANCELLED = () -> false;

    private RemoteModelStore() {}

    public static Optional<MxcContainer> probeMetadata(String modelId, String containerId) {
        return probeMetadata(modelId, containerId, NEVER_CANCELLED);
    }

    public static Optional<MxcContainer> probeMetadata(String modelId, String containerId, BooleanSupplier cancelled) {
        checkCancelled(cancelled);
        if (!ModelId.isValid(modelId) || containerId == null || !containerId.matches("[0-9a-f]{64}"))
            return Optional.empty();
        byte[] prefix = GlobalCache.read(
            Role.REMOTE,
            METADATA,
            metadataKey(modelId, containerId),
            GlobalCache.FORMAT,
            MxcContainer.MAX_FILE_SIZE);
        checkCancelled(cancelled);
        if (prefix == null) return Optional.empty();
        try {
            var metadata = validateMetadata(modelId, containerId, prefix);
            checkCancelled(cancelled);
            return Optional.of(metadata);
        } catch (IOException invalid) {
            // A well-formed cache file can still be stale for the advertised identity.
            return Optional.empty();
        }
    }

    public static MxcContainer commitMetadataPrefix(String modelId, String containerId, byte[] prefix)
        throws IOException {
        return commitMetadataPrefix(modelId, containerId, prefix, NEVER_CANCELLED);
    }

    public static MxcContainer commitMetadataPrefix(String modelId, String containerId, byte[] prefix,
        BooleanSupplier cancelled) throws IOException {
        checkCancelled(cancelled);
        var metadata = validateMetadata(modelId, containerId, prefix);
        checkCancelled(cancelled);
        if (GlobalCache.enabled()) {
            GlobalCache.publishBytes(
                Role.REMOTE,
                METADATA,
                metadataKey(modelId, containerId),
                GlobalCache.FORMAT,
                metadata.metadataPrefix(),
                containerId);
        }
        checkCancelled(cancelled);
        return metadata;
    }

    private static MxcContainer validateMetadata(String modelId, String containerId, byte[] prefix) throws IOException {
        var metadata = MxcContainer.fromMetadataPrefix(prefix, modelId, containerId, ignored -> null);
        // ModelFileView.java:84-109 also validates manifest references without reading runtime data.
        metadata.manifestView();
        return metadata;
    }

    // RemoteModelStore.java:523-540. Chunk content is shared across models and chunk names.
    static String metadataKey(String modelId, String containerId) {
        return modelId + "/" + containerId;
    }

    static String chunkKey(Chunk chunk) {
        return "chunk-v1:" + HexFormat.of()
            .formatHex(chunk.hash()) + "/" + chunk.size() + "/" + chunk.decoded() + "/" + chunk.encoding();
    }

    public static ChunkProbe probeChunks(MxcContainer metadata, Collection<Chunk> required) throws IOException {
        return probeChunks(metadata, required, NEVER_CANCELLED);
    }

    public static ChunkProbe probeChunks(MxcContainer metadata, Collection<Chunk> required, BooleanSupplier cancelled)
        throws IOException {
        checkCancelled(cancelled);
        var selected = new LinkedHashMap<String, Chunk>();
        long remaining = ModelFileValidator.maxDecompressedBytes() - metadata.chunkInfo("manifest")
            .size();
        for (Chunk chunk : required) {
            checkCancelled(cancelled);
            if (chunk == null || "verification".equals(chunk.name())
                || "manifest".equals(chunk.name())
                || !metadata.chunkInfo(chunk.name())
                    .equals(chunk))
                throw new IOException("Invalid MXC chunk selection");
            if (selected.putIfAbsent(chunk.name(), chunk) != null) continue;
            remaining -= MxcContainer.logicalSize(chunk);
            if (remaining < 0) throw new IOException("MXC exceeds expanded model budget");
        }

        // RemoteModelStore.java:575-607. A pending handoff and a SQLite page are both keyed by
        // representation, while the result must keep every requested name in its original order.
        checkCancelled(cancelled);
        if (!GlobalCache.enabled())
            return new ChunkProbe(metadata, Map.of(), List.copyOf(selected.values()), cancelled);
        var byKey = new HashMap<String, Verified>();
        var byName = new HashMap<String, String>();
        var page = new LinkedHashMap<String, Chunk>();
        for (Chunk chunk : selected.values()) {
            checkCancelled(cancelled);
            String key = chunkKey(chunk);
            byName.put(chunk.name(), key);
            if (byKey.containsKey(key)) continue;
            var handoff = WRITES.find(key);
            byKey.put(key, handoff);
            if (handoff != null) continue;
            page.put(key, chunk);
            if (page.size() == NativeCacheIndex.MAXIMUM_ROWS) {
                readPage(page, byKey, cancelled);
                page.clear();
            }
        }
        if (!page.isEmpty()) readPage(page, byKey, cancelled);
        var hits = new LinkedHashMap<String, Verified>();
        var missing = new ArrayList<Chunk>();
        for (Chunk chunk : selected.values()) {
            Verified hit = byKey.get(byName.get(chunk.name()));
            if (hit == null) missing.add(chunk);
            else hits.put(chunk.name(), hit);
        }
        checkCancelled(cancelled);
        return new ChunkProbe(metadata, hits, missing, cancelled);
    }

    private static void readPage(Map<String, Chunk> page, Map<String, Verified> byKey, BooleanSupplier cancelled) {
        checkCancelled(cancelled);
        var sizes = new LinkedHashMap<String, Integer>();
        page.forEach((key, chunk) -> sizes.put(key, chunk.size()));
        for (var entry : GlobalCache.readChunkPage(sizes, cancelled)
            .entrySet()) {
            checkCancelled(cancelled);
            var key = entry.getKey();
            try {
                // Each file read owns a new array, so it can be retained without another copy.
                byKey.put(key, MxcContainer.decodeStored(page.get(key), entry.getValue()));
            } catch (IOException damaged) {
                // RemoteModelContent.java:120-138. Recover only this content on the next authorized fetch.
            }
        }
    }

    /** RemoteModelContent.java:159-203. The caller retains the probe until all missing members arrive. */
    public static final class ChunkProbe {

        private final MxcContainer metadata;
        private final Map<String, Verified> hits;
        private final List<Chunk> missing;
        private final BooleanSupplier cancelled;

        private ChunkProbe(MxcContainer metadata, Map<String, Verified> hits, List<Chunk> missing,
            BooleanSupplier cancelled) {
            this.metadata = metadata;
            this.hits = Map.copyOf(hits);
            this.missing = List.copyOf(missing);
            this.cancelled = cancelled;
        }

        public List<Chunk> missing() {
            return missing;
        }

        public MxcContainer prepared() throws IOException {
            checkCancelled(cancelled);
            if (!missing.isEmpty()) throw new IllegalStateException("Required MXC chunks are still missing");
            return metadata.withVerified(hits);
        }

        public MxcContainer finish(Map<String, byte[]> received) throws IOException {
            return finish(received.size(), received::get);
        }

        /**
         * RemoteChunkWrites.java:24-31,56-63. The network owns the transient map. Drop each
         * reference as soon as its bytes have been verified, including on an aborted batch.
         * A direct part's backing array may still be visible to the transport, so verify a copy.
         */
        public MxcContainer consume(Map<String, byte[]> received) throws IOException {
            try {
                return finish(received.size(), received::remove);
            } finally {
                received.clear();
            }
        }

        private MxcContainer finish(int count, Function<String, byte[]> take) throws IOException {
            checkCancelled(cancelled);
            if (count != missing.size()) throw new IOException("Unexpected MXC transfer member count");
            var complete = new LinkedHashMap<>(hits);
            var persist = new LinkedHashMap<String, Verified>();
            boolean cache = GlobalCache.enabled();
            for (Chunk chunk : missing) {
                checkCancelled(cancelled);
                // RemoteModelStore.java:156-173. Every member must verify, even if a different name has
                // already delivered identical content. Nothing is published until the whole batch passes.
                var verified = MxcContainer.verifyStored(chunk, take.apply(chunk.name()));
                complete.put(chunk.name(), verified);
                if (cache) persist.put(chunkKey(chunk), verified);
            }
            checkCancelled(cancelled);
            var prepared = metadata.withVerified(complete);
            checkCancelled(cancelled);
            WRITES.offerAll(persist);
            checkCancelled(cancelled);
            return prepared;
        }
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (Thread.currentThread()
            .isInterrupted() || cancelled.getAsBoolean())
            throw new CancellationException("Remote MXC preparation cancelled");
    }
}
