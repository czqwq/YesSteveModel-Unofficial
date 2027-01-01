package com.fox.ysmu.model.format;

import static com.fox.ysmu.model.ServerModelManager.BUILT;
import static com.fox.ysmu.model.ServerModelManager.CACHE_SERVER;
import static com.fox.ysmu.model.ServerModelManager.CUSTOM;
import static com.fox.ysmu.model.ServerModelManager.FOLDER;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.animation.store.JsonAnimationBinder;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.format.ModelIndexCache.Scanner;
import com.fox.ysmu.model.format.ModelIndexCache.Source;
import com.fox.ysmu.model.resource.ModelHashCanonicalizer;
import com.fox.ysmu.model.resource.ModelOriginVersion;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.molang.MolangParser;

/** LegacyManifestBuilder.java:41-46 and AnimationStore.java:875-879,903-909. Requires a disposable working directory. */
public final class LegacyAnimationFallbackCheck {

    private static final String CLIP = "hold_mainhand:sword";
    private static final String AUTHORED = "{\"animations\":{\"" + CLIP + "\":{\"loop\":false,\"animation_length\":1}}}";
    private static final List<String> SLOTS = List.of("main", "arm", "extra");
    private static int passed;

    public static void main(String[] args) throws Exception {
        check(Files.notExists(FOLDER), "refusing to write fixtures into an existing installation");
        Files.createDirectories(CACHE_SERVER);
        Path folder = Files.createDirectories(CUSTOM.resolve("model"));
        byte[] geometry = "{\"minecraft:geometry\":[]}".getBytes(StandardCharsets.UTF_8);
        var files = Map.of("main.json", geometry, "arm.json", geometry, "skin.png", new byte[] { 1 });
        for (var entry : files.entrySet()) Files.write(folder.resolve(entry.getKey()), entry.getValue());
        var source = Source.of(Scanner.LEGACY_FOLDER, CUSTOM, folder);
        var first = FolderFormat.getModelData(CUSTOM, "model");
        String id = first.getModelId();
        var empty = LegacyModelFiles.assemble(CUSTOM, id, Type.YSM, new ModelHashCanonicalizer(),
            files.keySet(), files::get);
        emptySlots(first);
        emptySlots(empty);
        check(stableId(first).equals(stableId(empty)), "folder and legacy file list share the source identity");

        String before = index().fingerprint(source, id);
        check(before != null, "a missing disk default does not disable indexing");
        for (Path dir : List.of(CUSTOM.resolve("default"), BUILT.resolve("default/animations"))) {
            Files.createDirectories(dir);
            for (String slot : SLOTS) Files.writeString(dir.resolve(slot + ".animation.json"), AUTHORED);
        }
        var current = FolderFormat.getModelData(CUSTOM, "model");
        emptySlots(current);
        check(before.equals(index().fingerprint(source, id)), "mutable installation defaults do not invalidate models");
        check(stableId(first).equals(stableId(current)), "mutable defaults do not participate in the source identity");

        EncryptTools.createRandomPassword();
        check(Arrays.equals(EncryptTools.assembleEncryptModels(first), EncryptTools.assembleEncryptModels(current)),
            "identical legacy bytes before and after the disk edits");
        // Simulate the v4 sidecar and its valid legacy container with a copied default in the arm slot.
        first.getAnimation().put("arm", AUTHORED.getBytes(StandardCharsets.UTF_8));
        migrate(source, first, current);
        var decoded = EncryptTools.readLocalModel(Files.readAllBytes(CACHE_SERVER.resolve(current.getInfo().getMd5())));
        check(decoded != null, "legacy container round trip");
        emptySlots(decoded);
        resolution(decoded, true);

        Files.writeString(folder.resolve("arm.animation.json"), AUTHORED);
        Files.writeString(folder.resolve("fp_arm.animation.json"), AUTHORED);
        var authored = FolderFormat.getModelData(CUSTOM, "model");
        for (String slot : List.of("arm", "fp_arm")) {
            check(Arrays.equals(authored.getAnimation().get(slot), AUTHORED.getBytes(StandardCharsets.UTF_8)),
                "preserve authored " + slot);
        }
        check(!stableId(authored).equals(stableId(current)), "authored clips contribute to the source identity");
        check(!before.equals(index().fingerprint(source, id)), "authored clips invalidate the source index");
        resolution(authored, false);
        checkRawImports(files);
        System.out.println("LEGACY_ANIMATION_FALLBACK_RESULT pass=" + passed + " fail=0");
    }

