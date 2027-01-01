package com.fox.ysmu.model.resource;

import java.awt.image.BufferedImage;
import java.awt.image.ComponentSampleModel;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferByte;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import com.fox.ysmu.model.format.BuiltinAvatar;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;
import com.fox.ysmu.nativebridge.NativeImages;
import com.fox.ysmu.ysmu;

import rip.ysm.imagestream.avif.AvifDecoder;
import rip.ysm.imagestream.jpeg.JpegDecoder;
import rip.ysm.imagestream.webp.WebpDecoder;

/**
 * Normalizes a model's images to PNG while the model is parsed - the 1.7.10 port of what upstream OpenYSM does in
 * {@code YSMClientMapper}: it detects the image format, decodes BMP/JPEG/WebP/AVIF with the matching decoder from
 * the {@code com.github.OpenYSM:ImageStream} library ({@code case 3 -> new JpegDecoder().read(data)} and friends)
 * and writes the result back out as PNG. The client therefore only ever receives PNG and never needs a WebP or AVIF
 * reader - which is why upstream never meets {@code no image reader} for an avatar while this port did.
 * <p>
 * PNG is passed through untouched (no decode, no re-encode), and anything that cannot be decoded is returned
 * unchanged with a warning once per format, so a broken or unsupported image degrades exactly as it did before this
 * class existed instead of failing the whole model.
 * <p>
 * The decoder classes are referenced directly (not through {@code ImageIO}'s SPI registry) so that the conversion
 * works even where the service files are missing, and every call is wrapped so a missing library degrades to "keep
 * the original bytes" rather than a class-loading failure.
 */
public final class ModelImageConverter {

    /** Format id used by the model formats: 1=BMP, 2=PNG, 3=JPEG, 4=WEBP, 5=AVIF. */
    public static final int FORMAT_PNG = 2;
    public static final int FORMAT_AVIF = 5;
    private static final int FORMAT_RGBA = -1;
    private static final int FORMAT_WEBP = 4;
    private static final int FORMAT_ZTX = 6;
    private static final int MAX_DIMENSION = 4096;

    /**
     * Deflate effort for the RGBA-to-PNG bridge. Its output can be written into a serialized model, so a
     * middle-of-the-road level keeps the payload size in the same range; PNG inputs are passed through untouched and
     * never reach the encoder.
     */
    private static final int PNG_DEFLATE_LEVEL = 6;

    /**
     * Deflate effort for transient BMP/JPEG/WebP/AVIF normalisation. The produced PNG is decoded again before it
     * becomes a texture and is never written back to the payload or cache, so the fastest lossless bucket trades a
     * larger temporary byte array for encode time. The pixels are identical at every level.
     */
    private static final int NORMALIZED_PNG_DEFLATE_LEVEL = 2;

    private static final Set<Integer> WARNED_FORMATS = Collections
        .newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    private static final AtomicInteger DECODE_CALLS = new AtomicInteger();
    private static final AtomicInteger PNG_ENCODE_CALLS = new AtomicInteger();
    private static final AtomicInteger RGBA_ENCODE_CALLS = new AtomicInteger();
    /** Off in production; the fixture opts in so the hot path pays no atomic write. */
    private static volatile boolean trackCalls;

    private ModelImageConverter() {}

    static void resetDecodeCallsForTest() {
        DECODE_CALLS.set(0);
        PNG_ENCODE_CALLS.set(0);
        RGBA_ENCODE_CALLS.set(0);
        trackCalls = true;
    }

    static void stopTrackingCallsForTest() {
        trackCalls = false;
    }

    private static void count(AtomicInteger counter) {
        if (trackCalls) {
            counter.incrementAndGet();
        }
    }

    static int decodeCallsForTest() {
        return DECODE_CALLS.get();
    }

    static int rgbaEncodeCallsForTest() {
        return RGBA_ENCODE_CALLS.get();
    }

    static int pngEncodeCallsForTest() {
        return PNG_ENCODE_CALLS.get();
    }

