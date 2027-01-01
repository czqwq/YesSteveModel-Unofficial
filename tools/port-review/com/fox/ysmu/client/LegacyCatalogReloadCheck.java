package com.fox.ysmu.client;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.format.Type;

/**
 * 评审 16：legacy 加密缓存和 OpenYSM 缓存都要通过各自的文件关联进入可重建门，
 * 目录载荷在登记后即可丢弃，第一次展示再从缓存重读。
 */
public final class LegacyCatalogReloadCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("LEGACY_CATALOG_RELOAD_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() {
        ResourceLocation legacyId = new ResourceLocation("ysmu", "legacy_reload_fixture");
        ResourceLocation openYsmId = new ResourceLocation("ysmu", "openysm_reload_fixture");

        ClientModelManager.rememberLegacyModelCache(legacyId, "legacy_fixture");
        check(
            ClientModelManager.hasReloadableClientCache(legacyId),
            "16 legacy cache association is reloadable");

        ClientModelManager.rememberOpenYsmModelCache(openYsmId, "0/openysm_fixture");
        check(
            ClientModelManager.hasReloadableClientCache(openYsmId),
            "16 OpenYSM cache association is reloadable");

        Map<String, byte[]> geometry = new LinkedHashMap<>();
        geometry.put("main", new byte[] { 1 });
        Map<String, byte[]> textures = new LinkedHashMap<>();
        textures.put("skin.png", new byte[] { 2 });
        ModelData data = new ModelData(
            "legacy_reload_fixture",
            Type.FOLDER,
            geometry,
            textures,
            Collections.emptyMap(),
            Collections.emptyMap(),
            WheelDeclarations.empty(),
            Collections.emptyMap(),
            Collections.emptyMap());
        ClientModelManager.registerAll(data, "l:legacy_fixture");
        check(
            ClientModelManager.catalogHasContentForTest(legacyId),
            "16 legacy registration keeps catalog content before the mark");

        ClientModelManager.markCatalogContentReloadable(data);
        check(
            !ClientModelManager.catalogHasContentForTest(legacyId),
            "16 legacy catalog content is dropped once reloadable");
        check(
            ClientModelManager.isModelAvailable(legacyId),
            "16 legacy catalog still answers as available while content is reloadable");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
