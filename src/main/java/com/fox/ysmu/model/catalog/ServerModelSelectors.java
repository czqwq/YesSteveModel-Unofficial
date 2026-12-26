package com.fox.ysmu.model.catalog;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

import javax.annotation.Nullable;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.ysmu;

/**
 * 9f11443 model/catalog/source/ModelSelector.java:21-69. The 1.7 transport still keys files by
 * their encoded ResourceLocation. Only this boundary translates a published address or identity.
 */
public final class ServerModelSelectors {

    private final Map<CatalogLocation, ModelId> positions;
    private final Map<CatalogLocation, String> byAddress;
    private final Map<ModelId, String> byIdentity;

    public ServerModelSelectors(Set<String> names, Map<String, ConfigDeclarations> declarations,
        Function<String, CatalogLocation> locations) {
        var ordered = new TreeMap<CatalogLocation, ModelId>();
        var addresses = new HashMap<CatalogLocation, String>();
        for (String name : names) {
            CatalogLocation location = locations.apply(name);
            if (location == null) continue;
            ModelId id = identity(declarations.get(name));
            if (id == null) continue;
            ordered.put(location, id);
            addresses.put(location, name);
        }
        // CatalogSnapshot.java:19-49,118-156. Preserve the first address for duplicate 1.7 content.
        var identities = new HashMap<ModelId, String>();
        ordered.forEach((location, id) -> identities.putIfAbsent(id, addresses.get(location)));
        positions = Collections.unmodifiableMap(ordered);
        byAddress = Collections.unmodifiableMap(addresses);
        byIdentity = Collections.unmodifiableMap(identities);
    }

    public static CatalogLocation location(CatalogRootKind rootKind, String path) {
        return new CatalogLocation(rootKind, new ModelPath(path));
    }

    @Nullable
    public static ModelId identity(@Nullable ConfigDeclarations declarations) {
        if (declarations == null || declarations.stableModelId == null || declarations.stableModelId.isEmpty())
            return null;
        try {
            return ModelId.parse(declarations.stableModelId);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    @Nullable
    public static ModelId identity(@Nullable ResourceLocation modelId) {
        if (modelId == null || !ysmu.MODID.equals(modelId.getResourceDomain())) return null;
        return identity(ServerModelManager.CONFIG_DECLARATIONS.get(modelId.getResourcePath()));
    }

    public List<String> suggestions() {
        return ModelSelector.suggestions(positions);
    }

    public ModelSelector.Result resolve(String input) {
        return ModelSelector.resolve(input, positions);
    }

    /** For a path selector use that exact location even when two legacy files have the same model content. */
    @Nullable
    public ResourceLocation resolveModel(String input) {
        if (input == null) return null;
        if (input.indexOf(':') >= 0 || input.startsWith("$")) {
            try {
                String key = input.startsWith("id:") ? byIdentity.get(ModelId.parse(input.substring(3)))
                    : byAddress.get(CatalogLocation.parse(input));
                return key == null ? null : new ResourceLocation(ysmu.MODID, key);
            } catch (IllegalArgumentException invalid) {
                return null;
            }
        }
        var result = resolve(input);
        if (result.status() != ModelSelector.Status.FOUND) return null;
        if (result.modelId()
            .isIntrinsicDefault()) return ExtendedModelInfo.intrinsicDefaultModelId();
        for (var entry : positions.entrySet()) {
            if (!entry.getValue()
                .equals(((PublishedModelId.Model) result.modelId()).hash())) continue;
            var location = entry.getKey();
            if (input.equals(location.entry())) {
                return new ResourceLocation(ysmu.MODID, byAddress.get(location));
            }
        }
        return null;
    }
}
