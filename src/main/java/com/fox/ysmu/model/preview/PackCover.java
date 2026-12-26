package com.fox.ysmu.model.preview;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.regex.Pattern;

import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.CatalogRoot;
import com.fox.ysmu.model.catalog.ModelPath;
import com.fox.ysmu.model.storage.ModelHashing;

/** ModelPackScanner.java:69-85 and ClientAssetRepository.java:884-895. Only ysm-pack.png is a pack cover. */
public record PackCover(String hierarchy, String hash, int size, String format) {

    public static final int MAX_BYTES = 1024 * 1024;
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");

    public PackCover {
        if (hierarchy == null || !hierarchy.endsWith("/")
            || hierarchy.length() < 2
            || hierarchy.getBytes(StandardCharsets.UTF_8).length > PreviewKey.MAX_NAME_BYTES
            || hash == null
            || !HASH.matcher(hash)
                .matches()
            || size <= 0
            || size > MAX_BYTES
            || !"png".equals(format)) throw new IllegalArgumentException("Invalid pack cover descriptor");
        // ServerAssetTransfers.java:1368,1448-1450. OpenYsmFormat.toModelName on 1.7 only prefixes
        // global packs and the GUI appends a slash. Check the original directory before looking it up.
        String path = hierarchy.substring(0, hierarchy.length() - 1);
        if (path.startsWith(CatalogRoot.GLOBAL.prefix())) CatalogLocation.parse(path);
        else new ModelPath(path);
    }

    public static PackCover of(String hierarchy, byte[] bytes) {
        return new PackCover(hierarchy, digest(bytes), bytes.length, "png");
    }

    private static String digest(byte[] bytes) {
        return HexFormat.of()
            .formatHex(ModelHashing.blake3(bytes));
    }

    public void verify(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length != size || !hash.equals(digest(bytes)))
            throw new IOException("Pack cover does not match the catalog");
        // The image decoder checks dimensions and the actual image. Do not initialize ImageIO on a server.
        if (!isPng(bytes)) throw new IOException("Expected a PNG pack cover");
    }

    public static boolean isPng(byte[] bytes) {
        return bytes != null && bytes.length >= 24
            && bytes[0] == (byte) 0x89
            && bytes[1] == 'P'
            && bytes[2] == 'N'
            && bytes[3] == 'G'
            && bytes[4] == 13
            && bytes[5] == 10
            && bytes[6] == 26
            && bytes[7] == 10;
    }
}
