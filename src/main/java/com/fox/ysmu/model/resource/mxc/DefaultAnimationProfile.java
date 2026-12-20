package com.fox.ysmu.model.resource.mxc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawProperties;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * BuiltinModelIndex.java:63-90,241-265,317-365,415-427. The 1.7 builtin index covers folder bytes.
 * Materialize the separate MXC contract from the shipped resources on first export, using the same
 * animation parser and wire writer as the candidate. A server's mutable custom/default is never proof.
 */
final class DefaultAnimationProfile {

    private static final String DEFAULT = "/assets/ysmu/builtin/default/";
    private static final String HISTORY = "/assets/ysmu/default-animation-history.json";
    private static final HexFormat HEX = HexFormat.of();
    private final Map<Key, String> current;
    private final Map<Key, Set<String>> accepted;
    private final String profileHash;

    record Key(String domain, String name) implements Comparable<Key> {

        Key {
            if (domain.isBlank() || name.isBlank()) throw new IllegalArgumentException("Empty default animation key");
        }

        @Override
        public int compareTo(Key other) {
            int order = domain.compareTo(other.domain);
            return order == 0 ? name.compareTo(other.name) : order;
        }
    }

    private static class Holder {

        private static final DefaultAnimationProfile INSTANCE = load();
    }

    static DefaultAnimationProfile builtin() {
        return Holder.INSTANCE;
    }

    // DefaultAnimationKey.java:31-44. Keep the server-side encoder independent of client classes.
    static String playerDomain(String set) {
        return "fp_arm".equals(set) ? "player/first-person" : "player/main";
    }

