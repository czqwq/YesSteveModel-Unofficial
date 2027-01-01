package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.fox.ysmu.expression.frontend.MolangFrontend.SourceMode;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.RawSoundFile;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.model.resource.mxc.MxcPresentation.Kind;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawProperties;

/** Prefix-only plans and actual reads of a self-contained two-skin, three-target, two-chunk Opus fixture. */
public final class RenderTargetChunkPlanCheck {

    private static final String MODEL = "Alice/Target@1.0.0";
    private static final String ARROW = "projectile/0000";
    private static final String BOAT = "vehicle/0000";
    private static final List<String> RED = List.of("blob-10", "blob-2", "blob-3", "blob-4", "blob-6", "blob-9");
    private static final List<String> RUNTIME = List.of("blob-1", "blob-10", "blob-11", "blob-2", "blob-3", "blob-4",
        "blob-4294967295", "blob-6", "blob-7", "blob-8", "blob-9");
    private static final List<String> ALL = List.of("blob-1", "blob-10", "blob-11", "blob-12", "blob-2", "blob-3",
        "blob-4", "blob-4294967295", "blob-5", "blob-6", "blob-7", "blob-8", "blob-9", "thumb-button", "thumb-icon");
    private static int passed;

    public static void main(String[] args) throws Exception {
        var source = fixture(Variant.VALID);
        planning(source);
        catalog();
        targets(source);
        runtime(source);
        replacements();
        presentation(source);
        sharedManifest(source);
        admission(source);
        managed();
        conflicts();
        System.out.println("MXC_TARGET_PLAN_RESULT pass=" + passed + " fail=0");
    }

    private static void planning(MxcContainer source) throws Exception {
        var view = prefix(source, chunk -> {
            throw new AssertionError("Planning acquired " + chunk.name());
        });
        check(names(RenderTargetChunkPlan.chunks(view, "player", null)).equals(RED), "default skin sorted plan");
        check(names(RenderTargetChunkPlan.runtimeChunks(view)).equals(RUNTIME), "runtime plan from manifest alone");
        check(names(RenderTargetChunkPlan.publicationChunks(view)).equals(ALL), "only complete publication assets");
        check(ModelManifestLookup.chooseTexture(view, "player", "   ").equals("red"), "blank uses declared default");
        check(ModelManifestLookup.chooseTexture(view, "player", "blue").equals("blue"), "explicit name wins");
        check(ModelManifestLookup.chooseTexture(view, ARROW, null).equals("wood"), "target-local first texture");
        check(names(RenderTargetChunkPlan.chunks(view, "player", "blue")).equals(
            List.of("blob-1", "blob-10", "blob-6", "blob-9")), "shared UV and normal deduplicate");
        check(names(RenderTargetChunkPlan.chunks(view, BOAT, null)).equals(
            List.of("blob-10", "blob-4294967295", "blob-8", "blob-9")), "unsigned texture id");
        invalidSelection(() -> RenderTargetChunkPlan.chunks(view, "player", "Red"));
        invalidSelection(() -> MxcModelReader.readTarget(view, "player", "red.png"));
        invalidSelection(() -> MxcModelReader.readTarget(view, "unknown", null));
        check(MxcModelReader.readSound(view, "unknown") == null, "unknown sound has no playback source");
    }

