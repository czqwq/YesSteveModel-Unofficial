package com.fox.ysmu.model.format;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.util.Md5Utils;

/**
 * ModelInfoBuilder.java:132-135 and RawImageCompressor.java:13,29-41,48-51 keep non-PNG avatars.
 * The 1.7 bridge needs PNG. Keep the bundled AVIF decoder's exact TYPE_INT_RGB samples
 * (AStruct.java:24-40) so the local PNG encoder still determines the bytes and the model identity.
 */
public final class BuiltinAvatar {

    static final String ROOT = "/assets/ysmu/compiled-avatars/v1/";
    static final int SIDE = 320;
    static final int HEADER = BuiltinMxc.DIGEST_LENGTH + 2 * Integer.BYTES;
    static final int LIMIT = HEADER + SIDE * SIDE * Integer.BYTES + BuiltinMxc.DIGEST_LENGTH;

    private BuiltinAvatar() {}

    /** A miss, changed input or damaged candidate leaves the normal AVIF decoder in charge. */
    @Nullable
    public static BufferedImage read(byte[] source) {
        byte[] key = BuiltinMxc.digest(source, source.length);
        try (var stream = BuiltinAvatar.class.getResourceAsStream(ROOT + Md5Utils.toHexString(key))) {
            if (stream == null) return null;
            return decode(key, stream.readNBytes(LIMIT + 1));
        } catch (IOException ignored) {
            return null;
        }
    }

    @Nullable
    static BufferedImage decode(byte[] key, byte[] bytes) {
        int end = bytes.length - BuiltinMxc.DIGEST_LENGTH;
        if (end <= HEADER || bytes.length > LIMIT
            || !Arrays.equals(key, 0, key.length, bytes, 0, BuiltinMxc.DIGEST_LENGTH)
            || !Arrays.equals(BuiltinMxc.digest(bytes, end), 0, BuiltinMxc.DIGEST_LENGTH, bytes, end, bytes.length))
            return null;
        var buffer = ByteBuffer.wrap(bytes);
        buffer.position(BuiltinMxc.DIGEST_LENGTH);
        int width = buffer.getInt(), height = buffer.getInt();
        if (width <= 0 || height <= 0
            || width > SIDE
            || height > SIDE
            || end != HEADER + width * height * Integer.BYTES) return null;
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        buffer.asIntBuffer()
            .get(
                ((DataBufferInt) image.getRaster()
                    .getDataBuffer()).getData());
        return image;
    }
}
