package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.upload.ModelFileValidator;

import rip.ysm.zstd.ZstdUtil;

/** Upstream AssetContainerReader:43-210 and ChunkDecoding:19-65, adapted to bounded heap input. */
public final class MxcContainer {

    private static final byte[] HEAD = { (byte) 0xef, (byte) 0xbb, (byte) 0xbf, 'Y', 'S', 'G', 'P', '2', '\n', '\n' };

    record Chunk(String name, String encoding, int offset, int size, int decoded, byte[] hash) {}

    private final byte[] bytes;
    private final Map<String, Chunk> chunks = new LinkedHashMap<>();
    private final Map<String, byte[]> payloads = new LinkedHashMap<>();
    private final Map<Integer, String> properties = new LinkedHashMap<>();
    private final boolean currentSchema;
    private long remaining = ModelFileValidator.maxDecompressedBytes();

    public static boolean matches(byte[] bytes) {
        return matchesPrefix(bytes, bytes == null ? 0 : bytes.length);
    }

    /** 短头分流用：{@code length} 可以小于完整魔数，只比较已读到的字节。 */
    public static boolean matchesPrefix(byte[] bytes, int length) {
        if (bytes == null || length < HEAD.length) return false;
        for (int i = 0; i < HEAD.length; i++) if (bytes[i] != HEAD[i]) return false;
        return true;
    }

    public MxcContainer(byte[] bytes) throws IOException {
        if (!matches(bytes) || bytes.length > 128 * 1024 * 1024) throw new IOException("Invalid MXC signature/size");
        this.bytes = bytes;
        ByteBuffer input = ByteBuffer.wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN);
        input.position(HEAD.length);
        int summarySize = 0;
        while (takeByte(input) != 0) if (++summarySize > 16384) throw new IOException("MXC summary too long");
        int headerOffset = input.position();
        int headerSize = unsignedShort(input);
        if (headerSize < 64 || headerSize > input.capacity() - headerOffset) throw new IOException("MXC header size");
        int major = takeByte(input), minor = unsignedShort(input), patch = unsignedShort(input);
        String qualifier = fixed(input, 13);
        if (major != 0 || minor != 1 || patch != 0 && patch != 2 || !"unstable".equals(qualifier))
            throw new IOException("Unsupported MXC container version");
        if (!"mixel/character".equals(fixed(input, 32))) throw new IOException("Unsupported MXC schema");
        int propertyCount = unsignedShort(input), chunkCount = unsignedShort(input);
        require(input, 8);
        int tlvSize = input.getInt(), tableSize = input.getInt();
        if (propertyCount > 32767 || chunkCount == 0 || chunkCount > 32767 || tlvSize < 0 || tableSize < 0)
            throw new IOException("Invalid MXC table counts");
        long tableOffset = (long) headerOffset + headerSize + tlvSize;
        long dataOffset = tableOffset + tableSize;
        if (dataOffset > bytes.length) throw new IOException("MXC table exceeds file");
        input.position(headerOffset + headerSize);
        input.limit((int) tableOffset);
        for (int i = 0; i < propertyCount; i++) {
            int key = unsignedShort(input);
            if (key > 32767 || properties.put(key, shortString(input)) != null)
                throw new IOException("Duplicate MXC property");
        }
        if (input.hasRemaining()) throw new IOException("Trailing MXC properties");
        String schemaVersion = properties.get(0);
        currentSchema = "0.1.2-unstable".equals(schemaVersion);
        if (!currentSchema && !"0.1.1-unstable".equals(schemaVersion))
            throw new IOException("Unsupported model schema: " + schemaVersion);
        if (!properties.containsKey(1) || properties.get(2) == null)
            throw new IOException("Missing model identity/vendor");
        try {
            if (currentSchema) ModelId.parse(properties.get(2));
            else if (!properties.get(2)
                .matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid historic hash");
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid MXC model identity", invalid);
        }
        input.limit((int) dataOffset);
        long offset = dataOffset;
        for (int i = 0; i < chunkCount; i++) {
            String name = shortString(input), encoding = shortString(input);
            require(input, 13 + 32);
            int size = input.getInt(), decoded = input.getInt();
            int flags = input.getInt();
            int shift = takeByte(input);
            byte[] hash = new byte[32];
            input.get(hash);
            if (shift > 8 || size < 0 || "zstd".equals(encoding) && decoded < 0)
                throw new IOException("MXC chunk size/alignment");
            int alignment = 1 << shift;
            long padding = (alignment - offset % alignment) % alignment;
            if (offset + padding > bytes.length) throw new IOException("MXC padding outside file");
            for (long pad = offset; pad < offset + padding; pad++)
                if (bytes[(int) pad] != 0) throw new IOException("Nonzero MXC padding");
            offset += padding;
            if (offset > bytes.length || size > bytes.length - offset) throw new IOException("MXC chunk outside file");
            if (i == 0 && (!"verification".equals(name) || shift != 0
                || decoded != 0
                || flags != 0
                || !Arrays.equals(hash, new byte[32]))) throw new IOException("MXC verification chunk must be first");
            if (chunks.put(name, new Chunk(name, encoding, (int) offset, size, decoded, hash)) != null)
                throw new IOException("Duplicate MXC chunk");
            offset += size;
        }
        if (input.hasRemaining() || offset != bytes.length) throw new IOException("MXC table/trailing data mismatch");
        Chunk verification = chunks.get("verification");
        if (verification.size < 34 || !"BLAKE3".equals(verification.encoding))
            throw new IOException("Unsupported MXC verification");
        ByteBuffer proof = ByteBuffer.wrap(bytes, verification.offset, verification.size)
            .order(ByteOrder.LITTLE_ENDIAN);
        byte[] expected = new byte[32];
        proof.get(expected);
        int signatureLength = unsignedShort(proof);
        if (signatureLength != verification.size - 34) throw new IOException("MXC signature length mismatch");
        verify(Arrays.copyOfRange(bytes, 0, (int) dataOffset), expected);
        Chunk manifest = chunks.get("manifest");
        // Alignment padding belongs to the descriptor, and is permitted before the manifest (AssetContainerReader:130).
        if (manifest == null || chunks.size() < 2
            || !"manifest".equals(
                chunks.keySet()
                    .toArray(new String[0])[1])
            || !manifest.encoding.isEmpty()
            || manifest.decoded != 0) throw new IOException("MXC manifest must be first ordinary direct chunk");
    }

