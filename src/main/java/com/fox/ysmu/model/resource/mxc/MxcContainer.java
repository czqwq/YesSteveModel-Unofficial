package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.compatibility.AbiVersion;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.ZtxImage;
import com.fox.ysmu.model.storage.StorageFile;
import com.fox.ysmu.model.upload.ModelFileValidator;
import com.fox.ysmu.util.Md5Utils;

import rip.ysm.zstd.ZstdUtil;

/** Upstream AssetContainerReader:43-210 and ChunkDecoding:19-65, adapted to bounded heap input. */
public final class MxcContainer {

    private static final byte[] HEAD = { (byte) 0xef, (byte) 0xbb, (byte) 0xbf, 'Y', 'S', 'G', 'P', '2', '\n', '\n' };

    record Chunk(String name, String encoding, int offset, int size, int decoded, int flags, int alignmentShift,
        byte[] hash) {}

    private final byte[] bytes;
    private final Map<String, Chunk> chunks = new LinkedHashMap<>();
    private final Map<String, byte[]> payloads = new LinkedHashMap<>();
    private final Map<String, ZtxImage> ztxImages = new LinkedHashMap<>();
    private final Map<Integer, String> properties = new LinkedHashMap<>();
    private final Profile profile;
    private final String containerId;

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
        String wire = major + "." + minor + "." + patch + (qualifier.isEmpty() ? "" : "-" + qualifier);
        if (!"mixel/character".equals(fixed(input, 32))) throw new IOException("Unsupported MXC schema");
        int propertyCount = unsignedShort(input), chunkCount = unsignedShort(input);
        require(input, 8);
        int tlvSize = input.getInt(), tableSize = input.getInt();
        if (propertyCount > 32767 || chunkCount == 0 || chunkCount > 32767 || tlvSize < 0 || tableSize < 0)
            throw new IOException("Invalid MXC table counts");
        long tableOffset = (long) headerOffset + headerSize + tlvSize;
        long dataOffset = tableOffset + tableSize;
        if (dataOffset > bytes.length) throw new IOException("MXC table exceeds file");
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
            if (chunks.put(name, new Chunk(name, encoding, (int) offset, size, decoded, flags, shift, hash)) != null)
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
        // AssetContainerReader.java:229-251. The verified table identifies this revision independently of ModelId.
        this.containerId = Md5Utils.toHexString(expected);
        Chunk manifest = chunks.get("manifest");
        // Alignment padding belongs to the descriptor, and is permitted before the manifest (AssetContainerReader:130).
        if (manifest == null || manifest.size == 0
            || chunks.size() < 2
            || !"manifest".equals(
                chunks.keySet()
                    .toArray(new String[0])[1])
            || !manifest.encoding.isEmpty()
            || manifest.decoded != 0) throw new IOException("MXC manifest must be first ordinary direct chunk");
    }

    public String containerId() {
        return containerId;
    }

    // ServerAssetTransfers.java:549-561,896-905 and AssetContainerReader.java:149-206. Retain the
    // admitted chunk descriptor, never the entire container, a staging path or a path from the wire.
    public PreviewStore.Embedded thumbnail(Path source) throws IOException {
        Chunk chunk = chunkInfo("thumb-button");
        MxcModelReader.requireThumbnail(chunk);
        int length = bytes.length;
        Path file = source.toAbsolutePath()
            .normalize();
        return () -> readThumbnail(file, length, chunk);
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
        verify(image, chunk.hash());
        return MxcModelReader.thumbnailImage(chunk, image);
    }

    public String modelHash() {
        return properties.get(2);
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

    Chunk chunkInfo(String name) throws IOException {
        Chunk chunk = chunks.get(name);
        if (chunk == null) throw new IOException("Missing MXC chunk " + name);
        return chunk;
    }

    /** The verified table retains physical order, including all optional and unknown chunks. */
    List<Chunk> chunks() {
        return List.copyOf(chunks.values());
    }

    byte[] storedVerified(Chunk chunk) throws IOException {
        byte[] verified = payload(chunk.name());
        return "zstd".equals(chunk.encoding())
            ? Arrays.copyOfRange(bytes, chunk.offset(), chunk.offset() + chunk.size())
            : verified;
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
    ZtxImage ztxImage(String name, int width, int height) throws IOException {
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