    private static byte[] shipped(String path) throws IOException {
        try (var stream = LegacyAnimationFallbackCheck.class.getResourceAsStream("/assets/ysmu/builtin/default/" + path)) {
            if (stream == null) throw new IOException("Missing builtin " + path);
            return stream.readAllBytes();
        }
    }

    private static JsonObject clips(byte[] bytes) {
        return new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject()
            .getAsJsonObject("animations");
    }

    private static RawYsmModel read(Path dir, Path root, String id) throws IOException {
        try (var reader = new YSMFolderDeserializer(dir)) {
            return OpenYsmFormat.importFolder(reader, root, id);
        }
    }

    // BuiltinModelIndexTool.java:202-203, RawModelAssembler.java:147-161,256-272. A copied default
    // and the intrinsic source can have identical file bytes but require different sync payloads.
    private static void checkRawImports(Map<String, byte[]> geometry) throws Exception {
        var defaults = clips(shipped("animations/arm.animation.json"));
        var main = clips(shipped("animations/main.animation.json"));
        String borrowed = "{\"animations\":{\"" + CLIP + "\":" + defaults.get(CLIP) + "}}";
        var files = new LinkedHashMap<>(geometry);
        files.put("arm.animation.json", borrowed.getBytes(StandardCharsets.UTF_8));
        files.put("fp_arm.animation.json", files.get("arm.animation.json"));
        var folder = Files.createDirectories(CUSTOM.resolve("flat"));
        for (var entry : files.entrySet()) Files.write(folder.resolve(entry.getKey()), entry.getValue());
        var flat = FolderFormat.getModelData(CUSTOM, "flat");
        var bundle = LegacyModelFiles.assemble(CUSTOM, "flat", Type.YSM, new ModelHashCanonicalizer(),
            files.keySet(), files::get);
        for (var data : List.of(flat, bundle)) {
            resolution(data, true);
            check(clips(data.getAnimation().get("fp_arm")).has(CLIP), "wrong domain cannot inherit an arm clip");
        }
        check(stableId(flat).equals(stableId(bundle)), "filtered folder and file list still share source identity");
        var complete = LegacyModelFiles.assemble(BUILT, "default", Type.FOLDER, new ModelHashCanonicalizer(),
            files.keySet(), files::get);
        check(stableId(flat).equals(stableId(complete)), "deduplication cannot change the legacy source identity");
        resolution(complete, false);

        var dir = Files.createDirectories(BUILT.resolve("default"));
        Files.writeString(dir.resolve("ysm.json"), """
            {"spec":2,"properties":{"origin_ver":"2.2.1"},"files":{"player":{
              "model":{"main":"main.json","arm":"arm.json"},"texture":["default.png"],
              "animation":{"main":"local.json","arm":"mix.json","fp_arm":"fp.json","extra":"copy.json"}}}}
            """);
        Files.write(dir.resolve("main.json"), shipped("models/main.json"));
        Files.write(dir.resolve("arm.json"), shipped("models/arm.json"));
        Files.write(dir.resolve("default.png"), shipped("textures/default.png"));
        Files.writeString(dir.resolve("local.json"), AUTHORED);
        Files.writeString(dir.resolve("copy.json"), borrowed);
        Files.writeString(dir.resolve("fp.json"), "{\"animations\":{\"parallel0\":{\"loop\":true}}}");
        Files.writeString(dir.resolve("mix.json"), """
            {"format_version":"1.8.0","animations":{
              "%s":%s,"parallel1":%s,
              "owned":{"blend_weight":"v.roaming.owned","metadata":"preserved"},
              "hold_mainhand:empty":{"loop":true,"animation_length":2,"anim_speed":"v.roaming.rate"}}}
            """.formatted(CLIP, defaults.get(CLIP), main.get("parallel1")));
        var intrinsic = read(dir, BUILT, "default");
        var copy = read(dir, CUSTOM, "default");
        var otherBuiltin = read(dir, BUILT, ModelIdUtil.getInternalModelId("misc/3_default_boy"));
        check(intrinsic.mainEntity.animationFiles.size() == 4, "keep all files in the intrinsic default");
        check(copy.mainEntity.animationFiles.keySet().equals(Set.of("main", "arm"))
            && copy.mainEntity.animationFiles.keySet().equals(otherBuiltin.mainEntity.animationFiles.keySet()),
            "only intrinsic default is exempt, empty optional sets omitted");
        check(intrinsic.properties.stableModelId.equals(copy.properties.stableModelId)
            && intrinsic.properties.sha256.equals(copy.properties.sha256), "preserve raw source hashes");
        var hash = ModelCacheWriter.hashSourceFor(copy, "default", CUSTOM);
        check(hash.contains(DefaultAnimationProfile.importProfileHash())
            && !hash.equals(ModelCacheWriter.hashSourceFor(intrinsic, "default", BUILT)),
            "copied default and intrinsic cache entries cannot alias");
        check(ModelCacheWriter.hashSourceFor(null, "default").contains(DefaultAnimationProfile.importProfileHash()),
            "source index includes the accepted profile");
        var legacy = RawYsmModelAdapter.toLegacyModelData(copy, "copy");
        var mixed = clips(legacy.getAnimation().get("arm"));
        check(!mixed.has(CLIP) && !mixed.has("parallel1") && mixed.has("hold_mainhand:empty")
            && mixed.getAsJsonObject("owned").has("metadata"), "legacy JSON retains extensions and only local clips");
        check(clips(legacy.getAnimation().get("main")).has(CLIP),
            "a later inherited clip does not hide an earlier same-name local override");
        check(legacy.getWheelDeclarations().values().roamingFields.equals(List.of("owned", "rate")),
            "borrowed clip fields are excluded from the local MAIN declaration");
        try (var bytes = YSMBinarySerializer.serialize(copy, 32, true);
            var reader = new YSMBinaryDeserializer(bytes.toArray(), 32)) {
            var synced = reader.deserializeKeepOpen();
            reader.parseYSMFooter(synced);
            check(synced.mainEntity.animationFiles.keySet().equals(Set.of("main", "arm"))
                && synced.mainEntity.animationFiles.get("arm").animations.keySet()
                    .equals(Set.of("owned", "hold_mainhand:empty")), "OpenYSM retains the same local clips");
            var data = RawYsmModelAdapter.toLegacyModelData(synced, "copy", true);
            check(data.getWheelDeclarations().values().roamingFields.equals(List.of("owned", "rate")),
                "OpenYSM MAIN declaration follows the same filtered programs");
        }
        checkParsedFolder(dir);
    }

