package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fox.ysmu.model.resource.mxc.ModelManifestLookup.Texture;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;

/** RenderTargetChunkPlan.java:19-60. Planning does not read any payload outside the metadata prefix. */
public final class RenderTargetChunkPlan {

    private RenderTargetChunkPlan() {}

    public static List<Chunk> chunks(MxcContainer container, String targetId, String textureName) throws IOException {
        var view = container.manifestView();
        var target = view.target(targetId);
        String selected = view.chooseTexture(target, textureName);
        var descriptors = new LinkedHashMap<String, Chunk>();
        addBlob(descriptors, container, target.definition());
        addTexture(
            descriptors,
            container,
            target.textures()
                .get(selected));
        // AssetFileView.java:105-108,140-145. The 1.7 reader supports the entire uint32 blob id range.
        if (view.strings != 0) addBlob(descriptors, container, view.strings);
        for (var sound : view.sounds.values()) addBlob(
            descriptors,
            container,
            sound.chunkIds()
                .get(0));
        return sorted(descriptors);
    }

    /**
     * RenderTargetChunkPlan.java:19-40 and ClientAssetRepository.java:523-555. The 1.7 renderer
     * publishes player skins, selectable replacements and complete sounds together. Follow positive
     * render references so a shared image remains available whenever a selected skin needs it.
     */
    public static List<Chunk> runtimeChunks(MxcContainer container) throws IOException {
        var view = container.manifestView();
        var descriptors = new LinkedHashMap<String, Chunk>();
        for (var target : view.targets.values()) {
            var textures = view.runtimeTextures(target);
            if (textures.isEmpty()) continue;
            addBlob(descriptors, container, target.definition());
            for (var texture : textures.values()) addTexture(descriptors, container, texture);
        }
        if (view.strings != 0) addBlob(descriptors, container, view.strings);
        for (var sound : view.sounds.values()) {
            for (int id : sound.chunkIds()) addBlob(descriptors, container, id);
        }
        return sorted(descriptors);
    }

    /**
     * ModelFileView.java:119-154,332-368 and RawModelAssembler.java:420-430. Publish all manifest blobs
     * and the named images present in this representation. Opaque extensions are only needed for re-export.
     */
    public static List<Chunk> publicationChunks(MxcContainer container) throws IOException {
        var view = container.manifestView();
        var descriptors = new LinkedHashMap<String, Chunk>();
        if (container.has("thumb-button")) add(descriptors, container.chunkInfo("thumb-button"));
        if (container.has("thumb-icon")) add(descriptors, container.chunkInfo("thumb-icon"));
        for (int id : view.referencedBlobs()) addBlob(descriptors, container, id);
        return sorted(descriptors);
    }

    private static void addTexture(Map<String, Chunk> descriptors, MxcContainer container, Texture texture)
        throws IOException {
        addBlob(
            descriptors,
            container,
            texture.uv()
                .blobId());
        if (texture.normal() != null) addBlob(
            descriptors,
            container,
            texture.normal()
                .blobId());
        if (texture.specular() != null) addBlob(
            descriptors,
            container,
            texture.specular()
                .blobId());
    }

    private static void addBlob(Map<String, Chunk> descriptors, MxcContainer container, int id) throws IOException {
        add(descriptors, container.chunkInfo(MxcContainer.blobName(id)));
    }

    static void add(Map<String, Chunk> descriptors, Chunk chunk) throws IOException {
        var previous = descriptors.putIfAbsent(chunk.name(), chunk);
        if (previous != null && (previous.offset() != chunk.offset() || previous.size() != chunk.size()
            || previous.decoded() != chunk.decoded()
            || !previous.encoding()
                .equals(chunk.encoding())
            || !Arrays.equals(previous.hash(), chunk.hash()))) {
            throw new IOException("Conflicting target chunk: " + chunk.name());
        }
    }

    private static List<Chunk> sorted(Map<String, Chunk> descriptors) {
        return descriptors.values()
            .stream()
            .sorted(Comparator.comparing(Chunk::name))
            .toList();
    }
}
