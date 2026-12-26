package com.fox.ysmu.model.format;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.preview.PreviewStore.Embedded;
import com.fox.ysmu.model.resource.mxc.ModelManifestLookup;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcContainer.IndexedPrefix;
import com.fox.ysmu.model.storage.StorageFile;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.DirectoryAccess.ObservedDirectory;

/**
 * DirectContainerAdmission.java:15-36 and ModelRepresentation.java:28-35,72-94. The server owns
 * the file and its admitted identity. Reopen and verify the prefix for each read phase so the
 * 1.7 catalog can reuse the parsed manifest without retaining the file or prefix bytes.
 */
public final class MxcCatalogSource {

    /**
     * ConvertedSourceIndex.java:12-28 and ConvertedSourceIndexStore.java:70-80. Persist only the
     * object name and verified facts. The 1.7 index also preserves the original 32-digit revision
     * and binds the complete file used to stage a copy in the shared catalog.
     */
    public record Production(String fileId, String modelId, String containerId, int prefixLength, int fileSize,
        String prefixDigest, String sourceRevision, String fileDigest) {

        private static final Pattern FILE_ID = Pattern.compile("[0-9a-f]{32}");
        private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");

        public Production(String fileId, String modelId, String containerId, int prefixLength, int fileSize,
            String prefixDigest, String sourceRevision, String fileDigest) {
            this.fileId = fileId;
            this.modelId = modelId;
            this.containerId = containerId;
            this.prefixLength = prefixLength;
            this.fileSize = fileSize;
            this.prefixDigest = prefixDigest;
            this.sourceRevision = sourceRevision;
            this.fileDigest = fileDigest;
            validate();
        }

        /** Older Gson versions can populate a downgraded record without calling its constructor. */
        public void validate() {
            if (fileId == null || !FILE_ID.matcher(fileId)
                .matches()
                || !ModelId.isValid(modelId)
                || !validDigest(containerId)
                || !validDigest(prefixDigest)
                || !validDigest(fileDigest)
                || !ServerModelInfo.hasWellFormedCacheFileName(sourceRevision)
                || prefixLength <= 0
                || prefixLength > fileSize
                || fileSize > MxcContainer.MAX_FILE_SIZE)
                throw new IllegalArgumentException("Invalid converted MXC production");
        }

        private static boolean validDigest(String value) {
            return value != null && DIGEST.matcher(value)
                .matches();
        }
    }

    /** ManagedContainer.java:67-92,198-208. Bind the real pool and file before borrowing any channel. */
    private record Managed(Production production, ObservedDirectory parent, Object identity) {

        static Managed bind(Path file, Production production) throws IOException {
            if (!production.fileId()
                .equals(
                    file.getFileName()
                        .toString()))
                throw new IOException("Wrong converted MXC name");
            var real = file.toRealPath();
            // Windows Path.equals ignores case. The opaque object name must still match exactly.
            if (!file.equals(real) || !production.fileId()
                .equals(
                    real.getFileName()
                        .toString()))
                throw new IOException("Wrong converted MXC location");
            var parent = DirectoryAccess.ensureDirectory(file.getParent());
            if (!parent.label()
                .equals(file.getParent())) throw new IOException("Linked converted MXC directory");
            var identity = parent.fileIdentity(production.fileId());
            if (Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                .size() != production.fileSize()) throw new IOException("Converted MXC length changed");
            return new Managed(production, parent, identity);
        }

        StorageFile<SeekableByteChannel> open() throws IOException {
            return StorageFile
                .open("cache", StorageFile.Target.CACHE, () -> parent.openOwnedRead(production.fileId(), identity));
        }

        void verify() throws IOException {
            if (!identity.equals(parent.fileIdentity(production.fileId())))
                throw new IOException("Converted MXC was replaced");
        }
    }

    private final Path file;
    private final IndexedPrefix indexed;
    private final @Nullable Managed managed;
    private final boolean hasSounds;
    private final boolean includesSounds;
    private final @Nullable Embedded thumbnail;

    MxcCatalogSource(ModelIndexCache.Source source, MxcContainer container) throws IOException {
        this(directFile(source), new IndexedPrefix(container), null, container);
    }

    private static Path directFile(ModelIndexCache.Source source) throws IOException {
        if (source == null || source.getScanner() != ModelIndexCache.Scanner.OPEN_YSM)
            throw new IOException("Missing direct MXC source");
        Path root = source.getRoot();
        Path path = source.getAbsolute();
        if (!path.startsWith(root) || path.equals(root)) throw new IOException("MXC outside catalog root");
        // SourceStamp.java:76-84. Resolve the configured root once. Never follow a replacement link
        // below it or derive a filename from a request, model identifier or persisted sidecar.
        var file = root.toRealPath()
            .resolve(root.relativize(path));
        requireRegularSource(file);
        return file;
    }

