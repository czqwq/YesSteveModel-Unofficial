package com.fox.ysmu.model;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.Predicate;

import javax.annotation.Nullable;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

/**
 * Server-side selection decisions over the published 1.7 catalog. The ResourceLocation is a transport and
 * rendering key only. See 9f11443 ModelSelectionService.java:18-64 and CatalogSnapshot.java:89-102.
 */
public final class ServerSelectionService {

    private ServerSelectionService() {}

    public record Selection(ResourceLocation model, ResourceLocation texture, @Nullable PublishedModelId identity,
        @Nullable CatalogLocation location) {

        /** ModelInfoCapability.java:32-44. An assignment has no producer until the client responds. */
        public void commit(ExtendedModelInfo info, long intent) {
            boolean changed = !Objects.equals(identity, info.getSelection())
                || identity == null && !model.equals(info.getModelId());
            info.commitSelection(model, texture, identity, location, intent);
            if (changed) info.stopAnimation();
        }
    }

    /** A key accepted from a packet must be the exact, registered key, not an operator's selector or an alias. */
    @Nullable
    private static ServerModelInfo modelInfo(ResourceLocation model) {
        return model == null || !ysmu.MODID.equals(model.getResourceDomain()) ? null
            : ServerModelManager.CACHE_NAME_INFO.get(model.getResourcePath());
    }

    /**
     * CatalogSnapshot.resolveSelection. Only the uncommon missing/moved case needs the address index.
     * A 1.7 save without a stable identity can only identify its old exact registration key.
     * Callers defer until the initial scan has published, as absence is otherwise unconfirmed.
     */
    @Nullable
    public static ResourceLocation resolve(@Nullable ResourceLocation lastModel, @Nullable ModelId savedId,
        @Nullable CatalogLocation savedLocation) {
        return current(lastModel, savedId) ? lastModel : lookup(savedId, savedLocation);
    }

    /** ModelSelectionService.java:48-64. A deferred recovery has no current address to publish on the 1.7 wire. */
    public static boolean canPublish(@Nullable ExtendedModelInfo info) {
        return info != null && info.hasSelection()
            && (info.getSelection() == PublishedModelId.INTRINSIC_DEFAULT
                || current(info.getModelId(), info.getSelectionIdentity()));
    }

    private static boolean current(@Nullable ResourceLocation model, @Nullable ModelId savedId) {
        if (modelInfo(model) == null) return false;
        if (savedId == null) return true;
        // ModelId preserves the exact validated ASCII value. The common per-tick lookup compares
        // that value directly instead of re-parsing the same version on every player.
        var declaration = ServerModelManager.CONFIG_DECLARATIONS.get(model.getResourcePath());
        return declaration != null && savedId.toString()
            .equals(declaration.stableModelId);
    }

    @Nullable
    private static ResourceLocation lookup(@Nullable ModelId savedId, @Nullable CatalogLocation savedLocation) {
        if (savedId == null && savedLocation == null) return null;
        var catalog = ServerModelManager.selectors();
        ResourceLocation current = savedId == null ? null : catalog.resolveModel("id:" + savedId);
        if (current != null) return current;
        return savedLocation == null ? null : catalog.resolveModel(savedLocation.value());
    }

    /** Excludes the model's 1.7 resource prefix from the 256-byte budget in TextureId.java:6-11. */
    @Nullable
    static String textureName(ResourceLocation model, ResourceLocation texture) {
        if (model == null || texture == null
            || !model.getResourceDomain()
                .equals(texture.getResourceDomain()))
            return null;
        String prefix = model.getResourcePath() + "/";
        if (!texture.getResourcePath()
            .startsWith(prefix)) return null;
        String name = texture.getResourcePath()
            .substring(prefix.length());
        return fits(name) ? name : null;
    }

    private static boolean fits(@Nullable String name) {
        return name != null && name.getBytes(StandardCharsets.UTF_8).length <= 256;
    }

    private static boolean hasTexture(@Nullable ServerModelInfo record, @Nullable String texture) {
        return record != null && fits(texture)
            && record.getTextures()
                .contains(texture);
    }

    private static String initialTexture(@Nullable ServerModelInfo record) {
        if (record == null) return "";
        if (hasTexture(record, Config.DEFAULT_MODEL_TEXTURE)) return Config.DEFAULT_MODEL_TEXTURE;
        String declared = record.getDeclaredDefaultTexture();
        if (hasTexture(record, declared)) return declared;
        return record.getTextures()
            .stream()
            .filter(ServerSelectionService::fits)
            .sorted()
            .findFirst()
            .orElse("");
    }