    // RawModelAssembler.java:256-272,471-478. Compare the scanner's structured filter with the
    // eager JSON contract on the same fresh directory, including an optional first-person set.
    private static void checkParsedFolder(Path dir) throws Exception {
        byte[] source = """
            {"author":"preserved","animations":{
              "parallel0":{"loop":true},
              "parallel1":{"loop":true,"particle_effects":{"0.5":{"effect":"spark"}}},
              "parallel2":{"loop":true,"anim_time_update":"q.anim_time + 1"},
              "parallel3":{"loop":true,"anim_speed":2},
              "parallel4":{"loop":true,"blend_weight":"4; math.sin(1)); 1"},
              "owned":{"custom":"kept","timeline":{"0.1":["v.a=1;","v.b=2;"]}}}}
            """.getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("fp.json"), source);
        var diagnostics = new ArrayList<Diagnostic>();
        RawYsmModel fresh;
        try (var reader = new YSMFolderDeserializer(dir)) {
            fresh = reader.deserialize();
            var files = fresh.mainEntity.animationFiles;
            var original = files.get("fp_arm").sourceJson;
            var inherited = files.get("extra");
            var borrowed = inherited.sourceJson;
            var unchanged = files.get("main").sourceJson;
            diagnostics.addAll(reader.diagnostics());
            DefaultAnimationProfile.filterParsedFolder(fresh, "scan", diagnostics::add);
            check(files.get("fp_arm").sourceJson == original && Arrays.equals(source, original)
                && files.get("main").sourceJson == unchanged, "scan keeps original mixed and untouched byte arrays");
            check(!files.containsKey("extra") && inherited.sourceJson == borrowed,
                "fully inherited set omitted without rewriting its source");
            check(files.get("fp_arm").animations.keySet()
                .equals(Set.of("parallel1", "parallel2", "parallel3", "parallel4", "owned")),
                "particle, custom clock, rate, edited and local clips stay in the structured set");
        }
        RawYsmModel eager;
        try (var reader = new YSMFolderDeserializer(dir)) {
            eager = OpenYsmFormat.importFolder(reader, CUSTOM, "scan");
            check(diagnostics.equals(reader.diagnostics()) && diagnostics.size() == 1
                && diagnostics.get(0).field().equals("fp.json#animation/parallel4/blend-weight"),
                "scan reports each recovered expression once under the original source path");
        }
        check(eager.properties.sha256.equals(fresh.properties.sha256)
            && eager.properties.stableModelId.equals(fresh.properties.stableModelId), "scan retains source identity");
        var expected = RawYsmModelAdapter.toLegacyModelData(eager, "scan").getAnimation();
        var actual = RawYsmModelAdapter.toLegacyFolderData(fresh, "scan").getAnimation();
        check(actual.keySet().equals(expected.keySet())
            && expected.entrySet().stream().allMatch(entry -> Arrays.equals(actual.get(entry.getKey()), entry.getValue())),
            "legacy fallback after structured filtering produces identical animation bytes");
        var output = new JsonParser().parse(new String(actual.get("fp_arm"), StandardCharsets.UTF_8)).getAsJsonObject();
        var retained = output.getAsJsonObject("animations");
        check(output.get("author").getAsString().equals("preserved") && !retained.has("parallel0")
            && retained.getAsJsonObject("parallel1").has("particle_effects")
            && retained.getAsJsonObject("parallel2").has("anim_time_update")
            && retained.getAsJsonObject("parallel3").has("anim_speed")
            && retained.getAsJsonObject("owned").has("custom"), "mixed output retains metadata and extensions");
        check(clips(RawYsmModelAdapter.toLegacyModelData(fresh, "scan").getAnimation().get("fp_arm")).has("parallel0"),
            "generic bridge preserves independently supplied source clips");

