package com.fox.ysmu.model.resource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;

import com.fox.ysmu.model.resource.mxc.PlayerPhysics;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;

import rip.ysm.security.YSMByteBuf;

/**
 * properties.proto:9-11. The distributed ABI-3 readers require the exact old footer and
 * reject trailing bytes (legacy/decoder.rs:545-576). Frame optional metadata outside that
 * payload. A negative initial sound count cannot occur in an unframed sync model.
 */
public final class SyncPlayerUpdates {

    private static final byte[] HEADER = { -1, -1, -1, -1, 15, 'Y', 'M', 'U', '3' };
    public static final int SIZE = HEADER.length + 1;

    private static final int PHYSICS = 16;
    private static final int SOUND_LAYOUT = 32;
    private static final int ROAMING_DECLARATION = 64;

    private SyncPlayerUpdates() {}

    static void write(YSMByteBuf buf, RawYsmModel model) {
        var props = model.properties;
        int flags = bits(props.individualExtraPlayerUpdate) | (bits(props.individualShadowPlayerUpdate) << 2);
        var physics = model.mainEntity.physics;
        if (physics != null) flags |= PHYSICS;
        if (model.soundFiles.values()
            .stream()
            .anyMatch(RawSoundFile.class::isInstance)) flags |= SOUND_LAYOUT;
        if (props.hasRoamingDeclaration) {
            try {
                RoamingFieldsClosure.requireDeclaration("player", props.roamingFields);
            } catch (IOException failure) {
                throw new IllegalArgumentException("Invalid model roaming declaration", failure);
            }
            flags |= ROAMING_DECLARATION;
        }
        if (flags != 0) buf.getRawBuf()
            .writeBytes(HEADER)
            .writeByte(flags);
        if (physics != null) {
            byte[] data = physics.encode();
            buf.getRawBuf()
                .writeInt(data.length)
                .writeBytes(data);
        }
        if ((flags & SOUND_LAYOUT) != 0) {
            // SoundMedia.java:90-104. No additional copy of the encoded sound on the wire.
            var raw = buf.getRawBuf();
            int start = raw.writerIndex();
            raw.writeInt(0);
            model.soundFiles.forEach((name, file) -> {
                if (file instanceof RawSoundFile sound) {
                    var key = name.getBytes(StandardCharsets.UTF_8);
                    raw.writeInt(key.length)
                        .writeBytes(key)
                        .writeInt(sound.chunks.size());
                    for (var chunk : sound.chunks) raw.writeInt(chunk.id())
                        .writeInt(chunk.size());
                }
            });
            raw.setInt(start, raw.writerIndex() - start - Integer.BYTES);
        }
        // RenderTarget.roaming_fields (render_target.proto:16). The ABI-3 body only retains projected
        // expressions, so carry the checked MAIN list alongside it, including an explicit empty list.
        if ((flags & ROAMING_DECLARATION) != 0) {
            var raw = buf.getRawBuf();
            int start = raw.writerIndex();
            raw.writeInt(0);
            for (String field : props.roamingFields) {
                byte[] name = field.getBytes(StandardCharsets.US_ASCII);
                raw.writeByte(name.length)
                    .writeBytes(name);
            }
            raw.setInt(start, raw.writerIndex() - start - Integer.BYTES);
        }
    }

    private static int bits(Boolean value) {
        return value == null ? 0 : value ? 3 : 1;
    }

    public static int flags(byte[] bytes) {
        if (bytes == null || bytes.length < SIZE) return 0;
        for (int i = 0; i < HEADER.length; i++) {
            if (bytes[i] != HEADER[i]) return 0;
        }
        int flags = bytes[HEADER.length] & 255;
        if (flags == 0 || flags > 127 || (flags & 3) == 2 || (flags & 12) == 8) {
            throw new IllegalArgumentException("Invalid player update flags");
        }
        return flags;
    }

    public static int payloadOffset(byte[] bytes, int flags) {
        if (flags == 0) return 0;
        int offset = soundEnd(bytes, flags);
        return (flags & ROAMING_DECLARATION) == 0 ? offset : sectionEnd(bytes, offset);
    }

