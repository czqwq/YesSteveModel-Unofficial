package com.fox.ysmu.client.sync;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;

/** 评审 16：加密目录侧车的加密往返、目录字段和轻量 ModelData 夹具。 */
public final class CatalogSidecarCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            byte[] previous = ServerModelManager.OPEN_YSM_SERVER_KEY;
            byte[] serverKey = new byte[56];
            for (int i = 0; i < serverKey.length; i++) serverKey[i] = (byte) (i * 11 + 5);
            ServerModelManager.OPEN_YSM_SERVER_KEY = serverKey;
            try {
                run();
            } finally {
                ServerModelManager.OPEN_YSM_SERVER_KEY = previous;
            }
            System.out.println("CATALOG_SIDECAR_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() {
        ModelData data = new ModelData(
            "sidecar_model",
            Type.FOLDER,
            Collections.emptyMap(),
            new LinkedHashMap<>(Map.of("skin.png", new byte[] { 1 })),
            Collections.emptyMap(),
            Collections.emptyMap(),
            WheelDeclarations.empty(),
            Collections.emptyMap(),
            Map.of("home", "https://example.invalid"),
            "idle",
            true,
            Map.of("zh_cn", Map.of("metadata.name", "侧车")));
        List<RawYsmModel.RawMetadata.Author> authors = new ArrayList<>();
        Map<String, Integer> sounds = new LinkedHashMap<>();
        sounds.put("attack", 128);
        Map<String, RawYsmModel.RawDataFile> functions = new LinkedHashMap<>();

        CatalogSidecar.write(11L, 22L, data, authors, sounds, functions);
        CatalogSidecar.StoredCatalog read = CatalogSidecar.read(11L, 22L);
        check(read != null, "16 encrypted sidecar round trips");
        check("sidecar_model".equals(read.modelId), "16 sidecar keeps model id");
        check(read.textures.contains("skin.png"), "16 sidecar keeps texture names");
        check("idle".equals(read.previewAnimation) && read.disablePreviewRotation,
            "16 sidecar keeps preview metadata");
        check(read.soundNames.get("attack") == 128, "16 sidecar keeps sound names");

        ModelData catalog = read.toCatalogData();
        check("sidecar_model".equals(catalog.getModelId()), "16 catalog model id");
        check(catalog.getPlayerTextureNames()
            .contains("skin.png"), "16 catalog texture list");
        check(catalog.getModel()
            .isEmpty() && catalog.getAnimation()
                .isEmpty(), "16 catalog payload has no geometry/animation");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