    // RemoteCatalogActivation.java:104-118,249-255. The local publication address need not be the
    // stable manifest identity. A successful metadata read must not consume any later target data.
    private static void catalog() throws Exception {
        var source = fixture(Variant.CATALOG);
        var reads = new ArrayList<String>();
        var metadata = prefix(source, chunk -> {
            reads.add(chunk.name());
            return source.storedVerified(chunk);
        });
        var raw = MxcModelReader.readCatalog(metadata);
        var skins = List.of("blue.png", "red.png");
        var row = RawYsmModelAdapter.toCatalogModelData(raw, "server/path", Type.YSM, skins);
        check(reads.isEmpty() && !RawYsmModelAdapter.isBridgeable(raw) && raw.mainEntity.mainModel == null
            && raw.mainEntity.armModel == null && raw.mainEntity.textures.isEmpty() && raw.functionFiles.isEmpty()
            && raw.soundFiles.isEmpty() && raw.previewImage == null && raw.iconImage == null
            && raw.properties.backgroundImages.isEmpty() && raw.metadata.authors.stream().allMatch(a -> a.avatarImage == null),
            "catalog has no target, string, sound, thumbnail, GUI or avatar payload");
        check(row.getModelId().equals("server/path") && row.getInfo().getType() == Type.YSM
            && List.copyOf(row.getPlayerTextureNames()).equals(skins)
            && row.getTexture().values().stream().allMatch(bytes -> bytes.length == 0)
            && row.getInfo().getDeclaredDefaultTexture().equals("red.png"), "published address, type and skin keys");
        check(row.getModel().isEmpty() && row.getPreParsedGeometry().isEmpty() && row.getAnimation().isEmpty()
            && row.getPreParsedAnimations().isEmpty() && row.getPbrComponents().isEmpty() && row.getGuiImages().isEmpty()
            && row.getPlayerPhysics() == null, "catalog cannot stand in for the render payload");
        var declarations = row.getWheelDeclarations().values();
        var details = declarations.catalogInfo;
        check(MODEL.equals(declarations.stableModelId) && declarations.sha256.equals(source.containerId())
            && declarations.hasRoamingDeclaration && declarations.roamingFields.equals(List.of("config")),
            "catalog preserves both identities and the player roaming declaration");
        check(raw.metadata.declared && details.getName().equals("Example") && details.getTips().equals("Hint")
            && details.getLicense().equals("CC0") && raw.metadata.licenseDescription.equals("License text")
            && row.getLinks().equals(Map.of("home", "example")) && row.getPreviewAnimation().equals("greet")
            && row.isDisablePreviewRotation(), "information, links and preview declarations");
        var author = raw.metadata.authors.get(0);
        check(Arrays.equals(details.getAuthors(), new String[] { "author", "no avatar", "second avatar" })
            && author.role.equals("artist") && author.comment.equals("comment")
            && author.contacts.equals(Map.of("contact", "name")), "flat and structured authors in source order");
        check(row.getLanguageFiles().equals(Map.of("en_us", Map.of("name", "Example"), "zh_cn", Map.of("name", "示例")))
            && raw.properties.isFree && raw.properties.heightScale == 1.25f && raw.properties.renderLayersFirst
            && Boolean.FALSE.equals(raw.properties.individualExtraPlayerUpdate)
            && raw.properties.individualShadowPlayerUpdate == null, "localized names and player settings");
        var button = declarations.buttons.get(0);
        check(declarations.animations.equals(Map.of("wave", "#options"))
            && declarations.classifies.get(0).extras.equals(Map.of("wave", "Wave"))
            && button.id.equals("options") && button.sound.equals("voice")
            && button.forms.get(0).defaultValue.equals("v.roaming.config") && button.forms.get(0).max == 4,
            "wheel and form declarations from the manifest");
        var alias = RawYsmModelAdapter.toCatalogModelData(raw, "alias", Type.FOLDER, List.of("blue.png"));
        check(alias.getModelId().equals("alias") && alias.getInfo().getType() == Type.FOLDER
            && alias.getInfo().getDeclaredDefaultTexture().isEmpty() && alias.getTexture().size() == 1
            && row.getTexture().size() == 2, "alias cannot add a skin outside its publication");
        raw.metadata.links.clear();
        raw.languageFiles.get("en_us").data.clear();
        raw.properties.extraAnimations.clear();
        var runtime = MxcModelReader.readRuntime(metadata);
        var complete = RawYsmModelAdapter.toLegacyModelData(runtime, "server/path", true);
        check(reads.stream().sorted().toList().equals(RUNTIME) && !complete.getPreParsedGeometry().isEmpty()
            && complete.getTexture().get("red.png").length > 0 && row.getTexture().get("red.png").length == 0,
            "later runtime reads every target payload and does not mutate catalog placeholders");
        check(row.getLinks().equals(complete.getLinks()) && row.getLanguageFiles().equals(complete.getLanguageFiles())
            && row.getPreviewAnimation().equals(complete.getPreviewAnimation())
            && row.isDisablePreviewRotation() == complete.isDisablePreviewRotation()
            && row.getInfo().getDeclaredDefaultTexture().equals(complete.getInfo().getDeclaredDefaultTexture())
            && row.getPlayerTextureNames().equals(complete.getPlayerTextureNames())
            && row.getWheelDeclarations().values().animations.equals(complete.getWheelDeclarations().values().animations)
            && declarations.roamingFields.equals(complete.getWheelDeclarations().values().roamingFields),
            "catalog metadata is detached and agrees with the subsequent real model");
        MxcChunkSource unused = chunk -> { throw new AssertionError("Catalog fetched " + chunk.name()); };
        for (var variant : List.of(Variant.ABSENT_DEFAULT, Variant.UNKNOWN_DEFAULT, Variant.EXPLICIT_DEFAULT)) {
            var container = fixture(variant);
            var fallback = MxcModelReader.readCatalog(prefix(container, unused));
            var choices = List.of("blue.png", "red.png", "default.png");
            var expected = variant == Variant.EXPLICIT_DEFAULT ? "default.png" : "blue.png";
            check(RawYsmModelAdapter.toCatalogModelData(fallback, "fallback", Type.YSM, choices).getInfo()
                .getDeclaredDefaultTexture().equals(expected), "catalog skin for " + variant);
            var loaded = RawYsmModelAdapter.toLegacyModelData(replacementSkins(container, variant), "fallback", true);
            check(loaded.getInfo().getDeclaredDefaultTexture().equals(expected), "runtime skin for " + variant);
            var arrow = loaded.getPreParsedGeometry().get("projectile_minecraft:arrow").getMinecraftGeometry()[0];
            var replacement = variant == Variant.EXPLICIT_DEFAULT ? "default.png" : "wood.png";
            check(arrow.getProperties().getDefaultTexture().equals(replacement)
                && replacement.equals(ModelManifestLookup.chooseTexture(container, ARROW, null) + ".png"),
                "replacement selects against its own ordered names for " + variant);
        }
        var omitted = MxcModelReader.readCatalog(prefix(fixture(Variant.NO_PRESENTATION), unused));
        var empty = RawYsmModelAdapter.toCatalogModelData(omitted, "omitted", Type.UNKNOWN, List.of());
        check(!omitted.metadata.declared && omitted.metadata.authors.isEmpty() && omitted.languageFiles.isEmpty()
            && omitted.properties.previewAnimation.isEmpty() && empty.getWheelDeclarations().values().catalogInfo == null
            && empty.getInfo().getDeclaredDefaultTexture().isEmpty() && empty.getTexture().isEmpty(),
            "absent optional catalog metadata stays absent");
        var damaged = fixture(Variant.BAD_TAIL);
        MxcModelReader.readCatalog(prefix(damaged, unused));
        invalidContent(() -> MxcModelReader.readRuntime(damaged));
        var mismatch = fixture(Variant.ROAMING_MISMATCH);
        check(MxcModelReader.readCatalog(prefix(mismatch, unused)).properties.roamingFields.equals(List.of("other")),
            "catalog can see a declaration without reading the target's programs");
        invalidContent(() -> MxcModelReader.readRuntime(mismatch));
        invalidContent(() -> MxcModelReader.readCatalog(prefix(fixture(Variant.UNDECLARED_ICON), unused)));
    }

