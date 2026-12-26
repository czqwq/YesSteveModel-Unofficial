package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.resource.LegacyInfo;
import com.fox.ysmu.model.resource.RawSoundFile;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.SupportedAudioProbe;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcModelExporter.Commit;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.upload.ModelFileValidator;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Independent folder inputs for RawModelAssembler.java:124-175,200-377 and ModelExporter.java:58-148.
 * Compares geometry via the unindexed fixture oracle, including each transformed position, UV and normal.
 */
public final class MxcExportCheck {

    private static final Path INPUT = Path.of("src/main/resources/assets/ysmu/builtin");
    private static final Path OUT = Path.of("tmp/mxc-export");
    private static final String BOY = "misc/3_default_boy";
    private static final String FOX = "wine_fox/01_taisho_maid";
    private static int checks;

    private MxcExportCheck() {}

    public static void main(String[] args) throws Exception {
        Files.createDirectories(OUT);
        byte[] generated = Files.readAllBytes(INPUT.resolve(BOY + "/textures/red.png"));
        realFolder(generated);
        legacyFolder(generated);
        Path folder = fixture();
        RawYsmModel raw = read(folder);
        checkDefaults(folder, raw);
        check(raw.projectiles.size() == 1 && raw.vehicles.size() == 1, "both replacement inputs parsed");
        check(raw.functionFiles.size() == 1 && raw.soundFiles.size() == 2, "independent common roots parsed");
        Path result = OUT.resolve("complete.mxc");
        var committed = MxcModelExporter.export(raw, generated, result, "raw export", Commit::run);
        check(committed.equals(result.toAbsolutePath().normalize()), "normalized output");
        byte[] bytes = Files.readAllBytes(committed);
        var source = new MxcContainer(bytes);
        var decoded = MxcModelReader.read(source);
        check(ModelFileValidator.validate(bytes).isValid(), "export accepted by model upload");
        check(source.currentSchema() && "Review/Full@1.2.3".equals(source.modelHash()), "named source identity");
        checkIdentity(bytes, source, decoded);
        checkIdentity(bytes, source, MxcModelReader.read(bytes.clone()));
        checkContentRevision(folder, source, generated);
        samePlayer(raw, decoded);
        checkMetadata(raw, decoded, source);
        checkTargets(raw, decoded, source);
        checkSounds(raw, decoded, source);
        checkReexport(result, source, bytes, generated);
        checkRejection(result, raw, bytes);
        System.out.println("MXC_EXPORT_RESULT pass=" + checks + " fail=0 bytes=" + bytes.length);
    }

    private static RawYsmModel read(Path folder) throws IOException {
        try (var reader = new YSMFolderDeserializer(folder)) {
            return reader.deserialize();
        }
    }

    private static void checkDefaults(Path folder, RawYsmModel raw) throws IOException {
        check(raw.properties.heightScale == 1.1f && raw.properties.widthScale == 0.9f,
            "main geometry and explicit manifest scale precedence");
        check(raw.languageFiles.get("en_us").data.keySet().equals(Set.of("options", "run")),
            "language maps accept only strings");
        Path manifest = folder.resolve("ysm.json");
        String original = Files.readString(manifest);
        var object = new JsonParser().parse(original).getAsJsonObject();
        object.getAsJsonObject("metadata").remove("license");
        try {
            Files.writeString(manifest, object.toString());
            check("All Rights Reserved".equals(read(folder).metadata.licenseType), "manifest default license");
        } finally {
            Files.writeString(manifest, original);
        }
        var legacy = new RawYsmModel();
        var info = new JsonObject();
        LegacyInfo.applyToRawModel(legacy, info);
        check("All Rights Reserved".equals(legacy.metadata.licenseType), "legacy default license");
        legacy = new RawYsmModel();
        info.addProperty("license", "");
        LegacyInfo.applyToRawModel(legacy, info);
        check(legacy.metadata.licenseType.isEmpty(), "explicit legacy empty license");
    }

