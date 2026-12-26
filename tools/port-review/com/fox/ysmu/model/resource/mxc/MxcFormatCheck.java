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
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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
        protobufFields();
        protobufOwnership();
        protobufSiblings();
        protobufLimits();
        var test = new MxcFormatCheck(raw);
        test.boneHierarchy();
        test.current(output);
        test.stagedChunks(output);
        test.presentationImages();
        test.historical();
        test.corrupt();
        System.out.println("MXC_FORMAT_RESULT container=0.1.2-unstable schema=0.1.3-unstable legacy=pass ztx=pass");
    }

    // ManagedContainer.java:245-265 verifies even chunks the manifest never asks for.
    private void stagedChunks(Path output) throws IOException {
        byte[] bytes = fixture(f -> f.extra = new byte[] { 1, 2, 3 });
        var source = new MxcContainer(bytes);
        Path temp = Files.createTempFile(output, "unreferenced-", ".mxc");
        try (var stage = FileChannel.open(temp, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            var admitted = MxcManagedCompiler.stageBuiltin(bytes, source.fileDigest(), Map.of(), stage);
            check(Arrays.equals(admitted.container().payload("unused"), new byte[] { 1, 2, 3 }),
                "valid unreferenced chunk survives staging");
            bytes[source.chunkInfo("unused").offset()] ^= 1;
            String digest = new MxcContainer(bytes).fileDigest();
            stage.truncate(0);
            rejectWire(() -> MxcManagedCompiler.stageBuiltin(bytes, digest, Map.of(), stage),
                "MXC BLAKE3 verification failed");
            check(stage.size() == bytes.length, "unreferenced chunk rejected in actual staging file");
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void boneHierarchy() throws IOException {
        var forest = MxcModelReader.read(fixture(f -> f.hierarchy(
            "leaf", "left", "other", "", "right", "root", "left", "root", "root", "", "child", "other")));
        var bones = forest.mainEntity.mainModel.bones;
        check(bones.stream().map(bone -> bone.name).toList()
            .equals(List.of("leaf", "other", "right", "left", "root", "child")),
            "out-of-order parents, siblings and multiple roots retain wire order");
        check(bones.get(0).parentName.equals("left") && bones.get(5).parentName.equals("other")
            && Arrays.equals(bones.get(0).pivot, new float[3]) && Arrays.equals(bones.get(0).rotation, new float[3]),
            "parent names and omitted vector defaults survive validation");
        reject(f -> f.hierarchy("", ""), "Invalid MXC bone name");
        reject(f -> f.hierarchy("a", "", "a", ""), "Invalid MXC bone name");
        reject(f -> f.hierarchy("a", "missing"), "MXC bone parent missing");
        reject(f -> f.hierarchy("a", "a"), "MXC bone hierarchy cycle");
        reject(f -> f.hierarchy("root", "", "child", "root", "leaf", "a", "a", "b", "b", "a"),
            "MXC bone hierarchy cycle");

        int depth = 16_384;
        String[] chain = new String[depth * 2];
        for (int i = depth - 1; i >= 0; i--) {
            chain[2 * i] = "bone" + i;
            chain[2 * i + 1] = i == depth - 1 ? "" : chain[2 * i + 2];
        }
        var deep = MxcModelReader.read(fixture(f -> f.hierarchy(chain))).mainEntity.mainModel.bones;
        check(deep.size() == depth && deep.get(0).parentName.equals("bone1")
            && deep.get(depth - 1).parentName.isEmpty(), "deep child-first hierarchy without recursion");
    }

    private static void protobufFields() throws IOException {
        int high = 0x1fff_ffff;
        var wire = new MxcProto().number(1, 0).text(8, "one").number(9, 5).number(high, 42L)
            .scalar(2, -0.0f).floats(2, new float[] { 1.5f, -2 }).scalar(2, 3)
            .number(3, 5).integers(3, new int[] { 6, 300 }).number(3, 7)
            .number(4, 9).text(4, "last").integers(5, new int[] { -1 }).number(6, 0xffff_ffffL)
            .text(8, "two").number(9, 6).number(high, 43L).text(8, "three").encode();
        var value = MixelMessage.read(wire);
        check(value.has(1) && value.integer(1) == 0 && !value.has(0) && !value.has(-1) && !value.has(7)
            && value.integer(7) == 0 && value.scalar(7) == 0 && value.text(7).isEmpty()
            && !value.message(7).has(1) && value.bytes(7) != value.bytes(7), "missing and explicit zero fields");
        check(value.texts(8).equals(List.of("one", "two", "three")) && value.text(8).equals("three")
            && value.integers(9).equals(List.of(5, 6)) && value.number(high) == 43
            && value.integers(high).equals(List.of(42, 43)), "interleaved repeats and highest legal tag");
        var floats = value.floats(2);
        check(Arrays.equals(floats, new float[] { -0.0f, 1.5f, -2, 3 }) && value.scalar(2) == 3
            && value.integers(3).equals(List.of(5, 6, 300, 7)), "mixed packed and unpacked fields");
        floats[1] = -1;
        value.integers(3).clear();
        value.texts(7).add("mutable");
        check(value.floats(2)[1] == 1.5f && value.integers(3).size() == 4 && value.texts(7).isEmpty(),
            "independent repeated values");
        check(value.text(4).equals("last") && value.unsignedIntegers(5).equals(List.of(-1))
            && value.unsignedInteger(6) == -1, "last wire type and unsigned blob ids");
        rejectWire(() -> value.number(4), "Expected protobuf integer");
        rejectWire(() -> value.texts(4), "Expected protobuf string");
        rejectWire(() -> value.integers(5), "Packed integer out of range");
        rejectWire(() -> value.integer(6), "Protobuf integer out of range");
        var fixed64 = MixelMessage.read(join(new byte[] { 9, 0, 0, 0, 0, 0, 0, 0, 0 }, integer(2, 8)));
        check(fixed64.has(1) && fixed64.integer(2) == 8, "unknown fixed64 retains its wire position");
        rejectWire(() -> fixed64.integer(1), "Expected protobuf integer");
        rejectWire(() -> fixed64.scalar(1), "Expected protobuf float");
        rejectWire(() -> fixed64.floats(1), "Expected packed floats");
        rejectWire(() -> fixed64.integers(1), "Expected packed integers");
        rejectWire(() -> fixed64.bytes(1), "Expected protobuf bytes");
        rejectWire(() -> MixelMessage.read(new byte[] { 0 }), "Invalid protobuf tag");
        rejectWire(() -> MixelMessage.read(new byte[] { 11 }), "Unsupported protobuf wire type");
        rejectWire(() -> MixelMessage.read(new byte[] { 9, 0 }), "Truncated protobuf field");
        rejectWire(() -> MixelMessage.read(new byte[] { 13, 0 }), "Truncated protobuf field");
        rejectWire(() -> MixelMessage.read(new byte[] { 8, -1, -1, -1, -1, -1, -1, -1, -1, -1, 2 }),
            "Protobuf varint overflow");
        rejectWire(() -> MixelMessage.read(scalar(1, Float.NaN)).scalar(1), "Non-finite model value");
        var vector = MixelMessage.read(join(field(3, scalar(1, -0.0f)), field(3, scalar(1, -123.25f)),
            field(3, join(scalar(1, 1), scalar(1, 2)))));
        var mixed = vector.expressionVector(3);
        check(mixed[0].equals(-0.0f) && mixed[1].equals(-123.25f)
            && ((MixelMessage) mixed[2]).scalar(1) == 2, "canonical and repeated vector fields");
        var borrowed = MixelMessage.read(field(1, field(3, scalar(1, 1)))).message(1);
        var oldVector = borrowed.expressionVector(3);
        System.arraycopy(scalar(1, 2), 0, borrowed.bytes(3), 0, 5);
        check(oldVector[0].equals(1f) && borrowed.expressionVector(3)[0].equals(2f),
            "vector respects mutable field ownership");
        rejectWire(() -> vector.expressionVector(4), "Invalid MXC keyframe vector");
        rejectWire(() -> MixelMessage.read(field(3, scalar(1, Float.NaN))).expressionVector(3),
            "Non-finite model value");
        rejectWire(() -> MixelMessage.read(scalar(1, Float.POSITIVE_INFINITY)).floats(1), "Non-finite packed float");
        rejectWire(() -> MixelMessage.read(join(scalar(1, Float.NaN), field(1, new byte[3]))).floats(1),
            "Invalid packed floats");
    }

    private static void protobufOwnership() throws IOException {
        byte[] wire = field(1, field(2, text(1, "a")));
        var root = MixelMessage.read(wire);
        Arrays.fill(wire, (byte) 0);
        var first = root.message(1);
        var leaf = first.message(2);
        byte[] exposed = root.bytes(1);
        exposed[exposed.length - 1] = 'b';
        var second = root.messages(1).get(0);
        exposed[exposed.length - 1] = 'c';
        check(exposed == root.bytes(1) && first.message(2).text(1).equals("a")
            && second.message(2).text(1).equals("b") && root.message(1).message(2).text(1).equals("c"),
            "children retain their own values before and after the parent exposes bytes");
        byte[] nested = first.bytes(2);
        nested[nested.length - 1] = 'd';
        check(leaf.text(1).equals("a") && first.message(2).text(1).equals("d") && nested == first.bytes(2)
            && root.message(1).message(2).text(1).equals("c"), "mutating a borrowed field stays local");
        leaf.bytes(1)[0] = 'e';
        check(leaf.text(1).equals("e") && leaf.texts(1).equals(List.of("e")), "text sees the exposed bytes");
        var bounded = MixelMessage.read(field(1, join(field(1, new byte[] { 10, 2, 65 }),
            field(2, new byte[] { -128 }), text(3, "ok"), field(4, new byte[0])))).message(1);
        rejectWire(() -> bounded.message(1), "Protobuf length exceeds input");
        rejectWire(() -> bounded.integers(2), "Truncated protobuf field");
        check(bounded.text(3).equals("ok") && bounded.has(4) && bounded.bytes(4) == bounded.bytes(4),
            "a truncated child cannot consume a neighbor, and explicit empty bytes retain identity");
    }

    private static void protobufSiblings() throws IOException {
        // animation.proto:29-41. Repeated keyframes in one borrowed channel share a backing array.
        byte[] frames = join(field(2, scalar(1, 1)), text(1, "bone"), field(2, new byte[0]),
            field(2, join(scalar(1, 2), integer(2, 1), field(3, scalar(1, -2)), field(4, scalar(1, 3)))),
            integer(5, 9), field(2, text(1, "a")));
        var channel = MixelMessage.read(field(1, frames)).message(1);
        var before = channel.messages(2);
        check(before.size() == 4 && before.get(0).scalar(1) == 1 && !before.get(1).has(1)
            && before.get(2).scalar(1) == 2 && before.get(2).integer(2) == 1
            && before.get(2).expressionVector(3)[0].equals(-2f) && before.get(2).expressionVector(4)[0].equals(3f)
            && channel.text(1).equals("bone") && channel.integer(5) == 9, "bounded interleaved siblings");
        byte[] exposed = channel.bytes(2);
        exposed[exposed.length - 1] = 'b';
        var after = channel.messages(2);
        exposed[exposed.length - 1] = 'c';
        check(before.get(3).text(1).equals("a") && after.get(3).text(1).equals("b")
            && channel.message(2).text(1).equals("c") && after.get(0).scalar(1) == 1,
            "reused reader isolates siblings from exposed field edits");
        var separate = MixelMessage.read(frames).messages(2);
        check(separate.size() == 4 && separate.get(2).scalar(1) == 2 && separate.get(3).text(1).equals("a"),
            "siblings with independent arrays");
        for (byte[] truncated : List.of(new byte[] { 13, 1, 2, 3 }, new byte[] { 8, -128 }, new byte[] { 9, 0 })) {
            var broken = MixelMessage.read(field(1, join(field(2, integer(1, 1)), field(2, truncated),
                field(2, text(1, "neighbor"))))).message(1);
            rejectWire(() -> broken.messages(2), "Truncated protobuf field");
            check(broken.message(2).text(1).equals("neighbor"), "malformed sibling stays bounded");
        }
        var wrong = MixelMessage.read(field(1, join(field(2, new byte[0]), field(2, new byte[0]), integer(2, 7))))
            .message(1);
        rejectWire(() -> wrong.messages(2), "Expected protobuf message");
        check(wrong.integer(2) == 7, "mixed repeated fields retain final numeric type");
    }

    private static void protobufLimits() throws IOException {
        byte[] data = field(1, new byte[0]);
        for (int i = 0; i < 64; i++) data = field(1, data);
        var node = MixelMessage.read(data);
        for (int i = 0; i < 64; i++) node = node.message(1);
        var limit = node;
        rejectWire(() -> limit.messages(1), "Protobuf nesting limit");
        rejectWire(() -> limit.expressionVector(1), "Protobuf nesting limit");
        rejectWire(() -> limit.message(2), "Protobuf nesting limit");

        // One outer tag plus 1,001 parses of 999 fields consumes exactly one million tags.
        byte[] repeated = new byte[999 * 2];
        for (int i = 0; i < repeated.length; i += 2) repeated[i] = 8;
        var fields = MixelMessage.read(field(1, repeated));
        for (int i = 0; i < 1_001; i++) fields.message(1);
        rejectWire(() -> fields.message(1), "Invalid protobuf tag/count");
        var vectorBudget = MixelMessage.read(join(field(1, repeated), field(3, scalar(1, 3))));
        for (int i = 0; i < 1_000; i++) vectorBudget.message(1);
        for (int i = 0; i < 998; i++) vectorBudget.expressionVector(3);
        rejectWire(() -> vectorBudget.expressionVector(3), "Invalid protobuf tag/count");

        // The child's tag and length take four bytes. Together with the sibling they make 256
        // bytes, so 255 nested reads consume exactly 256 MiB including the initial outer payloads.
        byte[] child = field(1, new byte[(1 << 20) - 1]);
        var bytes = MixelMessage.read(join(field(1, child), field(2, new byte[252])));
        for (int i = 0; i < 255; i++) bytes.message(1);
        rejectWire(() -> bytes.message(1), "Protobuf allocation limit");
        check(MixelMessage.read(integer(1, 7)).integer(1) == 7, "fresh parse has separate budgets");
    }

    private interface WireRead {
        void run() throws IOException;
    }

    private static void rejectWire(WireRead read, String expected) throws IOException {
        try {
            read.run();
            throw new AssertionError("Invalid protobuf accepted, expected " + expected);
        } catch (IOException failure) {
            if (!failure.getMessage().contains(expected)) throw failure;
        }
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

    private void presentationImages() throws IOException {
        var model = MxcModelReader.read(fixture(f -> f.presentations = true));
        var avatar = model.metadata.authors.get(0).avatarImage;
        var gui = RawYsmModelAdapter.toLegacyModelData(model, "ztx_gui_fixture").getGuiImages();
        pixels(gui.get("gui_foreground"), "ZTX foreground");
        pixels(gui.get("gui_background"), "ZTX background");
        pixels(ModelImageConverter.presentationPng(avatar), "ZTX author avatar");
        check(avatar.format == -1 && Arrays.equals(avatar.data, PIXELS), "presentation keeps source RGBA");
        model.properties.backgroundImages.get(0).width++;
        var partial = RawYsmModelAdapter.toLegacyModelData(model, "ztx_gui_partial");
        check(!partial.getGuiImages().containsKey("gui_foreground"), "damaged foreground is skipped");
        pixels(partial.getGuiImages().get("gui_background"), "background survives a bad foreground");
        pixels(partial.getTexture().get("skin.png"), "skin survives a bad foreground");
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
        boolean presentations;
        int iconSource;
        byte[] vendor = ascii("ysmu-review");
        String format = "ZTX";
        String chunkEncoding = "ZTX";
        byte[] image = ztx;
        byte[] mainGeometry = geometry;
        byte[] extra = new byte[0];

        void hierarchy(String... namesAndParents) {
            extensions = false;
            var data = new MxcProto();
            for (int i = 0; i < namesAndParents.length; i += 2) {
                var bone = new MxcProto().text(1, namesAndParents[i]);
                if (!namesAndParents[i + 1].isEmpty()) bone.text(2, namesAndParents[i + 1]);
                data.message(1, bone);
            }
            mainGeometry = data.encode();
        }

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
            byte[] definition = join(field(1, join(text(1, "main"), field(2, mainGeometry))),
                field(1, join(text(1, "arm"), field(2, geometry))));
            if (extensions) definition = join(definition, field(4, join(text(1, "main"), field(2, field(1,
                join(scalar(1, 0), scalar(2, -9.8f), scalar(3, 0)))))));
            byte[] idField = highBlob ? new byte[] { 8, -1, -1, -1, -1, 15 } : integer(1, 2);
            byte[] descriptor = join(idField, text(2, format), integer(3, 2), integer(4, 1), integer(5, 1));
            byte[] settings = text(4, "skin");
            byte[] metadata = new byte[0];
            if (presentations) {
                settings = join(settings, field(7, descriptor), field(8, descriptor));
                metadata = field(4, field(4, join(text(1, "author"), field(5, descriptor))));
            }
            byte[] info = join(field(2, properties), field(3, settings), metadata, integer(6, 1), integer(7, iconSource));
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
            if (extra.length > 0) chunk(table, "unused", "", extra.length, 0, hash(extra));

            var header = ByteBuffer.allocate(75 + props.position() + table.position()).order(ByteOrder.LITTLE_ENDIAN);
            header.put(new byte[] { (byte) 239, (byte) 187, (byte) 191, 'Y', 'S', 'G', 'P', '2', 10, 10, 0 });
            header.putShort((short) 64).put((byte) 0).putShort((short) 1).putShort((short) patch);
            header.put(Arrays.copyOf(ascii(qualifier), 13)).put(Arrays.copyOf(ascii("mixel/character"), 32));
            header.putShort((short) 3).putShort((short) (extra.length > 0 ? 6 : 5))
                .putInt(props.position()).putInt(table.position());
            header.put(props.flip()).put(table.flip());
            return join(header.array(), hash(header.array()), new byte[2], manifest, image, stored, image, extra);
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