    private static void runtime(MxcContainer source) throws Exception {
        var reads = new ArrayList<String>();
        var runtime = prefix(source, chunk -> {
            if (!RUNTIME.contains(chunk.name())) throw new AssertionError("Unexpected runtime read " + chunk.name());
            reads.add(chunk.name());
            return source.storedVerified(chunk);
        });
        var raw = MxcModelReader.readRuntime(runtime);
        check(reads.stream().sorted().toList().equals(RUNTIME), "runtime reads exactly the runtime plan");
        check(raw.previewImage == null && raw.iconImage == null && raw.properties.backgroundImages.isEmpty()
            && raw.metadata.authors.stream().noneMatch(author -> author.avatarImage != null),
            "runtime leaves presentation media to their selectors");
        check(raw.metadata.authors.size() == 3 && raw.metadata.authors.get(2).name.equals("second avatar")
            && raw.properties.stableModelId.equals(MODEL), "original authors and model identity retained");
        check(raw.mainEntity.textures.keySet().equals(Set.of("blue", "red"))
            && raw.mainEntity.textures.get("blue").data[0] == 1
            && raw.mainEntity.textures.get("red").subTextures.size() == 2
            && raw.vehicles.containsKey(BOAT) && raw.projectiles.containsKey(ARROW),
            "all targets and skins including one shared with the background");
        check(raw.mainEntity.animationFiles.get("main").animations.containsKey("idle")
            && raw.mainEntity.animationFiles.get("fp_arm").animations.containsKey("grip")
            && raw.functionFiles.containsKey("hello"), "both animation domains and common program");
        check(raw.soundFiles.size() == 2 && Arrays.equals(raw.soundFiles.get("voice").data,
            MxcModelReader.readSound(source, "voice").data), "all sound aliases and complete audio tails");
        check(raw.soundFiles.get("voice") == raw.soundFiles.get("alias"), "one complete stream for both names");
        var again = MxcModelReader.readRuntime(runtime);
        check(again.soundFiles.get("voice") == again.soundFiles.get("alias")
            && again.soundFiles.get("voice").data != raw.soundFiles.get("voice").data,
            "a later projection owns a fresh complete stream");
        var split = MxcModelReader.readRuntime(fixture(Variant.DISTINCT_TAIL));
        var voice = (RawSoundFile) split.soundFiles.get("voice");
        var alias = (RawSoundFile) split.soundFiles.get("alias");
        check(Arrays.equals(voice.data, alias.data) && !voice.chunks.equals(alias.chunks),
            "equal bytes with different tail locators retain distinct chunk identities");
        check(MxcPresentation.read(runtime, Kind.GUI_BACKGROUND, 0).data[0] == 1 && reads.size() == RUNTIME.size(),
            "shared presentation reuses verified skin bytes");
        invalidContent(() -> MxcModelReader.readRuntime(fixture(Variant.BAD_TAIL)));
    }

    // AnimatableEntity.java:767-769 and RenderTargetChunkPlan.java:19-35. Exercise a different
    // texture set on each replacement. The boat can still need the discarded arrow's normal.
    private static RawYsmModel replacementSkins(MxcContainer source, Variant variant) throws IOException {
        boolean explicit = variant == Variant.EXPLICIT_DEFAULT;
        var expected = new ArrayList<>(RUNTIME);
        if (explicit) {
            expected.remove("blob-4294967295");
            expected.addAll(List.of("blob-14", "blob-16", "blob-17", "blob-18", "blob-19"));
        } else {
            expected.addAll(List.of("blob-13", "blob-14", "blob-15"));
        }
        expected.sort(null);
        var reads = new ArrayList<String>();
        var metadata = prefix(source, chunk -> {
            reads.add(chunk.name());
            return source.storedVerified(chunk);
        });
        check(names(RenderTargetChunkPlan.runtimeChunks(metadata)).equals(expected) && reads.isEmpty(),
            "runtime chooses each replacement before requesting any payload for " + variant);
        var raw = MxcModelReader.readRuntime(metadata);
        var arrow = raw.projectiles.get(ARROW).textures;
        var boat = raw.vehicles.get(BOAT).textures;
        check(reads.stream().sorted().toList().equals(expected)
            && raw.mainEntity.textures.keySet().equals(Set.of("blue", "red", "default"))
            && arrow.keySet().equals(Set.of(explicit ? "default" : "wood"))
            && boat.keySet().equals(Set.of(explicit ? "default" : "oak")), "exact runtime read for " + variant);
        var skin = arrow.values().iterator().next();
        int uv = explicit ? 16 : 13;
        check(skin.data[0] == uv && skin.subTextures.size() == 2 && skin.subTextures.get(0).data[0] == uv + 1
            && skin.subTextures.get(1).data[0] == uv + 2, "replacement UV, normal and specular for " + variant);
        if (explicit) {
            var selected = boat.get("default");
            check(selected.data[0] == 19 && selected.subTextures.get(0).data[0] == 14
                && selected.subTextures.get(1).data[0] == 4, "shared images retained by another selected skin");
        }
        return raw;
    }

    private static void replacements() throws IOException {
        for (var variant : List.of(Variant.EMPTY_SUB_TARGET, Variant.UNMATCHED_SUB_TARGET)) {
            var source = fixture(variant);
            boolean noArrow = variant == Variant.EMPTY_SUB_TARGET;
            var expected = new ArrayList<>(RUNTIME);
            expected.remove(noArrow ? "blob-7" : "blob-8");
            if (!noArrow) expected.remove("blob-4294967295");
            var reads = new ArrayList<String>();
            var metadata = prefix(source, chunk -> {
                reads.add(chunk.name());
                return source.storedVerified(chunk);
            });
            var catalog = MxcModelReader.readCatalog(metadata);
            check(names(RenderTargetChunkPlan.runtimeChunks(metadata)).equals(expected) && reads.isEmpty(),
                "ineligible replacement excluded from the plan for " + variant);
            var runtime = MxcModelReader.readRuntime(metadata);
            check(reads.stream().sorted().toList().equals(expected) && runtime.projectiles.isEmpty() == noArrow
                && runtime.vehicles.isEmpty() != noArrow
                && runtime.projectiles.keySet().equals(catalog.projectiles.keySet())
                && runtime.vehicles.keySet().equals(catalog.vehicles.keySet()),
                "catalog and runtime agree for " + variant);
            var full = MxcModelReader.readManaged(metadata);
            check(full.projectiles.containsKey(ARROW) && full.vehicles.containsKey(BOAT)
                && reads.stream().sorted().toList().equals(ALL), "full publication retains both targets for " + variant);
        }

        var source = fixture(Variant.EXPLICIT_DEFAULT);
        var alternate = MxcModelReader.readTarget(source, ARROW, "blue");
        check(alternate.projectiles.get(ARROW).textures.get("blue").data[0] == 20,
            "explicit single-target requests can still select an alternate");
        var publication = names(RenderTargetChunkPlan.publicationChunks(source));
        var complete = MxcModelReader.read(source);
        check(publication.containsAll(List.of("blob-13", "blob-15", "blob-20", "blob-4294967295"))
            && complete.projectiles.get(ARROW).textures.size() == 3 && complete.vehicles.get(BOAT).textures.size() == 2,
            "complete reader and publication plan retain every alternate");
        var damaged = prefix(source, chunk -> {
            byte[] data = source.storedVerified(chunk);
            if (chunk.name().equals("blob-20")) data[0] ^= 1;
            return data;
        });
        check(MxcModelReader.readRuntime(damaged).projectiles.get(ARROW).textures.containsKey("default"),
            "corrupt alternate cannot break the selected skin");
        invalidContent(() -> MxcModelReader.readTarget(damaged, ARROW, "blue"));
        invalidContent(() -> MxcModelReader.readManaged(damaged));
        invalidContent(() -> MxcModelReader.read(damaged));
    }