    private static void realFolder(byte[] generated) throws IOException {
        // Exercise the codec independently of the command's policy that excludes builtin targets.
        var raw = read(INPUT.resolve("misc/4_default_controllers"));
        var result = MxcModelExporter.export(raw, generated, OUT.resolve("controllers.mxc"), null, Commit::run);
        var source = new MxcContainer(Files.readAllBytes(result));
        var player = MxcModelReader.read(source);
        var manifest = MixelMessage.read(source.payload("manifest"));
        check(source.modelHash().startsWith("hash:") && source.modelHash().equals(raw.properties.stableModelId),
            "hash identity survives export");
        check(manifest.message(3).integer(6) == 2 && !source.has("thumb-icon")
            && Arrays.equals(generated, player.previewImage), "generated thumbnail and absent icon");
        check(manifest.message(3).message(5).text(2).isEmpty(), "null extra normalized");
        check(source.blob(manifest.message(2).unsignedInteger(2)).length == 0, "empty common strings blob");
        samePlayer(raw, player);
        check(player.mainEntity.animationFiles.keySet().equals(raw.mainEntity.animationFiles.keySet()),
            "actual player animation sets");
        // Independently materialize default payloads from the actual folder. Every removed clip must
        // have a byte-identical fallback in the same domain and every overridden clip must survive.
        var fallback = read(INPUT.resolve("default"));
        checkInheritedReplacements(fallback, generated);
        var defaultWriter = new MxcProgramWriter(fallback.properties);
        var candidateWriter = new MxcProgramWriter(raw.properties);
        var defaults = new HashMap<String, byte[]>();
        for (var entry : fallback.mainEntity.animationFiles.entrySet()) {
            if (entry.getKey().equals("fp_arm")) continue;
            for (var clip : entry.getValue().animations.values()) {
                defaults.put(clip.name, defaultWriter.animation(clip, entry.getKey() + "#animation/" + clip.name).encode());
            }
        }
        int inherited = 0;
        for (var entry : raw.mainEntity.animationFiles.entrySet()) {
            var clips = player.mainEntity.animationFiles.get(entry.getKey()).animations;
            check(entry.getValue().animations.keySet().containsAll(clips.keySet()), "no invented clips in " + entry.getKey());
            for (var clip : entry.getValue().animations.values()) {
                var reread = clips.get(clip.name);
                byte[] candidate = candidateWriter.animation(clip, entry.getKey() + "#animation/" + clip.name).encode();
                if (!entry.getKey().equals("fp_arm") && Arrays.equals(candidate, defaults.get(clip.name))) {
                    check(reread == null, "inherited real clip " + clip.name);
                    inherited++;
                    continue;
                }
                check(reread != null, "retained override " + clip.name);
                check(Math.abs(reread.length - clip.length) < 0.0001f && reread.loopMode == clip.loopMode
                    && reread.boneAnimations.size() == clip.boneAnimations.size()
                    && reread.soundEffects.size() == clip.soundEffects.size(), "real clip " + clip.name);
            }
        }
        check(inherited > 0, "real folder uses builtin fallback");
        var original = raw.mainEntity.animationControllerFiles.get(0);
        var controllers = player.mainEntity.animationControllerFiles.get(0);
        check(controllers.name.equals(original.name)
            && controllers.controllers.keySet().equals(original.controllers.keySet()), "controller file stem and keys");
        for (var entry : original.controllers.entrySet()) {
            var reread = controllers.controllers.get(entry.getKey());
            check(reread.states.size() == entry.getValue().states.size()
                && reread.initialState.equals(entry.getValue().initialState), "controller " + entry.getKey());
        }
        check(player.metadata.authors.size() == 2 && player.languageFiles.keySet().equals(raw.languageFiles.keySet()),
            "real authors and localizations");
        check(player.properties.individualExtraPlayerUpdate == null
            && player.properties.individualShadowPlayerUpdate == null, "absent optional flags");
        check(player.properties.extraAnimationButtons.get(0).forms.get(0).defaultValue.equals("v.player_size"),
            "range read/write program");
    }

