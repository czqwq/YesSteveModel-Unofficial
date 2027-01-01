package com.fox.ysmu.model.format;

import static com.fox.ysmu.model.ServerModelManager.CACHE_SERVER;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.mxc.MxcManagedCompiler;
import com.fox.ysmu.model.resource.mxc.MxcManagedSupport;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.ysmu;

/**
 * RawModelImporter.java:63-109 and ModelSourceResolver.java:116-164,189-222,262-276. Compile a
 * captured source once. The converted object, declarations and 1.7 compatibility cache must all
 * describe the admitted container. Only the completed result can enter the catalog or index.
 */
record ManagedModelConversion(ServerModelInfo info, OpenYsmSyncInfo sync, ConfigDeclarations declarations,
    List<Diagnostic> diagnostics) {

    @Nullable
    static ManagedModelConversion prepare(MxcManagedCompiler compiler, RawYsmModel raw, Path root, String location,
        List<Diagnostic> warnings) throws Exception {
        return prepare(root, location, raw.modelId, () -> {
            if (!MxcManagedSupport.canCompile(raw)) return null;
            var diagnostics = new ArrayList<>(warnings);
            return new Candidate(
                raw.properties.stableModelId,
                raw.properties.sha256,
                diagnostics,
                channel -> compiler.compile(raw, location, diagnostics::add, channel));
        });
    }

    @Nullable
    static ManagedModelConversion builtin(Path root, String location, String modelId, String key) throws Exception {
        return prepare(root, location, modelId, () -> {
            var packed = BuiltinMxc.read(key, BuiltinMxc.class::getResourceAsStream);
            if (packed == null) return null;
            return new Candidate(
                packed.modelId(),
                packed.revision(),
                packed.diagnostics(),
                channel -> MxcManagedCompiler
                    .stageBuiltin(packed.bytes(), packed.fileDigest(), packed.sourceAvatars(), channel));
        });
    }

    @FunctionalInterface
    private interface Staging {

        MxcManagedCompiler.Compiled write(FileChannel channel) throws IOException;
    }

    private record Candidate(String stableModelId, String revision, List<Diagnostic> diagnostics, Staging staging) {}

    @FunctionalInterface
    private interface Input {

        @Nullable
        Candidate get() throws IOException;
    }

    @Nullable
    private static ManagedModelConversion prepare(Path root, String location, String modelId, Input input)
        throws Exception {
        try {
            Candidate candidate = input.get();
            if (candidate == null) return null;
            Path pool = MxcCatalogSource.convertedDirectory(CACHE_SERVER);
            var parent = DirectoryAccess.ensureDirectory(pool);
            if (!pool.equals(parent.label())) throw new IOException("Converted model directory changed");
            // ManagedContainer.java:61-97,245-265. CREATE_NEW owns the unique, unpublished object.
            // The index publishes its name. Never truncate a previously installed production.
            var file = parent.createFile(
                UUID.randomUUID()
                    .toString()
                    .replace("-", ""));
            boolean accepted = false;
            try {
                MxcManagedCompiler.Compiled compiled;
                try (file) {
                    compiled = candidate.staging.write(file.channel());
                    file.channel()
                        .force(true);
                }
                var source = MxcCatalogSource.managed(file.path(), compiled.container(), candidate.revision);
                if (!file.identity()
                    .equals(parent.fileIdentity(file.name())))
                    throw new IOException("Converted model replaced during admission");
                var projection = compiled.projection();
                if (!source.modelId()
                    .equals(candidate.stableModelId)
                    || !source.modelId()
                        .equals(projection.properties.stableModelId)
                    || !source.containerId()
                        .equals(projection.properties.sha256)
                    || !RawYsmModelAdapter.isBridgeable(projection)
                    || !RawYsmModelAdapter.isBinaryPayloadBridgeable(projection))
                    throw new IOException("Converted model does not match the admitted source");

                // RawModelAssembler.java:147-165. Source identity is independent of the container
                // revision. ConfigDeclarations, ClientRoamingKeys and ModelExportService in this port
                // also consume the original 32-digit revision, even when opening the v32 projection.
                projection.modelId = modelId;
                projection.properties.sha256 = candidate.revision;
                var info = RawYsmModelAdapter.toServerModelInfo(projection, modelId);
                info.setMxcSource(source);
                var declarations = ConfigDeclarations.from(
                    WheelDeclarations.from(projection.properties)
                        .values());
                var sync = ModelCacheWriter.writeOpenYsm(projection, modelId, root, source.production());
                var converted = new ManagedModelConversion(
                    info,
                    sync,
                    declarations,
                    List.copyOf(candidate.diagnostics));
                accepted = true;
                return converted;
            } finally {
                if (!accepted) {
                    try {
                        parent.delete(file.name(), file.identity());
                    } catch (IOException cleanup) {
                        ysmu.LOG.warn("Could not release uninstalled converted model {}", file.path(), cleanup);
                    }
                }
            }
        } catch (InterruptedException | ClosedByInterruptException | InterruptedIOException interrupted) {
            Thread.currentThread()
                .interrupt();
            throw interrupted;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception | LinkageError failure) {
            if (Thread.currentThread()
                .isInterrupted()) throw failure;
            // A 1.7 folder can carry data unavailable in the upstream container. The original
            // unfiltered input is still intact, including its JSON-only controller/clip fields.
            ysmu.LOG.warn("Cannot admit MXC for {}, continuing with the source model", location, failure);
            return null;
        }
    }
}