    /**
     * ConvertedObjectStore.java:7-17 and ConvertedSourceIndexStore.java:70-80. Resolve the configured
     * 1.7 server cache once, then require a real, flat converted pool below that directory.
     */
    public static Path convertedDirectory(Path cacheServer) throws IOException {
        var parent = DirectoryAccess.ensureDirectory(cacheServer);
        var path = parent.label()
            .resolve("converted");
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.createDirectory(path);
            } catch (FileAlreadyExistsException exists) {
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw exists;
            }
        }
        var child = DirectoryAccess.ensureDirectory(path);
        parent.verify();
        if (!path.equals(child.label())) throw new IOException("Converted MXC directory changed");
        return child.label();
    }

    private static Path managedFile(Path file) throws IOException {
        if (file == null || file.getFileName() == null || !file.equals(file.normalize()))
            throw new IOException("Invalid converted MXC path");
        return file.toAbsolutePath()
            .normalize();
    }

    /** ConvertedContainerAdmission.java:36-50. The compiler already verified the published staging file. */
    static MxcCatalogSource managed(Path file, MxcContainer admitted, String sourceRevision) throws IOException {
        if (admitted == null) throw new IOException("Missing converted MXC");
        file = managedFile(file);
        var indexed = new IndexedPrefix(admitted);
        final Production production;
        try {
            production = new Production(
                file.getFileName()
                    .toString(),
                indexed.modelId,
                indexed.containerId,
                indexed.prefixLength,
                indexed.fileSize,
                indexed.prefixDigest,
                sourceRevision,
                admitted.fileDigest());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid converted MXC publication", invalid);
        }
        return new MxcCatalogSource(file, indexed, Managed.bind(file, production), admitted);
    }

    /** ManagedContainer.java:198-213. Validate metadata on one handle without opening ordinary payloads. */
    public static MxcCatalogSource restore(Path file, Production production) throws IOException {
        if (production == null) throw new IOException("Missing converted MXC production");
        try {
            production.validate();
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid converted MXC production", invalid);
        }
        file = managedFile(file);
        var indexed = new IndexedPrefix(
            production.modelId(),
            production.containerId(),
            production.prefixLength(),
            production.fileSize(),
            production.prefixDigest());
        return new MxcCatalogSource(file, indexed, Managed.bind(file, production), null);
    }

    private MxcCatalogSource(Path file, IndexedPrefix indexed, @Nullable Managed managed,
        @Nullable MxcContainer admitted) throws IOException {
        this.file = file;
        this.indexed = indexed;
        this.managed = managed;
        var container = admitted == null ? metadata() : admitted;
        hasSounds = ModelManifestLookup.hasSounds(container);
        // ModelRepresentation.java:72-94 binds a single representation to its catalog identity.
        // In 1.7 ModelCacheWriter.hashSourceFor and ModelIndexCache fingerprint the sound policy.
        // An audio-free bake must never acquire audio under the same hash pair after a config edit.
        includesSounds = hasSounds && Config.ACCEPT_SOUND_FX;
        // RawModelAssembler.java:420-430 / ModelFileView.java:332-349. Only direct admission
        // requires a button. A managed reader must keep verifying its original directory and file.
        if (managed == null) thumbnail = container.thumbnail(file);
        else if (container.has("thumb-button")) {
            container.requireThumbnail();
            thumbnail = () -> readThumbnail(() -> false);
        } else thumbnail = null;
    }

    public @Nullable Production production() {
        return managed == null ? null : managed.production();
    }

    public boolean hasThumbnail() {
        return thumbnail != null;
    }

    public String modelId() {
        return indexed.modelId;
    }

    public String containerId() {
        return indexed.containerId;
    }

    public int metadataPrefixLength() {
        return indexed.prefixLength;
    }

    public int expectedInlineFileSize() {
        return indexed.fileSize;
    }

    /**
     * CommonAssetView.java:20-40 and ModelFileView.java:119-127 identify sound assets by their
     * manifest declarations. The 1.7 ModelCacheWriter.serializeForOpenYsmSync strips soundFiles
     * when disabled. Direct transfer cannot strip them without changing the container identity,
     * so leave such models on the converted path. Offers and requests do no file I/O here.
     */
    public boolean allowedForTransfer() {
        return !hasSounds || includesSounds && Config.ACCEPT_SOUND_FX;
    }

    @Nullable
    Embedded thumbnail() {
        return thumbnail;
    }

    private static void requireRegularSource(Path file) throws IOException {
        // ManagedContainer.java:140-147. Preserve NoSuchFileException and AccessDeniedException.
        var attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !file.equals(file.toRealPath()))
            throw new IOException("Invalid direct MXC source");
    }

    // ManagedContainer.java:274-282,412-420. Check the observed path again after closing the handle.
    // The full content fingerprint remains mandatory, even if all three file attributes match.
    static void requireUnchanged(Path file, BasicFileAttributes before, int size) throws IOException {
        var after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || !after.isRegularFile()
            || before.size() != size
            || after.size() != size
            || !Objects.equals(before.fileKey(), after.fileKey())
            || !before.lastModifiedTime()
                .equals(after.lastModifiedTime()))
            throw new IOException("Direct MXC changed during scan");
    }

    private StorageFile<SeekableByteChannel> openInput() throws IOException {
        if (managed != null) return managed.open();
        requireRegularSource(file);
        return StorageFile
            .open("file", StorageFile.Target.MODEL, () -> Files.newByteChannel(file, LinkOption.NOFOLLOW_LINKS));
    }

    /** One independently closeable lease per transfer, including multi-chunk requests. */
    public Opened open() throws IOException {
        var input = openInput();
        try {
            return new Opened(input);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                input.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /** ManagedContainer.java:61-96,172-186. The caller owns a prefix with no live chunk source. */
    public MxcContainer metadata() throws IOException {
        return prepare(List.of(), () -> false);
    }

    /** FileChunkDataSource.java:86-135. The prefix and all selected chunks share a single read phase. */
    public MxcContainer prepare(List<MxcContainer.Chunk> chunks, BooleanSupplier cancelled) throws IOException {
        return read(cancelled, channel -> indexed.prepare(channel, chunks, cancelled));
    }

    /** ServerAssetTransfers.java:896-905. Verify the current prefix and its button on the same handle. */
    public byte[] readThumbnail(BooleanSupplier cancelled) throws IOException {
        return read(cancelled, channel -> indexed.readThumbnail(channel, cancelled));
    }

    /**
     * ConvertedSourceIndexStore.java:107-115. The 1.7 shared cache stages an independent copy from
     * the admitted file. The caller verifies its complete digest before publishing the copy.
     */
    public <T> T readProduction(Read<T> action) throws IOException {
        if (managed == null) throw new IOException("Missing converted MXC production");
        return read(() -> false, action);
    }

    /** The channel is borrowed for this callback only, with the original identity checked on return. */
    @FunctionalInterface
    public interface Read<T> {

        T run(SeekableByteChannel channel) throws IOException;
    }

    private <T> T read(BooleanSupplier cancelled, Read<T> operation) throws IOException {
        if (Thread.currentThread()
            .isInterrupted() || cancelled.getAsBoolean())
            throw new CancellationException("Local MXC preparation cancelled");
        try (var input = openInput()) {
            var result = operation.run(input.stream());
            if (managed != null) managed.verify();
            return result;
        } catch (ClosedByInterruptException interrupted) {
            var failure = new CancellationException("Local MXC preparation interrupted");
            failure.initCause(interrupted);
            throw failure;
        } catch (SecurityException denied) {
            var failure = new AccessDeniedException(file.toString());
            failure.initCause(denied);
            throw failure;
        }
    }

    public byte[] metadataPrefix() throws IOException {
        try (var opened = open()) {
            return opened.container()
                .metadataPrefix();
        }
    }

    public byte[] storedVerified(String name) throws IOException {
        try (var opened = open()) {
            return opened.container()
                .storedVerified(name);
        }
    }

    /**
     * ManagedContainer.java:302-315, ServerAssetTransfers.java:256-282 and RemoteModelStore.java:506-515.
     * Bind the representation to both identities on the opened file. Only the verified table supplies
     * offsets. MxcContainer verifies the decoded content before returning any stored bytes.
     */
    public final class Opened implements Closeable {

        private final StorageFile<SeekableByteChannel> input;
        private MxcContainer container;

        private Opened(StorageFile<SeekableByteChannel> input) throws IOException {
            this.input = input;
            container = indexed.open(input.stream());
            if (managed != null) managed.verify();
        }

        public MxcContainer container() {
            if (container == null) throw new IllegalStateException("Closed MXC source");
            return container;
        }

        @Override
        public void close() throws IOException {
            container = null;
            input.close();
        }
    }
}