    private static void legacyFolder(byte[] generated) throws IOException {
        Path legacy = Files.createDirectories(OUT.resolve("legacy-input"));
        copy(legacy, BOY + "/models/main.json", "main.json");
        copy(legacy, BOY + "/models/arm.json", "arm.json");
        copy(legacy, BOY + "/textures/blue.png", "blue.png");
        var raw = read(legacy);
        var result = MxcModelExporter.export(raw, generated, OUT.resolve("legacy.mxc"), "", Commit::run);
        var source = new MxcContainer(Files.readAllBytes(result));
        var decoded = MxcModelReader.read(source);
        check(!MixelMessage.read(source.payload("manifest")).message(3).has(4)
            && !decoded.metadata.declared, "no invented metadata or license for a flat model without info.json");
        samePlayer(raw, decoded);
    }

    private static void samePlayer(RawYsmModel raw, RawYsmModel decoded) throws IOException {
        var before = raw.mainEntity;
        var after = decoded.mainEntity;
        check(Arrays.equals(PortReviewCheck.geometry(before.mainModel), PortReviewCheck.geometry(after.mainModel)),
            "main geometry");
        check(Arrays.equals(PortReviewCheck.geometry(before.armModel), PortReviewCheck.geometry(after.armModel)),
            "arm geometry");
        check(before.textures.keySet().equals(after.textures.keySet()), "player texture names");
        for (var entry : before.textures.entrySet()) {
            var source = entry.getValue();
            var target = after.textures.get(entry.getKey());
            check(Arrays.equals(source.data, target.data) && source.width == target.width
                && source.height == target.height && source.subTextures.size() == target.subTextures.size(),
                "player texture data " + entry.getKey());
            for (int i = 0; i < source.subTextures.size(); i++) {
                var component = source.subTextures.get(i);
                var actual = target.subTextures.get(i);
                check(component.specularType == actual.specularType && Arrays.equals(component.data, actual.data),
                    "PBR component " + i);
            }
        }
        check(decoded.properties.defaultTexture.equals(raw.properties.defaultTexture)
            && decoded.properties.isFree == raw.properties.isFree
            && decoded.properties.originVer.equals(raw.properties.originVer), "default texture and access");
    }

    private static void checkMetadata(RawYsmModel raw, RawYsmModel decoded, MxcContainer source) throws IOException {
        var info = MixelMessage.read(source.payload("manifest")).message(3);
        check(info.integer(6) == 1 && info.integer(7) == 1 && Arrays.equals(raw.previewImage, decoded.previewImage)
            && Arrays.equals(raw.iconImage, decoded.iconImage), "source thumbnail and icon take precedence");
        check(info.message(5).number(1) > 0 && "raw export".equals(info.message(5).text(2)), "export metadata");
        check(decoded.properties.hasRoamingDeclaration && decoded.properties.roamingFields.equals(
            List.of("body", "config", "gravity", "label", "shared")), "player MAIN excludes fp_arm and replacements");
        check(decoded.metadata.declared && decoded.metadata.name.equals(raw.metadata.name)
            && decoded.metadata.tips.equals(raw.metadata.tips)
            && decoded.metadata.licenseType.equals(raw.metadata.licenseType)
            && decoded.metadata.licenseDescription.equals(raw.metadata.licenseDescription)
            && decoded.metadata.links.equals(raw.metadata.links), "model metadata");
        var author = decoded.metadata.authors.get(0);
        var original = raw.metadata.authors.get(0);
        check(author.name.equals(original.name) && author.role.equals(original.role)
            && author.contacts.equals(original.contacts) && author.comment.equals(original.comment)
            && Arrays.equals(author.avatarImage.data, original.avatarImage.data), "author avatar and contact");
        var p = decoded.properties;
        check(Boolean.FALSE.equals(p.individualExtraPlayerUpdate) && Boolean.TRUE.equals(p.individualShadowPlayerUpdate),
            "optional player flags");
        check(p.heightScale == 1.1f && p.widthScale == 0.9f && p.renderLayersFirst && p.allCutout
            && p.guiNoLighting && p.mergeMultilineExpr && p.disablePreviewRotation
            && "idle".equals(p.previewAnimation), "model settings");
        check(p.extraAnimations.size() == 8 && p.extraAnimations.containsKey("extra7"), "default wheel");
        check(p.extraAnimationClassifies.get(0).extras.equals(raw.properties.extraAnimationClassifies.get(0).extras),
            "wheel category");
        var button = p.extraAnimationButtons.get(0);
        check(button.id.equals("options") && button.sound.equals("first") && button.forms.size() == 2,
            "wheel button and audio");
        check(button.forms.get(0).defaultValue.equals("v.roaming.config") && button.forms.get(0).max == 4,
            "config assignment");
        check(button.forms.get(1).defaultValue.isEmpty() && button.forms.get(1).labels.containsKey("run"),
            "action-only radio");
        check(p.backgroundImages.size() == 2 && Arrays.equals(p.backgroundImages.get(0).data, raw.iconImage)
            && Arrays.equals(p.backgroundImages.get(1).data, raw.previewImage), "GUI images distinct from named images");
        check(decoded.languageFiles.get("en_us").data.equals(raw.languageFiles.get("en_us").data), "language entries");
        check(decoded.functionFiles.containsKey("helper"), "function in common strings");
        check(Arrays.equals(decoded.mainEntity.physics.encode(), raw.mainEntity.physics.encode())
            && decoded.mainEntity.physics.sourceCount() == 1, "model physics binding and program");
    }

