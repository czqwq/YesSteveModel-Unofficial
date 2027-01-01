package com.fox.ysmu.model;

import java.nio.file.Path;
import java.util.Set;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.network.PlayerBinding;
import com.fox.ysmu.util.ModelIdUtil;

/** ModelSelectionService.java:18-64, CatalogSnapshot.java:89-102 and SelectionTarget.java:18-26. */
public final class ModelRestoreCheck {

    private static final String ORIGINAL = "author/Skin@1.2.3";
    private static final String OTHER = "author/Replacement@2.0.0";
    private static final String ADDRESS = "Case/Original.MXC";
    private static int checks;

    public static void main(String[] args) {
        var catalog = ServerModelManager.previewCatalog();
        String oldModel = Config.DEFAULT_MODEL_ID;
        String oldTexture = Config.DEFAULT_MODEL_TEXTURE;
        try {
            publishedSelectors();
            initialSelection();
            recovery();
            requests();
            check(PlayerBinding.current(new Object()) == 0L && PlayerBinding.respawn(0L) == 0L,
                "respawn has no authority before login");
            check(PlayerBinding.current((PlayerBinding) () -> 9L) == 9L && PlayerBinding.respawn(9L) == 10L,
                "respawn advances the connection binding");
            check(PlayerBinding.respawn(Long.MAX_VALUE) < 0L && PlayerBinding.respawn(-1L) < 0L,
                "exhausted player bindings cannot wrap back into valid ones");
        } finally {
            ServerModelManager.publishCatalog(catalog);
            Config.DEFAULT_MODEL_ID = oldModel;
            Config.DEFAULT_MODEL_TEXTURE = oldTexture;
        }
        System.out.println("MODEL_RESTORE_RESULT checks=" + checks + " fail=0");
    }

    private static void publishedSelectors() {
        var catalog = new ServerModelManager.Catalog();
        ServerModelManager.publishCatalog(catalog);
        var empty = ServerModelManager.selectors();
        var last = register("last", "Z", ORIGINAL, "a.png", "a.png");
        check(empty.resolveModel("local:Z") == null && last.equals(ServerModelManager.selectors().resolveModel("local:Z")),
            "incomplete catalog observes subsequent registrations without changing earlier selectors");
        var first = register("first", "A", ORIGINAL, "a.png", "a.png");
        catalog.confirmsAbsence = true;
        ServerModelManager.publishCatalog(catalog);
        var snapshot = ServerModelManager.selectors();
        check(snapshot == ServerModelManager.selectors(), "completed publication shares its selector index");
        check(first.equals(snapshot.resolveModel("id:" + ORIGINAL)) && last.equals(snapshot.resolveModel("local:Z")),
            "identity follows catalog order while an address selects the exact duplicate");
        var extra = register("extra", "N", OTHER, "a.png", "a.png");
        check(snapshot.resolveModel("id:" + OTHER) == null
            && extra.equals(ServerModelManager.selectors().resolveModel("id:" + OTHER)),
            "direct registration invalidates only the current lookup");
        ServerModelManager.publishCatalog(catalog);
        var complete = ServerModelManager.selectors();
        ServerModelManager.clearModelCaches();
        check(extra.equals(complete.resolveModel("local:N")) && ServerModelManager.selectors().resolveModel("local:N") == null,
            "clearing the catalog invalidates lookup without mutating retained snapshots");
    }

