package com.fox.ysmu.model.resource.mxc;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.Writer;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawProperties;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawSubEntity;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonWriter;

/**
 * BuiltinModelIndex.java:63-90,241-265,317-365,415-427. The 1.7 builtin index covers folder bytes,
 * so the animation contract is generated separately with the same parser and wire writer as the
 * candidate. A server's mutable custom/default is never proof.
 */
public final class DefaultAnimationProfile {

    private static final String DEFAULT = "/assets/ysmu/builtin/default/";
    private static final String HISTORY = "/assets/ysmu/default-animation-history.json";
    static final String INDEX = "/assets/ysmu/default-animation-index.json";
    private static final int FORMAT_VERSION = 1;
    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private final Map<Key, String> current;
    private final Map<Key, Set<String>> accepted;
    private final String profileHash;
    private final byte[] currentSummary;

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

    /**
     * BuiltinModelIndex.java:234-239 and SessionCollectionPublication.java:92-100,351-372.
     * The full publication carries exactly the current BLAKE3 hashes, in unsigned UTF-8 key order. Keep this
     * independent of the deduplication profile, which also accepts historical clips. A missing contract emits no bytes,
     * distinct from a valid empty collection (four-byte count zero).
     */
    public static ByteBuffer currentSummary() {
        return builtin().summary();
    }

    /** BuiltinModelIndex.java:415-427. Cache eligibility also depends on accepted historical payloads. */
    public static String importProfileHash() {
        return builtin().profileHash;
    }

    /**
     * RawModelAssembler.java:256-272,350-365 and BuiltinModelIndex.java:251-267. Filter each file
     * separately before the runtime overlays files by name. An empty set disappears, while the
     * replacement target, its full match list and controllers still belong to the model.
     * Only called on newly parsed raw sources, never on a published model or a compiled container.
     */
    public static void filterImported(RawYsmModel model) throws IOException {
        filterImported(model, model.modelId, ignored -> {});
    }

    public static void filterImported(RawYsmModel model, String source, Consumer<Diagnostic> diagnostics)
        throws IOException {
        filterImported(model, source, diagnostics, true);
    }

    /**
     * RawModelAssembler.java:256-272,350-365,471-478 and BuiltinModelIndex.java:251-267 filter the
     * parsed clips and write only the retained ones. The 1.7 folder scanner also keeps the original
     * bytes for legacy JSON metadata. On a fresh parse every source key and particle flag is already
     * in the structured file. Leave the bytes untouched and use RawYsmModelAdapter.toLegacyFolderData
     * if the scan needs that channel, including after a binary write failure.
     */
    public static void filterParsedFolder(RawYsmModel model, String source, Consumer<Diagnostic> diagnostics)
        throws IOException {
        filterImported(model, source, diagnostics, false);
    }

    private static void filterImported(RawYsmModel model, String source, Consumer<Diagnostic> diagnostics,
        boolean updateSourceJson) throws IOException {
        var profile = builtin();
        if (profile.profileHash == null) return;
        // RawModelAssembler.java:471-478,667-669 routes recovered syntax to that model's diagnostics.
        var writer = new MxcProgramWriter(model.properties, source, diagnostics);
        profile.filterFiles(writer, model.mainEntity.animationFiles, null, updateSourceJson);
        profile.filterReplacements(writer, "vehicle", model.vehicles.values(), updateSourceJson);
        profile.filterReplacements(writer, "projectile", model.projectiles.values(), updateSourceJson);
    }

    private void filterReplacements(MxcProgramWriter writer, String kind, Iterable<RawSubEntity> targets,
        boolean updateSourceJson) throws IOException {
        for (var target : targets) {
            if (target.animationFiles.isEmpty() || target.matchIds == null || target.matchIds.length == 0) continue;
            String domain = replacementDomain(kind, Arrays.asList(target.matchIds));
            filterFiles(writer, target.animationFiles, domain, updateSourceJson);
        }
    }

