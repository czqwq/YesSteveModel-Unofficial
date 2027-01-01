package com.fox.ysmu.model.format;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.RawSoundFile;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcManagedCompiler;
import com.fox.ysmu.model.resource.mxc.MxcManagedSupport;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.util.Md5Utils;
import com.fox.ysmu.util.ModelIdUtil;

import rip.ysm.imagestream.avif.AvifDecoder;

/**
 * BuiltinModelIndexTool.java:193-235. Retain the checked conversions as private JAR resources
 * for the 1.7 folder scanner. The public model format is still the compiler's ordinary MXC.
 */
public final class BuiltinMxcTool {

    private record Part(String name, int offset, int length) {

        void write(DataOutputStream out) throws IOException {
            out.writeUTF(name);
            out.writeInt(offset);
            out.writeInt(length);
        }
    }

    private record Avatar(int index, String path, byte[] original) {}

    private final MxcManagedCompiler compiler = new MxcManagedCompiler();
    private final Map<String, Part> parts = new HashMap<>();
    private final Path sources;
    private final Path sounds;
    private final Path output;
    private final Path avatarOutput;
    private final Path work;
    private long convertedBytes;
    private long extraBytes;
    private int count;
    private int avatarCount;
    private long avatarBytes;

    private BuiltinMxcTool(String[] args) {
        sources = Path.of(args[0]);
        sounds = Path.of(args[1])
            .resolve(BuiltinMxc.SOUNDS.substring(1));
        output = Path.of(args[2])
            .resolve(BuiltinMxc.ROOT.substring(1));
        avatarOutput = Path.of(args[2])
            .resolve(BuiltinAvatar.ROOT.substring(1));
        work = Path.of(args[3]);
    }

    public static void main(String[] args) throws IOException {
        Config.ENABLE_RUST_NATIVE = false;
        new BuiltinMxcTool(args).generate();
    }

    private void generate() throws IOException {
        Files.createDirectories(output.resolve("chunks"));
        Files.createDirectories(avatarOutput);
        Files.createDirectories(work);
        indexSounds();
        List<Path> all;
        try (var files = Files.walk(sources)) {
            all = files.filter(Files::isRegularFile)
                .sorted()
                .toList();
        }
        // Keep one copy of each stored byte sequence. Always prefer the original editable assets.
        for (var file : all) {
            if (!file.getFileName()
                .toString()
                .endsWith(".png")) continue;
            var bytes = Files.readAllBytes(file);
            parts.putIfAbsent(hash(bytes), new Part(original(file), 0, bytes.length));
        }
        for (var file : all) {
            if (!file.endsWith("ysm.json")) continue;
            Path dir = file.getParent();
            if (dir.equals(sources.resolve("default"))) continue;
            try (var reader = new YSMFolderDeserializer(dir)) {
                var raw = reader.deserialize();
                // Author images are independent of whether the 1.7 compiler can represent every controller.
                writeAvatars(dir, raw);
                if (!RawYsmModelAdapter.isBridgeable(raw) || !RawYsmModelAdapter.isBinaryPayloadBridgeable(raw)
                    || !MxcManagedSupport.canCompile(raw)) continue;
                String location = relative(dir);
                raw.modelId = ModelIdUtil.getInternalModelId(location);
                var diagnostics = new ArrayList<>(reader.diagnostics());
                Path stage = Files.createTempFile(work, "builtin-", ".mxc");
                try {
                    MxcContainer container;
                    try (var channel = FileChannel.open(stage, READ, WRITE)) {
                        container = compiler.compile(raw, location, diagnostics::add, channel)
                            .container();
                    }
                    String key = ModelIndexCache.builtinKey(dir, location);
                    byte[] data = Files.readAllBytes(stage);
                    write(dir, key, raw, diagnostics, container, data);
                    var packed = BuiltinMxc.read(key, this::resource);
                    if (packed == null || !packed.modelId()
                        .equals(raw.properties.stableModelId)
                        || !packed.revision()
                            .equals(raw.properties.sha256)
                        || !packed.diagnostics()
                            .equals(diagnostics)
                        || !Arrays.equals(data, packed.bytes()))
                        throw new IOException("Invalid builtin conversion " + location);
                    try (var channel = FileChannel.open(stage, READ, WRITE)) {
                        channel.truncate(0);
                        var replay = MxcManagedCompiler
                            .stageBuiltin(packed.bytes(), packed.fileDigest(), packed.sourceAvatars(), channel);
                        if (!replay.container()
                            .containerId()
                            .equals(container.containerId()) || !Arrays.equals(data, Files.readAllBytes(stage)))
                            throw new IOException("Builtin replay changed " + location);
                    }
                    count++;
                    convertedBytes += data.length;
                } finally {
                    Files.deleteIfExists(stage);
                }
            }
        }
        System.out.println(
            "Builtin MXC candidates " + count
                + ", converted bytes "
                + convertedBytes
                + ", extra resource bytes "
                + extraBytes);
        System.out.println("Builtin AVIF avatars " + avatarCount + ", decoded resource bytes " + avatarBytes);
    }

