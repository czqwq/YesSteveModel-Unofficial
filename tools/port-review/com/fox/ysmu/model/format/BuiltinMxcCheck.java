package com.fox.ysmu.model.format;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import javax.imageio.ImageIO;

import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcManagedCompiler;
import com.fox.ysmu.util.Md5Utils;
import com.fox.ysmu.util.ModelIdUtil;

/** Exercises both local PNG encodings against a fresh import without invoking a game client. */
final class BuiltinMxcCheck {

    private static final String LOCATION = "wine_fox/05_magical";
    private static int passed;

    private BuiltinMxcCheck() {}

    static int check(Path temp) throws Exception {
        Path dir = Path.of("src/main/resources/assets/ysmu/builtin").resolve(LOCATION);
        checkAvatar(dir.resolve("avatar/xinghai.avif"));
        String key = ModelIndexCache.builtinKey(dir, LOCATION);
        var packed = BuiltinMxc.read(key, BuiltinMxc.class::getResourceAsStream);
        require(packed != null && !packed.sourceAvatars().isEmpty(), "expected bundled conversion with avatar");
        checkRanges(key, packed);
        require(!key.equals(ModelIndexCache.builtinKey(dir, "copied")), "different diagnostic location");
        Path edited = Files.createDirectory(temp.resolve("same-stat"));
        var file = Files.write(edited.resolve("same.bin"), new byte[] { 1, 2, 3 });
        var time = Files.getLastModifiedTime(file);
        String before = ModelIndexCache.builtinKey(edited, LOCATION);
        Files.write(file, new byte[] { 1, 4, 3 });
        Files.setLastModifiedTime(file, time);
        require(!before.equals(ModelIndexCache.builtinKey(edited, LOCATION)), "same-size same-time source change");
        String receipt = BuiltinMxc.ROOT + key;
        byte[] bytes;
        try (var input = BuiltinMxc.class.getResourceAsStream(receipt)) {
            bytes = input.readAllBytes();
        }
        require(BuiltinMxc.read(key, path -> null) == null, "absent receipt");
        reject(() -> BuiltinMxc.read(key, path -> path.equals(receipt) ? new ByteArrayInputStream(bytes) : null),
            "missing member");
        reject(() -> BuiltinMxc.read(key, path -> path.startsWith(BuiltinMxc.ROOT + "chunks/")
            ? null : BuiltinMxc.class.getResourceAsStream(path)), "missing shared chunk");
        reject(() -> BuiltinMxc.read(before, path -> new ByteArrayInputStream(bytes)), "foreign receipt");
        bytes[bytes.length / 2] ^= 1;
        reject(() -> BuiltinMxc.read(key, path -> new ByteArrayInputStream(bytes)), "damaged receipt");
        Path staged = temp.resolve("replayed.mxc");
        try (var channel = FileChannel.open(staged, CREATE_NEW, READ, WRITE)) {
            var damaged = packed.bytes().clone();
            damaged[damaged.length - 1] ^= 1;
            reject(() -> MxcManagedCompiler.stageBuiltin(damaged, packed.fileDigest(), Map.of(), channel),
                "equal-size damaged conversion");
            require(channel.size() == 0, "damage detected before publication");
            MxcManagedCompiler.stageBuiltin(packed.bytes(), packed.fileDigest(), Map.of(), channel);
            require(Arrays.equals(Files.readAllBytes(staged), packed.bytes()), "exact staged receipt");
        }
        var compiler = new MxcManagedCompiler();
        try (var reader = new YSMFolderDeserializer(dir)) {
            var raw = reader.deserialize();
            raw.modelId = ModelIdUtil.getInternalModelId(LOCATION);
            require(raw.properties.stableModelId.equals(packed.modelId())
                && raw.properties.sha256.equals(packed.revision()), "source identity");
            for (var replace : new boolean[] { false, true }) {
                Map<Integer, byte[]> avatars = packed.sourceAvatars();
                if (replace) {
                    var alternate = new HashMap<>(avatars);
                    int index = avatars.keySet().iterator().next();
                    var avatar = raw.metadata.authors.get(index).avatarImage;
                    var png = new ByteArrayOutputStream();
                    ImageIO.write(new BufferedImage(avatar.width, avatar.height, BufferedImage.TYPE_INT_ARGB), "PNG", png);
                    avatar.data = png.toByteArray();
                    alternate.put(index, avatar.data);
                    avatars = alternate;
                }
                var diagnostics = new ArrayList<Diagnostic>(reader.diagnostics());
                Path source = temp.resolve("raw-" + replace + ".mxc");
                try (var full = FileChannel.open(source, CREATE_NEW, READ, WRITE);
                    var replay = FileChannel.open(staged, READ, WRITE)) {
                    compiler.compile(raw, LOCATION, diagnostics::add, full);
                    replay.truncate(0);
                    var result = MxcManagedCompiler.stageBuiltin(packed.bytes(), packed.fileDigest(), avatars, replay);
                    require(diagnostics.equals(packed.diagnostics()), "source diagnostics");
                    require(Arrays.equals(Files.readAllBytes(source), Files.readAllBytes(staged)),
                        "ordinary conversion differs from local avatar replay, changed=" + replace);
                    require(!replace || !packed.fileDigest().equals(result.container().fileDigest()),
                        "replacement receives its own digest");
                    if (replace) checkStoredRanges(packed.bytes(), avatars, replay,
                        Files.readAllBytes(dir.resolve("textures/magic.png")));
                }
            }
        }
        return passed;
    }

