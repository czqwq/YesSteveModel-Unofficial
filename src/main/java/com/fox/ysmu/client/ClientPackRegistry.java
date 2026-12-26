package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Function;

import net.minecraft.client.Minecraft;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.preview.ClientPreviews;
import com.fox.ysmu.client.texture.CustomTextureManager;
import com.fox.ysmu.client.texture.OuterFileTexture;
import com.fox.ysmu.model.preview.PackCover;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;
import com.google.common.collect.Maps;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * The model packs the current server announced in its sync index, keyed by the folder hierarchy the model selection
 * GUI navigates with ({@code wine_fox/}).
 * <p>
 * Folders exist in that GUI even without any of this - they are derived from the model ids - but a folder derived from
 * ids can only be labelled with its directory name and has no cover. This registry is what lets the tile show the
 * pack's manifest name ("酒狐与小伙伴") and its {@code ysm-pack.png}. When the 17 channel is disabled or the server
 * sends no packs, the GUI falls back to the directory name and its generic folder tile.
 * <p>
 * The data belongs to one server session, so {@link ClientModelManager} clears it together with the model list.
 */
@SideOnly(Side.CLIENT)
public final class ClientPackRegistry {

    private static final Map<String, ClientPackInfo> PACKS = Maps.newConcurrentMap();
    private static final Function<PackCover, CompletableFuture<byte[]>> LOAD_COVER = cover -> ClientPreviews.INSTANCE
        .cover(cover);
    private static NetworkManager owner;
    private static long generation;
    private static volatile int version;

    private ClientPackRegistry() {}

    /** Publishes descriptors on the client thread. Only visible folders will request their images. */
    public static void accept(List<ClientPackInfo> packs) {
        accept(packs, null, ClientModelManager.currentGeneration());
    }

    // ClientAssetRepository.java:367-373. In 1.7 a connection outlives dimension changes and a queued
    // disconnect callback can run after a new catalog has already been published.
    public static void accept(List<ClientPackInfo> packs, NetworkManager connection, long catalogGeneration) {
        if (catalogGeneration != ClientModelManager.currentGeneration()) return;
        retire();
        owner = connection;
        generation = catalogGeneration;
        if (packs != null) {
            for (ClientPackInfo pack : packs) {
                PACKS.put(pack.hierarchy, pack);
            }
        }
        version++;
        ysmu.LOG.info("YSM client registered {} model pack(s): {}", PACKS.size(), PACKS.keySet());
    }

    public static void disconnected(NetworkManager connection) {
        if (connection != null && connection == owner) clear();
    }

    private static void retire() {
        for (ClientPackInfo pack : PACKS.values()) {
            release(pack);
            pack.resident = null;
        }
        PACKS.clear();
        owner = null;
    }

    public static void clear() {
        retire();
        version++;
    }

    /** The pack that owns a folder, or {@code null} when the server announced none for it. */
    public static ClientPackInfo get(String hierarchy) {
        return hierarchy == null || generation != ClientModelManager.currentGeneration() ? null : PACKS.get(hierarchy);
    }

    /**
     * Bumped whenever the pack list changes, so an open GUI can refresh its tiles without polling the model list.
     */
    public static int version() {
        return version;
    }

    /** Localized pack names by folder hierarchy; the value is empty when the manifest declares none. */
    public static Map<String, String> names() {
        Map<String, String> names = new LinkedHashMap<>();
        if (generation != ClientModelManager.currentGeneration()) return names;
        for (ClientPackInfo pack : PACKS.values()) {
            names.put(pack.hierarchy, localized(pack, "name", pack.name));
        }
        return names;
    }

    /** Localized pack descriptions by folder hierarchy; empty when the manifest declares none. */
    public static Map<String, String> descriptions() {
        Map<String, String> descriptions = new LinkedHashMap<>();
        if (generation != ClientModelManager.currentGeneration()) return descriptions;
        for (ClientPackInfo pack : PACKS.values()) {
            descriptions.put(pack.hierarchy, localized(pack, "description", pack.description));
        }
        return descriptions;
    }

    /** ClientAssetRepository.java:368-369. Preserve the full hierarchy, even for equal Java string hashes. */
    public static ResourceLocation iconId(String hierarchy) {
        return new ResourceLocation(ysmu.MODID, "pack_icon/" + ModelIdUtil.getInternalModelId(hierarchy));
    }