    private static Path avatarFile(Path dir, String path) throws IOException {
        Path file = dir.resolve(
            path.replace('\\', '/')
                .replaceFirst("^/+", ""))
            .normalize();
        if (!file.startsWith(dir)) throw new IOException("Invalid author avatar " + file);
        return file;
    }

    // ModelInfoBuilder.java:112-145. Only declared author images, never other image roles or arbitrary files.
    private void writeAvatars(Path dir, RawYsmModel raw) throws IOException {
        for (var author : raw.metadata.authors) {
            var avatar = author.avatarImage;
            if (avatar == null || !avatar.isPng
                || avatar.width <= 0
                || avatar.height <= 0
                || avatar.width > BuiltinAvatar.SIDE
                || avatar.height > BuiltinAvatar.SIDE) continue;
            Path file = avatarFile(dir, author.avatar);
            byte[] original = Files.readAllBytes(file);
            if (YSMFolderDeserializer.detectFormat(original) != ModelImageConverter.FORMAT_AVIF) continue;
            byte[] key = BuiltinMxc.digest(original, original.length);
            Path target = avatarOutput.resolve(Md5Utils.toHexString(key));
            if (Files.exists(target)) continue;
            BufferedImage image;
            try {
                image = new AvifDecoder().read(original);
            } catch (Exception failure) {
                throw new IOException("Cannot verify builtin avatar " + file, failure);
            }
            if (image.getType() != BufferedImage.TYPE_INT_RGB) continue;
            if (image.getWidth() != avatar.width || image.getHeight() != avatar.height)
                throw new IOException("Inconsistent builtin avatar dimensions " + file);
            int[] rgb = image.getRGB(0, 0, avatar.width, avatar.height, null, 0, avatar.width);
            int end = BuiltinAvatar.HEADER + rgb.length * Integer.BYTES;
            var data = ByteBuffer.allocate(end + BuiltinMxc.DIGEST_LENGTH);
            data.put(key)
                .putInt(avatar.width)
                .putInt(avatar.height);
            data.asIntBuffer()
                .put(rgb);
            data.position(end);
            data.put(BuiltinMxc.digest(data.array(), end));
            Files.write(target, data.array(), CREATE_NEW);
            var replay = BuiltinAvatar.decode(key, Files.readAllBytes(target));
            if (replay == null
                || !Arrays.equals(rgb, replay.getRGB(0, 0, avatar.width, avatar.height, null, 0, avatar.width)))
                throw new IOException("Invalid builtin avatar samples " + file);
            avatarCount++;
            avatarBytes += data.capacity();
        }
    }

    private void indexSounds() throws IOException {
        try (var files = Files.list(sounds)) {
            for (var file : files.sorted()
                .toList()) {
                var data = ByteBuffer.wrap(Files.readAllBytes(file));
                data.limit(data.limit() - BuiltinMxc.DIGEST_LENGTH);
                data.position(BuiltinMxc.DIGEST_LENGTH + 2 * Long.BYTES + RawSoundFile.HEAD_SIZE);
                while (data.hasRemaining()) {
                    int length = data.getInt();
                    if (length <= 0 || length > data.remaining()) throw new IOException("Invalid sound " + file);
                    var part = new Part(BuiltinMxc.SOUNDS + file.getFileName(), data.position(), length);
                    var bytes = new byte[length];
                    data.get(bytes);
                    parts.putIfAbsent(hash(bytes), part);
                }
            }
        }
    }

