package com.fox.ysmu.model.resource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import software.bernie.geckolib3.geo.raw.pojo.Converter;
import rip.ysm.security.YsmCrypt;

/** Regression checks use real production parsers and adapters, then generate the three client fixtures. */
public final class HandLoopCheck {
    private static int passed;
    public static void main(String[] args) throws Exception {
        for (int i = 0; i <= ModelOriginVersion.CURRENT; i++)
            check(ModelOriginVersion.fromModVersion(ModelOriginVersion.toModVersion(i)) == i, "historical release " + i);
        check(ModelOriginVersion.fromModVersion("") == 33, "blank defaults current");
        check(ModelOriginVersion.fromModVersion("2.4.2-snapshot-31") == 18, "between historical releases");
        check(ModelOriginVersion.fromModVersion("2.4.2-snapshot-32+build.7") == 19, "build metadata stripped");
        check(ModelOriginVersion.fromModVersion("9.0.0") == 33, "future release");
        check(ModelOriginVersion.fromModVersion("0.0.0-alpha") == 0, "older than legacy clamps");
        check(!ModelOriginVersion.usesFileHandLoop(18, false), "old owned override");
        check(ModelOriginVersion.usesFileHandLoop(19, false), "threshold uses file");
        check(ModelOriginVersion.usesFileHandLoop(0, true), "default fallback uses file");
        for (String name : List.of("review_hand_old", "review_hand_new", "review_hand_fallback")) {
            Path folder = Path.of("tmp/hand-loop-fixtures", name);
            RawYsmModel raw;
            try (var reader = new YSMFolderDeserializer(folder)) { raw = reader.deserialize(); }
            int expected = name.endsWith("new") ? 19 : 18;
            check(ModelOriginVersion.fromModVersion(raw.properties.originVer) == expected, name + " folder origin");
            try (var payload = YSMBinarySerializer.serialize(raw, 32, true);
                 var reader = new YSMBinaryDeserializer(payload.toArray(), 32)) {
                RawYsmModel copy = reader.deserializeKeepOpen();
                check(ModelOriginVersion.fromModVersion(copy.properties.originVer) == expected, name + " sync origin");
                reader.parseYSMFooter(copy);
                check(copy.footer.version == expected && copy.footer.time == 0 && copy.footer.unkInt1 == 0, name + " footer stays aligned");
                var json = RawYsmModelAdapter.toLegacyModelData(copy, name);
                if (name.endsWith("fallback")) {
                    check(new String(json.getAnimation().get("main"), StandardCharsets.UTF_8).equals("{\"animations\":{}}"),
                        "missing own set remains empty for domain fallback instead of copied defaults");
                }
                var geometry = Converter.fromJsonString(new String(json.getModel().get("main"), StandardCharsets.UTF_8));
                check(geometry.getMinecraftGeometry()[0].getProperties().getOriginVersion() == expected, name + " JSON bridge");
                var structured = RawYsmModelAdapter.toLegacyModelData(copy, name, true);
                check(structured.getPreParsedGeometry().get("main").getMinecraftGeometry()[0].getProperties().getOriginVersion() == expected,
                    name + " structured bridge");
            }
            // No animation records: the body is also a real upstream layout, without baked-only per-clip strings.
            raw.mainEntity.animationFiles.clear();
            try (var payload = YSMBinarySerializer.serialize(raw, 32, true)) {
                byte[] body = payload.toArray(), real = new byte[body.length + 4];
                real[0] = 32; System.arraycopy(body, 0, real, 4, body.length);
                try (var reader = new YSMBinaryDeserializer(real)) {
                    check(ModelOriginVersion.fromModVersion(reader.deserialize().properties.originVer) == expected,
                        name + " real legacy origin field");
                }
            }
        }
        RawYsmModel defaults;
        try (var reader = new YSMFolderDeserializer(Path.of("src/main/resources/assets/ysmu/builtin/misc/3_default_boy"))) {
            defaults = reader.deserialize();
        }
        check(ModelOriginVersion.fromModVersion(defaults.properties.originVer) == 33, "unversioned folder defaults current");
        var mxc = MxcModelReader.read(Files.readAllBytes(Path.of("tmp/port-review-fixtures/review_mxc_arrow.mxc")));
        check(ModelOriginVersion.fromModVersion(mxc.properties.originVer) == 18, "MXC properties field 3 origin");
        Path genuine = Path.of("run/client/config/ysmu/custom/LaPluma2.5.3.ysm");
        if (!Files.isRegularFile(genuine)) throw new AssertionError("Missing real legacy acceptance model " + genuine);
        try (var reader = new YSMBinaryDeserializer(YsmCrypt.decryptYsmFile(Files.readAllBytes(genuine)))) {
            RawYsmModel real = reader.deserializeKeepOpen();
            reader.parseYSMFooter(real);
            check(real.footer.unkInt1 == 1 && !real.footer.rand.isEmpty() && real.footer.time > 0, "real LaPluma export footer alignment");
            check(ModelOriginVersion.fromModVersion(real.properties.originVer) == real.footer.version, "real LaPluma origin alias");
            System.out.println("REAL_LEGACY origin=" + real.properties.originVer + " index=" + real.footer.version + " timestamp=" + real.footer.time);
        }
        System.out.println("HAND_LOOP_RESULT pass=" + passed + " fail=0");
    }
    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++; System.out.println("PASS " + label);
    }
}
