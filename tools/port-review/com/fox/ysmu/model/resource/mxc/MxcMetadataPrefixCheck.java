package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.apache.commons.codec.digest.Blake3;

import rip.ysm.zstd.ZstdCompressor;

/** Container-level checks for ModelFileView.java:250-277 and RemoteChunkWrites.java:24-31. */
public final class MxcMetadataPrefixCheck {

    private static final String MODEL = "Tester/Character@1.2.3";
    private static final byte[] DIRECT = { 1, 4, 9, 16 };
    private static final byte[] DECODED = "target-only".repeat(50).getBytes(StandardCharsets.US_ASCII);

    private MxcMetadataPrefixCheck() {}

    public static void main(String[] args) throws Exception {
        var fixture = fixture(false, false);
        var full = new MxcContainer(fixture.file);
        byte[] prefix = full.metadataPrefix();
        var manifest = full.chunkInfo("manifest");
        check(prefix.length == manifest.offset() + manifest.size(), "precise prefix boundary");
        check(Arrays.equals(prefix, Arrays.copyOf(fixture.file, prefix.length)), "exact prefix bytes");
        check(full.containerId().length() == 64 && MODEL.equals(full.modelId()), "canonical identity");
        check(full.expectedInlineFileSize() == fixture.file.length, "inline file size");
        check(full.chunkInfo("blob-1").offset() > prefix.length, "alignment after manifest");
        check(full.chunkInfo("verification").offset() + 34 < manifest.offset(), "alignment before manifest");
        exerciseSource(full, prefix);
        exerciseTransfer(full, prefix);
        exerciseReplacementCatalog();
        rejectCorruption(fixture, full, prefix);
        exerciseStream(fixture.file);
        exerciseStream(fixture(false, false, Layout.LARGE_PAYLOAD).file);
        byte[] large = directFixture();
        exerciseStream(large);
        rejectStreamChanges(large);
        byte[] historical = fixture(true, false).file;
        exerciseStream(historical);
        var old = new MxcContainer(historical);
        check(old.modelHash().equals("42".repeat(32)), "historical raw property");
        check(old.modelId().equals("hash:" + old.modelHash()), "historical canonical identity");
        var legacy = open(old, old.metadataPrefix(), old::storedVerified);
        check(Arrays.equals(DECODED, legacy.blob(2)), "historical prefix with current chunk API");
        reject(() -> MxcContainer.fromMetadataPrefix(old.metadataPrefix(), old.modelHash(), old.containerId(), c -> null),
            "uncanonical historical identity");
        System.out.println("MXC_METADATA_PREFIX_RESULT prefix=pass source=pass identity=pass integrity=pass legacy=pass stream=pass");
    }

    private static void exerciseStream(byte[] file) throws IOException {
        var complete = new MxcContainer(file);
        var observed = stream(file, file.length);
        check(complete.modelId().equals(observed.modelId()) && complete.containerId().equals(observed.containerId()),
            "streamed identity");
        check(Arrays.equals(complete.metadataPrefix(), observed.metadataPrefix()), "streamed prefix ownership");
        check(complete.chunks().equals(observed.chunks()) && observed.expectedInlineFileSize() == file.length,
            "streamed chunk layout");
        reject(() -> observed.blob(1), "ordinary payload retained by the metadata reader");
    }

    private static void rejectStreamChanges(byte[] file) throws IOException {
        var full = new MxcContainer(file);
        var proof = full.chunkInfo("verification");
        var manifest = full.chunkInfo("manifest");
        var first = full.chunkInfo("blob-1");
        var second = full.chunkInfo("blob-2");
        check(proof.offset() > 65536 && manifest.size() > 65536 && first.size() > 2 * 65536,
            "table, manifest and payload each require more than the first block");
        check(proof.offset() + proof.size() < manifest.offset() && full.metadataPrefixLength() < first.offset()
            && first.offset() + first.size() < second.offset(), "distinct alignment gaps");
        for (int position : new int[] { proof.offset(), manifest.offset() - 1, manifest.offset(),
            full.metadataPrefixLength(), second.offset() - 1 }) {
            byte[] changed = file.clone();
            changed[position] ^= 1;
            reject(() -> stream(changed, changed.length), "corrupted proof, manifest or padding at " + position);
        }
        byte[] mismatch = fixture(false, true).file;
        reject(() -> stream(mismatch, mismatch.length), "streamed manifest identity mismatch");
        reject(() -> stream(Arrays.copyOf(file, 65537), file.length), "short table at unchanged size");
        reject(() -> stream(Arrays.copyOf(file, manifest.offset() + 1), file.length), "short manifest at unchanged size");
        reject(() -> stream(Arrays.copyOf(file, file.length - 1), file.length), "short source at unchanged size");
        reject(() -> stream(Arrays.copyOf(file, file.length + 1), file.length), "extra byte at unchanged size");
        reject(() -> stream(Arrays.copyOf(file, file.length + 1), file.length + 1), "trailing byte outside the table");
    }