    // ManagedContainer.java:245-265. A complete file digest must never substitute for the logical
    // digests of the borrowed direct bytes and zstd frame in the newly staged representation.
    private static void checkStoredRanges(byte[] bytes, Map<Integer, byte[]> avatars, FileChannel replay,
        byte[] texture) throws IOException {
        var chunks = new MxcContainer(bytes).chunks();
        var direct = chunks.stream().filter(c -> "PNG".equals(c.encoding())
            && Arrays.equals(bytes, c.offset(), c.offset() + c.size(), texture, 0, texture.length))
            .findFirst().orElseThrow();
        var compressed = chunks.stream().filter(c -> "zstd".equals(c.encoding()) && c.size() > 0)
            .findFirst().orElseThrow();
        for (var chunk : new MxcContainer.Chunk[] { direct, compressed }) {
            byte[] damaged = bytes.clone();
            damaged[chunk.offset() + chunk.size() / 2] ^= 1;
            String digest = new MxcContainer(damaged).fileDigest();
            replay.truncate(0);
            reject(() -> MxcManagedCompiler.stageBuiltin(damaged, digest, avatars, replay),
                "damaged stored " + chunk.encoding());
            require(replay.size() > 0 && replay.position() == replay.size(),
                "reached staging verification for " + chunk.encoding());
        }
    }

    private static void checkRanges(String key, BuiltinMxc packed) throws IOException {
        // Split a real MXC across adjacent, gapped, backwards and different-resource ranges.
        String first = BuiltinMxc.SOUNDS + "first", second = BuiltinMxc.SOUNDS + "second";
        byte[] bytes = packed.bytes();
        byte[] head = { bytes[3], 0, bytes[0], bytes[1], 0, bytes[2] };
        var buffer = new ByteArrayOutputStream();
        var out = new DataOutputStream(buffer);
        out.writeUTF(key);
        out.writeUTF(packed.modelId());
        out.writeUTF(packed.revision());
        out.writeUTF(packed.fileDigest());
        out.writeShort(0);
        out.writeShort(0);
        out.writeInt(bytes.length);
        for (int offset : new int[] { 2, 3, 5, 0 }) {
            out.writeUTF(first);
            out.writeInt(offset);
            out.writeInt(1);
        }
        out.writeUTF(second);
        out.writeInt(4);
        out.writeInt(bytes.length - 4);
        out.write(BuiltinMxc.digest(buffer.toByteArray(), buffer.size()));
        var files = new HashMap<String, byte[]>();
        files.put(BuiltinMxc.ROOT + key, buffer.toByteArray());
        files.put(first, head);
        files.put(second, bytes);
        var ranges = new CountingResources(files);
        require(Arrays.equals(bytes, BuiltinMxc.read(key, ranges).bytes()), "range replay bytes");
        require(ranges.opens == 3 && ranges.closes == 3 && ranges.skipped == 7, "range reuse and close");

        var cancelled = new CountingResources(files);
        cancelled.interruptAfterRead = true;
        try {
            BuiltinMxc.read(key, cancelled);
            throw new AssertionError("Continued reading after cancellation");
        } catch (InterruptedIOException expected) {
            require(cancelled.opens == 1 && cancelled.closes == 1 && cancelled.skipped == 2, "cancelled stream");
        } finally {
            Thread.interrupted();
        }
        for (int length : new int[] { 4, 5 }) {
            files.put(first, Arrays.copyOf(head, length));
            var shortPart = new CountingResources(files);
            reject(() -> BuiltinMxc.read(key, shortPart), "short range " + length);
            require(shortPart.opens == 1 && shortPart.closes == 1 && shortPart.skipped == length - 2,
                "short skip/read closes shared stream");
        }
    }