    private static void initialSelection() {
        ServerModelManager.publishCatalog(new ServerModelManager.Catalog());
        var info = new ExtendedModelInfo(null);
        check(ServerSelectionService.restore(info, id -> true) == null, "unobserved catalog keeps a fresh login pending");
        freshCatalog();
        check(ServerSelectionService.restore(info, id -> true).identity() == PublishedModelId.INTRINSIC_DEFAULT,
            "a complete empty catalog can initialize an intrinsic selection");
        var ordinary = register("initial", ADDRESS, ORIGINAL, "declared.png", "a.png", "declared.png", "choice.png");
        Config.DEFAULT_MODEL_ID = "local:" + ADDRESS;
        Config.DEFAULT_MODEL_TEXTURE = "choice.png";
        var configured = ServerSelectionService.restore(info, id -> true);
        check(configured.model().equals(ordinary) && configured.texture().equals(texture(ordinary, "choice.png")),
            "configured selection resolves a case-sensitive address and preferred texture");
        check(configured.identity().toString().equals(ORIGINAL)
            && configured.location().value().equals("local:" + ADDRESS), "initial record owns identity and address");
        Config.DEFAULT_MODEL_TEXTURE = "unknown.png";
        check(ServerSelectionService.initialize(id -> true).texture().equals(texture(ordinary, "declared.png")),
            "declared texture wins over lexicographic first when the configured one is absent");
        var sorted = register("sorted", "Sorted", OTHER, "missing.png", "z.png", "b.png", "a.png");
        Config.DEFAULT_MODEL_ID = "id:" + OTHER;
        check(ServerSelectionService.initialize(id -> true).texture().equals(texture(sorted, "a.png")),
            "stable identity resolves the lexicographically first valid texture");
        check(ServerSelectionService.initialize(id -> false).identity() == PublishedModelId.INTRINSIC_DEFAULT,
            "denied configured selection falls back to intrinsic when builtin is absent");
        var builtin = register(ServerModelManager.BUILT, "default", "default", "builtin/Steve", "base.png", "base.png");
        var fallback = ServerSelectionService.initialize(id -> false);
        check(fallback.model().equals(builtin) && fallback.identity().toString().equals("builtin/Steve")
            && fallback.location().equals(CatalogLocation.BUILTIN_DEFAULT), "builtin fallback is an ordinary identity");
        Config.DEFAULT_MODEL_ID = "default";
        check(ServerSelectionService.initialize(id -> true).identity() == PublishedModelId.INTRINSIC_DEFAULT,
            "default differs from builtin:default even when both share one 1.7 render key");
        Config.DEFAULT_MODEL_ID = "builtin:default";
        check(ServerSelectionService.initialize(id -> true).identity().toString().equals("builtin/Steve"),
            "explicit builtin address preserves ordinary model identity");
    }

    private static void recovery() {
        freshCatalog();
        var old = register("old", ADDRESS, ORIGINAL, "alt.png", "alt.png");
        var info = new ExtendedModelInfo(null);
        ServerSelectionService.assignment(old, texture(old, "alt.png"), false).commit(info, 17L);
        info.playAnimation("greet");
        var accepted = info.getSelectionLocation();
        check(ServerSelectionService.restore(info, id -> true) == null, "unchanged selection stays untouched");
        check(ServerSelectionService.canPublish(info), "registered stable selection can be sent");
        ServerModelManager.publishCatalog(new ServerModelManager.Catalog());
        check(ServerSelectionService.restore(info, id -> true) == null && info.getSelectionIntent() == 17L,
            "an unobserved catalog cannot discard a saved selection");
        register("unrelated", "new", OTHER, "other.png", "other.png");
        check(ServerSelectionService.restore(info, id -> true) == null && !ServerModelManager.confirmsAbsence(),
            "an incomplete but nonempty catalog cannot confirm deletion");
        check(!ServerSelectionService.canPublish(info), "unresolved save stays out of the 1.7 wire");
        freshCatalog();
        check(ServerModelManager.confirmsAbsence()
            && ServerSelectionService.restore(info, id -> true).identity() == PublishedModelId.INTRINSIC_DEFAULT,
            "a complete empty catalog does confirm deletion");
        register("old", ADDRESS, OTHER, "other.png", "other.png", "alt.png");
        var moved = register("moved", "Elsewhere/New.MXC", ORIGINAL, "alt.png", "alt.png");
        check(!ServerSelectionService.canPublish(info), "another identity at the old address cannot be published");
        var result = ServerSelectionService.restore(info, id -> true);
        check(result.model().equals(moved) && result.texture().equals(texture(moved, "alt.png")),
            "identity follows a move ahead of an occupant of the original path");
        check(result.location().equals(accepted), "moving cannot rebase the address saved at acceptance");
        check(ServerSelectionService.restore(info, old::equals).identity() == PublishedModelId.INTRINSIC_DEFAULT,
            "denied current identity cannot be exchanged for the occupant of its previous address");
        result.commit(info, info.getSelectionIntent());
        check(info.getSelectionIntent() == 17L && info.isPlayAnimation(), "movement retains producer and playing clip");
        check(ServerSelectionService.canPublish(info), "a recovered address is publishable");
        freshCatalog();
        var replacement = register("new", ADDRESS, OTHER, "other.png", "other.png", "alt.png");
        result = ServerSelectionService.restore(info, id -> true);
        check(result.model().equals(replacement) && result.identity().toString().equals(OTHER)
            && result.texture().equals(texture(replacement, "alt.png")), "replacement can keep a valid saved texture");
        check(ServerSelectionService.restore(info, id -> false).identity() == PublishedModelId.INTRINSIC_DEFAULT,
            "replacement must pass its own grant check");
        freshCatalog();
        register("new", ADDRESS, OTHER, "other.png", "other.png");
        result = ServerSelectionService.restore(info, id -> true);
        check(result.texture().equals(texture(replacement, "")), "missing replacement override becomes empty");
        result.commit(info, 0L);
        check(info.getSelectionIntent() == 0L && !info.isPlayAnimation(), "replacement retires old producer and clip");
        freshCatalog();
        register("new", "Case/original.MXC", ORIGINAL, "other.png", "other.png");
        check(ServerSelectionService.restore(info, id -> true).identity() == PublishedModelId.INTRINSIC_DEFAULT,
            "case-only address mismatch cannot redirect a stable selection by 1.7 resource key");
        var legacy = new ExtendedModelInfo(null);
        legacy.setModelAndTexture(replacement, texture(replacement, "other.png"));
        check(ServerSelectionService.restore(legacy, id -> true).identity().toString().equals(ORIGINAL),
            "path-only 1.7 save adopts the identity from its exact registration");
        ServerSelectionService.intrinsic().commit(legacy, 0L);
        check(ServerSelectionService.restore(legacy, id -> false) == null, "intrinsic is never reinterpreted as a path");
    }