    public static Selection intrinsic() {
        var model = ExtendedModelInfo.intrinsicDefaultModelId();
        return new Selection(model, ModelIdUtil.getSubModelId(model, ""), PublishedModelId.INTRINSIC_DEFAULT, null);
    }

    public static Selection assignment(ResourceLocation model, ResourceLocation texture, boolean intrinsic) {
        if (intrinsic) return new Selection(
            ExtendedModelInfo.intrinsicDefaultModelId(),
            texture,
            PublishedModelId.INTRINSIC_DEFAULT,
            null);
        var id = ServerModelSelectors.identity(model);
        return new Selection(
            model,
            texture,
            id == null ? null : PublishedModelId.model(id),
            id == null ? null : ServerModelManager.registeredLocation(model.getResourcePath()));
    }

    /** The configured initial choice is distinct from the unconditional fallback (ModelSelectionService:18-45). */
    static Selection initialize(Predicate<ResourceLocation> selectable) {
        var catalog = ServerModelManager.selectors();
        boolean intrinsic = "default".equals(Config.DEFAULT_MODEL_ID);
        var model = catalog.resolveModel(Config.DEFAULT_MODEL_ID);
        if (model == null || modelInfo(model) == null || !selectable.test(model)) {
            model = catalog.resolveModel(CatalogLocation.BUILTIN_DEFAULT.value());
            intrinsic = model == null;
            if (intrinsic) model = ExtendedModelInfo.intrinsicDefaultModelId();
        }
        return assignment(model, ModelIdUtil.getSubModelId(model, initialTexture(modelInfo(model))), intrinsic);
    }

    /**
     * Null means no change. A successful move preserves the address at acceptance and the existing producer.
     * A different identity at the old exact location receives its own authorization and texture checks.
     */
    @Nullable
    public static Selection restore(ExtendedModelInfo info, Predicate<ResourceLocation> selectable) {
        if (ServerModelManager.isStartupReloading()) return null;
        if (!ServerModelManager.confirmsAbsence() && ServerModelManager.CACHE_NAME_INFO.isEmpty()) return null;
        if (!info.hasSelection()) return initialize(selectable);
        if (info.getSelection() == PublishedModelId.INTRINSIC_DEFAULT) return null;
        var previous = info.getModelId();
        var saved = info.getSelectionIdentity();
        boolean unchanged = current(previous, saved);
        if (unchanged && saved != null) return selectable.test(previous) ? null : intrinsic();
        var model = unchanged ? previous : lookup(saved, info.getSelectionLocation());
        if (model == null) return ServerModelManager.confirmsAbsence() ? intrinsic() : null;
        if (!selectable.test(model)) return intrinsic();
        var current = ServerModelSelectors.identity(model);
        boolean sameIdentity = saved != null && saved.equals(current);
        if (model.equals(previous) && (sameIdentity || saved == null && current == null)) return null;
        // SelectionTarget.java:18-26. Empty is the explicit request for the replacement's own default.
        // 1.7 keys include the owning model even when the name is empty.
        String name = textureName(previous, info.getSelectTexture());
        if (name == null || !sameIdentity && !hasTexture(modelInfo(model), name)) name = "";
        var texture = ModelIdUtil.getSubModelId(model, name);
        if (sameIdentity) return new Selection(model, texture, info.getSelection(), info.getSelectionLocation());
        return assignment(model, texture, false);
    }

    /**
     * Model references in the upstream wire are stable IDs. On the 1.7 wire resolve the same identity even
     * after a path move, then rebase the texture key to the resolved model before doing the grant check.
     */
    @Nullable
    public static Selection requested(ResourceLocation model, ResourceLocation texture, @Nullable String identity) {
        if (!ysmu.MODID.equals(model.getResourceDomain())) return null;
        String name = textureName(model, texture);
        if (name == null) return null;
        boolean intrinsic = "default".equals(identity)
            || identity == null && model.equals(ExtendedModelInfo.intrinsicDefaultModelId());
        if (intrinsic) {
            if (!model.equals(ExtendedModelInfo.intrinsicDefaultModelId())) return null;
        } else if (identity != null && !identity.isEmpty()) {
            if (!ModelId.isValid(identity)) return null;
            model = resolve(model, ModelId.parse(identity), null);
            if (model == null) return null;
        } else if (identity != null && ServerModelSelectors.identity(model) != null) {
            return null;
        }
        // ServerModelSession.java:165-178 validates the model and grants. PlayerStateValidator.java:32-37
        // limits the texture name's size. An old override must still round-trip in a directive response
        // (ClientSelectionOwner.java:534-543). The loaded model resolves any missing texture.
        if (!intrinsic && modelInfo(model) == null) return null;
        return assignment(model, ModelIdUtil.getSubModelId(model, name), intrinsic);
    }
}
