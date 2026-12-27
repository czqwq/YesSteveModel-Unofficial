package com.fox.ysmu.client;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.condition.ConditionManager;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.render.ModelFailureNotifier;
import com.fox.ysmu.client.model.AnimationPayload;
import com.fox.ysmu.client.model.locator.FirstPersonLocator;
import com.fox.ysmu.client.model.locator.PlayerLocator;
import com.fox.ysmu.client.model.locator.ProjectileLocator;
import com.fox.ysmu.client.model.locator.VehicleLocator;
import com.fox.ysmu.client.roaming.ClientRoamingKeys;
import com.fox.ysmu.client.roaming.ClientRoamingSync;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.data.selection.SelectionAuthorityCheck;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.LegacyArrow;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationIndexCheck;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

/** Intrinsic source, catalog lifetime and per-target borrowing. Only the GL texture upload is substituted. */
public final class IntrinsicDefaultCheck {

    private static final String DIRECTORY = "assets/ysmu/builtin/default/";
    private static final String ARROW = "projectile_minecraft:arrow";
    private static final String BOAT = "vehicle_minecraft:boat";
    private static final ResourceLocation DEFAULT = id("default");
    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("INTRINSIC_DEFAULT_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        DefaultAnimationIndexCheck.run();
        var manifest = Objects.requireNonNull(IntrinsicDefaultCheck.class.getResource("/" + DIRECTORY + "ysm.json"));
        var folder = Path.of(manifest.toURI()).getParent();
        var original = ClientModelManager.readBuiltinDefault(manifest);
        check(original.getAnimation().containsKey("fp_arm"), "directory source includes first-person animations");
        check(original.getBorrowedMainRoamingFields().contains("red_bow_headdress"),
            "borrowed fields include the MAIN scale expression in the shipped default");
        check(original.getReplacementDomains().containsKey(ARROW)
            && original.getReplacementDomains().containsKey(BOAT), "replacement declarations survive the bridge");
        reject(null, "missing intrinsic manifest is refused");
        checkArchive(folder, original);
        checkRegistration(original);

        ClientModelManager.markClientThread();
        // ClientStartup.java:105-110 and ClientProxy.init freeze all four registries before publication.
        PlayerLocator.init(ignored -> {});
        FirstPersonLocator.init(ignored -> {});
        ProjectileLocator.init(ignored -> {});
        VehicleLocator.init(ignored -> {});
        ClientModelManager.installTextureUploadProbeForTest((modelId, key) -> true);
        try {
            var inherited = id("inherited");
            var payload = payload(inherited, Map.of(), original.getReplacementDomains());
            ModelIdentities.accept(inherited, payload.getWheelDeclarations().values(), payload);
            ClientRoamingKeys.accept(inherited, "");
            check(SelectionAuthorityCheck.selectionFields(inherited).isEmpty(),
                "an unavailable intrinsic source with no load pending leaves own declarations usable");
            ClientModelManager.loadDefaultModel();
            check(SelectionAuthorityCheck.selectionFields(inherited) == null,
                "preference reads and selections wait while the intrinsic source is being prepared");
            check(!AnimationPayload.of(payload).isEmpty(), "a target with all clips omitted still needs a store");
            park(inherited, payload);
            check(ClientModelManager.animationsPending(ModelIdUtil.getMainId(inherited)),
                "other stores wait for the intrinsic animation sources");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (!ClientModelManager.isModelReady(DEFAULT) && System.nanoTime() < deadline) {
                ClientModelManager.tick();
                if (ClientModelManager.isGeometryFailed(DEFAULT)) break;
                Thread.sleep(5L);
            }
            check(ClientModelManager.isModelReady(DEFAULT), "real client tick publishes the intrinsic model");
            checkBorrowedFields(inherited, payload, original);
            ClientModelManager.ensureAnimationsImmediately(ModelIdUtil.getMainId(inherited));
            checkSources(inherited, original);
            checkRegistration(original);
            checkRetirement(inherited);
        } finally {
            ClientModelManager.installTextureUploadProbeForTest(null);
        }
    }

