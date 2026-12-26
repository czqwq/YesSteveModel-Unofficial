package com.fox.ysmu.client.preview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewSource;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.network.message.PreviewPacket;
import com.fox.ysmu.network.message.PreviewPacket.Assembly;
import com.fox.ysmu.network.message.PreviewPacket.Frame;
import com.fox.ysmu.network.message.PreviewPacket.Kind;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;

/** Port of PreviewRepairBatch.java:49-228. Consume the server's frozen list one entry at a time. */
final class PreviewRepairBatch {

    private enum Step {
        QUERY,
        NEXT,
        CACHE,
        MAIN,
        RENDER,
        ENCODE,
        ADMISSION,
        UPLOAD,
        RESULT,
        FINISHED
    }

    private final Consumer<Frame> send;
    private final LongSupplier ids;
    private final List<Frame> entries = new ArrayList<>();
    private final Set<PreviewKey> repaired = new HashSet<>();
    private final Set<PreviewKey> seen = new HashSet<>();
    private Step step = Step.QUERY;
    private long id;
    private long touched = System.nanoTime();
    private int index, success, skipped, failed;
    private PreviewKey key;
    private CompletableFuture<byte[]> encoded;
    private Assembly assembly;
    private CompletableFuture<BufferedImage> drawing;
    private byte[] image;
    private int offset;

    PreviewRepairBatch(LongSupplier ids, Consumer<Frame> send) {
        this.ids = ids;
        this.send = send;
        id = ids.getAsLong();
        send.accept(new Frame(Kind.QUERY, id));
    }

    boolean finished() {
        return step == Step.FINISHED;
    }

    void receive(Frame frame) {
        if (finished()) return;
        if (frame.kind() == Kind.AVAILABLE) {
            if (step == Step.QUERY || seen.contains(frame.key())) {
                if (repaired.size() < PreviewPacket.MAX_MEMBERS) repaired.add(frame.key());
            }
            return;
        }
        if (frame.id() != id) return;
        touched = System.nanoTime();
        if (step == Step.QUERY) {
            if (frame.kind() == Kind.MISSING) {
                if (entries.size() >= PreviewPacket.MAX_MEMBERS || !seen.add(frame.key()))
                    abort("Invalid preview list", true);
                else entries.add(frame);
            } else if (frame.kind() == Kind.END && frame.status() == Status.OK) {
                repaired.retainAll(seen);
                step = Step.NEXT;
            } else {
                abort(
                    frame.status()
                        .name(),
                    frame.kind() != Kind.RESULT);
            }
        } else if (step == Step.MAIN && frame.kind() == Kind.MAIN) {
            if (assembly == null) assembly = new Assembly(frame.total());
            if (!assembly.accept(frame)) {
                cancelRequest();
                finish("failed", "Invalid player preview transfer");
                return;
            }
            byte[] data = assembly.completed();
            if (data == null) return;
            assembly = null;
            var item = key;
            step = Step.RENDER;
            drawing = PreviewRenderHost.submit(
                item,
                () -> PreviewSource.decode(item, data),
                () -> step == Step.RENDER && item.equals(key) && current(item));
        } else if (step == Step.ADMISSION && frame.kind() == Kind.ADMITTED) {
            step = Step.UPLOAD;
        } else if (frame.kind() == Kind.RESULT
            && (step == Step.MAIN || step == Step.ADMISSION || step == Step.UPLOAD || step == Step.RESULT)) {
                switch (frame.status()) {
                    case COMMITTED -> finish(
                        step == Step.MAIN ? "failed" : "success",
                        frame.status()
                            .name());
                    case ALREADY_AVAILABLE, STALE, NOT_FOUND -> finish(
                        "skipped",
                        frame.status()
                            .name());
                    default -> finish(
                        "failed",
                        frame.status()
                            .name());
                }
            }
    }

