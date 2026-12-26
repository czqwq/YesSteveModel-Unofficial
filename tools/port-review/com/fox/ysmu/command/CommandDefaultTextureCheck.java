package com.fox.ysmu.command;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.google.gson.JsonParser;

/** Covers the actual catalog, command and geometry consumers of ModelCommand.java:76-82. */
public final class CommandDefaultTextureCheck {

    private CommandDefaultTextureCheck() {}

    public static void main(String[] args) throws Exception {
        run();
        revocation();
        exportPatterns();
        var added = ModelSelectorArgument.stringArgument("molang watch add pre 'arm speed' q.speed + 1".split(" "), 4);
        var removed = ModelSelectorArgument.stringArgument("molang watch remove \"arm speed\"".split(" "), 3);
        check(added.next() == 6 && "arm speed".equals(added.value()), "watch expression starts after the label");
        check(removed.next() == 5 && added.value().equals(removed.value()), "remove reads the same quoted label");
        System.out.println("COMMAND_AUTH_EXPORT_RESULT fail=0");
    }

    // AuthCommand.java:84-107. Only change the in-memory catalog in this JavaExec, never an actual model directory.
    private static void revocation() {
        var old = ModelId.parse("Studio/Actor@1.2.3");
        var next = ModelId.parse("Studio/Actor@2.0.0");
        var open = ModelId.parse("Studio/Public@1.0.0");
        register(ServerModelManager.AUTH, "auth_previous", next);
        check(YsmCommand.revokedSelection(old, Set.of(next)) == null, "replacement cannot evict an absent original");
        check(YsmCommand.revokedSelection(old, Set.of(old)) == null, "missing catalog entry preserved");
        register(ServerModelManager.AUTH, "auth_current", old);
        check(new ResourceLocation("ysmu", "auth_current").equals(YsmCommand.revokedSelection(old, Set.of(old))),
            "revocation follows the moved stable id");
        check(YsmCommand.revokedSelection(old, Set.of(next)) == null, "old path with a new identity is independent");
        register(ServerModelManager.CUSTOM, "auth_open", open);
        check(YsmCommand.revokedSelection(open, Set.of(open)) == null, "public model remains selected");
        check(YsmCommand.revokedSelection(null, Set.of(old, next)) == null, "intrinsic default is untouched");
    }

    private static void register(Path root, String key, ModelId id) {
        var declarations = new ConfigDeclarations();
        declarations.stableModelId = id.toString();
        ServerModelManager.registerModel(key, new ServerModelInfo(Set.of("blue"), Type.FOLDER), null,
            root.resolve(key), root, declarations);
    }

    private static void exportPatterns() {
        check(ModelSelectorArgument.exportPattern(new String[] { "export-all" }) == null, "all models");
        check("local:Pack A/*".equals(ModelSelectorArgument.exportPattern("export-all 'local:Pack A/*'".split(" "))),
            "single quoted glob");
        check("local:Pack A/*".equals(ModelSelectorArgument.exportPattern("export-all \"local:Pack A/*\"".split(" "))),
            "double quoted glob");
        check("a'b".equals(ModelSelectorArgument.exportPattern(new String[] { "export-all", "'a\\'b'" })),
            "single quote escape");
        check("'name'".equals(ModelSelectorArgument.parse(new String[] { "'name'" }, 0).value()),
            "ordinary model selector only recognizes double quotes");
        for (String invalid : List.of("two words", "'no end", "'a' more", "\"a\"b", "'a\\qb'")) {
            try {
                ModelSelectorArgument.exportPattern(("export-all " + invalid).split(" "));
                throw new AssertionError("Unexpected glob acceptance " + invalid);
            } catch (IllegalArgumentException expected) {
                // ExportCommand.java:36-51 rejects trailing input and malformed quotes.
            }
        }
    }

    public static void run() throws Exception {
        var stale = new ServerModelInfo(Set.of("z.png", "a-a.png", "a.png"), Type.FOLDER, "unknown.png");
        check("a.png".equals(YsmCommand.resolveTextureArgument("-", stale)), "fallback sorts logical names");
        check("z.png".equals(YsmCommand.resolveTextureArgument("z.png", stale)), "explicit texture unchanged");
        check(!YsmCommand.isKnownTexture(YsmCommand.resolveTextureArgument("typo", stale), stale.getTextures()),
            "unknown explicit name still rejected");
        var empty = new ServerModelInfo(Set.of(), Type.FOLDER);
        check(!YsmCommand.isKnownTexture(YsmCommand.resolveTextureArgument("-", empty), empty.getTextures()),
            "no default for empty texture sets");
        check(YsmCommand.textureSuggestions(Set.of("z.png", "a.png")).equals(List.of("-", "a.png", "z.png")),
            "dash heads texture suggestions");

        var assets = Path.of("src/main/resources/assets/ysmu/builtin/misc/3_default_boy");
        try (var source = new YSMFolderDeserializer(assets)) {
            var raw = source.deserialize();
            raw.properties.defaultTexture = "red";
            checkTexture(RawYsmModelAdapter.toServerModelInfo(raw, "dash"), "red.png");
            var legacy = RawYsmModelAdapter.toLegacyModelData(raw, "dash");
            checkTexture(legacy.getInfo(), "red.png");
            checkTexture(legacy.withModelId("alias").getInfo(), "red.png");
            check("red.png".equals(geometryDefault(legacy)), "JSON geometry uses the indexed player key");

            // Converted folder textures still have a source extension. The binary wire stores only the stem.
            raw.mainEntity.textures.get("red").sourceFileName = "red.webp";
            var converted = RawYsmModelAdapter.toLegacyModelData(raw, "dash");
            checkTexture(converted.getInfo(), "red.webp");
            check("red.webp".equals(geometryDefault(converted)), "source extension retained by legacy JSON");
            checkTexture(RawYsmModelAdapter.toServerModelInfo(raw, "dash"), "red.png");
            try (var payload = YSMBinarySerializer.serialize(raw, 32, true);
                var reader = new YSMBinaryDeserializer(payload.toArray(), 32)) {
                var synced = RawYsmModelAdapter.toLegacyModelData(reader.deserializeKeepOpen(), "dash", true);
                checkTexture(synced.getInfo(), "red.png");
                var geometry = synced.getPreParsedGeometry().get("main").getMinecraftGeometry()[0];
                check("red.png".equals(geometry.getProperties().getDefaultTexture()),
                    "binary geometry uses the received player key");
            }
            raw.properties.defaultTexture = "missing";
            checkTexture(RawYsmModelAdapter.toServerModelInfo(raw, "dash"), "blue.png");
        }
        System.out.println("COMMAND_DEFAULT_TEXTURE_RESULT pass=true");
    }

    private static String geometryDefault(ModelData data) {
        return new JsonParser().parse(new String(data.getModel().get("main"), StandardCharsets.UTF_8))
            .getAsJsonObject().getAsJsonArray("minecraft:geometry").get(0).getAsJsonObject()
            .getAsJsonObject("description").get("ysm_default_texture").getAsString();
    }

    private static void checkTexture(ServerModelInfo info, String expected) {
        String selection = YsmCommand.resolveTextureArgument("-", info);
        check(expected.equals(selection) && YsmCommand.isKnownTexture(selection, info.getTextures()),
            "expected " + expected + ", got " + selection + " from " + info.getTextures());
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
