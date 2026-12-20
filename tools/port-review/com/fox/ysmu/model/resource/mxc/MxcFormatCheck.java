package com.fox.ysmu.model.resource.mxc;

import static com.fox.ysmu.model.resource.mxc.PortReviewCheck.field;
import static com.fox.ysmu.model.resource.mxc.PortReviewCheck.integer;
import static com.fox.ysmu.model.resource.mxc.PortReviewCheck.join;
import static com.fox.ysmu.model.resource.mxc.PortReviewCheck.scalar;
import static com.fox.ysmu.model.resource.mxc.PortReviewCheck.text;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import javax.imageio.ImageIO;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.ZtxImage;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;

import rip.ysm.zstd.ZstdCompressor;

/** Independent versioned fixtures matching BinaryUtil, AssetContainerWriter and native image/ztx.cc. */
final class MxcFormatCheck {

    private static final byte[] PIXELS = { (byte) 255, 16, 8, (byte) 255, 64, 34, 102, (byte) 128 };
    private static final String SCHEMA = "0.1.3-unstable";
    private static final String NAMED = "Alice/Maid@1.0.0";
    private static final String DIGEST = "42".repeat(32);
    private final byte[] geometry;
    private final byte[] ztx;
    private final byte[] png;

    private MxcFormatCheck(RawYsmModel model) throws IOException {
        geometry = PortReviewCheck.geometry(model.mainEntity.armModel);
        ztx = ztx(2, 1, PIXELS);
        png = ModelImageConverter.rgbaToPng(PIXELS, 2, 1);
    }

    static void run(RawYsmModel raw, Path output) throws Exception {
        var test = new MxcFormatCheck(raw);
        test.current(output);
        test.historical();
        test.corrupt();
        System.out.println("MXC_FORMAT_RESULT container=0.1.2-unstable schema=0.1.3-unstable legacy=pass ztx=pass");
    }

    private void current(Path output) throws Exception {
        // UnsignedPropertyVectorTest.java:51-83. A full-size ID and 255-byte vendor both exceed signed byte range.
        String longId = "A".repeat(32) + "/" + "B".repeat(32) + "@1.2.3-" + "x".repeat(122);
        byte[] current = fixture(f -> {
            f.id = longId;
            f.vendor = new byte[255];
            Arrays.fill(f.vendor, (byte) 'v');
            f.compress = true;
            f.highBlob = true;
        });
        Files.write(output.resolve("review_mxc_013_ztx.mxc"), current);
        var container = new MxcContainer(current);
        check(container.currentSchema() && container.modelHash().equals(longId), "unsigned property lengths");
        var model = MxcModelReader.read(current);
        check(model.mainEntity.physics != null, "admitted physics");
        check(Boolean.FALSE.equals(model.properties.individualExtraPlayerUpdate)
            && Boolean.TRUE.equals(model.properties.individualShadowPlayerUpdate), "optional update overrides");
        check(model.properties.hasRoamingDeclaration && model.properties.roamingFields.isEmpty(),
            "explicit empty declaration");
        var skin = model.mainEntity.textures.get("skin");
        check(skin.imageFormat == -1 && Arrays.equals(skin.data, PIXELS), "ZTX main texture decoded to RGBA");
        pixels(model.previewImage, "ZTX preview");
        pixels(ModelImageConverter.toPng(ztx, "skin.ztx").data, "raw texture conversion");
        var data = RawYsmModelAdapter.toLegacyModelData(model, "ztx_fixture");
        pixels(data.getTexture().get("skin.png"), "legacy bridge texture");
        var absent = MxcModelReader.read(fixture(f -> f.extensions = false));
        check(absent.mainEntity.physics == null && absent.properties.individualShadowPlayerUpdate == null
            && absent.properties.individualExtraPlayerUpdate == null, "omitted fields remain absent");
    }