    private static final class CountingResources implements BuiltinMxc.Resources {
        private final Map<String, byte[]> files;
        private int opens, closes;
        private long skipped;
        private boolean interruptAfterRead;

        CountingResources(Map<String, byte[]> files) {
            this.files = files;
        }

        @Override
        public InputStream open(String path) {
            byte[] data = files.get(path);
            if (data == null) return null;
            if (path.startsWith(BuiltinMxc.ROOT)) return new ByteArrayInputStream(data);
            if (opens != closes) throw new AssertionError("Previous resource still open");
            opens++;
            return new ByteArrayInputStream(data) {
                @Override
                public long skip(long n) {
                    long count = super.skip(n);
                    skipped += count;
                    return count;
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    int count = super.read(b, off, len);
                    if (interruptAfterRead) Thread.currentThread().interrupt();
                    return count;
                }

                @Override
                public void close() {
                    closes++;
                }
            };
        }
    }

    private static void checkAvatar(Path file) throws IOException {
        byte[] source = Files.readAllBytes(file);
        byte[] key = BuiltinMxc.digest(source, source.length);
        byte[] bytes;
        try (var stream = BuiltinAvatar.class.getResourceAsStream(BuiltinAvatar.ROOT + Md5Utils.toHexString(key))) {
            require(stream != null, "missing bundled AVIF samples");
            bytes = stream.readAllBytes();
        }
        var image = BuiltinAvatar.decode(key, bytes);
        require(image != null && image.getWidth() == 128 && image.getHeight() == 126, "decoded avatar size");
        require(BuiltinAvatar.decode(new byte[key.length], bytes) == null, "different source");
        require(BuiltinAvatar.decode(key, new byte[0]) == null, "empty avatar candidate");
        require(BuiltinAvatar.decode(key, new byte[BuiltinAvatar.LIMIT + 1]) == null, "oversize avatar candidate");
        require(BuiltinAvatar.decode(key, Arrays.copyOf(bytes, bytes.length - 1)) == null, "truncated samples");
        byte[] corrupt = bytes.clone();
        corrupt[BuiltinAvatar.HEADER] ^= 1;
        require(BuiltinAvatar.decode(key, corrupt) == null, "damaged samples");
        for (int width : new int[] { 0, -1, 129, BuiltinAvatar.SIDE + 1, Integer.MAX_VALUE }) {
            byte[] altered = bytes.clone();
            int end = altered.length - BuiltinMxc.DIGEST_LENGTH;
            ByteBuffer.wrap(altered).putInt(BuiltinMxc.DIGEST_LENGTH, width);
            System.arraycopy(BuiltinMxc.digest(altered, end), 0, altered, end, BuiltinMxc.DIGEST_LENGTH);
            require(BuiltinAvatar.decode(key, altered) == null, "invalid dimensions with intact digest " + width);
        }
    }

    private interface Operation {
        void run() throws IOException;
    }

    private static void reject(Operation check, String message) throws IOException {
        try {
            check.run();
            throw new AssertionError("Unexpectedly accepted " + message);
        } catch (IOException expected) {
            passed++;
        }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError("Builtin MXC " + message);
        passed++;
    }
}
