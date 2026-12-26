package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.format.LoadingPerf;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.SoundMediaGeneration;
import com.fox.ysmu.model.resource.SoundMediaGeneration.Candidates;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.upload.ModelFileValidator;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.util.concurrent.ExecutionError;
import com.google.common.util.concurrent.UncheckedExecutionException;

/**
 * RawModelImporter.java:94-98 and ModelParser.java:91-107. Compile the catalog's already parsed
 * raw source into its borrowed staging channel. The catalog owns publication and cleanup.
 */
public final class MxcManagedCompiler {

    // RawModelAssembler.java:549-609 groups by the full source hash and derives the serial from its first
    // four bytes. The 1.7 encoder is pure Java. Share identical work across this scan's parallel imports
    // only, without retaining source audio, model names, chunk IDs or any one model's size decision.
    private final Cache<ByteBuffer, Candidates> sounds = CacheBuilder.newBuilder()
        .maximumWeight(16L * 1024 * 1024)
        .weigher((ByteBuffer key, Candidates value) -> Math.max(1024, value.encodedBytes()))
        .build();

    Candidates sounds(ByteBuffer identity, byte[] source) throws IOException {
        MxcContainerWriter.checkInterrupted();
        LoadingPerf.managedAudioRequest();
        try {
            var result = sounds
                .get(identity.asReadOnlyBuffer(), () -> SoundMediaGeneration.prepareManaged(source, identity));
            MxcContainerWriter.checkInterrupted();
            return result;
        } catch (ExecutionException | UncheckedExecutionException | ExecutionError failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IOException("Cannot prepare model audio", cause);
        }
    }

    public record Compiled(MxcContainer container, RawYsmModel projection) {}

    /**
     * ConvertedContainerAdmission.java:36-50. A packaged conversion uses the same private staging
     * channel. Check the build's complete file digest before decoding, then re-read the actual
     * staged representation before publication, just as for an ordinary import.
     */
    public static Compiled stageBuiltin(byte[] bytes, String digest, Map<Integer, byte[]> avatars, FileChannel staging)
        throws IOException {
        MxcContainerWriter.checkInterrupted();
        if (staging.size() != 0 || bytes.length == 0 || bytes.length > MxcContainer.MAX_FILE_SIZE)
            throw new IOException("Invalid builtin staging file");
        var source = new MxcContainer(bytes);
        if (!source.currentSchema() || !source.fileDigest()
            .equals(digest)) throw new IOException("Packaged MXC contents changed");
        staging.position(0);
        var replacements = localAvatars(source, avatars);
        MxcContainer staged;
        if (replacements.isEmpty()) {
            MxcContainerWriter.writeFully(staging, bytes, bytes.length);
            staged = readBack(staging, bytes);
            staged.verifyStagedChunks();
        } else {
            // ModelInfoBuilder.java:112-145, AssetFileWriter.java:87-97. Reuse the manifest
            // only when the image format and dimensions are unchanged. The 1.7 encoder can
            // produce another PNG stream. Recompute lengths, hashes and the container ID.
            // All raw chunks have zero alignment, so the byte delta is identical for every
            // sound candidate in RawModelAssembler.java:595-633.
            var manifest = source.payload("manifest");
            var parsed = new ModelManifestLookup.Parsed(source);
            var writer = new MxcContainerWriter(source.modelId(), parsed.metadata.text(1));
            // Account for the original logical sizes even if a replacement PNG will be smaller.
            long budget = ModelFileValidator.maxDecompressedBytes() - manifest.length;
            for (var chunk : source.chunks()) {
                if (chunk.name()
                    .equals("verification")
                    || chunk.name()
                        .equals("manifest"))
                    continue;
                MxcContainerWriter.checkInterrupted();
                if (chunk.alignmentShift() != 0 || chunk.flags() != 0)
                    throw new IOException("Unsupported builtin MXC layout");
                budget -= MxcContainer.logicalSize(chunk);
                if (budget < 0) throw new IOException("MXC exceeds expanded model budget");
                var image = replacements.get(chunk.name());
                if (image == null) writer.addStoredChunk(chunk, ByteBuffer.wrap(bytes, chunk.offset(), chunk.size()));
                else writer.addDirect(chunk.name(), "PNG", chunk.decoded(), image);
            }
            String id = writer.write(staging, manifest);
            staged = readBack(staging, null);
            if (!id.equals(staged.containerId())) throw new IOException("Builtin MXC revision changed in staging");
            writer.verifyChunks(staged, manifest);
        }
        MxcContainerWriter.checkInterrupted();
        var projection = MxcModelReader.readManaged(staged);
        MxcContainerWriter.checkInterrupted();
        return new Compiled(staged, projection);
    }

