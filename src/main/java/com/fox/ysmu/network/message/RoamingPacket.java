package com.fox.ysmu.network.message;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.annotation.Nullable;

import com.fox.ysmu.model.roaming.ModelRoamingLimits;

import cpw.mods.fml.common.network.ByteBufUtils;
import io.netty.buffer.ByteBuf;

/**
 * SelectionCodec.java:20-45,48-68 validates each complete batch. This port uses named pairs in all three
 * packets, so the complete selection transmits the dictionary as a dense list including zero-valued fields.
 */
final class RoamingPacket {

    private RoamingPacket() {}

    @Nullable
    static Map<String, Double> read(ByteBuf buf) {
        if (buf.readableBytes() < 2) return null;
        int count = buf.readUnsignedShort();
        if (count > ModelRoamingLimits.MAX_VARIABLES_PER_MODEL) return null;
        Map<String, Double> entries = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            if (buf.readableBytes() < 6) return null;
            // ByteBufUtils.readUTF8String:116-122 permits replacement characters. Decode strictly before
            // comparing the wire name against the declaration, as in RoamingDictionary.validateName:39-46.
            int size = ByteBufUtils.readVarInt(buf, 2);
            if (size <= 0 || size > ModelRoamingLimits.MAX_SUFFIX_BYTES || buf.readableBytes() < size + 4) return null;
            byte[] encoded = new byte[size];
            buf.readBytes(encoded);
            final String name;
            try {
                name = StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(encoded))
                    .toString();
            } catch (CharacterCodingException malformed) {
                return null;
            }
            if (!ModelRoamingLimits.isAcceptableSuffix(name)) return null;
            float number = buf.readFloat();
            if (!Float.isFinite(number) || entries.put(name, (double) number) != null) return null;
        }
        return entries;
    }

    static void write(ByteBuf buf, Map<String, Double> entries) {
        if (entries.size() > ModelRoamingLimits.MAX_VARIABLES_PER_MODEL)
            throw new IllegalArgumentException("Roaming dictionary too large");
        buf.writeShort(entries.size());
        for (var entry : entries.entrySet()) {
            if (!ModelRoamingLimits.isAcceptableSuffix(entry.getKey()) || entry.getValue() == null
                || !Float.isFinite(
                    entry.getValue()
                        .floatValue()))
                throw new IllegalArgumentException("Invalid roaming entry");
            ByteBufUtils.writeUTF8String(buf, entry.getKey());
            buf.writeFloat(
                entry.getValue()
                    .floatValue());
        }
    }
}
