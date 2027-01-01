package com.fox.ysmu.client.sync;

import java.awt.image.BufferedImage;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

import javax.imageio.ImageIO;

import net.minecraft.network.NetworkManager;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;

import rip.ysm.security.YSMByteBuf;

/**
 * 评审 16 的内容投影安全步骤夹具：解析一次、按来源+内容身份缓存、换模型 ID 只换包装不复制内容、
 * 不同来源不可见。不启动客户端、不触发登记回调。
 */
public final class ProjectionCacheCheck {

    private static int passed;

    public static void main(String[] args) throws Exception {
        Path fixture = Files.createTempDirectory("ysmu-projection-");
        try {
            writeFixture(fixture);
            RawYsmModel raw;
            try (YSMFolderDeserializer deserializer = new YSMFolderDeserializer(fixture)) {
                raw = deserializer.deserialize();
            }
            raw.modelId = "source";
            byte[] clear;
            try (YSMByteBuf buffer = YSMBinarySerializer.serialize(raw, 32, true)) {
                clear = buffer.toArray();
            }

            Class<?> client = OpenYsmModelSyncClient.class;
            Class<?> contextType = Class.forName("com.fox.ysmu.client.sync.OpenYsmModelSyncClient$ServerModelContext");
            Constructor<?> contextConstructor = contextType
                .getDeclaredConstructor(long.class, long.class, String.class, int.class, int.class);
            contextConstructor.setAccessible(true);
            Object context = contextConstructor.newInstance(11L, 22L, "model_a", 0, 32);
            Method parse = client.getDeclaredMethod("parseModel", byte[].class, contextType);
            Method cache = client.getDeclaredMethod("cacheProjection", String.class, contextType,
                Class.forName("com.fox.ysmu.client.sync.OpenYsmModelSyncClient$ParsedProjection"));
            Method lookup = client.getDeclaredMethod("projectionFor", String.class, contextType);
            parse.setAccessible(true);
            cache.setAccessible(true);
            lookup.setAccessible(true);

            OpenYsmModelSyncClient.beginConnection(null);
            String source = OpenYsmModelSyncClient.currentSourceKeyForTest();
            Object projection = parse.invoke(null, clear, context);
            check(projection != null, "16 projection parses a sync payload");
            cache.invoke(null, source, context, projection);
            check(lookup.invoke(null, source, context) == projection, "16 same source/content reuses projection");
            check(lookup.invoke(null, "other-source", context) == null, "16 different source cannot see projection");
            OpenYsmModelSyncClient.resetConnectionState();
            OpenYsmModelSyncClient.beginConnection(null);
            check(
                lookup.invoke(null, source, context) == projection,
                "16 same source reconnect keeps the projection");

            NetworkManager firstConnection = new NetworkManager(true);
            NetworkManager secondConnection = new NetworkManager(true);
            OpenYsmModelSyncClient.beginConnection(firstConnection);
            String firstKey = OpenYsmModelSyncClient.currentSourceKeyForTest();
            cache.invoke(null, firstKey, context, projection);
            OpenYsmModelSyncClient.beginConnection(firstConnection);
            check(
                lookup.invoke(null, firstKey, context) == projection,
                "16 reconnecting the same NetworkManager keeps the projection");
            OpenYsmModelSyncClient.beginConnection(secondConnection);
            check(
                lookup.invoke(null, firstKey, context) == null,
                "16 switching source clears the old projection");

            Class<?> projectionType = projection.getClass();
            Method dataFor = projectionType.getDeclaredMethod("dataFor", String.class);
            dataFor.setAccessible(true);
            Field dataField = projectionType.getDeclaredField("data");
            dataField.setAccessible(true);
            ModelData original = (ModelData) dataField.get(projection);
            ModelData alias = (ModelData) dataFor.invoke(projection, "model_b");
            check("model_b".equals(alias.getModelId()), "16 alias gets the current model ID");
            check(original.getTexture() == alias.getTexture(), "16 alias shares immutable texture bytes");
            check(original.getModel() == alias.getModel(), "16 alias shares immutable geometry bytes");
            System.out.println("PROJECTION_CACHE_RESULT pass=" + passed + " fail=0");
        } finally {
            deleteTree(fixture);
        }
    }

    private static void writeFixture(Path dir) throws Exception {
        String geometry = "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":"
            + "{\"identifier\":\"geometry.projection\",\"texture_width\":16,\"texture_height\":16},"
            + "\"bones\":[{\"name\":\"body\",\"pivot\":[0,0,0],\"cubes\":[{\"origin\":[-4,0,-2],"
            + "\"size\":[8,12,4],\"uv\":[0,0]}]}]}]}";
        Files.writeString(dir.resolve("main.json"), geometry, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("arm.json"), geometry, StandardCharsets.UTF_8);
        ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), "png",
            dir.resolve("skin.png")
                .toFile());
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path item : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(item);
            }
        }
    }
}