    private static void checkArchive(Path folder, ModelData original) throws Exception {
        var jar = Files.createTempFile("ysmu 资源 ", ".jar");
        try {
            var manifest = URI.create("jar:" + jar.toUri().toASCIIString() + "!/" + DIRECTORY + "ysm.json").toURL();
            writeArchive(folder, jar, false);
            for (int i = 0; i < 2; i++) {
                var packed = ClientModelManager.readBuiltinDefault(manifest);
                check(original.getWheelDeclarations().values().stableModelId.equals(
                    packed.getWheelDeclarations().values().stableModelId), "the jar and folder identify the same source");
                check(original.getAnimation().keySet().equals(packed.getAnimation().keySet())
                    && original.getReplacementDomains().equals(packed.getReplacementDomains())
                    && original.getBorrowedMainRoamingFields().equals(packed.getBorrowedMainRoamingFields())
                    && original.getTexture().keySet().equals(packed.getTexture().keySet())
                    && original.getLanguageFiles().equals(packed.getLanguageFiles()),
                    "the jar and folder expose the same files and domains");
            }
            Files.delete(jar);
            writeArchive(folder, jar, true);
            reject(manifest, "a modified arrow clip is rejected before publication");
        } finally {
            Files.deleteIfExists(jar);
        }
    }