    private static int soundEnd(byte[] bytes, int flags) {
        int offset = physicsEnd(bytes, flags);
        return (flags & SOUND_LAYOUT) == 0 ? offset : sectionEnd(bytes, offset);
    }

    private static int physicsEnd(byte[] bytes, int flags) {
        return (flags & PHYSICS) == 0 ? SIZE : sectionEnd(bytes, SIZE);
    }

    private static int sectionEnd(byte[] bytes, int offset) {
        if (bytes.length - offset < 4) throw new IllegalArgumentException("Missing model metadata length");
        int length = ByteBuffer.wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)
            .getInt(offset);
        if (length < 0 || length > bytes.length - offset - 4)
            throw new IllegalArgumentException("Invalid model metadata length");
        return offset + 4 + length;
    }

    private static void applySoundLayout(RawYsmModel model, int flags, byte[] bytes) throws IOException {
        int start = physicsEnd(bytes, flags) + Integer.BYTES;
        int end = soundEnd(bytes, flags);
        var input = ByteBuffer.wrap(bytes, start, end - start)
            .order(ByteOrder.LITTLE_ENDIAN);
        if (!input.hasRemaining()) throw new IOException("Empty model sound layout");
        while (input.hasRemaining()) {
            if (input.remaining() < 8) throw new IOException("Missing model sound metadata");
            int keyLength = input.getInt();
            if (keyLength <= 0 || keyLength > input.remaining() - 4) throw new IOException("Invalid sound name length");
            var key = input.slice();
            key.limit(keyLength);
            String name = StandardCharsets.UTF_8.newDecoder()
                .decode(key)
                .toString();
            input.position(input.position() + keyLength);
            var file = model.soundFiles.get(name);
            int count = input.getInt();
            if (file == null || file instanceof RawSoundFile
                || count <= 0
                || count > input.remaining() / 8
                || count > file.data.length - RawSoundFile.HEAD_SIZE)
                throw new IOException("Invalid sound metadata for " + name);
            var chunks = new ArrayList<RawSoundFile.Chunk>();
            for (int index = 0; index < count; index++)
                chunks.add(new RawSoundFile.Chunk(input.getInt(), input.getInt()));
            model.soundFiles.put(name, new RawSoundFile(file.hash, file.data, chunks));
        }
    }

    private static void applyRoamingDeclaration(RawYsmModel model, int flags, byte[] bytes) throws IOException {
        int offset = soundEnd(bytes, flags) + Integer.BYTES;
        int end = payloadOffset(bytes, flags);
        var names = new ArrayList<String>();
        while (offset < end) {
            int length = bytes[offset++] & 255;
            if (length == 0 || length > 32 || length > end - offset)
                throw new IOException("Invalid roaming field length");
            names.add(new String(bytes, offset, length, StandardCharsets.US_ASCII));
            offset += length;
        }
        RoamingFieldsClosure.requireDeclaration("player", names);
        model.properties.roamingFields = names;
        model.properties.hasRoamingDeclaration = true;
    }

    public static void apply(RawYsmModel model, int flags, byte[] bytes) {
        if ((flags & PHYSICS) != 0) {
            try {
                var data = Arrays.copyOfRange(bytes, SIZE + 4, physicsEnd(bytes, flags));
                model.mainEntity.physics = PlayerPhysics.decode(data, model.mainEntity.mainModel);
            } catch (IOException failure) {
                throw new IllegalArgumentException("Invalid player physics", failure);
            }
        }
        if ((flags & SOUND_LAYOUT) != 0) {
            try {
                applySoundLayout(model, flags, bytes);
            } catch (IOException failure) {
                throw new IllegalArgumentException("Invalid model sound layout", failure);
            }
        }
        if ((flags & ROAMING_DECLARATION) != 0) {
            try {
                applyRoamingDeclaration(model, flags, bytes);
            } catch (IOException failure) {
                throw new IllegalArgumentException("Invalid model roaming declaration", failure);
            }
        }
        if ((flags & 1) != 0) model.properties.individualExtraPlayerUpdate = (flags & 2) != 0;
        if ((flags & 4) != 0) model.properties.individualShadowPlayerUpdate = (flags & 8) != 0;
    }
}
