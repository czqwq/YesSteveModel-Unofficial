package com.fox.ysmu.data;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import javax.annotation.Nullable;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.eep.ExtendedRoamingVariables;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.ServerSelectionService;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.model.roaming.ModelRoamingLimits;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.ysmu;

/**
 * EntityModelInfoCapability.java:47-111. A vehicle or projectile owns the model and values from
 * assignment. The old resource key is retained alongside the publication for the 1.7 transport.
 */
public final class EntityModelSnapshot {

    private static final String VARIABLES = "molang_vars_server_bound";
    public static final int MAX_MODEL_BYTES = 512;

    private final ResourceLocation model;
    private final PublishedModelId identity;
    private final CatalogLocation location;
    private final Map<String, Double> values;

    public EntityModelSnapshot(String model, Map<String, ? extends Number> suffixes) {
        this(model, null, null, suffixes);
    }

    public EntityModelSnapshot(String model, @Nullable PublishedModelId identity, @Nullable CatalogLocation location,
        Map<String, ? extends Number> suffixes) {
        if (model == null || model.isBlank() || model.getBytes(StandardCharsets.UTF_8).length > MAX_MODEL_BYTES)
            throw new IllegalArgumentException("Invalid entity model id");
        this.model = new ResourceLocation(model);
        if (!ysmu.MODID.equals(this.model.getResourceDomain()) || this.model.getResourcePath()
            .isBlank()
            || !this.model.toString()
                .equals(model)
            || identity == PublishedModelId.INTRINSIC_DEFAULT
                && !this.model.equals(ExtendedModelInfo.intrinsicDefaultModelId()))
            throw new IllegalArgumentException("Invalid entity model reference");
        if (suffixes.size() > ModelRoamingLimits.MAX_VARIABLES_PER_MODEL)
            throw new IllegalArgumentException("Too many entity variables");
        var copy = new LinkedHashMap<String, Double>();
        for (var entry : suffixes.entrySet()) {
            if (!ModelRoamingLimits.isAcceptableSuffix(entry.getKey()) || entry.getKey()
                .isBlank()
                || entry.getValue() == null
                || !ModelRoamingLimits.isAcceptableValue(
                    entry.getValue()
                        .doubleValue()))
                throw new IllegalArgumentException("Invalid entity variable");
            copy.put(
                entry.getKey(),
                (double) entry.getValue()
                    .floatValue());
        }
        this.identity = identity;
        this.location = identity instanceof PublishedModelId.Model ? location : null;
        this.values = Collections.unmodifiableMap(copy);
    }

    /** CapabilityEvent.java:216-241 obtains the selection and its server-side variables together. */
    @Nullable
    public static EntityModelSnapshot capture(EntityPlayerMP player) {
        var info = ExtendedModelInfo.get(player);
        if (info == null || !info.hasSelection() || !ModelSession.channelPresent(player) && !info.isMandatory())
            return null;
        ResourceLocation model = info.getModelId();
        var identity = info.getSelection();
        var declarations = ServerModelManager.configDeclarationsFor(model);
        var storage = ExtendedRoamingVariables.get(player);
        var values = declarations == null || storage == null ? null
            : storage.valuesIfPresent(declarations.roamingKey(model.toString()));
        CatalogLocation location = null;
        if (identity instanceof PublishedModelId.Model ordinary) {
            if (ordinary.hash()
                .equals(ServerModelSelectors.identity(declarations)))
                location = ServerModelManager.registeredLocation(model.getResourcePath());
            else values = null;
            if (location == null) location = info.getSelectionLocation();
        }
        return new EntityModelSnapshot(
            model.toString(),
            identity,
            location,
            values == null ? Collections.emptyMap() : values);
    }

    public String model() {
        return model.toString();
    }

    public ResourceLocation resource() {
        return model;
    }

    @Nullable
    public String stableId() {
        return identity == null ? null : identity.toString();
    }

