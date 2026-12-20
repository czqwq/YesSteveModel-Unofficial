package com.fox.ysmu.model.resource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.format.FolderFormat;
import com.fox.ysmu.model.format.YsmFormat;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.util.Md5Utils;

/** ModelParserTest.java:297-425,586-616 and RawModelSourceTest.java:29-43, using the 1.7 folder and sync paths. */
public final class SourceIdentityCheck {

    private static final Path BUILTIN = Path.of("src/main/resources/assets/ysmu/builtin/default");
    private static final String MANIFEST = """
        {
          "metadata":{"authors":[{"name":"test","avatar":"avatar.png"}]},
          "properties":{"gui_foreground":"fg.png","gui_background":"bg.png",
                        "icon":"icon.png","thumbnail":"thumb.png"},
          "files":{
            "player":{"model":{"main":"main.json","arm":"arm.json"},
                      "animation":{"main":"walk.json","unsupported":"unused.json"},
                      "animation_controllers":["control.json"],
                      "texture":[{"uv":"base.png","normal":"normal.png","specular":"spec.png"},
                                 {"uv":"other.png","normal":null,"specular":null}]},
            "projectiles":[{"match":["arrow"],"model":"shot.json","texture":"shot.png",
                            "controller":"shot_control.json","animation":"walk.json"},
                           {"match":[],"model":"unused.json","texture":"unused.png"}],
            "arrow":{"match":["arrow_legacy"],"model":"extra.json","texture":"shot.png"},
            "vehicles":{"boat":{"match":["boat2"],"model":"vehicle.json","texture":"vehicle.png"}},
            "sound_path":"audio","function_path":"scripts/","language_path":"locale"
          }
        }
        """;

    private SourceIdentityCheck() {}

    public static void main(String[] args) throws Exception {
        run();
    }

