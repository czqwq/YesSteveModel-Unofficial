package com.fox.ysmu.model.catalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Connection catalog mapping between the user's resource path and upstream's model-owned identity.
 *
 * <p>
 * Upstream ModelManifest.declaredModelId and RawModelAssembler.java:154-171 preserve an authored
 * {@code owner/name@version}, otherwise derive {@code hash:<BLAKE3-256(source aggregate)>}. This 1.7.10
 * adapter receives already-decoded payloads rather than the source VFS, so legacy payloads without that
 * field use a SHA-256 of their available semantic files; authored identities remain byte-for-byte upstream.
 * The mapping is rebuilt with each server model catalog and never substitutes a path-derived identity.
 */
public final class ModelIdentities {

    // These serializations are private identity/variable-name inputs, never protocol JSON. Native decoding can
    // materialize non-finite sentinel values, which Gson's default wire serializer correctly rejects.
    private static final Gson GSON = new GsonBuilder().serializeSpecialFloatingPointValues()
        .create();
    private static final Pattern ROAMING = Pattern
        .compile("(?i)\\bv\\s*\\.\\s*roaming\\s*\\.\\s*([a-z_][a-z0-9_]{0,31})\\b");
    private static final Map<ResourceLocation, String> BY_MODEL = new ConcurrentHashMap<>();
    private static final Map<String, ResourceLocation> BY_IDENTITY = new ConcurrentHashMap<>();
    private static final Map<ResourceLocation, Set<String>> ROAMING_FIELDS = new ConcurrentHashMap<>();

    private ModelIdentities() {}

    public static void accept(ResourceLocation model, WheelDeclarations.Values declarations, ModelData data) {
        if (model == null || data == null) return;
        String identity = declaredIdentity(declarations == null ? null : declarations.stableModelId);
        if (identity == null) identity = payloadIdentity(data);
        String previous = BY_MODEL.put(model, identity);
        if (previous != null && !previous.equals(identity)) BY_IDENTITY.remove(previous, model);
        BY_IDENTITY.putIfAbsent(identity, model);
        Set<String> fields = new LinkedHashSet<>();
        if (declarations != null && declarations.roamingFields != null) fields.addAll(declarations.roamingFields);
        for (Map.Entry<String, byte[]> entry : data.getAnimation()
            .entrySet()) scan(fields, entry.getValue());
        for (Map.Entry<String, RawYsmModel.RawAnimationFile> entry : data.getPreParsedAnimations()
            .entrySet()) {
            scan(
                fields,
                GSON.toJson(entry.getValue())
                    .getBytes(StandardCharsets.UTF_8));
        }
        if (declarations != null) {
            for (RawYsmModel.ExtraAnimationButton button : declarations.buttons) {
                if (button == null || button.forms == null) continue;
                for (RawYsmModel.ConfigForm form : button.forms) if (form != null) scan(fields, form.defaultValue);
            }
        }
        ROAMING_FIELDS.put(model, Collections.unmodifiableSet(fields));
    }

    /** The canonical identity known for this resource path, or null before its payload arrives. */
    @Nullable
    public static String identity(ResourceLocation model) {
        return model == null ? null : BY_MODEL.get(model);
    }

    /** Resolves only identities from the current catalog; an identity is not guessed from a display path. */
    @Nullable
    public static ResourceLocation resolve(String identity) {
        return identity == null ? null : BY_IDENTITY.get(identity);
    }

    public static Set<String> allowedFields(ResourceLocation model) {
        return model == null ? Set.of() : ROAMING_FIELDS.getOrDefault(model, Set.of());
    }

    public static void clear() {
        BY_MODEL.clear();
        BY_IDENTITY.clear();
        ROAMING_FIELDS.clear();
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
            if (data.getModel()
                .isEmpty()
                && !data.getPreParsedGeometry()
                    .isEmpty()) {
                digestMaps(digest, "structured-geometry", jsonBytes(data.getPreParsedGeometry()));
            }
            digestMaps(digest, "texture", data.getTexture());
            digestMaps(digest, "animation", data.getAnimation());
            if (data.getAnimation()
                .isEmpty()
                && !data.getPreParsedAnimations()
                    .isEmpty()) {
                digestMaps(digest, "structured-animation", jsonBytes(data.getPreParsedAnimations()));
            }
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

    private static Map<String, byte[]> jsonBytes(Map<String, ?> values) {
        Map<String, byte[]> result = new java.util.TreeMap<>();
        for (Map.Entry<String, ?> entry : values.entrySet()) {
            result.put(
                entry.getKey(),
                GSON.toJson(entry.getValue())
                    .getBytes(StandardCharsets.UTF_8));
        }
        return result;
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

    private static void scan(Set<String> fields, byte[] source) {
        if (source == null || source.length == 0) return;
        scan(fields, new String(source, StandardCharsets.UTF_8));
    }

    private static void scan(Set<String> fields, String source) {
        if (source == null || source.isEmpty()) return;
        Matcher matcher = ROAMING.matcher(source);
        while (matcher.find()) fields.add(
            matcher.group(1)
                .toLowerCase(java.util.Locale.ROOT));
    }
}
