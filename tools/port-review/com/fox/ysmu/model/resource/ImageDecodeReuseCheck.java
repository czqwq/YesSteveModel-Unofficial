package com.fox.ysmu.model.resource;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.awt.image.WritableRaster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

import javax.imageio.ImageIO;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;
import com.fox.ysmu.nativebridge.NativeImages;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.nativebridge.NativeModel;

import rip.ysm.imagestream.webp.WebpEncoder;

/**
 * 评审 08：校验阶段解码的 JPEG/WebP/AVIF 必须转换成 PNG 一次并释放像素；合法 PNG 必须逐字节直通且不编码；
 * 作者头像只校验、不保留像素；二进制 RGBA 的编码结果在序列化器和桥接间共享。Fixture also drives the real
 * folder parser/serializer and NativeModel.validateImages via reflection.
 */
public final class ImageDecodeReuseCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("IMAGE_DECODE_REUSE_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        byte[] jpeg = jpegBytes();
        byte[] png = pngBytes();
        byte[] plainPng = plainPngBytes();
        byte[] rgba = rgbaBytes(64, 64);
        checkAbgrFastPath();
        // WebP lossless decode: the direct A,B,G,R byte path must match the generic raster path pixel for pixel.
        passed += WebpDecodeCheck.run();
        for (boolean nativeEnabled : new boolean[] { false, true }) {
            boolean previous = Config.ENABLE_RUST_NATIVE;
            Config.ENABLE_RUST_NATIVE = nativeEnabled;
            try {
                ModelImageConverter.resetDecodeCallsForTest();
                checkPngPassThrough(png, nativeEnabled);
                checkPngPassThrough(plainPng, nativeEnabled);
                checkPngRejects(png, nativeEnabled);
                checkJpegReuse(jpeg, nativeEnabled);
                checkAuthorOnly(jpeg, nativeEnabled);
                checkBuiltinAvatars(nativeEnabled);
                checkRgbaCache(rgba, nativeEnabled);
                checkPresentations(png, jpeg);
                checkNativeValidationAndSerializer(jpeg, nativeEnabled);
                if (nativeEnabled) {
                    checkNativeWebpReuse();
                }
            } finally {
                ModelImageConverter.stopTrackingCallsForTest();
                Config.ENABLE_RUST_NATIVE = previous;
            }
        }
    }

    private static void checkBuiltinAvatars(boolean nativeEnabled) throws Exception {
        Path root = Path.of(System.getProperty("ysmu.repoRoot", "."), "src/main/resources/assets/ysmu/builtin");
        int matches = 0;
        try (var all = Files.walk(root)) {
            for (var file : all.filter(p -> p.getFileName().toString().endsWith(".avif")).sorted().toList()) {
                byte[] source = Files.readAllBytes(file);
                ModelImageConverter.resetDecodeCallsForTest();
                var reference = ModelImageConverter.toPng(source, file.toString());
                if (!reference.isPng() || ModelImageConverter.decodeCallsForTest() != 1)
                    throw new AssertionError("AVIF reference decoder " + file);
                ModelImageConverter.resetDecodeCallsForTest();
                var candidate = ModelImageConverter.avatarToPng(source);
                if (ModelImageConverter.decodeCallsForTest() != 0 || ModelImageConverter.pngEncodeCallsForTest() != 1
                    || !candidate.isPng() || candidate.width != reference.width || candidate.height != reference.height
                    || !Arrays.equals(candidate.data, reference.data))
                    throw new AssertionError("Bundled avatar must use the local PNG encoder " + file);
                if (matches++ == 0) {
                    // Change the major brand in ftyp, leaving mdat decodable but invalidating the content key.
                    source[11] ^= 1;
                    ModelImageConverter.resetDecodeCallsForTest();
                    var changed = ModelImageConverter.avatarToPng(source);
                    check(ModelImageConverter.decodeCallsForTest() == 1 && Arrays.equals(changed.data, reference.data),
                        "changed AVIF source uses the real decoder");
                }
            }
        }
        check(matches > 0, "source and bundled avatar PNG bytes match");
        System.out.println("BUILTIN_AVATAR_RESULT compared=" + matches + " nativeRequested=" + nativeEnabled
            + " nativeImage=" + NativeLoader.moduleUsable("image"));
    }

    private static void checkPngPassThrough(byte[] png, boolean nativeEnabled) {
        ModelImageConverter.resetDecodeCallsForTest();
        byte[] converted = ModelImageConverter.validateHistoricalImage(png, 16, 16, 2, 1);
        check(converted == null, "08 png validation does not produce a conversion native=" + nativeEnabled);
        check(ModelImageConverter.pngEncodeCallsForTest() == 0, "08 png validation does not encode");

        RawYsmModel.RawTexture texture = new RawYsmModel.RawTexture();
        texture.data = png;
        texture.imageFormat = 2;
        texture.width = 16;
        texture.height = 16;
        byte[] shipped = RawYsmModelAdapter.getLegacyTextureData(texture);
        check(shipped == png, "08 png is passed through byte-for-byte");
        check(ModelImageConverter.pngEncodeCallsForTest() == 0, "08 png bridge does not encode");
    }

    private static void checkPngRejects(byte[] png, boolean nativeEnabled) {
        ModelImageConverter.resetDecodeCallsForTest();
        try {
            ModelImageConverter.validateHistoricalImage(png, 17, 16, 2, 1);
            throw new AssertionError("mismatched PNG dimensions were accepted");
        } catch (IllegalArgumentException expected) {
            check(true, "08 png dimension mismatch is rejected native=" + nativeEnabled);
        }
        check(ModelImageConverter.pngEncodeCallsForTest() == 0, "08 rejected png is not encoded");
        if (!nativeEnabled) {
            try {
                ModelImageConverter.validateHistoricalImage(Arrays.copyOf(png, png.length / 2), 16, 16, 2, 1);
                throw new AssertionError("truncated PNG was accepted without the native probe");
            } catch (IllegalArgumentException expected) {
                check(true, "08 truncated png is rejected without the native probe");
            }
            check(ModelImageConverter.pngEncodeCallsForTest() == 0, "08 truncated png is not encoded");
        }
    }

    private static void checkJpegReuse(byte[] jpeg, boolean nativeEnabled) {
        ModelImageConverter.resetDecodeCallsForTest();
        byte[] converted = ModelImageConverter.validateHistoricalImage(jpeg, 32, 32, 3, 1);
        check(converted != null && isPng(converted), "08 jpeg validation converts once native=" + nativeEnabled);
        check(ModelImageConverter.decodeCallsForTest() == 1, "08 jpeg validation decode count is 1");
        check(ModelImageConverter.pngEncodeCallsForTest() == 1, "08 jpeg validation encode count is 1");

        RawYsmModel.RawTexture texture = new RawYsmModel.RawTexture();
        texture.data = jpeg;
        texture.imageFormat = 3;
        texture.width = 32;
        texture.height = 32;
        texture.convertedPngData = converted;
        byte[] png = RawYsmModelAdapter.getLegacyTextureData(texture);
        check(Arrays.equals(converted, png), "08 jpeg bridge reuses the validated PNG");
        check(ModelImageConverter.decodeCallsForTest() == 1, "08 jpeg bridge does not decode again");
        check(ModelImageConverter.pngEncodeCallsForTest() == 1, "08 jpeg bridge does not encode again");
    }

    private static void checkAuthorOnly(byte[] jpeg, boolean nativeEnabled) {
        ModelImageConverter.resetDecodeCallsForTest();
        byte[] converted = ModelImageConverter.validateHistoricalImage(jpeg, 32, 32, 3, 1, false);
        check(converted == null, "08 author avatar is validated without retaining pixels native=" + nativeEnabled);
        check(ModelImageConverter.decodeCallsForTest() == 1, "08 author avatar decode count is 1");
        check(ModelImageConverter.pngEncodeCallsForTest() == 0, "08 author avatar is not re-encoded");
    }

    private static void checkRgbaCache(byte[] rgba, boolean nativeEnabled) {
        ModelImageConverter.resetDecodeCallsForTest();
        RawYsmModel.RawTexture texture = new RawYsmModel.RawTexture();
        texture.data = rgba;
        texture.imageFormat = -1;
        texture.width = 64;
        texture.height = 64;
        byte[] png = RawYsmModelAdapter.rgbaPngFor(texture);
        check(png != null && isPng(png), "08 rgba conversion produces PNG native=" + nativeEnabled);
        check(ModelImageConverter.rgbaEncodeCallsForTest() == 1, "08 rgba conversion encodes once");
        byte[] bridge = RawYsmModelAdapter.getLegacyTextureData(texture);
        check(Arrays.equals(png, bridge), "08 rgba bridge reuses the serializer PNG");
        check(ModelImageConverter.rgbaEncodeCallsForTest() == 1, "08 rgba bridge does not encode again");

        RawYsmModel.RawTexture.SubTexture sub = new RawYsmModel.RawTexture.SubTexture();
        sub.data = rgba;
        sub.imageFormat = -1;
        sub.width = 64;
        sub.height = 64;
        ModelImageConverter.resetDecodeCallsForTest();
        byte[] subPng = RawYsmModelAdapter.rgbaPngFor(sub);
        check(subPng != null, "08 rgba sub-texture conversion succeeds native=" + nativeEnabled);
        check(ModelImageConverter.rgbaEncodeCallsForTest() == 1, "08 rgba sub-texture encodes once");
        byte[] subAgain = RawYsmModelAdapter.rgbaPngFor(sub);
        check(Arrays.equals(subPng, subAgain), "08 rgba sub-texture reuses the cached PNG");
        check(ModelImageConverter.rgbaEncodeCallsForTest() == 1, "08 rgba sub-texture does not encode again");
    }

    private static void checkPresentations(byte[] png, byte[] jpeg) throws Exception {
        var image = new RawImage();
        image.width = image.height = 16;
        image.format = 2;
        image.data = png;
        ModelImageConverter.resetDecodeCallsForTest();
        check(ModelImageConverter.presentationPng(image) == png && ModelImageConverter.decodeCallsForTest() == 0,
            "presentation PNG is passed through without decoding");
        image.width++;
        invalidPresentation(image, "presentation PNG dimension conflict");
        image.width--;
        image.format = 4;
        invalidPresentation(image, "presentation codec conflict");
        image.data = losslessWebpBytes();
        check(isPng(ModelImageConverter.presentationPng(image)), "WebP avatar converts to PNG");
        var bitmap = new ByteArrayOutputStream();
        if (!ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), "bmp", bitmap))
            throw new AssertionError("BMP writer unavailable");
        image.data = bitmap.toByteArray();
        image.format = 1;
        check(isPng(ModelImageConverter.presentationPng(image)), "BMP data is distinct from legacy raw RGBA");
        image.data = Files.readAllBytes(Path.of(System.getProperty("ysmu.repoRoot", "."))
            .resolve("src/main/resources/assets/ysmu/builtin/wine_fox/05_magical/avatar/xinghai.avif"));
        image.width = 128;
        image.height = 126;
        image.format = 5;
        check(isPng(ModelImageConverter.presentationPng(image)), "builtin AVIF avatar converts to PNG");

        image.width = image.height = 32;
        image.format = 3;
        image.data = jpeg;
        var once = ModelImageConverter.presentationPng(image);
        check(isPng(once) && image.data == jpeg && image.convertedPngData == null,
            "JPEG avatar conversion leaves the raw model unchanged");
        image.convertedPngData = once;
        ModelImageConverter.resetDecodeCallsForTest();
        check(ModelImageConverter.presentationPng(image) == once && ModelImageConverter.decodeCallsForTest() == 0,
            "validated JPEG GUI images reuse their converted bytes");

        // ChunkImageSource.java:105-117. These are valid pixels despite the exact PNG signature.
        image.convertedPngData = null;
        image.width = 2;
        image.height = 1;
        image.format = -1;
        image.data = new byte[] { (byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10 };
        var bytes = ModelImageConverter.presentationPng(image);
        var pixels = ImageIO.read(new ByteArrayInputStream(bytes));
        check(pixels.getRGB(0, 0) == 0x4789504e && pixels.getRGB(1, 0) == 0x0a0d0a1a,
            "declared RGBA wins over codec magic and keeps alpha");
        image.data = new byte[9];
        invalidPresentation(image, "trailing RGBA bytes");
        image.data = new byte[7];
        invalidPresentation(image, "truncated RGBA bytes");
        image.width = 4097;
        image.data = new byte[4097 * 4];
        invalidPresentation(image, "oversize presentation");
        check(ModelImageConverter.rgbaEncodeCallsForTest() == 1, "invalid dimensions rejected before encoding");
    }

    private static void invalidPresentation(RawImage image, String label) {
        try {
            ModelImageConverter.presentationPng(image);
            throw new AssertionError("accepted " + label);
        } catch (IOException expected) {
            check(true, label);
        }
    }

    private static void checkNativeValidationAndSerializer(byte[] jpeg, boolean nativeEnabled) throws Exception {
        Path repoRoot = Path.of(System.getProperty("ysmu.repoRoot", "."))
            .toAbsolutePath()
            .normalize();
        Path folder = repoRoot.resolve("src/main/resources/assets/ysmu/builtin/default");
        if (!Files.isDirectory(folder)) {
            throw new AssertionError("missing folder fixture " + folder);
        }
        RawYsmModel raw;
        try (YSMFolderDeserializer deserializer = new YSMFolderDeserializer(folder)) {
            raw = deserializer.deserialize();
        }
        RawYsmModel.RawTexture texture = new RawYsmModel.RawTexture();
        texture.name = "jpeg_test.png";
        texture.sourceFileName = "jpeg_test.png";
        texture.data = jpeg;
        texture.imageFormat = 3;
        texture.width = 32;
        texture.height = 32;
        raw.mainEntity.textures.put("jpeg_test", texture);
        RawYsmModel.RawImage background = new RawYsmModel.RawImage();
        background.name = "jpeg_bg";
        background.data = jpeg;
        background.format = 3;
        background.width = 32;
        background.height = 32;
        raw.properties.backgroundImages.add(background);

        ModelImageConverter.resetDecodeCallsForTest();
        Method validate = NativeModel.class.getDeclaredMethod("validateImages", RawYsmModel.class);
        validate.setAccessible(true);
        validate.invoke(null, raw);
        check(texture.convertedPngData != null && isPng(texture.convertedPngData),
            "08 native validation stores one converted PNG native=" + nativeEnabled);
        int decodedAfterValidation = ModelImageConverter.decodeCallsForTest();
        check(decodedAfterValidation >= 1, "08 native validation decodes the JPEG");
        int encodedAfterValidation = ModelImageConverter.pngEncodeCallsForTest();
        check(encodedAfterValidation >= 2,
            "08 native validation converts the JPEG texture and GUI background");
        check(background.convertedPngData != null, "08 native validation converts the GUI background");

        try (var serializer = YSMBinarySerializer.serialize(raw, 32, true)) {
            check(serializer.toArray().length > 0, "08 real serializer accepts the converted model");
        }
        check(ModelImageConverter.decodeCallsForTest() == decodedAfterValidation,
            "08 serializer does not decode the JPEG again");
        check(ModelImageConverter.pngEncodeCallsForTest() == encodedAfterValidation,
            "08 serializer does not encode the PNG again");
        RawYsmModelAdapter.toServerModelInfo(raw, "image-fixture");
        check(ModelImageConverter.decodeCallsForTest() == decodedAfterValidation,
            "08 directory metadata reuses the converted PNG");

        RawYsmModel.RawTexture reverse = new RawYsmModel.RawTexture();
        reverse.name = "jpeg_reverse.png";
        reverse.sourceFileName = "jpeg_reverse.png";
        reverse.data = jpeg;
        reverse.imageFormat = 3;
        reverse.width = 32;
        reverse.height = 32;
        raw.mainEntity.textures.put("jpeg_reverse", reverse);
        ModelImageConverter.resetDecodeCallsForTest();
        byte[] reversePng = RawYsmModelAdapter.getLegacyTextureData(reverse);
        check(reversePng != null && isPng(reversePng), "08 bridge-first JPEG conversion succeeds");
        check(ModelImageConverter.decodeCallsForTest() == 1, "08 bridge-first JPEG decodes once");
        check(ModelImageConverter.pngEncodeCallsForTest() == 1, "08 bridge-first JPEG encodes once");
        try (var reverseWire = YSMBinarySerializer.serialize(raw, 32, true)) {
            check(reverseWire.toArray().length > 0, "08 serializer accepts bridge-first conversion");
        }
        check(ModelImageConverter.decodeCallsForTest() == 1, "08 bridge-first serializer does not decode again");
        check(ModelImageConverter.pngEncodeCallsForTest() == 1, "08 bridge-first serializer does not encode again");
    }

    /**
     * When the loaded DLL carries the additive WebP entry, model-image validation must take it and skip the Java
     * decoder/PNG encoder. An older DLL returns null here and this check stays silent; the Java fallback is covered by
     * the normal validation checks in the same run.
     */
    private static void checkNativeWebpReuse() throws Exception {
        byte[] webp = losslessWebpBytes();
        byte[] nativePng = NativeImages.encodeWebpAsPng(webp, 2);
        if (nativePng == null) {
            return;
        }
        ModelImageConverter.resetDecodeCallsForTest();
        byte[] converted = ModelImageConverter.validateHistoricalImage(webp, 16, 16, 4, 1);
        check(converted != null && isPng(converted), "08 native WebP normalization returns PNG");
        check(
            ModelImageConverter.decodeCallsForTest() == 0,
            "08 native WebP normalization skips the Java decoder");
        check(
            ModelImageConverter.pngEncodeCallsForTest() == 0,
            "08 native WebP normalization skips the Java PNG encoder");
        check(
            Arrays.equals(NativeImages.decodePng(nativePng), NativeImages.decodePng(converted)),
            "08 native WebP normalization preserves pixels");
        // P1-01: the VP8L alpha hint must not change a single sample; compared against WebpDecoder#getRGB.
        passed += WebpDecodeCheck.runAlphaHintParity();
    }

    private static byte[] losslessWebpBytes() throws Exception {
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                image.setRGB(
                    x,
                    y,
                    ((x * 16) & 0xFF) << 24 | ((x * 17 + y * 3) & 0xFF) << 16
                        | ((y * 19) & 0xFF) << 8
                        | ((x + y) & 0xFF));
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WebpEncoder encoder = new WebpEncoder();
        encoder.setLossless(true);
        encoder.write(image, out);
        return out.toByteArray();
    }

    /** The WebP lossless decoder returns TYPE_4BYTE_ABGR; the fast raster read must equal getRGB exactly. */
    private static void checkAbgrFastPath() {
        BufferedImage image = new BufferedImage(7, 5, BufferedImage.TYPE_4BYTE_ABGR);
        WritableRaster raster = image.getRaster();
        byte[] data = ((DataBufferByte) raster.getDataBuffer()).getData();
        new Random(0x08_04_04L).nextBytes(data);
        int[] fast = ModelImageConverter.fastArgbForTest(image);
        check(fast != null, "08 ABGR full image uses the fast path");
        int[] expected = image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
        check(Arrays.equals(fast, expected), "08 ABGR raster fast path matches getRGB pixel-for-pixel");
        check(
            ModelImageConverter.fastArgbForTest(new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB)) == null,
            "08 non-ABGR images keep the generic getRGB path");

        // Review P2: `getSubimage` shares the parent's pixel buffer and reports the crop as the sample-model
        // translation, so a reader that starts at the buffer offset picks the neighbouring pixel of every row.
        // A 5x3 image whose only red pixel is at (2,1), cropped from (1,0), must place it at index 4; the buffer
        // offset would land on index 5. The corners happen to match, so the old corner probe could not catch it.
        BufferedImage source = new BufferedImage(5, 3, BufferedImage.TYPE_4BYTE_ABGR);
        source.setRGB(2, 1, 0xFFFF0000);
        BufferedImage sub = source.getSubimage(1, 0, 3, 3);
        check(
            sub.getRaster()
                .getSampleModelTranslateX() != 0,
            "08 ABGR sub-image raster reports a non-zero sample-model translation");
        int[] subExpected = sub.getRGB(0, 0, 3, 3, null, 0, 3);
        check(subExpected[4] == 0xFFFF0000, "08 ABGR sub-image fixture keeps the red pixel at index 4");
        check(
            ModelImageConverter.fastArgbForTest(sub) == null,
            "08 ABGR sub-image with a translated raster keeps the generic getRGB path");
    }

    private static byte[] jpegBytes() throws Exception {
        BufferedImage image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 32; y++) {
            for (int x = 0; x < 32; x++) {
                image.setRGB(x, y, 0xFF000000 | (x * 8 << 16) | (y * 8 << 8) | ((x + y) * 4));
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "jpg", out)) {
            throw new AssertionError("JPEG writer unavailable");
        }
        return out.toByteArray();
    }

    private static byte[] plainPngBytes() throws Exception {
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                image.setRGB(x, y, (x * 16 << 16) | (y * 16 << 8) | 0x80);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", out)) {
            throw new AssertionError("PNG writer unavailable");
        }
        return out.toByteArray();
    }

    private static byte[] pngBytes() throws Exception {
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                image.setRGB(x, y, ((x * 16) << 24) | (x * 16 << 16) | (y * 16 << 8) | 0x80);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", out)) {
            throw new AssertionError("PNG writer unavailable");
        }
        return out.toByteArray();
    }

    private static byte[] rgbaBytes(int width, int height) {
        byte[] bytes = new byte[width * height * 4];
        new Random(0x08_08_08L).nextBytes(bytes);
        return bytes;
    }

    private static boolean isPng(byte[] data) {
        return data != null && data.length >= 8 && data[0] == (byte) 0x89 && data[1] == 'P' && data[2] == 'N'
            && data[3] == 'G';
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
