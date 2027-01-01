package com.fox.ysmu.client.sync;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

import net.minecraft.network.NetworkManager;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.RemoteModelStore;
import com.fox.ysmu.model.resource.mxc.RenderTargetChunkPlan;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.network.message.MxcAssetPacket.Page;
import com.fox.ysmu.network.message.MxcAssetPacket.Part;
import com.fox.ysmu.network.message.MxcAssetPacket.Prefix;
import com.fox.ysmu.network.sync.OpenYsmAssetChannel;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * ClientAssetTransfer.java:148-184,512-546,714-735. One child page is outstanding per demand.
 * RemoteModelContent.java:109-148,182-203 probes storage and verifies missing chunks on the preparation
 * executor. A 1.7.10 download permit covers that work as well as the final legacy model projection.
 */
@SideOnly(Side.CLIENT)
public final class ClientMxcTransfers {

    record Transport(Consumer<Page> request, LongConsumer cancel) {}

    @FunctionalInterface
    interface PrefixReceiver {

        void accept(Prefix prefix, byte[] bytes) throws IOException;
    }

    private final NetworkManager connection;
    private final long generation;
    private final OpenYsmAssetChannel channel;
    private final Transport wire;
    private final Map<Long, Incoming> active = new HashMap<>();
    private final Set<Flight<?>> requests = new HashSet<>();
    private final ArrayDeque<Runnable> outbound = new ArrayDeque<>();
    private volatile boolean closed;
    private long sequence;

    ClientMxcTransfers(NetworkManager connection, long generation, OpenYsmAssetChannel channel, Transport test) {
        this.connection = connection;
        this.generation = generation;
        this.channel = channel;
        this.wire = test != null ? test
            : new Transport(
                page -> NetworkHandler.CHANNEL.sendToServer(new MxcAssetPacket.Request(page, channel)),
                id -> NetworkHandler.CHANNEL.sendToServer(MxcAssetPacket.Request.cancel(id, channel)));
    }

    boolean matches(NetworkManager manager) {
        return !closed && connection == manager && generation == ClientModelManager.currentGeneration();
    }

    public static OpenYsmAssetChannel channel(NetworkManager connection) {
        var owner = OpenYsmModelSyncClient.mxcTransfers(connection);
        return owner == null ? null : owner.channel;
    }

    public static void receive(NetworkManager connection, OpenYsmAssetChannel channel, Part part) {
        var owner = OpenYsmModelSyncClient.mxcTransfers(connection);
        if (owner != null && owner.channel == channel) owner.accept(part);
    }

    static void receive(NetworkManager connection, Part part) {
        receive(connection, channel(connection), part);
    }

    // ClientAssetTransfer.java:75-81,148-160,764-779,917-963. Page templates snapshot the ordered
    // action. Only a live child gets a transfer id, shared with the single-model and chunk paths.
    CompletableFuture<Void> fetchPrefixes(List<Prefix> prefixes, BooleanSupplier current, Executor worker,
        PrefixReceiver receiver) {
        var fetch = new PrefixFetch(current, worker, receiver);
        try {
            fetch.requireCurrent();
            Objects.requireNonNull(worker);
            Objects.requireNonNull(receiver);
            fetch.pages = MxcAssetPacket.metadataPages(() -> 1L, prefixes)
                .iterator();
            send(fetch, fetch.pages.next());
        } catch (RuntimeException | Error failure) {
            fetch.result.completeExceptionally(failure);
        }
        return fetch.result;
    }

    // ClientAssetTransfer.java:616-631,651-692. Forge 1.7 model workers can send concurrently. A single
    // drainer preserves transfer id order without invoking the transport or an inline receiver under our lock.
    private void dispatch(Runnable operation) {
        synchronized (this) {
            outbound.addLast(operation);
            if (outbound.size() > 1) return;
        }
        while (operation != null) {
            operation.run();
            synchronized (this) {
                outbound.removeFirst();
                operation = outbound.peekFirst();
            }
        }
    }

