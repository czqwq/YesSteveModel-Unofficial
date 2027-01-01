package com.fox.ysmu.model.resource;

import java.awt.Point;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferByte;
import java.awt.image.PixelInterleavedSampleModel;
import java.awt.image.SampleModel;
import java.awt.image.WritableRaster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import javax.imageio.ImageIO;

import com.fox.ysmu.nativebridge.NativeImages;

import rip.ysm.imagestream.webp.WebpDecoder;
import rip.ysm.imagestream.webp.WebpEncoder;

/**
 * WebP lossless raster parity for the decoder's direct-byte fast path.
 * <p>
 * {@code WDecoder} paints the VP8L image with one {@code setDataElements}/{@code getDataElements} per pixel. The
 * WebP lossless output is a {@code TYPE_4BYTE_ABGR} image, so {@code PixelRasterAccess} can write its A,B,G,R bytes
 * directly. This fixture proves three things with encoder-generated, in-memory fixtures (nothing is written to the
 * repository):
 * <ul>
 * <li>the direct and generic paths produce identical pixels for alpha, no-alpha, palette, predictor/inverse
 * transform and backward-reference inputs;</li>
 * <li>a flat image (no transforms) makes zero generic raster calls on the direct path while the old path makes one
 * {@code setDataElements} per pixel plus one {@code getDataElements} per reference - the old implementation fails
 * this assertion;</li>
 * <li>an A,B,G,R layout that does not match {@code TYPE_4BYTE_ABGR} (R,G,B,A here) keeps the generic path, so the
 * decoder never guesses a layout.</li>
 * </ul>
 * The decoder's top-level image is decoded through {@code createWritableChild}; the counting checks therefore cover
 * the child raster as well. A translated child is also exercised directly.
 */
public final class WebpDecodeCheck {

    private static final int[] ABGR_OFFSETS = { 3, 2, 1, 0 };
    private static final int[] RGBA_OFFSETS = { 0, 1, 2, 3 };

    private static int passed;

    private WebpDecodeCheck() {}

    public static void main(String[] args) throws Exception {
        int checks = run();
        System.out.println("WEBP_DECODE_CHECK_RESULT pass=" + checks + " fail=0");
    }

    /** Runs the WebP checks and returns how many assertions passed. */
    public static int run() throws Exception {
        passed = 0;
        Method directAccess = Class.forName("rip.ysm.imagestream.webp.data.PixelRasterAccess")
            .getDeclaredMethod("setDirectByteAccessEnabledForTest", boolean.class);
        directAccess.setAccessible(true);
        try {
            checkEndToEndParity(directAccess);
            checkPerPixelCounts(directAccess);
            checkTranslatedChild(directAccess);
            checkBufferOffset(directAccess);
            checkLossyVp8IsUnaffected(directAccess);
        } finally {
            directAccess.invoke(null, true);
        }
        optionalBenchmark(directAccess);
        return passed;
    }

    /** The direct and generic decoders must agree with each other and with the lossless source pixels. */
    private static void checkEndToEndParity(Method directAccess) throws Exception {
        for (Fixture fixture : fixtures()) {
            byte[] webp = encodeLossless(fixture.image);
            setDirect(directAccess, true);
            BufferedImage direct = new WebpDecoder().read(webp);
            setDirect(directAccess, false);
            BufferedImage generic = new WebpDecoder().read(webp);
            check(
                direct.getWidth() == fixture.width && direct.getHeight() == fixture.height,
                "webp lossless dimensions " + fixture.name);
            check(direct.getType() == BufferedImage.TYPE_4BYTE_ABGR, "webp lossless type " + fixture.name);
            int[] directPixels = pixels(direct);
            check(Arrays.equals(directPixels, pixels(generic)), "webp direct/generic pixel parity " + fixture.name);
            check(Arrays.equals(directPixels, fixture.pixels), "webp lossless round trip " + fixture.name);
        }
    }

