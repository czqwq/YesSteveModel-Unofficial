package com.fox.ysmu.model.resource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import rip.ysm.security.YsmCrypt;

/** Independent wire fixtures follow native legacy_historical_decoder_test.cc:43-373, not the port serializer. */
public final class HistoricalBinaryCheck {
    private static final String HASH = "0123456789abcdef0123456789abcdef";
    private static int passed;

    public static void main(String[] args) throws Exception {
        for (int version = 1; version <= 32; version++) {
            for (boolean exported : List.of(false, true)) {
                byte[] bytes = fixture(version, exported, false, false);
                RawYsmModel model = decode(bytes);
                check(model.formatVersion == version, "version " + version);
                check(("hash:" + HASH + "00000000000000000000000000000000").equals(model.properties.stableModelId),
                    "padded historical model identity " + version);
                check(model.properties.heightScale == (version == 1 ? 0.8f : 1.2f)
                    && model.properties.widthScale == (version == 1 ? 0.9f : 0.6f), "scales " + version);
                check(model.mainEntity.mainModel.scriptVariables.get("v.test").equals("3"), "geometry script " + version);
                check(model.mainEntity.mainModel.initialize.equals(List.of("v.init=1;")), "initialize " + version);
                check(model.mainEntity.mainModel.preAnimation.equals(List.of("v.pre=2;")), "pre animation " + version);
                check(model.mainEntity.textures.containsKey("skin"), "skin " + version);
                check(!model.mainEntity.textures.containsKey("/ARROW\\"), "arrow not skin " + version);
                if (version < 19) check(model.projectiles.get("minecraft:arrow").textures.size() == 1, "texture-only arrow " + version);
                if (version >= 19) {
                    RawYsmModel.RawSubEntity sub = model.projectiles.values().iterator().next();
                    check(Arrays.equals(sub.matchIds, version >= 27 ? new String[] { "arrow", "snowball" } : new String[] { "arrow" }), "matches " + version);
                    check(model.vehicles.size() == (version >= 21 ? 1 : 0), "vehicle boundary " + version);
                    check(model.footer.orderInfo.equals("order"), "order info " + version);
                }
                check(model.footer.unkInt1 == (exported && version >= 6 ? 1 : 0), "export optional " + version);
                if (exported && version >= 6) check(model.footer.time == 123456789 && model.footer.extra.equals("exported"), "export values " + version);
                RawYsmModel.RawAnimation animation = model.mainEntity.animationFiles.get("main").animations.get("test");
                if (version >= 10) check(animation.startDelay.equals(2f) && animation.loopDelay.equals("v.delay")
                    && Boolean.TRUE.equals(animation.overridePrevious), "animation optionals " + version);
                if (version >= 10) {
                    RawYsmModel.RawControllerState state = model.mainEntity.animationControllerFiles.get(0).controllers.get("ctrl").states.get(0);
                    check(state.transitionEntries.size() == 2 && state.animationEntries.size() == 2, "ordered repeated controller entries " + version);
                    check(state.blendTransitionValue == 0.25f && state.soundEffects.size() == (version >= 28 ? 1 : 0), "controller boundary " + version);
                }
                if (version >= 12) check(model.properties.extraAnimationButtons.get(0).sound.equals("click"), "button sound " + version);
                if (version >= 4) check(model.metadata.authors.get(0).avatarImage != null, "avatar name " + version);
                if (version >= 16) check(model.functionFiles.containsKey("fn"), "functions " + version);
                if (version >= 18) check(model.languageFiles.containsKey("en_us"), "languages " + version);
                if (version == 5) check(model.mainEntity.mainModel.bones.get(0).cubes.get(0).faces.size() == 1
                    && model.mainEntity.mainModel.v5GlobalCubeCount == 7, "v5 quad layout");
                rejects(Arrays.copyOf(bytes, bytes.length - 1), "truncated " + version);
                byte[] trailing = Arrays.copyOf(bytes, bytes.length + 1);
                rejects(trailing, "trailing bytes " + version);
                try (YSMBinaryDeserializer parser = new YSMBinaryDeserializer(bytes)) {
                    RawYsmModel copy = parser.deserializeKeepOpen(); parser.parseYSMFooter(copy);
                    check(!parser.getReader().getRawBuf().isReadable(), "keep-open completion " + version);
                }
            }
        }
        rejects(new byte[] {0,0,0,0}, "version zero");
        rejects(new byte[] {33,0,0,0}, "future version");
        rejects(new byte[] {-1,-1,-1,-1}, "unsigned future version");
        rejects(new byte[] {1,0,0,0, (byte) 0x80, 0}, "noncanonical uint32");
        rejects(new byte[] {1,0,0,0, (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff, 0x10}, "overflow uint32");
        byte[] badOptional = fixture(1, false, false, false);
        badOptional[7] = 2;
        rejects(badOptional, "invalid optional tag");
        byte[] nonePose = fixture(32, false, false, false);
        int poseType = indexOf(nonePose, new byte[] {4, 'b', 'o', 'n', 'e', 1, 0, 0, 0, 0, 1, 1}) + 11;
        check(nonePose[poseType] == 1, "active Molang fixture marker");
        nonePose[poseType] = 0;
        rejects(nonePose, "inactive pose expression");
        rejects(fixture(32, true, true, false), "unmatched avatar");
        rejects(fixture(32, true, false, true), "duplicate model key");
        byte[] utf = fixture(32, true, false, false);
        int marker = indexOf(utf, "order".getBytes(StandardCharsets.UTF_8)); utf[marker] = (byte) 0xff;
        rejects(utf, "invalid UTF-8");
        byte[] upper = fixture(32, true, false, false);
        int hashOffset = indexOf(upper, HASH.getBytes(StandardCharsets.US_ASCII));
        byte[] mixedCase = "0123456789ABCDEF0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(mixedCase, 0, upper, hashOffset, mixedCase.length);
        RawYsmModel uppercase = decode(upper);
        check(("hash:" + HASH + "00000000000000000000000000000000").equals(uppercase.properties.stableModelId),
            "mixed-case historical hash keeps textual byte order");
        check(uppercase.properties.sha256.equals(new String(mixedCase, StandardCharsets.US_ASCII)),
            "cache source preserves original case");
        upper[hashOffset] = 'g';
        rejects(upper, "non-hexadecimal historical hash");
        transport();
        check(HistoricalYsmDecoder.animationKey(8).equals("swem"), "historical SWEM domain");
        int realCount = 0;
        Path root = Path.of("run/client/config/ysmu/custom");
        if (Files.isDirectory(root)) try (Stream<Path> files = Files.walk(root)) {
            for (Path path : files.filter(p -> p.toString().endsWith(".ysm")).toList()) {
                byte[] encrypted = Files.readAllBytes(path);
                try {
                    RawYsmModel model = decode(YsmCrypt.decryptYsmFile(encrypted));
                    System.out.println("REAL " + path.getFileName() + " format=" + model.formatVersion);
                    realCount++;
                } catch (Exception failure) { throw new AssertionError("Real corpus failure: " + path, failure); }
            }
        }
        System.out.println("HISTORICAL_BINARY_RESULT pass=" + passed + " real=" + realCount + " fail=0");
    }

    private static RawYsmModel decode(byte[] bytes) throws Exception {
        try (YSMBinaryDeserializer parser = new YSMBinaryDeserializer(bytes)) { return parser.deserialize(); }
    }
    private static void rejects(byte[] bytes, String label) throws Exception {
        try { decode(bytes); } catch (RuntimeException expected) { passed++; return; }
        throw new AssertionError("Accepted " + label);
    }
    private static void check(boolean valid, String label) { if (!valid) throw new AssertionError(label); passed++; }
    private static int indexOf(byte[] data, byte[] part) {
        outer: for (int i = 0; i <= data.length - part.length; i++) {
            for (int j = 0; j < part.length; j++) if (data[i+j] != part[j]) continue outer;
            return i;
        }
        throw new AssertionError("Missing marker");
    }

    private static byte[] fixture(int v, boolean exported, boolean unmatched, boolean duplicate) {
        Wire w = new Wire(); w.fixed(v);
        if (v < 19) {
            w.n(0); w.n(2); w.n(1); w.n(1); geo(w,v); w.n(2); w.n(0);
            w.n(1); w.n(1); w.n(1); animation(w,v);
            if (v >= 10) { w.n(1); w.n(1); controller(w,v); w.n(1); w.s("ctrlFile"); w.s(""); }
            w.n(2); w.s(v == 1 ? "skin.png" : "skin"); legacyTexture(w,v);
            w.s(v == 1 ? "arrow.png" : "/ARROW\\"); legacyTexture(w,v);
            if (v >= 11) { w.n(0); w.n(0); }
            if (v >= 16) { w.n(1); w.s("fn"); w.s("return 1;"); w.n(0); }
            if (v >= 18) { w.n(1); w.s("en_us"); w.n(0); w.n(0); }
            if (v >= 4) { w.n(1); w.s("author"); image(w,v,true); }
            w.n(1); w.n(2); w.s("orphan hash"); w.n(1); w.n(5); w.s("orphan hash"); w.n(0);
            w.s(HASH);
            if (v >= 2) { w.n(1); metadata(w); properties(w,v); }
        } else {
            w.n(0); w.n(1); w.s("fn"); w.s(""); w.s("return 1;"); w.n(1); w.s("en_us"); w.s(""); w.n(0);
            if (v >= 27) { w.n(1); replace(w,v,"boat"); w.n(1); replace(w,v,"arrow"); }
            else { w.n(1); w.s("arrow"); replace(w,v,"arrow"); if (v >= 21) { w.n(1); w.s("boat"); replace(w,v,"boat"); } }
            w.n(1); w.n(1); w.n(1); w.s(""); animation(w,v);
            w.n(1); w.s("ctrlFile"); w.s(""); controller(w,v);
            w.n(1); w.s("skin"); w.s(""); image(w,v,false); w.n(0);
            w.n(duplicate ? 2 : 1); w.n(1); w.s(""); geo(w,v); if (duplicate) { w.n(1); w.s(""); geo(w,v); }
            w.s(HASH); metadata(w); properties(w,v);
            w.n(1); w.s(unmatched ? "stranger" : "author"); image(w,v,false);
            if (v >= 20) w.n(0);
            if (v >= 27) w.n(19);
        }
        if (v >= 6) { w.n(exported ? 1 : 0); if (exported) { w.s("random"); w.n(123456789); w.s("exported"); } }
        if (v >= 19) w.s("order");
        return w.out.toByteArray();
    }
    private static void geo(Wire w, int v) {
        w.n(1); w.s(""); w.n(1); if (v != 5) w.n(1);
        for (int i = 0; i < 23; i++) w.f(0);
        if (v != 5) { w.n(0); w.n(0); w.n(0); }
        w.s("bone"); for (int i = 0; i < 5; i++) w.n(0); for (int i = 0; i < 6; i++) w.f(0);
        w.s("geometry"); w.f(64); w.f(64); w.f(2); w.f(2); w.n(0); w.f(0.8f); w.f(0.9f);
        w.n(1); w.s("fallback"); w.s(""); w.n(1); w.s("Extra"); w.n(1); w.s("author"); w.s("CC0"); w.n(0);
        w.n(1); w.s("v.test"); w.s("3"); w.n(1); w.s("v.init=1;"); w.n(1); w.s("v.pre=2;");
        if (v == 5) w.n(7);
    }
    private static void metadata(Wire w) {
        w.n(1); w.s("model"); w.s(""); w.s("CC0"); w.s(""); w.n(1); w.s("author"); w.s("role"); w.n(0); w.s(""); w.n(0);
    }
    private static void properties(Wire w, int v) {
        w.f(1.2f); w.f(0.6f); w.n(0);
        if (v >= 12) { w.n(1); w.s("extra"); w.s("button"); w.s("click"); w.n(0); w.n(0); }
        w.s("skin"); w.s(""); w.n(0);
        if (v >= 8) w.n(1); if (v >= 13) w.n(1); if (v >= 14) w.n(1); if (v >= 17) w.n(1); if (v >= 32) w.n(1);
        if (v >= 20) { w.s(""); w.s(""); }
    }
    private static void legacyTexture(Wire w,int v) { if (v < 3) w.n(1); image(w,v,true); if (v >= 3) w.n(0); }
    private static void image(Wire w,int v,boolean legacy) {
        w.n(4); w.out.writeBytes(new byte[] {0,0,0,(byte)255}); w.n(1); w.n(1);
        if (!legacy && v >= 23) { w.n(1); w.n(1); }
    }
    private static void replace(Wire w,int v,String name) {
        w.n(0); if (v >= 22) w.n(0); w.s(""); image(w,v,false); w.n(0); w.s(""); geo(w,v);
        if (v >= 27) { w.n(name.equals("arrow") ? 2 : 1); w.s(name); if (name.equals("arrow")) w.s("snowball"); }
    }
    private static void animation(Wire w,int v) {
        w.n(1); w.s("test"); w.f(20); w.n(1);
        if (v >= 10) { w.n(1); w.n(1); w.f(2); w.n(1); w.n(2); w.s("v.delay"); w.n(1); w.n(1); w.f(0.5f); w.n(1); w.n(1); }
        w.n(1); w.s("bone"); w.n(1); w.f(0); w.n(1); w.n(1); w.f(0); w.n(1); w.f(0); w.n(2); w.s("v.test"); w.n(0); w.n(0); w.n(0);
        w.n(1); w.n(1); w.s("v.test=1;"); w.f(20);
        if (v >= 11) { w.n(1); w.s("sfx"); w.f(10); }
    }
    private static void controller(Wire w,int v) {
        w.n(1); w.s("ctrl"); w.s("idle"); w.n(1); w.s("idle");
        w.n(2); w.s("test"); w.s("1"); w.s("test"); w.s("0");
        w.n(2); w.s("idle"); w.s("0"); w.s("idle"); w.s("1"); w.n(0); w.n(0);
        if (v >= 15) w.n(1); w.f(0.25f); w.n(0);
        if (v >= 28) { w.n(1); w.s("sfx"); }
    }
    private static void transport() throws Exception {
        RawYsmModel source = decode(fixture(32,true,false,false));
        RawYsmModel.RawAnimationFile swem = new RawYsmModel.RawAnimationFile();
        swem.animType = 8; source.mainEntity.animationFiles.put("swem", swem);
        try (var payload = YSMBinarySerializer.serialize(source,32,true); var parser = new YSMBinaryDeserializer(payload.toArray(),32)) {
            RawYsmModel result = parser.deserializeKeepOpen(); parser.parseYSMFooter(result);
            check(result.properties.heightScale == 1.2f && result.properties.widthScale == 0.6f, "sync scales");
            check(result.properties.stableModelId.equals(source.properties.stableModelId), "sync historical identity");
            check(Arrays.equals(result.projectiles.values().iterator().next().matchIds, new String[] {"arrow","snowball"}), "sync all matches");
            check(result.mainEntity.animationControllerFiles.get(0).controllers.get("ctrl").states.get(0).transitionEntries.size() == 2, "sync repeated transitions");
            check(result.properties.extraAnimationButtons.get(0).sound.equals("click"), "sync button sound");
            check(result.mainEntity.animationFiles.containsKey("swem"), "sync SWEM domain");
            check(!parser.getReader().getRawBuf().isReadable(), "sync footer");
        }
    }
    private static final class Wire {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        void n(int value) { do { int b = value & 127; value >>>= 7; out.write(value == 0 ? b : b | 128); } while (value != 0); }
        void fixed(int value) { for (int i = 0; i < 4; i++) out.write(value >>> (8*i)); }
        void f(float value) { fixed(Float.floatToRawIntBits(value)); }
        void s(String value) { byte[] data = value.getBytes(StandardCharsets.UTF_8); n(data.length); out.writeBytes(data); }
    }
}
