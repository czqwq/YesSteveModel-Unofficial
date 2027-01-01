package com.fox.ysmu.client.preview;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

import com.fox.ysmu.client.sync.AssetRange;
import com.fox.ysmu.model.preview.PackCover;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.network.message.PresentationPacket;
import com.fox.ysmu.network.message.PresentationPacket.Delivery;
import com.fox.ysmu.network.message.PresentationPacket.Icon;
import com.fox.ysmu.network.message.PresentationPacket.Key;
import com.fox.ysmu.network.message.PresentationPacket.Member;
import com.fox.ysmu.network.message.PresentationPacket.Page;
import com.fox.ysmu.network.message.PresentationPacket.Part;
import com.fox.ysmu.network.message.PreviewPacket;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.util.ThreadTools;

/**
 * ClientAssetRepository.java:367-394,461-485,580-639. Collect all visible misses before submitting,
 * retire pages with their client session, and keep preview absence distinct from unavailable images.
 */
final class ClientPresentations {

    record Result(byte[] data, Status status) {}

    // ClientAssetTransfer.java:88,674-693. Limit ready worker publications per client tick.
    private static final int PUBLICATION_BUDGET = 32;

    private record Request(IntFunction<Member> member, CompletableFuture<Result> result) {}

    private static final class Pending {

        final Request request;
        AssetRange range;
        CompletableFuture<Result> assembly;
        int size;
        Status empty;
        boolean delivered;

        Pending(Request request, Member member) {
            this.request = request;
            this.range = new AssetRange(member.limit(), member.preview() == null);
        }
    }

    private final LongSupplier ids;
    private final Consumer<Page> send;
    private final LongConsumer cancel;
    private final Executor worker;
    private final List<Request> waiting = new ArrayList<>();
    private final Map<Key, Pending> active = new HashMap<>();
    private long transfer;
    private long touched;
    private int records;
    private int stored;
    private int remaining;

    ClientPresentations(LongSupplier ids, Consumer<Page> send, LongConsumer cancel) {
        this(ids, send, cancel, task -> ThreadTools.THREAD_POOL.execute(task));
    }

    ClientPresentations(LongSupplier ids, Consumer<Page> send, LongConsumer cancel, Executor worker) {
        this.ids = ids;
        this.send = send;
        this.cancel = cancel;
        this.worker = worker;
    }

    private CompletableFuture<Result> enqueue(IntFunction<Member> member) {
        var request = new Request(member, new CompletableFuture<>());
        waiting.add(request);
        return request.result;
    }

    CompletableFuture<Result> preview(PreviewKey key) {
        Objects.requireNonNull(key);
        return enqueue(slot -> new Member(slot, key));
    }

    CompletableFuture<byte[]> cover(PackCover cover) {
        Objects.requireNonNull(cover);
        return image(enqueue(slot -> new Member(slot, cover)), false);
    }

    CompletableFuture<byte[]> icon(Icon icon) {
        Objects.requireNonNull(icon);
        return image(enqueue(slot -> new Member(slot, icon)), true);
    }

    private static CompletableFuture<byte[]> image(CompletableFuture<Result> source, boolean requireIcon) {
        var image = source.thenApply(result -> {
            // ClientAssetRepository.java:716-718. Existing pack buttons use null for the generic cover.
            if (requireIcon && result.status == Status.UNAVAILABLE)
                throw new CompletionException(new IOException("Remote presentation icon is unavailable"));
            return result.data;
        });
        image.whenComplete((data, error) -> { if (image.isCancelled()) source.cancel(false); });
        return image;
    }

    boolean pending() {
        return !waiting.isEmpty() || !active.isEmpty();
    }

    void tick(boolean probesDone) {
        tick(probesDone, send);
    }

    void tick(boolean probesDone, Consumer<Page> submit) {
        if (!active.isEmpty()) {
            publishReady();
            if (active.values()
                .stream()
                .allMatch(item -> item.request.result.isDone())) {
                if (remaining == 0) active.clear();
                else abort(new IOException("Presentation page closed"), true);
            } else if (remaining > 0 && records > 0 && ClientPreviews.expired(touched)) {
                abort(new IOException("Presentation page timed out"), true);
            }
        }
        if (!active.isEmpty() || !probesDone) return;
        waiting.removeIf(request -> request.result.isDone());
        if (waiting.isEmpty()) return;
        // ClientAssetTransfer.java:917-945. One ID per child page. Preserve each member's slot after sorting.
        var candidates = new ArrayList<Member>();
        for (int i = 0; i < waiting.size() && i < PresentationPacket.MAX_MEMBERS; i++)
            candidates.add(waiting.get(i).member.apply(i));
        var page = new Page(ids.getAsLong(), PresentationPacket.firstPage(candidates));
        for (var member : page.members()) {
            var request = waiting.set(
                member.key()
                    .slot(),
                null);
            active.put(member.key(), new Pending(request, member));
        }
        waiting.removeIf(request -> request == null);
        transfer = page.id();
        // ClientAssetTransfer.java:408-432,459-482. A submitted page may still be queued behind a
        // model. Start the 1.7 idle timer only on its first accepted member or fragment.
        records = 0;
        stored = 0;
        remaining = active.size();
        try {
            submit.accept(page);
        } catch (RuntimeException failure) {
            abort(failure, false);
        }
    }