    // RawModelAssembler.java:350-365 and ModelRenderTargetLoader.java:481-500. An empty local animation
    // set must keep the original replacement descriptor, including the complete domain for later borrowing.
    private static void checkInheritedReplacements(RawYsmModel raw, byte[] generated) throws IOException {
        var result = MxcModelExporter.export(raw, generated, OUT.resolve("inherited.mxc"), null, Commit::run);
        var decoded = MxcModelReader.read(Files.readAllBytes(result));
        check(decoded.projectiles.size() == raw.projectiles.size() && decoded.vehicles.size() == raw.vehicles.size(),
            "inherited replacements retain their targets");
        var host = RawYsmModelAdapter.toLegacyModelData(decoded, "review_inherited", true);
        for (String kind : List.of("projectile", "vehicle")) {
            var targets = kind.equals("vehicle") ? decoded.vehicles : decoded.projectiles;
            for (var target : targets.values()) {
                check(target.animationFiles.isEmpty(), "default replacement clips omitted " + target.identifier);
                var domain = DefaultAnimationProfile.replacementDomain(kind, List.of(target.matchIds));
                for (String match : target.matchIds) {
                    check(domain.equals(host.getReplacementDomains().get(kind + "_" + match)),
                        "inherited replacement binding " + match);
                }
            }
        }
    }

    private static void checkTargets(RawYsmModel raw, RawYsmModel decoded, MxcContainer source) throws IOException {
        var targets = MixelMessage.read(source.payload("manifest")).messages(1);
        check(targets.size() == 3 && targets.get(0).text(1).equals("player"), "player first");
        for (int i = 1; i < 3; i++) {
            boolean arrow = i == 1;
            var target = targets.get(i);
            String key = arrow ? "projectile/0000" : "vehicle/0000";
            check(target.text(1).equals(key) && target.integer(2) == i + 2, "replacement kind and id " + key);
            var expected = (arrow ? raw.projectiles : raw.vehicles).values().iterator().next();
            var result = (arrow ? decoded.projectiles : decoded.vehicles).get(key);
            check(Arrays.equals(result.matchIds, expected.matchIds) && result.textures.keySet().equals(Set.of("default")),
                "matches and replacement texture " + key);
            check(Arrays.equals(PortReviewCheck.geometry(expected.model), PortReviewCheck.geometry(result.model)),
                "replacement geometry " + key);
            check(target.message(7).integer(1) == result.model.bones.size() && target.message(7).integer(2) > 0
                && target.message(7).integer(3) > 0, "geometry statistics " + key);
            var definition = MixelMessage.read(source.blob(target.unsignedInteger(4)));
            check(definition.messages(1).size() == 1 && definition.messages(1).get(0).text(1).equals("main")
                && !definition.has(4), "one geometry and no player physics " + key);
            check(target.texts(8).equals(arrow ? List.of("arrow", "config", "label", "shared")
                : List.of("config", "label", "shared", "vehicle")), "independent MAIN inventory " + key);
        }
        check(decoded.projectiles.get("projectile/0000").animationFiles.containsKey("main"), "projectile animation");
        check(decoded.vehicles.get("vehicle/0000").animationControllerFiles.get(0).name.equals("main"),
            "replacement controller key");
        var host = RawYsmModelAdapter.toLegacyModelData(decoded, "review_export");
        check(host.getModel().containsKey("projectile_arrow") && host.getModel().containsKey("vehicle_boat"),
            "replacement bindings on the 1.7 host");
        var arrowDomain = DefaultAnimationProfile.replacementDomain("projectile", List.of("arrow", "minecraft:arrow"));
        check(arrowDomain.equals(host.getReplacementDomains().get("projectile_arrow"))
            && arrowDomain.equals(host.getReplacementDomains().get("projectile_minecraft:arrow")),
            "MXC aliases share their original replacement domain");
    }

