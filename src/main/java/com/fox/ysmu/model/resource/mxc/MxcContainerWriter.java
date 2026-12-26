package com.fox.ysmu.model.resource.mxc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.fox.ysmu.Tags;
import com.fox.ysmu.compatibility.AbiVersion;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.storage.ModelHashing;
import com.fox.ysmu.util.Md5Utils;

import rip.ysm.zstd.ZstdCompressor;

/** AssetContainerWriter.java:46-130,161-251, AssetFileWriter.java:52-136 and ModelFileWriter.java:18-97. */
final class MxcContainerWriter {

    private static final int LIMIT = MxcContainer.MAX_FILE_SIZE;
    static final int IO_BLOCK = 64 * 1024;
    private static final int VERIFICATION_BYTES = 34;
    private static final byte[] HEAD = { (byte) 0xef, (byte) 0xbb, (byte) 0xbf, 'Y', 'S', 'G', 'P', '2', 10, 10 };
    private static final byte[] ZEROES = new byte[256];

    private record Piece(String name, String encoding, int decoded, int flags, int shift, byte[] hash,
        ByteBuffer data) {

        private Piece(String name, String encoding, int decoded, int flags, int shift, byte[] hash, byte[] data) {
            this(name, encoding, decoded, flags, shift, hash, ByteBuffer.wrap(data));
        }
    }

    private final String modelId;
    private final byte[] summary;
    private final byte[] properties;
    private final List<Piece> chunks = new ArrayList<>();
    private final Set<String> names = new HashSet<>(Set.of("manifest", "verification"));
    private int nextBlob = 1;
    private long payloadSize;
    private long tableSize = descriptorSize("verification", "BLAKE3") + descriptorSize("manifest", "");

    MxcContainerWriter(String modelId, String name) throws IOException {
        if (!ModelId.isValid(modelId)) throw new IOException("Missing or invalid export model identity");
        this.modelId = modelId;
        if (name.indexOf('\0') >= 0) throw new IOException("NUL in model summary");
        this.summary = name.getBytes(StandardCharsets.UTF_8);
        if (summary.length > 16 * 1024) throw new IOException("Model summary exceeds 16 KiB");
        var props = new ByteArrayOutputStream();
        property(props, 0, AbiVersion.MODEL_SCHEMA);
        property(props, 1, "Yes Steve Model Unofficial(ysmu) v" + Tags.VERSION);
        property(props, 2, modelId);
        property(props, 3, "(unsigned)");
        this.properties = props.toByteArray();
    }

    private static void property(ByteArrayOutputStream output, int key, String value) throws IOException {
        output.write(key);
        output.write(key >>> 8);
        shortString(output, value);
    }

    private static void shortString(ByteArrayOutputStream output, String value) throws IOException {
        byte[] bytes = ascii(value, 255);
        output.write(bytes.length);
        output.write(bytes);
    }

