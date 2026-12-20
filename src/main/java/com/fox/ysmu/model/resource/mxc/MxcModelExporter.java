package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import com.fox.ysmu.model.resource.pojo.RawYsmModel;

/**
 * ModelExporter.java:44-151. Called only by the integrated server's authorized export service. The caller
 * owns the exact catalog selection and supplies a synchronous commit gate. Input and preview are borrowed.
 */
public final class MxcModelExporter {

    private MxcModelExporter() {}

    @FunctionalInterface
    public interface Commit {

        void run() throws IOException;
    }

    @FunctionalInterface
    public interface CommitGate {

        void commit(Commit action) throws IOException;
    }

    /** Folder and materialized archive sources. Historical binary and network payloads are not raw sources. */
    public static Path export(RawYsmModel source, byte[] generatedPreviewPng, Path output, String extra,
        CommitGate gate) throws IOException {
        if (source == null || source.formatVersion != 65535 || source.nativeOwner != null)
            throw new IOException("Export requires an admitted raw model source");
        var writer = new MxcContainerWriter(source.properties.stableModelId, source.metadata.name);
        byte[] manifest = new MxcRawModelWriter(source, writer).assemble(generatedPreviewPng, exportInfo(extra));
        return publish(writer, manifest, output, gate);
    }

    /**
     * Re-export keeps stored media, declarations, model identity, author metadata and access flags byte-stable.
     * DirectContainerAdmission requires a verified embedded thumbnail, which wins over a generated one.
     */
    public static Path exportContainer(Path input, byte[] generatedPreviewPng, Path output, String extra,
        CommitGate gate) throws IOException {
        if (Files.size(input) > 128L * 1024 * 1024) throw new IOException("MXC source exceeds 128 MiB");
        if (Files.exists(output) && Files.isSameFile(input, output))
            throw new IOException("Cannot export over the original model source");
        return exportContainer(Files.readAllBytes(input), generatedPreviewPng, output, extra, gate);
    }

    /**
     * ModelExporter.java:58-72 borrows the exact selected representation. Keep the service's checked bytes
     * through verification and commit, even if the source path changes while the worker is running.
     */
    public static Path exportContainer(byte[] input, byte[] generatedPreviewPng, Path output, String extra,
        CommitGate gate) throws IOException {
        var source = new MxcContainer(input);
        if (!source.currentSchema()) throw new IOException("Direct export requires the current MXC model schema");
        var admitted = MxcModelReader.read(source);
        var writer = new MxcContainerWriter(admitted.properties.stableModelId, admitted.metadata.name);
        byte[] manifest = source.payload("manifest");
        byte[] info = MixelMessage.read(manifest)
            .bytes(3);
        byte[] updated = MxcProto.replaceMessage(manifest, 3, MxcProto.replaceMessage(info, 5, exportInfo(extra)));
        for (var chunk : source.chunks()) {
            if ("verification".equals(chunk.name()) || "manifest".equals(chunk.name())) continue;
            writer.copyVerified(source, chunk);
        }
        return publish(writer, updated, output, gate);
    }

    private static byte[] exportInfo(String extra) {
        return new MxcProto().number(
            1,
            Instant.now()
                .getEpochSecond())
            .text(2, Objects.requireNonNullElse(extra, ""))
            .encode();
    }

    private static Path publish(MxcContainerWriter writer, byte[] manifest, Path output, CommitGate gate)
        throws IOException {
        Objects.requireNonNull(gate, "commit gate");
        var destination = output.toAbsolutePath()
            .normalize();
        Files.createDirectories(destination.getParent());
        var temporary = destination.resolveSibling(destination.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            writer.write(temporary, manifest);
            writer.verify(new MxcContainer(Files.readAllBytes(temporary)), manifest);
            gate.commit(
                () -> Files
                    .move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
            if (Files.exists(temporary)) throw new IOException("Export commit gate did not publish the model");
            return destination;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