    /**
     * A flat image has no VP8L transforms, so every generic write/read comes from the decoder itself. The direct
     * path bypasses them all; the old path needs one write per pixel and one read per copied pixel.
     */
    private static void checkPerPixelCounts(Method directAccess) throws Exception {
        Fixture flat = fixture("flat", 64, 64, (x, y) -> 0xFF3366CC);
        byte[] webp = encodeLossless(flat.image);

        DecodeResult direct = decodeWebp(directAccess, webp, flat.width, flat.height, ABGR_OFFSETS, true);
        DecodeResult generic = decodeWebp(directAccess, webp, flat.width, flat.height, ABGR_OFFSETS, false);
        int pixels = flat.width * flat.height;
        check(
            direct.setCalls == 0 && direct.getCalls == 0,
            "webp ABGR direct path bypasses per-pixel raster access");
        check(
            generic.setCalls >= pixels && generic.getCalls > 0,
            "webp ABGR generic path keeps per-pixel raster access");
        check(
            Arrays.equals(argb(direct.raster), argb(generic.raster)),
            "webp counted direct/generic pixel parity");

        // R,G,B,A is not the TYPE_4BYTE_ABGR memory layout: the accessor must decline and leave every call to the
        // generic path, with identical pixels and call counts either way.
        DecodeResult rgbaDirect = decodeWebp(directAccess, webp, flat.width, flat.height, RGBA_OFFSETS, true);
        DecodeResult rgbaGeneric = decodeWebp(directAccess, webp, flat.width, flat.height, RGBA_OFFSETS, false);
        check(
            rgbaDirect.setCalls == rgbaGeneric.setCalls && rgbaDirect.getCalls == rgbaGeneric.getCalls
                && rgbaDirect.setCalls > 0,
            "webp non-ABGR layout keeps the generic raster path");
        check(
            Arrays.equals(argb(rgbaDirect.raster), argb(rgbaGeneric.raster)),
            "webp non-ABGR fallback pixel parity");
    }

    /** A translated {@code createWritableChild} shares the parent's buffer; the direct accessor must honour it. */
    private static void checkTranslatedChild(Method directAccess) throws Exception {
        setDirect(directAccess, true);
        BufferedImage image = new BufferedImage(16, 12, BufferedImage.TYPE_4BYTE_ABGR);
        WritableRaster child = image.getRaster()
            .createWritableChild(3, 2, 10, 8, 0, 0, null);
        Class<?> accessClass = Class.forName("rip.ysm.imagestream.webp.data.PixelRasterAccess");
        Method of = accessClass.getDeclaredMethod("of", WritableRaster.class);
        of.setAccessible(true);
        Method isDirect = accessClass.getDeclaredMethod("isDirect");
        isDirect.setAccessible(true);
        Method set = accessClass.getDeclaredMethod("set", int.class, int.class, byte[].class);
        set.setAccessible(true);
        Method get = accessClass.getDeclaredMethod("get", int.class, int.class, byte[].class);
        get.setAccessible(true);
        Object access = of.invoke(null, child);
        check((Boolean) isDirect.invoke(access), "webp translated child raster uses direct access");
        // Band order is R,G,B,A for both the byte[] API and getDataElements.
        byte[] written = { (byte) 0x12, (byte) 0x34, (byte) 0x56, (byte) 0x78 };
        set.invoke(access, 0, 0, written);
        byte[] read = new byte[4];
        get.invoke(access, 0, 0, read);
        byte[] rasterRead = new byte[4];
        child.getDataElements(0, 0, rasterRead);
        check(Arrays.equals(read, written), "webp translated child byte round trip");
        check(Arrays.equals(rasterRead, written), "webp translated child matches the raster");
    }

