package com.fox.ysmu.client;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.imageio.ImageIO;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.format.Type;

/**
 * 评审 16 的目录/内容分离夹具：注册只建立目录投影，不 park 几何；第一次 ensureGeometry 才激活运行时构建。
 * 不启动客户端、不执行 tick/GL；只验证目录态与激活态的边界。
 */
public final class CatalogProjectionCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            byte[] png = png();
            ModelData first = model("catalog_one", png);
            ModelData second = model("catalog_two", png);

            ResourceLocation firstId = new ResourceLocation("ysmu", "catalog_one");
            ResourceLocation secondId = new ResourceLocation("ysmu", "catalog_two");
            ClientModelManager.registerAll(first, "o:catalog-one", false);
            ClientModelManager.registerAll(second, "o:catalog-two", false);

            check(ClientModelManager.catalogHasContentForTest(firstId), "16 registration creates a catalog entry");
            check(!ClientModelManager.pendingGeometryForTest(firstId), "16 catalog entry does not park geometry");
            check(!ClientModelManager.isModelPublished(firstId), "16 catalog entry is not published before first use");

            check(!ClientModelManager.ensureGeometry(firstId), "16 first view submits the geometry build");
            check(ClientModelManager.pendingGeometryForTest(firstId), "16 first view parks runtime geometry");
            check(ClientModelManager.catalogHasContentForTest(secondId), "16 unviewed second model stays catalog-only");
            check(!ClientModelManager.pendingGeometryForTest(secondId), "16 unviewed second model stays unparked");

            ModelData third = model("catalog_three", png);
            ResourceLocation thirdId = new ResourceLocation("ysmu", "catalog_three");
            ClientModelManager.registerAll(third, "o:catalog-three", false);
            ClientModelManager.markCatalogContentReloadable(thirdId);
            check(!ClientModelManager.catalogHasContentForTest(thirdId), "16 reloadable catalog content can be dropped");
            check(ClientModelManager.isModelAvailable(thirdId), "16 dropped content still keeps the catalog ID available");

            System.out.println("CATALOG_PROJECTION_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static ModelData model(String id, byte[] png) {
        String geometry = "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":"
            + "{\"identifier\":\"geometry.catalog\",\"texture_width\":16,\"texture_height\":16},"
            + "\"bones\":[{\"name\":\"body\",\"pivot\":[0,0,0],\"cubes\":[{\"origin\":[-4,0,-2],"
            + "\"size\":[8,12,4],\"uv\":[0,0]}]}]}]}";
        Map<String, byte[]> geo = new LinkedHashMap<>();
        geo.put("main", geometry.getBytes(StandardCharsets.UTF_8));
        geo.put("arm", geometry.getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> textures = new LinkedHashMap<>();
        textures.put("skin.png", png);
        return new ModelData(id, Type.FOLDER, geo, textures, Collections.emptyMap());
    }

    private static byte[] png() throws Exception {
        BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
