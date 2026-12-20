package com.fox.ysmu.model.preview;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.diagnostics.TextureTrace;
import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.format.AssetLoadException;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.storage.StorageFile;
import com.fox.ysmu.ysmu;

/**
 * PreviewStore.java:53-55,318-356,384-414,483-496. The 1.7 texture pipeline uses PNG.
 * Decode before publishing and re-encode uploaded pixels without retaining untrusted image metadata.
 */
public final class PreviewStore {

    public static final int WIDTH = 156;
    public static final int HEIGHT = 270;
    public static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_DIMENSION = 4096;
    private static final long MAX_PIXELS = 16L * 1024 * 1024;
    private static final long PNG = 0x89504E470D0A1A0AL;
    private final Path directory;
    private final Supplier<TraceContext> owner;

    public PreviewStore(Path directory) {
        this(directory, ResourceTrace::current);
    }

    private PreviewStore(Path directory, Supplier<TraceContext> owner) {
        this.directory = directory;
        this.owner = owner;
    }

    public static PreviewStore client() {
        return new PreviewStore(ServerModelManager.CACHE_CLIENT.resolve("previews"), ResourceTrace::client);
    }

    public static PreviewStore server() {
        return new PreviewStore(ServerModelManager.CACHE_SERVER.resolve("previews"), ResourceTrace::server);
    }

    /** RawModelAssembler.java:426-429 and ClientPreviewGenerator.java:259-306 prefer embedded images. */
    public void embedded(PreviewKey key, byte[] raw) {
        if (raw == null || key == null) return;
        try {
            requireSize(raw.length);
            var image = ModelImageConverter.toPng(raw, "thumbnail");
            if (!image.isPng()) throw new IOException("Unsupported thumbnail");
            try (var staged = stage(key, image.data)) {
                staged.commit(() -> true);
            }
        } catch (IOException | RuntimeException failure) {
            ysmu.LOG.warn("Cannot decode authored preview for {}", key.model(), failure);
        }
    }

    // PreviewStore.java:142-203,215-233. The 1.7 cache has no index database, so publish the digest
    // and encoded pixels in one atomic file. A missing or corrupt entry is eligible for repair.
    public byte[] read(PreviewKey key) throws IOException {
        var trace = owner.get();
        byte[] bytes;
        try {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return null;
            var file = directory.resolve(key.cacheName());
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
            long size = Files.size(file);
            if (size <= 32 || size > 32L + MAX_BYTES)
                return invalidEntry(trace, key, "Preview encoded size exceeds its bound or is empty");
            try (var binding = StorageTrace.use(trace);
                var input = StorageFile.open(
                    "cache",
                    StorageFile.Target.PREVIEW,
                    () -> Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS))) {
                var in = input.stream();
                var expected = in.readNBytes(32);
                bytes = in.readNBytes((int) size - 32);
                if (in.read() != -1 || bytes.length != size - 32
                    || !Arrays.equals(
                        expected,
                        Blake3.initHash()
                            .update(bytes)
                            .doFinalize(32)))
                    return invalidEntry(trace, key, "Preview digest mismatch or incomplete read");
            }
        } catch (IOException | RuntimeException | Error failure) {
            if (!(failure instanceof CancellationException))
                ResourceTrace.error(trace, "preview_cache_read", key, failure);
            throw failure;
        }
        try {
            decode(bytes).flush();
        } catch (IOException | RuntimeException invalid) {
            if (!(invalid instanceof CancellationException))
                ResourceTrace.error(trace, "preview_cache_decode", key, invalid);
            return null;
        }
        TextureTrace.CACHE_DECODE.report(trace, key);
        return bytes;
    }

    // PreviewStore.java:155-170. A corrupt optional cache remains a miss, including with tracing on.
    private static byte[] invalidEntry(TraceContext trace, PreviewKey key, String message) {
        if (trace.enabled(TraceCategory.RESOURCE))
            ResourceTrace.error(trace, "preview_cache_read", key, AssetLoadException.content(message));
        return null;
    }

    public static BufferedImage decode(byte[] bytes) throws IOException {
        requireSize(bytes.length);
        if (bytes.length < 33) throw new IOException("Truncated preview");
        var header = ByteBuffer.wrap(bytes);
        if (header.getLong() != PNG || header.getInt() != 13 || header.getInt() != 0x49484452) {
            throw new IOException("Expected a PNG preview");
        }
        int width = header.getInt(), height = header.getInt();
        requireDimensions(width, height);
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReadersByFormatName("png");
            if (!readers.hasNext()) throw new IOException("PNG reader unavailable");
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                if (reader.getWidth(0) != width || reader.getHeight(0) != height)
                    throw new IOException("Preview dimensions changed");
                BufferedImage decoded = reader.read(0);
                if (decoded == null || decoded.getWidth() != width || decoded.getHeight() != height)
                    throw new IOException("Invalid preview");
                return decoded;
            } finally {
                reader.dispose();
            }
        }
    }

    public static byte[] encode(BufferedImage image) throws IOException {
        requireDimensions(image.getWidth(), image.getHeight());
        var out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", out)) throw new IOException("PNG writer unavailable");
        requireSize(out.size());
        return out.toByteArray();
    }

    private static void requireSize(long size) throws IOException {
        if (size <= 0 || size > MAX_BYTES) throw new IOException("Preview size exceeds bound");
    }

    private static void requireDimensions(int width, int height) throws IOException {
        if (width <= 0 || height <= 0
            || width > MAX_DIMENSION
            || height > MAX_DIMENSION
            || (long) width * height > MAX_PIXELS) throw new IOException("Preview dimensions exceed bound");
    }

    /** A worker prepares the pixels. Only the server owner can pass the current-identity gate at commit. */
    public Staged stage(PreviewKey key, byte[] source) throws IOException {
        byte[] png = encode(decode(source));
        var trace = owner.get();
        try {
            return writeStagingFile(key, png, trace);
        } catch (IOException | RuntimeException failure) {
            if (!(failure instanceof CancellationException)) TextureTrace.CACHE_WRITE_FAILED.report(trace, key);
            throw failure;
        }
    }

    private Staged writeStagingFile(PreviewKey key, byte[] png, TraceContext trace) throws IOException {
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid preview directory");
        var path = Files.createTempFile(directory, "preview-", ".part");
        try {
            try (var binding = StorageTrace.use(trace);
                var file = StorageFile.open("staging", StorageFile.Target.PREVIEW, () -> Files.newOutputStream(path))) {
                var output = file.stream();
                output.write(
                    Blake3.initHash()
                        .update(png)
                        .doFinalize(32));
                output.write(png);
            }
            return new Staged(path, directory.resolve(key.cacheName()), trace, key);
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(path);
            throw failure;
        }
    }

    public record Staged(Path temporary, Path destination, TraceContext trace, PreviewKey key)
        implements AutoCloseable {

        public Staged(Path temporary, Path destination) {
            this(temporary, destination, ResourceTrace.current(), null);
        }

        public boolean commit(BooleanSupplier current) throws IOException {
            Object identity = key == null ? destination : key;
            try {
                if (!current.getAsBoolean()) return false;
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                TextureTrace.CACHE_WRITTEN.report(trace, identity);
                return true;
            } catch (IOException | RuntimeException failure) {
                if (!(failure instanceof CancellationException))
                    TextureTrace.CACHE_WRITE_FAILED.report(trace, identity);
                throw failure;
            }
        }

        @Override
        public void close() throws IOException {
            Files.deleteIfExists(temporary);
        }
    }
}
