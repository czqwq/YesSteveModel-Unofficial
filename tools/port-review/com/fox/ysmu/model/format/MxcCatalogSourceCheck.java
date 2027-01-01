package com.fox.ysmu.model.format;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ClosedChannelException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.model.format.MxcCatalogSource.Production;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.model.resource.mxc.MxcMetadataPrefixCheck;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.model.resource.mxc.MxcPresentation;
import com.fox.ysmu.model.resource.mxc.RenderTargetChunkPlan;
import com.fox.ysmu.model.upload.ModelFileValidator;

/** Reuse GlobalCatalogCheck's exported MXC, including its legacy, local and shared index paths. */
final class MxcCatalogSourceCheck {

    private MxcCatalogSourceCheck() {}

    static int checkSource(ServerModelInfo info, Path file) throws IOException {
        var source = info.getMxcSource();
        if (source == null || source.production() != null || !source.hasThumbnail())
            throw new AssertionError("Missing server-side direct source or button");
        byte[] fileBytes = Files.readAllBytes(file);
        var expected = new MxcContainer(fileBytes);
        var prefix = expected.metadataPrefix();
        if (!expected.modelId().equals(source.modelId()) || !expected.containerId().equals(source.containerId())
            || source.expectedInlineFileSize() != fileBytes.length || source.metadataPrefixLength() != prefix.length)
            throw new AssertionError("Wrong MXC identity or size");
        if (!Arrays.equals(prefix, source.metadataPrefix())) throw new AssertionError("Wrong MXC prefix");
        try (var opened = source.open()) {
            var container = opened.container();
            if (!container.chunks().equals(expected.chunks())) throw new AssertionError("Changed chunk descriptors");
            if (!Arrays.equals(expected.storedVerified("manifest"), container.storedVerified("manifest"))
                || !Arrays.equals(expected.storedVerified("thumb-button"), container.storedVerified("thumb-button")))
                throw new AssertionError("Wrong stored bytes");
            reject(() -> container.storedVerified("verification"), "verification header");
            reject(() -> container.storedVerified("../other.mxc"), "path instead of a table name");
            var thumb = container.chunkInfo("thumb-button");
            byte[] hash = thumb.hash();
            hash[0] ^= 1;
            var other = new MxcContainer.Chunk(thumb.name(), thumb.encoding(), thumb.offset(), thumb.size(),
                thumb.decoded(), thumb.flags(), thumb.alignmentShift(), hash);
            reject(() -> container.storedVerified(other), "foreign descriptor");
        }
        return 8 + checkLocal(source, expected);
    }

