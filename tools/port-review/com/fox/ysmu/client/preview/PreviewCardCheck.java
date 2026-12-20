package com.fox.ysmu.client.preview;

import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.IChatComponent;

import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.network.message.PreviewPacket.Frame;
import com.fox.ysmu.network.message.PreviewPacket.Kind;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.util.ThreadTools;

/** ClientRemotePreviewRepositoryTest.java:249-284,427-460. Drive ordinary cards without a game or GL context. */
public final class PreviewCardCheck {

    private static final ClientPreviews CLIENT = ClientPreviews.INSTANCE;

    private PreviewCardCheck() {}

    public static void verify(PreviewStore store, PreviewKey key) throws Exception {
        try {
            try (var card = card(store, key)) {
                card.request();
                long original = card.id();
                CLIENT.invalidatePreview(key);
                CLIENT.invalidatePreview(key);
                check(card.waiting(), "a repair notice must not cancel an in-flight image");
                card.receive(new Frame(Kind.ABSENT, original));
                check(card.pending() && !card.waiting() && hints(card).isEmpty(), "stale ABSENT is discarded");
                card.request();
                check(card.waiting() && card.id() > original, "retry uses a fresh request");
                CLIENT.invalidatePreview(new PreviewKey(key.model(), "o:5:6"));
                CLIENT.invalidatePreview(new PreviewKey("alias", key.signature()));
                card.receive(new Frame(Kind.ABSENT, card.id(), null, Status.UNAUTHORIZED));
                check(!card.pending() && hints(card).equals("preview_contact_admin"),
                    "unrelated notices preserve the current absence and permission");
            }
            try (var card = card(store, key)) {
                card.request();
                check(!card.pending() && card.id() == 0 && hints(card).equals("preview_contact_admin"),
                    "reopening the card reuses this session's absence");
                CLIENT.invalidatePreview(key);
                check(card.pending() && hints(card).isEmpty(), "AVAILABLE also wakes an already absent card");
                card.request();
                card.receive(new Frame(Kind.ABSENT, card.id()));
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
                card.receive(new Frame(Kind.IMAGE, card.id(), null, Status.OK, bytes.length, 0,
                    Arrays.copyOf(bytes, split)));
                CLIENT.invalidatePreview(key);
                card.receive(new Frame(Kind.IMAGE, card.id(), null, Status.OK, bytes.length, split,
                    Arrays.copyOfRange(bytes, split, bytes.length)));
                var result = (CompletableFuture<?>) field(PreviewCard.class, "result").get(card);
                check(result != null && !card.waiting(), "same-member image still assembles across AVAILABLE");
                var decoded = (BufferedImage) result.get(10, TimeUnit.SECONDS);
                var cached = store.readImage(key);
                check(decoded.getRGB(1, 2) == pixels.getRGB(1, 2) && cached != null
                    && cached.getRGB(1, 2) == pixels.getRGB(1, 2),
                    "valid image remains decodable and cacheable after a repair notice");
                cached.flush();
                decoded.flush();
                pixels.flush();
            }
        } finally {
            CLIENT.retire();
            ThreadTools.THREAD_POOL.shutdownNow();
        }
    }

    // Bind a temporary store and enter at the remote cache miss, avoiding the Minecraft and network singletons.
    @SuppressWarnings("unchecked")
    private static PreviewCard card(PreviewStore store, PreviewKey key) throws ReflectiveOperationException {
        var card = new PreviewCard();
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