    // ManagedContainer.java:172-186,302-325. Model a single forward read with short read() results.
    // Keep size() independent of EOF so truncation and growth cannot hide behind an attribute check.
    private static MxcContainer stream(byte[] bytes, int size) throws IOException {
        var data = ByteBuffer.wrap(bytes);
        var first = ByteBuffer.allocate(65536);
        first.put(bytes, 0, Math.min(first.capacity(), size));
        data.position(first.position());
        var channel = new SeekableByteChannel() {
            @Override
            public int read(ByteBuffer target) {
                check(target.remaining() <= first.capacity(), "unbounded stream read");
                if (!data.hasRemaining()) return -1;
                int count = Math.min(997, Math.min(target.remaining(), data.remaining()));
                target.put(bytes, data.position(), count);
                data.position(data.position() + count);
                return count;
            }

            @Override
            public long size() { return size; }

            @Override
            public long position() { return data.position(); }

            @Override
            public SeekableByteChannel position(long offset) { throw new AssertionError("Unexpected seek"); }

            @Override
            public int write(ByteBuffer source) { throw new AssertionError("Unexpected write"); }

            @Override
            public SeekableByteChannel truncate(long length) { throw new AssertionError("Unexpected truncate"); }

            @Override
            public boolean isOpen() { return true; }

            @Override
            public void close() { throw new AssertionError("Reader closed the caller's channel"); }
        };
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var metadata = MxcContainer.readInlineMetadata(channel, size, first, digest);
            Arrays.fill(first.array(), (byte) 0);
            check(!data.hasRemaining() && Arrays.equals(digest.digest(), digest.digest(bytes)),
                "entire source hashed once in file order");
            return metadata;
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void exerciseSource(MxcContainer full, byte[] prefix) throws IOException {
        var reads = new ArrayList<String>();
        byte[] supplied = DIRECT.clone();
        byte[] borrowed = prefix.clone();
        var remote = open(full, borrowed, chunk -> {
            reads.add(chunk.name());
            return chunk.name().equals("blob-1") ? supplied : full.storedVerified(chunk);
        });
        Arrays.fill(borrowed, (byte) 0);
        check(remote.expectedInlineFileSize() == full.expectedInlineFileSize(), "remote file size");
        check(Arrays.equals(remote.metadataPrefix(), prefix), "prefix ownership");
        check(Arrays.equals(remote.payload("manifest"), full.payload("manifest")), "resident manifest");
        byte[] original = remote.payload("manifest");
        remote.payload("manifest")[0] ^= 1;
        full.payload("manifest")[0] ^= 1;
        var prepared = remote.withVerified(Map.of());
        check(Arrays.equals(prepared.payload("manifest"), original) && Arrays.equals(full.payload("manifest"), original),
            "manifest payloads cannot alter a verified prefix");
        // This fixture deliberately has identity only. A failed full lookup must leave the prefix usable.
        reject(remote::manifestView, "missing player");
        reject(prepared::manifestView, "missing player in a prepared view");
        reject(remote::manifestView, "incomplete manifest never published");
        check(remote.chunks().size() == 4 && remote.has("blob-1"), "declarations available without reads");
        check(remote.chunks().equals(full.chunks()) && remote.chunks().hashCode() == full.chunks().hashCode(),
            "independently parsed descriptors compare by value");
        byte[] hash = remote.chunkInfo("blob-1").hash();
        hash[0] ^= 1;
        var foreign = new MxcContainer.Chunk("blob-1", "", 0, DIRECT.length, 0, 0, 0, hash);
        reject(() -> remote.storedVerified(foreign), "unmatched descriptor");
        var relocated = new MxcContainer.Chunk("blob-1", "", 0, DIRECT.length, 0, 0, 0, hash(DIRECT));
        check(Arrays.equals(full.storedVerified(relocated), DIRECT), "caller offset is not used");
        reject(() -> remote.storedVerified("verification"), "proof is not an ordinary chunk");
        reject(() -> remote.chunkInfo("missing"), "undeclared chunk");
        check(reads.isEmpty(), "metadata never queries the source");
        check(Arrays.equals(remote.blob(2), DECODED), "zstd logical bytes");
        check(Arrays.equals(remote.storedVerified("blob-2"), full.storedVerified("blob-2")), "original zstd frame");
        check(reads.equals(List.of("blob-2")), "only the requested chunk read");
        byte[] stored = remote.storedVerified("blob-1");
        stored[0] ^= 1;
        supplied[0] ^= 1;
        remote.blob(1)[0] ^= 1;
        check(Arrays.equals(remote.storedVerified("blob-1"), DIRECT), "verified bytes cannot be mutated");
        check(reads.equals(List.of("blob-2", "blob-1")), "one read per verified chunk");

        var attempts = new ArrayList<String>();
        var retried = open(full, prefix, chunk -> {
            attempts.add(chunk.name());
            return switch (attempts.size()) {
                case 1 -> null;
                case 2 -> new byte[chunk.size() - 1];
                case 3 -> new byte[chunk.size()];
                default -> full.storedVerified(chunk.name());
            };
        });
        reject(() -> retried.blob(1), "absent source data");
        reject(() -> retried.blob(1), "wrong stored size");
        reject(() -> retried.storedVerified("blob-1"), "invalid content digest");
        check(Arrays.equals(retried.blob(1), DIRECT), "failed reads do not occupy cache");
        reject(() -> open(full, prefix, c -> new byte[c.size()]).storedVerified("blob-2"), "malformed zstd");
    }

    private static void exerciseTransfer(MxcContainer full, byte[] prefix) throws IOException {
        var direct = full.chunkInfo("blob-1");
        var compressed = full.chunkInfo("blob-2");
        byte[] supplied = DIRECT.clone();
        byte[] frame = full.storedVerified(compressed);
        var reads = new ArrayList<String>();
        var remote = open(full, prefix, chunk -> {
            reads.add(chunk.name());
            return chunk.equals(direct) ? supplied : frame;
        });
        var manifest = remote.chunkInfo("manifest");
        remote.storedForTransfer(manifest)[0] ^= 1;
        check(Arrays.equals(remote.payload("manifest"), full.payload("manifest")), "resident manifest is private");
        reject(() -> remote.storedForTransfer(remote.chunkInfo("verification")), "proof transfer");
        reject(() -> remote.storedForTransfer(new MxcContainer.Chunk(direct.name(), direct.encoding(), 0, direct.size(),
            direct.decoded(), 0, 0, new byte[32])), "mismatched transfer identity");
        check(reads.isEmpty(), "proof and mismatched descriptors never reach source");
        remote.storedForTransfer(direct)[0] ^= 1;
        remote.storedForTransfer(compressed)[0] ^= 1;
        check(Arrays.equals(supplied, DIRECT) && Arrays.equals(frame, full.storedVerified(compressed)),
            "transfer owns both direct and compressed bytes");
        supplied[0] ^= 1;
        frame[0] ^= 1;
        reject(() -> remote.storedForTransfer(direct), "direct data changed between transfers");
        reject(() -> remote.storedForTransfer(compressed), "zstd data changed between transfers");
        check(reads.equals(List.of("blob-1", "blob-2", "blob-1", "blob-2")), "no transfer bytes retained");
        frame[0] ^= 1;
        check(Arrays.equals(remote.blob(2), DECODED), "model consumer reads and retains its own decoded data");
        remote.storedForTransfer(compressed)[0] ^= 1;
        check(Arrays.equals(remote.storedVerified(compressed), frame) && reads.size() == 5,
            "transfer cannot modify previously cached payload");
    }

    private static void rejectCorruption(Fixture fixture, MxcContainer full, byte[] prefix) throws IOException {
        MxcChunkSource unused = chunk -> { throw new AssertionError("source read during metadata validation"); };
        reject(() -> new MxcContainer(prefix), "prefix cannot enter the complete-file path");
        reject(() -> open(full, fixture.file, unused), "whole file cannot enter prefix path");
        reject(() -> open(full, Arrays.copyOf(prefix, prefix.length - 1), unused), "truncated manifest");
        reject(() -> open(full, Arrays.copyOf(prefix, prefix.length + 1), unused), "padding after manifest");
        reject(() -> MxcContainer.fromMetadataPrefix(prefix, "Other/Model", full.containerId(), unused), "foreign model");
        reject(() -> MxcContainer.fromMetadataPrefix(prefix, MODEL, "00".repeat(32), unused), "foreign revision");
        reject(() -> MxcContainer.fromMetadataPrefix(prefix, MODEL, full.containerId().substring(2), unused), "short id");
        reject(() -> new MxcContainer(fixture(false, true).file).metadataPrefix(), "wrong manifest identity");
        byte[] damaged = prefix.clone();
        damaged[damaged.length - 1] ^= 1;
        reject(() -> open(full, damaged, unused), "corrupted manifest");
        byte[] badProof = prefix.clone();
        badProof[full.chunkInfo("verification").offset()] ^= 1;
        reject(() -> open(full, badProof, unused), "corrupted preamble hash");
        byte[] padded = prefix.clone();
        padded[full.chunkInfo("manifest").offset() - 1] = 1;
        reject(() -> open(full, padded, unused), "nonzero manifest padding");
        byte[] tail = fixture.file.clone();
        tail[prefix.length] = 1;
        reject(() -> new MxcContainer(tail), "nonzero asset padding in full file");
        byte[] oversized = prefix.clone();
        ByteBuffer.wrap(oversized).order(ByteOrder.LITTLE_ENDIAN).putInt(fixture.sizeIndex, 128 * 1024 * 1024);
        int proof = full.chunkInfo("verification").offset();
        byte[] digest = hash(Arrays.copyOf(oversized, proof));
        System.arraycopy(digest, 0, oversized, proof, digest.length);
        reject(() -> MxcContainer.fromMetadataPrefix(oversized, MODEL, HexFormat.of().formatHex(digest), unused),
            "oversized detached file");
    }

    private static MxcContainer open(MxcContainer full, byte[] prefix, MxcChunkSource source) throws IOException {
        return MxcContainer.fromMetadataPrefix(prefix, full.modelId(), full.containerId(), source);
    }

    private record Fixture(byte[] file, int sizeIndex) {}

    // ClientCatalogProjection.java:79-91. Matching never needs the definition or texture contents.
    private static void exerciseReplacementCatalog() throws IOException {
        var source = new MxcContainer(fixture(false, false, Layout.REPLACEMENTS).file);
        var metadata = open(source, source.metadataPrefix(), chunk -> {
            throw new AssertionError("Replacement lookup read " + chunk.name());
        });
        var catalog = MxcModelReader.readCatalog(metadata);
        check(List.copyOf(catalog.projectiles.keySet()).equals(List.of("arrow", "egg"))
            && List.copyOf(catalog.vehicles.keySet()).equals(List.of("boat")),
            "declarations without a texture or a nonblank match cannot request a target");
        var arrow = catalog.projectiles.get("arrow");
        check(Arrays.equals(arrow.matchIds, new String[] { "other:arrow", "minecraft:arrow" })
            && Arrays.equals(catalog.vehicles.get("boat").matchIds, new String[] { "#minecraft:boat" })
            && arrow.model == null && arrow.textures.isEmpty() && arrow.animationFiles.isEmpty()
            && catalog.vehicles.get("boat").model == null && catalog.vehicles.get("boat").textures.isEmpty(),
            "a metadata prefix contains ordered replacement declarations without stand-in assets");
    }

    private enum Layout { SMALL, LARGE_PAYLOAD, LARGE_PREFIX, UNILLUSTRATED, REPLACEMENTS }

    /** A catalog prefix and a multi-block ordinary payload for the independent v5 fingerprint check. */
    public static byte[] directFixture() {
        return fixture(false, false, Layout.LARGE_PREFIX).file;
    }

    /** A converted player target can omit thumb-button and still expose its ordinary payloads. */
    public static byte[] unillustratedFixture() {
        return fixture(false, false, Layout.UNILLUSTRATED).file;
    }

    // Independent minimal envelope for the container layer. AssetContainerWriter.java:161-251.
    private static Fixture fixture(boolean old, boolean mismatch) {
        return fixture(old, mismatch, Layout.SMALL);
    }

    private static Fixture fixture(boolean old, boolean mismatch, Layout layout) {
        boolean large = layout == Layout.LARGE_PREFIX || layout == Layout.LARGE_PAYLOAD;
        String identity = old ? "42".repeat(32) : MODEL;
        byte[] declared = (mismatch ? "Other/Character" : identity).getBytes(StandardCharsets.US_ASCII);
        if (old) {
            declared = new byte[32];
            Arrays.fill(declared, (byte) 0x42);
        }
        var message = new MxcProto().message(3, new MxcProto().message(2, new MxcProto().bytes(1, declared)));
        if (layout == Layout.UNILLUSTRATED || layout == Layout.REPLACEMENTS) {
            // ModelFileView.java:119-165. This metadata-only fixture needs separate definition and image roles.
            var image = new MxcProto().number(1, 1).text(2, "PNG").number(3, 1).number(4, 1).number(5, 1);
            var texture = new MxcProto().text(1, "default").message(2, new MxcProto().message(1, image));
            message.message(1, new MxcProto().text(1, "player").number(2, 1).number(4, 2).message(5, texture));
            if (layout == Layout.REPLACEMENTS) {
                message.message(1, new MxcProto().text(1, "untextured").number(2, 3)
                    .text(3, "minecraft:arrow").number(4, 2));
                message.message(1, new MxcProto().text(1, "arrow").number(2, 3).text(3, "other:arrow")
                    .text(3, "minecraft:arrow").number(4, 2).message(5, texture));
                message.message(1, new MxcProto().text(1, "unmatched").number(2, 4).number(4, 2).message(5, texture));
                message.message(1, new MxcProto().text(1, "blank").number(2, 4).text(3, "  ")
                    .number(4, 2).message(5, texture));
                message.message(1, new MxcProto().text(1, "boat").number(2, 4).text(3, "#minecraft:boat")
                    .number(4, 2).message(5, texture));
                message.message(1, new MxcProto().text(1, "egg").number(2, 3).text(3, "minecraft:egg")
                    .number(4, 2).message(5, texture));
            }
        }
        if (layout == Layout.LARGE_PREFIX) message.bytes(9, new byte[70000]);
        byte[] manifest = message.encode();
        byte[] direct = large ? new byte[190007] : DIRECT;
        if (large) {
            for (int i = 0; i < direct.length; i++) direct[i] = (byte) (i * 13);
        }
        var encoder = new ZstdCompressor();
        var encoded = new byte[encoder.maxCompressedLength(DECODED.length)];
        int size = encoder.compress(DECODED, 0, DECODED.length, encoded, 0, encoded.length);
        int header = layout == Layout.LARGE_PREFIX ? 65535 : 64;
        var data = ByteBuffer.allocate(4096 + header + direct.length + manifest.length).order(ByteOrder.LITTLE_ENDIAN);
        data.put(new byte[] { (byte) 239, (byte) 187, (byte) 191, 'Y', 'S', 'G', 'P', '2', 10, 10, 0 });
        int headerOffset = data.position();
        data.putShort((short) header).put((byte) 0).putShort((short) 1).putShort((short) (old ? 0 : 2));
        data.put(Arrays.copyOf("unstable".getBytes(StandardCharsets.US_ASCII), 13));
        data.put(Arrays.copyOf("mixel/character".getBytes(StandardCharsets.US_ASCII), 32));
        data.putShort((short) 3).putShort((short) (large ? 5 : 4));
        int lengths = data.position();
        data.putLong(0);
        int properties = headerOffset + header;
        data.position(properties);
        put(data.putShort((short) 0), old ? "0.1.1-unstable" : "0.1.3-unstable");
        put(data.putShort((short) 1), "test");
        put(data.putShort((short) 2), identity);
        int table = data.position();
        entry(data, "verification", "BLAKE3", 34, 0, 0, new byte[32]);
        entry(data, "manifest", "", manifest.length, 0, 8, hash(manifest));
        int sizeIndex = entry(data, "blob-1", "", direct.length, 0, 8, hash(direct));
        entry(data, "blob-2", "zstd", size, DECODED.length, large ? 8 : 0, hash(DECODED));
        if (large) entry(data, "thumb-button", "png", DIRECT.length, 0x10001, 0, hash(DIRECT));
        data.putInt(lengths, table - properties).putInt(lengths + 4, data.position() - table);
        data.put(hash(Arrays.copyOf(data.array(), data.position()))).putShort((short) 0);
        data.position((data.position() + 255) & ~255).put(manifest);
        data.position((data.position() + 255) & ~255).put(direct);
        if (large) data.position((data.position() + 255) & ~255);
        data.put(encoded, 0, size);
        if (large) data.put(DIRECT);
        return new Fixture(Arrays.copyOf(data.array(), data.position()), sizeIndex);
    }

    private static int entry(ByteBuffer data, String name, String encoding, int size, int decoded, int shift, byte[] hash) {
        put(data, name);
        put(data, encoding);
        int index = data.position();
        data.putInt(size).putInt(decoded).putInt(0).put((byte) shift).put(hash);
        return index;
    }

    private static void put(ByteBuffer data, String value) {
        data.put((byte) value.length()).put(value.getBytes(StandardCharsets.US_ASCII));
    }

    private static byte[] hash(byte[] bytes) {
        return Blake3.initHash().update(bytes).doFinalize(32);
    }

    @FunctionalInterface
    private interface Read {
        void run() throws IOException;
    }

    private static void reject(Read action, String label) {
        try {
            action.run();
            throw new AssertionError("Accepted " + label);
        } catch (IOException expected) {
            // Expected rejection.
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
