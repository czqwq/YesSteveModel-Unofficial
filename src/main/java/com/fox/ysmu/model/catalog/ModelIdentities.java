package com.fox.ysmu.model.catalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import javax.annotation.Nullable;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.resource.RoamingFieldsClosure;
import com.fox.ysmu.ysmu;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Connection catalog mapping between the user's resource path and upstream's model-owned identity.
 *
 * <p>
 * ModelManifest.declaredModelId and RawModelAssembler.java:147-154 preserve an authored
 * {@code owner/name@version}, otherwise derive {@code hash:<BLAKE3-256(source aggregate)>}. Folder readers
 * now provide that value in the declaration, and the historical reader preserves the padded legacy digest.
 * Older 1.7.10 payloads lacking an identity and the original source records still use their semantic SHA-256.
 * The mapping is rebuilt with each server model catalog and never substitutes a path-derived identity.
 */
public final class ModelIdentities {

    // These serializations are private identity/variable-name inputs, never protocol JSON. Native decoding can
    // materialize non-finite sentinel values, which Gson's default wire serializer correctly rejects.
    private static final Gson GSON = new GsonBuilder().serializeSpecialFloatingPointValues()
        .create();

    // RemoteCatalogActivation.java:246-255 binds the address from the publication to the content,
    // even on hits in the metadata store. A payload hash or a decoded 1.7 name is not that address.
    private record Member(String identity, @Nullable CatalogLocation location, Set<String> fields,
        List<String> borrowedMain, Map<String, String> replacementDomains) {}

    private static final ResourceLocation INTRINSIC_DEFAULT = new ResourceLocation(
        ysmu.MODID,
        CatalogLocation.BUILTIN_DEFAULT.entry());
    private static final Map<ResourceLocation, Member> BY_MODEL = new ConcurrentHashMap<>();
    private static final Map<String, ResourceLocation> BY_IDENTITY = new ConcurrentHashMap<>();

    private ModelIdentities() {}

    public static void accept(ResourceLocation model, WheelDeclarations.Values declarations, ModelData data) {
        accept(model, declarations, data, null);
    }

    public static void accept(ResourceLocation model, WheelDeclarations.Values declarations, ModelData data,
        @Nullable CatalogLocation location) {
        publish(model, declarations, data, location);
    }

    /**
     * DefaultAnimationRuntime.java:42-53,64-86. Only the intrinsic source can expand existing MAIN layouts.
     * The 1.7 client registers it asynchronously, so report the expansion to the installing caller.
     */
    public static Set<String> publish(ResourceLocation model, WheelDeclarations.Values declarations, ModelData data,
        @Nullable CatalogLocation location) {
        if (model == null || data == null) return Set.of();
        String identity = resolveIdentity(declarations, data);
        var member = new Member(
            identity,
            location,
            Collections.unmodifiableSet(resolveFields(declarations, data)),
            data.getBorrowedMainRoamingFields(),
            data.getReplacementDomains());
        var previous = BY_MODEL.put(model, member);
        if (previous != null && !previous.identity()
            .equals(identity)) {
            if (BY_IDENTITY.remove(previous.identity(), model)) {
                BY_MODEL.forEach(
                    (id, other) -> {
                        if (other.identity()
                            .equals(previous.identity())) BY_IDENTITY.putIfAbsent(other.identity(), id);
                    });
            }
        }
        BY_IDENTITY.putIfAbsent(identity, model);
        if (!INTRINSIC_DEFAULT.equals(model) || member.borrowedMain()
            .isEmpty()) return Set.of();
        var added = new TreeSet<>(member.borrowedMain());
        if (previous != null) added.removeAll(previous.borrowedMain());
        return Collections.unmodifiableSet(added);
    }

    /** A reload can move an unchanged file, without publishing any new geometry or texture. */
    public static void relocate(ResourceLocation model, @Nullable CatalogLocation location) {
        BY_MODEL.computeIfPresent(
            model,
            (id, member) -> new Member(
                member.identity(),
                location,
                member.fields(),
                member.borrowedMain(),
                member.replacementDomains()));
    }