    private static void writeArchive(Path folder, Path jar, boolean tamper) throws IOException {
        try (var out = new JarOutputStream(Files.newOutputStream(jar)); var files = Files.walk(folder)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                var key = folder.relativize(file).toString().replace('\\', '/');
                out.putNextEntry(new JarEntry(DIRECTORY + key));
                if (tamper && key.equals("animations/arrow.animation.json")) {
                    out.write(Files.readString(file).replace("water", "edited_water").getBytes(StandardCharsets.UTF_8));
                } else {
                    Files.copy(file, out);
                }
                out.closeEntry();
            }
        }
    }

    private static void reject(URL manifest, String label) throws Exception {
        try {
            ClientModelManager.readBuiltinDefault(manifest);
            throw new AssertionError(label);
        } catch (IOException expected) {
            check(true, label);
        }
    }

    private static void checkRegistration(ModelData candidate) {
        var before = ModelIdentities.identity(DEFAULT);
        var signature = candidate.getBakeIdentity();
        ClientModelManager.registerAll(candidate, "l:remote", false, true, CatalogLocation.BUILTIN_DEFAULT);
        ClientModelManager.rememberLegacyModelCache(DEFAULT, "legacy-cache");
        ClientModelManager.registerAll(candidate, "o:local", false, false, CatalogLocation.BUILTIN_DEFAULT);
        ClientModelManager.rememberOpenYsmModelCache(DEFAULT, "open-cache", true);
        ClientModelManager.markCatalogContentReloadable(DEFAULT);
        check(Objects.equals(before, ModelIdentities.identity(DEFAULT))
            && Objects.equals(signature, candidate.getBakeIdentity()), "local and remote aliases cannot replace default");
        check(!ClientModelManager.isModelRegisteredByConnection(DEFAULT)
            && !ClientModelManager.hasReloadableClientCache(DEFAULT)
            && !ClientModelManager.catalogHasContentForTest(DEFAULT), "the intrinsic model never becomes cache-backed");
    }

    private static void checkBorrowedFields(ResourceLocation inherited, ModelData payload, ModelData original) {
        var borrowed = original.getBorrowedMainRoamingFields();
        check(List.copyOf(ModelIdentities.allowedFields(DEFAULT))
            .equals(original.getWheelDeclarations().values().roamingFields),
            "the intrinsic target keeps its full self declaration");
        check(borrowed.equals(SelectionAuthorityCheck.selectionFields(inherited))
            && ModelIdentities.allowedFields(id("missing")).isEmpty(),
            "a known target with no clips inherits MAIN fields while unknown models declare nothing");
        check(ModelIdentities.catalogDeclarations(payload).values().roamingFields.isEmpty(),
            "borrowing does not alter the light catalog's declaration for an omitted animation");
        var mixed = id("mixed_fields");
        var declarations = new WheelDeclarations.Values();
        declarations.hasRoamingDeclaration = true;
        declarations.roamingFields = List.of("aaa_local", "zzz_local");
        ModelIdentities.accept(mixed, declarations, payload);
        check(List.copyOf(ModelIdentities.allowedFields(mixed))
            .equals(List.of("aaa_local", "red_bow_headdress", "zzz_local")),
            "local and inherited fields are merged in lexical order");
        declarations.roamingFields = List.of("aaa_local", "red_bow_headdress", "zzz_local");
        ModelIdentities.accept(mixed, declarations, payload);
        var effective = ModelIdentities.allowedFields(mixed);
        check(List.copyOf(effective).equals(List.of("aaa_local", "red_bow_headdress", "zzz_local")),
            "overlapping local and borrowed names occupy one sorted dictionary position");
        check(ClientRoamingSync.initial(ModelIdentities.allowedFields(inherited), Map.of("red_bow_headdress", 1.0))
            .get("red_bow_headdress") == 1.0, "selection dictionary carries the inherited value");
    }

    private static void checkSources(ResourceLocation inherited, ModelData original) {
        var body = store(DEFAULT, "main");
        var arm = store(DEFAULT, "arm");
        var arrow = store(DEFAULT, ARROW);
        var boat = store(DEFAULT, BOAT);
        check(body == ClientModelManager.animationStoreFor(DEFAULT) && body != arm
            && body.get("parallel0") != null && arm.get("parallel0") != null
            && body.get("parallel0") != arm.get("parallel0"), "body and first-person clips have independent stores");
        check(arrow != boat && arrow != body && arrow.get("water") != null && boat.get("water") != null
            && arrow.get("water") != boat.get("water"), "projectile and vehicle sources bind independently");
        check(store(inherited, ARROW).localNames().isEmpty() && store(inherited, ARROW).resolve("water").fallback()
            && store(inherited, ARROW).get("water") == arrow.get("water")
            && store(inherited, BOAT).get("water") == boat.get("water"), "fully omitted targets borrow exact clips");
        check(ClientModelManager.animationStoreFor(ModelIdUtil.getSubModelId(DEFAULT, "vehicle_missing")) == null,
            "a missing replacement cannot resolve through the player's store");

        var override = id("override");
        var local = "{\"format_version\":\"1.8.0\",\"animations\":{\"water\":{\"loop\":true}}}"
            .getBytes(StandardCharsets.UTF_8);
        park(override, payload(override, Map.of(ARROW, local), original.getReplacementDomains()));
        var localStore = store(override, ARROW);
        check(!localStore.resolve("water").fallback() && localStore.get("water") != null
            && localStore.get("water") != arrow.get("water") && localStore.resolve("ground").fallback()
            && localStore.get("ground") == arrow.get("ground"), "local override and inherited clips coexist");

        var legacy = id("legacy");
        park(legacy, payload(legacy, Map.of(ARROW, local), Map.of()));
        check(store(legacy, ARROW).get("water") != null && store(legacy, ARROW).get("ground") == null,
            "legacy local files do not guess a fallback from one split match id");

        // LegacyManifestBuilder.java:22,54, RawModelAssembler.java:350-358, DefaultAnimationKey.java:27-39.
        // The literal "arrow" from a freshly imported flat source has no "minecraft:arrow" default source.
        var flat = id("flat_arrow");
        var declaration = new WheelDeclarations.Values();
        declaration.replacementDomains = Map.of(LegacyArrow.TARGET,
            DefaultAnimationProfile.replacementDomain("projectile", List.of("arrow")));
        var flatData = new ModelData(flat.getResourcePath(), Type.FOLDER, Map.of(LegacyArrow.TARGET, new byte[] { 1 }),
            Map.of(), Map.of(LegacyArrow.TARGET, local), Map.of(), WheelDeclarations.snapshot(declaration));
        ModelFailureNotifier.clear();
        ClientModelManager.registerAll(flatData, "o:flat_arrow", false, false);
        park(flat, flatData);
        check(ClientModelManager.animationStoreFor(ModelIdUtil.getSubModelId(flat, LegacyArrow.TARGET)) == null
            && ClientModelManager.PROJECTILE_MODEL_IDS.getOrDefault(flat, List.of()).contains("arrow")
            && ModelFailureNotifier.pendingCount() == 0
            && store(flat, "main").get("parallel0") == body.get("parallel0"),
            "an unmatched flat arrow is isolated from the player");

        var other = id("other");
        String domain = DefaultAnimationProfile.replacementDomain("projectile",
            List.of("minecraft:arrow", "minecraft:spectral_arrow"));
        var mixed = payload(other, Map.of(ARROW, local), Map.of(ARROW, domain, BOAT,
            original.getReplacementDomains().get(BOAT)));
        ClientModelManager.registerAll(mixed, "o:mixed", false, false);
        park(other, mixed);
        check(ClientModelManager.animationStoreFor(ModelIdUtil.getSubModelId(other, ARROW)) == null
            && ClientModelManager.PROJECTILE_MODEL_IDS.get(other).contains("minecraft:arrow")
            && ModelFailureNotifier.pendingCount() == 0
            && ClientModelManager.VEHICLE_MODEL_IDS.get(other).contains("minecraft:boat")
            && store(other, BOAT).get("water") == boat.get("water")
            && store(other, "main").get("parallel0") == body.get("parallel0"),
            "an unknown full match set revokes only the replacement target");
    }

    private static void checkRetirement(ResourceLocation inherited) {
        var identity = ModelIdentities.identity(DEFAULT);
        var body = store(DEFAULT, "main");
        var arm = store(DEFAULT, "arm");
        var arrow = store(DEFAULT, ARROW);
        var boat = store(DEFAULT, BOAT);
        var released = store(inherited, ARROW);
        ClientModelManager.retireRemoteCatalog();
        check(identity != null && identity.equals(ModelIdentities.identity(DEFAULT))
            && CatalogLocation.BUILTIN_DEFAULT.equals(ModelIdentities.location(DEFAULT))
            && ClientModelManager.MODELS.containsKey(DEFAULT) && ClientModelManager.isModelReady(DEFAULT),
            "catalog retirement restores the same resident identity, textures and readiness");
        check(body == store(DEFAULT, "main") && arm == store(DEFAULT, "arm")
            && arrow == store(DEFAULT, ARROW) && boat == store(DEFAULT, BOAT)
            && !arrow.isClosed() && !boat.isClosed() && released.isClosed(),
            "catalog retirement closes borrowed stores and preserves their pinned sources");
        check(ConditionManager.armorFor(ModelIdUtil.getMainId(DEFAULT)) != null
            && ConditionManager.armorFor(ModelIdUtil.getArmId(DEFAULT)) != null,
            "catalog retirement restores both player condition tables");
        var next = id("next");
        var payload = payload(next, Map.of(), Map.of());
        ModelIdentities.accept(next, payload.getWheelDeclarations().values(), payload);
        check(ModelIdentities.allowedFields(next).contains("red_bow_headdress"),
            "a new catalog can borrow the same fields after retirement");
    }

    private static void park(ResourceLocation model, ModelData data) {
        ClientModelManager.deferAnimations(model, data);
        ClientModelManager.ensureAnimationsImmediately(ModelIdUtil.getMainId(model));
    }

    private static ModelData payload(ResourceLocation id, Map<String, byte[]> files, Map<String, String> domains) {
        var values = new WheelDeclarations.Values();
        values.replacementDomains = domains;
        var geometry = Map.of(ARROW, new byte[] { 1 }, BOAT, new byte[] { 1 });
        return new ModelData(id.getResourcePath(), Type.FOLDER, geometry, Map.of(), files, Map.of(),
            WheelDeclarations.snapshot(values));
    }

    private static AnimationStore store(ResourceLocation model, String key) {
        return Objects.requireNonNull(ClientModelManager.animationStoreFor(ModelIdUtil.getSubModelId(model, key)),
            "missing animation store " + model + "/" + key);
    }

    private static ResourceLocation id(String key) {
        return new ResourceLocation(ysmu.MODID, key);
    }

    private static void check(boolean result, String label) {
        if (!result) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