    private static Map<String, byte[]> localAvatars(MxcContainer source, Map<Integer, byte[]> avatars)
        throws IOException {
        if (avatars.isEmpty()) return Map.of();
        var authors = source.manifestView().authors;
        var changes = new HashMap<String, byte[]>();
        for (var entry : avatars.entrySet()) {
            MxcContainerWriter.checkInterrupted();
            int index = entry.getKey();
            if (index < 0 || index >= authors.size()) throw new IOException("Invalid builtin author");
            var author = authors.get(index);
            var image = author.avatar();
            var local = ModelImageConverter.avatarToPng(entry.getValue());
            if (image == null || !image.format()
                .equals("PNG") || !local.isPng() || image.width() != local.width || image.height() != local.height)
                throw new IOException("Builtin avatar no longer matches the manifest");
            String name = MxcContainer.blobName(image.blobId());
            if (!Arrays.equals(local.data, source.storedVerified(name))) changes.put(name, local.data);
        }
        return changes;
    }

    /**
     * The caller supplies an eligible, non-intrinsic model before default filtering and an empty
     * read/write channel. RawModelAssembler.java:256-272 compares the emitted clips themselves.
     * Keep the original raw data intact for the port's legacy fallback.
     */
    public Compiled compile(RawYsmModel raw, String source, Consumer<Diagnostic> diagnostics, FileChannel staging)
        throws IOException {
        MxcContainerWriter.checkInterrupted();
        if (raw == null || raw.formatVersion != 65535 || raw.nativeOwner != null)
            throw new IOException("Managed MXC compilation requires an admitted raw model");
        Objects.requireNonNull(diagnostics, "diagnostics");
        if (staging.size() != 0) throw new IOException("Managed MXC staging channel must be empty");
        staging.position(0);
        var writer = new MxcContainerWriter(raw.properties.stableModelId, raw.metadata.name);
        var programs = new MxcProgramWriter(raw.properties, source, diagnostics);
        byte[] manifest = new MxcRawModelWriter(raw, writer, programs, this).assembleManaged();
        String identity = writer.write(staging, manifest);
        var staged = readBack(staging, null);
        if (!identity.equals(staged.containerId())) throw new IOException("Managed MXC revision changed in staging");
        writer.verifyChunks(staged, manifest);
        MxcContainerWriter.checkInterrupted();
        var projection = MxcModelReader.readManaged(staged);
        MxcContainerWriter.checkInterrupted();
        return new Compiled(staged, projection);
    }

    // ConvertedContainerAdmission.java:36-50 and ManagedContainer.java:245-265. Do not reopen a
    // path. The 1.7 projection and the catalog share the verified in-memory container after close.
    private static MxcContainer readBack(FileChannel staging, byte[] expected) throws IOException {
        MxcContainerWriter.checkInterrupted();
        long length = staging.size();
        if (length <= 0 || length > MxcContainer.MAX_FILE_SIZE || length != staging.position())
            throw new IOException("Invalid managed MXC staging length");
        staging.position(0);
        var buffer = ByteBuffer.allocate((int) length);
        while (buffer.position() < length) {
            MxcContainerWriter.checkInterrupted();
            buffer.limit(Math.min(buffer.capacity(), buffer.position() + MxcContainerWriter.IO_BLOCK));
            if (staging.read(buffer) <= 0) throw new IOException("Incomplete managed MXC staging file");
        }
        MxcContainerWriter.checkInterrupted();
        if (staging.size() != length) throw new IOException("Managed MXC staging length changed");
        if (expected != null && !Arrays.equals(expected, buffer.array()))
            throw new IOException("Builtin MXC bytes changed in staging");
        return new MxcContainer(buffer.array());
    }
}