    private void historical() throws IOException {
        for (int patch = 0; patch <= 2; patch++) {
            var f = new Fixture();
            f.patch = patch;
            f.schema = patch == 2 ? "0.1.2-unstable" : "0.1.1-unstable";
            f.id = patch == 0 ? DIGEST : NAMED;
            f.rawDigest = patch == 0;
            f.extensions = false;
            f.usePng();
            var model = MxcModelReader.read(f.encode());
            check(model.properties.stableModelId.equals(patch == 0 ? "hash:" + DIGEST : NAMED),
                "historical identity " + patch);
            check(model.properties.hasRoamingDeclaration == (patch == 2), "historical program profile " + patch);
            check(model.mainEntity.physics == null && model.properties.individualExtraPlayerUpdate == null,
                "historical absence " + patch);
        }
        // Old local fixtures used uint16 short strings, with optional physics already present.
        for (boolean binaryId : List.of(false, true)) {
            var f = new Fixture();
            f.patch = 0;
            f.schema = binaryId ? "0.1.1-unstable" : "0.1.2-unstable";
            f.wide = true;
            f.rawDigest = binaryId;
            f.id = binaryId ? DIGEST : NAMED;
            f.usePng();
            var model = MxcModelReader.read(f.encode());
            check(model.mainEntity.physics != null && model.properties.hasRoamingDeclaration != binaryId,
                "historical 1.7 envelope");
        }
    }

    private void corrupt() throws Exception {
        reject(f -> f.patch = 3, "Unsupported MXC container");
        reject(f -> f.patch = 1, "Unsupported MXC container");
        reject(f -> f.schema = "0.1.4-unstable", "Unsupported MXC container");
        reject(f -> f.schema = "0.1.3-snapshot", "Unsupported MXC container");
        reject(f -> f.schema = "0.1.1-unstable", "Unsupported MXC container");
        reject(f -> f.qualifier = "snapshot", "Unsupported MXC container");
        reject(f -> f.qualifier = "unstable\0x", "nonzero padding");
        reject(f -> f.wide = true, "Unsupported MXC container");
        reject(f -> f.vendor = new byte[] { 0 }, "non-ASCII or NUL");
        reject(f -> f.vendor = new byte[] { (byte) 0xf0 }, "non-ASCII or NUL");
        reject(f -> f.rawDigest = true, "manifest identity mismatch");
        reject(f -> f.iconSource = 2, "icon source");
        reject(f -> f.chunkEncoding = "PNG", "image encoding");
        reject(f -> f.image = new byte[12], "ZTX image header");
        reject(f -> f.image = ztx(1, 2, PIXELS), "ZTX dimensions");
        reject(f -> f.image = ztx(2, 1, new byte[4]), "ZTX frame size");
        reject(f -> f.image = Arrays.copyOf(ztx, ztx.length - 1), "ZTX");
        reject(f -> f.image = ztx(Integer.MAX_VALUE, Integer.MAX_VALUE, PIXELS), "ZTX dimensions");
        try {
            ZtxImage.decode(ztx, 2, 1, 7);
            throw new AssertionError("ZTX exceeded available image bytes");
        } catch (IOException expected) {
            check(expected.getMessage().contains("budget"), "ZTX bounded decode");
        }
    }

    private void reject(Consumer<Fixture> edit, String expected) throws IOException {
        byte[] invalid = fixture(edit);
        try {
            MxcModelReader.read(invalid);
            throw new AssertionError("accepted invalid MXC: " + expected);
        } catch (IOException error) {
            if (!error.getMessage().contains(expected))
                throw new AssertionError("wanted " + expected + ", got " + error, error);
        }
    }

    private byte[] fixture(Consumer<Fixture> edit) throws IOException {
        var value = new Fixture();
        edit.accept(value);
        return value.encode();
    }

    private static void pixels(byte[] data, String label) throws IOException {
        check(data != null, label);
        var image = ImageIO.read(new ByteArrayInputStream(data));
        check(image != null && image.getWidth() == 2 && image.getHeight() == 1
            && image.getRGB(0, 0) == 0xffff1008 && image.getRGB(1, 0) == 0x80402266, label);
    }

    // MXC uses standard Zstandard frames. ZstdUtil.compress intentionally omits the checksum for the
    // older YsmZstd wire transformation, whose reverse operation clears the checksum bit on receipt.
    private static byte[] standardFrame(byte[] input) {
        var encoder = new ZstdCompressor();
        byte[] result = new byte[encoder.maxCompressedLength(input.length)];
        int written = encoder.compress(input, 0, input.length, result, 0, result.length);
        return Arrays.copyOf(result, written);
    }

