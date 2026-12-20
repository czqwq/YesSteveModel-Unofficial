package com.fox.ysmu.api;

import java.util.LinkedHashSet;
import java.util.Set;

import javax.annotation.Nullable;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.eep.ExtendedAuthModels;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogAccess;
import com.fox.ysmu.model.catalog.ModelSelector;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

/**
 * Server-side selection and asset access. Only the intrinsic default is always selectable.
 * See 9f11443 model-authorization.md:22-47 and command/sub/ModelCommand.java:89-106.
 */
public final class ModelAuthorization {

    private ModelAuthorization() {}

    /** A missing grant table cannot authorize restricted content. */
    public static boolean canSelect(@Nullable Set<ResourceLocation> grants, @Nullable ResourceLocation modelId,
        CatalogAccess access) {
        return modelId == null || modelId.equals(ExtendedModelInfo.intrinsicDefaultModelId())
            || access == CatalogAccess.PUBLIC
            || grants != null && grants.contains(modelId);
    }

    /** Viewing an authorized user is normally allowed even without a grant to select their model. */
    public static boolean canRequest(boolean restrictedAuth, @Nullable Set<ResourceLocation> grants,
        @Nullable ResourceLocation modelId) {
        return !restrictedAuth || canSelect(grants, modelId, ServerModelManager.accessOf(modelId));
    }

    /** Preserve the old signature without accepting the removed selection exception. */
    @Deprecated
    public static boolean canRequest(boolean restrictedAuth, @Nullable Set<ResourceLocation> grants,
        @Nullable ResourceLocation modelId, boolean ignored) {
        return canRequest(restrictedAuth, grants, modelId);
    }

    /** The grant table of one player, or {@code null} when this build did not attach it. */
    @Nullable
    public static Set<ResourceLocation> grantsOf(EntityPlayer player) {
        ExtendedAuthModels auth = ExtendedAuthModels.get(player);
        return auth == null ? null : auth.getAuthModels();
    }

    /**
     * Whether {@code modelId} needs a grant at all ({@link ServerModelManager#accessOf}); what the lock display asks.
     */
    public static boolean requiresAuth(@Nullable ResourceLocation modelId) {
        return ServerModelManager.accessOf(modelId) == CatalogAccess.AUTHORIZED;
    }

    /**
     * Whether {@code modelId} may be applied to {@code player} right now; what the selection point calls. The access
     * half comes from the live registration table, so a {@code /ysm reload} that moves a model between roots is
     * reflected on the next selection.
     */
    public static boolean maySelect(EntityPlayer player, @Nullable ResourceLocation modelId) {
        if (modelId == null || modelId.equals(ExtendedModelInfo.intrinsicDefaultModelId()) || !requiresAuth(modelId))
            return true;
        ExtendedAuthModels grants = ExtendedAuthModels.get(player);
        return grants != null && grants.containModel(modelId);
    }

    /**
     * Every model id this server can hand to a client, in the identity the client sends back on selection: the
     * {@code CACHE_NAME_INFO} keys are internal model ids ({@code model/format/FolderFormat.java:69-72},
     * {@code OpenYsmFormat.java:69-89}) and the client rebuilds exactly {@code ysmu:<internal id>} from its synced
     * {@code ModelData} ({@code client/ClientModelManager.java:1202-1204}). Used by {@code /ysm auth ... all}.
     */
    public static Set<ResourceLocation> allRegisteredModelIds() {
        return allRegisteredModelIds(ServerModelManager.CACHE_NAME_INFO.keySet());
    }

    /** The registered-id half of {@link #allRegisteredModelIds()}, split out so it is testable without a server. */
    static Set<ResourceLocation> allRegisteredModelIds(Set<String> registeredIds) {
        Set<ResourceLocation> ids = new LinkedHashSet<>();
        for (String internalId : registeredIds) {
            ids.add(new ResourceLocation(ysmu.MODID, internalId));
        }
        return ids;
    }

    /**
     * Resolves a {@code /ysm auth ... add|remove <model>} argument to the model id the client would send, or
     * {@code null} when nothing registered matches.
     * <p>
     * Upstream resolves a catalog path and refuses an unknown one with "Unknown or ambiguous model path"
     * ({@code command/sub/AuthCommand.java:45-51}). The port's models have no catalog path, so the accepted spellings
     * are the ones a server operator can read off the config directory and the logs: the internal model id itself
     * ({@code wine_fox/01_taisho_maid}), a leading {@code ysmu:} prefix as the packet carries it, and the model's own
     * display name - which is what a {@code _name_<hex>} id decodes to for a directory whose name needs encoding
     * ({@code util/ModelIdUtil.java:64-105}). The port's ids are injective (a name is either kept as-is or becomes
     * {@code _name_<utf8 hex>}, and a name that already looks encoded is re-encoded), so upstream's "ambiguous" case
     * cannot arise here; the refusal message keeps upstream's wording because that is the text an operator looks up.
     */
    @Nullable
    public static ResourceLocation resolveModelArgument(@Nullable String argument) {
        if (argument == null) return null;
        var selectors = ServerModelManager.selectors();
        var result = selectors.resolve(argument);
        if (result.status() == ModelSelector.Status.FOUND) return selectors.resolveModel(argument);
        // Keep the 1.7 encoded key and short names of legacy sources. Never reinterpret an ambiguous
        // or missing canonical address (including a historical id) as an unrelated path.
        if (result.status() == ModelSelector.Status.AMBIGUOUS
            || argument.contains(":") && !argument.startsWith(ysmu.MODID + ":")) return null;
        return resolveModelArgument(argument, ServerModelManager.CACHE_NAME_INFO.keySet());
    }

    /** The registry half of {@link #resolveModelArgument(String)}, split out so it is testable without a server. */
    @Nullable
    static ResourceLocation resolveModelArgument(@Nullable String argument, Set<String> registeredIds) {
        if (argument == null) {
            return null;
        }
        String name = argument.trim();
        if (name.isEmpty()) {
            return null;
        }
        if (name.startsWith(ysmu.MODID + ":")) {
            name = name.substring(ysmu.MODID.length() + 1);
        }
        if (name.isEmpty()) {
            return null;
        }
        if (registeredIds.contains(name)) {
            return new ResourceLocation(ysmu.MODID, name);
        }
        String internalId = ModelIdUtil.getInternalModelId(name);
        if (registeredIds.contains(internalId)) {
            return new ResourceLocation(ysmu.MODID, internalId);
        }
        for (String candidate : registeredIds) {
            if (name.equals(ModelIdUtil.getModelDisplayName(candidate))) {
                return new ResourceLocation(ysmu.MODID, candidate);
            }
        }
        return null;
    }

}
