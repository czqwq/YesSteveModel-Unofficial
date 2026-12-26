package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fox.ysmu.model.resource.RawSoundFile;
import com.fox.ysmu.model.resource.RoamingFieldsClosure;
import com.fox.ysmu.model.resource.SupportedAudioProbe;
import com.fox.ysmu.util.Md5Utils;

/** ModelFileView.java:80-117. Only the verified manifest and the chunk table are needed for lookup. */
public final class ModelManifestLookup {

    record Target(String id, int kind, int definition, List<String> roamingFields, List<String> matches,
        Map<String, Texture> textures) {

        // ClientCatalogProjection.java:79-91 and RenderTargetView.java:56-65. The 1.7 adapter
        // resolves tags and entity ids later. Keep the original declarations for that lookup.
        boolean canMatchEntity() {
            if (kind == 1 || textures.isEmpty()) return false;
            for (var match : matches) if (!match.isBlank()) return true;
            return false;
        }
    }

    record Image(int blobId, String format, int width, int height, int frames) {}

    record Texture(Image uv, Image normal, Image specular) {}

    record Author(String name, Image avatar) {}

    record Sound(byte[] head, int channels, long frames, List<Integer> chunkIds) {

        Sound {
            head = head.clone();
            chunkIds = List.copyOf(chunkIds);
        }

        @Override
        public byte[] head() {
            return head.clone();
        }
    }

    // ModelFileView.java:80-117. Unlike the upstream parsed manifest, MixelMessage charges every
    // nested read against a shared mutable budget. Keep these descriptors local to one deep read.
    static final class Parsed {

        final MixelMessage info;
        final MixelMessage properties;
        private final String modelId;
        final MixelMessage settings;
        final MixelMessage metadata;
        final List<MixelMessage> authors;
        final Map<String, MixelMessage> targets = new LinkedHashMap<>();
        private final MixelMessage common;

        Parsed(MxcContainer container) throws IOException {
            var manifest = container.manifestMessage();
            info = manifest.message(3);
            properties = info.message(2);
            modelId = requireIdentity(container, properties);
            settings = info.message(3);
            metadata = info.has(4) ? info.message(4) : null;
            authors = metadata == null ? List.of() : metadata.messages(4);
            common = manifest.message(2);
            for (var descriptor : manifest.messages(1)) {
                String id = descriptor.text(1);
                if (id.isBlank() || targets.put(id, descriptor) != null)
                    throw new IOException("Invalid MXC target id/kind");
            }
        }
    }

    final Image foreground;
    final Image background;
    final List<Author> authors;
    final String modelId;
    final int strings;
    final Map<String, Target> targets;
    final Map<String, Sound> sounds;
    private final String defaultTexture;
    private final Map<Integer, String> blobRoles = new HashMap<>();

    ModelManifestLookup(MxcContainer container) throws IOException {
        this(container, new Parsed(container));
    }

    ModelManifestLookup(MxcContainer container, Parsed parsed) throws IOException {
        modelId = parsed.modelId;
        var settings = parsed.settings;
        defaultTexture = settings.has(4) ? settings.text(4) : null;
        // ModelFileView.java:95-98,199-209. Direct source admission separately requires a thumbnail.
        checkPreview(container, "thumb-button", parsed.info.integer(6), "preview");
        checkPreview(container, "thumb-icon", parsed.info.integer(7), "icon");
        // ModelFileView.java:140-154. Snapshot the scalar descriptors without retaining a reader.
        foreground = settings.has(7) ? image(settings.message(7)) : null;
        background = settings.has(8) ? image(settings.message(8)) : null;
        var authorList = new ArrayList<Author>();
        for (var author : parsed.authors) {
            authorList.add(new Author(author.text(1), author.has(5) ? image(author.message(5)) : null));
        }
        authors = List.copyOf(authorList);
        strings = parsed.common.unsignedInteger(2);
        if (strings != 0) requireRole(strings, "strings");
        sounds = readSounds(container, parsed.common);
        var byId = new LinkedHashMap<String, Target>();
        for (var entry : parsed.targets.entrySet()) {
            byId.put(entry.getKey(), readTarget(entry.getKey(), entry.getValue()));
        }
        targets = Collections.unmodifiableMap(byId);
        if (!targets.containsKey("player")) throw new IOException("MXC player assets missing");
    }