    private static byte[] ztx(int width, int height, byte[] pixels) {
        byte[] compressed = standardFrame(pixels);
        return ByteBuffer.allocate(12 + compressed.length).order(ByteOrder.LITTLE_ENDIAN)
            .put(new byte[] { 'z', 't', 'x', '1' }).putInt(width).putInt(height).put(compressed).array();
    }

    private final class Fixture {

        int patch = 2;
        String schema = SCHEMA;
        String qualifier = "unstable";
        String id = NAMED;
        boolean rawDigest;
        boolean extensions = true;
        boolean wide;
        boolean compress;
        boolean highBlob;
        int iconSource;
        byte[] vendor = ascii("ysmu-review");
        String format = "ZTX";
        String chunkEncoding = "ZTX";
        byte[] image = ztx;

        void usePng() {
            image = png;
            format = "PNG";
            chunkEncoding = "PNG";
        }

        byte[] encode() throws IOException {
            byte[] identifier = ascii(id);
            if (rawDigest) {
                identifier = new byte[32];
                Arrays.fill(identifier, (byte) 0x42);
            }
            byte[] properties = join(field(1, identifier), text(3, "3.0.0"),
                extensions ? join(integer(4, 0), integer(5, 1)) : new byte[0]);
            byte[] info = join(field(2, properties), field(3, text(4, "skin")), integer(6, 1), integer(7, iconSource));
            byte[] definition = join(field(1, join(text(1, "main"), field(2, geometry))),
                field(1, join(text(1, "arm"), field(2, geometry))));
            if (extensions) definition = join(definition, field(4, join(text(1, "main"), field(2, field(1,
                join(scalar(1, 0), scalar(2, -9.8f), scalar(3, 0)))))));
            byte[] idField = highBlob ? new byte[] { 8, -1, -1, -1, -1, 15 } : integer(1, 2);
            byte[] descriptor = join(idField, text(2, format), integer(3, 2), integer(4, 1), integer(5, 1));
            byte[] player = join(text(1, "player"), integer(2, 1), integer(4, 1),
                field(5, join(text(1, "skin"), field(2, field(1, descriptor)))));
            byte[] manifest = join(field(1, player), field(3, info));
            byte[] stored = compress ? standardFrame(definition) : definition;
            var props = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
            shortString(props.putShort((short) 0), ascii(schema));
            shortString(props.putShort((short) 1), vendor);
            shortString(props.putShort((short) 2), ascii(id));
            var table = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
            chunk(table, "verification", "BLAKE3", 34, 0, new byte[32]);
            chunk(table, "manifest", "", manifest.length, 0, hash(manifest));
            chunk(table, "thumb-button", format, image.length, 2 << 16 | 1, hash(image));
            chunk(table, "blob-1", compress ? "zstd" : "", stored.length, compress ? definition.length : 0,
                hash(definition));
            chunk(table, highBlob ? "blob-4294967295" : "blob-2", chunkEncoding, image.length, 2 << 16 | 1,
                hash(image));

            var header = ByteBuffer.allocate(75 + props.position() + table.position()).order(ByteOrder.LITTLE_ENDIAN);
            header.put(new byte[] { (byte) 239, (byte) 187, (byte) 191, 'Y', 'S', 'G', 'P', '2', 10, 10, 0 });
            header.putShort((short) 64).put((byte) 0).putShort((short) 1).putShort((short) patch);
            header.put(Arrays.copyOf(ascii(qualifier), 13)).put(Arrays.copyOf(ascii("mixel/character"), 32));
            header.putShort((short) 3).putShort((short) 5).putInt(props.position()).putInt(table.position());
            header.put(props.flip()).put(table.flip());
            return join(header.array(), hash(header.array()), new byte[2], manifest, image, stored, image);
        }

        private void chunk(ByteBuffer output, String name, String encoding, int size, int decoded, byte[] hash) {
            shortString(output, ascii(name));
            shortString(output, ascii(encoding));
            output.putInt(size).putInt(decoded).putInt(0).put((byte) 0).put(hash);
        }

        private void shortString(ByteBuffer output, byte[] bytes) {
            if (wide) output.putShort((short) bytes.length);
            else output.put((byte) bytes.length);
            output.put(bytes);
        }
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] hash(byte[] bytes) {
        return Blake3.initHash().update(bytes).doFinalize(32);
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
    }
}