    private static void presentation(MxcContainer source) throws Exception {
        var metadata = prefix(source, chunk -> {
            throw new AssertionError("Presentation lookup read " + chunk.name());
        });
        var declared = Set.of("thumb-icon", "blob-1", "blob-5", "blob-12");
        check(MxcPresentation.declarations(metadata).equals(declared), "exact presentation names");
        for (var chunk : metadata.chunks()) {
            check(MxcPresentation.declared(metadata, chunk.name()) == declared.contains(chunk.name()),
                "ICON membership for " + chunk.name());
        }
        check(!MxcPresentation.declared(metadata, "blob-01") && !MxcPresentation.declared(metadata, "thumb-button")
            && !MxcPresentation.declared(metadata, null), "no aliases, preview or null names");
        check(MxcPresentation.find(metadata, Kind.MODEL_ICON, 0).name().equals("thumb-icon")
            && MxcPresentation.find(metadata, Kind.GUI_FOREGROUND, 0).name().equals("blob-5")
            && MxcPresentation.find(metadata, Kind.GUI_BACKGROUND, 0).name().equals("blob-1"), "presentation lookups");
        check(MxcPresentation.find(metadata, Kind.AUTHOR_AVATAR, 0).name().equals("blob-12")
            && MxcPresentation.find(metadata, Kind.AUTHOR_AVATAR, 1) == null
            && MxcPresentation.find(metadata, Kind.AUTHOR_AVATAR, 2).name().equals("blob-12")
            && MxcPresentation.find(metadata, Kind.AUTHOR_AVATAR, 3) == null, "unfiltered author indices");
        invalidSelection(() -> MxcPresentation.find(metadata, Kind.GUI_FOREGROUND, 1));
        invalidSelection(() -> MxcPresentation.find(metadata, Kind.AUTHOR_AVATAR, -1));
        invalidContent(() -> MxcPresentation.read(metadata, Kind.AUTHOR_AVATAR, 1));
        var reads = new ArrayList<String>();
        var prepared = prefix(source, chunk -> {
            reads.add(chunk.name());
            return source.storedVerified(chunk);
        });
        var avatar = MxcPresentation.read(prepared, Kind.AUTHOR_AVATAR, 0);
        check(avatar.name.equals("author") && avatar.format == -1 && avatar.data[0] == 12
            && reads.equals(List.of("blob-12")), "one independently acquired avatar");
        var foreground = MxcPresentation.read(prepared, Kind.GUI_FOREGROUND, 0);
        var shared = MxcPresentation.read(prepared, Kind.AUTHOR_AVATAR, 2);
        check(foreground.name.equals("gui_foreground") && foreground.data[0] == 5 && shared.name.equals("second avatar")
            && Arrays.equals(avatar.data, shared.data) && reads.equals(List.of("blob-12", "blob-5")),
            "shared declarations retain distinct labels");
        var icon = MxcPresentation.read(prepared, Kind.MODEL_ICON, 0);
        check(icon.width == 1 && icon.height == 1 && ModelImageConverter.presentationPng(icon).length > 8
            && reads.equals(List.of("blob-12", "blob-5", "thumb-icon")), "named icon decodes independently");
        var absent = fixture(Variant.NO_PRESENTATION);
        check(MxcPresentation.declarations(absent).isEmpty(), "unused image blobs grant no presentation access");
        for (Kind kind : Kind.values()) {
            check(MxcPresentation.find(absent, kind, 0) == null, "missing " + kind);
            invalidContent(() -> MxcPresentation.read(absent, kind, 0));
        }
        var noIconSource = fixture(Variant.UNDECLARED_ICON);
        invalidContent(() -> MxcPresentation.declared(noIconSource, "thumb-icon"));
        var conflictingAvatar = fixture(Variant.AVATAR_ROLE_CONFLICT);
        invalidContent(() -> MxcPresentation.declarations(conflictingAvatar));
        invalidContent(() -> MxcPresentation.find(conflictingAvatar, Kind.AUTHOR_AVATAR, 0));
        var damaged = prefix(source, chunk -> {
            byte[] data = source.storedVerified(chunk);
            data[0] ^= 1;
            return data;
        });
        invalidContent(() -> MxcPresentation.read(damaged, Kind.GUI_FOREGROUND, 0));
        invalidContent(() -> MxcPresentation.read(damaged, Kind.MODEL_ICON, 0));
    }

