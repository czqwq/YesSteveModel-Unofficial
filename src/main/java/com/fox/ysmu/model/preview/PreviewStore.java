package com.fox.ysmu.model.preview;

import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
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
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.CatalogRoot;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.storage.CacheReadFailure;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.model.storage.StorageFile;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.util.Md5Utils;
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
    private final Role shared;

    public PreviewStore(Path directory) {
        this(directory, ResourceTrace::current, null);
    }

    private PreviewStore(Path directory, Supplier<TraceContext> owner, Role shared) {
        this.directory = directory;
        this.owner = owner;
        this.shared = shared;
    }

    // ModelStorageInfra.java:154-174, ContentStorageBinding.java:13-15,41-55 and CacheRegion.java:53-56,79-80.
    // Local client cards and the integrated server use the same catalog store. A connection's advertised
    // location describes the other machine's catalog, so its images always belong to the remote store.
    private static final class Stores {

        static final Path CATALOG = ServerModelManager.CACHE_SERVER.resolve("previews");
        static final PreviewStore SERVER = new PreviewStore(CATALOG, ResourceTrace::server, null);
        static final PreviewStore GLOBAL_SERVER = new PreviewStore(CATALOG, ResourceTrace::server, Role.CATALOG);
        static final PreviewStore LOCAL_CLIENT = new PreviewStore(CATALOG, ResourceTrace::client, null);
        static final PreviewStore GLOBAL_CLIENT = new PreviewStore(CATALOG, ResourceTrace::client, Role.CATALOG);
        static final PreviewStore REMOTE = new PreviewStore(
            ServerModelManager.CACHE_CLIENT.resolve("previews"),
            ResourceTrace::client,
            Role.REMOTE);
    }

    /** Network display and repair requests have a remote content binding. */
    public static PreviewStore client() {
        return Stores.REMOTE;
    }

    public static PreviewStore client(boolean fromConnection, CatalogLocation location) {
        if (fromConnection) return client();
        return global(location) ? Stores.GLOBAL_CLIENT : Stores.LOCAL_CLIENT;
    }

    public boolean remote() {
        return shared == Role.REMOTE;
    }

    public static PreviewStore server() {
        return Stores.SERVER;
    }

    /** A scanner knows the source root before the catalog has been published. */
    public static PreviewStore server(Path scanRoot) {
        return ServerModelManager.isGlobalRoot(scanRoot) ? Stores.GLOBAL_SERVER : server();
    }

    public PreviewStore forCatalog(CatalogLocation location) {
        // PreviewStorage.java:5-12, PreviewStore.java:84-87. An explicitly supplied fixed store stays fixed.
        return global(location) && this == server() ? Stores.GLOBAL_SERVER : this;
    }

    private static boolean global(CatalogLocation location) {
        return location != null && location.root() == CatalogRoot.GLOBAL;
    }

    private String scope() {
        return remote() ? GlobalCache.REMOTE_PREVIEW : GlobalCache.CATALOG_PREVIEW;
    }

    @FunctionalInterface
    public interface Embedded {

        byte[] read() throws IOException;

        /** Direct MXC sources retain their own verified chunk and need no converted image. */
        default String convertedDigest() {
            return "";
        }
    }

    // RawModelAssembler.java:420-430,526-546. Upstream stores this image in the converted container.
    // The 1.7 payload has no thumbnail slot and an archive's temporary directory is deleted after
    // conversion. Keep its bounded PNG in the same catalog region, independent of generated previews.
    private record Converted(PreviewStore store, PreviewKey key, String convertedDigest) implements Embedded {

        private Converted {
            if (!convertedDigest.matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid thumbnail digest");
        }

        String fileName() {
            return convertedDigest + ".thumbnail";
        }

        @Override
        public byte[] read() throws IOException {
            var png = store.readEncoded(key, fileName(), store.owner.get(), true);
            if (png == null || !convertedDigest.equals(Md5Utils.toHexString(digest(png))))
                throw new IOException("Missing or changed converted model thumbnail");
            return png;
        }
    }

    public Embedded converted(PreviewKey key, String digest) {
        return new Converted(this, key, digest);
    }

    public Embedded convertThumbnail(PreviewKey key, byte[] raw, boolean fit) throws IOException {
        if (raw == null) return null;
        byte[] png = normalize(thumbnailPng(raw), fit);
        var image = new Converted(this, key, Md5Utils.toHexString(digest(png)));
        var trace = owner.get();
        try (var binding = StorageTrace.use(trace)) {
            byte[] previous = null;
            try {
                previous = readEncoded(key, image.fileName(), trace, false);
            } catch (IOException failure) {
                CacheReadFailure.miss(key, failure);
            }
            if (!Arrays.equals(previous, png)) {
                try (var staged = stageEncoded(key, image.fileName(), png, trace)) {
                    staged.commit(() -> true);
                }
            }
            // The local 1.7 card can still use the ordinary catalog cache without a server request.
            try {
                acceptEncoded(key, png, trace, () -> true);
            } catch (IOException | RuntimeException failure) {
                if (failure instanceof CancellationException cancelled) throw cancelled;
                ysmu.LOG.warn("Cannot cache local preview for {}", key.model(), failure);
            }
        }
        return image;
    }

    // ServerAssetTransfers.java:549-561,896-905. Only a model without a thumbnail can use a
    // generated image. An unreadable model chunk is unavailable, never a miss or an upload slot.
    public byte[] readPublished(PreviewKey key, Embedded thumbnail, boolean transfer) throws IOException {
        if (thumbnail == null) return transfer ? readEncodedForTransfer(key) : read(key);
        var image = thumbnailPng(thumbnail.read());
        if (!transfer) decode(image).flush();
        return image;
    }

    private static byte[] thumbnailPng(byte[] raw) throws IOException {
        if (raw == null) throw new IOException("Missing embedded thumbnail");
        requireSize(raw.length);
        var image = ModelImageConverter.toPng(raw, "thumbnail");
        if (!image.isPng()) throw new IOException("Unsupported thumbnail");
        requireSize(image.data.length);
        return image.data;
    }

    /** RawModelAssembler.java:426-429 and ClientPreviewGenerator.java:259-306 prefer embedded images. */
    public void embedded(PreviewKey key, byte[] raw) {
        if (raw == null || key == null) return;
        try {
            accept(key, thumbnailPng(raw), () -> true);
        } catch (IOException | RuntimeException failure) {
            ysmu.LOG.warn("Cannot decode authored preview for {}", key.model(), failure);
        }
    }

    // PreviewStore.java:121-142,215-233. Management and presentation probe the media. Network transfer
    // checks the encoded snapshot without decoding it and distinguishes I/O failure from a cache miss.
    public byte[] read(PreviewKey key) throws IOException {
        var trace = owner.get();
        var bytes = readEncoded(key, trace, false);
        var image = decodeCached(bytes, key, trace);
        if (image == null) return null;
        image.flush();
        return bytes;
    }

    public BufferedImage readImage(PreviewKey key) throws IOException {
        var trace = owner.get();
        return decodeCached(readEncoded(key, trace, false), key, trace);
    }

    public byte[] readEncodedForTransfer(PreviewKey key) throws IOException {
        return readEncoded(key, owner.get(), true);
    }

    // PreviewStore.java:142-203. A SQLite observation supplies the digest of the encoded image.
    // Only the pre-existing instance files need a separate 32-byte header.
    private byte[] readEncoded(PreviewKey key, TraceContext trace, boolean transfer) throws IOException {
        return readEncoded(key, key.cacheName(), trace, transfer);
    }

    private byte[] readEncoded(PreviewKey key, String name, TraceContext trace, boolean transfer) throws IOException {
        try (var binding = StorageTrace.use(trace)) {
            if (shared != null && GlobalCache.enabled()) {
                // PreviewStore.java:148-160. Always resolve the committed location. A stale local copy
                // must never hide an independently replaced image in another process.
                try {
                    return GlobalCache.readForTransfer(shared, scope(), name, GlobalCache.FORMAT, MAX_BYTES);
                } catch (IOException failure) {
                    if (transfer) throw failure;
                    CacheReadFailure.miss(key, failure);
                    ResourceTrace.error(trace, "preview_cache_read", key, failure);
                    return null;
                }
            }
            var file = directory.resolve(name);
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null;
            try (var input = StorageFile.open(
                "cache",
                StorageFile.Target.PREVIEW,
                () -> Files.newByteChannel(file, LinkOption.NOFOLLOW_LINKS))) {
                var channel = input.stream();
                return readSnapshot(Channels.newInputStream(channel), channel.size(), key, trace);
            }
        } catch (IOException | RuntimeException | Error failure) {
            if (!(failure instanceof CancellationException))
                ResourceTrace.error(trace, "preview_cache_read", key, failure);
            throw failure;
        }
    }

    private static BufferedImage decodeCached(byte[] bytes, PreviewKey key, TraceContext trace) {
        if (bytes == null) return null;
        try {
            var pixels = decode(bytes);
            TextureTrace.CACHE_DECODE.report(trace, key);
            return pixels;
        } catch (IOException | RuntimeException invalid) {
            if (!(invalid instanceof CancellationException))
                ResourceTrace.error(trace, "preview_cache_decode", key, invalid);
            return null;
        }
    }

    private static byte[] readSnapshot(InputStream input, long size, PreviewKey key, TraceContext trace)
        throws IOException {
        if (size <= 32 || size > 32L + MAX_BYTES)
            return invalidEntry(trace, key, "Preview encoded size exceeds its bound or is empty");
        var expected = input.readNBytes(32);
        var png = input.readNBytes((int) size - 32);
        if (input.read() != -1 || png.length != size - 32 || !Arrays.equals(expected, digest(png)))
            return invalidEntry(trace, key, "Preview digest mismatch or incomplete read");
        return png;
    }

    private static byte[] digest(byte[] png) {
        return Blake3.initHash()
            .update(png)
            .doFinalize(32);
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

    // RawImageCompressor.java:16,28-39,46-49 and native legacy/v3/container/image.cc:106-146.
    // Only PNG and historical RGBA are recompressed. Match codec/image/avif.cc:119-136 and
    // codec/image/ztx.cc:23-38 sizing, using PNG for the 1.7 preview transport.
    private static byte[] normalize(byte[] source, boolean fit) throws IOException {
        var image = decode(source);
        try {
            int width = image.getWidth(), height = image.getHeight();
            if (!fit || width <= WIDTH && height <= HEIGHT) return encode(image);
            int scaledWidth = WIDTH, scaledHeight = HEIGHT;
            if ((long) width * HEIGHT >= (long) height * WIDTH)
                scaledHeight = Math.max(1, Math.round((float) height * WIDTH / width));
            else scaledWidth = Math.max(1, Math.round((float) width * HEIGHT / height));
            var resized = new BufferedImage(scaledWidth, scaledHeight, BufferedImage.TYPE_INT_ARGB);
            var graphics = resized.createGraphics();
            try {
                graphics
                    .setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                graphics.drawImage(image, 0, 0, scaledWidth, scaledHeight, null);
                return encode(resized);
            } finally {
                graphics.dispose();
                resized.flush();
            }
        } finally {
            image.flush();
        }
    }

    /** PreviewStore.java:236-290. A usable display or export result survives optional persistence failure. */
    public void accept(PreviewKey key, byte[] source, BooleanSupplier current) {
        try {
            var image = decode(source);
            try {
                acceptImage(key, image, current);
            } finally {
                image.flush();
            }
        } catch (IOException | RuntimeException failure) {
            ysmu.LOG.warn("Cannot decode preview for {}", key.model(), failure);
        }
    }

    /** The caller retains the decoded image for display. Only the re-encoded pixels enter storage. */
    public void acceptImage(PreviewKey key, BufferedImage image, BooleanSupplier current) {
        var trace = owner.get();
        try (var binding = StorageTrace.use(trace)) {
            acceptEncoded(key, encode(image), trace, current);
        } catch (IOException | RuntimeException failure) {
            if (!(failure instanceof CancellationException)) TextureTrace.CACHE_WRITE_FAILED.report(trace, key);
            ysmu.LOG.warn("Cannot cache preview for {}", key.model(), failure);
        }
    }

    private void acceptEncoded(PreviewKey key, byte[] png, TraceContext trace, BooleanSupplier current)
        throws IOException {
        // PreviewStore.java:265-285. Reuse an identical publication. For a replacement, ask
        // the 1.7 card owner for permission after staging, immediately before publication.
        if (shared != null && GlobalCache.enabled() && Arrays.equals(png, readEncoded(key, trace, false))) {
            if (current.getAsBoolean()) TextureTrace.CACHE_WRITTEN.report(trace, key);
            return;
        }
        try (var staged = stageEncoded(key, key.cacheName(), png, trace)) {
            staged.publish(current);
        }
    }

    /** PreviewStore.java:318-356. Stage on the worker, then publish the index inside the current owner's gate. */
    public Staged stage(PreviewKey key, byte[] source) throws IOException {
        byte[] png = normalize(source, false);
        var trace = owner.get();
        try (var binding = StorageTrace.use(trace)) {
            return stageEncoded(key, key.cacheName(), png, trace);
        } catch (IOException | RuntimeException failure) {
            if (!(failure instanceof CancellationException)) TextureTrace.CACHE_WRITE_FAILED.report(trace, key);
            throw failure;
        }
    }

    private Staged stageEncoded(PreviewKey key, String name, byte[] png, TraceContext trace) throws IOException {
        if (shared != null && GlobalCache.enabled()) {
            var proposal = GlobalCache.stageBytes(shared, scope(), name, GlobalCache.FORMAT, png);
            return new Staged(null, null, trace, key, proposal);
        }
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid preview directory");
        var path = Files.createTempFile(directory, "preview-", ".part");
        try {
            try (var binding = StorageTrace.use(trace);
                var file = StorageFile.open("staging", StorageFile.Target.PREVIEW, () -> Files.newOutputStream(path))) {
                var output = file.stream();
                output.write(digest(png));
                output.write(png);
            }
            return new Staged(path, directory.resolve(name), trace, key);
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(path);
            throw failure;
        }
    }

    public record Staged(Path temporary, Path destination, TraceContext trace, PreviewKey key,
        GlobalCache.Staged shared) implements AutoCloseable {

        public Staged(Path temporary, Path destination, TraceContext trace, PreviewKey key) {
            this(temporary, destination, trace, key, null);
        }

        public Staged(Path temporary, Path destination) {
            this(temporary, destination, ResourceTrace.current(), null);
        }

        public boolean commit(BooleanSupplier current) throws IOException {
            try {
                return publish(current);
            } catch (IOException | RuntimeException failure) {
                if (!(failure instanceof CancellationException))
                    TextureTrace.CACHE_WRITE_FAILED.report(trace, key == null ? destination : key);
                throw failure;
            }
        }

        // The enclosing operation (acceptImage or commit) reports a failure once.
        private boolean publish(BooleanSupplier current) throws IOException {
            if (!current.getAsBoolean()) return false;
            if (shared != null) {
                try (var binding = StorageTrace.use(trace)) {
                    shared.commit();
                }
            } else
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            TextureTrace.CACHE_WRITTEN.report(trace, key == null ? destination : key);
            return true;
        }

        @Override
        public void close() throws IOException {
            if (shared != null) shared.close();
            else Files.deleteIfExists(temporary);
        }
    }
}
