package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.texture.OuterFileTexture;
import com.fox.ysmu.client.texture.TextureHolder;
import com.fox.ysmu.model.preview.PackCover;

/**
 * One model pack as the client received it in the sync index: the folder it owns, the text from its
 * {@code ysm-pack.json} manifest and an optional descriptor for its {@code ysm-pack.png} cover.
 * <p>
 * Built on the sync worker thread from raw bytes only (no Minecraft objects), then handed to
 * {@link ClientPackRegistry#accept} on the client thread; the cover is uploaded only when a selection page asks
 * ({@link ClientPackRegistry#icon(ClientPackInfo)}).
 */
public final class ClientPackInfo {

    /** Folder path with a trailing slash, for example {@code wine_fox/}; the GUI's folder key. */
    public final String hierarchy;
    /** Manifest name, or an empty string. */
    public final String name;
    /** Manifest description, or an empty string. */
    public final String description;
    /** Locale (lower case, for example {@code zh_cn}) to translation key to text map. */
    public final Map<String, Map<String, String>> lang;
    /** Inline cover bytes for callers using the original five-argument constructor. */
    public final byte[] iconData;
    /** ClientAssetRepository.java:367-387. This is sufficient to request a cover when its folder becomes visible. */
    public final PackCover cover;
    /** Texture id published by {@link ClientPackRegistry#icon(ClientPackInfo)} when the pixels are ready. */
    public ResourceLocation icon;
    /** A finished request, including absence or failure, is not retried every frame. */
    public boolean iconAttempted;
    // PageImages.java:159-170,271-305. Keep the two stages separately so page retirement can cancel both.
    CompletableFuture<byte[]> request;
    CompletableFuture<BufferedImage> prepared;
    TextureHolder holder;
    WeakReference<OuterFileTexture> resident;

    public ClientPackInfo(String hierarchy, String name, String description, Map<String, Map<String, String>> lang,
        byte[] iconData) {
        this(hierarchy, name, description, lang, iconData, null);
    }

    public ClientPackInfo(String hierarchy, String name, String description, Map<String, Map<String, String>> lang,
        byte[] iconData, PackCover cover) {
        if (cover != null && !cover.hierarchy()
            .equals(hierarchy)) {
            throw new IllegalArgumentException("Pack cover belongs to a different folder");
        }
        this.hierarchy = hierarchy;
        this.name = name == null ? "" : name;
        this.description = description == null ? "" : description;
        this.lang = lang == null ? Collections.emptyMap() : lang;
        this.iconData = iconData;
        this.cover = cover;
    }
}