    private static void checkSounds(RawYsmModel raw, RawYsmModel decoded, MxcContainer source) throws IOException {
        var common = MixelMessage.read(source.payload("manifest")).message(2);
        var sounds = common.messages(1);
        check(sounds.size() == 2 && sounds.get(0).text(1).equals("first") && sounds.get(1).text(1).equals("second"),
            "ordered sound names");
        check(common.unsignedInteger(2) != 0 && MixelMessage.read(source.blob(common.unsignedInteger(2)))
            .messages(1).get(0).text(1).equals("helper"), "strings separate from sounds");
        RawSoundFile first = (RawSoundFile) decoded.soundFiles.get("first");
        RawSoundFile second = (RawSoundFile) decoded.soundFiles.get("second");
        check(first.chunks.equals(second.chunks) && !first.chunks.isEmpty() && Arrays.equals(first.data, second.data),
            "one normalized stream for duplicate assets");
        var original = SupportedAudioProbe.inspect(ByteBuffer.wrap(raw.soundFiles.get("first").data));
        var converted = SupportedAudioProbe.inspect(ByteBuffer.wrap(first.data));
        check(converted.playable() && converted.media().encoding() == SupportedAudioProbe.Encoding.OGG_OPUS
            && converted.media().frames() == original.media().frames(), "normalized Opus duration");
    }

    // AssetContainerReader.java:229-251 and ModelFileIdentityReader.java:56-58. The first 32 verified bytes
    // identify the representation. ModelCacheWriter.hashSourceFor takes its content from RawProperties.sha256.
    private static void checkIdentity(byte[] bytes, MxcContainer source, RawYsmModel decoded) throws IOException {
        int offset = source.chunkInfo("verification").offset();
        String revision = HexFormat.of().formatHex(bytes, offset, offset + 32);
        check(revision.equals(source.containerId()), "container id is the verified descriptor digest");
        check(revision.equals(decoded.properties.sha256), "sync cache input follows the exact container revision");
        check(source.modelHash().equals(decoded.properties.stableModelId), "author identity stays independent");
        var catalog = ConfigDeclarations.from(WheelDeclarations.from(decoded.properties).values());
        check(catalog.sha256.equals(revision) && catalog.stableModelId.equals(source.modelHash()),
            "catalog keeps the same id and revision for the export service");
    }

    private static void checkContentRevision(Path folder, MxcContainer source, byte[] generated) throws IOException {
        Path animation = folder.resolve("body.animation.json");
        String original = Files.readString(animation);
        RawYsmModel changed;
        try {
            Files.writeString(animation, original.replace("[1,2,3]", "[4,5,6]"));
            changed = read(folder);
        } finally {
            Files.writeString(animation, original);
        }
        Path revision = OUT.resolve("content-revision.mxc");
        MxcModelExporter.export(changed, generated, revision, "raw export", Commit::run);
        byte[] bytes = Files.readAllBytes(revision);
        var current = new MxcContainer(bytes);
        var decoded = MxcModelReader.read(bytes);
        checkIdentity(bytes, current, decoded);
        check(source.modelHash().equals(current.modelHash()), "different animation retains the declared model id");
        var before = MixelMessage.read(source.payload("manifest")).messages(1).get(0);
        var after = MixelMessage.read(current.payload("manifest")).messages(1).get(0);
        check(!Arrays.equals(source.blob(before.unsignedInteger(4)), current.blob(after.unsignedInteger(4))),
            "changed animation really changes the player definition");
        check(!source.containerId().equals(current.containerId()), "same-id model changes invalidate the cache");
    }

