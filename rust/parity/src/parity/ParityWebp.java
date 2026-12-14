package parity;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.fox.ysmu.nativebridge.NativeImages;

import rip.ysm.imagestream.webp.WebpDecoder;

/**
 * WebP → PNG parity for {@code NativeImages.encodeWebpAsPng}.
 *
 * <p>
 * The native path is only allowed to replace the Java normalisation when the input is VP8L lossless: it must
 * decode to exactly the pixels {@code new WebpDecoder().read(...)} + {@code getRGB(...)} produce, and the PNG it
 * emits must decode (through {@code NativeImages.decodePng}, i.e. the same facade the texture owner uses) to those
 * pixels. Lossy and animated containers must be declined ({@code null}) so the caller keeps the Java decoder: that is
 * asserted on every built-in {@code .webp} avatar, which ships as VP8/VP8X and is exactly the fallback that matters.
 *
 * <p>
 * The lossless fixtures are snapshots produced by {@code image-webp}'s own encoder (the crate the native module
 * links), so they pin both colour types without committing a binary: {@code rgba} carries a varied alpha channel,
 * {@code rgb} is opaque. Each fixture is compared at the deflate buckets the native encoder exposes (0, 2, 6, 9).
 */
public final class ParityWebp {

    private ParityWebp() {}

    /** 33×17 RGBA8 lossless VP8L: varied RGB and alpha (including alpha 0), encoded by image-webp 0.2.5. */
    private static final byte[] FIXTURE_RGBA = hex(
        "5249464628030000574542505650384c1b0300002f20000410cd552022021e083901000000008407000000000007000000000000000000000000000000000000000000000000c00200003c10090000000080f307000000060000000000000000000000000000000000000000000004000000008c0722010000000070fec000001800000000000000000000000000000000000000000000040000000000f04070e0a0560300cedfe7b0d0f07b2c34fcc742c361e18643a10f8742e38586468786c642e1c6c2c261a1302c341c0a8d7758687458682c2cdc78a1101c0ae11d5adeff571d55a21a55b795a80ad57725aabdeaac1255b76a55a24a559b4a54eb2a5d89aa59f52a512955a012955be995a88ccaa9047e018c700d50c007c01e4e00baa803a4b004582301d0441b40810fe0220b60c00610009fb804b8c11bc0010e015e5105c86106b0430ca0830640121ec00a1a80090b408684bf3807b8c30bc031f601de710550c418208808401f35800ce6005ba8008f0350b105f81fe001cf00a7f801f8c20540050380304200439401f298024890012c98001a56001ec0135a00716c00164803dca30710450060021da004070c02c0860190850be043411775801496006b24009a680328f0015c64010cd800020c0e4a003a2600014401aa0039cc0076880174d00048c203584103306101c89000a6c80394310408210c300028620c104404a08f1a400673802d5480c701a8d802cc9101a8a10f104110608c222a180084110218a20c90c71440820c60c104d0b002f0900468a00310c30e60861c400f208a00c0043a40090e1804800d03200b17c08702d04613208135c01229803a80021fc04516c0800d20c0e0a004a06302104014a0877b803416001bc4015a7842121ec00a1a80090b40860430451ea08c2140086180012a0017f802f8c129c0331e00e6005ba8008f0350b10598230350431f208220c01845802bbc03ece318e0057700e7001264000b2680861580872440031d8018760033e400aa780538c401c01b6e002ef10920006c180059b8003e1480369a0009ac01964801d4d10538c11ec0070a00d71881878312808e09400051801eee01d258006c100768e109e00cff00bef11be0167f008e0000");

    /** 19×11 RGB8 lossless VP8L: opaque gradient, encoded by image-webp 0.2.5. */
    private static final byte[] FIXTURE_RGB = hex(
        "524946469a000000574542505650384c8e0000002f12800200cd552022021e082400000000801800000000000010000000000000000000000000000000000000000000000000000406e0814800000000009cff00000000600000000000000000000000000000000000000000004000000000003c10090000000080f31f00000000000000000300000000000000000000000000000000000002000000402425617f1e");

    private static final int[] LEVELS = { 0, 2, 6, 9 };

