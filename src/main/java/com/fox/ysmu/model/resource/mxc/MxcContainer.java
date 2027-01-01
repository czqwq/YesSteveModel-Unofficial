package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.compatibility.AbiVersion;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.format.BuiltinModelIndex;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.ZtxImage;
import com.fox.ysmu.model.storage.ModelHashing;
import com.fox.ysmu.model.storage.StorageFile;
import com.fox.ysmu.model.upload.ModelFileValidator;
import com.fox.ysmu.nativebridge.NativeBlake3;
import com.fox.ysmu.util.Md5Utils;

import rip.ysm.zstd.ZstdUtil;

/** Upstream AssetContainerReader:43-210 and ChunkDecoding:19-65, adapted to bounded heap input. */
public final class MxcContainer {

    private static final byte[] HEAD = { (byte) 0xef, (byte) 0xbb, (byte) 0xbf, 'Y', 'S', 'G', 'P', '2', '\n', '\n' };
    private static final int MAX_SUMMARY = 16384;
    private static final int HEADER_SIZE = 64;
    public static final int MAX_FILE_SIZE = 128 * 1024 * 1024;

    /** AssetContainerView.java:109-133. Descriptor identity includes the digest bytes. */
    public record Chunk(String name, String encoding, int offset, int size, int decoded, int flags, int alignmentShift,
        byte[] hash) {

        public Chunk {
            if (hash.length != 32) throw new IllegalArgumentException("Invalid MXC chunk hash size");
            hash = hash.clone();
        }

        @Override
        public byte[] hash() {
            return hash.clone();
        }

        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof Chunk chunk && name.equals(chunk.name)
                && encoding.equals(chunk.encoding)
                && offset == chunk.offset
                && size == chunk.size
                && decoded == chunk.decoded
                && flags == chunk.flags
                && alignmentShift == chunk.alignmentShift
                && Arrays.equals(hash, chunk.hash);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(name, encoding, offset, size, decoded, flags, alignmentShift)
                + Arrays.hashCode(hash);
        }
    }

    // RemoteChunkWrites.java:24-31. The store borrows the encoded bytes only for immutable publication.
    record Verified(byte[] stored, byte[] decoded) {}

    private final byte[] bytes;
    private final MxcChunkSource source;
    private final int inlineFileSize;
    private final int prefixSize;
    private final Map<String, Chunk> chunks;
    private final Map<String, Verified> payloads = new LinkedHashMap<>();
    private final Map<String, ZtxImage> ztxImages = new LinkedHashMap<>();
    private final Map<Integer, String> properties;
    private final Manifest manifest;
    private final Profile profile;
    private final String containerId;

    // ModelFileView.java:80-117,250-294. Only views of the same verified prefix share this lookup.
    // Never capture the container, its chunk source or a reader's mutable protobuf budget here.
    private static final class Manifest {

        private ModelManifestLookup view;

        synchronized ModelManifestLookup get(MxcContainer container) throws IOException {
            if (view == null) view = new ModelManifestLookup(container);
            return view;
        }
    }

    synchronized ModelManifestLookup manifestView() throws IOException {
        return manifest.get(this);
    }

    MixelMessage manifestMessage() throws IOException {
        return MixelMessage.read(readVerified(chunkInfo("manifest"), false).decoded);
    }

    // Unstable revisions use exact version pairs (VersionCompatibility.java:17-28). The port also reads
    // previously supported file families using their own codecs. Text identity and roaming arrived in
    // separate revisions. The older 1.7 fixtures also carried optional physics on the wide-string path.
    private enum Profile {

        HASH(false, false, false),
        NAMED(true, false, false),
        ROAMING(true, true, false),
        CURRENT(true, true, true),
        PORT_HASH(false, false, true),
        PORT_ROAMING(true, true, true);

        final boolean textIdentity;
        final boolean roaming;
        final boolean physics;

        Profile(boolean textIdentity, boolean roaming, boolean physics) {
            this.textIdentity = textIdentity;
            this.roaming = roaming;
            this.physics = physics;
        }

        static Profile select(String wire, String schema, boolean wide) throws IOException {
            if (wide) {
                if ("0.1.0-unstable".equals(wire) || "0.1.2-unstable".equals(wire)) {
                    if ("0.1.1-unstable".equals(schema)) return PORT_HASH;
                    if ("0.1.2-unstable".equals(schema)) return PORT_ROAMING;
                }
            } else {
                if (AbiVersion.CONTAINER.equals(wire) && AbiVersion.MODEL_SCHEMA.equals(schema)) return CURRENT;
                if ("0.1.2-unstable".equals(wire) && "0.1.2-unstable".equals(schema)) return ROAMING;
                if ("0.1.1-unstable".equals(wire) && "0.1.1-unstable".equals(schema)) return NAMED;
                if ("0.1.0-unstable".equals(wire) && "0.1.1-unstable".equals(schema)) return HASH;
            }
            throw new IOException("Unsupported MXC container " + wire + " / model schema " + schema);
        }
    }

    private long remaining = ModelFileValidator.maxDecompressedBytes();

    public static boolean matches(byte[] bytes) {
        return matchesPrefix(bytes, bytes == null ? 0 : bytes.length);
    }

    /** 短头分流用：{@code length} 可以小于完整魔数，只比较已读到的字节。 */
    public static boolean matchesPrefix(byte[] bytes, int length) {
        if (bytes == null || length < HEAD.length || length > bytes.length) return false;
        for (int i = 0; i < HEAD.length; i++) if (bytes[i] != HEAD[i]) return false;
        return true;
    }

    public MxcContainer(byte[] bytes) throws IOException {
        this(bytes, null);
    }

    // RemoteModelContent.java:182-203. The new reader owns its decode budget and texture cache, and shares
    // the immutable verified prefix and selected byte pairs. Do not retain a worker or its network source.
    private MxcContainer(MxcContainer metadata, Map<String, Verified> prepared, Manifest manifest) throws IOException {
        this.source = chunk -> null;
        bytes = metadata.bytes;
        profile = metadata.profile;
        containerId = metadata.containerId;
        inlineFileSize = metadata.inlineFileSize;
        prefixSize = metadata.prefixSize;
        properties = metadata.properties;
        chunks = metadata.chunks;
        this.manifest = manifest;
        payloads.putAll(prepared);
        if (payloads.put("manifest", metadata.readVerified(metadata.chunkInfo("manifest"), false)) != null)
            throw new IOException("Prepared chunks cannot replace the MXC manifest");
        for (var entry : payloads.values()) remaining -= entry.decoded.length;
        if (remaining < 0) throw new IOException("MXC exceeds expanded model budget");
    }

    MxcContainer withVerified(Map<String, Verified> prepared) throws IOException {
        // ModelFileView.java:250-277. Detach and revalidate a full input before sharing its lookup.
        var metadata = source != null ? this
            : fromOwnedMetadataPrefix(metadataPrefix(), modelId(), containerId, chunk -> null);
        return new MxcContainer(metadata, prepared, manifest);
    }

    /**
     * ManagedContainer.java:61-96,172-186 and ModelRepresentation.java:51-60,136-138. The 1.7 catalog
     * keeps the admitted identity and reusable manifest lookup without pinning a heap copy of the
     * prefix. Only an exact match on a freshly read prefix can acquire this lookup.
     */
    public static final class IndexedPrefix {

        public final String modelId;
        public final String containerId;
        public final int fileSize;
        public final int prefixLength;
        public final String prefixDigest;
        private final Manifest manifest;

        public IndexedPrefix(MxcContainer admitted) throws IOException {
            modelId = admitted.modelId();
            containerId = admitted.containerId;
            fileSize = admitted.inlineFileSize;
            prefixLength = admitted.prefixSize;
            prefixDigest = BuiltinModelIndex.sha256Hex(admitted.metadataPrefix());
            manifest = admitted.manifest;
        }

        /** ManagedContainer.java:198-213. Persisted facts cannot supply a parsed manifest or payload. */
        public IndexedPrefix(String modelId, String containerId, int prefixLength, int fileSize, String prefixDigest) {
            if (prefixLength <= 0 || prefixLength > fileSize || fileSize > MAX_FILE_SIZE)
                throw new IllegalArgumentException("Invalid MXC prefix or file length");
            this.modelId = modelId;
            this.containerId = containerId;
            this.fileSize = fileSize;
            this.prefixLength = prefixLength;
            this.prefixDigest = Objects.requireNonNull(prefixDigest);
            manifest = new Manifest();
        }

        /** The transfer owner keeps its channel open until the lease closes. */
        public MxcContainer open(SeekableByteChannel channel) throws IOException {
            return open(channel, null);
        }

        private MxcContainer open(SeekableByteChannel channel, BooleanSupplier cancelled) throws IOException {
            byte[] prefix = readRange(channel, 0, prefixLength, cancelled);
            if (!prefixDigest.equals(BuiltinModelIndex.sha256Hex(prefix)))
                throw new IOException("Direct MXC prefix changed");
            var metadata = fromOwnedMetadataPrefix(prefix, modelId, containerId, chunk -> {
                if (chunk.offset < prefixLength) throw new IOException("Invalid direct MXC chunk range");
                return readRange(channel, chunk.offset, chunk.size, cancelled);
            });
            if (metadata.inlineFileSize != fileSize) throw new IOException("Direct MXC table length changed");
            return metadata;
        }

        public MxcContainer prepare(SeekableByteChannel channel, List<Chunk> requested, BooleanSupplier cancelled)
            throws IOException {
            var metadata = open(channel, cancelled);
            var prepared = readSelected(channel, metadata, requested, cancelled);
            var result = new MxcContainer(metadata, prepared, manifest);
            checkCancelled(cancelled);
            return result;
        }

        /** ServerAssetTransfers.java:896-905. The verified image is owned only by this read. */
        public byte[] readThumbnail(SeekableByteChannel channel, BooleanSupplier cancelled) throws IOException {
            var metadata = open(channel, cancelled);
            var thumb = metadata.requireThumbnail();
            var prepared = readSelected(channel, metadata, List.of(thumb), cancelled);
            var image = MxcModelReader.thumbnailImage(thumb, prepared.get(thumb.name).decoded);
            checkCancelled(cancelled);
            return image;
        }

        /**
         * FileChunkDataSource.java:86-149 and ChunkDataSource.java:140-178. Validate the entire selection
         * and the 1.7 expanded-byte budget before the first payload read. A failed phase returns nothing.
         */
        private Map<String, Verified> readSelected(SeekableByteChannel channel, MxcContainer metadata,
            List<Chunk> requested, BooleanSupplier cancelled) throws IOException {
            checkCancelled(cancelled);
            manifest.get(metadata);
            var selected = new LinkedHashMap<String, Chunk>();
            long budget = metadata.remaining;
            for (var chunk : requested) {
                checkCancelled(cancelled);
                if (chunk == null || "verification".equals(chunk.name)
                    || "manifest".equals(chunk.name)
                    || !metadata.chunkInfo(chunk.name)
                        .equals(chunk))
                    throw new IOException("Invalid MXC chunk selection");
                if (selected.putIfAbsent(chunk.name, chunk) != null) continue;
                budget -= logicalSize(chunk);
                if (budget < 0) throw new IOException("MXC exceeds expanded model budget");
            }

            // InlineChunkReader.java:54-60,69-96. The previous table entry gives the start of this
            // member's zero padding. Skip unrequested payloads, even when they precede a selected one.
            var prepared = new LinkedHashMap<String, Verified>();
            int previousEnd = prefixLength;
            for (var chunk : metadata.chunks.values()) {
                if (prepared.size() == selected.size()) break;
                if (chunk.offset < prefixLength) continue;
                if (selected.containsKey(chunk.name)) {
                    checkCancelled(cancelled);
                    int padding = chunk.offset - previousEnd;
                    if (padding > 0) requirePadding(readRange(channel, previousEnd, padding, cancelled), 0, padding);
                    // This phase owns the fresh array. Decode and verify it once, without the defensive
                    // copy required for an arbitrary external MxcChunkSource.
                    prepared.put(chunk.name, decodeStored(chunk, metadata.source.read(chunk)));
                }
                previousEnd = chunk.offset + chunk.size;
            }
            checkCancelled(cancelled);
            if (channel.size() != fileSize) throw new IOException("Direct MXC size changed during read");
            return prepared;
        }

        private byte[] readRange(SeekableByteChannel channel, int offset, int size, BooleanSupplier cancelled)
            throws IOException {
            checkCancelled(cancelled);
            if (offset < 0 || size < 0 || offset > fileSize - size || channel.size() != fileSize)
                throw new IOException("Direct MXC length or range mismatch");
            channel.position(offset);
            var buffer = ByteBuffer.allocate(size);
            while (buffer.position() < size) {
                checkCancelled(cancelled);
                buffer.limit(Math.min(size, buffer.position() + 64 * 1024));
                if (channel.read(buffer) <= 0) throw new IOException("Truncated direct MXC source");
            }
            checkCancelled(cancelled);
            if (channel.size() != fileSize) throw new IOException("Direct MXC size changed during read");
            return buffer.array();
        }

        private static void checkCancelled(BooleanSupplier cancelled) {
            if (cancelled != null && (Thread.currentThread()
                .isInterrupted() || cancelled.getAsBoolean()))
                throw new CancellationException("Local MXC preparation cancelled");
        }
    }

    /**
     * ModelRepresentation.java:28-35,72-94 and ModelFileView.java:250-277. Bind the exact prefix to the
     * advertised model and content revision before consulting any external chunk source.
     */
    public static MxcContainer fromMetadataPrefix(byte[] prefix, String expectedModelId, String expectedContainerId,
        MxcChunkSource source) throws IOException {
        if (source == null) throw new IOException("Missing MXC chunk source");
        if (prefix == null || prefix.length > MAX_FILE_SIZE) throw new IOException("Invalid MXC signature/size");
        return fromOwnedMetadataPrefix(prefix.clone(), expectedModelId, expectedContainerId, source);
    }

    private static MxcContainer fromOwnedMetadataPrefix(byte[] prefix, String expectedModelId,
        String expectedContainerId, MxcChunkSource source) throws IOException {
        var result = new MxcContainer(prefix, source);
        if (!result.modelId()
            .equals(expectedModelId) || !result.containerId.equals(expectedContainerId))
            throw new IOException("MXC metadata prefix identity mismatch");
        result.requireManifestIdentity();
        return result;
    }

    /**
     * ManagedContainer.java:172-186,302-325 and AssetContainerReader.java:67-75. The scanner already
     * read the first block to identify a direct MXC. Consume that block and the rest of the same handle
     * once, hashing all v5 source bytes while keeping only the verified metadata prefix. Neither the
     * channel nor its reusable array belongs to the resulting view.
     */
    public static MxcContainer readInlineMetadata(SeekableByteChannel channel, int size, ByteBuffer first,
        MessageDigest fingerprint) throws IOException {
        int count = first.position();
        if (size < 0 || size > MAX_FILE_SIZE
            || !first.hasArray()
            || first.arrayOffset() != 0
            || count != Math.min(size, first.array().length)
            || count < Math.min(size, HEAD.length + MAX_SUMMARY + 1 + HEADER_SIZE)
            || channel.position() != count
            || channel.size() != size) throw new IOException("Invalid MXC first block or file size");
        var metadata = new MxcContainer(first.array(), ignored -> null, channel, size);
        metadata.requireManifestIdentity();
        fingerprint.update(metadata.bytes);
        int offset = metadata.prefixSize;
        first.flip();
        first.position(Math.min(offset, count));
        for (var chunk : metadata.chunks.values()) {
            if (chunk.offset < metadata.prefixSize) continue;
            int end = chunk.offset + chunk.size;
            while (offset < end) {
                if (!first.hasRemaining()) {
                    first.clear();
                    first.limit(Math.min(first.capacity(), size - offset));
                    readBlock(channel, first);
                    first.flip();
                }
                int length = Math.min(end - offset, first.remaining());
                if (offset < chunk.offset)
                    requirePadding(first.array(), first.position(), Math.min(length, chunk.offset - offset));
                fingerprint.update(first.array(), first.position(), length);
                first.position(first.position() + length);
                offset += length;
            }
        }
        first.clear();
        first.limit(1);
        if (offset != size || channel.size() != size || channel.read(first) != -1)
            throw new IOException("MXC source changed during fingerprint");
        return metadata;
    }

    // AssetContainerReader.java:99-149,229-258. Extend the borrowed first block only as far as the
    // table, then through the manifest. All three inputs use the same schema and layout validation.
    private static byte[] readThrough(SeekableByteChannel channel, byte[] block, int end) throws IOException {
        if (end <= block.length) return block;
        byte[] expanded = Arrays.copyOf(block, end);
        var target = ByteBuffer.wrap(expanded);
        target.position(block.length);
        while (target.position() < end) {
            target.limit(Math.min(end, target.position() + 64 * 1024));
            readBlock(channel, target);
        }
        return expanded;
    }

    private static void readBlock(SeekableByteChannel channel, ByteBuffer target) throws IOException {
        while (target.hasRemaining()) {
            if (Thread.currentThread()
                .isInterrupted()) throw new InterruptedIOException("MXC observation cancelled");
            if (channel.read(target) <= 0) throw new IOException("Truncated MXC source");
        }
    }

    private static void requirePadding(byte[] bytes, int offset, int count) throws IOException {
        for (int i = 0; i < count; i++) {
            if (bytes[offset + i] != 0) throw new IOException("Nonzero MXC padding");
        }
    }

    private MxcContainer(byte[] inputBytes, MxcChunkSource source) throws IOException {
        this(inputBytes, source, null, inputBytes == null ? 0 : inputBytes.length);
    }

    private MxcContainer(byte[] inputBytes, MxcChunkSource source, SeekableByteChannel channel, int length)
        throws IOException {
        if (!matchesPrefix(inputBytes, Math.min(length, HEAD.length)) || length > MAX_FILE_SIZE)
            throw new IOException("Invalid MXC signature/size");
        this.source = source;
        byte[] bytes = inputBytes;
        this.properties = new LinkedHashMap<>();
        this.chunks = new LinkedHashMap<>();
        this.manifest = new Manifest();
        ByteBuffer input = ByteBuffer.wrap(bytes, 0, Math.min(length, bytes.length))
            .order(ByteOrder.LITTLE_ENDIAN);
        input.position(HEAD.length);
        int summarySize = 0;
        while (takeByte(input) != 0) if (++summarySize > MAX_SUMMARY) throw new IOException("MXC summary too long");
        int headerOffset = input.position();
        int headerSize = unsignedShort(input);
        if (headerSize < HEADER_SIZE || headerSize > length - headerOffset) throw new IOException("MXC header size");
        int major = takeByte(input), minor = unsignedShort(input), patch = unsignedShort(input);
        String qualifier = fixed(input, 13);
        String wire = major + "." + minor + "." + patch + (qualifier.isEmpty() ? "" : "-" + qualifier);
        if (!"mixel/character".equals(fixed(input, 32))) throw new IOException("Unsupported MXC schema");
        int propertyCount = unsignedShort(input), chunkCount = unsignedShort(input);
        require(input, 8);
        int tlvSize = input.getInt(), tableSize = input.getInt();
        if (propertyCount > 32767 || chunkCount < 2 || chunkCount > 32767 || tlvSize < 0 || tableSize < 0)
            throw new IOException("Invalid MXC table counts");
        long tableOffset = (long) headerOffset + headerSize + tlvSize;
        long dataOffset = tableOffset + tableSize;
        if (dataOffset > length) throw new IOException("MXC table exceeds file");
        if (channel != null && dataOffset > bytes.length) {
            bytes = readThrough(channel, bytes, (int) dataOffset);
            input = ByteBuffer.wrap(bytes)
                .order(ByteOrder.LITTLE_ENDIAN);
        }
        // AssetContainerReader.java:149-206 requires "verification" as the first entry. Its name
        // is fixed, so the former 1.7 uint16 length is unambiguous. Never retry a malformed table under
        // another decoder. Every upstream layout uses a one-byte length (BinaryUtil.java:9-27).
        boolean wide = tableSize >= 2 && bytes[(int) tableOffset] == "verification".length()
            && bytes[(int) tableOffset + 1] == 0;
        input.position(headerOffset + headerSize);
        input.limit((int) tableOffset);
        for (int i = 0; i < propertyCount; i++) {
            int key = unsignedShort(input);
            if (key > 32767 || properties.put(key, shortString(input, wide, patch)) != null)
                throw new IOException("Duplicate MXC property");
        }
        if (input.hasRemaining()) throw new IOException("Trailing MXC properties");
        profile = Profile.select(wire, properties.get(0), wide);
        if (!properties.containsKey(1) || properties.get(2) == null)
            throw new IOException("Missing model identity/vendor");
        try {
            if (profile.textIdentity) ModelId.parse(properties.get(2));
            else if (!properties.get(2)
                .matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid historic hash");
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid MXC model identity", invalid);
        }
        input.limit((int) dataOffset);
        long offset = dataOffset;
        for (int i = 0; i < chunkCount; i++) {
            String name = shortString(input, wide, patch), encoding = shortString(input, wide, patch);
            require(input, 13 + 32);
            int size = input.getInt(), decoded = input.getInt();
            int flags = input.getInt();
            int shift = takeByte(input);
            byte[] hash = new byte[32];
            input.get(hash);
            if (shift > 8 || size < 0 || "zstd".equals(encoding) && decoded < 0)
                throw new IOException("MXC chunk size/alignment");
            if (i == 0 && (!"verification".equals(name) || shift != 0
                || decoded != 0
                || flags != 0
                || !Arrays.equals(hash, new byte[32]))) throw new IOException("MXC verification chunk must be first");
            // AssetContainerReader.java:226-249. The signature length is unsigned 16-bit. Reject an
            // impossible verification range before extending a streamed prefix through the manifest.
            if (i == 0 && (size < 34 || size > 34 + 65535 || !"BLAKE3".equals(encoding)))
                throw new IOException("Unsupported MXC verification");
            if (i == 1 && (!"manifest".equals(name) || size == 0 || !encoding.isEmpty() || decoded != 0))
                throw new IOException("MXC manifest must be first ordinary direct chunk");
            int alignment = 1 << shift;
            long padding = (alignment - offset % alignment) % alignment;
            // AssetContainerReader.java:67-75,185-216 and ModelFileView.java:256-264. A prefix includes
            // verification and manifest padding only. The table still describes the entire bounded file.
            boolean inline = source == null || i < 2;
            int limit = inline || channel != null ? length : MAX_FILE_SIZE;
            if (offset + padding > limit) throw new IOException("MXC padding outside file");
            if (size > limit - offset - padding) throw new IOException("MXC chunk outside file");
            if (source == null && i >= 2) requirePadding(bytes, (int) offset, (int) padding);
            offset += padding;
            if (chunks.put(name, new Chunk(name, encoding, (int) offset, size, decoded, flags, shift, hash)) != null)
                throw new IOException("Duplicate MXC chunk");
            offset += size;
        }
        if (input.hasRemaining() || (source == null || channel != null) && offset != length)
            throw new IOException("MXC table/trailing data mismatch");
        inlineFileSize = (int) offset;
        Chunk verification = chunks.get("verification");
        Chunk manifest = chunks.get("manifest");
        prefixSize = manifest.offset + manifest.size;
        if (source != null && channel == null && bytes.length != prefixSize)
            throw new IOException("Invalid MXC metadata prefix length");
        if (channel != null) bytes = readThrough(channel, bytes, prefixSize);
        // The verification chunk has zero alignment shift. The manifest can have its own padding.
        int proofEnd = verification.offset + verification.size;
        requirePadding(bytes, proofEnd, manifest.offset - proofEnd);
        ByteBuffer proof = ByteBuffer.wrap(bytes, verification.offset, verification.size)
            .order(ByteOrder.LITTLE_ENDIAN);
        byte[] expected = new byte[32];
        proof.get(expected);
        int signatureLength = unsignedShort(proof);
        if (signatureLength != verification.size - 34) throw new IOException("MXC signature length mismatch");
        verify(bytes, (int) dataOffset, expected);
        // AssetContainerReader.java:229-251. The verified table identifies this revision independently of ModelId.
        this.containerId = Md5Utils.toHexString(expected);
        this.bytes = channel != null && bytes == inputBytes ? Arrays.copyOf(bytes, prefixSize) : bytes;
    }

    /** ManagedContainer.java:302-315. Exclude any following alignment padding and ordinary assets. */
    public byte[] metadataPrefix() throws IOException {
        if (source == null) requireManifestIdentity();
        return Arrays.copyOf(bytes, prefixSize);
    }

    /** ModelFileView.java:84-88. Older MXCs carry the digest itself in the manifest. */
    private void requireManifestIdentity() throws IOException {
        var identity = manifestMessage().message(3)
            .message(2);
        ModelManifestLookup.requireIdentity(this, identity);
    }

    public int metadataPrefixLength() {
        return prefixSize;
    }

    public int expectedInlineFileSize() {
        return inlineFileSize;
    }

    /**
     * ConvertedContainerAdmission.java:36-50. The 1.7 shared cache also verifies the complete object
     * while staging it. Hash the compiler's admitted input directly, without a second file read.
     */
    public String fileDigest() throws IOException {
        if (source != null) throw new IOException("Full MXC required for a converted object digest");
        MxcContainerWriter.checkInterrupted();
        byte[] nativeHash = NativeBlake3.computeHash(bytes, 0, bytes.length, true);
        MxcContainerWriter.checkInterrupted();
        if (nativeHash != null) return Md5Utils.toHexString(nativeHash);
        var digest = Blake3.initHash();
        for (int offset = 0; offset < bytes.length; offset += MxcContainerWriter.IO_BLOCK) {
            MxcContainerWriter.checkInterrupted();
            digest.update(bytes, offset, Math.min(MxcContainerWriter.IO_BLOCK, bytes.length - offset));
        }
        MxcContainerWriter.checkInterrupted();
        return Md5Utils.toHexString(digest.doFinalize(32));
    }

    public String containerId() {
        return containerId;
    }

    // ServerAssetTransfers.java:549-561,896-905 and AssetContainerReader.java:149-206. Retain the
    // admitted chunk descriptor, never the entire container, a staging path or a path from the wire.
    public PreviewStore.Embedded thumbnail(Path source) throws IOException {
        Chunk chunk = requireThumbnail();
        int length = inlineFileSize;
        Path file = source.toAbsolutePath()
            .normalize();
        return () -> readThumbnail(file, length, chunk);
    }

    /** ModelFileView.java:332-349. The declaration is optional on converted models. */
    public Chunk requireThumbnail() throws IOException {
        Chunk chunk = chunkInfo("thumb-button");
        MxcModelReader.requireThumbnail(chunk);
        return chunk;
    }

    private static byte[] readThumbnail(Path file, int length, Chunk chunk) throws IOException {
        byte[] image;
        try (var input = StorageFile
            .open("file", StorageFile.Target.MODEL, () -> Files.newByteChannel(file, LinkOption.NOFOLLOW_LINKS))) {
            var channel = input.stream();
            if (channel.size() != length) throw new IOException("MXC source size changed");
            channel.position(chunk.offset());
            image = Channels.newInputStream(channel)
                .readNBytes(chunk.size());
        }
        if (image.length != chunk.size()) throw new IOException("Incomplete MXC thumbnail");
        verify(image, image.length, chunk.hash());
        return MxcModelReader.thumbnailImage(chunk, image);
    }

    public String modelHash() {
        return properties.get(2);
    }

    /** Canonical model identity, including the port's historical raw hash profiles. */
    public String modelId() {
        return hasTextIdentity() ? modelHash()
            : ModelId.fromHash(modelHash())
                .toString();
    }

    public boolean currentSchema() {
        return profile == Profile.CURRENT;
    }

    boolean hasTextIdentity() {
        return profile.textIdentity;
    }

    boolean hasRoamingDeclaration() {
        return profile.roaming;
    }

    boolean supportsPlayerPhysics() {
        return profile.physics;
    }

    public Chunk chunkInfo(String name) throws IOException {
        Chunk chunk = chunks.get(name);
        if (chunk == null) throw new IOException("Missing MXC chunk " + name);
        return chunk;
    }

    /** The verified table retains physical order, including all optional and unknown chunks. */
    public List<Chunk> chunks() {
        return List.copyOf(chunks.values());
    }

    // ManagedContainer.java:245-265. An unchanged packaged file has no writer's list of pieces.
    // Check even unreferenced chunks. Projection reuses these verified payloads and the same budget.
    void verifyStagedChunks() throws IOException {
        for (var chunk : chunks.values()) {
            if ("verification".equals(chunk.name)) continue;
            MxcContainerWriter.checkInterrupted();
            readVerified(chunk, false);
        }
    }

    /** ChunkDataSource.java:111-121. Return the exact stored representation, including any zstd frame. */
    public byte[] storedVerified(String name) throws IOException {
        return storedVerified(chunkInfo(name));
    }

    public byte[] storedVerified(Chunk request) throws IOException {
        var verified = readVerified(match(request), true);
        // The temporary inline zstd frame has no other owner. All cached arrays stay private.
        return source == null && verified.stored != verified.decoded ? verified.stored : verified.stored.clone();
    }

    /**
     * ServerAssetTransfers.java:274-291,1017-1077 and InlineChunkReader.java:34-54. A transfer takes
     * ownership of the stored bytes. Keep temporary decoded data out of this lease's model cache.
     */
    public synchronized byte[] storedForTransfer(Chunk request) throws IOException {
        var chunk = match(request);
        var cached = payloads.get(chunk.name);
        if (cached != null && cached.stored != null) return cached.stored.clone();
        return readFresh(chunk, cached == null).stored;
    }

    /** ServerAssetTransfers.java:1463-1467. Match the requested representation and use only our own offsets. */
    private Chunk match(Chunk request) throws IOException {
        Chunk chunk = chunkInfo(request.name);
        if (chunk != request && (chunk.size != request.size || chunk.decoded != request.decoded
            || !chunk.encoding.equals(request.encoding)
            || !Arrays.equals(chunk.hash, request.hash))) throw new IOException("MXC chunk descriptor mismatch");
        return chunk;
    }

    public boolean has(String name) {
        return chunks.containsKey(name);
    }

    static String blobName(int id) throws IOException {
        if (id == 0) throw new IOException("Invalid MXC blob id");
        return "blob-" + Integer.toUnsignedLong(id);
    }

    public byte[] blob(int id) throws IOException {
        return payload(blobName(id));
    }

    /** The chunk digest covers the encoded ZTX file. Decode shared image blobs once per admitted container. */
    synchronized ZtxImage ztxImage(String name, int width, int height) throws IOException {
        var image = ztxImages.get(name);
        if (image == null) {
            byte[] data = payload(name);
            image = ZtxImage.decode(data, width, height, remaining);
            remaining -= image.rgba().length;
            ztxImages.put(name, image);
        } else if (image.width() != width || image.height() != height) {
            throw new IOException("ZTX metadata mismatch for shared image " + name);
        }
        return image;
    }

    public byte[] payload(String name) throws IOException {
        var verified = readVerified(chunkInfo(name), false);
        return source == null && !"manifest".equals(name) ? verified.decoded : verified.decoded.clone();
    }

    // RemoteChunkWrites.java:24-31 and RemoteModelStore.java:148-173. Validate stored size, decode once
    // and verify the logical bytes before either representation is visible. Failed reads are retryable.
    private synchronized Verified readVerified(Chunk chunk, boolean stored) throws IOException {
        var cached = payloads.get(chunk.name);
        if (cached != null && (!stored || cached.stored != null)) return cached;
        var verified = readFresh(chunk, cached == null);
        if (cached == null) {
            remaining -= logicalSize(chunk);
            // Full inputs already own the stored bytes. Keep only the decoded copy in that case.
            payloads.put(chunk.name, source == null ? new Verified(null, verified.decoded) : verified);
        }
        return verified;
    }

    private Verified readFresh(Chunk chunk, boolean checkBudget) throws IOException {
        if ("verification".equals(chunk.name)) throw new IOException("Missing MXC chunk " + chunk.name);
        if (checkBudget && logicalSize(chunk) > remaining) throw new IOException("MXC exceeds expanded model budget");
        if (source == null || "manifest".equals(chunk.name))
            return decodeStored(chunk, Arrays.copyOfRange(bytes, chunk.offset, chunk.offset + chunk.size));
        return verifyStored(chunk, source.read(chunk));
    }

    public static int logicalSize(Chunk chunk) {
        return "zstd".equals(chunk.encoding) ? chunk.decoded : chunk.size;
    }

    static Verified verifyStored(Chunk chunk, byte[] supplied) throws IOException {
        if (supplied == null) throw new IOException("Unavailable MXC chunk " + chunk.name);
        if (supplied.length != chunk.size) throw new IOException("MXC stored size mismatch for " + chunk.name);
        return decodeStored(chunk, supplied.clone());
    }

    /** Takes ownership of an exact-size private array read from the inline file or GlobalCache. */
    static Verified decodeStored(Chunk chunk, byte[] encoded) throws IOException {
        if (encoded.length != chunk.size) throw new IOException("MXC stored size mismatch for " + chunk.name);
        byte[] data = encoded;
        if ("zstd".equals(chunk.encoding)) {
            try {
                data = ZstdUtil.decompress(data, chunk.decoded);
            } catch (RuntimeException e) {
                throw new IOException("Invalid MXC zstd chunk", e);
            }
            if (data.length != chunk.decoded) throw new IOException("MXC decoded size mismatch");
        }
        verify(data, data.length, chunk.hash);
        return new Verified(encoded, data);
    }

    private static void verify(byte[] bytes, int length, byte[] expected) throws IOException {
        if (!Arrays.equals(ModelHashing.blake3(bytes, 0, length), expected))
            throw new IOException("MXC BLAKE3 verification failed");
    }

    private static int takeByte(ByteBuffer input) throws IOException {
        require(input, 1);
        return input.get() & 255;
    }

    private static int unsignedShort(ByteBuffer input) throws IOException {
        require(input, 2);
        return Short.toUnsignedInt(input.getShort());
    }

    private static String shortString(ByteBuffer input, boolean wide, int patch) throws IOException {
        int length = wide ? unsignedShort(input) : takeByte(input);
        // c0fff0bc used readByte. 3ec70681 and later use an unsigned byte, including 128..255.
        if (!wide && patch == 0 && length > 127) throw new IOException("Invalid legacy MXC short-string length");
        require(input, length);
        byte[] data = new byte[length];
        input.get(data);
        if (wide) return MixelMessage.utf8(data);
        for (byte value : data) if (value <= 0) throw new IOException("MXC short string contains non-ASCII or NUL");
        return new String(data, StandardCharsets.US_ASCII);
    }

    private static String fixed(ByteBuffer input, int length) throws IOException {
        require(input, length);
        byte[] data = new byte[length];
        input.get(data);
        int end = 0;
        while (end < data.length && data[end] != 0) {
            if (data[end] < 0) throw new IOException("MXC fixed string contains non-ASCII bytes");
            end++;
        }
        for (int i = end; i < data.length; i++) {
            if (data[i] != 0) throw new IOException("MXC fixed string contains nonzero padding");
        }
        return new String(data, 0, end, StandardCharsets.US_ASCII);
    }

    private static void require(ByteBuffer input, int length) throws IOException {
        if (length < 0 || input.remaining() < length) throw new IOException("Truncated MXC container");
    }
}