    private static int checkLocal(MxcCatalogSource source, MxcContainer expected) throws IOException {
        var metadata = source.metadata();
        if (!Arrays.equals(metadata.metadataPrefix(), expected.metadataPrefix())
            || !metadata.chunks().equals(expected.chunks())
            || !MxcModelReader.readCatalog(metadata).properties.stableModelId.equals(source.modelId())
            || !Objects.equals(MxcPresentation.find(metadata, MxcPresentation.Kind.MODEL_ICON, 0),
                MxcPresentation.find(expected, MxcPresentation.Kind.MODEL_ICON, 0)))
            throw new AssertionError("Wrong detached metadata or declarations");
        var required = RenderTargetChunkPlan.runtimeChunks(metadata);
        var thumb = metadata.chunkInfo("thumb-button");
        reject(() -> metadata.payload(thumb.name()), "payload on prefix-only view");
        var cancelled = new AtomicBoolean();
        var runtime = source.prepare(required, cancelled::get);
        cancelled.set(true);
        if (!RenderTargetChunkPlan.runtimeChunks(runtime).equals(required)
            || !Arrays.equals(runtime.payload("manifest"), metadata.payload("manifest"))
            || MxcModelReader.readRuntime(runtime).mainEntity.mainModel == null)
            throw new AssertionError("Runtime lost its dependencies after the worker retired");
        for (var chunk : required) {
            if (!Arrays.equals(runtime.payload(chunk.name()), expected.payload(chunk.name()))
                || !Arrays.equals(runtime.storedVerified(chunk), expected.storedVerified(chunk)))
                throw new AssertionError("Different prepared content for " + chunk.name());
        }
        reject(() -> runtime.storedVerified(thumb), "unselected thumbnail on runtime view");
        reject(() -> metadata.payload(required.get(0).name()), "runtime payload leaked into metadata");

        var single = source.prepare(List.of(thumb, thumb), () -> false);
        single.payload(thumb.name())[0] ^= 1;
        if (!Arrays.equals(single.payload(thumb.name()), expected.payload(thumb.name())))
            throw new AssertionError("Prepared payload exposed its backing array");
        single.storedVerified(thumb)[0] ^= 1;
        if (!Arrays.equals(single.storedVerified(thumb), expected.storedVerified(thumb))
            || !Arrays.equals(source.readThumbnail(() -> false), source.thumbnail().read()))
            throw new AssertionError("Duplicate selection, private byte ownership or thumbnail conversion");
        reject(() -> single.payload(required.get(0).name()), "runtime payload on thumbnail view");
        var relocated = new Chunk(thumb.name(), thumb.encoding(), thumb.offset() + 1, thumb.size(), thumb.decoded(),
            thumb.flags(), thumb.alignmentShift(), thumb.hash());
        if (!Arrays.equals(expected.storedVerified(relocated), single.storedVerified(thumb)))
            throw new AssertionError("Ordinary transfer changed its descriptor policy");
        reject(() -> source.prepare(List.of(thumb, relocated), () -> false), "conflicting duplicate or foreign offset");
        reject(() -> source.prepare(List.of(metadata.chunkInfo("manifest")), () -> false), "selected manifest");
        reject(() -> source.prepare(List.of(metadata.chunkInfo("verification")), () -> false), "selected verification");

        cancel(() -> source.prepare(required, () -> true));
        cancel(() -> source.readThumbnail(() -> true));
        var checks = new AtomicInteger();
        cancel(() -> source.prepare(required, () -> checks.incrementAndGet() > 2));
        Thread.currentThread().interrupt();
        try {
            cancel(() -> source.prepare(required, () -> false));
            if (!Thread.currentThread().isInterrupted()) throw new AssertionError("Cleared worker interrupt");
        } finally {
            Thread.interrupted();
        }
        return 17;
    }