    /** A {@link DataBufferByte} whose bank starts at a non-zero offset must still map to the same pixels. */
    private static void checkBufferOffset(Method directAccess) throws Exception {
        setDirect(directAccess, true);
        DataBufferByte buffer = new DataBufferByte(new byte[8 * 8 * 4 + 32], 8 * 8 * 4, 17);
        PixelInterleavedSampleModel sampleModel = new PixelInterleavedSampleModel(
            DataBuffer.TYPE_BYTE,
            8,
            8,
            4,
            8 * 4,
            ABGR_OFFSETS);
        WritableRaster raster = new CountingRaster(sampleModel, buffer);
        Class<?> accessClass = Class.forName("rip.ysm.imagestream.webp.data.PixelRasterAccess");
        Method of = accessClass.getDeclaredMethod("of", WritableRaster.class);
        of.setAccessible(true);
        Method isDirect = accessClass.getDeclaredMethod("isDirect");
        isDirect.setAccessible(true);
        Method set = accessClass.getDeclaredMethod("set", int.class, int.class, byte[].class);
        set.setAccessible(true);
        Method get = accessClass.getDeclaredMethod("get", int.class, int.class, byte[].class);
        get.setAccessible(true);
        Object access = of.invoke(null, raster);
        check((Boolean) isDirect.invoke(access), "webp non-zero data buffer offset uses direct access");
        byte[] written = { (byte) 0x21, (byte) 0x43, (byte) 0x65, (byte) 0x87 };
        set.invoke(access, 3, 5, written);
        byte[] read = new byte[4];
        get.invoke(access, 3, 5, read);
        byte[] rasterRead = new byte[4];
        raster.getDataElements(3, 5, rasterRead);
        check(Arrays.equals(read, written), "webp non-zero data buffer offset byte round trip");
        check(Arrays.equals(rasterRead, written), "webp non-zero data buffer offset matches the raster");
    }