    /** Native legacy image.cc:59-98; codecs are the host publishing boundary on 1.7.10. */
    public static byte[] validateHistoricalImage(byte[] data, int width, int height, int encoding, int frames) {
        return validateHistoricalImage(data, width, height, encoding, frames, true);
    }

    /**
     * Validates one historical image and, when {@code convert} is true, returns its PNG form. PNG and raw RGBA
     * pass through untouched (null), so a valid PNG is never decoded/re-encoded by this path. Author avatars are
     * validated with {@code convert=false}: they are shipped as compressed bytes, so their pixels must not be
     * retained.
     */
    public static byte[] validateHistoricalImage(byte[] data, int width, int height, int encoding, int frames,
        boolean convert) {
        if (data == null || width <= 0 || height <= 0 || width > MAX_DIMENSION || height > MAX_DIMENSION || frames != 1)
            throw new IllegalArgumentException("Invalid historical image dimensions or frame count");
        if (encoding == FORMAT_RGBA || encoding == 1) {
            if ((long) width * height * 4 != data.length)
                throw new IllegalArgumentException("Inconsistent RGBA image length");
            return null;
        }
        if (YSMFolderDeserializer.detectFormat(data) != encoding)
            throw new IllegalArgumentException("Inconsistent image encoding");
        if (encoding == FORMAT_PNG) {
            long probe = NativeImages.probePngDimensions(data);
            NativeImages.ImageDiagnostics.noteProbe(probe);
            if (probe < 0) throw new IllegalArgumentException("Historical PNG dimensions exceed the image limit");
            if (probe > 0) {
                int actualWidth = (int) (probe >>> 32);
                int actualHeight = (int) probe;
                if (actualWidth != width || actualHeight != height)
                    throw new IllegalArgumentException("Inconsistent encoded image dimensions");
                return null;
            }
            // The metadata probe is deliberately narrow. For a PNG outside that fast path, use the native decoder as
            // the strict fallback before ImageIO: it returns complete ARGB pixels (so a malformed image is rejected)
            // without paying the Java ImageIO path for large textures. A JNI/native-module failure is not a content
            // verdict, so a null result still falls through to the original ImageIO validation.
            int[] nativePixels = NativeImages.decodePng(data);
            NativeImages.ImageDiagnostics.noteNativeDecode(nativePixels != null);
            if (nativePixels != null) {
                if (nativePixels.length < 2 || nativePixels[0] != width || nativePixels[1] != height) {
                    throw new IllegalArgumentException("Inconsistent encoded image dimensions");
                }
                return null;
            }
            NativeImages.ImageDiagnostics.noteJavaFallback();
            try {
                BufferedImage image = decode(data, FORMAT_PNG);
                if (image == null || image.getWidth() != width || image.getHeight() != height)
                    throw new IllegalArgumentException("Inconsistent encoded image dimensions");
                return null;
            } catch (Exception failure) {
                throw new IllegalArgumentException("Historical image cannot be decoded", failure);
            }
        }
        return convertEncodedImage(data, width, height, encoding, convert);
    }