    private void write(Path dir, String key, RawYsmModel raw, List<Diagnostic> diagnostics, MxcContainer container,
        byte[] data) throws IOException {
        var buffer = new ByteArrayOutputStream();
        var out = new DataOutputStream(buffer);
        out.writeUTF(key);
        out.writeUTF(raw.properties.stableModelId);
        out.writeUTF(raw.properties.sha256);
        out.writeUTF(container.fileDigest());
        if (diagnostics.size() > 65535) throw new IOException("Too many builtin diagnostics");
        out.writeShort(diagnostics.size());
        for (var warning : diagnostics) {
            out.writeUTF(
                warning.kind()
                    .name());
            out.writeUTF(warning.field());
            out.writeUTF(warning.reason());
            out.writeInt(warning.segmentIndex());
            out.writeInt(warning.sourceOffset());
        }
        var normalized = new ArrayList<String>();
        var avatars = new ArrayList<Avatar>();
        for (int i = 0; i < raw.metadata.authors.size(); i++) {
            var author = raw.metadata.authors.get(i);
            if (author.avatarImage == null) continue;
            Path file = avatarFile(dir, author.avatar);
            if (i > 65535) throw new IOException("Invalid author avatar " + file);
            byte[] original = Files.readAllBytes(file);
            if (YSMFolderDeserializer.detectFormat(original) == ModelImageConverter.FORMAT_PNG) continue;
            avatars.add(new Avatar(i, original(file), original));
            normalized.add(hash(author.avatarImage.data));
        }
        out.writeShort(avatars.size());
        for (var avatar : avatars) {
            out.writeShort(avatar.index());
            out.writeUTF(avatar.path());
            out.writeInt(avatar.original().length);
            out.write(BuiltinMxc.digest(avatar.original(), avatar.original().length));
        }
        out.writeInt(data.length);
        part(container.metadataPrefix()).write(out);
        int next = container.metadataPrefixLength();
        for (var chunk : container.chunks()) {
            if (chunk.name()
                .equals("verification")
                || chunk.name()
                    .equals("manifest"))
                continue;
            if (chunk.offset() != next) throw new IOException("Unexpected padding in raw conversion");
            next += chunk.size();
            if (chunk.size() == 0) continue;
            byte[] bytes = Arrays.copyOfRange(data, chunk.offset(), next);
            var part = part(bytes);
            // Reject unaccounted transcodes. The current sources only normalize author avatars.
            if (chunk.encoding()
                .equals("PNG") && !normalized.remove(hash(bytes))
                && !part.name()
                    .startsWith(BuiltinMxc.ORIGINALS))
                throw new IOException("Untracked builtin image conversion " + dir + " " + chunk.name());
            part.write(out);
        }
        if (!normalized.isEmpty() || next != data.length
            || buffer.size() + BuiltinMxc.DIGEST_LENGTH > BuiltinMxc.RECEIPT_LIMIT)
            throw new IOException("Invalid builtin receipt " + dir);
        out.write(BuiltinMxc.digest(buffer.toByteArray(), buffer.size()));
        Files.write(output.resolve(key), buffer.toByteArray(), CREATE_NEW);
        extraBytes += buffer.size();
    }

    private Part part(byte[] bytes) throws IOException {
        String digest = hash(bytes);
        var existing = parts.get(digest);
        if (existing != null) return existing;
        String suffix = "chunks/" + digest;
        Files.write(output.resolve(suffix), bytes, CREATE_NEW);
        extraBytes += bytes.length;
        var part = new Part(BuiltinMxc.ROOT + suffix, 0, bytes.length);
        parts.put(digest, part);
        return part;
    }

    private InputStream resource(String name) throws IOException {
        if (name.startsWith(BuiltinMxc.ORIGINALS))
            return Files.newInputStream(sources.resolve(name.substring(BuiltinMxc.ORIGINALS.length())));
        if (name.startsWith(BuiltinMxc.SOUNDS))
            return Files.newInputStream(sounds.resolve(name.substring(BuiltinMxc.SOUNDS.length())));
        if (!name.startsWith(BuiltinMxc.ROOT)) throw new IOException("Invalid resource " + name);
        return Files.newInputStream(output.resolve(name.substring(BuiltinMxc.ROOT.length())));
    }

    private String relative(Path file) {
        return sources.relativize(file)
            .toString()
            .replace('\\', '/');
    }

    private String original(Path file) {
        return BuiltinMxc.ORIGINALS + relative(file);
    }

    private static String hash(byte[] bytes) {
        return Md5Utils.toHexString(BuiltinMxc.digest(bytes, bytes.length));
    }
}