    /** DefaultAnimationKey.java:31-39 needs the full match group even after the raw payload was evicted. */
    @Nullable
    public static String replacementDomain(ResourceLocation model, String part) {
        var member = BY_MODEL.get(model);
        return member == null ? null
            : member.replacementDomains()
                .get(part);
    }

    @Nullable
    public static CatalogLocation location(ResourceLocation model) {
        var member = model == null ? null : BY_MODEL.get(model);
        return member == null ? null : member.location();
    }

    /** CatalogSnapshot.java:143-151. Entries without an address cannot be selected by a path. */
    public static Map<CatalogLocation, ModelId> positions() {
        var positions = new LinkedHashMap<CatalogLocation, ModelId>();
        BY_MODEL.forEach(
            (id, member) -> {
                if (member.location() != null) positions.put(member.location(), ModelId.parse(member.identity()));
            });
        return Collections.unmodifiableMap(positions);
    }

    /** Retain the local catalog across a disconnect, not the previous server's addresses. */
    public static void withdraw(Set<ResourceLocation> connectionModels) {
        for (var model : connectionModels) {
            var old = BY_MODEL.remove(model);
            if (old != null) BY_IDENTITY.remove(old.identity(), model);
        }
        // Two 1.7 names may share immutable content. Keep a remaining local alias resolvable.
        BY_MODEL.forEach((id, member) -> BY_IDENTITY.putIfAbsent(member.identity(), id));
    }

    /** Keep the full target's identity and MAIN declaration when the lightweight catalog drops its resources. */
    public static WheelDeclarations catalogDeclarations(ModelData data) {
        var values = data.getWheelDeclarations()
            .values();
        values.stableModelId = resolveIdentity(values, data);
        values.roamingFields = new ArrayList<>(resolveFields(values, data));
        values.hasRoamingDeclaration = true;
        return WheelDeclarations.snapshot(values);
    }

    private static String resolveIdentity(WheelDeclarations.Values declarations, ModelData data) {
        String identity = declaredIdentity(declarations == null ? null : declarations.stableModelId);
        return identity == null ? payloadIdentity(data) : identity;
    }

    private static Set<String> resolveFields(WheelDeclarations.Values declarations, ModelData data) {
        return declarations == null || declarations.roamingFields == null
            || !declarations.hasRoamingDeclaration && declarations.roamingFields.isEmpty()
                ? RoamingFieldsClosure.legacy(data, declarations)
                : new TreeSet<>(declarations.roamingFields);
    }

    /** The canonical identity known for this resource path, or null before its payload arrives. */
    @Nullable
    public static String identity(ResourceLocation model) {
        var member = model == null ? null : BY_MODEL.get(model);
        return member == null ? null : member.identity();
    }

    /** Resolves only identities from the current catalog; an identity is not guessed from a display path. */
    @Nullable
    public static ResourceLocation resolve(String identity) {
        return identity == null ? null : BY_IDENTITY.get(identity);
    }

    /** CatalogSnapshot.java:89-102. Replacement is allowed only at the exact saved position. */
    @Nullable
    public static ResourceLocation atLocation(@Nullable String value) {
        if (value == null || value.isEmpty()) return null;
        CatalogLocation location;
        try {
            location = CatalogLocation.parse(value);
        } catch (IllegalArgumentException invalid) {
            // Pre-address 1.7 preferences stored an internal ysmu: name; it is not a public position.
            return null;
        }
        for (var entry : BY_MODEL.entrySet()) {
            if (location.equals(
                entry.getValue()
                    .location()))
                return entry.getKey();
        }
        return null;
    }