    static String replacementDomain(String kind, Iterable<String> matches) {
        var sorted = new ArrayList<String>();
        matches.forEach(sorted::add);
        sorted.sort(String::compareTo);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(
                String.join("\0", sorted)
                    .getBytes(StandardCharsets.UTF_8));
            return "render_target_kind_" + kind + "/" + HEX.formatHex(hash, 0, 8) + "/main";
        } catch (NoSuchAlgorithmException failure) {
            throw new AssertionError(failure);
        }
    }

    private static DefaultAnimationProfile load() {
        try {
            var manifest = json(resource(DEFAULT + "ysm.json"));
            var properties = manifest.getAsJsonObject("properties");
            var raw = new RawProperties();
            raw.originVer = properties.get("origin_ver")
                .getAsString();
            raw.mergeMultilineExpr = properties.get("merge_multiline_expr")
                .getAsBoolean();
            var writer = new MxcProgramWriter(raw);
            var files = manifest.getAsJsonObject("files");
            var current = new TreeMap<Key, String>();
            for (var entry : files.getAsJsonObject("player")
                .getAsJsonObject("animation")
                .entrySet()) {
                collect(
                    current,
                    playerDomain(entry.getKey()),
                    entry.getValue()
                        .getAsString(),
                    raw,
                    writer);
            }
            for (String kind : Set.of("vehicle", "projectile")) {
                if (!files.has(kind + "s")) continue;
                for (var element : files.getAsJsonArray(kind + "s")) {
                    var target = element.getAsJsonObject();
                    if (!target.has("animation")) continue;
                    var matches = new ArrayList<String>();
                    for (var match : target.getAsJsonArray("match")) matches.add(match.getAsString());
                    if (matches.isEmpty()) continue;
                    collect(
                        current,
                        replacementDomain(kind, matches),
                        target.get("animation")
                            .getAsString(),
                        raw,
                        writer);
                }
            }
            var profile = new DefaultAnimationProfile(current, json(resource(HISTORY)));
            ysmu.LOG.info("MXC default animation profile {} ({} clips)", profile.profileHash, current.size());
            return profile;
        } catch (IOException | RuntimeException failure) {
            // Same recovery as the legacy builtin index. No contract means no safe removals.
            ysmu.LOG.warn("Cannot verify built-in MXC animation profile, retaining exported clips", failure);
            return new DefaultAnimationProfile();
        }
    }

    private static byte[] resource(String path) throws IOException {
        try (var stream = DefaultAnimationProfile.class.getResourceAsStream(path)) {
            if (stream == null) throw new IOException("Missing " + path);
            return stream.readAllBytes();
        }
    }

    private static JsonObject json(byte[] data) {
        return new JsonParser().parse(new String(data, StandardCharsets.UTF_8))
            .getAsJsonObject();
    }

    // BuiltinModelMaterializer.java:125-145 hashes a single AnimationProto including its name.
    private static void collect(Map<Key, String> current, String domain, String path, RawProperties raw,
        MxcProgramWriter writer) throws IOException {
        var file = YSMFolderDeserializer.parseAnimations(resource(DEFAULT + path), raw.mergeMultilineExpr);
        for (var animation : file.animations.values()) {
            var key = new Key(domain, animation.name);
            byte[] payload = writer.animation(animation, path + "#animation/" + animation.name)
                .encode();
            String hash = HEX.formatHex(MxcContainerWriter.hash(payload));
            String previous = current.putIfAbsent(key, hash);
            if (previous != null && !previous.equals(hash)) throw new IOException("Conflicting default " + key);
        }
    }

    private DefaultAnimationProfile() {
        current = Map.of();
        accepted = Map.of();
        profileHash = null;
    }

    DefaultAnimationProfile(Map<Key, String> current, JsonObject history) throws IOException {
        this.current = Map.copyOf(current);
        var entries = new TreeMap<Key, Set<String>>();
        for (var item : current.entrySet()) entries.put(item.getKey(), new TreeSet<>());
        if (history.entrySet()
            .size() != 1 || !history.has("animations")
            || !history.get("animations")
                .isJsonArray()) {
            throw new IOException("Invalid animation history");
        }
        Key previous = null;
        for (var item : history.getAsJsonArray("animations")) {
            var entry = item.getAsJsonObject();
            var key = new Key(string(entry.get("domain")), string(entry.get("name")));
            var hashes = entries.get(key);
            if (entry.entrySet()
                .size() != 3 || !entry.has("payloadHashes")
                || hashes == null
                || (previous != null && previous.compareTo(key) >= 0)) {
                throw new IOException("Unknown, duplicate or unordered animation history " + key);
            }
            previous = key;
            for (var hash : entry.getAsJsonArray("payloadHashes")) {
                String text = string(hash);
                if (text.length() != 64 || !hashes.add(HEX.formatHex(HEX.parseHex(text)))) {
                    throw new IOException("Invalid or duplicate history hash " + key);
                }
            }
        }
        var profile = new ByteArrayOutputStream();
        var merged = new HashMap<Key, Set<String>>();
        for (var item : entries.entrySet()) {
            var key = item.getKey();
            var hashes = item.getValue();
            hashes.add(current.get(key));
            merged.put(key, Set.copyOf(hashes));
            profile.write(
                key.domain()
                    .getBytes(StandardCharsets.UTF_8));
            profile.write(0);
            profile.write(
                key.name()
                    .getBytes(StandardCharsets.UTF_8));
            profile.write(0);
            for (String hash : hashes) profile.write(HEX.parseHex(hash));
        }
        accepted = Map.copyOf(merged);
        profileHash = HEX.formatHex(MxcContainerWriter.hash(profile.toByteArray()));
    }

    private static String string(JsonElement field) throws IOException {
        if (field == null || !field.isJsonPrimitive()
            || !field.getAsJsonPrimitive()
                .isString()) {
            throw new IOException("Invalid animation history text");
        }
        return field.getAsString();
    }

    boolean accepts(String domain, String name, byte[] payload) {
        var hashes = accepted.get(new Key(domain, name));
        return hashes != null && hashes.contains(HEX.formatHex(MxcContainerWriter.hash(payload)));
    }

    boolean isCurrent(Key key, byte[] payload) {
        return HEX.formatHex(MxcContainerWriter.hash(payload))
            .equals(current.get(key));
    }

    String profileHash() {
        return profileHash;
    }
}