    /**
     * ClientAssetRepository.java:218-240 and ChunkImageSource.java:78-87,101-136. An author's avatar
     * and both GUI layers are image blobs with declared format and dimensions. MXC resolves ZTX to
     * RGBA before this point. Even the PNG signature can occur in uncompressed pixels.
     * The 1.7.10 texture bridge accepts PNG up to 4096 pixels per axis (OuterFileTexture.decode).
     * Call only while projecting GUI images or preparing a visible avatar. The source stays unchanged.
     */
    public static byte[] presentationPng(RawImage image) throws IOException {
        if (image == null || image.data == null
            || image.data.length == 0
            || image.width <= 0
            || image.height <= 0
            || image.width > MAX_DIMENSION
            || image.height > MAX_DIMENSION
            || image.unknownFlag != 1) throw new IOException("Invalid presentation image dimensions or frame count");
        byte[] png;
        if (image.format == FORMAT_RGBA) {
            if (image.data.length != (long) image.width * image.height * 4)
                throw new IOException("Inconsistent presentation RGBA byte count");
            png = rgbaToPng(image.data, image.width, image.height);
        } else {
            if (image.format <= 0 || YSMFolderDeserializer.detectFormat(image.data) != image.format)
                throw new IOException("Inconsistent presentation image format");
            png = image.format == FORMAT_PNG ? image.data : image.convertedPngData;
            if (png == null) {
                try {
                    png = convertEncodedImage(image.data, image.width, image.height, image.format, true);
                } catch (IllegalArgumentException failure) {
                    throw new IOException("Cannot decode presentation image", failure);
                }
            }
        }
        if (YSMFolderDeserializer.detectFormat(png) != FORMAT_PNG)
            throw new IOException("Cannot encode presentation image as PNG");
        int[] size = pngSize(png);
        if (size[0] != image.width || size[1] != image.height)
            throw new IOException("Inconsistent presentation image dimensions");
        return png;
    }

    private static byte[] convertEncodedImage(byte[] data, int width, int height, int encoding, boolean convert) {
        if (convert && encoding == FORMAT_WEBP) {
            // VP8L lossless is the format the shipped target textures use. The native path decodes the bitstream and
            // writes PNG in one call, avoiding the BufferedImage/getRGB/encode round trip; lossy, animated and
            // unsupported inputs return null so the proven Java decoder below still owns them.
            byte[] nativePng = NativeImages.encodeWebpAsPng(data, NORMALIZED_PNG_DEFLATE_LEVEL);
            NativeImages.ImageDiagnostics.noteConverted(nativePng);
            if (nativePng != null) {
                int[] size = pngSize(nativePng);
                if (size[0] != width || size[1] != height)
                    throw new IllegalArgumentException("Inconsistent encoded image dimensions");
                return nativePng;
            }
            // Lossy/animated WebP is an expected Java fallback, not a native failure; do not mark the whole model
            // interesting for it. The Java decoder below still validates or converts it as before.
        }
        try {
            BufferedImage image = decode(data, encoding);
            if (image == null || image.getWidth() != width || image.getHeight() != height)
                throw new IllegalArgumentException("Inconsistent encoded image dimensions");
            byte[] png = convert ? encodePng(image) : null;
            NativeImages.ImageDiagnostics.noteConverted(png);
            return png;
        } catch (Exception failure) {
            throw new IllegalArgumentException("Historical image cannot be decoded", failure);
        }
    }

    /** The image bytes to ship plus the size and format that go with them. */
    public static final class Result {

        /** PNG bytes, or the untouched input when it could not be converted. */
        public final byte[] data;
        /** {@link #FORMAT_PNG} after a conversion; the detected format otherwise. */
        public final int format;
        public final int width;
        public final int height;

        private Result(byte[] data, int format, int width, int height) {
            this.data = data;
            this.format = format;
            this.width = width;
            this.height = height;
        }

        public boolean isPng() {
            return this.format == FORMAT_PNG;
        }
    }

    /**
     * Decodes {@code data} when it is not PNG and re-encodes it as PNG; returns it unchanged when it already is PNG
     * or cannot be decoded.
     *
     * @param sourceName resource name, for the "cannot be decoded" warning only
     */
    public static Result toPng(byte[] data, String sourceName) {
        return toPng(data, false);
    }

    /** ModelInfoBuilder.java:132-135. The author image is the only role with predecoded AVIF samples. */
    public static Result avatarToPng(byte[] data) {
        return toPng(data, true);
    }