    private static void sharedManifest(MxcContainer source) throws Exception {
        var metadata = prefix(source, chunk -> {
            throw new AssertionError("Shared lookup retained a chunk reader for " + chunk.name());
        });
        var avatar = source.chunkInfo("blob-12");
        var prepared = Map.of(avatar.name(), MxcContainer.verifyStored(avatar, source.storedVerified(avatar)));
        var single = metadata.withVerified(prepared);
        var empty = single.withVerified(Map.of());
        invalidContent(() -> empty.blob(12));
        invalidContent(() -> single.blob(1));
        invalidContent(() -> metadata.withVerified(Map.of("manifest", prepared.get(avatar.name()))));

        var workers = Executors.newFixedThreadPool(6);
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<ModelManifestLookup>>();
        try {
            for (var owner : List.of(metadata, single, empty, single, metadata, empty)) {
                results.add(workers.submit(() -> {
                    start.await();
                    var initial = owner.manifestView();
                    for (int i = 0; i < 32; i++) {
                        var child = owner.withVerified(prepared);
                        int index = i % 2 == 0 ? 0 : 2;
                        if (initial != child.manifestView()
                            || !names(RenderTargetChunkPlan.runtimeChunks(owner)).equals(RUNTIME)
                            || !ModelManifestLookup.chooseTexture(owner, "player", null).equals("red")
                            || !MxcPresentation.find(owner, Kind.AUTHOR_AVATAR, index).equals(avatar)
                            || MxcPresentation.read(child, Kind.AUTHOR_AVATAR, index).data[0] != 12)
                            throw new AssertionError("Inconsistent shared manifest");
                    }
                    return initial;
                }));
            }
            start.countDown();
            for (var result : results) {
                check(result.get(30, TimeUnit.SECONDS) == metadata.manifestView(), "concurrent first lookup");
            }
        } finally {
            workers.shutdownNow();
        }

        var view = metadata.manifestView();
        check(view == single.manifestView() && view == empty.manifestView(), "one lookup per verified prefix");
        check(view != prefix(source, ignored -> null).manifestView(), "independently verified prefixes are isolated");
        var detached = source.withVerified(prepared);
        check(detached.manifestView() == source.manifestView()
            && MxcPresentation.read(detached, Kind.AUTHOR_AVATAR, 2).data[0] == 12,
            "a full input can share its lookup with a detached prefix");
        invalidContent(() -> detached.blob(10));
        var player = view.target("player");
        var voice = view.sounds.get("voice");
        immutable(() -> view.targets.remove("player"));
        immutable(() -> player.textures().remove("blue"));
        immutable(() -> player.roamingFields().add("other"));
        immutable(() -> view.target(ARROW).matches().add("other:arrow"));
        immutable(() -> view.sounds.remove("voice"));
        immutable(() -> voice.chunkIds().set(0, 1));
        immutable(() -> view.authors.remove(0));
        immutable(() -> view.referencedBlobs().remove(12));
        immutable(() -> MxcPresentation.declarations(metadata).remove(avatar.name()));
        byte[] expected = voice.head();
        voice.head()[0] ^= 1;
        check(voice == view.sounds.get("alias") && Arrays.equals(expected, voice.head()), "immutable shared Opus head");
        var audio = new HashMap<String, MxcContainer.Verified>();
        for (int id : voice.chunkIds()) {
            String name = MxcContainer.blobName(id);
            audio.put(name, MxcContainer.verifyStored(source.chunkInfo(name), source.storedVerified(name)));
        }
        check(Arrays.equals(MxcModelReader.readSound(metadata.withVerified(audio), "voice").data,
            MxcModelReader.readSound(source, "alias").data), "sound opening cannot observe mutated headers");

        // 16 * 65,536 nested fields exceed one MixelMessage budget, each read is comfortably below it.
        var nested = fixture(Variant.NESTED_SETTINGS);
        var runtime = prefix(nested, nested::storedVerified);
        var runtimeView = runtime.manifestView();
        for (int i = 0; i < 16; i++) {
            var raw = MxcModelReader.readRuntime(runtime);
            check("Idle".equals(raw.properties.extraAnimations.get("idle")) && raw.mainEntity.textures.size() == 2
                && runtimeView == runtime.manifestView(), "deep reads use independent message budgets");
        }
        var invalid = prefix(fixture(Variant.AVATAR_ROLE_CONFLICT), ignored -> null);
        invalidContent(invalid::manifestView);
        invalidContent(() -> invalid.withVerified(Map.of()).manifestView());
        invalidContent(() -> MxcPresentation.find(invalid, Kind.AUTHOR_AVATAR, 0));
        check(single.manifestView() == view, "failed lookup cannot replace another revision's view");
    }

    private static void immutable(Attempt attempt) throws IOException {
        try {
            attempt.run();
            throw new AssertionError("Mutable manifest lookup");
        } catch (UnsupportedOperationException expected) {
            passed++;
        }
    }

    private static void targets(MxcContainer source) throws Exception {
        var reads = new ArrayList<String>();
        var view = prefix(source, chunk -> {
            reads.add(chunk.name());
            return source.storedVerified(chunk);
        });
        var raw = MxcModelReader.readTarget(view, "player", null);
        check(reads.stream().sorted().toList().equals(RED), "actual target reads exactly match plan");
        check(raw.mainEntity.textures.keySet().equals(Set.of("red")) && raw.mainEntity.mainModel != null
            && raw.mainEntity.armModel != null && raw.vehicles.isEmpty() && raw.projectiles.isEmpty(),
            "only the requested player target");
        var skin = raw.mainEntity.textures.get("red");
        check(skin.data[0] == 2 && skin.subTextures.size() == 2 && skin.subTextures.get(0).data[0] == 3
            && skin.subTextures.get(1).data[0] == 4, "UV, normal and specular come from the same skin");
        check(raw.previewImage == null && raw.iconImage == null && raw.properties.backgroundImages.isEmpty()
            && raw.metadata.authors.get(0).avatarImage == null && raw.functionFiles.containsKey("hello")
            && raw.soundFiles.isEmpty(), "metadata and scripts without unrelated images or partial audio");
        reads.clear();
        var sound = MxcModelReader.readSound(view, "voice");
        check(reads.equals(List.of("blob-11")) && sound.chunks.size() == 2, "only the deferred audio tail");
        check(Arrays.equals(sound.data, MxcModelReader.readSound(view, "alias").data) && reads.size() == 1,
            "sound aliases reuse exact verified chunks");
        reads.clear();
        var alternate = MxcModelReader.readTarget(view, "player", "blue");
        check(reads.equals(List.of("blob-1")) && alternate.mainEntity.textures.keySet().equals(Set.of("blue")),
            "switching skins borrows shared chunks");
        reads.clear();
        var arrow = MxcModelReader.readTarget(view, ARROW, null);
        check(reads.equals(List.of("blob-7")) && arrow.mainEntity.mainModel == null && arrow.vehicles.isEmpty()
            && arrow.projectiles.get(ARROW).textures.keySet().equals(Set.of("wood")), "independent projectile");
        reads.clear();
        var boat = MxcModelReader.readTarget(view, BOAT, null);
        check(reads.stream().sorted().toList().equals(List.of("blob-4294967295", "blob-8"))
            && boat.vehicles.containsKey(BOAT) && boat.projectiles.isEmpty(), "independent vehicle");
    }