    // ClientAssetTransfer.java:435-493. Duplicates count towards the record budget but not towards unique bytes.
    void receive(Part part) {
        if (part.id() != transfer || active.isEmpty() || remaining == 0) return;
        try {
            Pending item = active.get(part.key());
            if (item == null || ++records > PresentationPacket.MAX_RECORDS)
                throw new IOException("Unknown or excessive presentation fragment");
            if (part.delivery() == Delivery.DATA) {
                if (item.empty != null) throw new IOException("Conflicting presentation outcome");
                int added = item.range.accept(part.offset(), part.last(), part.bytes());
                if (added > PresentationPacket.MAX_BYTES - stored) throw new IOException("Presentation page too large");
                stored += added;
                item.size += added;
                if (added > 0) touched = System.nanoTime();
                if (item.range.complete() && !item.delivered) assemble(item);
            } else {
                var status = part.delivery() == Delivery.UNAVAILABLE ? Status.UNAVAILABLE
                    : part.repair() ? Status.OK : Status.UNAUTHORIZED;
                if (!item.range.empty() || item.empty != null && item.empty != status)
                    throw new IOException("Conflicting empty presentation outcome");
                if (!item.delivered) {
                    touched = System.nanoTime();
                    item.empty = status;
                    received(item);
                    item.request.result.complete(new Result(null, status));
                }
            }
        } catch (IOException failure) {
            abort(failure, true);
        }
    }

    // ClientAssetTransfer.java:483-488,568-574 and ClientAssetRepository.java:723-745. In 1.7 the
    // owner is the render thread. A terminal range is immutable, even when identical fragments replay.
    // Bound inline copies to one 1.7 fragment and let small peers publish while a larger image is copied.
    private void assemble(Pending item) throws IOException {
        var output = item.request.result;
        var range = item.range;
        if (output.isDone()) {
            received(item);
        } else if (item.size <= PreviewPacket.FRAGMENT_BYTES) {
            var data = range.assemble();
            received(item);
            output.complete(new Result(data, Status.OK));
        } else {
            try {
                item.assembly = CompletableFuture.supplyAsync(() -> {
                    if (output.isDone()) return null;
                    try {
                        return new Result(range.assemble(), Status.OK);
                    } catch (IOException failure) {
                        throw new CompletionException(failure);
                    }
                }, worker);
            } catch (RuntimeException failure) {
                received(item);
                output.completeExceptionally(failure);
                return;
            }
            received(item);
        }
    }

    private void received(Pending item) {
        item.delivered = true;
        if (--remaining != 0) return;
        // ClientAssetTransfer.java:568-574. Once the network page has ended there can be no more
        // duplicate checks. Keep only the jobs' own input ranges until their copies have finished.
        if (active.values()
            .stream()
            .noneMatch(peer -> peer.assembly != null)) active.clear();
        else active.values()
            .forEach(peer -> peer.range = null);
    }

    private void publishReady() {
        long owner = transfer;
        int budget = PUBLICATION_BUDGET;
        for (var item : active.values()) {
            var job = item.assembly;
            if (job == null) continue;
            var output = item.request.result;
            if (output.isDone()) {
                item.assembly = null;
                job.cancel(false);
            } else if (job.isDone()) {
                item.assembly = null;
                // Only this client thread completes the public request. Never wait here.
                try {
                    output.complete(job.getNow(null));
                } catch (CompletionException failure) {
                    output.completeExceptionally(failure.getCause());
                }
                // Completion can close a page or change a catalog synchronously.
                if (active.isEmpty() || transfer != owner || --budget == 0) return;
            }
        }
    }

    void failed(long id, Status status) {
        if (id == transfer && remaining > 0) abort(new IOException("Presentation failed: " + status), false);
    }

    private void abort(Throwable reason, boolean notify) {
        if (active.isEmpty()) return;
        var requests = new ArrayList<>(active.values());
        active.clear();
        // ClientAssetTransfer.java:577-597. Cancellation is best effort. A closing transport must not
        // prevent local completion. Release the old ID before a callback can submit a new page.
        if (notify && remaining > 0) {
            try {
                cancel.accept(transfer);
            } catch (RuntimeException ignored) {}
        }
        for (var item : requests) {
            if (item.assembly != null) item.assembly.cancel(false);
            item.request.result.completeExceptionally(reason);
        }
    }

    void retire() {
        retire(false);
    }

    void retire(boolean notifyServer) {
        var queued = List.copyOf(waiting);
        waiting.clear();
        abort(new IOException("Presentation session retired"), notifyServer);
        for (var request : queued) request.result.cancel(false);
    }
}
