package com.fox.ysmu.model.preview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.fox.ysmu.client.preview.PreviewCardCheck;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.network.message.PreviewPacket;
import com.fox.ysmu.network.message.PreviewPacket.Assembly;
import com.fox.ysmu.network.message.PreviewPacket.Clientbound;
import com.fox.ysmu.network.message.PreviewPacket.Frame;
import com.fox.ysmu.network.message.PreviewPacket.Kind;
import com.fox.ysmu.network.message.PreviewPacket.Serverbound;
import com.fox.ysmu.network.message.PreviewPacket.Status;

import io.netty.buffer.Unpooled;

public final class PreviewRepairCheck {
    private static int checked;

    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        checked++;
    }

    private interface Operation {
        void run() throws IOException;
    }

    private static void rejected(Operation action, String name) {
        try {
            action.run();
            throw new AssertionError(name);
        } catch (IllegalArgumentException | IOException expected) {
            checked++;
        }
    }

    public static void main(String[] args) throws Exception {
        var open = new OpenYsmSyncInfo("fixture", "", 1, -1, 32, false);
        var key = PreviewKey.of("fixture", null, open);
        check(key.signature().equals("o:1:ffffffffffffffff"), "same key as OpenYsmModelSyncClient");
        check(PreviewKey.of("fixture", null, null) == null, "unpublished identities have no key");
        rejected(() -> new PreviewKey("fixture", "../outside"), "invalid content key");
        rejected(() -> new PreviewKey("", "o:1:2"), "empty model name");
        var legacy = new PreviewKey("fixture", "l:" + "BA".repeat(16));
        check(!legacy.cacheName().equals(key.cacheName()), "distinct payloads");
        check(key.cacheName().matches("[0-9a-f]{64}\\.preview"), "digest-only file name");
        check(key.cacheName().equals(new PreviewKey("../outside", key.signature()).cacheName()), "no path influence");
        Path root = Files.createTempDirectory("ysmu-preview-check");
        try {
            var store = new PreviewStore(root);
            BufferedImage image = new BufferedImage(PreviewStore.WIDTH, PreviewStore.HEIGHT, BufferedImage.TYPE_INT_ARGB);
            Random rng = new Random(463);
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) image.setRGB(x, y, rng.nextInt());
            }
            byte[] encoded = PreviewStore.encode(image);
            check(encoded.length > PreviewPacket.FRAGMENT_BYTES * 3, "multi-frame image");
            check(store.read(key) == null, "fresh lookup");
            try (var staged = store.stage(key, encoded)) {
                check(!staged.commit(() -> false), "late upload retired");
                check(store.read(key) == null, "retired content remains absent");
            }
            try (var files = Files.list(root)) {
                check(files.findAny().isEmpty(), "staging cleanup");
            }
            byte[] padded = Arrays.copyOf(encoded, encoded.length + 37);
            padded[padded.length - 1] = 77;
            try (var staged = store.stage(key, padded)) {
                check(staged.commit(() -> true), "current upload published");
            }
            byte[] saved = store.read(key);
            check(saved.length < padded.length, "only decoded pixels stored");
            var decoded = PreviewStore.decode(saved);
            check(decoded.getRGB(15, 5) == image.getRGB(15, 5), "exact color including alpha");
            check(store.read(legacy) == null, "another content revision missing");
            var oversized = encoded.clone();
            ByteBuffer.wrap(oversized).putInt(16, 4097);
            rejected(() -> store.stage(key, oversized), "oversized image rejected before decode");
            rejected(() -> store.stage(key, Arrays.copyOf(encoded, 40)), "truncated PNG rejected");
            rejected(() -> store.stage(key, new byte[35]), "wrong signature rejected");
            check(Arrays.equals(saved, store.read(key)), "invalid writes leave previous cache intact");
            var file = root.resolve(key.cacheName());
            var corrupt = Files.readAllBytes(file);
            corrupt[0] ^= 1;
            Files.write(file, corrupt);
            check(store.read(key) == null, "digest mismatch is a repairable miss");
            wire(key, encoded);
            embedded(root, store, legacy);
            budget();
            PreviewCardCheck.verify(store, key);
        } finally {
            for (String file : List.of("ysm.json", "geo.json", "texture.png", key.cacheName(), legacy.cacheName()))
                Files.deleteIfExists(root.resolve(file));
            Files.delete(root);
        }
        System.out.println("PREVIEW_REPAIR_RESULT pass=" + checked + " fail=0");
    }

    private static void embedded(Path root, PreviewStore store, PreviewKey legacy) throws Exception {
        var source = Path.of("src/main/resources/assets/ysmu/builtin/default");
        Files.copy(source.resolve("models/arm.json"), root.resolve("geo.json"));
        Files.copy(source.resolve("textures/default.png"), root.resolve("texture.png"));
        Files.writeString(root.resolve("ysm.json"), """
            {"properties":{"thumbnail":"texture.png"},"files":{
              "player":{"model":{"main":"geo.json","arm":"geo.json"},"texture":["texture.png"]}}}
            """);
        try (var reader = new YSMFolderDeserializer(root)) {
            var raw = reader.deserialize();
            check(Arrays.equals(raw.previewImage, Files.readAllBytes(root.resolve("texture.png"))),
                "folder thumbnail preserved");
            store.embedded(legacy, raw.previewImage);
            check(store.read(legacy) != null, "embedded preview ready without generation");
        }
    }

    private static void wire(PreviewKey key, byte[] encoded) {
        for (var frame : List.of(new Frame(Kind.START, 0), new Frame(Kind.QUERY, 1),
            new Frame(Kind.MISSING, 1, key, Status.OK), new Frame(Kind.MISSING, 1, key, Status.UNAVAILABLE),
            new Frame(Kind.END, 1), Frame.offer(2, key, encoded.length), new Frame(Kind.ADMITTED, 2),
            new Frame(Kind.RESULT, 2, null, Status.COMMITTED), new Frame(Kind.AVAILABLE, 0, key, Status.OK),
            new Frame(Kind.REQUEST, 3, key, Status.OK), new Frame(Kind.ABSENT, 3, null, Status.UNAUTHORIZED),
            new Frame(Kind.CANCEL, 4))) {
            var kind = frame.kind();
            boolean response = kind != Kind.QUERY && kind != Kind.OFFER && kind != Kind.REQUEST && kind != Kind.CANCEL;
            roundTrip(frame, response);
        }
        for (Kind direction : List.of(Kind.IMAGE, Kind.UPLOAD)) {
            var sink = new Assembly(encoded.length);
            for (int at = 0; at < encoded.length; at += PreviewPacket.FRAGMENT_BYTES) {
                var chunk = Arrays.copyOfRange(encoded, at, Math.min(encoded.length, at + PreviewPacket.FRAGMENT_BYTES));
                var frame = roundTrip(new Frame(direction, 2, null, Status.OK, encoded.length, at, chunk),
                    direction == Kind.IMAGE);
                if (at == 0) {
                    var gap = new Frame(direction, 2, null, Status.OK, encoded.length, 1, chunk);
                    check(!sink.accept(gap), "missing initial range");
                }
                check(sink.accept(frame), "ordered fragment");
                check(sink.accept(frame), "identical retransmission");
                if (at == 0) {
                    var changed = chunk.clone();
                    changed[0] ^= 1;
                    check(!sink.accept(new Frame(direction, 2, null, Status.OK, encoded.length, at, changed)),
                        "inconsistent duplicate");
                    check(!sink.accept(new Frame(direction, 2, null, Status.OK, encoded.length, at,
                        Arrays.copyOf(chunk, 3))), "partial retransmission rejected");
                    check(sink.completed() == null, "incomplete assembly not visible");
                }
            }
            check(Arrays.equals(encoded, sink.completed()), "exact payload bytes");
        }
        rejected(() -> new Assembly(PreviewStore.MAX_BYTES + 1), "oversized assembly");
        rejected(() -> Frame.offer(1, key, 0), "zero length offer");
        rejected(() -> new Frame(Kind.REQUEST, 1), "missing identity");
        rejected(() -> new Frame(Kind.UPLOAD, 2, null, Status.OK, 8, 8, new byte[] { 1 }), "overflowing range");
        rejected(() -> new Serverbound(new Frame(Kind.START, 0)), "wrong direction");
    }

    private static Frame roundTrip(Frame source, boolean response) {
        var buf = Unpooled.buffer();
        try {
            PreviewPacket outbound = response ? new Clientbound(source) : new Serverbound(source);
            PreviewPacket incoming = response ? new Clientbound() : new Serverbound();
            PreviewPacket opposite = response ? new Serverbound() : new Clientbound();
            outbound.toBytes(buf);
            check(buf.readableBytes() < 32767, "legacy payload limit");
            opposite.fromBytes(buf.duplicate());
            check(opposite.frame() == null, "direction validation");
            incoming.fromBytes(buf.slice(0, 7));
            check(incoming.frame() == null, "short frame ignored");
            incoming.fromBytes(buf);
            var decoded = incoming.frame();
            check(decoded != null && decoded.kind() == source.kind() && decoded.id() == source.id()
                && decoded.status() == source.status() && decoded.total() == source.total()
                && decoded.offset() == source.offset() && (source.key() == null ? decoded.key() == null
                    : source.key().equals(decoded.key())) && Arrays.equals(source.bytes(), decoded.bytes()),
                "frame round trip");
            return decoded;
        } finally {
            buf.release();
        }
    }

    private static void budget() throws Exception {
        try (var work = new ServerPreviewWork()) {
            check(work.acquire(false, -1) == null, "negative reservation");
            try (var query = work.acquire(true, 0)) {
                check(query != null && work.acquire(true, 0) == null, "one active query");
                try (var upload = work.acquire(false, PreviewStore.MAX_BYTES)) {
                    check(upload != null && work.acquire(false, 0) == null, "shared request budget");
                }
            }
            try (var upload = work.acquire(false, PreviewStore.MAX_BYTES)) {
                check(work.acquire(false, 1) == null, "shared assembly byte budget");
                var fired = new CountDownLatch(1);
                upload.execute(fired::countDown);
                check(fired.await(10, TimeUnit.SECONDS), "preview worker ran");
            }
        }
    }
}
