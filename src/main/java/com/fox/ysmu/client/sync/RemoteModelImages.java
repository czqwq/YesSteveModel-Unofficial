package com.fox.ysmu.client.sync;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.format.MxcCatalogSource;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcPresentation;
import com.fox.ysmu.model.resource.mxc.MxcPresentation.Kind;
import com.fox.ysmu.model.resource.mxc.RemoteModelStore;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.network.message.PresentationPacket.Icon;
import com.fox.ysmu.util.ThreadTools;

/**
 * ClientAssetRepository.java:207-241,313-364,523-555,675-718. A published entry owns its manifest.
 * Display requests share a prefix read, then consult only the exact declared image's cached content.
 * The legacy client can also open a catalog sidecar before any geometry has asked for this prefix.
 */
final class RemoteModelImages {

    final PreviewKey key;
    final Identity identity;
    private final BooleanSupplier current;
    private MxcContainer metadata;
    private MxcCatalogSource local;
    private PrefixLoad loading;

    RemoteModelImages(PreviewKey key, Identity identity, BooleanSupplier current) {
        this.key = key;
        this.identity = identity;
        this.current = current;
    }

    // RemoteCatalogActivation.java:110-119,249-255. The validated manifest belongs to the ready
    // catalog entry. Install it before publishing the entry to image and runtime consumers.
    synchronized void install(MxcContainer verified, MxcCatalogSource source) {
        metadata = verified;
        local = source;
    }

    // ManagedContainer.java:172-186, ClientAssetRepository.java:523-541. A selected local
    // representation remains the source of every read. A failed read must not switch to the server.
    synchronized MxcCatalogSource localSource() throws IOException {
        if (local != null && !local.allowedForTransfer()) throw new IOException("Local MXC policy changed");
        return local;
    }

    CompletableFuture<RawImage> request(ClientMxcTransfers owner, Kind kind, int index,
        Function<Icon, CompletableFuture<byte[]>> request) {
        var load = new ImageLoad(kind, index);
        var source = acquire(owner, ThreadTools.THREAD_POOL);
        load.image.whenComplete((ignored, failure) -> { if (load.image.isCancelled()) source.cancel(false); });
        source.whenComplete((container, failure) -> {
            if (failure != null) load.image.completeExceptionally(failure);
            else load.work(() -> load.probe(container, request));
        });
        return load.image;
    }

    private final class PrefixLoad {

        final ClientMxcTransfers.Fetch fetch;
        final CompletableFuture<MxcContainer> delivered = new CompletableFuture<>();
        int readers;

        PrefixLoad(ClientMxcTransfers owner, Executor worker) {
            fetch = owner.new Fetch(key, identity, current, worker);
        }
    }

    /**
     * RemoteCatalogActivation.java:140-149, ModelRepresentation.java:94,118-120. The catalog entry
     * shares its immutable prefix across the single admitted runtime demand and its visible images.
     * Each caller owns an independent wait. Only the last cancellation retires the transfer.
     */
    CompletableFuture<MxcContainer> acquire(ClientMxcTransfers owner, Executor worker) {
        PrefixLoad load;
        boolean start;
        synchronized (this) {
            if (metadata != null) return CompletableFuture.completedFuture(metadata);
            start = loading == null;
            if (start) loading = new PrefixLoad(owner, worker);
            load = loading;
            load.readers++;
        }
        var reader = load.delivered.thenApply(Function.identity());
        reader.whenComplete((ignored, failure) -> {
            synchronized (this) {
                if (--load.readers != 0 || loading != load) return;
                loading = null;
            }
            load.fetch.cancel();
        });
        if (start) {
            load.fetch.startMetadata((container, failure) -> {
                synchronized (this) {
                    if (loading == load) {
                        if (failure == null) metadata = container;
                        loading = null;
                    }
                }
                if (failure == null) load.delivered.complete(container);
                else load.delivered.completeExceptionally(failure);
            });
        }
        return reader;
    }

    @FunctionalInterface
    private interface Step {

        void run() throws IOException;
    }

    private final class ImageLoad {

        final Kind kind;
        final int index;
        final CompletableFuture<RawImage> image = new CompletableFuture<>();

        ImageLoad(Kind kind, int index) {
            this.kind = kind;
            this.index = index;
        }

        boolean cancelled() {
            return image.isDone() || !current.getAsBoolean();
        }

        void work(Step step) {
            if (image.isDone()) return;
            try {
                ThreadTools.THREAD_POOL.execute(() -> {
                    try (var binding = StorageTrace.use(ResourceTrace.client())) {
                        if (cancelled()) throw new CancellationException("Presentation left the catalog");
                        step.run();
                    } catch (Throwable failure) {
                        image.completeExceptionally(failure);
                    }
                });
            } catch (RuntimeException rejected) {
                image.completeExceptionally(rejected);
            }
        }

        void probe(MxcContainer source, Function<Icon, CompletableFuture<byte[]>> request) throws IOException {
            var chunk = MxcPresentation.find(source, kind, index);
            if (chunk == null) {
                image.complete(null);
                return;
            }
            var selected = localSource();
            if (selected != null) {
                decode(selected.prepare(List.of(chunk), this::cancelled));
                return;
            }
            var probe = RemoteModelStore.probeChunks(source, List.of(chunk), this::cancelled);
            if (probe.missing()
                .isEmpty()) {
                decode(probe.prepared());
                return;
            }
            var icon = new Icon(key, identity, chunk);
            OpenYsmModelSyncClient.scheduleOnClientThread(() -> {
                try {
                    if (cancelled()) throw new CancellationException("Presentation left the catalog");
                    var delivery = request.apply(icon);
                    image.whenComplete((ignored, failure) -> { if (image.isCancelled()) delivery.cancel(false); });
                    delivery.whenComplete((bytes, failure) -> {
                        if (failure != null) image.completeExceptionally(failure);
                        else if (bytes == null) image.completeExceptionally(new IOException("Unavailable MXC image"));
                        else work(() -> decode(probe.finish(Map.of(chunk.name(), bytes))));
                    });
                } catch (Throwable failure) {
                    image.completeExceptionally(failure);
                }
            });
        }

        void decode(MxcContainer prepared) throws IOException {
            var raw = MxcPresentation.read(prepared, kind, index);
            if (cancelled()) throw new CancellationException("Presentation left the catalog");
            image.complete(raw);
        }
    }
}
