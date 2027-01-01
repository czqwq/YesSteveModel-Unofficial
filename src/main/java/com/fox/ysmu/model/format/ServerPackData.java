package com.fox.ysmu.model.format;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;

import com.fox.ysmu.model.preview.PackCover;
import com.fox.ysmu.model.storage.StorageFile;

/**
 * One OpenYSM model pack (a folder holding several models) as the server knows it: the text from its
 * {@code ysm-pack.json} manifest plus its {@code ysm-pack.png} cover.
 * <p>
 * Immutable and free of Minecraft types, so it can be built while scanning the disk and then serialized into the sync
 * index. {@link #hierarchy} is the pack's folder path including the trailing slash ({@code wine_fox/}), which is the
 * same key the folder-aware model selection GUI uses for its folder tiles.
 */
public final class ServerPackData {

    /** Folder path with a trailing slash, for example {@code wine_fox/}. */
    public final String hierarchy;
    /** Manifest name, or an empty string when the manifest declares none. */
    public final String name;
    /** Manifest description, or an empty string. */
    public final String description;
    /** Locale (lower case, for example {@code zh_cn}) to translation key ({@code name}/{@code description}) map. */
    public final Map<String, Map<String, String>> lang;
    /** In-memory packs only. A scanned cover has a descriptor and a catalog-owned source path. */
    public final byte[] icon;
    public final PackCover cover;
    private final Path coverPath;
    public final int iconWidth;
    public final int iconHeight;
    /** Image format as reported by {@code YSMFolderDeserializer.detectFormat} (2 = PNG). */
    public final int iconFormat;

    public ServerPackData(String hierarchy, String name, String description, Map<String, Map<String, String>> lang,
        byte[] icon, int iconWidth, int iconHeight, int iconFormat) {
        this(hierarchy, name, description, lang, icon, iconWidth, iconHeight, iconFormat, null);
    }

    ServerPackData(String hierarchy, String name, String description, Map<String, Map<String, String>> lang,
        byte[] icon, int iconWidth, int iconHeight, int iconFormat, Path coverPath) {
        this.hierarchy = hierarchy;
        this.name = name == null ? "" : name;
        this.description = description == null ? "" : description;
        this.lang = lang == null ? Collections.emptyMap() : lang;
        this.icon = coverPath == null ? icon : null;
        this.coverPath = coverPath;
        this.cover = icon == null || icon.length == 0 ? null : PackCover.of(hierarchy, icon);
        this.iconWidth = iconWidth;
        this.iconHeight = iconHeight;
        this.iconFormat = iconFormat;
    }

    /** ServerAssetTransfers.java:969-985. Never resolve a directory supplied in a request. */
    public byte[] readCover() throws IOException {
        if (cover == null) return null;
        byte[] bytes = coverPath == null ? icon.clone() : readCoverFile(coverPath);
        cover.verify(bytes);
        return bytes;
    }

    static byte[] readCoverFile(Path path) throws IOException {
        try (var file = StorageFile.open(
            "pack-cover",
            StorageFile.Target.MODEL,
            () -> Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS))) {
            long size = Files.size(path);
            if (size > PackCover.MAX_BYTES) throw new IOException("Model pack cover exceeds 1 MiB");
            var input = file.stream();
            byte[] data = input.readNBytes((int) size);
            if (data.length != size || input.read() != -1)
                throw new IOException("Model pack cover changed while reading");
            return data;
        }
    }
}