    /**
     * MinecraftSelectionHost.java:136-151 and DefaultAnimationRuntime.java:64-86 use the effective MAIN set
     * only at runtime. Catalog entries continue to declare their own programs, even when all clips were omitted.
     */
    public static Set<String> allowedFields(ResourceLocation model) {
        var member = model == null ? null : BY_MODEL.get(model);
        if (member == null) return Set.of();
        var fields = member.fields();
        if (INTRINSIC_DEFAULT.equals(model)) return fields;
        var source = BY_MODEL.get(INTRINSIC_DEFAULT);
        if (source == null || fields.containsAll(source.borrowedMain())) return fields;
        var effective = new TreeSet<>(fields);
        effective.addAll(source.borrowedMain());
        return Collections.unmodifiableSet(effective);
    }

    /** DefaultAnimationRuntime.java:77-85. A name already declared by the target occupies its existing slot. */
    public static Set<String> addedBorrowedMainFields(ResourceLocation model, Set<String> additions) {
        var member = model == null ? null : BY_MODEL.get(model);
        if (member == null || INTRINSIC_DEFAULT.equals(model) || additions.isEmpty()) return Set.of();
        var source = BY_MODEL.get(INTRINSIC_DEFAULT);
        if (source == null || source.borrowedMain()
            .isEmpty()) return Set.of();
        var borrowed = new TreeSet<>(source.borrowedMain());
        borrowed.retainAll(additions);
        borrowed.removeAll(member.fields());
        return Collections.unmodifiableSet(borrowed);
    }

    public static void clear() {
        BY_MODEL.clear();
        BY_IDENTITY.clear();
    }

    @Nullable
    private static String declaredIdentity(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            return ModelId.parse(value)
                .toString();
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String payloadIdentity(ModelData data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digestMaps(digest, "geometry", data.getModel());
            if (data.getPlayerPhysics() != null) {
                digestMaps(
                    digest,
                    "physics",
                    Map.of(
                        "main",
                        data.getPlayerPhysics()
                            .encode()));
            }
            digestStructured(digest, "structured-geometry", data.getPreParsedGeometry());
            digestMaps(digest, "texture", data.getTexture());
            digestMaps(digest, "animation", data.getAnimation());
            digestStructured(digest, "structured-animation", data.getPreParsedAnimations());
            digestMaps(digest, "gui", data.getGuiImages());
            for (Map.Entry<String, Map<Integer, byte[]>> base : data.getPbrComponents()
                .entrySet()) {
                put(digest, "pbr/" + base.getKey());
                List<Integer> roles = new ArrayList<>(
                    base.getValue()
                        .keySet());
                Collections.sort(roles);
                for (Integer role : roles) {
                    put(digest, Integer.toString(role));
                    put(
                        digest,
                        base.getValue()
                            .get(role));
                }
            }
            return "hash:" + hex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    // RawModelSource.java:41-48 and ModelHashCanonicalizer.java:35-55 include every source by role.
    // On this port a controller JSON and binary clips can coexist. Encode one structured file at a time.
    private static void digestStructured(MessageDigest digest, String section, Map<String, ?> values) {
        if (values.isEmpty()) return;
        put(digest, section);
        for (String name : new TreeSet<>(values.keySet())) {
            put(digest, name);
            put(digest, GSON.toJson(values.get(name)));
        }
    }

    private static void digestMaps(MessageDigest digest, String section, Map<String, byte[]> values) {
        put(digest, section);
        List<String> names = new ArrayList<>(values.keySet());
        Collections.sort(names);
        for (String name : names) {
            put(digest, name);
            put(digest, values.get(name));
        }
    }

    private static void put(MessageDigest digest, String value) {
        put(digest, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void put(MessageDigest digest, byte[] bytes) {
        int length = bytes == null ? -1 : bytes.length;
        digest.update((byte) (length >>> 24));
        digest.update((byte) (length >>> 16));
        digest.update((byte) (length >>> 8));
        digest.update((byte) length);
        if (bytes != null) digest.update(bytes);
    }

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            out[i * 2] = digits[(bytes[i] >>> 4) & 15];
            out[i * 2 + 1] = digits[bytes[i] & 15];
        }
        return new String(out);
    }
}