    static int checkChanges(ServerModelInfo info, Path file) throws IOException {
        var source = info.getMxcSource();
        byte[] bytes = Files.readAllBytes(file);
        var expected = new MxcContainer(bytes);
        var button = expected.chunkInfo("thumb-button");
        int thumb = button.offset();
        var required = RenderTargetChunkPlan.runtimeChunks(expected);
        var metadata = source.metadata();
        var detached = source.prepare(List.of(button), () -> false);
        Path parked = Files.move(file, file.resolveSibling(file.getFileName() + ".parked"));
        try {
            accessFailure(source::metadata);
            accessFailure(() -> source.prepare(required, () -> false));
            accessFailure(() -> source.readThumbnail(() -> false));
            cancel(() -> source.prepare(required, () -> true));
            if (!RenderTargetChunkPlan.runtimeChunks(metadata).equals(required)
                || !Arrays.equals(detached.payload(button.name()), expected.payload(button.name())))
                throw new AssertionError("Detached view depends on the source file");
            reject(() -> detached.payload(required.get(0).name()), "read through a closed source");
        } finally {
            Files.move(parked, file);
        }
        var before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        try {
            MxcCatalogSource.requireUnchanged(file, before, bytes.length);
            Files.setLastModifiedTime(file, FileTime.fromMillis(before.lastModifiedTime().toMillis() - 60000));
            reject(() -> MxcCatalogSource.requireUnchanged(file, before, bytes.length), "changed source timestamp");
            byte[] changed = bytes.clone();
            changed[thumb] ^= 1;
            Files.write(file, changed);
            Files.setLastModifiedTime(file, before.lastModifiedTime());
            if (!Arrays.equals(expected.metadataPrefix(), source.metadataPrefix()))
                throw new AssertionError("Reading the prefix fetched unrelated payloads");
            reject(() -> source.storedVerified("thumb-button"), "changed payload");
            reject(() -> source.readThumbnail(() -> false), "changed button");
            reject(() -> source.prepare(List.of(button), () -> false), "changed selected payload");
            if (!RenderTargetChunkPlan.runtimeChunks(source.metadata()).equals(required)
                || MxcModelReader.readRuntime(source.prepare(required, () -> false)).mainEntity.mainModel == null)
                throw new AssertionError("An unselected damaged button blocked the runtime");
            changed = bytes.clone();
            changed[required.stream().filter(chunk -> chunk.size() > 0).findFirst().orElseThrow().offset()] ^= 1;
            Files.write(file, changed);
            reject(() -> source.prepare(required, () -> false), "changed runtime payload");
            if (!Arrays.equals(source.readThumbnail(() -> false), expected.payload(button.name())))
                throw new AssertionError("A damaged runtime blob blocked the button");
            changed = bytes.clone();
            changed[0] ^= 1;
            Files.write(file, changed);
            reject(source::metadataPrefix, "changed prefix");
            reject(source::metadata, "wrong local prefix");
            reject(() -> source.prepare(required, () -> false), "valid selection under a changed prefix");
            reject(() -> source.readThumbnail(() -> false), "valid thumbnail under a changed prefix");
            reject(() -> source.storedVerified("thumb-button"), "unchanged payload under a different prefix");
            Files.write(file, Arrays.copyOf(bytes, bytes.length - 1));
            reject(source::metadataPrefix, "changed file length");
            reject(source::metadata, "truncated local source");
            Files.setLastModifiedTime(file, before.lastModifiedTime());
            reject(() -> MxcCatalogSource.requireUnchanged(file, before, bytes.length), "changed source size");
            checkLayout(file, bytes, expected);
        } finally {
            Files.write(file, bytes);
            Files.setLastModifiedTime(file, before.lastModifiedTime());
        }
        if (!Arrays.equals(expected.storedVerified("thumb-button"), source.storedVerified("thumb-button")))
            throw new AssertionError("Valid source failed to recover");
        reject(() -> source.readProduction(channel -> channel.size()), "staging a direct source");
        return 28 + checkManaged(file.getParent(), bytes, expected);
    }