        var flat = DefaultAnimationProfile.filterLegacyAnimation("fp_arm", null, source);
        check(!clips(flat).has("parallel0") && clips(flat).has("parallel1") && clips(flat).has("parallel2"),
            "flat file reader still returns eagerly filtered mixed JSON");
        byte[] damaged = "{".getBytes(StandardCharsets.UTF_8);
        byte[] untouched = AUTHORED.getBytes(StandardCharsets.UTF_8);
        check(DefaultAnimationProfile.filterLegacyAnimation("arm", null, damaged) == damaged
            && DefaultAnimationProfile.filterLegacyAnimation("arm", null, untouched) == untouched,
            "flat reader returns original malformed and unmatched bytes");
    }

    private static void emptySlots(ModelData data) {
        check(data.getAnimation().keySet().equals(Set.copyOf(SLOTS)), "no injected optional animation sets");
        for (String slot : SLOTS) {
            check(Arrays.equals(data.getAnimation().get(slot), "{\"animations\":{}}".getBytes(StandardCharsets.UTF_8)),
                "empty legacy " + slot);
        }
    }

    private static String stableId(ModelData data) {
        return data.getWheelDeclarations().values().stableModelId;
    }

    private static void resolution(ModelData data, boolean borrowed) {
        var fallback = new Animation();
        var binder = new JsonAnimationBinder("arm", data.getAnimation().get("arm"), new MolangParser());
        try (var defaults = AnimationStore.eager(Map.of(CLIP, fallback));
            var store = AnimationStore.lazy(binder.names(), binder, defaults)) {
            var result = store.resolve(CLIP);
            check(result.animation() != null && result.cacheable() && result.fallback() == borrowed
                && (result.animation() == fallback) == borrowed, "hand loop provenance, fallback=" + borrowed);
            check(ModelOriginVersion.usesFileHandLoop(ModelOriginVersion.LEGACY, result.fallback()) == borrowed,
                "historical hand loops follow the actual source");
        }
    }

    private static ModelIndexCache index() {
        return new ModelIndexCache(CACHE_SERVER, "test", "server", "password");
    }

    private static void migrate(Source source, ModelData old, ModelData current) throws Exception {
        var previous = ModelCacheWriter.write(old);
        String id = old.getModelId();
        var cache = index();
        cache.record(source, id, previous, null);
        check(cache.save(), "persist old cache record");
        Path file = CACHE_SERVER.resolve(ModelIndexCache.INDEX_FILE_NAME);
        var json = ysmu.GSON.fromJson(Files.readString(file), JsonObject.class);
        json.addProperty("version", 4);
        Files.writeString(file, ysmu.GSON.toJson(json));
        cache.load();
        check(cache.hit(source, id).isEmpty(), "a v4 record cannot replay even when its fingerprint matches");
        var fresh = ModelCacheWriter.write(current);
        check(!previous.getMd5().equals(fresh.getMd5()), "the legacy container receives a distinct cache name");
        cache.record(source, id, fresh, null);
        check(cache.save(), "publish replacement");
        cache.load();
        check(cache.hit(source, id).isPresent(), "reuse a current record");
        Path retired = CACHE_SERVER.resolve(previous.getMd5());
        check(Files.isRegularFile(retired), "old cache survives until qualified maintenance");
        check(ModelIndexCache.pruneRetiredCaches(CACHE_SERVER, Map.of(), Map.of()) == 1
            && Files.notExists(retired) && Files.isRegularFile(CACHE_SERVER.resolve(fresh.getMd5())),
            "the v4 record retains ownership only for retirement");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }
}