    private static byte[] ascii(String value, int width) throws IOException {
        if (value.length() > width) throw new IOException("MXC descriptor string too long");
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) == 0 || value.charAt(i) > 127) throw new IOException("Invalid MXC descriptor text");
        }
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    int nextBlobId() {
        return nextBlob;
    }

    int addProtoBlob(byte[] data) throws IOException {
        checkInterrupted();
        int id = nextBlob++;
        // AssetContainerWriter.java:87-103. The 1.7 sync codec omits the checksum. MXC needs a full
        // standard frame (including an empty StringData message) and a digest over the logical bytes.
        var encoder = new ZstdCompressor();
        byte[] buffer = new byte[encoder.maxCompressedLength(data.length)];
        int size = encoder.compress(data, 0, data.length, buffer, 0, buffer.length);
        append(
            new Piece(MxcContainer.blobName(id), "zstd", data.length, 0, 0, hash(data), Arrays.copyOf(buffer, size)));
        return id;
    }

    int addImage(String encoding, int dimensions, byte[] data) throws IOException {
        int id = nextBlob++;
        addDirect(MxcContainer.blobName(id), encoding, dimensions, data);
        return id;
    }

    int addDirectBlob(byte[] data) throws IOException {
        int id = nextBlob++;
        addDirect(MxcContainer.blobName(id), "", 0, data);
        return id;
    }

    void addDirect(String name, String encoding, int decoded, byte[] data) throws IOException {
        append(new Piece(name, encoding, decoded, 0, 0, hash(data), data));
    }

    void copyVerified(MxcContainer source, MxcContainer.Chunk chunk) throws IOException {
        addStoredChunk(chunk, ByteBuffer.wrap(source.storedVerified(chunk)));
    }

    /**
     * AssetContainerWriter.java:117-145 shares the verified stored representation. A packaged file has
     * already passed its complete digest check. Borrow its exact ranges until verifyChunks reopens each
     * logical payload from staging (ManagedContainer.java:245-265). Ordinary exports use copyVerified.
     */
    void addStoredChunk(MxcContainer.Chunk chunk, ByteBuffer stored) throws IOException {
        if (stored.remaining() != chunk.size()) throw new IOException("Stored MXC length changed");
        append(
            new Piece(
                chunk.name(),
                chunk.encoding(),
                chunk.decoded(),
                chunk.flags(),
                chunk.alignmentShift(),
                chunk.hash(),
                stored.slice()
                    .asReadOnlyBuffer()));
    }

    private void append(Piece chunk) throws IOException {
        if (chunks.size() + 2 >= Short.MAX_VALUE || !names.add(chunk.name))
            throw new IOException("Duplicate or excess MXC chunk " + chunk.name);
        long size = payloadSize + chunk.data.remaining();
        if (size > LIMIT) throw new IOException("MXC payload exceeds 128 MiB");
        payloadSize = size;
        tableSize += descriptorSize(chunk.name, chunk.encoding);
        chunks.add(chunk);
    }

    private static int descriptorSize(String name, String encoding) {
        return 2 + name.length() + encoding.length() + 3 * Integer.BYTES + 1 + 32;
    }

    /** RawModelAssembler.java:595-633. Raw imports use alignment shift zero for every chunk. */
    long serializedLength(int manifestLength, ByteBuffer[] candidate) throws IOException {
        long size = prefixSize() + VERIFICATION_BYTES + manifestLength + payloadSize;
        for (int index = 0; index < candidate.length; index++)
            size += descriptorSize(MxcContainer.blobName(nextBlob + index), "") + (long) candidate[index].remaining();
        return size;
    }

    private long prefixSize() {
        return HEAD.length + summary.length + 1L + 64 + properties.length + tableSize;
    }

    static byte[] hash(byte[] bytes) {
        return ModelHashing.blake3(bytes);
    }

    void write(Path file, byte[] manifest) throws IOException {
        byte[] prefix = preamble(manifest);
        try (var output = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            write(output, manifest, prefix);
        }
    }

    // ModelParser.java:91-107. Only the path overload owns a channel. The importing catalog
    // reads the staged representation through the same borrowed handle before it publishes.
    String write(FileChannel output, byte[] manifest) throws IOException {
        return write(output, manifest, preamble(manifest));
    }

    private byte[] preamble(byte[] manifest) throws IOException {
        long total = prefixSize() + VERIFICATION_BYTES + manifest.length + payloadSize;
        if (total > LIMIT) throw new IOException("MXC container exceeds 128 MiB");
        var table = new ByteArrayOutputStream((int) tableSize);
        describe(table, new Piece("verification", "BLAKE3", 0, 0, 0, new byte[32], new byte[VERIFICATION_BYTES]));
        describe(table, new Piece("manifest", "", 0, 0, 0, hash(manifest), manifest));
        for (var chunk : chunks) describe(table, chunk);
        if (table.size() != tableSize) throw new IOException("MXC descriptor length mismatch");

        String[] parts = AbiVersion.CONTAINER.split("-", 2);
        String[] version = parts[0].split("\\.");
        var preamble = ByteBuffer.allocate((int) prefixSize())
            .order(ByteOrder.LITTLE_ENDIAN);
        preamble.put(HEAD)
            .put(summary)
            .put((byte) 0);
        preamble.putShort((short) 64)
            .put(Byte.parseByte(version[0]))
            .putShort(Short.parseShort(version[1]))
            .putShort(Short.parseShort(version[2]));
        preamble.put(Arrays.copyOf(ascii(parts.length > 1 ? parts[1] : "", 13), 13));
        preamble.put(Arrays.copyOf(ascii("mixel/character", 32), 32));
        preamble.putShort((short) 4)
            .putShort((short) (chunks.size() + 2));
        preamble.putInt(properties.length)
            .putInt(table.size())
            .put(properties)
            .put(table.toByteArray());

        return preamble.array();
    }

    private String write(FileChannel output, byte[] manifest, byte[] prefix) throws IOException {
        byte[] digest = hash(prefix);
        writeFully(output, prefix, prefix.length);
        writeFully(output, digest, digest.length);
        writeFully(output, ZEROES, 2);
        writeFully(output, manifest, manifest.length);
        long offset = prefix.length + VERIFICATION_BYTES + manifest.length;
        for (var chunk : chunks) {
            int padding = (int) (-offset & ((1 << chunk.shift) - 1));
            offset += padding + (long) chunk.data.remaining();
            if (offset > LIMIT) throw new IOException("Aligned MXC container exceeds 128 MiB");
            if (padding != 0) writeFully(output, ZEROES, padding);
            writeFully(output, chunk.data.duplicate());
        }
        return Md5Utils.toHexString(digest);
    }

    // Bound the JDK's temporary direct buffers even when a single texture fills the file budget.
    static void writeFully(FileChannel output, byte[] data, int length) throws IOException {
        writeFully(output, ByteBuffer.wrap(data, 0, length));
    }

    private static void writeFully(FileChannel output, ByteBuffer buffer) throws IOException {
        int end = buffer.limit();
        while (buffer.position() < end) {
            checkInterrupted();
            buffer.limit(Math.min(end, buffer.position() + IO_BLOCK));
            if (output.write(buffer) <= 0) throw new IOException("Unable to write staged MXC");
        }
    }

    static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread()
            .isInterrupted()) throw new InterruptedIOException("MXC assembly cancelled");
    }

    private static void describe(ByteArrayOutputStream out, Piece piece) throws IOException {
        shortString(out, piece.name);
        shortString(out, piece.encoding);
        var sizes = ByteBuffer.allocate(13)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(piece.data.remaining())
            .putInt(piece.decoded)
            .putInt(piece.flags)
            .put((byte) piece.shift);
        out.write(sizes.array());
        out.write(piece.hash);
    }

    // ManagedContainer.java:245-265. Verify each stored chunk and its logical payload, even when
    // the model reader would not need to follow that reference. Reuse its decoded bytes on projection.
    void verifyChunks(MxcContainer staged, byte[] manifest) throws IOException {
        if (!staged.currentSchema() || !staged.modelHash()
            .equals(modelId)
            || staged.chunks()
                .size() != chunks.size() + 2
            || !Arrays.equals(staged.payload("manifest"), manifest))
            throw new IOException("Staged MXC manifest or identity changed");
        for (var expected : chunks) {
            checkInterrupted();
            var actual = staged.chunkInfo(expected.name);
            if (!expected.encoding.equals(actual.encoding()) || expected.decoded != actual.decoded()
                || expected.flags != actual.flags()
                || expected.shift != actual.alignmentShift()
                || !Arrays.equals(expected.hash, actual.hash()))
                throw new IOException("Staged MXC chunk descriptor changed: " + expected.name);
            byte[] stored = "zstd".equals(actual.encoding()) ? staged.storedVerified(actual)
                : staged.payload(expected.name);
            if (!expected.data.equals(ByteBuffer.wrap(stored)))
                throw new IOException("Staged MXC chunk changed: " + expected.name);
        }
    }

    void verify(MxcContainer staged, byte[] manifest) throws IOException {
        verifyChunks(staged, manifest);
        // Opens the embedded preview, validates full sound content, physics and the MAIN program inventory.
        var model = MxcModelReader.read(staged);
        if (model.previewImage == null || !modelId.equals(model.properties.stableModelId))
            throw new IOException("Export changed the model identity or lost its thumbnail");
    }
}