    private void filterFiles(MxcProgramWriter writer, Map<String, RawAnimationFile> files, String replacementDomain,
        boolean updateSourceJson) throws IOException {
        var entries = files.entrySet()
            .iterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            String set = replacementDomain == null ? entry.getKey() : "main";
            String domain = replacementDomain == null ? playerDomain(set) : replacementDomain;
            filterFile(writer, domain, set, entry.getValue(), updateSourceJson);
            if (entry.getValue().animations.isEmpty()) entries.remove();
        }
    }

    // LegacyManifestBuilder.java:41-62 synthesizes a raw manifest for the flat layout. Its 1.7
    // file-list reader keeps the original bytes for untouched files, including its legacy recovery
    // for malformed JSON (the client isolates those files individually).
    public static byte[] filterLegacyAnimation(String set, String replacementDomain, byte[] source) {
        var profile = builtin();
        if (source == null || profile.profileHash == null) return source;
        try {
            var file = YSMFolderDeserializer.parseAnimations(source, false);
            file.sourceJson = source;
            String domain = replacementDomain == null ? playerDomain(set) : replacementDomain;
            profile.filterFile(new MxcProgramWriter(new RawProperties()), domain, set, file, true);
            return file.animations.isEmpty() ? null : file.sourceJson;
        } catch (IOException | RuntimeException malformed) {
            return source;
        }
    }

    private void filterFile(MxcProgramWriter writer, String domain, String set, RawAnimationFile file,
        boolean updateSourceJson) throws IOException {
        JsonObject source = null;
        boolean changed = false;
        var clips = file.animations.values()
            .iterator();
        while (clips.hasNext()) {
            var clip = clips.next();
            if (!accepted.containsKey(new Key(domain, clip.name))) continue;
            // AnimationProto has no fields for the 1.7 engine's playback overrides or JSON particle
            // keyframes. Its hash alone cannot establish equivalence for a clip using those extensions.
            if (clip.animSpeed != null || clip.animTimeUpdate != null || clip.hasParticleEffects) continue;
            byte[] payload = writer.animation(clip, MxcProgramWriter.animationPath(file, set, clip.name))
                .encode();
            if (!accepts(domain, clip.name, payload)) continue;
            // A general caller may have supplied source JSON independently of the parsed fields.
            if (updateSourceJson && file.sourceJson != null) {
                if (source == null) source = json(file.sourceJson);
                var animations = source.getAsJsonObject("animations");
                var original = animations.get(clip.name);
                if (original != null && original.isJsonObject()
                    && original.getAsJsonObject()
                        .has("particle_effects"))
                    continue;
                animations.remove(clip.name);
            }
            clips.remove();
            changed = true;
        }
        // General imports and flat file lists expose these bytes directly to their callers.
        if (changed && source != null) file.sourceJson = source.toString()
            .getBytes(StandardCharsets.UTF_8);
    }

    /**
     * ModelRenderTargetLoader.java:530-536 and BuiltinModelIndex.java:269-275. Validate each actual
     * intrinsic default clip before binding. Historical matches only qualify for deduplication.
     */
    public static void requireCurrent(RawYsmModel model) throws IOException {
        var profile = builtin();
        if (profile.profileHash == null) throw new IOException("Builtin animation index unavailable");
        var writer = new MxcProgramWriter(model);
        for (var entry : model.mainEntity.animationFiles.entrySet()) {
            profile.requireCurrent(writer, playerDomain(entry.getKey()), entry.getKey(), entry.getValue());
        }
        profile.requireReplacements(writer, "vehicle", model.vehicles.values());
        profile.requireReplacements(writer, "projectile", model.projectiles.values());
    }

    private void requireReplacements(MxcProgramWriter writer, String kind, Iterable<RawSubEntity> targets)
        throws IOException {
        for (var target : targets) {
            if (target.animationFiles.isEmpty()) continue;
            if (target.matchIds == null) throw new IOException("Missing builtin " + kind + " matches");
            String domain = replacementDomain(kind, Arrays.asList(target.matchIds));
            for (var entry : target.animationFiles.entrySet()) {
                requireCurrent(writer, domain, entry.getKey(), entry.getValue());
            }
        }
    }

    private void requireCurrent(MxcProgramWriter writer, String domain, String set, RawAnimationFile file)
        throws IOException {
        for (var animation : file.animations.values()) {
            var key = new Key(domain, animation.name);
            byte[] payload = writer.animation(animation, MxcProgramWriter.animationPath(file, set, animation.name))
                .encode();
            if (!isCurrent(key, payload)) throw new IOException("Builtin default animation hash mismatch: " + key);
        }
    }

    ByteBuffer summary() {
        return ByteBuffer.wrap(currentSummary)
            .asReadOnlyBuffer();
    }

    private static byte[] encodeSummary(Map<Key, String> current) throws IOException {
        var ordered = new TreeMap<byte[], String>(Arrays::compareUnsigned);
        for (var item : current.entrySet()) {
            var key = item.getKey();
            byte[] name = (key.domain() + "\0" + key.name()).getBytes(StandardCharsets.UTF_8);
            if (ordered.put(name, item.getValue()) != null) throw new IOException("Duplicate default " + key);
        }
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(ordered.size());
            for (var item : ordered.entrySet()) {
                out.writeInt(item.getKey().length);
                out.write(item.getKey());
                out.write(HEX.parseHex(item.getValue()));
            }
        }
        return bytes.toByteArray();
    }

    // DefaultAnimationKey.java:31-44. Keep the server-side encoder independent of client classes.
    static String playerDomain(String set) {
        return "fp_arm".equals(set) ? "player/first-person" : "player/main";
    }

    public static String replacementDomain(String kind, Iterable<String> matches) {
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
            var profile = load(DefaultAnimationProfile.class.getResource(INDEX));
            ysmu.LOG.info("MXC default animation profile {} ({} clips)", profile.profileHash, profile.current.size());
            return profile;
        } catch (IOException | RuntimeException failure) {
            // Same recovery as the legacy builtin index. No contract means no safe removals.
            ysmu.LOG.warn("Cannot verify built-in animations, disabling remote catalogs and retaining clips", failure);
            return new DefaultAnimationProfile();
        }
    }

    // ModelSystem.java:55-69. Do not recover from a broken production index by trusting the raw
    // files it was meant to check. A direct 1.7 IDE launch may skip processResources altogether.
    private static DefaultAnimationProfile load(URL index) throws IOException {
        if (index == null) {
            var manifest = DefaultAnimationProfile.class.getResource(DEFAULT + "ysm.json");
            if (manifest != null && "file".equals(manifest.getProtocol())) return materialize();
            throw new IOException("Missing " + INDEX);
        }
        try (var reader = new InputStreamReader(index.openStream(), StandardCharsets.UTF_8)) {
            return readIndex(reader);
        }
    }

    // BuiltinModelMaterializer.java:125-145. Only the build and unprocessed resource directories
    // need to parse and compile the builtin clips to produce the profile.
    static DefaultAnimationProfile materialize() throws IOException {
        var manifest = json(resource(DEFAULT + "ysm.json"));
        var properties = manifest.getAsJsonObject("properties");
        var raw = new RawProperties();
        // RawModelAssembler.java:86,127-131 and ModelProperties.java:43-44,63-64.
        if (properties != null) {
            var origin = properties.get(properties.has("origin_ver") ? "origin_ver" : "originVer");
            if (origin != null && !origin.isJsonNull()
                && !origin.getAsString()
                    .isBlank()) {
                raw.originVer = origin.getAsString();
            }
            var merge = properties.get("merge_multiline_expr");
            if (merge != null && !merge.isJsonNull()) raw.mergeMultilineExpr = merge.getAsBoolean();
        }
        var writer = new MxcProgramWriter(raw);
        var files = manifest.getAsJsonObject("files");
        var current = new TreeMap<Key, String>();
        // RawModelAssembler.java:66-67,256-274 selects only supported sets, just like the folder reader.
        var animations = files.getAsJsonObject("player")
            .getAsJsonObject("animation");
        if (animations != null) {
            for (String set : YSMFolderDeserializer.PLAYER_MAIN_ANIMATION_TYPES) {
                var path = animations.get(set);
                if (path == null || path.isJsonNull()) continue;
                collect(current, playerDomain(set), path.getAsString(), raw, writer);
            }
        }
        for (String kind : Set.of("vehicle", "projectile")) {
            var targets = files.get(kind + "s");
            if (targets == null || targets.isJsonNull()) continue;
            // ModelFilesWarper.java:58-81,94-101. The object key appends one match, even when
            // the target already declares a match list. Array elements use only their own list.
            if (targets.isJsonObject()) {
                for (var entry : targets.getAsJsonObject()
                    .entrySet()) {
                    collectReplacement(current, kind, entry.getValue(), entry.getKey(), raw, writer);
                }
            } else {
                for (var element : targets.getAsJsonArray()) {
                    collectReplacement(current, kind, element, null, raw, writer);
                }
            }
        }
        // RawModelAssembler.java:319-323. The deprecated standalone target has its own match
        // vector and is additional to the projectiles list, without an implicit object key.
        if (files.has("arrow")) collectReplacement(current, "projectile", files.get("arrow"), null, raw, writer);
        return new DefaultAnimationProfile(current, readHistory());
    }

    // BuiltinModelIndex.java:317-325. Only the history file is optional. Malformed files still fail.
    private static JsonObject readHistory() throws IOException {
        try (var stream = DefaultAnimationProfile.class.getResourceAsStream(HISTORY)) {
            if (stream != null) return json(stream.readAllBytes());
            var empty = new JsonObject();
            empty.add("animations", new JsonArray());
            return empty;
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

    // RawModelAssembler.java:334-341 skips absent targets, empty match lists and blank animation paths.
    private static void collectReplacement(Map<Key, String> current, String kind, JsonElement entry, String objectKey,
        RawProperties raw, MxcProgramWriter writer) throws IOException {
        if (entry.isJsonNull()) return;
        var target = entry.getAsJsonObject();
        var path = target.get("animation");
        if (path == null || path.isJsonNull()
            || path.getAsString()
                .isBlank())
            return;
        var matches = new ArrayList<String>();
        var declared = target.get("match");
        if (declared != null && !declared.isJsonNull()) {
            for (var match : declared.getAsJsonArray()) matches.add(match.getAsString());
        }
        if (objectKey != null) matches.add(objectKey);
        if (!matches.isEmpty()) collect(current, replacementDomain(kind, matches), path.getAsString(), raw, writer);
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
        currentSummary = new byte[0];
    }

    // BuiltinModelIndex.java:99-114,160-172,367-413. Only a canonical, internally consistent
    // contract can be used to drop clips or advertise the current table to the other endpoint.
    static DefaultAnimationProfile readIndex(Reader input) throws IOException {
        JsonElement document;
        try {
            document = new JsonParser().parse(input);
        } catch (JsonParseException failure) {
            throw new IOException("Invalid builtin animation index JSON", failure);
        }
        if (!document.isJsonObject()) throw new IOException("Invalid builtin animation index");
        var root = document.getAsJsonObject();
        var version = root.get("formatVersion");
        var animations = root.get("defaultAnimations");
        if (root.entrySet()
            .size() != 3 || version == null
            || !version.isJsonPrimitive()
            || !version.getAsJsonPrimitive()
                .isNumber()
            || !Integer.toString(FORMAT_VERSION)
                .equals(version.getAsString())
            || animations == null
            || !animations.isJsonArray()) {
            throw new IOException("Invalid builtin animation index format");
        }
        var current = new TreeMap<Key, String>();
        var entries = new TreeMap<Key, Set<String>>();
        for (var item : animations.getAsJsonArray()) {
            if (!item.isJsonObject()) throw new IOException("Invalid builtin animation entry");
            var entry = item.getAsJsonObject();
            var key = readKey(entry);
            if (entry.entrySet()
                .size() != 4
                || (!entries.isEmpty() && entries.lastKey()
                    .compareTo(key) >= 0)) {
                throw new IOException("Invalid, duplicate or unordered builtin animation " + key);
            }
            String hash = string(entry.get("currentPayloadHash"));
            var hashes = new TreeSet<String>();
            readHashes(entry.get("acceptedPayloadHashes"), key, hashes, true);
            if (!hashes.contains(hash)) throw new IOException("Missing current animation hash " + key);
            current.put(key, hash);
            entries.put(key, hashes);
        }
        var profile = new DefaultAnimationProfile(current, entries);
        if (!profile.profileHash.equals(string(root.get("dedupProfileHash")))) {
            throw new IOException("Builtin animation dedup profile hash mismatch");
        }
        return profile;
    }

    // BuiltinModelIndex.java:182-213. Map.copyOf and Set.copyOf do not preserve iteration order.
    void writeIndex(Writer output) throws IOException {
        var writer = new JsonWriter(output);
        writer.setIndent("  ");
        writer.beginObject();
        writer.name("formatVersion")
            .value(FORMAT_VERSION);
        writer.name("defaultAnimations")
            .beginArray();
        for (var entry : new TreeMap<>(current).entrySet()) {
            var key = entry.getKey();
            writer.beginObject();
            writer.name("domain")
                .value(key.domain());
            writer.name("name")
                .value(key.name());
            writer.name("currentPayloadHash")
                .value(entry.getValue());
            writer.name("acceptedPayloadHashes")
                .beginArray();
            for (String hash : new TreeSet<>(accepted.get(key))) writer.value(hash);
            writer.endArray();
            writer.endObject();
        }
        writer.endArray();
        writer.name("dedupProfileHash")
            .value(profileHash);
        writer.endObject();
        writer.flush();
        output.write('\n');
    }

    DefaultAnimationProfile(Map<Key, String> current, JsonObject history) throws IOException {
        this(current, mergeHistory(current, history));
    }

    private static TreeMap<Key, Set<String>> mergeHistory(Map<Key, String> current, JsonObject history)
        throws IOException {
        var entries = new TreeMap<Key, Set<String>>();
        // BuiltinModelIndex.java:39,343-361,404-413 accepts only canonical lowercase 256-bit hashes.
        for (var item : current.entrySet()) {
            if (!HASH.matcher(item.getValue())
                .matches()) throw new IOException("Invalid current hash " + item.getKey());
            entries.put(item.getKey(), new TreeSet<>());
        }
        if (history.entrySet()
            .size() != 1 || !history.has("animations")
            || !history.get("animations")
                .isJsonArray()) {
            throw new IOException("Invalid animation history");
        }
        Key previous = null;
        for (var item : history.getAsJsonArray("animations")) {
            if (!item.isJsonObject()) throw new IOException("Invalid animation history entry");
            var entry = item.getAsJsonObject();
            var key = readKey(entry);
            var hashes = entries.get(key);
            if (entry.entrySet()
                .size() != 3 || hashes == null
                || (previous != null && previous.compareTo(key) >= 0)) {
                throw new IOException("Unknown, duplicate or unordered animation history " + key);
            }
            previous = key;
            readHashes(entry.get("payloadHashes"), key, hashes, false);
        }
        current.forEach(
            (key, hash) -> entries.get(key)
                .add(hash));
        return entries;
    }

    private static Key readKey(JsonObject entry) throws IOException {
        try {
            return new Key(string(entry.get("domain")), string(entry.get("name")));
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid default animation key", failure);
        }
    }

    private static void readHashes(JsonElement values, Key key, Set<String> hashes, boolean ordered)
        throws IOException {
        if (values == null || !values.isJsonArray()) throw new IOException("Invalid animation hashes " + key);
        String previous = null;
        for (var value : values.getAsJsonArray()) {
            String hash = string(value);
            if (!HASH.matcher(hash)
                .matches() || !hashes.add(hash) || (ordered && previous != null && previous.compareTo(hash) >= 0)) {
                throw new IOException("Invalid, duplicate or unordered animation hash " + key);
            }
            previous = hash;
        }
    }

    private DefaultAnimationProfile(Map<Key, String> current, TreeMap<Key, Set<String>> entries) throws IOException {
        this.current = Map.copyOf(current);
        var profile = new ByteArrayOutputStream();
        var merged = new HashMap<Key, Set<String>>();
        for (var item : entries.entrySet()) {
            var key = item.getKey();
            var hashes = item.getValue();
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
        currentSummary = encodeSummary(this.current);
    }

    private static String string(JsonElement field) throws IOException {
        if (field == null || !field.isJsonPrimitive()
            || !field.getAsJsonPrimitive()
                .isString()) {
            throw new IOException("Invalid default animation text");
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
