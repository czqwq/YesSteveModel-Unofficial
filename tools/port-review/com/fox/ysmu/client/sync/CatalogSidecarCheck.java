package com.fox.ysmu.client.sync;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import rip.ysm.security.YsmCrypt;
import software.bernie.geckolib3.geo.raw.pojo.ExtraInfo;

/** 评审 16：加密目录侧车的加密往返、完整目录字段和子实体索引夹具。 */
public final class CatalogSidecarCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            byte[] previous = ServerModelManager.OPEN_YSM_SERVER_KEY;
            byte[] serverKey = new byte[56];
            for (int i = 0; i < serverKey.length; i++) serverKey[i] = (byte) (i * 11 + 5);
            ServerModelManager.OPEN_YSM_SERVER_KEY = serverKey;
            try {
                run();
            } finally {
                ServerModelManager.OPEN_YSM_SERVER_KEY = previous;
            }
            System.out.println("CATALOG_SIDECAR_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        Map<String, byte[]> geometry = new LinkedHashMap<>();
        geometry.put("main", new byte[] { 2 });
        geometry.put("projectile_arrow", new byte[] { 3 });
        geometry.put("vehicle_boat", new byte[] { 4 });
        Map<String, byte[]> textures = new LinkedHashMap<>();
        textures.put("skin.png", new byte[] { 1 });
        textures.put("projectile_arrow_arrow.png", new byte[] { 5 });
        textures.put("vehicle_boat_boat.png", new byte[] { 6 });
        var declarations = new WheelDeclarations.Values();
        declarations.catalogInfo = new ExtraInfo();
        declarations.catalogInfo.setName("Sidecar title");
        declarations.catalogInfo.setTips("Sidecar description");
        ModelData data = new ModelData(
            "sidecar_model",
            Type.FOLDER,
            geometry,
            textures,
            Map.of("main", """
                {"animations":{"idle":{"blend_weight":"R.Cold","timeline":{"0":"v.roaming.Warm = 1;"}}}}
                """.getBytes(StandardCharsets.UTF_8)),
            Map.of("gui.png", new byte[] { 7 }),
            WheelDeclarations.snapshot(declarations),
            Collections.emptyMap(),
            Map.of("home", "https://example.invalid"),
            "idle",
            true,
            Map.of("zh_cn", Map.of("metadata.name", "侧车")), "skin.png");
        List<RawYsmModel.RawMetadata.Author> authors = new ArrayList<>();
        RawYsmModel.RawMetadata.Author author = new RawYsmModel.RawMetadata.Author();
        author.name = "sidecar_author";
        author.role = "artist";
        authors.add(author);
        Map<String, Integer> sounds = new LinkedHashMap<>();
        sounds.put("attack", 128);
        Map<String, RawYsmModel.RawDataFile> functions = new LinkedHashMap<>();
        functions.put("functions/tick.molang", new RawYsmModel.RawDataFile("hash", new byte[] { 9 }));

        CatalogSidecar.write(11L, 22L, data, authors, sounds, functions);
        CatalogSidecar.StoredCatalog read = CatalogSidecar.read(11L, 22L);
        check(read != null, "16 encrypted sidecar round trips");
        check("sidecar_model".equals(read.modelId), "16 sidecar keeps model id");
        check(read.textures.contains("skin.png"), "16 sidecar keeps texture names");
        check(read.textures.contains("projectile_arrow_arrow.png"),
            "16 sidecar keeps sub-entity texture names");
        check(read.projectileMatchIds.contains("arrow"), "16 sidecar keeps projectile matches");
        check(read.vehicleMatchIds.contains("boat"), "16 sidecar keeps vehicle matches");
        check("idle".equals(read.previewAnimation) && read.disablePreviewRotation,
            "16 sidecar keeps preview metadata");
        check(read.soundNames.get("attack") == 128, "16 sidecar keeps sound names");
        check("sidecar_author".equals(read.authors.get(0).name), "16 sidecar keeps author metadata");
        check(read.functionFiles.get("functions/tick.molang").data[0] == 9,
            "16 sidecar keeps function bodies");

        ModelData catalog = read.toCatalogData();
        check("sidecar_model".equals(catalog.getModelId()), "16 catalog model id");
        check(catalog.getPlayerTextureNames()
            .contains("skin.png"), "16 catalog texture list");
        check(!catalog.getPlayerTextureNames()
            .contains("projectile_arrow_arrow.png"), "16 catalog hides sub-entity textures from skins");
        check("https://example.invalid".equals(catalog.getLinks().get("home")), "16 catalog keeps metadata links");
        check(
            "侧车".equals(
                catalog.getLanguageFiles()
                    .get("zh_cn")
                    .get("metadata.name")),
            "16 catalog keeps language files");
        check(catalog.getGuiImages().get("gui.png")[0] == 7, "16 catalog keeps GUI images");
        check(catalog.getWheelDeclarations() != null, "16 catalog keeps wheel declarations");
        var text = catalog.getWheelDeclarations().values().catalogInfo;
        check(text != null && "Sidecar title".equals(text.getName()) && "Sidecar description".equals(text.getTips()),
            "catalog text survives a cold reopen without geometry");
        check("skin.png".equals(catalog.getInfo().getDeclaredDefaultTexture()),
            "catalog keeps the declared texture before preview activation");
        ResourceLocation target = new ResourceLocation("ysmu", "sidecar_model");
        var source = CatalogLocation.parse("local:Mixed Case/Model.MXC");
        var moved = CatalogLocation.parse("global:Moved/Model.YsM");
        ModelIdentities.accept(target, data.getWheelDeclarations().values(), data, source);
        String fullIdentity = ModelIdentities.identity(target);
        check(fullIdentity.equals(ModelIdentities.positions().get(source).toString()),
            "published position retains the source path, container suffix and case");
        check(target.equals(ModelIdentities.atLocation(source.value()))
            && ModelIdentities.atLocation(target.toString()) == null, "resource id is not a catalog position");
        ModelIdentities.clear();
        ModelIdentities.accept(target, catalog.getWheelDeclarations().values(), catalog, moved);
        check(fullIdentity.equals(ModelIdentities.identity(target)), "full and lightweight identity agree");
        check(moved.equals(ModelIdentities.location(target)) && !ModelIdentities.positions().containsKey(source),
            "a reused sidecar adopts the new publication address");
        ModelIdentities.relocate(target, source);
        check(target.equals(ModelIdentities.atLocation(source.value())) && ModelIdentities.atLocation(moved.value()) == null,
            "identical content can move without republishing its payload");
        var alias = new ResourceLocation("ysmu", "other_model");
        ModelIdentities.accept(alias, catalog.getWheelDeclarations().values(), catalog, moved);
        ModelIdentities.withdraw(Set.of(target));
        check(alias.equals(ModelIdentities.resolve(fullIdentity)) && ModelIdentities.location(target) == null
            && moved.equals(ModelIdentities.location(alias)), "retiring one alias preserves the other address");
        check(List.copyOf(ModelIdentities.allowedFields(alias)).equals(List.of("cold", "warm")),
            "full roaming declaration without animation resources");
        ModelIdentities.clear();
        var structuredFile = new RawYsmModel.RawAnimationFile();
        var clip = new RawYsmModel.RawAnimation();
        structuredFile.animations.put("walk", clip);
        data.setPreParsedAnimations(Map.of("extra", structuredFile));
        String before = ModelIdentities.catalogDeclarations(data).values().stableModelId;
        clip.length = 1f;
        String after = ModelIdentities.catalogDeclarations(data).values().stableModelId;
        check(!before.equals(after), "mixed JSON and binary identity includes structured clip changes");
        data.setPreParsedAnimations(Collections.emptyMap());
        check(catalog.getModel()
            .isEmpty() && catalog.getAnimation()
                .isEmpty(), "16 catalog payload has no geometry/animation");

        ResourceLocation modelId = new ResourceLocation("ysmu", "sidecar_model");
        read.soundNames = null;
        read.authors = null;
        read.functionFiles = null;
        try {
            read.applyAuxiliary("sidecar_model", true, catalog);
            check(
                read.projectileMatchIds.equals(ClientModelManager.PROJECTILE_MODEL_IDS.get(modelId)),
                "16 catalog restores projectile match index");
            check(
                read.vehicleMatchIds.equals(ClientModelManager.VEHICLE_MODEL_IDS.get(modelId)),
                "16 catalog restores vehicle match index");
            check(
                ClientModelManager.PROJECTILE_TEXTURE_IDS.get(modelId)
                    .contains(new ResourceLocation("ysmu", "sidecar_model/projectile_arrow_arrow.png")),
                "16 catalog restores projectile texture index");
        } finally {
            ClientModelManager.PROJECTILE_MODEL_IDS.remove(modelId);
            ClientModelManager.PROJECTILE_TEXTURE_IDS.remove(modelId);
            ClientModelManager.VEHICLE_MODEL_IDS.remove(modelId);
            ClientModelManager.VEHICLE_TEXTURE_IDS.remove(modelId);
            CatalogSidecar.delete(11L, 22L);
        }
        checkOldVersionFallsBack();
        checkCompactSidecar();
        checkContentBinding();
        checkScriptReplacement();
        checkUnchangedSidecarReuses(data, authors, sounds, functions);
        checkMissingTexturesRewrites(data, authors, sounds, functions);
    }

    /** AnimationStore.java:530-533,560,579-582. A replacement can have no script source at all. */
    private static void checkScriptReplacement() {
        var id = new ResourceLocation(ysmu.MODID, "sidecar_scripts");
        var alias = new ResourceLocation(ysmu.MODID, "sidecar_scripts_alias");
        var main = ModelIdUtil.getMainId(id);
        var aliasMain = ModelIdUtil.getMainId(alias);
        var data = new ModelData(id.getResourcePath(), Type.FOLDER, Map.of(), Map.of("skin.png", new byte[] { 1 }),
            Map.of());
        var scripts = Map.of(
            "pulse@player_update.molang",
            new RawYsmModel.RawDataFile("pulse", "return 2;".getBytes(StandardCharsets.UTF_8)),
            "@player_ctrl_main.molang",
            new RawYsmModel.RawDataFile("main", "return 3;".getBytes(StandardCharsets.UTF_8)));
        CatalogSidecar.delete(113L, 114L);
        CatalogSidecar.delete(115L, 116L);
        try {
            CatalogSidecar.write(113L, 114L, data, List.of(), Map.of(), scripts);
            CatalogSidecar.write(115L, 116L, data, List.of(), Map.of(), Map.of());
            var scripted = CatalogSidecar.read(113L, 114L);
            var empty = CatalogSidecar.read(115L, 116L);
            check(scripted != null && empty != null && scripted.modelId.equals(empty.modelId)
                && empty.functionFiles.isEmpty(), "two revisions of one model reopen with and without scripts");
            scripted.applyAuxiliary(alias.getResourcePath(), true,
                scripted.toCatalogData().withModelId(alias.getResourcePath()));
            scripted.applyAuxiliary(id.getResourcePath(), true, scripted.toCatalogData());
            check(PackUserFunctions.functionNames(main).equals(Set.of("pulse"))
                && PackUserFunctions.eventNames(main).equals(Set.of("player_update", "player_ctrl_main")),
                "scripted sidecar installs callable functions and both pack hooks");
            check("return 2;".equals(MolangScriptRegistry.functionScript(main, "pulse"))
                && MolangScriptRegistry.eventFunctionNames(main, "player_update").equals(List.of("pulse"))
                && "return 3;".equals(MolangScriptRegistry.controlScript(main, "main")),
                "scripted sidecar installs the main target's function, event and control slot");
            long generation = MolangScriptRegistry.generation();
            empty.applySubEntityIndices(id.getResourcePath(), empty.toCatalogData());
            check(MolangScriptRegistry.generation() == generation
                && PackUserFunctions.functionNames(main).contains("pulse"),
                "rebuilding the sub-entity indices alone leaves scripts installed");
            empty.applyAuxiliary(id.getResourcePath(), true, empty.toCatalogData());
            check(PackUserFunctions.functionNames(main).isEmpty() && PackUserFunctions.eventNames(main).isEmpty(),
                "the script-free replacement removes both pack tables");
            check(!MolangScriptRegistry.hasScripts(main) && MolangScriptRegistry.functionScript(main, "pulse") == null
                && MolangScriptRegistry.eventScripts(main, "player_update").isEmpty()
                && MolangScriptRegistry.controlScript(main, "main") == null
                && MolangScriptRegistry.generation() > generation,
                "the replacement clears the main script table and invalidates cached slots");
            check(PackUserFunctions.functionNames(aliasMain).contains("pulse")
                && PackUserFunctions.eventNames(aliasMain).contains("player_update")
                && MolangScriptRegistry.hasScripts(aliasMain), "another alias retains its own scripts");
            scripted.applyAuxiliary(id.getResourcePath(), false, scripted.toCatalogData());
            check(PackUserFunctions.functionNames(main).contains("pulse")
                && "return 3;".equals(MolangScriptRegistry.controlScript(main, "main")),
                "reusing an existing target still refreshes the current session's scripts");
        } finally {
            for (var model : List.of(id, alias)) {
                PackUserFunctions.register(model, Map.of());
                MolangScriptRegistry.register(ModelIdUtil.getMainId(model), Map.of(), Map.of(), Map.of());
            }
            CatalogSidecar.delete(113L, 114L);
            CatalogSidecar.delete(115L, 116L);
        }
    }

    /** The earliest v1 header remains a miss. */
    private static void checkOldVersionFallsBack() throws Exception {
        byte[] key = OpenYsmModelSyncClient.localClientKey();
        check(key != null, "16 local client key is available for the sidecar");
        Map<String, Object> old = new LinkedHashMap<>();
        old.put("version", 1);
        old.put("modelId", "old_sidecar");
        Path directory = ServerModelManager.CACHE_CLIENT.resolve("catalog");
        Files.createDirectories(directory);
        Path file = directory.resolve(String.format("%016x%016x.ysmc", 11L, 22L));
        Files.write(
            file,
            YsmCrypt.encrypt(
                ysmu.GSON.toJson(old)
                    .getBytes(StandardCharsets.UTF_8),
                key,
                false)
                .data());
        try {
            check(CatalogSidecar.read(11L, 22L) == null, "16 old sidecar version falls back to a full parse");
        } finally {
            CatalogSidecar.delete(11L, 22L);
        }
    }

    /** ClientAssetRepository.java:207-241. A legacy catalog must retain exact image and script bytes on its own. */
    private static void checkCompactSidecar() throws Exception {
        long hash1 = 99L;
        long hash2 = 101L;
        Path file = ServerModelManager.CACHE_CLIENT.resolve("catalog")
            .resolve(String.format("%016x%016x.ysmc", hash1, hash2));
        byte[] key = OpenYsmModelSyncClient.localClientKey();
        var declarations = new WheelDeclarations.Values();
        declarations.stableModelId = "Fixture/Sidecar@1.2.3";
        declarations.sha256 = "0123456789ABCDEF0123456789abcdef";
        var pixels = new byte[32 * 1024 + 1];
        for (int i = 0; i < pixels.length; i++) pixels[i] = (byte) i;
        var images = new LinkedHashMap<String, byte[]>();
        images.put("前景.png", pixels);
        images.put("empty", new byte[0]);
        images.put("one", new byte[] { -1 });
        images.put("three", new byte[] { 0, 1, 2 });
        var data = new ModelData("compact_sidecar", Type.FOLDER, Map.of(), Map.of("skin.png", new byte[] { 42 }),
            Map.of(), images, WheelDeclarations.snapshot(declarations));
        var author = new RawYsmModel.RawMetadata.Author();
        author.name = "作者 é 🌙";
        author.contacts.put("链接", "https://example.invalid/?a=1&b=2");
        author.avatarImage = new RawYsmModel.RawImage();
        author.avatarImage.data = new byte[] { -5, -1 };
        author.avatarImage.convertedPngData = pixels;
        var script = "v.文本='雪';\n".getBytes(StandardCharsets.UTF_8);
        var functions = new LinkedHashMap<String, RawYsmModel.RawDataFile>();
        functions.put("functions/示例.molang", new RawYsmModel.RawDataFile("示例", script));
        functions.put("empty", new RawYsmModel.RawDataFile("empty", new byte[0]));
        functions.put("absent", new RawYsmModel.RawDataFile("absent", null));
        Runnable save = () -> CatalogSidecar.write(hash1, hash2, data, List.of(author), Map.of(), functions);
        CatalogSidecar.delete(hash1, hash2);
        try {
            save.run();
            var stored = CatalogSidecar.read(hash1, hash2);
            check(stored != null && stored.version == 6, "v6 catalog reopens with its own format version");
            var catalog = stored.toCatalogData();
            var wheel = catalog.getWheelDeclarations().values();
            check(declarations.stableModelId.equals(wheel.stableModelId) && declarations.sha256.equals(wheel.sha256),
                "v6 preserves the declared model and case-sensitive config revision");
            check(images.entrySet().stream().allMatch(entry ->
                Arrays.equals(entry.getValue(), catalog.getGuiImages().get(entry.getKey()))),
                "v6 GUI bytes include zero length and all octet values");
            var restored = stored.authors.get(0);
            check(author.name.equals(restored.name) && author.contacts.equals(restored.contacts)
                && Arrays.equals(author.avatarImage.data, restored.avatarImage.data)
                && restored.avatarImage.convertedPngData == null,
                "v6 keeps Unicode author details and original avatar");
            check(Arrays.equals(script, stored.functionFiles.get("functions/示例.molang").data)
                && stored.functionFiles.get("empty").data.length == 0
                && stored.functionFiles.get("absent").data == null,
                "v6 script bytes preserve UTF-8, empty and absent values");

            var first = Files.readAllBytes(file);
            var json = new String(YsmCrypt.decrypt(first, key), StandardCharsets.UTF_8);
            check(json.startsWith("{\"version\":6,") && !json.contains("\n") && !json.contains("\r")
                && json.contains("\"empty\":\"\"") && json.contains("\"one\":\"/w==\"")
                && json.contains("\"three\":\"AAEC\"") && json.contains("\"data\":\"+/8=\"")
                && json.contains("\"data\":\"" + Base64.getEncoder().encodeToString(script) + "\""),
                "v6 uses compact standard padded Base64 for map values and nested fields");
            // Version 5 also used compact JSON, but could not attribute textures to individual targets.
            writeEncryptedSidecar(file, key, json.replace("\"version\":6,", "\"version\":5,"));
            check(!currentPrefix(file, key, hash1, hash2), "v5 target names cannot win v6 reuse");
            repairOnce(hash1, hash2, save, "compact v5");
            // This is the v4 writer, including its pretty-printed numeric byte arrays and the same envelope.
            var oldJson = legacyJson(stored);
            var old = YsmCrypt.encrypt(oldJson.getBytes(StandardCharsets.UTF_8), key, false).data();
            check(oldJson.contains("\"version\": 4") && oldJson.contains("\"前景.png\": [")
                && oldJson.contains("\"data\": ["), "the global Gson still writes the original v4 array shape");
            check(first.length < 2 * pixels.length && first.length * 3 < old.length,
                "v6 is compact for a binary-heavy catalog, v4=" + old.length + " v6=" + first.length + " bytes");
            Files.write(file, old);
            check(!currentPrefix(file, key, hash1, hash2), "the v4 prefix cannot win v6 reuse");
            repairOnce(hash1, hash2, save, "complete v4");
            Files.write(file, Arrays.copyOf(old, old.length - 1));
            repairOnce(hash1, hash2, save, "truncated v4 ciphertext");
            old[old.length / 2] ^= 0x40;
            Files.write(file, old);
            repairOnce(hash1, hash2, save, "corrupt v4 ciphertext");

            // Real v6 headers and valid encrypted trailers. Only the body reader can detect these changes.
            for (var invalid : List.of("\"/w\"", "\"?w==\"", "[-1]", "1234")) {
                var edited = json.replace("\"one\":\"/w==\"", "\"one\":" + invalid);
                writeEncryptedSidecar(file, key, edited);
                check(!edited.equals(json) && currentPrefix(file, key, hash1, hash2),
                    "current prefix with invalid bytes " + invalid);
                repairOnce(hash1, hash2, save, "invalid v6 bytes " + invalid);
            }
            check(Arrays.equals(first, Files.readAllBytes(file)), "v6 repairs restore the exact original ciphertext");
        } finally {
            CatalogSidecar.delete(hash1, hash2);
        }
    }

    /** RemoteModelStore.java:188-198,506-515. A valid envelope at another content location is a miss. */
    private static void checkContentBinding() throws Exception {
        long hash1 = Long.MIN_VALUE;
        long hash2 = 0L;
        var directory = ServerModelManager.CACHE_CLIENT.resolve("catalog");
        var file = directory.resolve(String.format("%016x%016x.ysmc", hash1, hash2));
        var key = OpenYsmModelSyncClient.localClientKey();
        var data = new ModelData("shared_name", Type.FOLDER, Map.of(), Map.of("first.png", new byte[] { 1 }), Map.of());
        var other = new ModelData(data.getModelId(), Type.FOLDER, Map.of(), Map.of("other.png", new byte[] { 2 }),
            Map.of());
        Runnable save = () -> CatalogSidecar.write(hash1, hash2, data, List.of(), Map.of(), Map.of());
        CatalogSidecar.delete(hash1, hash2);
        try {
            save.run();
            var first = Files.readAllBytes(file);
            check(currentPrefix(file, key, hash1, hash2) && CatalogSidecar.read(hash1, hash2) != null,
                "zero and signed 64-bit hashes survive both reads");
            for (boolean changeFirst : new boolean[] { true, false }) {
                long other1 = changeFirst ? hash1 + 1 : hash1;
                long other2 = changeFirst ? hash2 : Long.MAX_VALUE;
                var otherFile = directory.resolve(String.format("%016x%016x.ysmc", other1, other2));
                CatalogSidecar.delete(other1, other2);
                try {
                    Runnable saveOther =
                        () -> CatalogSidecar.write(other1, other2, other, List.of(), Map.of(), Map.of());
                    saveOther.run();
                    var second = Files.readAllBytes(otherFile);
                    check(currentPrefix(otherFile, key, other1, other2) && CatalogSidecar.read(other1, other2) != null,
                        "the second catalog is valid under its own content pair");
                    Files.write(file, second);
                    Files.write(otherFile, first);
                    check(!currentPrefix(file, key, hash1, hash2) && !currentPrefix(otherFile, key, other1, other2),
                        "both swapped prefixes reject a change in hash" + (changeFirst ? 1 : 2));
                    // This direction has no preceding failed read, so only the prefix check can prevent reuse.
                    long writes = CatalogSidecar.writeCount();
                    save.run();
                    check(CatalogSidecar.writeCount() == writes + 1 && Arrays.equals(first, Files.readAllBytes(file)),
                        "writing before reading repairs a swapped sidecar despite its valid trailer and model name");
                    repairOnce(other1, other2, saveOther, "swapped v6 hash" + (changeFirst ? 1 : 2));
                    check(Arrays.equals(second, Files.readAllBytes(otherFile)),
                        "the other model recovers its own metadata");
                } finally {
                    CatalogSidecar.delete(other1, other2);
                }
            }

            var original = new String(YsmCrypt.decrypt(first, key), StandardCharsets.UTF_8);
            var body = new JsonParser().parse(original).getAsJsonObject();
            body.remove("hash2");
            writeEncryptedSidecar(file, key, body.toString());
            check(!currentPrefix(file, key, hash1, hash2), "missing hash2 cannot pass as a zero hash");
            repairOnce(hash1, hash2, save, "missing zero hash");
            for (var invalid : List.of("{", "{\"buttons\":[null]}")) {
                body = new JsonParser().parse(original).getAsJsonObject();
                body.addProperty("wheelDeclarations", invalid);
                writeEncryptedSidecar(file, key, body.toString());
                check(currentPrefix(file, key, hash1, hash2), "malformed declarations still have a current prefix");
                repairOnce(hash1, hash2, save, "invalid nested declarations " + invalid);
            }

            var alias = data.withModelId("renamed_model");
            long reuses = CatalogSidecar.reuseCount();
            CatalogSidecar.write(hash1, hash2, alias, List.of(), Map.of(), Map.of());
            var restored = CatalogSidecar.read(hash1, hash2);
            check(CatalogSidecar.reuseCount() == reuses + 1 && Arrays.equals(first, Files.readAllBytes(file))
                && restored != null && restored.modelId.equals(data.getModelId()),
                "the same content under a new public name still reuses its sidecar");
            var renamed = restored.toCatalogData().withModelId(alias.getModelId());
            check(alias.getModelId().equals(renamed.getModelId()) && renamed.getTexture().containsKey("first.png")
                && restored.toCatalogData().getWheelDeclarations() == renamed.getWheelDeclarations(),
                "renamed registration shares the validated declarations and adopts the current name");
        } finally {
            CatalogSidecar.delete(hash1, hash2);
        }
    }

    private static String legacyJson(CatalogSidecar.StoredCatalog stored) {
        stored.version = 4;
        stored.hash1 = null;
        stored.hash2 = null;
        return ysmu.GSON.toJson(stored);
    }

    private static void repairOnce(long hash1, long hash2, Runnable save, String kind) {
        long writes = CatalogSidecar.writeCount();
        long reuses = CatalogSidecar.reuseCount();
        check(CatalogSidecar.read(hash1, hash2) == null, kind + " falls back to the full model");
        save.run();
        var repaired = CatalogSidecar.read(hash1, hash2);
        check(repaired != null && repaired.version == 6 && CatalogSidecar.writeCount() == writes + 1
            && CatalogSidecar.reuseCount() == reuses, kind + " is repaired once");
        save.run();
        check(CatalogSidecar.writeCount() == writes + 1 && CatalogSidecar.reuseCount() == reuses + 1,
            kind + " returns to ordinary v6 reuse");
    }

    /**
     * A sidecar whose content hash is unchanged must not be rewritten: a second write of the same content is an
     * integrity-checked reuse (same bytes, same mtime). A version bump, damage, absence or a changed content hash
     * all keep the original write path and reproduce the same deterministic bytes.
     */
    private static void checkUnchangedSidecarReuses(ModelData data, List<RawYsmModel.RawMetadata.Author> authors,
        Map<String, Integer> sounds, Map<String, RawYsmModel.RawDataFile> functions) throws Exception {
        long hash1 = 33L;
        long hash2 = 44L;
        Path directory = ServerModelManager.CACHE_CLIENT.resolve("catalog");
        Path file = directory.resolve(String.format("%016x%016x.ysmc", hash1, hash2));
        Path changedFile = directory.resolve(String.format("%016x%016x.ysmc", 55L, 66L));
        CatalogSidecar.delete(hash1, hash2);
        CatalogSidecar.delete(55L, 66L);
        try {
            long writes = CatalogSidecar.writeCount();
            long reuses = CatalogSidecar.reuseCount();

            CatalogSidecar.write(hash1, hash2, data, authors, sounds, functions);
            check(Files.isRegularFile(file), "16 sidecar first write creates the file");
            check(CatalogSidecar.writeCount() == writes + 1L, "16 sidecar first write is counted");
            check(CatalogSidecar.reuseCount() == reuses, "16 sidecar first write is not a reuse");
            byte[] first = Files.readAllBytes(file);
            FileTime firstModified = Files.getLastModifiedTime(file);
            CatalogSidecar.StoredCatalog firstRead = CatalogSidecar.read(hash1, hash2);
            check(firstRead != null, "16 first sidecar reads back at the current version");

            CatalogSidecar.write(hash1, hash2, data, authors, sounds, functions);
            check(CatalogSidecar.writeCount() == writes + 1L, "16 unchanged sidecar is not rewritten");
            check(CatalogSidecar.reuseCount() == reuses + 1L, "16 unchanged sidecar is counted as a reuse");
            check(
                Arrays.equals(first, Files.readAllBytes(file)),
                "16 unchanged sidecar keeps byte-identical ciphertext");
            check(firstModified.equals(Files.getLastModifiedTime(file)), "16 unchanged sidecar keeps its mtime");
            check(CatalogSidecar.read(hash1, hash2) != null, "16 reused sidecar still decrypts and parses");

            byte[] key = OpenYsmModelSyncClient.localClientKey();
            check(key != null, "16 local client key is available for the rewrite fixture");
            writeEncryptedSidecar(file, key, legacyJson(firstRead));
            CatalogSidecar.write(hash1, hash2, data, authors, sounds, functions);
            check(CatalogSidecar.writeCount() == writes + 2L, "16 old-version sidecar is rewritten");
            check(
                Arrays.equals(first, Files.readAllBytes(file)),
                "16 rewrite reproduces the same encrypted bytes");
            check(CatalogSidecar.read(hash1, hash2) != null, "16 rewritten sidecar reads back");

            byte[] damaged = first.clone();
            damaged[damaged.length / 2] ^= 0x5A;
            Files.write(file, damaged);
            CatalogSidecar.write(hash1, hash2, data, authors, sounds, functions);
            check(CatalogSidecar.writeCount() == writes + 3L, "16 damaged sidecar is rewritten");
            check(
                Arrays.equals(first, Files.readAllBytes(file)),
                "16 damage repair reproduces the same encrypted bytes");
            check(CatalogSidecar.read(hash1, hash2) != null, "16 repaired sidecar reads back");

            // The version prefix and the encrypted trailer are both valid, but the JSON body lost its final brace.
            // hasCurrentSidecar cannot see that; only the full read can, and it must stop the next write from
            // reusing the unreadable file.
            var original = new String(YsmCrypt.decrypt(first, key), StandardCharsets.UTF_8);
            writeEncryptedSidecar(file, key, original.substring(0, original.lastIndexOf('}')));
            check(currentPrefix(file, key, hash1, hash2),
                "16 truncated v6 JSON still has a reusable prefix and intact trailer");
            check(
                CatalogSidecar.read(hash1, hash2) == null,
                "16 valid header/trailer with a truncated body fails the full read");
            CatalogSidecar.write(hash1, hash2, data, authors, sounds, functions);
            check(
                CatalogSidecar.writeCount() == writes + 4L,
                "16 a failed full read forces the write past prefix reuse");
            check(
                CatalogSidecar.reuseCount() == reuses + 1L,
                "16 the forced repair rewrite is not counted as a reuse");
            check(
                Arrays.equals(first, Files.readAllBytes(file)),
                "16 truncated-body repair reproduces the same encrypted bytes");
            check(CatalogSidecar.read(hash1, hash2) != null, "16 repaired truncated body reads back");
            CatalogSidecar.write(hash1, hash2, data, authors, sounds, functions);
            check(CatalogSidecar.writeCount() == writes + 4L, "16 a repaired sidecar is not rewritten again");
            check(CatalogSidecar.reuseCount() == reuses + 2L, "16 a repaired sidecar returns to prefix reuse");

            Files.delete(file);
            CatalogSidecar.write(hash1, hash2, data, authors, sounds, functions);
            check(CatalogSidecar.writeCount() == writes + 5L, "16 missing sidecar is written");
            check(Files.isRegularFile(file), "16 missing sidecar is recreated");

            // A pack updated under the same model id has a new content hash: its sidecar is a new file, and the
            // previous content's sidecar is not touched.
            CatalogSidecar.write(55L, 66L, data, authors, sounds, functions);
            check(CatalogSidecar.writeCount() == writes + 6L, "16 changed content identity writes its own sidecar");
            check(Files.isRegularFile(changedFile), "16 changed content identity has its own file");
            check(CatalogSidecar.read(55L, 66L) != null, "16 changed content identity reads back");
            check(
                Arrays.equals(first, Files.readAllBytes(file)),
                "16 a new content identity leaves the old sidecar alone");
        } finally {
            CatalogSidecar.delete(hash1, hash2);
            CatalogSidecar.delete(55L, 66L);
        }
    }

    /**
     * A current sidecar may decrypt and parse while still being unusable. `"textures": null`
     * is the shape the review probe produced. The reuse prefix check cannot see the body, so the read itself must
     * reject it, the next write must repair the file, and the repaired file must return to the ordinary reuse path.
     */
    private static void checkMissingTexturesRewrites(ModelData data, List<RawYsmModel.RawMetadata.Author> authors,
        Map<String, Integer> sounds, Map<String, RawYsmModel.RawDataFile> functions) throws Exception {
        long hash1 = 77L;
        long hash2 = 88L;
        Path directory = ServerModelManager.CACHE_CLIENT.resolve("catalog");
        Path file = directory.resolve(String.format("%016x%016x.ysmc", hash1, hash2));
        CatalogSidecar.delete(hash1, hash2);
        try {
            long writes = CatalogSidecar.writeCount();
            long reuses = CatalogSidecar.reuseCount();
            CatalogSidecar.write(hash1, hash2, data, authors, sounds, functions);
            check(CatalogSidecar.writeCount() == writes + 1L, "16 null-textures fixture writes initially");

            byte[] key = OpenYsmModelSyncClient.localClientKey();
            check(key != null, "16 local client key is available for the null-textures fixture");
            String original = new String(YsmCrypt.decrypt(Files.readAllBytes(file), key), StandardCharsets.UTF_8);
            JsonObject body = new JsonParser().parse(original)
                .getAsJsonObject();
            body.add("textures", JsonNull.INSTANCE);
            String edited = body.toString();
            check(!original.equals(edited), "16 null-textures fixture actually changes the body");
            check(
                new JsonParser().parse(edited)
                    .getAsJsonObject()
                    .get("textures")
                    .isJsonNull(),
                "16 null-textures fixture is still valid JSON with an explicit null");
            writeEncryptedSidecar(file, key, edited);

            // Version prefix and encrypted trailer are intact, so hasCurrentSidecar would still call this current.
            // Assert that directly: the miss below must come from the structural read, not from a damaged packet.
            check(currentPrefix(file, key, hash1, hash2),
                "16 null-textures fixture still passes the encrypted-prefix reuse check");
            check(
                CatalogSidecar.read(hash1, hash2) == null,
                "16 JSON-valid sidecar with null textures is rejected");
            CatalogSidecar.write(hash1, hash2, data, authors, sounds, functions);
            check(
                CatalogSidecar.writeCount() == writes + 2L,
                "16 rejected sidecar body is rewritten past prefix reuse");
            check(
                CatalogSidecar.reuseCount() == reuses,
                "16 the null-textures repair is not counted as a reuse");

            CatalogSidecar.StoredCatalog repaired = CatalogSidecar.read(hash1, hash2);
            check(repaired != null && repaired.textures.contains("skin.png"),
                "16 repaired sidecar reads back with its textures");
            check(
                repaired != null && repaired.toCatalogData()
                    .getPlayerTextureNames()
                    .contains("skin.png"),
                "16 repaired sidecar builds catalog data");

            CatalogSidecar.write(hash1, hash2, data, authors, sounds, functions);
            check(
                CatalogSidecar.writeCount() == writes + 2L,
                "16 repaired sidecar is not rewritten again");
            check(
                CatalogSidecar.reuseCount() == reuses + 1L,
                "16 repaired sidecar returns to prefix reuse");
        } finally {
            CatalogSidecar.delete(hash1, hash2);
        }
    }

    private static boolean currentPrefix(Path file, byte[] key, long hash1, long hash2)
        throws ReflectiveOperationException {
        Method prefixCheck = CatalogSidecar.class
            .getDeclaredMethod("hasCurrentSidecar", Path.class, byte[].class, long.class, long.class);
        prefixCheck.setAccessible(true);
        return (boolean) prefixCheck.invoke(null, file, key, hash1, hash2);
    }

    private static void writeEncryptedSidecar(Path file, byte[] key, String json) throws Exception {
        Files.createDirectories(file.getParent());
        Files.write(
            file,
            YsmCrypt.encrypt(
                json.getBytes(StandardCharsets.UTF_8),
                key,
                false)
                .data());
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
