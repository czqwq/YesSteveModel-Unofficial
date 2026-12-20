package com.fox.ysmu.client.sync;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import software.bernie.geckolib3.geo.raw.pojo.ExtraInfo;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import rip.ysm.security.YsmCrypt;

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
            read.applyAuxiliary("sidecar_model");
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
        checkUnchangedSidecarReuses(data, authors, sounds, functions);
        checkMissingTexturesRewrites(data, authors, sounds, functions);
    }

    /** v1 sidecars written by the previous build must be rejected once, then rewritten by the full parse. */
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
            writeEncryptedSidecar(
                file,
                key,
                "{\"version\":1,\"modelId\":\"old_reuse\",\"pad\":\""
                    + "x".repeat(600)
                    + "\"}");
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
            writeEncryptedSidecar(
                file,
                key,
                "{\"version\":2,\"modelId\":\"truncated_body\",\"pad\":\"" + "x".repeat(600) + "\"");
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
     * A v2 sidecar may decrypt, parse as JSON and carry a valid trailer while still being unusable: `"textures": null`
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
            try {
                Method prefixCheck = CatalogSidecar.class
                    .getDeclaredMethod("hasCurrentSidecar", Path.class, byte[].class);
                prefixCheck.setAccessible(true);
                check(
                    (boolean) prefixCheck.invoke(null, file, key),
                    "16 null-textures fixture still passes the encrypted-prefix reuse check");
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError("16 cannot inspect the sidecar prefix check", failure);
            }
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