    private static void requests() {
        freshCatalog();
        String limit = "猫".repeat(85) + "A";
        var current = register("current", ADDRESS, ORIGINAL, "skin.png", "skin.png", limit, limit + "a");
        var prior = new ResourceLocation("ysmu", "previous");
        var moved = ServerSelectionService.requested(prior, texture(prior, "skin.png"), ORIGINAL);
        check(moved.model().equals(current) && moved.texture().equals(texture(current, "skin.png")),
            "a stable reference can bridge stale resource keys, rebasing its texture");
        check(ServerSelectionService.requested(current, texture(current, "skin.png"), OTHER) == null,
            "unpublished identity cannot claim an existing key");
        check(ServerSelectionService.requested(current, texture(current, "skin.png"), "") == null,
            "a known identity cannot be omitted from a selection");
        check(ServerSelectionService.requested(current, texture(prior, "skin.png"), ORIGINAL) == null,
            "texture must belong to the requested 1.7 resource");
        check(ServerSelectionService.requested(new ResourceLocation("other", "current"),
            new ResourceLocation("other", "current/skin.png"), ORIGINAL) == null, "foreign namespace is rejected");
        var stale = ServerSelectionService.requested(current, texture(current, "gone.png"), ORIGINAL);
        check(stale != null && stale.texture().equals(texture(current, "gone.png")),
            "directive response echoes a removed texture on the same identity");
        var relocated = ServerSelectionService.requested(prior, texture(prior, "gone.png"), ORIGINAL);
        check(relocated != null && relocated.equals(stale),
            "same identity retains a stale override after a path move");
        check(ServerSelectionService.requested(prior, texture(prior, "gone.png"), "") == null,
            "a stale texture never makes an unknown model selectable");
        check(ServerSelectionService.requested(current, texture(current, ""), ORIGINAL) != null,
            "empty override is allowed");
        check(ServerSelectionService.requested(current, texture(current, limit), ORIGINAL) != null
            && ServerSelectionService.requested(current, texture(current, limit + "a"), ORIGINAL) == null,
            "256-byte texture limit excludes the 1.7 prefix and counts UTF-8 bytes");
        check(ServerSelectionService.requested(current, texture(current, ""), "default") == null,
            "an ordinary model cannot claim the intrinsic exemption");
    }

    private static void freshCatalog() {
        var catalog = new ServerModelManager.Catalog();
        catalog.confirmsAbsence = true;
        ServerModelManager.publishCatalog(catalog);
    }

    private static ResourceLocation register(String key, String address, String identity, String declared,
        String... textures) {
        return register(ServerModelManager.CUSTOM, key, address, identity, declared, textures);
    }

    private static ResourceLocation register(Path root, String key, String address, String identity, String declared,
        String... textures) {
        var declarations = new ConfigDeclarations();
        declarations.stableModelId = identity;
        ServerModelManager.registerModel(key, new ServerModelInfo(Set.of(textures), Type.FOLDER, declared), null,
            root.resolve(address), root, declarations);
        return new ResourceLocation("ysmu", key);
    }

    private static ResourceLocation texture(ResourceLocation model, String name) {
        return ModelIdUtil.getSubModelId(model, name);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        ++checks;
    }
}
