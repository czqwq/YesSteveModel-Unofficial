package com.fox.ysmu.network.message;

import javax.annotation.Nullable;

import com.fox.ysmu.model.catalog.CatalogLocation;

import cpw.mods.fml.common.network.ByteBufUtils;
import io.netty.buffer.ByteBuf;

/**
 * RemoteCatalogActivation.java:246-255 at 9f11443 parses the published address, including its namespace.
 * A legacy 1.7 registration outside the scan roots can have no address. Only that case uses the empty string.
 */
public final class CatalogAddressCodec {

    private CatalogAddressCodec() {}

    public static void write(ByteBuf buf, @Nullable CatalogLocation location) {
        ByteBufUtils.writeUTF8String(buf, location == null ? "" : location.value());
    }

    @Nullable
    public static CatalogLocation read(ByteBuf buf) {
        String encoded = ByteBufUtils.readUTF8String(buf);
        return encoded.isEmpty() ? null : CatalogLocation.parse(encoded);
    }
}
