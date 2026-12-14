package com.fox.ysmu.nativebridge;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferInt;
import java.awt.image.DirectColorModel;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import javax.imageio.ImageIO;

import com.fox.ysmu.client.texture.OuterFileTexture;

/**
 * E2: pins the {@link NativeFaces.Pixels} pixel-extraction seam without a native library or GL.
 *
 * <p>
 * {@code Pixels} used to call {@code BufferedImage.getRGB} unconditionally, which copies a whole 4096² texture
 * (64 MiB) before JNI copies it again. The fast path now hands JNI the image's own {@code int[]} for exactly the
 * layout where that array is what {@code getRGB} would have produced ({@code TYPE_INT_ARGB}, one single-bank
 * {@link DataBufferInt} at offset 0, a full-size contiguous raster). Everything else keeps the old copy. These checks
 * assert both halves, and that the decoder's own output really is such an image so the fast path is not dead code.
 *
 * <p>
 * Entered from {@code TextureUploadBatchCheck}, which already owns a Gradle task, so this fixture needs no build
 * wiring of its own. Run it directly with the {@code main} below when debugging.
 */
public final class NativeFacesPixelsCheck {

    private static final int[] ARGB_MASKS = { 0x00ff0000, 0x0000ff00, 0x000000ff, 0xff000000 };
    private static final DirectColorModel ARGB_MODEL = new DirectColorModel(32, ARGB_MASKS[0], ARGB_MASKS[1],
        ARGB_MASKS[2], ARGB_MASKS[3]);

    private static int passed;

    private NativeFacesPixelsCheck() {}

    public static void main(String[] args) {
        try {
            int count = run();
            System.out.println("NATIVE_FACES_PIXELS_RESULT pass=" + count + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.out.println("NATIVE_FACES_PIXELS_RESULT pass=" + passed + " fail=1");
            System.exit(1);
        }
    }

    /** Runs every check and returns the number that passed; throws {@link AssertionError} on the first failure. */
    public static int run() {
        passed = 0;
        try {
            fastPathUsesBackingArray();
            nonArgbTypesFallBack();
            nonSrgbFallsBack();
            nonZeroOffsetFallsBack();
            multiBankFallsBack();
            subImageFallsBack();
            decodedTextureHitsFastPath();
            return passed;
        } catch (AssertionError failure) {
            throw failure;
        } catch (Exception failure) {
            throw new AssertionError("NativeFaces.Pixels fixture failed after " + passed + " checks", failure);
        }
    }

    /**
     * The exact array {@link NativeFaces.Pixels} passes to JNI. Public only so the client-package fixture can run the
     * translucency classification over the same pixels the native path would receive; production code keeps the
     * method package-private.
     */
    public static int[] pixelsOf(BufferedImage image) {
        return NativeFaces.argbPixels(image);
    }

    private static void fastPathUsesBackingArray() {
        BufferedImage image = argbPattern(8, 8);
        int[] backing = intBuffer(image).getData();
        int[] pixels = NativeFaces.argbPixels(image);
        check(pixels == backing, "E2 TYPE_INT_ARGB fast path returns the image's backing int[]");
        check(
            Arrays.equals(pixels, image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth())),
            "E2 fast-path pixels are identical to getRGB");
        check(hasSemiTransparent(pixels) && hasOpaque(pixels), "E2 fixture covers both alpha states");
        check(image.getColorModel()
            .getColorSpace()
            .isCS_sRGB(), "E2 fast-path fixture uses the sRGB colour space");
        check(intBuffer(image).getNumBanks() == 1 && intBuffer(image).getOffset() == 0,
            "E2 fast-path fixture is a single bank at offset 0");
    }

    private static void nonArgbTypesFallBack() {
        BufferedImage rgb = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        fill(rgb);
        int[] rgbBacking = intBuffer(rgb).getData();
        int[] rgbPixels = NativeFaces.argbPixels(rgb);
        check(rgbPixels != rgbBacking, "E2 TYPE_INT_RGB does not reuse the backing int[]");
        check(Arrays.equals(rgbPixels, rgb.getRGB(0, 0, 8, 8, null, 0, 8)),
            "E2 TYPE_INT_RGB fallback is pixel-identical to getRGB");

        BufferedImage abgr = new BufferedImage(8, 8, BufferedImage.TYPE_4BYTE_ABGR);
        fill(abgr);
        check(abgr.getRaster()
            .getDataBuffer()
            .getNumBanks() == 1, "E2 ABGR fixture is single-bank");
        check(Arrays.equals(NativeFaces.argbPixels(abgr), abgr.getRGB(0, 0, 8, 8, null, 0, 8)),
            "E2 TYPE_4BYTE_ABGR falls back to a getRGB copy with identical pixels");
    }

    private static void nonSrgbFallsBack() {
        int width = 4;
        int height = 4;
        DirectColorModel linearModel = new DirectColorModel(ColorSpace.getInstance(ColorSpace.CS_LINEAR_RGB), 32,
            ARGB_MASKS[0], ARGB_MASKS[1], ARGB_MASKS[2], ARGB_MASKS[3], false, DataBuffer.TYPE_INT);
        WritableRaster raster = Raster.createPackedRaster(new DataBufferInt(width * height), width, height, width,
            ARGB_MASKS, null);
        BufferedImage image = new BufferedImage(linearModel, raster, false, null);
        fill(image);
        check(image.getType() == BufferedImage.TYPE_INT_ARGB,
            "E2 a linear-RGB DirectColorModel still reports TYPE_INT_ARGB");
        check(!image.getColorModel()
            .getColorSpace()
            .isCS_sRGB(), "E2 the linear-RGB fixture is not sRGB");
        int[] pixels = NativeFaces.argbPixels(image);
        check(pixels != ((DataBufferInt) raster.getDataBuffer()).getData(),
            "E2 a non-sRGB TYPE_INT_ARGB image falls back because getRGB converts its samples");
        check(Arrays.equals(pixels, image.getRGB(0, 0, width, height, null, 0, width)),
            "E2 non-sRGB fallback is pixel-identical to getRGB");
    }