    /**
     * {@code Frame.getBufferedImage} already writes an int[] for lossy VP8, so there is no per-pixel raster path to
     * accelerate. The switch must still not change a single decoded pixel.
     */
    private static void checkLossyVp8IsUnaffected(Method directAccess) throws Exception {
        BufferedImage source = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 32; y++) {
            for (int x = 0; x < 32; x++) {
                source.setRGB(x, y, (x * 8 << 16) | (y * 8 << 8) | ((x + y) * 4));
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WebpEncoder encoder = new WebpEncoder();
        encoder.setLossless(false);
        encoder.write(source, out);
        byte[] webp = out.toByteArray();
        setDirect(directAccess, true);
        BufferedImage direct = new WebpDecoder().read(webp);
        setDirect(directAccess, false);
        BufferedImage generic = new WebpDecoder().read(webp);
        check(direct.getType() == BufferedImage.TYPE_INT_RGB, "lossy webp decodes as TYPE_INT_RGB");
        check(Arrays.equals(pixels(direct), pixels(generic)), "lossy webp is unchanged by the raster switch");
    }

    /**
     * Alpha-hint parity for the production native WebP normalisation.
     * <p>
     * VP8L's {@code alpha_is_used} bit is a hint, not a decoder directive: RFC 9649 §3.4 leaves the samples
     * authoritative, and the Java reference decoder ({@code WebpDecoder}) never reads the bit. The review's
     * counter-example is a 4x4 lossless image whose only difference is that bit - Java returns {@code 0x6F010203}
     * for both, while a decoder that honours the hint turns the semi-transparent pixel opaque. Each fixture is
     * therefore compared against {@code WebpDecoder#read} + {@code getRGB}, not against another native decoder, with
     * the hint cleared and set: semi-transparent, fully transparent but RGB non-zero, partially transparent and
     * fully opaque. The reference pixels are also checked for the alpha coverage they are supposed to represent, so
     * an oracle that itself lost transparency cannot make the parity pass.
     * <p>
     * Returns the assertions that passed; the caller adds them to its own count. An older DLL without the additive
     * WebP entry skips the section (the Java checks above still ran).
     */
    public static int runAlphaHintParity() throws Exception {
        List<AlphaHintFixture> fixtures = alphaHintFixtures();
        if (NativeImages.encodeWebpAsPng(fixtures.get(0).webp, 2) == null) {
            System.out.println("SKIP webp alpha-hint parity (the loaded DLL has no WebP entry)");
            return 0;
        }
        int start = passed;
        for (AlphaHintFixture fixture : fixtures) {
            for (boolean hint : new boolean[] { false, true }) {
                checkAlphaHintParity(fixture, hint);
            }
        }
        return passed - start;
    }

    private static void checkAlphaHintParity(AlphaHintFixture fixture, boolean hint) throws Exception {
        String label = "webp alpha-hint " + fixture.name + " hint=" + (hint ? 1 : 0);
        byte[] webp = withAlphaHint(fixture.webp, hint);

        BufferedImage reference = new WebpDecoder().read(webp);
        if (reference == null) {
            throw new AssertionError(label + ": the Java reference decoder returned null");
        }
        int[] expected = pixels(reference);
        check(
            Arrays.equals(distinctAlphas(expected), fixture.alphas),
            label + ": the reference keeps alpha " + Arrays.toString(fixture.alphas));
        check(
            (expected[0] & 0xFFFFFF) == fixture.firstRgb,
            label + ": the reference keeps RGB " + String.format("%06x", fixture.firstRgb));

        byte[] png = ModelImageConverter.validateHistoricalImage(
            webp,
            reference.getWidth(),
            reference.getHeight(),
            4,
            1);
        check(png != null && isPng(png), label + ": the native normalisation returns a PNG");
        BufferedImage converted = ImageIO.read(new ByteArrayInputStream(png));
        if (converted == null) {
            throw new AssertionError(label + ": the normalised PNG does not decode");
        }
        check(
            converted.getWidth() == reference.getWidth() && converted.getHeight() == reference.getHeight(),
            label + ": the normalised PNG keeps the dimensions");
        check(
            Arrays.equals(pixels(converted), expected),
            label + ": the native pixels equal WebpDecoder#read + getRGB");
    }

    /**
     * Lossless stills that pin every alpha class. The bytes are image-webp 0.2.5 output (the crate the native module
     * links) so both decoders accept them; the hint bit is flipped afterwards, exactly like the review did.
     */
    private static List<AlphaHintFixture> alphaHintFixtures() {
        List<AlphaHintFixture> fixtures = new ArrayList<>();
        // The review's counter-example: 4x4, every pixel 0x6F010203, only the hint bit differs.
        fixtures.add(
            new AlphaHintFixture(
                "review-4x4-semi-transparent",
                "5249464620000000574542505650384c140000002f03c00000075081540820000a9abec58888fe07",
                0x010203,
                0x6F));
        // Fully transparent with non-zero RGB: dropping the alpha channel would also make the colour visible.
        fixtures.add(
            new AlphaHintFixture(
                "fully-transparent",
                "52494646c2000000574542505650384cb60000002f03c00010cd552022021e082400000000800c00000000004000000000000000000000000000000000000000000000000000080600e0814800000000009c3f000000001800000000000000000000000000000000000000000c0000000000803c10090000000080f31f06000000000000000000000000000000000000000000000000010000000000800712000000000070fe030000000000000000000000000000000000000000000000000000000000000039a7e45c",
                0x010207,
                0));
        // Partial alpha: 0, 85, 170 and 255 in one image.
        fixtures.add(
            new AlphaHintFixture(
                "partial-alpha",
                "52494646c8000000574542505650384cbb0000002f03c00010cd552022021e0839010000008020001c0000000000000000000000000000000000000000000000000000000000f00300003c10090000000080f30700000003000000000000000000000000000000000000000000000000000800980722010000000070fe0300006000000000000000000000000000000000000000000000000000000200f040020000000000ce5f0000000000000000000004000000000000000000000000000000000000000020ff5d1d0e30c0000300",
                0x030521,
                0,
                85,
                170,
                255));
        // Fully opaque: the only input that may be written as RGB8.
        fixtures.add(
            new AlphaHintFixture(
                "opaque",
                "524946469a000000574542505650384c8d0000002f03c00010cd552022021e082400000000803001000000000000000000000000000000000000000000000000000000000000080600e0814800000000009c3f180c0000000000000000000000000000000000000000000000000000000000023c10090000000080f31f0000000000000003000000000000000000000000000000000000000000004040e49a4b2e00",
                0x090440,
                255));
        return fixtures;
    }

    /** Sets or clears the VP8L `alpha_is_used` hint bit in a copy; the bitstream itself is untouched. */
    private static byte[] withAlphaHint(byte[] webp, boolean alpha) {
        byte[] copy = webp.clone();
        int hintByte = vp8lPayloadOffset(copy) + 1 + 3; // bit 28 of the little-endian header
        if (alpha) {
            copy[hintByte] |= 0x10;
        } else {
            copy[hintByte] &= ~0x10;
        }
        return copy;
    }

    /** Byte offset of the first VP8L payload, right after its 4-byte chunk header. */
    private static int vp8lPayloadOffset(byte[] webp) {
        int offset = 12;
        while (offset + 8 <= webp.length) {
            String chunk = new String(webp, offset, 4, StandardCharsets.US_ASCII);
            int length = (webp[offset + 4] & 0xFF) | (webp[offset + 5] & 0xFF) << 8
                | (webp[offset + 6] & 0xFF) << 16
                | (webp[offset + 7] & 0xFF) << 24;
            if ("VP8L".equals(chunk)) {
                return offset + 8;
            }
            offset += 8 + length + (length & 1);
        }
        throw new AssertionError("fixture is not a VP8L WebP");
    }

    private static int[] distinctAlphas(int[] pixels) {
        boolean[] seen = new boolean[256];
        int count = 0;
        for (int pixel : pixels) {
            int alpha = pixel >>> 24;
            if (!seen[alpha]) {
                seen[alpha] = true;
                count++;
            }
        }
        int[] result = new int[count];
        int index = 0;
        for (int alpha = 0; alpha < seen.length; alpha++) {
            if (seen[alpha]) {
                result[index++] = alpha;
            }
        }
        return result;
    }

    private static boolean isPng(byte[] data) {
        return data != null && data.length >= 8 && data[0] == (byte) 0x89 && data[1] == 'P' && data[2] == 'N'
            && data[3] == 'G';
    }

    private static byte[] decodeHex(String text) {
        byte[] bytes = new byte[text.length() / 2];
        for (int index = 0; index < bytes.length; index++) {
            bytes[index] = (byte) Integer.parseInt(text.substring(index * 2, index * 2 + 2), 16);
        }
        return bytes;
    }

    private static final class AlphaHintFixture {

        final String name;
        final byte[] webp;
        final int firstRgb;
        final int[] alphas;

        AlphaHintFixture(String name, String hex, int firstRgb, int... alphas) {
            this.name = name;
            this.webp = decodeHex(hex);
            this.firstRgb = firstRgb;
            this.alphas = alphas;
        }
    }

    private static List<Fixture> fixtures() {
        List<Fixture> fixtures = new ArrayList<>();
        fixtures.add(
            fixture(
                "alpha-gradient",
                48,
                32,
                (x, y) -> ((x * 5 + y * 3) & 0xFF) << 24 | (x * 7 & 0xFF) << 16 | (y * 9 & 0xFF) << 8 | ((x + y)
                    & 0xFF)));
        fixtures.add(randomFixture("opaque-noise", 64, 48, 0x08_10_20L, false));
        fixtures.add(randomFixture("alpha-noise", 32, 32, 0x08_30_40L, true));
        fixtures.add(
            fixture(
                "palette",
                32,
                32,
                (x, y) -> new int[] { 0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0xFFFFFF00, 0xFF00FFFF, 0xFFFF00FF,
                    0xFF808080, 0xFF000000, 0x80FF0000, 0x8000FF00, 0x800000FF, 0xFFFFFFFF }[(x / 2 + y / 2) % 12]));
        fixtures.add(
            fixture(
                "repeat-tile",
                64,
                64,
                (x, y) -> 0xFF000000 | new Random((x % 8) * 8L + y % 8).nextInt(0x1000000)));
        fixtures.add(
            fixture(
                "smooth",
                64,
                64,
                (x, y) -> 0xFF000000 | (x * 4 << 16) | (y * 4 << 8) | ((x + y) * 2)));
        return fixtures;
    }

    private static Fixture fixture(String name, int width, int height, PixelPattern pattern) {
        return new Fixture(name, pattern(name, width, height, pattern));
    }

    private static Fixture randomFixture(String name, int width, int height, long seed, boolean alpha) {
        Random random = new Random(seed);
        int[] values = new int[width * height];
        for (int i = 0; i < values.length; i++) {
            values[i] = alpha ? random.nextInt() : 0xFF000000 | random.nextInt(0x1000000);
        }
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, width, height, values, 0, width);
        return new Fixture(name, image);
    }