    void tick() {
        if (finished()) return;
        if (ClientPreviews.expired(touched)) {
            if (step == Step.QUERY) abort("Preview query timed out", true);
            else if (step != Step.NEXT) {
                cancelRequest();
                finish("failed", "Preview request timed out");
            }
        }
        if (step == Step.QUERY || finished()) return;
        if (step == Step.NEXT) {
            if (index == entries.size()) {
                summary();
                return;
            }
            touched = System.nanoTime();
            Frame item = entries.get(index++);
            key = item.key();
            if (item.status() != Status.OK) {
                finish(
                    "failed",
                    item.status()
                        .name());
                return;
            }
            if (repaired.remove(key)) {
                finish("skipped", Status.ALREADY_AVAILABLE.name());
                return;
            }
            encoded = CompletableFuture.supplyAsync(() -> {
                try {
                    return PreviewStore.client()
                        .read(item.key());
                } catch (IOException | RuntimeException failedCache) {
                    return null;
                }
            }, ThreadTools.THREAD_POOL);
            step = Step.CACHE;
        }
        // ServerAssetTransfers.java:476-504 authorizes only this player target for management.
        // The legacy catalog can omit restricted models. A conflicting publication is still stale.
        if (!current(key)) {
            cancelRequest();
            finish("skipped", "Catalog identity retired");
            return;
        }
        try {
            switch (step) {
                case CACHE, ENCODE -> {
                    if (!encoded.isDone()) return;
                    image = encoded.join();
                    encoded = null;
                    if (image == null) {
                        var pixels = PreviewRenderHost.ready(key);
                        if (pixels != null) {
                            encode(pixels);
                        } else {
                            id = ids.getAsLong();
                            step = Step.MAIN;
                            touched = System.nanoTime();
                            send.accept(new Frame(Kind.MAIN_REQUEST, id, key, Status.OK));
                        }
                        return;
                    }
                    id = ids.getAsLong();
                    offset = 0;
                    send.accept(Frame.offer(id, key, image.length));
                    step = Step.ADMISSION;
                    touched = System.nanoTime();
                }
                case RENDER -> {
                    if (!drawing.isDone()) return;
                    var pixels = drawing.join();
                    drawing = null;
                    encode(pixels);
                }
                case UPLOAD -> {
                    int end = Math.min(image.length, offset + PreviewPacket.FRAGMENT_BYTES);
                    send.accept(
                        new Frame(
                            Kind.UPLOAD,
                            id,
                            null,
                            Status.OK,
                            image.length,
                            offset,
                            Arrays.copyOfRange(image, offset, end)));
                    offset = end;
                    if (offset == image.length) step = Step.RESULT;
                    touched = System.nanoTime();
                }
                default -> {}
            }
        } catch (IOException | RuntimeException | LinkageError failure) {
            cancelRequest();
            ysmu.LOG.warn("Could not generate preview for {}", key.model(), failure);
            finish("failed", String.valueOf(failure.getMessage()));
        }
    }

    private static boolean current(PreviewKey item) {
        var model = new ResourceLocation(ysmu.MODID, item.model());
        return !ClientModelManager.isModelRegisteredByConnection(model) || item.signature()
            .equals(ClientModelManager.previewContentKey(model));
    }

    private void encode(BufferedImage pixels) {
        try {
            encoded = CompletableFuture.supplyAsync(() -> {
                try {
                    return PreviewStore.encode(pixels);
                } catch (IOException failure) {
                    throw new CompletionException(failure);
                } finally {
                    pixels.flush();
                }
            }, ThreadTools.THREAD_POOL);
            touched = System.nanoTime();
            step = Step.ENCODE;
        } catch (RuntimeException rejected) {
            pixels.flush();
            throw rejected;
        }
    }

    private void finish(String outcome, String reason) {
        switch (outcome) {
            case "success" -> success++;
            case "skipped" -> skipped++;
            default -> failed++;
        }
        ClientPreviews
            .report("item", ModelIdUtil.getModelDisplayName(key.model()), ClientPreviews.message(outcome), reason);
        key = null;
        image = null;
        assembly = null;
        if (drawing != null && !drawing.cancel(false)) drawing.thenAccept(BufferedImage::flush);
        drawing = null;
        // Encoding owns the pixels until its finally block runs, even on cancellation.
        if (encoded != null && step == Step.CACHE) encoded.cancel(false);
        encoded = null;
        step = Step.NEXT;
    }

    // PreviewRepairBatch.java:196-228 and ClientAssetTransfer.java:587-597,714-735. Only an outstanding
    // wire request owns an ID. During local rendering or encoding the preceding operation is already done.
    private void cancelRequest() {
        if (step != Step.QUERY && step != Step.MAIN
            && step != Step.ADMISSION
            && step != Step.UPLOAD
            && step != Step.RESULT) return;
        try {
            send.accept(new Frame(Kind.CANCEL, id));
        } catch (RuntimeException ignored) {
            // A closed channel must not prevent release of the local image and render work.
        }
    }

    void abort(String reason, boolean notifyServer) {
        if (finished()) return;
        if (notifyServer) cancelRequest();
        if (step == Step.QUERY) {
            step = Step.FINISHED;
            ClientPreviews.report("query_failed", reason);
        } else {
            if (key != null) finish("failed", reason);
            summary();
        }
    }

    private void summary() {
        step = Step.FINISHED;
        int total = entries.size();
        ClientPreviews.report("summary", total, success, failed, skipped, total - success - failed - skipped);
        ysmu.LOG.info(
            "Preview repair completed total={} success={} failed={} skipped={} unprocessed={}",
            total,
            success,
            failed,
            skipped,
            total - success - failed - skipped);
    }
}
