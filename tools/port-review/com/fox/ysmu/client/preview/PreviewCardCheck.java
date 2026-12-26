package com.fox.ysmu.client.preview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.network.message.PresentationPacket.Delivery;
import com.fox.ysmu.network.message.PresentationPacket.Page;
import com.fox.ysmu.network.message.PresentationPacket.Part;
import com.fox.ysmu.network.message.PreviewPacket.Frame;
import com.fox.ysmu.network.message.PreviewPacket.Kind;
import com.fox.ysmu.network.message.S2CPreviewCatalog.Entry;
import com.fox.ysmu.util.ThreadTools;

/** ClientRemotePreviewRepositoryTest.java:249-284,427-460. Drive ordinary cards without a game or GL context. */
public final class PreviewCardCheck {

    private static final ClientPreviews CLIENT = ClientPreviews.INSTANCE;

    private PreviewCardCheck() {}

    public static void verify(PreviewStore store, PreviewKey key) throws Exception {
        try {
            repairCancellation();
            lockedPreview(store);
            try (var card = card(store, key)) {
                card.request();
                var original = submit();
                CLIENT.invalidatePreview(key);
                CLIENT.invalidatePreview(key);
                check(card.waiting(), "a repair notice must not cancel an in-flight image");
                absent(original, true);
                check(card.pending() && !card.waiting() && hints(card).isEmpty(), "stale ABSENT is discarded");
                card.request();
                var retry = submit();
                check(card.waiting() && retry.id() > original.id(), "retry uses a fresh request");
                CLIENT.invalidatePreview(new PreviewKey(key.model(), "o:5:6"));
                CLIENT.invalidatePreview(new PreviewKey("alias", key.signature()));
                absent(retry, false);
                check(!card.pending() && hints(card).equals("preview_contact_admin"),
                    "unrelated notices preserve the current absence and permission");
            }
            try (var card = card(store, key)) {
                card.request();
                check(!card.pending() && !CLIENT.presentations.pending() && hints(card).equals("preview_contact_admin"),
                    "reopening the card reuses this session's absence");
                CLIENT.invalidatePreview(key);
                check(card.pending() && hints(card).isEmpty(), "AVAILABLE also wakes an already absent card");
                card.request();
                absent(submit(), true);
                check(hints(card).equals("preview_repair_command"), "new response supplies the current tooltip");
            }
            CLIENT.retire();
            try (var card = card(store, key)) {
                card.request();
                check(card.waiting(), "catalog or connection retirement forgets prior absences");
                var pixels = new BufferedImage(3, 5, BufferedImage.TYPE_INT_ARGB);
                pixels.setRGB(1, 2, 0xffc04005);
                var bytes = PreviewStore.encode(pixels);
                int split = bytes.length / 2;
                var page = submit();
                var member = page.members().get(0);
                CLIENT.presentations.receive(new Part(page.id(), member.key(), 0, false, Delivery.DATA, false,
                    Arrays.copyOf(bytes, split)));
                CLIENT.invalidatePreview(key);
                CLIENT.presentations.receive(new Part(page.id(), member.key(), split, true, Delivery.DATA, false,
                    Arrays.copyOfRange(bytes, split, bytes.length)));
                var result = (CompletableFuture<?>) field(PreviewCard.class, "result").get(card);
                check(result != null && !card.waiting(), "same-member image still assembles across AVAILABLE");
                var decoded = (BufferedImage) result.get(10, TimeUnit.SECONDS);
                var cached = store.readImage(key);
                check(decoded.getRGB(1, 2) == pixels.getRGB(1, 2) && cached != null
                    && cached.getRGB(1, 2) == pixels.getRGB(1, 2),
                    "valid image remains decodable and cacheable after a repair notice");
                localThumbnail(store, key, cached.getRGB(1, 2));
                cached.flush();
                decoded.flush();
                pixels.flush();
            }
        } finally {
            CLIENT.retire();
            ThreadTools.THREAD_POOL.shutdownNow();
        }
    }