    public static void run(Path repo, Report report) {
        if (!NativeBootstrap.available()) {
            report.pending("webp", "encode parity", "native layer unavailable: " + NativeBootstrap.status());
            return;
        }
        if (NativeImages.encodeWebpAsPng(FIXTURE_RGBA, 6) == null) {
            report.pending(
                "webp",
                "encode parity",
                "NativeImages.encodeWebpAsPng returned null for a valid lossless fixture - the loaded artifact does"
                    + " not carry the additive WebP entry yet (or the module is disabled). Rerun after it lands.");
            return;
        }

        int compared = 0;
        String firstFailure = null;
        List<byte[]> lossless = new ArrayList<>();
        lossless.add(FIXTURE_RGBA);
        lossless.add(FIXTURE_RGB);
        List<String> names = new ArrayList<>();
        names.add("fixture-rgba-33x17");
        names.add("fixture-rgb-19x11");

        // Every lossless built-in avatar would be compared too; today the three shipped .webp avatars are lossy and
        // fall into the rejection section below, so the synthetic fixtures are the pixel-parity corpus.
        List<Path> builtinWebp = new ArrayList<>();
        try {
            for (Path file : Corpus.allBuiltinFiles(repo)) {
                if (file.getFileName()
                    .toString()
                    .toLowerCase(Locale.ROOT)
                    .endsWith(".webp")) {
                    builtinWebp.add(file);
                }
            }
        } catch (IOException failure) {
            firstFailure = "could not list the built-in model tree: " + failure;
        }

        if (firstFailure == null) {
            for (Path file : builtinWebp) {
                byte[] bytes;
                try {
                    bytes = Files.readAllBytes(file);
                } catch (IOException failure) {
                    firstFailure = Corpus.name(repo, file) + ": " + failure;
                    break;
                }
                if (!isLosslessStill(bytes)) {
                    continue;
                }
                lossless.add(bytes);
                names.add(Corpus.name(repo, file));
            }
        }

        if (firstFailure == null) {
            for (int index = 0; index < lossless.size(); index++) {
                byte[] webp = lossless.get(index);
                for (int level : LEVELS) {
                    String failure = compare(webp, names.get(index), level);
                    if (failure != null) {
                        firstFailure = failure;
                        break;
                    }
                }
                if (firstFailure != null) {
                    break;
                }
                compared++;
            }
        }

        if (firstFailure == null) {
            long bytes = 0L;
            for (byte[] webp : lossless) {
                bytes += webp.length;
            }
            report.pass(
                "webp",
                "VP8L decode parity",
                compared + " lossless WebP (" + Corpus.humanBytes(bytes) + "), levels 0/2/6/9",
                "",
                "",
                "NativeImages.encodeWebpAsPng's PNG decodes to the exact WebpDecoder#read + getRGB pixels");
        } else {
            report.fail("webp", "VP8L decode parity", compared + "/" + lossless.size() + " compared", "", "", firstFailure);
        }

        // ── Lossy / animated must stay on the Java decoder ─────────────────────────────────────────
        int declined = 0;
        int rejected = 0;
        String firstRejectionFailure = null;
        for (Path file : builtinWebp) {
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(file);
            } catch (IOException failure) {
                firstRejectionFailure = Corpus.name(repo, file) + ": " + failure;
                break;
            }
            String name = Corpus.name(repo, file);
            boolean expectedDecline = !isLosslessStill(bytes);
            byte[] png = NativeImages.encodeWebpAsPng(bytes, 6);
            if (expectedDecline) {
                declined++;
                if (png != null) {
                    firstRejectionFailure = name + ": lossy/animated WebP was normalised natively; it must stay on the"
                        + " Java decoder so pixels do not change";
                    break;
                }
            } else {
                rejected++;
                String failure = compare(bytes, name, 6);
                if (failure != null) {
                    firstRejectionFailure = failure;
                    break;
                }
            }
        }
        if (firstRejectionFailure == null) {
            report.pass(
                "webp",
                "fallback selection",
                declined + " lossy/animated declined, " + rejected + " built-in lossless compared",
                "",
                "",
                "only VP8L still images take the native path; everything else returns null for the Java fallback");
        } else {
            report.fail("webp", "fallback selection", "", "", "", firstRejectionFailure);
        }
    }

    /** Container shape via the existing diagnostic: lossless still (VP8L and no animation flags). */
    private static boolean isLosslessStill(byte[] webp) {
        String shape = NativeImages.describeWebp(webp);
        return shape.contains("webp=lossless") && !shape.contains("animated=yes");
    }

    private static String compare(byte[] webp, String name, int level) {
        BufferedImage javaImage;
        try {
            javaImage = new WebpDecoder().read(webp);
        } catch (Exception failure) {
            return name + ": Java WebpDecoder could not read the fixture: " + failure;
        }
        if (javaImage == null) {
            return name + ": Java WebpDecoder returned null";
        }
        int width = javaImage.getWidth();
        int height = javaImage.getHeight();
        int[] javaPixels = javaImage.getRGB(0, 0, width, height, null, 0, width);

        byte[] png = NativeImages.encodeWebpAsPng(webp, level);
        if (png == null) {
            return name + " (level " + level + "): native encodeWebpAsPng returned null";
        }
        int[] nativePixels = NativeImages.decodePng(png);
        if (nativePixels == null) {
            return name + " (level " + level + "): the emitted PNG does not decode through NativeImages.decodePng";
        }
        if (nativePixels.length != width * height + 2) {
            return name + " (level " + level + "): decoded PNG has " + nativePixels.length + " ints, expected "
                + (width * height + 2);
        }
        if (nativePixels[0] != width || nativePixels[1] != height) {
            return name + " (level " + level + "): PNG is " + nativePixels[0] + "x" + nativePixels[1] + ", Java decoded "
                + width + "x" + height;
        }
        for (int pixel = 0; pixel < javaPixels.length; pixel++) {
            if (nativePixels[pixel + 2] != javaPixels[pixel]) {
                int x = pixel % width;
                int y = pixel / width;
                return name + " (level " + level + "): first differing pixel (" + x + "," + y + "): Java "
                    + hex32(javaPixels[pixel]) + ", native PNG " + hex32(nativePixels[pixel + 2]);
            }
        }
        return null;
    }

    private static String hex32(int value) {
        return String.format(Locale.ROOT, "0x%08x", value);
    }

    private static byte[] hex(String text) {
        int length = text.length() / 2;
        byte[] bytes = new byte[length];
        for (int index = 0; index < length; index++) {
            bytes[index] = (byte) Integer.parseInt(text.substring(index * 2, index * 2 + 2), 16);
        }
        return bytes;
    }
}