    private void send(Flight<?> fetch, Page template) {
        synchronized (this) {
            if (closed || fetch.cancelled || fetch.result.isDone())
                throw new CancellationException("Retired MXC request");
            requests.add(fetch);
        }
        dispatch(() -> {
            Incoming incoming = null;
            try {
                fetch.requireCurrent();
                synchronized (this) {
                    if (closed || fetch.cancelled || fetch.result.isDone())
                        throw new CancellationException("Retired MXC request");
                    // ClientAssetTransfer.java:740-751. The server compares ids as unsigned longs.
                    if (sequence == -1L) throw new IOException("MXC transfer id space exhausted");
                    incoming = new Incoming(fetch, template.withId(++sequence));
                    active.put(incoming.page.id(), incoming);
                    fetch.waiting = incoming;
                }
                wire.request.accept(incoming.page);
            } catch (Throwable failure) {
                synchronized (this) {
                    if (incoming != null && active.remove(incoming.page.id(), incoming)) fetch.waiting = null;
                }
                fetch.result.completeExceptionally(failure);
            }
        });
    }

    void accept(Part part) {
        Incoming incoming;
        Throwable failure = null;
        synchronized (this) {
            incoming = active.get(part.id());
            if (incoming == null) return;
            try {
                if (part.failed()) throw new IOException("MXC request refused or source unavailable");
                if (!incoming.accept(part)) return;
            } catch (IOException | RuntimeException invalid) {
                failure = invalid;
            }
            active.remove(part.id());
            incoming.fetch.waiting = null;
        }
        // Never run a continuation or acquire the catalog lock while holding the page lock.
        if (failure != null) {
            if (!part.failed()) cancelPage(part.id());
            incoming.fetch.result.completeExceptionally(failure);
        } else {
            incoming.fetch.schedule(() -> incoming.fetch.delivered(incoming));
        }
    }

    private void cancelPage(long id) {
        dispatch(() -> {
            try {
                if (connection == null || OpenYsmModelSyncClient.mxcTransfers(connection) == this)
                    wire.cancel.accept(id);
            } catch (RuntimeException | Error unavailable) {
                ysmu.LOG.debug("Could not cancel MXC request {}", id, unavailable);
            }
        });
    }

    // ResourceDispatchWorker.java:244-268,315-327 and ClientAssetTransfer.java:408-432,714-735.
    // Queued pages can wait behind a whole model on this connection. The 1.7 idle guard covers
    // gaps within a page only. Detach exactly that page before running any completion callbacks.
    void expire(long now, long timeout) {
        List<Incoming> timedOut = null;
        List<Fetch> prefixes = null;
        synchronized (this) {
            if (active.isEmpty()) return;
            var pages = active.values()
                .iterator();
            while (pages.hasNext()) {
                var incoming = pages.next();
                if (incoming.bytes == 0 || now - incoming.touched < timeout) {
                    // A hot 1.7 catalog can share its uncached prefix between an image and a target.
                    // The image still owns its wait after target release, but loses it on revocation.
                    if (incoming.fetch instanceof Fetch fetch && incoming.page.chunks()
                        .isEmpty()) {
                        if (prefixes == null) prefixes = new ArrayList<>();
                        prefixes.add(fetch);
                    }
                    continue;
                }
                pages.remove();
                incoming.fetch.waiting = null;
                if (timedOut == null) timedOut = new ArrayList<>();
                timedOut.add(incoming);
            }
        }
        // ClientAssetRepository.java:723-734,761-773 and ClientAssetTransfer.java:713-735. Query
        // the catalog and run cancellation callbacks outside the page lock.
        if (prefixes != null) {
            for (var prefix : prefixes) if (prefix.stopped()) prefix.cancel();
        }
        if (timedOut == null) return;
        for (var incoming : timedOut) {
            cancelPage(incoming.page.id());
            incoming.fetch.result.completeExceptionally(new IOException("MXC page stalled after first data"));
        }
    }

    void close() {
        List<Flight<?>> queued;
        synchronized (this) {
            // ClientAssetTransfer.java:414-432 detaches the sender on close. A real connection must
            // never send old page ids through a newer catalog's transport.
            if (closed) return;
            closed = true;
            queued = List.copyOf(requests);
        }
        queued.forEach(Flight::cancel);
    }