    private static void admission(MxcContainer source) throws Exception {
        var reads = new ArrayList<String>();
        var view = prefix(source, chunk -> {
            reads.add(chunk.name());
            return source.storedVerified(chunk);
        });
        var raw = MxcModelReader.read(view);
        check(reads.stream().sorted().toList().equals(ALL), "publication reads all declared assets only");
        check(raw.previewImage != null && raw.iconImage != null && raw.mainEntity.textures.size() == 2
            && raw.properties.backgroundImages.size() == 2 && raw.metadata.authors.get(0).avatarImage != null
            && raw.soundFiles.size() == 2 && raw.projectiles.size() == 1 && raw.vehicles.size() == 1,
            "complete reader retains all media and targets");
        check(raw.soundFiles.get("voice") == raw.soundFiles.get("alias"), "publication shares aliased media");
        var restricted = prefix(source, chunk -> RED.contains(chunk.name()) ? source.storedVerified(chunk) : null);
        MxcModelReader.readTarget(restricted, "player", null);
        invalidContent(() -> MxcModelReader.readSound(restricted, "voice"));
        invalidContent(() -> MxcModelReader.read(restricted));
        var absent = fixture(Variant.ABSENT_DEFAULT);
        check(ModelManifestLookup.chooseTexture(absent, "player", null).equals("blue"), "first texture by wire order");
        var noTexture = fixture(Variant.EMPTY_SUB_TARGET);
        invalidSelection(() -> RenderTargetChunkPlan.chunks(noTexture, ARROW, null));
        for (var variant : List.of(Variant.MISSING_UV, Variant.ROLE_CONFLICT, Variant.DUPLICATE_TARGET,
            Variant.DUPLICATE_TEXTURE, Variant.SOUND_CONFLICT, Variant.MISSING_TAIL, Variant.BAD_HEAD)) {
            var broken = fixture(variant);
            var metadata = prefix(broken, chunk -> {
                throw new AssertionError("Fetched media for " + variant);
            });
            invalidContent(() -> RenderTargetChunkPlan.chunks(metadata, "player", "red"));
            invalidContent(() -> MxcModelReader.read(broken));
        }
        var shortPrefix = fixture(Variant.TAGS_ONLY);
        invalidContent(() -> MxcModelReader.readTarget(shortPrefix, "player", null));
        var damaged = fixture(Variant.BAD_TAIL);
        MxcModelReader.readTarget(damaged, "player", null);
        invalidContent(() -> MxcModelReader.readSound(damaged, "voice"));
        invalidContent(() -> MxcModelReader.read(damaged));
        invalidContent(() -> MxcModelReader.readManaged(damaged));
    }

    // RawModelAssembler.java:420-430 and DirectContainerAdmission.java:27-36. Only a managed
    // conversion can reach full publication without an embedded button thumbnail.
    private static void managed() throws Exception {
        for (var variant : List.of(Variant.CATALOG, Variant.NO_PREVIEW)) {
            var source = fixture(variant);
            var reads = new ArrayList<String>();
            var view = prefix(source, chunk -> {
                reads.add(chunk.name());
                return source.storedVerified(chunk);
            });
            boolean embedded = variant != Variant.NO_PREVIEW;
            var expected = embedded ? ALL : ALL.stream().filter(name -> !name.equals("thumb-button")).toList();
            check(names(RenderTargetChunkPlan.publicationChunks(view)).equals(expected) && reads.isEmpty(),
                "managed publication plan follows thumbnail presence");
            var raw = MxcModelReader.readManaged(view);
            check(reads.stream().sorted().toList().equals(expected) && (raw.previewImage != null) == embedded,
                "managed reader opens exactly the published assets");
            check(raw.formatVersion == 32 && MODEL.equals(raw.properties.stableModelId)
                && source.containerId().equals(raw.properties.sha256), "managed format and both identities");
            check(raw.iconImage != null && raw.properties.backgroundImages.size() == 2
                && raw.metadata.authors.get(0).avatarImage != null && raw.metadata.authors.get(1).avatarImage == null
                && raw.metadata.authors.get(2).avatarImage != null, "managed icon, GUI and author images");
            check(raw.properties.roamingFields.equals(List.of("config")) && raw.properties.extraAnimationButtons.size() == 1
                && raw.languageFiles.size() == 2 && raw.functionFiles.containsKey("hello"),
                "managed declarations, languages and programs");
            check(raw.mainEntity.textures.size() == 2 && raw.vehicles.containsKey(BOAT)
                && raw.projectiles.containsKey(ARROW) && raw.soundFiles.size() == 2
                && Arrays.equals(raw.soundFiles.get("voice").data, MxcModelReader.readSound(source, "alias").data),
                "managed targets, skins and complete sound");
            if (!embedded) {
                MxcModelReader.readTarget(source, "player", null);
                invalidContent(() -> MxcModelReader.read(source));
            }
        }
        for (var variant : List.of(Variant.MISSING_PREVIEW, Variant.UNDECLARED_PREVIEW, Variant.BAD_PREVIEW)) {
            var broken = fixture(variant);
            if (variant != Variant.BAD_PREVIEW) invalidContent(() -> RenderTargetChunkPlan.publicationChunks(broken));
            invalidContent(() -> MxcModelReader.readManaged(broken));
            invalidContent(() -> MxcModelReader.read(broken));
        }
    }

    private static void conflicts() throws IOException {
        var values = new HashMap<String, Chunk>();
        var first = new Chunk("blob-1", "", 4, 7, 0, 0, 0, new byte[32]);
        RenderTargetChunkPlan.add(values, first);
        RenderTargetChunkPlan.add(values, new Chunk("blob-1", "", 4, 7, 0, 0, 0, first.hash()));
        check(values.size() == 1, "descriptor hash compared by content");
        byte[] other = first.hash();
        other[0]++;
        for (var conflict : List.of(new Chunk("blob-1", "", 5, 7, 0, 0, 0, first.hash()),
            new Chunk("blob-1", "", 4, 6, 0, 0, 0, first.hash()),
            new Chunk("blob-1", "", 4, 7, 3, 0, 0, first.hash()),
            new Chunk("blob-1", "zstd", 4, 7, 0, 0, 0, first.hash()),
            new Chunk("blob-1", "", 4, 7, 0, 0, 0, other))) {
            invalidContent(() -> RenderTargetChunkPlan.add(values, conflict));
        }
    }