    private static void nonZeroOffsetFallsBack() {
        int width = 6;
        int height = 5;
        DataBufferInt buffer = new DataBufferInt(new int[width * height + 4], width * height, 2);
        WritableRaster raster = Raster.createPackedRaster(buffer, width, height, width, ARGB_MASKS, null);
        BufferedImage image = new BufferedImage(ARGB_MODEL, raster, false, null);
        fill(image);
        check(image.getType() == BufferedImage.TYPE_INT_ARGB, "E2 non-zero-offset fixture is still TYPE_INT_ARGB");
        check(intBuffer(image).getOffset() == 2, "E2 non-zero-offset fixture keeps its DataBuffer offset");
        int[] pixels = NativeFaces.argbPixels(image);
        check(pixels != buffer.getData(), "E2 a non-zero DataBuffer offset falls back to getRGB");
        check(Arrays.equals(pixels, image.getRGB(0, 0, width, height, null, 0, width)),
            "E2 non-zero-offset fallback is pixel-identical to getRGB");
    }

    private static void multiBankFallsBack() {
        int width = 4;
        int height = 3;
        DataBufferInt multi = new DataBufferInt(new int[][] { new int[width * height], new int[width * height] },
            width * height);
        check(multi.getNumBanks() == 2, "E2 the multi-bank fixture really has two banks");
        check(!NativeFaces.isContiguousArgbBank(multi, width, height, width),
            "E2 a multi-bank DataBufferInt is rejected even when the dimensions match");
        DataBufferInt single = new DataBufferInt(new int[width * height], width * height);
        check(NativeFaces.isContiguousArgbBank(single, width, height, width),
            "E2 a single-bank offset-0 contiguous buffer is accepted");
        check(!NativeFaces.isContiguousArgbBank(single, width, height, width + 1),
            "E2 a mismatched scanline stride is rejected");
    }

    private static void subImageFallsBack() {
        BufferedImage parent = argbPattern(12, 10);
        BufferedImage sub = parent.getSubimage(3, 2, 6, 5);
        check(sub.getType() == BufferedImage.TYPE_INT_ARGB, "E2 sub-image fixture is TYPE_INT_ARGB");
        int[] pixels = NativeFaces.argbPixels(sub);
        int[] backing = intBuffer(sub).getData();
        int width = sub.getWidth();
        int height = sub.getHeight();
        check(pixels != backing, "E2 a sub-image raster falls back instead of handing over the parent array");
        check(Arrays.equals(pixels, sub.getRGB(0, 0, width, height, null, 0, width)),
            "E2 sub-image fallback is pixel-identical to getRGB");
    }

    private static void decodedTextureHitsFastPath() throws Exception {
        BufferedImage source = argbPattern(16, 16);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(source, "png", png);
        byte[] bytes = png.toByteArray();
        boolean nativeDecode = NativeImages.decodePng(bytes) != null;
        BufferedImage decoded = OuterFileTexture.decode(bytes);
        check(decoded.getType() == BufferedImage.TYPE_INT_ARGB,
            "E2 decoded texture is TYPE_INT_ARGB native=" + nativeDecode);
        DataBuffer buffer = decoded.getRaster()
            .getDataBuffer();
        check(buffer instanceof DataBufferInt, "E2 decoded texture uses DataBufferInt native=" + nativeDecode);
        DataBufferInt ints = (DataBufferInt) buffer;
        check(ints.getNumBanks() == 1 && ints.getOffset() == 0,
            "E2 decoded texture is single-bank at offset 0 native=" + nativeDecode);
        check(ints.getData().length == decoded.getWidth() * decoded.getHeight(),
            "E2 decoded texture array length matches width*height native=" + nativeDecode);
        check(NativeFaces.argbPixels(decoded) == ints.getData(),
            "E2 the decoded texture actually hits the fast path native=" + nativeDecode);
        check(Arrays.equals(ints.getData(), decoded.getRGB(0, 0, decoded.getWidth(), decoded.getHeight(), null, 0,
            decoded.getWidth())), "E2 decoded fast-path pixels are identical to getRGB");
        check(Arrays.equals(decoded.getRGB(0, 0, 16, 16, null, 0, 16), source.getRGB(0, 0, 16, 16, null, 0, 16)),
            "E2 decode preserves every ARGB channel native=" + nativeDecode);
    }

    private static BufferedImage argbPattern(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        fill(image);
        return image;
    }

    private static void fill(BufferedImage image) {
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                // Keep both alpha states present: the classification path must see opaque and semi-transparent
                // samples in the same fixture, not just the accidental value range of a hash-like formula.
                int alpha = ((x + y) & 1) == 0 ? 0xFF : 0x80;
                image.setRGB(x, y, alpha << 24 | (x * 11 & 0xFF) << 16 | (y * 7 & 0xFF) << 8 | (x + y & 0xFF));
            }
        }
    }

    private static DataBufferInt intBuffer(BufferedImage image) {
        return (DataBufferInt) image.getRaster()
            .getDataBuffer();
    }

    private static boolean hasSemiTransparent(int[] pixels) {
        for (int pixel : pixels) {
            int alpha = pixel >>> 24;
            if (alpha > 0 && alpha < 255) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasOpaque(int[] pixels) {
        for (int pixel : pixels) {
            if ((pixel >>> 24) == 255) {
                return true;
            }
        }
        return false;
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