    @Nullable
    public CatalogLocation location() {
        return location;
    }

    public Map<String, Double> values() {
        return values;
    }

    /** Preserve a suffix such as v.x inside the roaming namespace, including when it crosses the wire. */
    public Map<String, Double> roaming() {
        if (values.isEmpty()) return Collections.emptyMap();
        var full = new LinkedHashMap<String, Double>();
        values.forEach((key, value) -> full.put(ModelRoamingLimits.fullName(key), value));
        return Collections.unmodifiableMap(full);
    }

    public boolean samePublication(EntityModelSnapshot other) {
        return other != null && model.equals(other.model) && Objects.equals(identity, other.identity);
    }

    /** EntityModelInfoCapability.java:56-71. Defer while the initial catalog is unpublished. */
    @Nullable
    public EntityModelSnapshot recover() {
        if (!(identity instanceof PublishedModelId.Model ordinary) || ServerModelManager.isStartupReloading())
            return this;
        // The entity tick normally sees the same published registration. Its canonical identity is
        // already validated by the catalog, so avoid parsing a new ModelId on every arrow tick.
        var declarations = ServerModelManager.CONFIG_DECLARATIONS.get(model.getResourcePath());
        if (declarations != null && ordinary.hash()
            .toString()
            .equals(declarations.stableModelId)
            && ServerModelManager.CACHE_NAME_INFO.containsKey(model.getResourcePath())) return this;
        ResourceLocation current = ServerSelectionService.resolve(model, ordinary.hash(), location);
        if (current == null) return ServerModelManager.confirmsAbsence() ? null : this;
        if (current.toString()
            .getBytes(StandardCharsets.UTF_8).length > MAX_MODEL_BYTES) return null;
        return recover(current, ServerModelSelectors.identity(current));
    }

    @Nullable
    public EntityModelSnapshot recover(ResourceLocation current, @Nullable ModelId currentId) {
        if (currentId == null) return null;
        var replacement = PublishedModelId.model(currentId);
        boolean same = replacement.equals(identity);
        if (same && model.equals(current)) return this;
        return new EntityModelSnapshot(
            current.toString(),
            replacement,
            location,
            same ? values : Collections.emptyMap());
    }

    public void write(NBTTagCompound data) {
        data.setBoolean("initialized", true);
        data.setString("owner_model_key", model());
        if (identity != null) data.setString("owner_model_id", identity.toString());
        if (location != null) data.setByteArray(
            "model_location",
            location.value()
                .getBytes(StandardCharsets.UTF_8));
        var fields = new NBTTagCompound();
        values.forEach((key, value) -> fields.setFloat(key, value.floatValue()));
        data.setTag(VARIABLES, fields);
    }

    // SelectionLocationNbt.java:15-29. A malformed address cannot invalidate a valid stable identity.
    @Nullable
    private static CatalogLocation readLocation(NBTTagCompound data) {
        byte[] address = data.getByteArray("model_location");
        if (address.length == 0) return null;
        try {
            return CatalogLocation.parse(
                StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(address))
                    .toString());
        } catch (CharacterCodingException | IllegalArgumentException invalid) {
            return null;
        }
    }

    @Nullable
    public static EntityModelSnapshot read(NBTTagCompound data) {
        if (!data.getBoolean("initialized") || !data.hasKey(VARIABLES, 10)) return null;
        var fields = data.getCompoundTag(VARIABLES);
        var names = fields.func_150296_c();
        if (names.size() > ModelRoamingLimits.MAX_VARIABLES_PER_MODEL) return null;
        Map<String, Float> values = new LinkedHashMap<>();
        for (String name : names) {
            if (!fields.hasKey(name, 5)) return null;
            values.put(name, fields.getFloat(name));
        }
        try {
            var id = data.hasKey("owner_model_id") ? PublishedModelId.parse(data.getString("owner_model_id")) : null;
            return new EntityModelSnapshot(data.getString("owner_model_key"), id, readLocation(data), values);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