    // ConvertedContainerAdmission.java:36-50 and ManagedContainer.java:198-213. Start with an admitted
    // export, then rebuild the reader from the persisted facts alone in an isolated server pool.
    private static int checkManaged(Path parent, byte[] bytes, MxcContainer expected) throws IOException {
        var root = Files.createTempDirectory(parent, "managed-review-").toRealPath();
        var pool = root.resolve("converted");
        String id = "ab".repeat(16);
        String revision = "Aa".repeat(16);
        var file = pool.resolve(id);
        var parked = root.resolve(id);
        try {
            if (!pool.equals(MxcCatalogSource.convertedDirectory(root))
                || !pool.equals(MxcCatalogSource.convertedDirectory(root)))
                throw new AssertionError("Converted pool changed between scans");
            Files.write(file, bytes);
            var cold = MxcCatalogSource.managed(file, expected, revision);
            String digest = HexFormat.of().formatHex(Blake3.initHash().update(bytes).doFinalize(32));
            var production = new Production(id, expected.modelId(), expected.containerId(),
                expected.metadataPrefixLength(), bytes.length, BuiltinModelIndex.sha256Hex(expected.metadataPrefix()),
                revision, digest);
            production.validate();
            var warm = MxcCatalogSource.restore(file, production);
            if (!production.equals(cold.production()) || !production.equals(warm.production())
                || !cold.hasThumbnail() || !warm.hasThumbnail()
                || !Arrays.equals(cold.thumbnail().read(), warm.readThumbnail(() -> false)))
                throw new AssertionError("Managed identity, revision, digest or button changed");
            var info = new ServerModelInfo(Set.of("default"), Type.FOLDER);
            info.setThumbnail(() -> new byte[0]);
            info.setMxcSource(warm);
            if (info.getThumbnail() != warm.thumbnail() || info.getMxcSource() != warm)
                throw new AssertionError("The managed button was not installed");
            if (!warm.readProduction(channel -> channel.position() == 0 && channel.size() == bytes.length))
                throw new AssertionError("Shared staging borrowed the wrong file");
            var metadata = warm.metadata();
            reject(metadata::fileDigest, "full digest from a detached prefix");
            reject(() -> MxcCatalogSource.managed(file, metadata, revision), "prefix-only cold publication");
            var required = RenderTargetChunkPlan.runtimeChunks(metadata);
            if (MxcModelReader.readRuntime(warm.prepare(required, () -> false)).mainEntity.mainModel == null)
                throw new AssertionError("Missing managed runtime");
            int checks = 7 + checkProduction(file, production) + checkLinks(root, file, production);
            var damaged = bytes.clone();
            damaged[expected.chunkInfo("thumb-button").offset()] ^= 1;
            Files.write(file, damaged);
            var partial = MxcCatalogSource.restore(file, production);
            reject(() -> partial.thumbnail().read(), "corrupted managed button on demand");
            reject(() -> partial.storedVerified("thumb-button"), "corrupted managed transfer");
            if (MxcModelReader.readRuntime(partial.prepare(required, () -> false)).mainEntity.mainModel == null)
                throw new AssertionError("Hot admission consumed unrelated payloads");
            damaged[0] ^= 1;
            Files.write(file, damaged);
            reject(() -> MxcCatalogSource.restore(file, production), "corrupted managed prefix");
            Files.write(file, Arrays.copyOf(bytes, bytes.length - 1));
            reject(() -> MxcCatalogSource.restore(file, production), "truncated managed source");
            Files.write(file, bytes);
            Files.move(file, parked);
            accessFailure(warm::metadata);
            accessFailure(() -> MxcCatalogSource.restore(file, production));
            Files.write(file, bytes);
            // FileIdentity.java:5-10. A provider with a stable key must detect a byte-identical replacement.
            if (Files.readAttributes(parked, BasicFileAttributes.class).fileKey() != null) {
                reject(warm::metadata, "replaced managed object");
                reject(() -> warm.thumbnail().read(), "button from a replacement");
                reject(() -> warm.readProduction(channel -> channel.size()), "staging a replacement");
                checks += 3;
            }
            Files.delete(file);
            Files.move(parked, file);
            if (!Arrays.equals(warm.metadataPrefix(), expected.metadataPrefix()))
                throw new AssertionError("The original managed object failed to recover");
            return checks + 8 + checkWithoutButton(file, revision);
        } finally {
            Files.deleteIfExists(parked);
            Files.deleteIfExists(file);
            Files.deleteIfExists(pool);
            Files.deleteIfExists(root);
        }
    }