    private static BufferedImage pattern(String name, int width, int height, PixelPattern pattern) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image.setRGB(x, y, pattern.argb(x, y));
            }
        }
        return image;
    }

    private static byte[] encodeLossless(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WebpEncoder encoder = new WebpEncoder();
        encoder.setLossless(true);
        encoder.write(image, out);
        return out.toByteArray();
    }

    /**
     * Decodes a VP8L payload straight into a counting sample model. The sample model counts every generic
     * {@code setDataElements}/{@code getDataElements}; the direct path never calls them.
     */
    private static DecodeResult decodeWebp(Method directAccess, byte[] webp, int width, int height, int[] bandOffsets,
        boolean direct) throws Exception {
        setDirect(directAccess, direct);
        CountingSampleModel sampleModel = new CountingSampleModel(width, height, bandOffsets);
        DataBufferByte buffer = new DataBufferByte(width * height * 4);
        WritableRaster raster = new CountingRaster(sampleModel, buffer);
        byte[] payload = vp8lPayload(webp);
        Class<?> readerClass = Class.forName("rip.ysm.imagestream.utility.DataByteLittle");
        Class<?> decoderClass = Class.forName("rip.ysm.imagestream.webp.data.WDecoder");
        Object reader = readerClass.getConstructor(byte[].class)
            .newInstance((Object) payload);
        Constructor<?> constructor = decoderClass.getDeclaredConstructor(readerClass);
        constructor.setAccessible(true);
        Object decoder = constructor.newInstance(reader);
        Method decode = decoderClass.getDeclaredMethod(
            "decodeImageStream",
            WritableRaster.class,
            boolean.class,
            int.class,
            int.class);
        decode.setAccessible(true);
        decode.invoke(decoder, raster, true, width, height);
        return new DecodeResult(raster, sampleModel.setCalls, sampleModel.getCalls);
    }

    private static void setDirect(Method directAccess, boolean direct) throws Exception {
        directAccess.invoke(null, direct);
    }

    private static byte[] vp8lPayload(byte[] webp) {
        int offset = 12;
        while (offset + 8 <= webp.length) {
            String chunk = new String(webp, offset, 4, StandardCharsets.US_ASCII);
            int length = (webp[offset + 4] & 0xFF) | (webp[offset + 5] & 0xFF) << 8 | (webp[offset + 6] & 0xFF) << 16
                | (webp[offset + 7] & 0xFF) << 24;
            if ("VP8L".equals(chunk)) {
                return Arrays.copyOfRange(webp, offset + 8, offset + 8 + length);
            }
            offset += 8 + length + (length & 1);
        }
        throw new AssertionError("fixture is not a VP8L WebP");
    }

    private static int[] pixels(BufferedImage image) {
        return image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
    }

    /** Reads an arbitrary band layout as ARGB; band 0 is red, 1 green, 2 blue, 3 alpha. */
    private static int[] argb(WritableRaster raster) {
        int[] argb = new int[raster.getWidth() * raster.getHeight()];
        int p = 0;
        for (int y = 0; y < raster.getHeight(); y++) {
            for (int x = 0; x < raster.getWidth(); x++) {
                argb[p++] = raster.getSample(x, y, 3) << 24 | raster.getSample(x, y, 0) << 16
                    | raster.getSample(x, y, 1) << 8 | raster.getSample(x, y, 2);
            }
        }
        return argb;
    }

    /**
     * Optional real-image timing: drop the target WebP files into {@code tmp/webp-bench/} and run
     * {@code imageDecodeReuseCheck}. Nothing is read unless that directory exists, and no timings are asserted.
     */
    private static void optionalBenchmark(Method directAccess) throws Exception {
        Path directory = Path.of(System.getProperty("ysmu.repoRoot", "."))
            .toAbsolutePath()
            .normalize()
            .resolve("tmp/webp-bench");
        if (!Files.isDirectory(directory)) {
            return;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(directory)) {
            files = stream.filter(path -> path.getFileName()
                .toString()
                .endsWith(".webp"))
                .sorted()
                .toList();
        }
        for (Path file : files) {
            try {
                benchmarkFile(directAccess, file);
            } catch (Exception failure) {
                System.out.println("SKIP webp " + file.getFileName() + " (" + failure.getMessage() + ")");
            }
        }
    }

    private static void benchmarkFile(Method directAccess, Path file) throws Exception {
        byte[] webp = Files.readAllBytes(file);
        Rectangle size = new WebpDecoder().readDimension(webp);
        if ((long) size.width * size.height > 4096L * 4096L) {
            System.out.println("SKIP webp " + file.getFileName() + " larger than the 4096x4096 model limit");
            return;
        }
        long generic = timeDecode(directAccess, webp, false);
        long direct = timeDecode(directAccess, webp, true);
        System.out.println(
            "BENCH webp " + file.getFileName() + " bytes=" + webp.length + " generic=" + generic + "ms direct="
                + direct + "ms");
    }

    private static long timeDecode(Method directAccess, byte[] webp, boolean direct) throws Exception {
        setDirect(directAccess, direct);
        long best = Long.MAX_VALUE;
        for (int i = 0; i < 3; i++) {
            long start = System.nanoTime();
            BufferedImage image = new WebpDecoder().read(webp);
            long elapsed = System.nanoTime() - start;
            if (image == null) {
                throw new AssertionError("benchmark WebP did not decode");
            }
            best = Math.min(best, elapsed);
        }
        return best / 1_000_000L;
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        passed++;
        System.out.println("PASS " + label);
    }

    private interface PixelPattern {

        int argb(int x, int y);
    }

    private static final class Fixture {

        final String name;
        final BufferedImage image;
        final int width;
        final int height;
        final int[] pixels;

        Fixture(String name, BufferedImage image) {
            this.name = name;
            this.image = image;
            this.width = image.getWidth();
            this.height = image.getHeight();
            this.pixels = image.getRGB(0, 0, this.width, this.height, null, 0, this.width);
        }
    }

    private static final class DecodeResult {

        final WritableRaster raster;
        final long setCalls;
        final long getCalls;

        DecodeResult(WritableRaster raster, long setCalls, long getCalls) {
            this.raster = raster;
            this.setCalls = setCalls;
            this.getCalls = getCalls;
        }
    }

    /** Counts generic per-pixel transfers; the direct path intentionally does not call these. */
    private static final class CountingSampleModel extends PixelInterleavedSampleModel {

        long setCalls;
        long getCalls;

        CountingSampleModel(int width, int height, int[] bandOffsets) {
            super(DataBuffer.TYPE_BYTE, width, height, 4, width * 4, bandOffsets);
        }

        @Override
        public Object getDataElements(int x, int y, Object obj, DataBuffer data) {
            this.getCalls++;
            return super.getDataElements(x, y, obj, data);
        }

        @Override
        public void setDataElements(int x, int y, Object obj, DataBuffer data) {
            this.setCalls++;
            super.setDataElements(x, y, obj, data);
        }
    }

    /** Base {@link WritableRaster} (not the sun.awt subclass) so the counting sample model sees every transfer. */
    private static final class CountingRaster extends WritableRaster {

        CountingRaster(SampleModel sampleModel, DataBuffer dataBuffer) {
            super(sampleModel, dataBuffer, new Point());
        }
    }
}
