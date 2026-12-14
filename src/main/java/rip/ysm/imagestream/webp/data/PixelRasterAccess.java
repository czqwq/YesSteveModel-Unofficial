package rip.ysm.imagestream.webp.data;

import java.awt.image.ComponentSampleModel;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferByte;
import java.awt.image.WritableRaster;

/**
 * Per-pixel read/write for the raster the VP8L decoder paints into.
 * <p>
 * {@link WDecoder} decodes one pixel at a time and, for references, copies one pixel at a time, so the raster must be
 * sampled a few million times for a 4096x4096 texture. {@link WritableRaster#setDataElements} and
 * {@link WritableRaster#getDataElements} go through the sample model and the data buffer for every call. The WebP
 * lossless output is a {@code TYPE_4BYTE_ABGR} {@link java.awt.image.BufferedImage}, whose raster is a single-bank
 * {@link DataBufferByte} interleaved as A,B,G,R; in that exact layout the bytes can be read and written directly.
 * <p>
 * Any other raster keeps the generic calls, so banded, packed, integer and translated layouts behave exactly as
 * before. The layout is never guessed: all of the sample model's band offsets, bank indices, pixel stride, scanline
 * stride and the backing array bounds are checked before the direct path is selected.
 */
final class PixelRasterAccess {

    /**
     * A/B test seam for the image fixture: false forces the generic raster path, so both implementations can be
     * compared on identical input. Read once per decoded image, never per pixel. Production never changes it.
     */
    private static volatile boolean directByteAccess = true;

    private final WritableRaster raster;
    /** {@code null} selects the generic raster path. */
    private final byte[] data;
    /** Offset of the first pixel's alpha byte in {@link #data}. */
    private final int base;
    private final int scanlineStride;
    private final int translateX;
    private final int translateY;
    private final int width;
    private final int height;

    private PixelRasterAccess(WritableRaster raster, byte[] data, int base, int scanlineStride, int translateX,
        int translateY) {
        this.raster = raster;
        this.data = data;
        this.base = base;
        this.scanlineStride = scanlineStride;
        this.translateX = translateX;
        this.translateY = translateY;
        this.width = raster.getWidth();
        this.height = raster.getHeight();
    }

    static PixelRasterAccess of(WritableRaster raster) {
        if (directByteAccess) {
            PixelRasterAccess direct = direct(raster);
            if (direct != null) {
                return direct;
            }
        }
        return new PixelRasterAccess(raster, null, 0, 0, 0, 0);
    }

    /**
     * Selects the direct path only for the single-bank, byte-interleaved A,B,G,R layout that
     * {@code Frame.decodeLossless} produces. A child raster created by {@code createWritableChild} shares that
     * sample model and data buffer, so the top-level decode raster and its child both qualify.
     */
    private static PixelRasterAccess direct(WritableRaster raster) {
        if (!(raster.getSampleModel() instanceof ComponentSampleModel)) {
            return null;
        }
        ComponentSampleModel sampleModel = (ComponentSampleModel) raster.getSampleModel();
        if (sampleModel.getDataType() != DataBuffer.TYPE_BYTE
            || sampleModel.getTransferType() != DataBuffer.TYPE_BYTE || sampleModel.getNumBands() != 4
            || sampleModel.getPixelStride() != 4) {
            return null;
        }
        int[] bandOffsets = sampleModel.getBandOffsets();
        int[] bankIndices = sampleModel.getBankIndices();
        if (bandOffsets.length != 4 || bankIndices.length != 4) {
            return null;
        }
        // BufferedImage.TYPE_4BYTE_ABGR: red is band 0 at byte 3, green 1 at 2, blue 2 at 1, alpha 3 at 0.
        if (bandOffsets[0] != 3 || bandOffsets[1] != 2 || bandOffsets[2] != 1 || bandOffsets[3] != 0) {
            return null;
        }
        for (int bank : bankIndices) {
            if (bank != 0) {
                return null;
            }
        }
        if (!(raster.getDataBuffer() instanceof DataBufferByte)) {
            return null;
        }
        DataBufferByte buffer = (DataBufferByte) raster.getDataBuffer();
        if (buffer.getNumBanks() != 1) {
            return null;
        }
        int width = raster.getWidth();
        int height = raster.getHeight();
        int scanlineStride = sampleModel.getScanlineStride();
        if ((long) scanlineStride < (long) width * 4) {
            return null;
        }
        // The decoder addresses raster coordinates from 0. Its child raster (0,0,xSize,height,0,0) has a zero
        // translation; a translated/sub-raster whose first addressed pixel maps before the sample model is left to
        // the generic path rather than reinterpreting the coordinates.
        int translateX = raster.getSampleModelTranslateX();
        int translateY = raster.getSampleModelTranslateY();
        int firstX = -translateX;
        int firstY = -translateY;
        if (firstX < 0 || firstY < 0) {
            return null;
        }
        byte[] data = buffer.getData();
        int base = buffer.getOffset() + bandOffsets[3];
        long last = (long) base + (long) (firstY + height - 1) * scanlineStride + (long) (firstX + width - 1) * 4
            + 3L;
        if (last >= data.length) {
            return null;
        }
        return new PixelRasterAccess(raster, data, base, scanlineStride, translateX, translateY);
    }

    /** Test seam: whether this access reads and writes the backing bytes directly. */
    boolean isDirect() {
        return this.data != null;
    }

    /** Test seam: switch between the direct byte path and the generic raster path. */
    static void setDirectByteAccessEnabledForTest(boolean enabled) {
        directByteAccess = enabled;
    }

    /** Writes one pixel in band order: {@code rgba[0]=red, [1]=green, [2]=blue, [3]=alpha}. */
    void set(int x, int y, byte[] rgba) {
        if (this.data == null) {
            this.raster.setDataElements(x, y, rgba);
            return;
        }
        checkBounds(x, y);
        int offset = this.base + (y - this.translateY) * this.scanlineStride + (x - this.translateX) * 4;
        this.data[offset] = rgba[3];
        this.data[offset + 1] = rgba[2];
        this.data[offset + 2] = rgba[1];
        this.data[offset + 3] = rgba[0];
    }

    /** Reads one pixel in band order: {@code rgba[0]=red, [1]=green, [2]=blue, [3]=alpha}. */
    void get(int x, int y, byte[] rgba) {
        if (this.data == null) {
            this.raster.getDataElements(x, y, rgba);
            return;
        }
        checkBounds(x, y);
        int offset = this.base + (y - this.translateY) * this.scanlineStride + (x - this.translateX) * 4;
        rgba[3] = this.data[offset];
        rgba[2] = this.data[offset + 1];
        rgba[1] = this.data[offset + 2];
        rgba[0] = this.data[offset + 3];
    }

    /**
     * Matches {@link java.awt.image.SampleModel#getDataElements}: a corrupt backward reference outside the image
     * still fails instead of silently painting a neighbour.
     */
    private void checkBounds(int x, int y) {
        if ((x | y) < 0 || x >= this.width || y >= this.height) {
            throw new ArrayIndexOutOfBoundsException("Coordinate out of bounds!");
        }
    }
}
