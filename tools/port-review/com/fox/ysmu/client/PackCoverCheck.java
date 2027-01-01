package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import javax.imageio.ImageIO;

import net.minecraft.network.NetworkManager;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.gui.button.FolderButton;
import com.fox.ysmu.model.preview.PackCover;

/** Drive the render-owner and worker steps separately, without a Minecraft instance or a GL context. */
public final class PackCoverCheck {

    private static final String FOLDER = "wine_fox/";

    private PackCoverCheck() {}

    public static void main(String[] args) throws Exception {
        var image = new BufferedImage(3, 5, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(1, 2, 0xffc04005);
        var buffer = new ByteArrayOutputStream();
        check(ImageIO.write(image, "png", buffer), "PNG encoder");
        byte[] png = buffer.toByteArray();
        PackCover cover = PackCover.of(FOLDER, png);
        try {
            visiblePage(cover, png);
            retirement(cover, png);
            fallback(cover, png);
            System.out.println("PackCoverCheck PASS");
        } finally {
            ClientPackRegistry.clear();
        }
    }

    private static ClientPackInfo pack(PackCover cover) {
        return new ClientPackInfo(FOLDER, "Fox", "Description", null, null, cover);
    }

    // PackButton.java:37-61 and PageImages.java:176-225,271-305. No acquisition on index receipt,
    // no host publication in a completion callback and no page rebuild when the image arrives.
    private static void visiblePage(PackCover cover, byte[] png) {
        var pack = pack(cover);
        var other = new ClientPackInfo("other/", "Other", "", null, null, PackCover.of("other/", png));
        ClientPackRegistry.accept(List.of(pack, other));
        int version = ClientPackRegistry.version();
        var button = new FolderButton(11, 0, 0, FOLDER, "Fox", pack);
        button.visible = false;
        button.drawButton(null, 0, 0);
        check(!pack.iconAttempted && pack.request == null, "hidden button did not request a cover");
        button.visible = true;
        var source = new Source();
        check(source.draw(pack) == null && source.draw(pack) == null && source.requests == 1, "one request while waiting");
        check(source.worker.isEmpty() && source.reply.complete(png), "transport is independent of decoding");
        check(source.draw(pack) == null && source.worker.size() == 1, "pending preparation uses the default icon");
        source.runWorker();
        check(pack.prepared.getNow(null).getRGB(1, 2) == 0xffc04005 && pack.icon == null && pack.holder == null,
            "worker produced verified pixels without publishing a texture");
        var id = source.draw(pack);
        var holder = pack.holder;
        var texture = pack.resident.get();
        check(id.equals(ClientPackRegistry.iconId(FOLDER)) && id.equals(holder.id()) && texture != null,
            "render owner binds the manager's actual id");
        check(source.draw(pack) == id && holder == pack.holder && pack.request == null && pack.prepared == null,
            "repeated draws keep one registration and release source bytes");
        check(ClientPackRegistry.version() == version && !other.iconAttempted, "no rebuild or off-page request");
        ClientPackRegistry.release(pack);
        check(pack.holder == null && pack.icon == null, "closed page releases the texture use");
        check(id.equals(source.draw(pack)) && pack.resident.get() == texture && source.requests == 1,
            "reopening during retention reuses the same texture without fetching or decoding");
        check(!ClientPackRegistry.iconId("Aa/").equals(ClientPackRegistry.iconId("BB/")),
            "different folders with the same String hash have distinct texture ids");
    }

    // ClientAssetRepository.java:367-373, PageImages.java:123-151,329-342. Tokens can retire at any handoff.
    private static void retirement(PackCover cover, byte[] png) {
        long generation = ClientModelManager.currentGeneration();
        var previous = new NetworkManager(true);
        var current = new NetworkManager(true);
        var old = pack(cover);
        ClientPackRegistry.accept(List.of(old), previous, generation);
        var pending = new Source();
        pending.draw(old);
        var decode = old.prepared;
        ClientPackRegistry.release(old);
        check(pending.reply.isCancelled() && decode.isCancelled() && !pending.reply.complete(png),
            "page close cancels both the transport and dependent preparation");
        var queued = new Source();
        queued.draw(old);
        queued.reply.complete(png);
        decode = old.prepared;
        var replacement = pack(cover);
        ClientPackRegistry.accept(List.of(replacement), current, generation);
        queued.runWorker();
        check(decode.isCancelled() && queued.draw(old) == null && queued.requests == 1 && old.icon == null,
            "replaced page cannot publish or restart a queued decode");
        ClientPackRegistry.disconnected(previous);
        ClientPackRegistry.accept(List.of(old), previous, generation - 1);
        check(ClientPackRegistry.get(FOLDER) == replacement, "late disconnect and stale catalog cannot clear new packs");
        var ready = new Source();
        ready.draw(replacement);
        ready.reply.complete(png);
        ready.runWorker();
        ClientPackRegistry.disconnected(current);
        check(ClientPackRegistry.get(FOLDER) == null && ready.draw(replacement) == null && replacement.icon == null
            && replacement.prepared == null, "disconnect rejects already decoded pixels waiting for publication");
        ClientPackRegistry.accept(List.of(old));
        var waiting = new Source();
        waiting.draw(old);
        ClientPackRegistry.clear();
        check(waiting.reply.isCancelled() && old.request == null, "catalog reset actually cancels the source");
    }

    private static void fallback(PackCover cover, byte[] png) {
        var plain = pack(null);
        var local = new ClientPackInfo("inline/", "Inline", "", null, png);
        ClientPackRegistry.accept(List.of(plain, local));
        var source = new Source();
        check(source.draw(plain) == null && source.draw(local) == null && source.requests == 0,
            "plain folders and legacy inline covers never start a network request");
        source.runWorker();
        check(source.draw(local) != null, "legacy constructor can still publish its image");

        var changed = png.clone();
        changed[changed.length - 1] ^= 1;
        failed(cover, changed, false);
        failed(cover, null, false);
        failed(cover, null, true);
        var invalid = Arrays.copyOf(png, 24);
        failed(PackCover.of(FOLDER, invalid), invalid, false);
    }

    private static void failed(PackCover cover, byte[] bytes, boolean error) {
        var pack = pack(cover);
        ClientPackRegistry.accept(List.of(pack));
        var source = new Source();
        source.draw(pack);
        if (error) source.reply.completeExceptionally(new IOException("test transfer failure"));
        else source.reply.complete(bytes);
        if (!source.worker.isEmpty()) source.runWorker();
        check(source.draw(pack) == null && source.draw(pack) == null && source.requests == 1
            && pack.holder == null && pack.prepared == null && pack.request == null,
            "missing, invalid or failed covers stay generic without retrying every draw");
    }

    private static final class Source {

        final ArrayDeque<Runnable> worker = new ArrayDeque<>();
        final CompletableFuture<byte[]> reply = new CompletableFuture<>();
        int requests;

        ResourceLocation draw(ClientPackInfo pack) {
            return ClientPackRegistry.icon(pack, cover -> {
                check(cover == pack.cover && cover != null, "request uses the advertised descriptor");
                requests++;
                return reply;
            }, worker::add);
        }

        void runWorker() {
            worker.remove().run();
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