    // ModelFileView.java:84-88. c0fff0bc wrote raw hash bytes. 3ec70681 and subsequent releases
    // carry canonical ASCII ModelIds. The selected container profile determines which one is legal.
    static String requireIdentity(MxcContainer container, MixelMessage properties) throws IOException {
        if (container.hasTextIdentity()) {
            if (!properties.text(1)
                .equals(container.modelHash())) throw new IOException("MXC manifest identity mismatch");
        } else {
            byte[] identity = properties.bytes(1);
            if (identity.length != 32 || !Md5Utils.toHexString(identity)
                .equals(container.modelHash())) throw new IOException("MXC manifest identity mismatch");
        }
        return container.modelId();
    }

    private static void checkPreview(MxcContainer container, String chunk, int source, String label)
        throws IOException {
        if (source > 2 || (source != 0) != container.has(chunk))
            throw new IOException("MXC " + label + " source and image chunk do not match");
    }

    // ModelFileView.java:102-116,167-197 and RenderTargetView.java:32-42. Preserve manifest
    // iteration order for the first-texture fallback, independently of physical blob order.
    private Target readTarget(String id, MixelMessage descriptor) throws IOException {
        int kind = descriptor.integer(2);
        if (kind != 1 && kind != 3 && kind != 4) throw new IOException("Invalid MXC target id/kind");
        if ("player".equals(id) != (kind == 1)) throw new IOException("Invalid MXC player target");
        var fields = descriptor.texts(8);
        RoamingFieldsClosure.requireDeclaration(id, fields);
        int definition = descriptor.unsignedInteger(4);
        requireRole(definition, "definition");
        var textures = new LinkedHashMap<String, Texture>();
        for (var entry : descriptor.messages(5)) {
            String name = entry.text(1);
            var set = entry.message(2);
            var texture = new Texture(
                image(set.message(1)),
                set.has(2) ? image(set.message(2)) : null,
                set.has(3) ? image(set.message(3)) : null);
            if (name.isEmpty() || textures.put(name, texture) != null)
                throw new IOException("Invalid MXC texture name");
        }
        if (kind == 1 && textures.isEmpty()) throw new IOException("MXC player assets missing");
        return new Target(
            id,
            kind,
            definition,
            List.copyOf(fields),
            List.copyOf(descriptor.texts(3)),
            Collections.unmodifiableMap(textures));
    }

    private Image image(MixelMessage descriptor) throws IOException {
        int id = descriptor.unsignedInteger(1);
        requireRole(id, "image");
        return new Image(id, descriptor.text(2), descriptor.integer(3), descriptor.integer(4), descriptor.integer(5));
    }

    // ModelFileView.java:119-165. Check the entire manifest, even when only one target is loaded.
    // A zero reference has no role and will fail blobName if the consumer requests that asset.
    private void requireRole(int id, String role) throws IOException {
        String old = blobRoles.putIfAbsent(id, role);
        if (id != 0 && old != null && !old.equals(role)) throw new IOException("MXC blob has conflicting roles");
    }

    Set<Integer> referencedBlobs() {
        return Collections.unmodifiableSet(blobRoles.keySet());
    }

    // ServerAssetTransfers.java:907-933. A blob's image role alone is insufficient for ICON access.
    // Only the two GUI declarations and the original author avatars can name a presentation blob.
    Set<String> presentationNames(MxcContainer container) throws IOException {
        var names = new HashSet<String>();
        if (container.has("thumb-icon")) names.add("thumb-icon");
        addImageName(container, names, foreground);
        addImageName(container, names, background);
        for (var author : authors) addImageName(container, names, author.avatar());
        return Set.copyOf(names);
    }

    private static void addImageName(MxcContainer container, Set<String> names, Image image) throws IOException {
        if (image == null) return;
        var name = MxcContainer.blobName(image.blobId());
        if (container.has(name)) names.add(name);
    }