    private static void checkReexport(Path path, MxcContainer source, byte[] input, byte[] generated) throws IOException {
        Path result = OUT.resolve("reexport.mxc");
        MxcModelExporter.exportContainer(input, generated, result, "repack", Commit::run);
        byte[] bytes = Files.readAllBytes(result);
        var copy = new MxcContainer(bytes);
        var decoded = MxcModelReader.read(bytes);
        checkIdentity(bytes, copy, decoded);
        check(!source.containerId().equals(copy.containerId()), "new export extra invalidates the cache");
        check(Arrays.equals(input, Files.readAllBytes(path)), "re-export leaves the original source untouched");
        var info = MixelMessage.read(copy.payload("manifest")).message(3);
        check(info.message(5).text(2).equals("repack") && copy.modelHash().equals(source.modelHash()),
            "new extra, same identity");
        check(copy.chunks().size() == source.chunks().size(), "all stored media copied");
        for (var original : source.chunks()) {
            if (Set.of("manifest", "verification").contains(original.name())) continue;
            var current = copy.chunkInfo(original.name());
            check(original.encoding().equals(current.encoding()) && original.decoded() == current.decoded()
                && original.flags() == current.flags() && original.alignmentShift() == current.alignmentShift()
                && Arrays.equals(original.hash(), current.hash())
                && Arrays.equals(source.storedVerified(original), copy.storedVerified(current)),
                "stored bytes " + original.name());
        }
        reject(() -> MxcModelExporter.exportContainer(path, generated, path, "", Commit::run), "overwriting source");
        MxcModelExporter.exportContainer(path, null, result, "path", Commit::run);
        check("path".equals(MixelMessage.read(new MxcContainer(Files.readAllBytes(result)).payload("manifest"))
            .message(3).message(5).text(2)), "path overload and atomic replacement");
    }

    private static void checkRejection(Path path, RawYsmModel raw, byte[] original) throws IOException {
        var corrupt = original.clone();
        corrupt[corrupt.length - 1] ^= 0x40;
        reject(() -> MxcModelExporter.exportContainer(corrupt, null, path, "", Commit::run), "damaged stored sound");
        reject(() -> MxcModelExporter.exportContainer(original, null, path, "", ignored -> {
            throw new IOException("superseded");
        }), "stale catalog");
        reject(() -> MxcModelExporter.exportContainer(original, null, path, "", ignored -> {}), "missing commit");
        var texture = raw.mainEntity.textures.values().iterator().next();
        byte[] image = texture.data;
        texture.data = Arrays.copyOf(image, 33);
        reject(() -> MxcModelExporter.export(raw, null, path, "", Commit::run), "truncated PNG texture");
        texture.data = image;
        texture.width++;
        reject(() -> MxcModelExporter.export(raw, null, path, "", Commit::run), "image dimensions mismatch");
        texture.width--;
        byte[] icon = raw.iconImage;
        raw.iconImage = Arrays.copyOf(icon, 33);
        reject(() -> MxcModelExporter.export(raw, null, path, "", Commit::run), "truncated optional raw icon");
        raw.iconImage = icon;
        raw.previewImage = null;
        reject(() -> MxcModelExporter.export(raw, null, path, "", Commit::run), "missing generated thumbnail");
        reject(() -> MxcModelExporter.export(raw, new byte[16], path, "", Commit::run), "invalid image");
        reject(() -> MxcModelExporter.export(MxcModelReader.read(original), null, path, "", Commit::run),
            "raw path must not reinterpret a binary source");
        check(Arrays.equals(original, Files.readAllBytes(path)), "existing output preserved");
        try (var stream = Files.list(OUT)) {
            check(stream.noneMatch(file -> file.getFileName().toString().contains(".tmp-")), "temporary cleanup");
        }
    }