    // ClientPreviewGenerator.java:256-306. A matching local MXC is an authoritative image source.
    // A damaged or disappeared declared image is distinct from a missing optional cache entry.
    private static void localThumbnail(PreviewStore store, PreviewKey key, int cachedColor) throws IOException {
        int authoredColor = 0xff07a352;
        var image = new BufferedImage(3, 5, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(1, 2, authoredColor);
        byte[] source = PreviewStore.encode(image);
        image.flush();
        int[] reads = {0};
        var local = PreviewCard.probe(store, key, () -> {
            reads[0]++;
            return source;
        });
        check(reads[0] == 1 && local.getRGB(1, 2) == authoredColor && authoredColor != cachedColor,
            "authored preview precedes an existing cached reply and reads the local chunk once");
        local.flush();
        var unavailable = new IOException("local MXC was replaced");
        try {
            PreviewCard.probe(store, key, () -> { throw unavailable; });
            throw new AssertionError("an access failure cannot fall back to a cache or presentation page");
        } catch (IOException expected) {
            check(expected == unavailable, "preserve a local thumbnail access failure");
        }
        try {
            PreviewCard.probe(store, key, () -> Arrays.copyOf(source, 16));
            throw new AssertionError("a truncated authored thumbnail cannot fall through as a miss");
        } catch (IOException expected) {
            check(!CLIENT.presentations.pending(), "failed local thumbnail decode does not request a page");
        }
        var fallback = PreviewCard.probe(store, key, null);
        check(fallback != null && fallback.getRGB(1, 2) == cachedColor,
            "a model with no authored thumbnail retains the ordinary preview cache");
        fallback.flush();
    }

    private static void lockedPreview(PreviewStore store) throws Exception {
        var id = new ResourceLocation("ysmu", "locked");
        var key = new PreviewKey(id.getResourcePath(), "o:17:8a");
        var entry = new Entry(key, CatalogLocation.parse("local:locked.mxc"));
        boolean eager = Config.MODEL_SCREEN_EAGER_LOADING;
        try {
            ClientModelAccess.update(Set.of(key.model()), Set.of(), true);
            ClientModelAccess.acceptPreviews(List.of(entry));
            Config.MODEL_SCREEN_EAGER_LOADING = true;
            try (var stale = card(store, key)) {
                check(stale.usePreview(id, true) && !stale.pending(),
                    "revocation closes a previous runtime card before eager loading");
            }
            // Use an isolated empty local store so an accidental render fallback is observable.
            try (var card = card(store, key, new PreviewCard(entry))) {
                var binding = field(PreviewCard.class, "binding").get(card);
                check(card.previewOnly(id) && card.usePreview(id, true) && card.usePreview(id, false),
                    "on an eager screen a locked card still uses an image");
                Config.MODEL_SCREEN_EAGER_LOADING = false;
                field(PreviewCard.class, "hover").setLong(card, 0);
                check(card.usePreview(id, true), "long hover keeps the locked preview static");
                card.tick();
                var result = (CompletableFuture<?>) field(PreviewCard.class, "result").get(card);
                check(result.get(10, TimeUnit.SECONDS) == null, "isolated preview cache miss");
                card.tick();
                check(card.waiting() && !card.rendering() && field(binding.getClass(), "current").get(binding) == null,
                    "no target lease or local render on a locked cache miss");
                var page = submit();
                check(key.equals(page.members().get(0).preview()), "remote request uses the preview-only identity");
                absent(page, false);
                check(hints(card).equals("preview_contact_admin"), "locked card reports missing remote image");
                var replacement = new Entry(new PreviewKey(key.model(), "o:17:8b"), entry.location());
                ClientModelAccess.acceptPreviews(List.of(replacement));
                check(card.usePreview(id, true) && hints(card).isEmpty()
                    && field(PreviewCard.class, "key").get(card) == null, "old revision retires immediately");
                ClientModelAccess.update(Set.of(key.model()), Set.of(key.model()), true);
                check(card.previewOnly(id) && card.usePreview(id, true)
                    && field(binding.getClass(), "current").get(binding) == null,
                    "an old presentation card cannot acquire the newly granted model");
            }
        } finally {
            Config.MODEL_SCREEN_EAGER_LOADING = eager;
            ClientModelAccess.clear();
            CLIENT.retire();
        }
    }

    private static void repairCancellation() throws ReflectiveOperationException {
        var sent = new ArrayList<Frame>();
        var query = new PreviewRepairBatch(() -> 1L, sent::add);
        query.abort("catalog changed", true);
        query.abort("retired twice", true);
        check(query.finished() && sent.size() == 2 && sent.get(1).kind() == Kind.CANCEL
            && sent.get(1).id() == 1, "same-connection retirement cancels the active query once");
        sent.clear();
        var disconnected = new PreviewRepairBatch(() -> 2L, sent::add);
        disconnected.abort("other server", false);
        check(disconnected.finished() && sent.size() == 1, "a different connection never receives an old cancel");
        sent.clear();
        var done = new PreviewRepairBatch(() -> 3L, sent::add);
        done.receive(new Frame(Kind.END, 3));
        done.abort("catalog changed", true);
        check(done.finished() && sent.size() == 1, "a completed query has no outstanding transfer");
        sent.clear();
        var upload = new PreviewRepairBatch(() -> 4L, sent::add);
        // Enter the upload handshake without opening the real model cache or submitting a render.
        var step = field(PreviewRepairBatch.class, "step");
        step.set(upload, Arrays.stream(step.getType().getEnumConstants())
            .filter(value -> "ADMISSION".equals(value.toString())).findFirst().orElseThrow());
        field(PreviewRepairBatch.class, "id").setLong(upload, 5L);
        upload.receive(new Frame(Kind.ADMITTED, 5));
        upload.abort("catalog changed", true);
        check(upload.finished() && sent.size() == 2 && sent.get(1).kind() == Kind.CANCEL
            && sent.get(1).id() == 5, "retired upload releases its own request instead of the earlier query");
    }

    private static Page submit() {
        var pages = new ArrayList<Page>();
        CLIENT.presentations.tick(true, pages::add);
        check(pages.size() == 1 && pages.get(0).members().size() == 1, "one visible miss in a page");
        return pages.get(0);
    }

    private static void absent(Page page, boolean administrator) {
        CLIENT.presentations.receive(new Part(page.id(), page.members().get(0).key(), 0, true,
            Delivery.ABSENT, administrator, new byte[0]));
    }

    // Bind a temporary store and enter at the remote cache miss, avoiding the Minecraft and network singletons.
    private static PreviewCard card(PreviewStore store, PreviewKey key) throws ReflectiveOperationException {
        return card(store, key, new PreviewCard());
    }

    @SuppressWarnings("unchecked")
    private static PreviewCard card(PreviewStore store, PreviewKey key, PreviewCard card)
        throws ReflectiveOperationException {
        field(PreviewCard.class, "key").set(card, key);
        field(PreviewCard.class, "store").set(card, store);
        ((Set<PreviewCard>) field(ClientPreviews.class, "cards").get(CLIENT)).add(card);
        return card;
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static String hints(PreviewCard card) {
        var lines = new ArrayList<IChatComponent>();
        card.tooltip(lines);
        if (lines.isEmpty()) return "";
        var key = ((ChatComponentTranslation) lines.get(1)).getKey();
        return key.substring(key.lastIndexOf('.') + 1);
    }

    private static void check(boolean passed, String name) {
        if (!passed) throw new AssertionError(name);
    }
}