    // SoundMedia.java:43-90,234-251 and CommonAssetView.java:20-36. Check every locator without
    // fetching media. Within a single verified table the ordered ids identify the exact same locators.
    private Map<String, Sound> readSounds(MxcContainer container, MixelMessage common) throws IOException {
        var sounds = new LinkedHashMap<String, Sound>();
        var byStorage = new HashMap<List<Integer>, Sound>();
        for (var descriptor : common.messages(1)) {
            String name = descriptor.text(1);
            if (name.isEmpty() || sounds.containsKey(name)) throw new IOException("Invalid MXC sound name");
            int channels = descriptor.integer(3);
            long frames = descriptor.number(5);
            var ids = descriptor.unsignedIntegers(7);
            if (!"OGG_OPUS".equals(descriptor.text(2)) || ids.isEmpty()
                || channels != 1 && channels != 2
                || descriptor.number(4) != 48_000
                || frames <= 0) throw new IOException("Invalid MXC Opus descriptor: " + name);
            byte[] head = descriptor.bytes(6);
            SupportedAudioProbe.validateOpusHead(head, channels);
            var unique = new HashSet<Integer>();
            for (int id : ids) {
                if (!unique.add(id)) throw new IOException("Duplicate MXC sound chunk");
                requireRole(id, "sound");
                var chunk = container.chunkInfo(MxcContainer.blobName(id));
                if (!chunk.encoding()
                    .isEmpty() || chunk.decoded() != 0 || chunk.flags() != 0)
                    throw new IOException("MXC sound chunk is not direct media storage");
                if (unique.size() > 1 && chunk.size() > RawSoundFile.REGULAR_CHUNK_LIMIT)
                    throw new IOException("MXC sound chunk exceeds regular limit");
            }
            var sound = byStorage.get(ids);
            if (sound == null) {
                sound = new Sound(head, channels, frames, ids);
                byStorage.put(sound.chunkIds(), sound);
            } else if (sound.channels() != channels || sound.frames() != frames || !Arrays.equals(sound.head, head)) {
                throw new IOException("Conflicting MXC sound descriptors");
            }
            sounds.put(name, sound);
        }
        return Collections.unmodifiableMap(sounds);
    }

    /**
     * manifest/manifest.proto:12 and manifest/asset/common.proto:9. The scanner only needs to know
     * whether any sound is declared. Do not rebuild every target and texture on an index hit. Cold
     * admission validates each descriptor in readSounds, and replay checks the full source digest.
     */
    public static boolean hasSounds(MxcContainer container) throws IOException {
        return container.manifestMessage()
            .message(2)
            .has(1);
    }

    public static String chooseTexture(MxcContainer container, String targetId, String requested) throws IOException {
        var view = container.manifestView();
        return view.chooseTexture(view.target(targetId), requested);
    }

    // AnimatableEntity.java:767-769 and RenderTargetChunkPlan.java:19-35. Only the player exposes
    // switchable skins in the 1.7 runtime. Each replacement requests its own default texture set.
    Map<String, Texture> runtimeTextures(Target target) throws IOException {
        var textures = target.textures();
        if (target.kind() == 1) return textures;
        if (!target.canMatchEntity()) return Map.of();
        var name = chooseTexture(target, "");
        return Map.of(name, textures.get(name));
    }

    // ModelManifestLookup.java:13-37. An explicit name must match exactly. Only an absent or blank
    // request can fall back to the model's declared default, then the first texture of this target.
    String chooseTexture(Target target, String requested) throws IOException {
        var textures = target.textures();
        if (requested != null && !requested.isBlank()) {
            if (!textures.containsKey(requested)) throw new IllegalArgumentException(
                "Unknown texture " + requested + " for render target " + target.id());
            return requested;
        }
        if (defaultTexture != null && textures.containsKey(defaultTexture)) return defaultTexture;
        if (textures.isEmpty()) throw new IllegalArgumentException("Render target has no texture: " + target.id());
        return textures.keySet()
            .iterator()
            .next();
    }

    Target target(String id) {
        var target = targets.get(id);
        if (target == null) throw new IllegalArgumentException("Unknown render target: " + id);
        return target;
    }
}