    public static void run() throws Exception {
        canonicalInput();
        Path root = Files.createTempDirectory("ysmu-identity-");
        try {
            byte[] skin = Files.readAllBytes(BUILTIN.resolve("textures/default.png"));
            byte[] geometry = Files.readAllBytes(BUILTIN.resolve("models/arm.json"));
            modern(Files.createDirectory(root.resolve("modern")), geometry, skin);
            legacy(Files.createDirectory(root.resolve("flat")), geometry, skin);
        } finally {
            try (var files = Files.walk(root)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("SOURCE_IDENTITY_RESULT canonical=pass modern=pass legacy=pass sync=pass");
    }

    private static void canonicalInput() {
        var canonicalizer = new ModelHashCanonicalizer();
        byte[] mutable = { 3 };
        canonicalizer.add("model", "\u00e9.json", mutable);
        mutable[0] = 4;
        canonicalizer.add("animation", "a.json", new byte[] { 1 });
        canonicalizer.add("model", "z.json", new byte[] { 2 });
        canonicalizer.add("model", "z.json", new byte[] { 2 });
        // Input order is explicit and independent of RecordKey.compareTo, as in ModelParserTest.
        check(canonicalizer.modelId().equals(digest(List.of(
            new Record("animation", "a.json", new byte[] { 1 }),
            new Record("model", "z.json", new byte[] { 2 }),
            new Record("model", "\u00e9.json", new byte[] { 3 })))), "original bytes and unsigned UTF-8 order");
        rejects(canonicalizer, "model", "z.json");
        rejects(canonicalizer, "m\u00f8del", "valid.json");
        rejects(canonicalizer, "", "valid.json");
        for (String invalid : List.of("../invalid", "./invalid", "a//b", "a/", "/invalid", "C:/file",
            "a\\b", "", "a\0b", "\ud800", "\udc00"))
            rejects(canonicalizer, "model", invalid);
    }

    private static void rejects(ModelHashCanonicalizer canonicalizer, String role, String path) {
        try {
            canonicalizer.add(role, path, new byte[] { 9 });
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("invalid or conflicting record accepted " + role + "/" + path);
    }

    private static void modern(Path root, byte[] model, byte[] skin) throws Exception {
        var source = new Fixture(root);
        source.add("manifest", "ysm.json", bytes(MANIFEST));
        source.add("model", "main.json", model);
        source.add("model", "arm.json", model);
        source.add("model", "shot.json", model);
        source.add("model", "extra.json", model);
        source.add("model", "vehicle.json", model);
        source.add("texture", "base.png", skin);
        source.add("texture", "other.png", skin);
        source.add("texture", "shot.png", skin);
        source.add("texture", "vehicle.png", skin);
        source.add("texture/normal", "normal.png", skin);
        source.add("texture/specular", "spec.png", skin);
        source.add("avatar", "avatar.png", skin);
        source.add("gui-foreground", "fg.png", skin);
        source.add("gui-background", "bg.png", skin);
        source.add("icon", "icon.png", skin);
        source.add("thumbnail", "thumb.png", skin);
        source.add("animation", "walk.json", bytes("{\"animations\":{}}"));
        source.add("controller", "control.json", bytes("{\"animation_controllers\":{}}"));
        source.add("controller", "shot_control.json", bytes("{\"animation_controllers\":{}}"));
        source.add("language", "locale/nested/en_us.JSON", bytes("{}"));
        source.add("molang-func", "scripts/nested/tick.MOLANG", bytes("return 1;"));
        source.add("sound", "audio/unknown.bin", new byte[] { 1, 2, 3 });
        Files.writeString(root.resolve("unused.json"), "invalid json");
        Files.write(root.resolve("unused.png"), new byte[] { 0 });
        Files.writeString(root.resolve("scripts/ignored.json"), "{}");
        var raw = read(root);
        check(source.expected().equals(raw.properties.stableModelId), "complete manifest role set");
        check(raw.properties.sha256.matches("[0-9a-f]{32}"), "original 1.7 sync digest");
        check(raw.properties.defaultTexture.equals("base"), "first declared texture");
        check(raw.mainEntity.animationFiles.size() == 1, "unsupported domains skipped");
        check(raw.projectiles.size() == 2, "empty match skipped and matched files.arrow read");
        check(Arrays.equals(raw.vehicles.get("boat").matchIds, new String[] { "boat2", "boat" }),
            "object key added to match list");
        check(raw.functionFiles.containsKey("nested/tick") && raw.languageFiles.containsKey("nested/en_us"),
            "resource roots and mixed-case suffixes");
        try (var payload = YSMBinarySerializer.serialize(raw, 32, true);
            var binary = new YSMBinaryDeserializer(payload.toArray(), 32)) {
            var synced = binary.deserializeKeepOpen();
            check(synced.properties.stableModelId.equals(raw.properties.stableModelId), "sync keeps canonical identity");
        }
        Files.writeString(root.resolve("unused.json"), "different unused bytes");
        check(read(root).properties.stableModelId.equals(raw.properties.stableModelId), "unused bytes excluded");
        Files.delete(root.resolve("icon.png"));
        check(!read(root).properties.stableModelId.equals(raw.properties.stableModelId), "consumed optional preview");
        String declared = MANIFEST.replaceFirst("\\{", "{\"owner\":\"Mod\", \"name\":\"Test\",\"version\":\"1.0.0\",")
            .replace("\"properties\":{", "\"properties\":{\"default_texture\":\"other\",");
        Files.writeString(root.resolve("ysm.json"), declared);
        var named = read(root);
        check("Mod/Test@1.0.0".equals(named.properties.stableModelId), "exact authored identity");
        check("other".equals(named.properties.defaultTexture), "explicit texture wins");
    }

    private static void legacy(Path root, byte[] model, byte[] skin) throws Exception {
        var source = new Fixture(root);
        source.add("model", "main.json", model);
        source.add("model", "arm.json", model);
        source.add("info", "info.json", bytes("{\"name\":\"ported\"}"));
        source.add("texture", "skin.png", skin);
        source.add("texture", "rare.PNG", skin);
        source.add("model", "arrow.json", model);
        source.add("texture", "arrow.png", skin);
        source.add("animation", "arrow.animation.json", bytes("{\"animations\":{}}"));
        for (String domain : List.of("main", "arm", "fp_arm", "extra", "tlm", "irons_spell_books"))
            source.add("animation", domain + ".animation.json", bytes("{\"animations\":{}}"));
        source.add("language", "lang/en_us.json", bytes("{}"));
        source.add("molang-func", "functions/f.molang", bytes("return 2;"));
        source.add("sound", "sounds/unknown.bin", new byte[] { 1, 2 });
        Files.writeString(root.resolve("ignored.animation.json"), "{}");
        var raw = read(root);
        check(source.expected().equals(raw.properties.stableModelId), "flat manifest role set");
        var flat = FolderFormat.getModelData(root.getParent(), root.getFileName().toString());
        check(source.expected().equals(flat.getWheelDeclarations().values().stableModelId), "flat cache identity");
        var reader = YsmFormat.class.getDeclaredMethod("getModelData", Path.class, Map.class, String.class);
        reader.setAccessible(true);
        var files = new LinkedHashMap<String, byte[]>();
        for (var record : source.records) files.put(record.path, record.data);
        ModelData bundle = (ModelData) reader.invoke(null, root.getParent(), files, "legacy_bundle");
        check(source.expected().equals(bundle.getWheelDeclarations().values().stableModelId), "legacy bundle identity");
        check(!flat.getAnimation().containsKey("fp_arm") && !bundle.getAnimation().containsKey("fp_arm")
            && raw.mainEntity.animationFiles.containsKey("fp_arm"),
            "an empty optional set contributes to source identity but not the compiled payload");
    }

    private static RawYsmModel read(Path root) throws IOException {
        try (var reader = new YSMFolderDeserializer(root)) {
            return reader.deserialize();
        }
    }

    private record Record(String role, String path, byte[] data) {}

    private static final class Fixture {
        private final Path root;
        private final List<Record> records = new ArrayList<>();

        Fixture(Path root) {
            this.root = root;
        }

        void add(String role, String path, byte[] data) throws IOException {
            Files.createDirectories(root.resolve(path).getParent());
            Files.write(root.resolve(path), data);
            records.add(new Record(role, path, data));
        }

        String expected() {
            records.sort(Comparator.comparing(Record::role).thenComparing(Record::path));
            return digest(records);
        }
    }

    /** Independent one-shot encoding of the expected fixture. */
    private static String digest(List<Record> records) {
        var output = new ByteArrayOutputStream();
        output.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(records.size()).array());
        for (var record : records) {
            for (String label : List.of(record.role, record.path)) {
                byte[] key = bytes(label);
                output.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(key.length).array());
                output.writeBytes(key);
            }
            output.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(record.data.length).array());
            output.writeBytes(record.data);
        }
        return "hash:" + Md5Utils.toHexString(Blake3.initHash().update(output.toByteArray()).doFinalize(32));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void check(boolean value, String what) {
        if (!value) throw new AssertionError(what);
    }
}
