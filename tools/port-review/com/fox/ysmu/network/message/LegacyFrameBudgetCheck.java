package com.fox.ysmu.network.message;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.SPARSE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.CatalogRoot;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.network.message.SyncModelFiles.Handler.LegacyFrames;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import io.netty.buffer.Unpooled;

/** Exercise the dispatcher cursor with real files and Forge packet encoding, without a running game. */
final class LegacyFrameBudgetCheck {

    private static final String BIG = "1".repeat(32);
    private static final String SMALL = "2".repeat(32);
    private static final String NEXT = "3".repeat(32);

    static void check(Path base) throws Exception {
        var root = Files.createTempDirectory(base, "legacy-frames-");
        try {
            addresses(root);
            fragmentLimit(root);
            changedWatermark(root);
            System.out.println("PASS legacy dispatch frame sizes, record budgets, retries and per-file recovery");
        } finally {
            for (String id : List.of(BIG, SMALL, NEXT)) Files.deleteIfExists(root.resolve(id));
            Files.delete(root);
        }
    }

    private static void addresses(Path root) throws Exception {
        var sent = new ArrayList<IMessage>();
        var location = new CatalogLocation(CatalogRoot.GLOBAL, "模型".repeat(24));
        var invalid = new LegacyCatalogEntry(NEXT, new CatalogLocation(CatalogRoot.GLOBAL, "x".repeat(16384)));
        var addressed = new LegacyCatalogEntry(SMALL, location);
        var compact = new LegacyCatalogEntry(NEXT, null);
        byte[] data = new byte[80];
        for (int i = 0; i < data.length; i++) data[i] = (byte) i;
        byte[] small = Arrays.copyOf(data, 40);
        Files.write(root.resolve(SMALL), data);
        Files.write(root.resolve(NEXT), small);
        var hits = List.of(invalid, addressed, addressed, compact);
        var files = List.of(invalid, addressed, addressed, new LegacyCatalogEntry(SMALL, null), compact);
        try (var frames = new LegacyFrames(root, sent::add, hits, files)) {
            submit(frames, sent, 65536, new RequestLoadModel(SMALL, location));
            submit(frames, sent, 80, new RequestLoadModel(NEXT));
            var direct = new SendModelFile(data, location);
            int exact = wire(direct).length + 1;
            var pending = frames.buildFragment(65536);
            require(pending != null && pending.bytes() == exact, "unencodable file address must be skipped");
            submit(frames, sent, exact, direct);

            // One byte short switches to the longer chunk header. Each address has a two-byte UTF-8 length.
            int high = exact - 1;
            int first = high - wire(new SendModelFileChunk(SMALL, data.length, 0, new byte[1], location)).length;
            var prefix = Arrays.copyOf(data, first);
            var suffix = Arrays.copyOfRange(data, first, data.length);
            submit(frames, sent, high, new SendModelFileChunk(SMALL, data.length, 0, prefix, location));
            submit(frames, sent, 65536, new SendModelFileChunk(SMALL, data.length, first, suffix, location));

            // A channel too small even for the chunk header still fits the next file as a direct packet.
            submit(frames, sent, 46, new SendModelFile(small));
            require(frames.buildFragment(65536) == null, "unexpected frame after short-header case");
        }
    }

    private static void fragmentLimit(Path root) throws Exception {
        int size = ServerModelInfo.MAX_CACHE_FILE_BYTES;
        var sent = new ArrayList<IMessage>();
        var files = List.of(new LegacyCatalogEntry(BIG, null), new LegacyCatalogEntry(NEXT, null));
        var small = new SendModelFile(Files.readAllBytes(root.resolve(NEXT)));
        try (var file = Files.newByteChannel(root.resolve(BIG), CREATE_NEW, WRITE, SPARSE)) {
            file.position(size);
            file.write(ByteBuffer.allocate(1));
        }
        try (var frames = new LegacyFrames(root, sent::add, List.of(), files)) {
            submit(frames, sent, 65536, small);
        }
        try (var file = Files.newByteChannel(root.resolve(BIG), WRITE)) {
            file.truncate(size);
        }
        try (var frames = new LegacyFrames(root, sent::add, List.of(), files)) {
            // At 8 KiB per frame a 128 MiB resource exceeds the record cap after header deductions.
            submit(frames, sent, 8192, small);
            require(frames.buildFragment(8192) == null, "unsendable file leaked a partial transfer");
        }
        try (var frames = new LegacyFrames(root, sent::add, List.of(), files)) {
            int capacity = size / SendModelFileChunk.MAX_FRAGMENT_RECORDS;
            int high = capacity + 47;
            // The product at full chunk capacity exceeds int range. An unsubmitted frame consumes no records.
            var wide = frames.buildFragment(1024 * 1024);
            require(wide != null && wide.bytes() == 47 + SendModelFileChunk.MAX_CHUNK_BYTES, "chunk cap");
            require(frames.buildFragment(high) != null && sent.isEmpty(), "retry at exact record boundary");
            submit(frames, sent, high, new SendModelFileChunk(BIG, size, 0, new byte[capacity]));
            submit(frames, sent, high, new SendModelFileChunk(BIG, size, capacity, new byte[capacity]));
        }
    }

    private static void changedWatermark(Path root) throws Exception {
        int records = SendModelFileChunk.MAX_FRAGMENT_RECORDS;
        Files.write(root.resolve(SMALL), new byte[records + 2]);
        Files.write(root.resolve(NEXT), new byte[records]);
        var sent = new ArrayList<IMessage>();
        var files = List.of(new LegacyCatalogEntry(SMALL, null), new LegacyCatalogEntry(NEXT, null));
        try (var frames = new LegacyFrames(root, sent::add, List.of(), files)) {
            submit(frames, sent, 49, new SendModelFileChunk(SMALL, records + 2, 0, new byte[2]));
            // 16,384 bytes remain but only 16,383 one-byte records are left. The next file gets all 16,384.
            submit(frames, sent, 48, new SendModelFileChunk(NEXT, records, 0, new byte[1]));
            for (int i = 1; i < records - 1; i++) {
                var part = frames.buildFragment(48);
                require(part != null && part.bytes() == 48 && part.submission().submit(), "record budget exhausted");
                require(sent.size() == 1 && sent.remove(0) instanceof SendModelFileChunk, "expected one chunk");
            }
            submit(frames, sent, 48, new SendModelFileChunk(NEXT, records, records - 1, new byte[1]));
            require(frames.buildFragment(48) == null, "exact record limit should finish the file");
        }
    }

    private static void submit(LegacyFrames frames, List<IMessage> sent, int high, IMessage expected) throws Exception {
        var frame = frames.buildFragment(high);
        require(frame != null && frame.bytes() <= high && sent.isEmpty(), "missing or over-budget frame");
        require(frame.submission().submit() && sent.size() == 1, "submission must emit exactly one packet");
        var packet = sent.remove(0);
        byte[] actual = wire(packet);
        require(frame.bytes() == actual.length + 1, "frame must account for the FML discriminator");
        require(packet.getClass() == expected.getClass() && Arrays.equals(actual, wire(expected)), "wrong packet");
    }

    private static byte[] wire(IMessage packet) {
        var bytes = Unpooled.buffer();
        try {
            packet.toBytes(bytes);
            byte[] result = new byte[bytes.readableBytes()];
            bytes.readBytes(result);
            return result;
        } finally {
            bytes.release();
        }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