    @FunctionalInterface
    private interface Step {

        void run() throws IOException;
    }

    // ClientAssetTransfer.java:89-96,414-432,695-735. A page may be fully assembled and waiting on
    // the worker when the catalog closes, so its request outlives the active child id.
    private abstract class Flight<T> {

        private final BooleanSupplier current;
        private final StorageTrace.Origin trace = StorageTrace.capture();
        final Executor worker;
        final CompletableFuture<T> result = new CompletableFuture<>();
        volatile boolean cancelled;
        private Incoming waiting;
        Iterator<Page> pages;

        Flight(BooleanSupplier current, Executor worker) {
            this.current = current;
            this.worker = worker;
            result.whenComplete((unused, failure) -> {
                synchronized (ClientMxcTransfers.this) {
                    requests.remove(this);
                }
                if (failure != null) detach();
            });
        }

        final boolean stopped() {
            return closed || cancelled || result.isDone() || !current.getAsBoolean();
        }

        final void requireCurrent() {
            if (stopped()) throw new CancellationException("Retired MXC request");
        }

        final void schedule(Step step) {
            try {
                worker.execute(() -> {
                    try (var binding = trace == null ? StorageTrace.use(ResourceTrace.client())
                        : StorageTrace.bind(trace)) {
                        requireCurrent();
                        step.run();
                    } catch (Throwable failure) {
                        result.completeExceptionally(failure);
                    }
                });
            } catch (RuntimeException | Error rejected) {
                result.completeExceptionally(rejected);
            }
        }

        abstract void delivered(Incoming incoming) throws IOException;

        final boolean detach() {
            Incoming incoming;
            synchronized (ClientMxcTransfers.this) {
                incoming = waiting;
                if (incoming == null) return false;
                active.remove(incoming.page.id(), incoming);
                waiting = null;
            }
            cancelPage(incoming.page.id());
            return true;
        }

        void cancel() {
            cancelled = true;
            result.cancel(false);
        }
    }

    // RemoteCatalogActivation.java:59-169. Assemble one bounded page before handing its exact members
    // to the 1.7 preparation worker. A retired activation cannot publish a later slot or request another page.
    private final class PrefixFetch extends Flight<Void> {

        private final PrefixReceiver receiver;

        PrefixFetch(BooleanSupplier current, Executor worker, PrefixReceiver receiver) {
            super(current, worker);
            this.receiver = receiver;
        }

        @Override
        void delivered(Incoming incoming) throws IOException {
            var members = incoming.page.prefixes();
            for (int i = 0; i < members.size(); i++) {
                requireCurrent();
                byte[] bytes = incoming.take(i);
                requireCurrent();
                receiver.accept(members.get(i), bytes);
            }
            requireCurrent();
            if (pages.hasNext()) send(this, pages.next());
            else result.complete(null);
        }
    }

    final class Fetch extends Flight<MxcContainer> {

        private final PreviewKey key;
        private final Identity identity;
        private final Map<String, byte[]> received = new LinkedHashMap<>();
        private volatile CompletableFuture<MxcContainer> prefix;
        private RemoteModelStore.ChunkProbe probe;

        Fetch(PreviewKey key, Identity identity, BooleanSupplier current, Executor worker) {
            super(current, worker);
            this.key = key;
            this.identity = identity;
        }

        void startMetadata(BiConsumer<MxcContainer, Throwable> completion) {
            result.whenComplete(completion);
            schedule(() -> {
                var metadata = RemoteModelStore
                    .probeMetadata(identity.modelId(), identity.containerId(), this::stopped);
                if (metadata.isPresent()) completeMetadata(metadata.get());
                else send(this, new Page(1, key, identity, List.of()));
            });
        }