    public String modelHash() {
        return properties.get(2);
    }

    public boolean currentSchema() {
        return currentSchema;
    }

    Chunk chunkInfo(String name) throws IOException {
        Chunk chunk = chunks.get(name);
        if (chunk == null) throw new IOException("Missing MXC chunk " + name);
        return chunk;
    }

    public boolean has(String name) {
        return chunks.containsKey(name);
    }

    public byte[] blob(int id) throws IOException {
        if (id <= 0) throw new IOException("Invalid MXC blob id");
        return payload("blob-" + id);
    }

    public byte[] payload(String name) throws IOException {
        byte[] cached = payloads.get(name);
        if (cached != null) return cached;
        Chunk chunk = chunks.get(name);
        if (chunk == null || "verification".equals(name)) throw new IOException("Missing MXC chunk " + name);
        long logicalSize = "zstd".equals(chunk.encoding) ? chunk.decoded : chunk.size;
        if (logicalSize > remaining) throw new IOException("MXC exceeds expanded model budget");
        byte[] data = Arrays.copyOfRange(bytes, chunk.offset, chunk.offset + chunk.size);
        if ("zstd".equals(chunk.encoding)) {
            try {
                data = ZstdUtil.decompress(data, logicalSize);
            } catch (RuntimeException e) {
                throw new IOException("Invalid MXC zstd chunk", e);
            }
            if (data.length != logicalSize) throw new IOException("MXC decoded size mismatch");
        }
        verify(data, chunk.hash);
        remaining -= logicalSize;
        payloads.put(name, data);
        return data;
    }

    private static void verify(byte[] bytes, byte[] expected) throws IOException {
        if (!Arrays.equals(
            Blake3.initHash()
                .update(bytes)
                .doFinalize(32),
            expected)) throw new IOException("MXC BLAKE3 verification failed");
    }

    private static int takeByte(ByteBuffer input) throws IOException {
        require(input, 1);
        return input.get() & 255;
    }

    private static int unsignedShort(ByteBuffer input) throws IOException {
        require(input, 2);
        return Short.toUnsignedInt(input.getShort());
    }

    private static String shortString(ByteBuffer input) throws IOException {
        int length = unsignedShort(input);
        require(input, length);
        byte[] data = new byte[length];
        input.get(data);
        return MixelMessage.utf8(data);
    }

    private static String fixed(ByteBuffer input, int length) throws IOException {
        require(input, length);
        byte[] data = new byte[length];
        input.get(data);
        int end = 0;
        while (end < data.length && data[end] != 0) end++;
        return new String(data, 0, end, StandardCharsets.UTF_8);
    }

    private static void require(ByteBuffer input, int length) throws IOException {
        if (length < 0 || input.remaining() < length) throw new IOException("Truncated MXC container");
    }
}
