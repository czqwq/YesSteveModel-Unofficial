package com.fox.ysmu.model.resource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import rip.ysm.zstd.ZstdDecompressor;

/**
 * modules/codec/src/codec/image/ztx.cc:14-16,41-68,103-115. Android exports use the same RGBA order
 * as the existing 1.7 model bridge. The twelve-byte header precedes the Zstandard frame.
 */
public record ZtxImage(int width, int height, byte[] rgba) {

    private static final int HEADER_SIZE = 12;
    // The existing MXC image admission permits at most 64 megapixels. UniBuffer.MAX_SIZE is 256 MiB.
    private static final long MAX_BYTES = 256L * 1024 * 1024;

    public static boolean matches(byte[] bytes) {
        return bytes != null && bytes.length > 4
            && bytes[0] == 'z'
            && bytes[1] == 't'
            && bytes[2] == 'x'
            && bytes[3] == '1';
    }

    static ZtxImage decode(byte[] bytes) throws IOException {
        return decode(bytes, 0, 0, MAX_BYTES);
    }

    public static ZtxImage decode(byte[] bytes, int expectedWidth, int expectedHeight, long available)
        throws IOException {
        if (!matches(bytes) || bytes.length <= HEADER_SIZE) throw new IOException("Invalid ZTX image header");
        var header = ByteBuffer.wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN);
        int width = header.getInt(4);
        int height = header.getInt(8);
        if (width <= 0 || height <= 0 || (long) width * height > Math.min(available, MAX_BYTES) / 4L)
            throw new IOException("ZTX dimensions exceed the image budget");
        if ((expectedWidth != 0 && width != expectedWidth) || (expectedHeight != 0 && height != expectedHeight))
            throw new IOException("ZTX dimensions differ from image metadata");
        int length = width * height * 4;
        try {
            var decoder = new ZstdDecompressor();
            int encoded = bytes.length - HEADER_SIZE;
            long declared = decoder.getDecompressedSize(bytes, HEADER_SIZE, encoded);
            if (declared >= 0 && declared != length) throw new IOException("ZTX frame size mismatch");
            byte[] pixels = new byte[length];
            int actual = decoder.decompress(bytes, HEADER_SIZE, encoded, pixels, 0, length);
            if (actual != length) throw new IOException("ZTX decoded byte count mismatch");
            return new ZtxImage(width, height, pixels);
        } catch (RuntimeException malformed) {
            throw new IOException("Invalid ZTX image data", malformed);
        }
    }

    public byte[] toPng() throws IOException {
        byte[] png = ModelImageConverter.rgbaToPng(rgba, width, height);
        if (png == null) throw new IOException("Cannot encode ZTX pixels for the 1.7 texture bridge");
        return png;
    }
}
