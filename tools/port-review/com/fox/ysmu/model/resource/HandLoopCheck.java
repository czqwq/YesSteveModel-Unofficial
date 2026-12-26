package com.fox.ysmu.model.resource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import software.bernie.geckolib3.geo.raw.pojo.Converter;
import rip.ysm.security.YsmCrypt;

/** Regression checks use real production parsers and adapters, then generate the three client fixtures. */
public final class HandLoopCheck {
    private static int passed;
    public static void main(String[] args) throws Exception {
        checkSourceRelease();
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
            // Real historical layouts are independently covered by HistoricalBinaryCheck.
        }
        RawYsmModel defaults;
        try (var reader = new YSMFolderDeserializer(Path.of("src/main/resources/assets/ysmu/builtin/misc/3_default_boy"))) {
            defaults = reader.deserialize();
        }
        check("2.6.5".equals(defaults.properties.originVer), "builtin folder retains declared origin_ver");
        try (var reader = new YSMFolderDeserializer(Path.of("tmp/hand-loop-fixtures/review_hand_unversioned"))) {
            RawYsmModel unversioned = reader.deserialize();
            check(ModelOriginVersion.fromModVersion(unversioned.properties.originVer) == ModelOriginVersion.CURRENT,
                "unversioned folder defaults current");
        }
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
    private static void checkSourceRelease() {
        // ModelOriginVersion.java:32-33,40-55. Evaluate the original grammar independently of the numeric fast path.
        var grammar = Pattern.compile("[0-9]+(?:\\.[0-9]+)*(?:-[A-Za-z0-9._-]+)?(?:\\+[A-Za-z0-9._-]+)?");
        check(!ModelOriginVersion.hasMajorVersionBelow3(null), "null release");
        int cases = 0;
        for (String major : List.of("", "0", "00", "1", "2", "02", "0002", "3", "03", "4", "10",
            "0000000000000000000000000000000", "100000000000000000000000", "-1", "２", " 1", "1 ")) {
            for (String suffix : List.of("", ".0", ".6.5", ".003", ".", "..0", ".1.", ".1..2", ".0.1.2.3",
                "-rc.1", "+0", "+", "-", "-test+build.9", "++2", ".0-snapshot-20+build.4", ".0\n", ".0-β")) {
                String release = major + suffix;
                boolean expected = grammar.matcher(release).matches() && major.matches("0*(?:[012])?");
                if (ModelOriginVersion.hasMajorVersionBelow3(release) != expected
                    || ModelOriginVersion.usesDivZeroFallback(release) != expected)
                    throw new AssertionError("source release " + release);
                cases++;
            }
        }
        System.out.println("SOURCE_RELEASE_RESULT cases=" + cases);
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++; System.out.println("PASS " + label);
    }
}
