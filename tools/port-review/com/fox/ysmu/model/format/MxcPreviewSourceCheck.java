package com.fox.ysmu.model.format;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.fox.ysmu.model.PreviewPublicationCheck;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewSource;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcModelExporter;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.model.resource.mxc.RenderTargetChunkPlan;

/** ServerAssetTransfers.java:476-504,526-561. Exercise the primary reader independently of the thumbnail probe. */
public final class MxcPreviewSourceCheck {

    private static final String NAME = "fixture";
    private static final String CACHE = "00000000000000010000000000000002";
    private static final ModelId ID = ModelId.parse("Review/Preview@1.2.3");
    private static final UUID PLAYER = new UUID(0, 7);
    private static int checks;

    private MxcPreviewSourceCheck() {}

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("ysmu-mxc-preview-");
        try {
            run(root);
        } finally {
            try (var files = Files.list(root)) {
                for (var file : files.toList()) Files.delete(file);
            }
            Files.delete(root);
        }
        System.out.println("MXC_PREVIEW_SOURCE_RESULT pass=" + checks + " fail=0");
    }

    private static void run(Path root) throws Exception {
        Path file = fixture(root);
        byte[] bytes = Files.readAllBytes(file);
        var container = new MxcContainer(bytes);
        var full = MxcModelReader.read(container);
        full.modelId = NAME;
        var info = RawYsmModelAdapter.toServerModelInfo(full, NAME);
        info.setMd5("a".repeat(32));
        info.setMxcSource(new MxcCatalogSource(ModelIndexCache.Source.of(ModelIndexCache.Scanner.OPEN_YSM, root, file),
            container));
        var open = new OpenYsmSyncInfo(NAME, CACHE, 1, 2, 32, false);
        var key = PreviewKey.of(NAME, info, open);
        var legacy = PreviewKey.of(NAME, info, null);
        var store = new PreviewStore(root);
        byte[] blue = Files.readAllBytes(root.resolve("blue.png"));
        byte[] red = Files.readAllBytes(root.resolve("red.png"));
        check(Arrays.equals(blue, store.readPublished(key, info.getThumbnail(), false)), "embedded image wins");
        check(!Arrays.equals(blue, red) && full.mainEntity.textures.keySet().iterator().next().equals("blue"),
            "first skin differs from declared default");
        byte[] payload = PreviewSource.read(key, info, open, PLAYER, ID).encode(key);
        var preview = PreviewSource.decode(key, payload);
        check(ID.toString().equals(preview.identity()) && preview.disableRotation(), "model identity and rotation");
        check(Arrays.equals(red, preview.diffuse()) && Arrays.equals(red, preview.components().get(1))
            && Arrays.equals(red, preview.components().get(2)), "declared default and its two PBR components");
        String geometry = new String(preview.geometry(), StandardCharsets.UTF_8);
        check(!geometry.contains("ysm_extra_info") && !geometry.contains("PRIVATE_METADATA")
            && !geometry.contains("PRIVATE_EXPORT"), "preview excludes private data");
        check(Arrays.equals(payload, PreviewSource.project(full).encode(key)), "same projection as full admission");
        check(Arrays.equals(red, PreviewSource.read(legacy, info, null, PLAYER, ID).diffuse()), "legacy registration");
        reject(() -> PreviewSource.decode(legacy, payload), "transfer under a different registration");
        reject(() -> PreviewSource.read(legacy, info, open, PLAYER, ID), "stale key");
        reject(() -> PreviewSource.read(key, info, open, PLAYER, null), "missing catalog identity");
        reject(() -> PreviewSource.read(key, info, open, PLAYER, ModelId.parse("Review/Other")), "wrong model identity");
        reject(() -> PreviewSource.read(key, info, new OpenYsmSyncInfo("other", CACHE, 1, 2, 32, false), PLAYER, ID),
            "mismatched registration with the same hashes");
        reject(() -> PreviewSource.read(key, info, new OpenYsmSyncInfo(NAME, "0".repeat(32), 1, 2, 32, false), PLAYER,
            ID), "mismatched cache name");

        var primary = RenderTargetChunkPlan.chunks(container, "player", null);
        var alternate = RenderTargetChunkPlan.chunks(container, "player", "blue");
        int selected = primary.stream().filter(chunk -> !alternate.contains(chunk)).findFirst().orElseThrow().offset();
        int unused = alternate.stream().filter(chunk -> !primary.contains(chunk)).findFirst().orElseThrow().offset();
        PreviewPublicationCheck.icons(info, open, container);
        change(file, bytes, container.chunkInfo("thumb-icon").offset());
        reject(() -> PreviewPublicationCheck.icons(info, open, container), "damaged presentation icon");
        change(file, bytes, unused);
        check(Arrays.equals(payload, PreviewSource.read(key, info, open, PLAYER, ID).encode(key)), "unused skin skipped");
        change(file, bytes, container.chunkInfo("thumb-button").offset());
        reject(() -> store.readPublished(key, info.getThumbnail(), false), "damaged embedded thumbnail");
        check(Arrays.equals(red, PreviewSource.read(key, info, open, PLAYER, ID).diffuse()), "primary skips thumbnail");
        change(file, bytes, selected);
        reject(() -> PreviewSource.read(key, info, open, PLAYER, ID), "changed default skin");
        change(file, bytes, 0);
        reject(() -> PreviewSource.read(key, info, open, PLAYER, ID), "replaced prefix");
        Files.write(file, Arrays.copyOf(bytes, bytes.length - 1));
        reject(() -> PreviewSource.read(legacy, info, null, PLAYER, ID), "truncated source");
        Files.write(file, bytes);
        check(Arrays.equals(payload, PreviewSource.read(key, info, open, PLAYER, ID).encode(key)), "restored source");
    }

    private static Path fixture(Path root) throws IOException {
        for (String file : List.of("models/main.json", "models/arm.json", "textures/blue.png", "textures/red.png",
            "avatar/dm.png", "avatar/gsl.png")) {
            String resource = "/assets/ysmu/builtin/misc/3_default_boy/" + file;
            try (var input = MxcPreviewSourceCheck.class.getResourceAsStream(resource)) {
                if (input == null) throw new IOException("Missing " + resource);
                Files.copy(input, root.resolve(Path.of(file).getFileName()));
            }
        }
        Files.writeString(root.resolve("ysm.json"), """
            {"spec":2,"owner":"Review","name":"Preview","version":"1.2.3",
             "metadata":{"name":"PRIVATE_METADATA","authors":[{"name":"Author","avatar":"dm.png"}]},
             "properties":{"default_texture":"red","disable_preview_rotation":true,"icon":"blue.png",
               "gui_foreground":"gsl.png","gui_background":"blue.png"},
             "files":{"player":{"model":{"main":"main.json","arm":"arm.json"},
               "texture":["blue.png",{"uv":"red.png","normal":"red.png","specular":"red.png"}]}}}
            """);
        try (var reader = new YSMFolderDeserializer(root)) {
            return MxcModelExporter.export(reader.deserialize(), Files.readAllBytes(root.resolve("blue.png")),
                root.resolve(NAME + ".mxc"), "PRIVATE_EXPORT", MxcModelExporter.Commit::run);
        }
    }

    private static void change(Path file, byte[] original, int offset) throws IOException {
        byte[] changed = original.clone();
        changed[offset] ^= 1;
        Files.write(file, changed);
    }

    @FunctionalInterface
    private interface Operation {
        void run() throws Exception;
    }

    private static void reject(Operation operation, String message) throws Exception {
        try {
            operation.run();
        } catch (IOException expected) {
            checks++;
            return;
        }
        throw new AssertionError("Accepted " + message);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }
}