    private static Result toPng(byte[] data, boolean avatar) {
        if (data == null || data.length == 0) {
            return new Result(data, 0, 0, 0);
        }
        // Image.java:179 and native image.cc:89-108 also accept ZTX as a raw image resource.
        if (ZtxImage.matches(data)) {
            try {
                var image = ZtxImage.decode(data);
                return new Result(image.toPng(), FORMAT_PNG, image.width(), image.height());
            } catch (IOException failure) {
                warnOnce(FORMAT_ZTX, failure.getMessage());
                return new Result(data, 0, 0, 0);
            }
        }
        int format = YSMFolderDeserializer.detectFormat(data);
        if (format == FORMAT_PNG) {
            int[] size = pngSize(data);
            return new Result(data, FORMAT_PNG, size[0], size[1]);
        }

        BufferedImage image = avatar && format == FORMAT_AVIF ? BuiltinAvatar.read(data) : null;
        if (image == null) image = decode(data, format);
        if (image == null) {
            return new Result(data, format, 0, 0);
        }
        byte[] png = encodePng(image);
        if (png == null) {
            return new Result(data, format, image.getWidth(), image.getHeight());
        }
        return new Result(png, FORMAT_PNG, image.getWidth(), image.getHeight());
    }

    private static BufferedImage decode(byte[] data, int format) {
        count(DECODE_CALLS);
        try {
            switch (format) {
                case 1:
                    return ImageIO.read(new ByteArrayInputStream(data)); // BMP
                case 2:
                    return ImageIO.read(new ByteArrayInputStream(data)); // PNG fallback for validation
                case 3:
                    return new JpegDecoder().read(data); // JPEG
                case 4:
                    return new WebpDecoder().read(data); // WEBP
                case FORMAT_AVIF:
                    return new AvifDecoder().read(data); // AVIF
                default:
                    warnOnce(format, "the format is not recognised");
                    return null;
            }
        } catch (Throwable e) {
            // Throwable, not `Exception | LinkageError`: AWT's SPI registry raises ServiceConfigurationError (an
            // Error) when the ImageStream providers are invisible to it - see PackFormat.readImageSize. A missing
            // ImageStream (or an image its decoders reject) must not fail the model: keep the original bytes,
            // exactly like before this class existed, and say so once per format.
            warnOnce(
                format,
                e.getClass()
                    .getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()));
            return null;
        }
    }

    private static byte[] encodePng(BufferedImage image) {
        count(PNG_ENCODE_CALLS);
        byte[] nativePng = encodePngNative(image);
        if (nativePng != null) {
            return nativePng;
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "PNG", out);
            return out.toByteArray();
        } catch (Throwable e) {
            // Same reason as decode: keep the original bytes rather than fail the model.
            warnOnce(FORMAT_PNG, "PNG re-encoding failed: " + e);
            return null;
        }
    }

    /**
     * Losslessly packages non-premultiplied sRGB RGBA pixels for the legacy client bridge.
     * Upstream Image.java:93-110,146-150 keeps raw RGBA distinct from encoded images; this is only the
     * 1.7.10 bridge encoding, using the same optional PNG codec as normalisation above. No colour conversion.
     * Declines invalid data with null; leaves I/O failures to each bridge's original fallback/diagnostic contract.
     */
    public static byte[] rgbaToPng(byte[] rgba, int width, int height) throws IOException {
        count(RGBA_ENCODE_CALLS);
        long count = (long) width * height;
        if (rgba == null || width <= 0 || height <= 0 || count > rgba.length / 4L) {
            return null;
        }
        int[] pixels = new int[(int) count];
        for (int i = 0, offset = 0; i < pixels.length; i++, offset += 4) {
            pixels[i] = ((rgba[offset + 3] & 255) << 24) | ((rgba[offset] & 255) << 16)
                | ((rgba[offset + 1] & 255) << 8)
                | (rgba[offset + 2] & 255);
        }
        byte[] nativePng = NativeImages.encodePng(width, height, pixels, PNG_DEFLATE_LEVEL);
        if (nativePng != null) {
            return nativePng;
        }
        // Preserve the former ImageIO path (including its encoded bytes) when native is unavailable.
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, width, height, pixels, 0, width);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            return ImageIO.write(image, "PNG", out) ? out.toByteArray() : null;
        }
    }

    /**
     * Re-encodes {@code image} through the Rust image module as an RGBA8 PNG, or returns {@code null} to keep the
     * {@link ImageIO#write} fallback. PNG inputs never reach this method (they pass through untouched), so only the
     * BMP/JPEG/WebP/AVIF-to-PNG normalisation can take the native path.
     * <p>
     * {@code getRGB} is exactly the 8-bit non-premultiplied pixel {@code ImageIO.write} would encode, and the native
     * encoder is lossless, so the normalised PNG decodes back to the same pixels. It always writes RGBA8 where
     * {@code ImageIO.write} may pick a smaller colour type, but nothing downstream looks at the bytes of a converted
     * image - it is decoded again.
     * <p>
     * Images whose colour model is not sRGB (for example a grayscale JPEG decoded as {@code TYPE_BYTE_GRAY}) are left
     * to ImageIO: there {@code getRGB} would apply a colour conversion while {@code ImageIO.write} keeps the raw
     * samples, so the native path would change the normalised pixels.
     */
    private static byte[] encodePngNative(BufferedImage image) {
        try {
            if (!image.getColorModel()
                .getColorSpace()
                .isCS_sRGB()) {
                return null;
            }
            int width = image.getWidth();
            int height = image.getHeight();
            int[] argb = fastArgb(image);
            if (argb == null) {
                argb = image.getRGB(0, 0, width, height, null, 0, width);
            }
            return NativeImages.encodePng(width, height, argb, NORMALIZED_PNG_DEFLATE_LEVEL);
        } catch (Throwable e) {
            // "This image cannot be converted here": ImageIO.write below owns the conversion-failure reporting.
            return null;
        }
    }

    /**
     * Reads the sRGB samples of a {@code TYPE_4BYTE_ABGR} image straight from its byte raster.
     * <p>
     * The WebP lossless decoder returns exactly that type ({@code Frame.decodeLossless}, image type 6). Its raster is
     * interleaved as A,B,G,R, so {@link BufferedImage#getRGB(int, int, int, int, int[], int, int)} would copy every
     * pixel through the generic color-model path. This produces the same non-premultiplied ARGB values without that
     * per-pixel dispatch.
     * <p>
     * The layout is accepted only when the samples sit in this image's own untranslated bank, start at offset 0 and
     * use the {@code TYPE_4BYTE_ABGR} sRGB, non-premultiplied model. Anything else - a sub-image (whose raster keeps
     * the parent's buffer and reports a non-zero sample-model translate), a shifted origin, a multi-bank buffer, a
     * premultiplied alpha model or a non-sRGB colour space - returns {@code null} so the caller keeps the proven
     * generic path. Reading such a raster from the buffer offset alone would pick a neighbouring pixel.
     */
    private static int[] fastArgb(BufferedImage image) {
        if (image.getType() != BufferedImage.TYPE_4BYTE_ABGR || image.isAlphaPremultiplied()
            || !image.getColorModel()
                .getColorSpace()
                .isCS_sRGB()) {
            return null;
        }
        Raster raster = image.getRaster();
        // `getSubimage` returns a child raster that shares the parent's pixel buffer: the crop is reported as the
        // sample-model translation, so the buffer offset is the parent's first pixel, not this image's.
        if (raster.getSampleModelTranslateX() != 0 || raster.getSampleModelTranslateY() != 0
            || raster.getMinX() != 0
            || raster.getMinY() != 0) {
            return null;
        }
        if (!(raster.getSampleModel() instanceof ComponentSampleModel)) {
            return null;
        }
        ComponentSampleModel sampleModel = (ComponentSampleModel) raster.getSampleModel();
        if (sampleModel.getPixelStride() != 4 || sampleModel.getNumBands() != 4) {
            return null;
        }
        int[] bandOffsets = sampleModel.getBandOffsets();
        // R=3, G=2, B=1, A=0 is the layout BufferedImage assigns to TYPE_4BYTE_ABGR.
        if (bandOffsets[0] != 3 || bandOffsets[1] != 2 || bandOffsets[2] != 1 || bandOffsets[3] != 0) {
            return null;
        }
        DataBuffer dataBuffer = raster.getDataBuffer();
        if (!(dataBuffer instanceof DataBufferByte) || dataBuffer.getNumBanks() != 1) {
            return null;
        }
        byte[] data = ((DataBufferByte) dataBuffer).getData();
        int width = image.getWidth();
        int height = image.getHeight();
        int scanlineStride = sampleModel.getScanlineStride();
        int pixelStride = sampleModel.getPixelStride();
        int start = dataBuffer.getOffset();
        if (scanlineStride < width * pixelStride) {
            return null;
        }
        long required = (long) start + (long) (height - 1) * scanlineStride + (long) (width - 1) * pixelStride + 4L;
        if (required > data.length) {
            return null;
        }
        // The sample model's own offset is not exposed; verify the four corners through the raster accessor so a
        // translated/sub-raster layout falls back instead of reading a neighbouring row.
        int last = start + (height - 1) * scanlineStride + (width - 1) * pixelStride;
        if (!matchesAbgrRaster(raster, data, start, 0, 0)
            || !matchesAbgrRaster(raster, data, last, width - 1, height - 1)) {
            return null;
        }
        int[] argb = new int[width * height];
        int pixel = 0;
        for (int y = 0; y < height; y++) {
            int row = start + y * scanlineStride;
            for (int x = 0; x < width; x++) {
                int offset = row + x * pixelStride;
                argb[pixel++] = ((data[offset] & 0xFF) << 24) | ((data[offset + 3] & 0xFF) << 16)
                    | ((data[offset + 2] & 0xFF) << 8)
                    | (data[offset + 1] & 0xFF);
            }
        }
        return argb;
    }

    private static boolean matchesAbgrRaster(Raster raster, byte[] data, int offset, int x, int y) {
        return (raster.getSample(x, y, 3) & 0xFF) == (data[offset] & 0xFF)
            && (raster.getSample(x, y, 2) & 0xFF) == (data[offset + 1] & 0xFF)
            && (raster.getSample(x, y, 1) & 0xFF) == (data[offset + 2] & 0xFF)
            && (raster.getSample(x, y, 0) & 0xFF) == (data[offset + 3] & 0xFF);
    }

    /** Test seam for the {@code TYPE_4BYTE_ABGR} fast path; {@code null} means the generic path is used. */
    static int[] fastArgbForTest(BufferedImage image) {
        return fastArgb(image);
    }

    /**
     * PNG dimensions straight from the IHDR chunk, without decoding the pixels. Public because
     * {@code PackFormat} reads the {@code ysm-pack.png} cover's size the same way, and there must be one such
     * parser: the caller is responsible for confirming the bytes are a PNG first.
     */
    public static int[] pngSize(byte[] data) {
        if (data.length < 24) {
            return new int[] { 0, 0 };
        }
        int width = ((data[16] & 0xFF) << 24) | ((data[17] & 0xFF) << 16)
            | ((data[18] & 0xFF) << 8)
            | (data[19] & 0xFF);
        int height = ((data[20] & 0xFF) << 24) | ((data[21] & 0xFF) << 16)
            | ((data[22] & 0xFF) << 8)
            | (data[23] & 0xFF);
        return new int[] { width, height };
    }

    private static void warnOnce(int format, String reason) {
        if (WARNED_FORMATS.add(format)) {
            ysmu.LOG.warn(
                "YSM image normalisation skipped a {} image ({}); it is shipped in its original format and the"
                    + " client will show the missing texture if it cannot read it. Further occurrences of this"
                    + " format are not logged.",
                formatName(format),
                reason);
        }
    }

    private static String formatName(int format) {
        switch (format) {
            case 1:
                return "BMP";
            case 2:
                return "PNG";
            case 3:
                return "JPEG";
            case 4:
                return "WebP";
            case 5:
                return "AVIF/HEIF";
            case FORMAT_ZTX:
                return "ZTX";
            default:
                return "unrecognised";
        }
    }
}