    /**
     * PageImages.java:176-225,271-305. Advance a visible slot without waiting. The client thread alone can
     * publish a prepared image. Loading, absent and failed covers all use PackButton.java:47-61's default icon.
     */
    public static ResourceLocation icon(ClientPackInfo pack) {
        return icon(pack, LOAD_COVER, ThreadTools.THREAD_POOL);
    }

    static ResourceLocation icon(ClientPackInfo pack, Function<PackCover, CompletableFuture<byte[]>> acquire,
        Executor worker) {
        if (pack == null || get(pack.hierarchy) != pack || pack.cover == null && pack.iconData == null) return null;
        if (pack.iconAttempted && pack.prepared == null) return pack.icon;
        try {
            if (!pack.iconAttempted) {
                pack.iconAttempted = true;
                var existing = pack.resident == null ? null : pack.resident.get();
                if (existing != null) return publish(pack, existing);
                var cover = pack.cover;
                pack.request = pack.iconData != null ? CompletableFuture.completedFuture(pack.iconData)
                    : acquire.apply(cover);
                if (pack.request == null) return null;
                pack.prepared = pack.request.thenApplyAsync(bytes -> prepare(cover, bytes), worker);
            }
            if (!pack.prepared.isDone()) return null;
            var prepared = pack.prepared;
            pack.prepared = null;
            pack.request = null;
            var pixels = prepared.getNow(null);
            if (pixels != null && get(pack.hierarchy) == pack) return publish(pack, new OuterFileTexture(pixels));
        } catch (RuntimeException failure) {
            pack.request = null;
            pack.prepared = null;
            ysmu.LOG.warn("Failed to load cover of model pack {}", pack.hierarchy, failure);
        }
        return null;
    }

    // ClientAssetRepository.java:693-699,884-895 and ResidentImages.java:230-257. Verification and bounded
    // decoding run together on a worker. Remote pack covers have no on-disk PreviewStore entry.
    private static BufferedImage prepare(PackCover cover, byte[] bytes) {
        if (bytes == null) return null;
        try {
            if (cover != null) cover.verify(bytes);
            return OuterFileTexture.decode(bytes);
        } catch (IOException failure) {
            throw new CompletionException(failure);
        }
    }

    // ResidentImages.java:72-86,119-143,195-203. The 1.7 manager retains registrations for 200 ticks
    // after release. A weak association lets a returning page reacquire the same texture without pinning its pixels.
    private static ResourceLocation publish(ClientPackInfo pack, OuterFileTexture texture) {
        pack.holder = CustomTextureManager.register(texture, iconId(pack.hierarchy));
        pack.icon = pack.holder.id();
        pack.resident = new WeakReference<>(texture);
        return pack.icon;
    }

    /** PageImages.java:123-151,329-342. Page teardown cancels the source as well as the dependent decode. */
    public static void release(ClientPackInfo pack) {
        if (pack == null) return;
        if (pack.prepared != null) pack.prepared.cancel(false);
        if (pack.request != null) pack.request.cancel(false);
        pack.request = null;
        pack.prepared = null;
        if (pack.holder != null) {
            var texture = pack.resident.get();
            if (texture != null) CustomTextureManager.release(texture);
            pack.holder = null;
        }
        pack.icon = null;
        pack.iconAttempted = false;
    }

    /**
     * Manifest text for the running game language, falling back to the primary language subtag ({@code zh_cn} ->
     * {@code zh}) and then the manifest's untranslated value.
     */
    private static String localized(ClientPackInfo pack, String key, String fallback) {
        String locale = currentLocale();
        if (!locale.isEmpty()) {
            String value = translation(pack, locale, key);
            if (value == null) {
                int separator = locale.indexOf('_');
                if (separator > 0) {
                    value = translation(pack, locale.substring(0, separator), key);
                }
            }
            if (value != null) {
                return value;
            }
        }
        return Objects.requireNonNullElse(fallback, "");
    }

    private static String translation(ClientPackInfo pack, String locale, String key) {
        Map<String, String> translations = pack.lang.get(locale);
        if (translations == null) {
            return null;
        }
        String value = translations.get(key);
        return value == null || value.isEmpty() ? null : value;
    }

    private static String currentLocale() {
        try {
            return Minecraft.getMinecraft()
                .getLanguageManager()
                .getCurrentLanguage()
                .getLanguageCode()
                .toLowerCase(Locale.ENGLISH);
        } catch (RuntimeException e) {
            // Before a world is joined there is no language manager; no translations then.
            return "";
        }
    }
}