        void start(RemoteModelImages entry, BiConsumer<MxcContainer, Throwable> completion) {
            result.whenComplete(completion);
            try {
                requireCurrent();
                var reader = entry.acquire(ClientMxcTransfers.this, worker);
                prefix = reader;
                reader.whenComplete((metadata, failure) -> {
                    prefix = null;
                    if (failure != null) result.completeExceptionally(failure);
                    else schedule(() -> prepare(entry, metadata));
                });
                if (cancelled) reader.cancel(false);
            } catch (RuntimeException | Error failure) {
                result.completeExceptionally(failure);
            }
        }

        private void completeMetadata(MxcContainer metadata) throws IOException {
            if (metadata.metadataPrefixLength() != identity.prefixLength())
                throw new IOException("MXC metadata length differs from catalog");
            requireCurrent();
            result.complete(metadata);
        }

        private void prepare(RemoteModelImages entry, MxcContainer metadata) throws IOException {
            // ClientModelRenderTargetManager.java:489-502. Only remote bindings acquire missing pages.
            var chunks = RenderTargetChunkPlan.runtimeChunks(metadata);
            var local = entry.localSource();
            if (local != null) {
                var prepared = local.prepare(chunks, this::stopped);
                requireCurrent();
                result.complete(prepared);
                return;
            }
            probe = RemoteModelStore.probeChunks(metadata, chunks, this::stopped);
            if (probe.missing()
                .isEmpty()) {
                var prepared = probe.prepared();
                probe = null;
                requireCurrent();
                result.complete(prepared);
                return;
            }
            // Only dispatch assigns a live transfer id, after all preceding pages have completed.
            pages = MxcAssetPacket.pages(() -> 1L, key, identity, probe.missing())
                .iterator();
            send(this, pages.next());
        }

        @Override
        void delivered(Incoming incoming) throws IOException {
            var chunks = incoming.page.chunks();
            if (chunks.isEmpty()) {
                completeMetadata(
                    RemoteModelStore.commitMetadataPrefix(
                        identity.modelId(),
                        identity.containerId(),
                        incoming.take(0),
                        this::stopped));
                return;
            }
            for (int i = 0; i < chunks.size(); i++) {
                requireCurrent();
                received.put(
                    chunks.get(i)
                        .name(),
                    incoming.take(i));
            }
            if (pages.hasNext()) send(this, pages.next());
            else {
                var prepared = probe.consume(received);
                probe = null;
                requireCurrent();
                result.complete(prepared);
            }
        }

        @Override
        void cancel() {
            cancelled = true;
            var reader = prefix;
            if (reader != null) reader.cancel(false);
            // A running/scheduled model worker owns the download permit until it exits.
            if (detach()) result.cancel(false);
        }
    }

    private static final class Incoming {

        private final Flight<?> fetch;
        private final Page page;
        private final AssetRange[] ranges;
        private int remaining;
        private int records;
        private int bytes;
        private long touched;

        // ClientAssetTransfer.java:325-378. Forge 1.7 slots carry exact byte ranges for both kinds.
        Incoming(Flight<?> fetch, Page page) {
            this.fetch = fetch;
            this.page = page;
            var chunks = page.chunks();
            var prefixes = page.prefixes();
            remaining = chunks.isEmpty() ? prefixes.size() : chunks.size();
            ranges = new AssetRange[remaining];
            for (int i = 0; i < remaining; i++) {
                int length = chunks.isEmpty() ? prefixes.get(i)
                    .identity()
                    .prefixLength()
                    : chunks.get(i)
                        .size();
                ranges[i] = new AssetRange(length, true);
            }
        }

        byte[] take(int slot) throws IOException {
            var range = ranges[slot];
            ranges[slot] = null;
            return range.assemble();
        }

        boolean accept(Part part) throws IOException {
            if (++records > MxcAssetPacket.MAX_RECORDS || part.slot() < 0 || part.slot() >= ranges.length)
                throw new IOException("Invalid MXC fragment slot/count");
            var range = ranges[part.slot()];
            int added = range.accept(part.offset(), part.last(), part.bytes());
            if (added > 0) {
                bytes += added;
                if (bytes > MxcAssetPacket.MAX_BYTES) throw new IOException("MXC page exceeds byte bound");
                touched = System.currentTimeMillis();
                if (range.complete()) remaining--;
            }
            return remaining == 0;
        }
    }
}