    private static MxcContainer prefix(MxcContainer source, MxcChunkSource chunks) throws IOException {
        return MxcContainer.fromMetadataPrefix(source.metadataPrefix(), source.modelId(), source.containerId(), chunks);
    }

    private static List<String> names(List<Chunk> chunks) {
        return chunks.stream().map(Chunk::name).toList();
    }

    private enum Variant {
        VALID, ABSENT_DEFAULT, NO_PREVIEW, MISSING_PREVIEW, UNDECLARED_PREVIEW, BAD_PREVIEW,
        NO_PRESENTATION, UNDECLARED_ICON, AVATAR_ROLE_CONFLICT, EMPTY_SUB_TARGET, UNMATCHED_SUB_TARGET,
        MISSING_UV, ROLE_CONFLICT, DUPLICATE_TARGET, DUPLICATE_TEXTURE, SOUND_CONFLICT, MISSING_TAIL, BAD_HEAD, TAGS_ONLY,
        BAD_TAIL, DISTINCT_TAIL, NESTED_SETTINGS, CATALOG, UNKNOWN_DEFAULT, EXPLICIT_DEFAULT, ROAMING_MISMATCH
    }

    private static MxcContainer fixture(Variant variant) throws IOException {
        var writer = new MxcContainerWriter(MODEL, "fixture");
        boolean defaults = variant == Variant.ABSENT_DEFAULT || variant == Variant.UNKNOWN_DEFAULT
            || variant == Variant.EXPLICIT_DEFAULT;
        boolean catalog = variant == Variant.CATALOG || variant == Variant.NO_PREVIEW || defaults;
        for (int i = 1; i <= 5; i++) writer.addImage("RGBA", 65537, new byte[] { (byte) i, 0, 0, -1 });
        var bone = new MxcProto().text(1, "root");
        var geometryData = new MxcProto().message(2, new MxcProto().scalar(1, 1).scalar(2, 1));
        if (catalog) {
            var face = new MxcProto().number(1, 1).floats(2, new float[] { 0, 0, 0, 1, 0, 0, 1, 1, 0, 0, 1, 0 })
                .integers(3, new int[] { 0, 1, 2, 3 }).floats(4, new float[] { 0, 0, 1, 0, 1, 1, 0, 1 })
                .integers(5, new int[] { 0, 1, 2, 3 }).floats(6, new float[] { 0, 0, 1 });
            bone.number(6, 1);
            geometryData.message(3, new MxcProto().message(1, face));
        }
        var geometry = geometryData.message(1, bone).encode();
        int playerId = writer.addProtoBlob(new MxcProto().entry(1, "main", geometry).entry(1, "arm", geometry)
            .entry(2, "main", new MxcProto().message(1, new MxcProto().text(1, "idle")).encode())
            .entry(2, "fp_arm", new MxcProto().message(1, new MxcProto().text(1, "grip")).encode()).encode());
        int arrowId = writer.addProtoBlob(new MxcProto().entry(1, "main", geometry).encode());
        int boatId = writer.addProtoBlob(new MxcProto().entry(1, "main", geometry).encode());
        int strings = writer.addProtoBlob(new MxcProgramWriter(new RawProperties()).functions(
            Map.of("hello", new RawDataFile("", "return 1;".getBytes(StandardCharsets.UTF_8)))));
        byte[] head = page(0, 2, 0, ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            .put("OpusHead".getBytes(StandardCharsets.US_ASCII)).put((byte) 1).put((byte) 1)
            .putShort((short) 0).putInt(48000).putShort((short) 0).put((byte) 0).array());
        if (variant == Variant.BAD_HEAD) head[22]++;
        byte[] tags = page(1, 0, 0, Arrays.copyOf("OpusTags".getBytes(StandardCharsets.US_ASCII), 16));
        byte[] silence = { (byte) 0xf8, -1, -2 };
        byte[] audio = page(2, 0, 960, silence);
        byte[] tail = page(3, 4, 1920, silence);
        if (variant == Variant.BAD_TAIL) tail[22]++;
        int first = writer.addDirectBlob(variant == Variant.TAGS_ONLY ? tags
            : ByteBuffer.allocate(tags.length + audio.length).put(tags).put(audio).array());
        int last = writer.addDirectBlob(tail);
        if (variant == Variant.MISSING_TAIL) last = 999;
        int avatar = writer.addImage("RGBA", 65537, new byte[] { 12, 0, 0, -1 });
        writer.addDirect("blob-4294967295", "RGBA", 65537, new byte[4]);
        writer.addDirect("vendor-extra", "", 0, new byte[] { 1 });
        if (variant != Variant.NO_PRESENTATION) writer.addDirect("thumb-icon", "RGBA", 65537, new byte[4]);
        if (variant != Variant.NO_PREVIEW && variant != Variant.MISSING_PREVIEW)
            writer.addDirect("thumb-button", "RGBA", 65537, new byte[variant == Variant.BAD_PREVIEW ? 3 : 4]);

        var settings = new MxcProto();
        if (variant == Variant.NESTED_SETTINGS) {
            var pair = new MxcProto().text(1, "idle").text(2, "Idle");
            for (int i = 0; i < 65_536; i++) pair.number(9, 1);
            settings.message(1, pair);
        }
        if (variant != Variant.NO_PRESENTATION) settings.message(7, image(5)).message(8, image(1));
        if (variant == Variant.EXPLICIT_DEFAULT) settings.text(4, "default");
        else if (variant != Variant.ABSENT_DEFAULT) settings.text(4, variant == Variant.UNKNOWN_DEFAULT ? "missing" : "red");
        var properties = new MxcProto().text(1, MODEL);
        if (catalog) {
            var writerPrograms = new MxcProgramWriter(new RawProperties());
            var form = new MxcProto().text(1, "range").text(2, "Height").text(3, "Description")
                .message(4, writerPrograms.program("v.roaming.config", SourceMode.EXPRESSION))
                .scalar(5, 1).scalar(6, 0).scalar(7, 4)
                .message(9, writerPrograms.program("v.roaming.config=t.value", SourceMode.CONFIG_WRITE));
            settings.message(1, new MxcProto().text(1, "wave").text(2, "#options"))
                .message(2, new MxcProto().text(1, "options").text(2, "Options").text(3, "voice").message(4, form))
                .message(3, new MxcProto().text(1, "actions").message(2, new MxcProto().text(1, "wave").text(2, "Wave")))
                .text(5, "greet").flag(6, true);
            properties.flag(2, true).text(3, "3.0.0").flag(4, false);
        }
        var info = new MxcProto().message(2, properties).message(3, settings);
        if (variant != Variant.NO_PRESENTATION) {
            if (variant == Variant.AVATAR_ROLE_CONFLICT) avatar = playerId;
            var author = new MxcProto().text(1, "author").message(5, image(avatar));
            if (catalog) author.text(2, "artist").text(4, "comment")
                .message(3, new MxcProto().text(1, "contact").text(2, "name"));
            var authors = new MxcProto().message(4, author)
                .message(4, new MxcProto().text(1, "no avatar"))
                .message(4, new MxcProto().text(1, "second avatar").message(5, image(avatar)));
            if (catalog) {
                authors.text(1, "Example").text(2, "Hint")
                    .message(3, new MxcProto().text(1, "CC0").text(2, "License text"))
                    .message(5, new MxcProto().text(1, "home").text(2, "example"));
                info.message(1, new MxcProto().text(1, "en_us").strings(2, Map.of("name", "Example")))
                    .message(1, new MxcProto().text(1, "zh_cn").strings(2, Map.of("name", "示例")));
            }
            info.message(4, authors);
            if (variant != Variant.UNDECLARED_ICON) info.number(7, 1);
        }
        if (variant != Variant.NO_PREVIEW && variant != Variant.UNDECLARED_PREVIEW) info.number(6, 1);
        var player = target("player", 1, playerId).message(5, skin("blue", 1, 1, 0))
            .message(5, skin("red", variant == Variant.MISSING_UV ? 999 : 2, 3, 4));
        if (variant == Variant.DUPLICATE_TEXTURE) player.message(5, skin("red", 2, 0, 0));
        var arrow = target(ARROW, 3, arrowId).text(3, "minecraft:arrow");
        var boat = target(BOAT, 4, boatId).message(5, skin("oak", variant == Variant.ROLE_CONFLICT ? playerId
            : 0xffff_ffffL, 0, 0));
        if (variant != Variant.UNMATCHED_SUB_TARGET) boat.text(3, "minecraft:boat");
        if (defaults) {
            for (int i = 13; i <= 20; i++) writer.addImage("RGBA", 65537, new byte[] { (byte) i, 0, 0, -1 });
            player.message(5, skin("default", 3, 0, 0));
            arrow.message(5, skin("wood", 13, 14, 15)).message(5, skin("blue", 20, 0, 0))
                .message(5, skin("default", 16, 17, 18));
            boat.message(5, skin("default", 19, 14, 4));
        } else if (variant != Variant.EMPTY_SUB_TARGET) {
            arrow.message(5, skin("wood", 1, 0, 0));
        }
        if (catalog) {
            player.message(6, new MxcProto().scalar(1, 1.25f).scalar(2, 1).flag(3, true)).text(8, "config");
            arrow.text(8, "config");
            boat.text(8, "config");
        }
        if (variant == Variant.ROAMING_MISMATCH) player.text(8, "other");
        int aliasTail = variant == Variant.DISTINCT_TAIL ? writer.addDirectBlob(tail) : last;
        var common = new MxcProto().number(2, strings).message(1, sound("voice", head, first, last, 1920))
            .message(1, sound("alias", head, first, aliasTail, variant == Variant.SOUND_CONFLICT ? 960 : 1920));
        var manifest = new MxcProto().message(1, player).message(1, arrow).message(1, boat)
            .message(2, common).message(3, info);
        if (variant == Variant.DUPLICATE_TARGET) manifest.message(1, boat);
        var directory = Files.createTempDirectory("ysmu-mxc-target-");
        var file = directory.resolve("fixture.mxc");
        try {
            writer.write(file, manifest.encode());
            return new MxcContainer(Files.readAllBytes(file));
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(directory);
        }
    }