    private static Path fixture() throws IOException {
        Path folder = Files.createDirectories(OUT.resolve("input"));
        for (var dir : List.of("sounds", "functions", "lang")) Files.createDirectories(folder.resolve(dir));
        copy(folder, BOY + "/models/main.json", "main.json");
        Path main = folder.resolve("main.json");
        var geometry = new JsonParser().parse(Files.readString(main)).getAsJsonObject();
        var description = geometry.getAsJsonArray("minecraft:geometry").get(0).getAsJsonObject()
            .getAsJsonObject("description");
        description.addProperty("ysm_height_scale", 1.1);
        description.addProperty("ysm_width_scale", 1.2);
        Files.writeString(main, geometry.toString());
        copy(folder, BOY + "/models/arm.json", "arm.json");
        copy(folder, BOY + "/textures/blue.png", "blue.png");
        copy(folder, BOY + "/textures/red.png", "red.png");
        copy(folder, FOX + "/models/arrow.json", "arrow.json");
        copy(folder, FOX + "/models/boat.json", "boat.json");
        copy(folder, "wine_fox/14_momo/sounds/fly_on.ogg", "sounds/first.ogg");
        copy(folder, "wine_fox/14_momo/sounds/fly_on.ogg", "sounds/second.ogg");
        Files.writeString(folder.resolve("lang/en_us.json"), """
            {"options":"Options","run":"Run","number":42,"flag":true,"nested":{"ignore":1},"array":[],"none":null}
            """);
        Files.writeString(folder.resolve("functions/helper.molang"), "return v.roaming.shared;");
        Files.writeString(folder.resolve("physics.json"), """
            {"gravity":[0,"v.roaming.gravity",0]}
            """);
        for (var name : List.of("body", "hand", "arrow")) {
            Files.writeString(folder.resolve(name + ".animation.json"), """
                {"animations":{"idle":{"animation_length":1,"loop":true,"blend_weight":"v.roaming.%s",
                    "bones":{"Root":{"position":[1,2,3]}}}}}
                """.formatted(name));
        }
        Files.writeString(folder.resolve("vehicle.controller.json"), """
            {"animation_controllers":{"vehicle.main":{"initial_state":"idle","states":{
              "idle":{"animations":[{"idle":"v.roaming.vehicle"}]}}}}}
            """);
        Files.writeString(folder.resolve("ysm.json"), """
            {
              "spec":2,"owner":"Review","name":"Full","version":"1.2.3",
              "metadata":{"name":"Round trip","tips":"Export review","license":{"type":"CC0","desc":"test"},
                "authors":[{"name":"A","role":"test","comment":"sample","avatar":"blue.png","contact":{"key":"val"}}],
                "link":{"one":"two"}},
              "properties":{"height_scale":0.7,"width_scale":0.9,"default_texture":"red","preview_animation":"idle",
                "disable_preview_rotation":true,"render_layers_first":true,"force_culling":true,"gui_no_lighting":true,
                "merge_multiline_expr":true,"individual_extra_player_update":false,"individual_shadow_player_update":true,
                "thumbnail":"blue.png","icon":"red.png","gui_foreground":"red.png","gui_background":"blue.png",
                "extra_animation_classify":[{"id":"category","extra_animation":{"extra0":"options"}}],
                "extra_animation_buttons":[{"id":"options","name":"Options","sound":"first","config_forms":[
                  {"type":"range","value":"v.roaming.config","min":1,"max":4,"step":0.5},
                  {"type":"radio","labels":{"run":"v.roaming.label=1;"}}]}]},
              "files":{"player":{"model":{"main":"main.json","arm":"arm.json"},"physics":"physics.json",
                "texture":[{"uv":"blue.png","normal":"red.png","specular":"blue.png"},"red.png"],
                "animation":{"main":"body.animation.json","fp_arm":"hand.animation.json"}},
                "projectiles":[{"model":"arrow.json","texture":"red.png","match":["arrow","minecraft:arrow"],
                  "animation":"arrow.animation.json"}],
                "vehicles":[{"model":"boat.json","texture":"blue.png","match":["boat"],
                  "controller":"vehicle.controller.json"}]}
            }
            """);
        return folder;
    }

    private static void copy(Path folder, String source, String name) throws IOException {
        Files.copy(INPUT.resolve(source), folder.resolve(name), StandardCopyOption.REPLACE_EXISTING);
    }

    @FunctionalInterface
    private interface Operation {
        void run() throws IOException;
    }

    private static void reject(Operation operation, String message) throws IOException {
        try {
            operation.run();
        } catch (IOException expected) {
            checks++;
            return;
        }
        throw new AssertionError("Expected rejection of " + message);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }
}