    private static int checkLinks(Path root, Path file, Production production) throws IOException {
        var server = Files.createDirectory(root.resolve("linked-server"));
        var directoryLink = server.resolve("converted");
        var fileLink = server.resolve(production.fileId());
        try {
            try {
                Files.createSymbolicLink(directoryLink, file.getParent());
                Files.createSymbolicLink(fileLink, file);
            } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
                System.out.println("MANAGED_MXC_LINKS skipped=" + unavailable);
                return 0;
            }
            accessFailure(() -> MxcCatalogSource.convertedDirectory(server));
            reject(() -> MxcCatalogSource.restore(fileLink, production), "linked managed file");
            reject(() -> MxcCatalogSource.restore(directoryLink.resolve(production.fileId()), production),
                "linked managed directory");
            return 3;
        } finally {
            Files.deleteIfExists(fileLink);
            Files.deleteIfExists(directoryLink);
            Files.deleteIfExists(server);
        }
    }

    private static int checkProduction(Path file, Production production) throws IOException {
        String id = production.fileId();
        String model = production.modelId();
        String container = production.containerId();
        int length = production.prefixLength();
        int size = production.fileSize();
        String prefix = production.prefixDigest();
        String revision = production.sourceRevision();
        String digest = production.fileDigest();
        String upper = "AB".repeat(16);
        invalid(() -> new Production(upper, model, container, length, size, prefix, revision, digest));
        invalid(() -> new Production("../" + id, model, container, length, size, prefix, revision, digest));
        invalid(() -> new Production(id, "bad model", container, length, size, prefix, revision, digest));
        invalid(() -> new Production(id, model, upper + upper, length, size, prefix, revision, digest));
        invalid(() -> new Production(id, model, container, 0, size, prefix, revision, digest));
        invalid(() -> new Production(id, model, container, size + 1, size, prefix, revision, digest));
        invalid(() -> new Production(id, model, container, length, MxcContainer.MAX_FILE_SIZE + 1,
            prefix, revision, digest));
        invalid(() -> new Production(id, model, container, length, size, null, revision, digest));
        invalid(() -> new Production(id, model, container, length, size, prefix, "x".repeat(32), digest));
        invalid(() -> new Production(id, model, container, length, size, prefix, revision, upper + upper));
        reject(() -> MxcCatalogSource.restore(file, null), "missing managed index entry");
        reject(() -> MxcCatalogSource.restore(file.resolveSibling(upper), production), "wrong managed file name");
        reject(() -> MxcCatalogSource.restore(file.getParent().resolve("other/../" + id), production),
            "noncanonical managed path");
        var mismatches = List.of(
            new Production(id, "Other/Character", container, length, size, prefix, revision, digest),
            new Production(id, model, "0".repeat(64), length, size, prefix, revision, digest),
            new Production(id, model, container, length - 1, size, prefix, revision, digest),
            new Production(id, model, container, length, size - 1, prefix, revision, digest),
            new Production(id, model, container, length, size, "0".repeat(64), revision, digest));
        for (var mismatch : mismatches)
            reject(() -> MxcCatalogSource.restore(file, mismatch), "wrong managed metadata");
        return 13 + mismatches.size();
    }

    private static void invalid(Runnable create) {
        try {
            create.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Accepted invalid managed production");
    }

    // ModelFileView.java:95-98,332-349. A converted model without a button still serves ordinary assets.
    private static int checkWithoutButton(Path file, String revision) throws IOException {
        byte[] bytes = MxcMetadataPrefixCheck.unillustratedFixture();
        Files.write(file, bytes);
        var expected = new MxcContainer(bytes);
        var direct = ModelIndexCache.Source.of(ModelIndexCache.Scanner.OPEN_YSM, file.getParent(), file);
        reject(() -> new MxcCatalogSource(direct, expected), "direct MXC without thumb-button");
        var cold = MxcCatalogSource.managed(file, expected, revision);
        var warm = MxcCatalogSource.restore(file, cold.production());
        var info = new ServerModelInfo(Set.of("default"), Type.FOLDER);
        info.setThumbnail(() -> new byte[] { 1, 2, 3 });
        var existing = info.getThumbnail();
        var blob = expected.chunkInfo("blob-1");
        for (var source : List.of(cold, warm)) {
            info.setMxcSource(source);
            if (source.hasThumbnail() || source.thumbnail() != null || info.getThumbnail() != existing
                || info.getMxcSource() != source) throw new AssertionError("Replaced a valid legacy preview");
            reject(() -> source.readThumbnail(() -> false), "missing managed button");
            if (!Arrays.equals(source.prepare(List.of(blob), () -> false).payload(blob.name()),
                expected.payload(blob.name()))) throw new AssertionError("Missing ordinary managed asset");
        }
        return 7;
    }

    // AssetContainerWriter.java:161-251. Keep the fixture's real manifest and media while varying
    // a table field the raw exporter normally leaves fixed. Restore the original file in checkChanges.
    private static void checkLayout(Path file, byte[] bytes, MxcContainer original) throws IOException {
        var target = original.chunks().stream().skip(2).filter(chunk -> chunk.offset() % 256 != 0)
            .findFirst().orElseThrow();
        int gap = 256 - target.offset() % 256;
        byte[] aligned = new byte[bytes.length + gap];
        System.arraycopy(bytes, 0, aligned, 0, target.offset());
        System.arraycopy(bytes, target.offset(), aligned, target.offset() + gap, bytes.length - target.offset());
        aligned[descriptorEnd(original, target) - 32 - 1] = 8;
        var direct = installFixture(file, aligned, original);
        var shifted = direct.metadata().chunkInfo(target.name());
        if (shifted.offset() != target.offset() + gap || !Arrays.equals(original.payload(target.name()),
            direct.prepare(List.of(shifted), () -> false).payload(target.name())))
            throw new AssertionError("Wrong aligned member");
        aligned[shifted.offset() - 1] = 1;
        Files.write(file, aligned);
        reject(() -> direct.prepare(List.of(shifted), () -> false), "nonzero selected alignment gap");

        var compressed = original.chunks().stream().filter(chunk -> chunk.encoding().equals("zstd"))
            .findFirst().orElseThrow();
        var button = original.chunkInfo("thumb-button");
        var oversized = bytes.clone();
        int remaining = (int) ModelFileValidator.maxDecompressedBytes() - original.chunkInfo("manifest").size();
        ByteBuffer.wrap(oversized).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(descriptorEnd(original, compressed) - 32 - 1 - 2 * Integer.BYTES, remaining);
        // The earlier button is damaged. A full preflight must reject the combined size before reading it.
        oversized[button.offset()] ^= 1;
        var large = installFixture(file, oversized, original);
        var selection = List.of(button, large.metadata().chunkInfo(compressed.name()));
        try {
            large.prepare(selection, () -> false);
        } catch (IOException expected) {
            if (!"MXC exceeds expanded model budget".equals(expected.getMessage())) throw expected;
            return;
        }
        throw new AssertionError("Accepted oversized selection");
    }

    private static int descriptorEnd(MxcContainer original, Chunk target) throws IOException {
        int end = original.chunkInfo("verification").offset();
        var chunks = original.chunks();
        for (int i = chunks.size() - 1; i >= 0; i--) {
            var chunk = chunks.get(i);
            if (chunk.equals(target)) return end;
            end -= 2 + chunk.name().length() + chunk.encoding().length() + 3 * Integer.BYTES + 1 + 32;
        }
        throw new AssertionError("Missing fixture descriptor");
    }

    private static MxcCatalogSource installFixture(Path file, byte[] bytes, MxcContainer original) throws IOException {
        int proof = original.chunkInfo("verification").offset();
        var hash = Blake3.initHash().update(Arrays.copyOf(bytes, proof)).doFinalize(32);
        System.arraycopy(hash, 0, bytes, proof, hash.length);
        Files.write(file, bytes);
        var source = ModelIndexCache.Source.of(ModelIndexCache.Scanner.OPEN_YSM, file.getParent(), file);
        return new MxcCatalogSource(source, new MxcContainer(bytes));
    }

    @FunctionalInterface
    private interface Read {

        void run() throws IOException;
    }

    private static void reject(Read read, String reason) throws IOException {
        try {
            read.run();
        } catch (FileSystemException | ClosedChannelException unexpected) {
            throw new AssertionError("Content failure misclassified as file access: " + reason, unexpected);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Accepted " + reason);
    }

    private static void accessFailure(Read read) throws IOException {
        try {
            read.run();
        } catch (FileSystemException expected) {
            return;
        }
        throw new AssertionError("Missing source was not an access failure");
    }

    private static void cancel(Read read) throws IOException {
        try {
            read.run();
        } catch (CancellationException expected) {
            return;
        }
        throw new AssertionError("Completed withdrawn model read");
    }
}