    private static MxcProto target(String id, int kind, int definition) {
        return new MxcProto().text(1, id).number(2, kind).number(4, definition);
    }

    private static MxcProto image(long id) {
        return new MxcProto().number(1, id).text(2, "RGBA").number(3, 1).number(4, 1).number(5, 1);
    }

    private static MxcProto skin(String name, long uv, int normal, int specular) {
        var set = new MxcProto().message(1, image(uv));
        if (normal != 0) set.message(2, image(normal));
        if (specular != 0) set.message(3, image(specular));
        return new MxcProto().text(1, name).message(2, set);
    }

    private static MxcProto sound(String name, byte[] head, int first, int last, int frames) {
        return new MxcProto().text(1, name).text(2, "OGG_OPUS").number(3, 1).number(4, 48000)
            .number(5, frames).bytes(6, head).integers(7, new int[] { first, last });
    }

    // Native codec/ogg_muxer.cc:21-129. One packet per page keeps the two media chunks independent.
    private static byte[] page(int sequence, int flags, long granule, byte[] packet) {
        var page = ByteBuffer.allocate(28 + packet.length).order(ByteOrder.LITTLE_ENDIAN);
        page.putInt(0x5367674f).put((byte) 0).put((byte) flags).putLong(granule).putInt(17).putInt(sequence)
            .putInt(0).put((byte) 1).put((byte) packet.length).put(packet);
        int crc = 0;
        for (byte value : page.array()) {
            crc ^= (value & 255) << 24;
            for (int bit = 0; bit < 8; bit++) crc = (crc << 1) ^ (crc < 0 ? 0x04c11db7 : 0);
        }
        return page.putInt(22, crc).array();
    }

    private interface Attempt {
        void run() throws IOException;
    }

    private static void invalidContent(Attempt attempt) throws IOException {
        try {
            attempt.run();
            throw new AssertionError("Invalid content accepted");
        } catch (IOException expected) {
            passed++;
        }
    }

    private static void invalidSelection(Attempt attempt) throws IOException {
        try {
            attempt.run();
            throw new AssertionError("Invalid selection accepted");
        } catch (IllegalArgumentException expected) {
            passed++;
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++;
    }
}
