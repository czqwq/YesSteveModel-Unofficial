package com.fox.ysmu.network.message;

import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

import javax.annotation.Nullable;

import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.format.ServerModelInfo;

import io.netty.buffer.ByteBuf;

/** Snapshot the public address with the cache file before leaving the owning thread. */
record LegacyCatalogEntry(String fileName, @Nullable CatalogLocation location) {

    // 1.7.10 C17PacketCustomPayload.java:37 rejects >=32767 bytes including the FML discriminator.
    // Only the advertised prefix can be a cache hit. The ordinary transfer still covers every later member.
    private static final int DIGEST_BYTES = ServerModelInfo.CACHE_FILE_NAME_LENGTH / 2;
    static final int MAX_CANDIDATES = (32767 - Integer.BYTES - 2) / DIGEST_BYTES;
    private static final HexFormat HEX = HexFormat.of();

    static void writeNames(ByteBuf output, List<String> names) {
        if (names.size() > MAX_CANDIDATES) throw new IllegalArgumentException("Too many legacy cache names");
        output.writeInt(names.size());
        for (String name : names) {
            if (!ServerModelInfo.hasWellFormedCacheFileName(name))
                throw new IllegalArgumentException("Invalid legacy cache name");
            output.writeBytes(HEX.parseHex(name));
        }
    }

    @Nullable
    static List<String> readNames(ByteBuf input) {
        if (input.readableBytes() < Integer.BYTES) return null;
        int count = input.readInt();
        if (count < 0 || count > MAX_CANDIDATES || input.readableBytes() != count * DIGEST_BYTES) return null;
        var names = new LinkedHashSet<String>();
        byte[] digest = new byte[DIGEST_BYTES];
        for (int i = 0; i < count; i++) {
            input.readBytes(digest);
            if (!names.add(
                HEX.formatHex(digest)
                    .toUpperCase(Locale.ROOT)))
                return null;
        }
        return List.copyOf(names);
    }
}
