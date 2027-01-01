package com.fox.ysmu.perf;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;

import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YsmCrypt;

/**
 * 生成性能对照用的现代 .ysm 语料：一个最小文件夹模型序列化成格式 32，再按不同文件名加密复制。
 * 只用于离线基准，不进入生产源码集。
 *
 * <p>用法：{@code generateModernBenchmark <target-dir> <count>}。</p>
 */
public final class ModernModelFixtureGenerator {

    private ModernModelFixtureGenerator() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("usage: <target-dir> <count>");
        }
        Path target = Path.of(args[0]);
        int count = Integer.parseInt(args[1]);
        Files.createDirectories(target);
        ServerModelManager.reloadPacks();

        Path fixture = Files.createTempDirectory("ysmu-modern-bench-");
        try {
            writeFolderFixture(fixture);
            RawYsmModel raw;
            try (YSMFolderDeserializer deserializer = new YSMFolderDeserializer(fixture)) {
                raw = deserializer.deserialize();
            }
            raw.modelId = "bench";
            // A real .ysm has a little-endian format dword before the body; the sync serializer omits it.
            // This fixture has no animations, so the sync/non-sync animation-record difference does not apply.
            raw.mainEntity.animationFiles.clear();
            raw.mainEntity.animationControllerFiles.clear();
            byte[] body;
            try (YSMByteBuf buffer = YSMBinarySerializer.serialize(raw, 32, true)) {
                body = buffer.toArray();
            }
            byte[] clear = new byte[4 + body.length];
            clear[0] = 32;
            System.arraycopy(body, 0, clear, 4, body.length);
            for (int i = 0; i < count; i++) {
                byte[] encrypted = YsmCrypt.encryptYsmFile(clear);
                Files.write(target.resolve(String.format("model_%03d.ysm", i)), encrypted);
            }
            System.out.println(
                "MODERN_BENCH_FIXTURE count=" + count + " clearBytes=" + clear.length + " target=" + target);
        } finally {
            deleteTree(fixture);
        }
    }

    private static void writeFolderFixture(Path dir) throws Exception {
        String geometry = "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":"
            + "{\"identifier\":\"geometry.bench\",\"texture_width\":16,\"texture_height\":16},"
            + "\"bones\":[{\"name\":\"body\",\"pivot\":[0,0,0],\"cubes\":[{\"origin\":[-4,0,-2],"
            + "\"size\":[8,12,4],\"uv\":[0,0]}]}]}]}";
        Files.writeString(dir.resolve("main.json"), geometry, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("arm.json"), geometry, StandardCharsets.UTF_8);
        byte[] png = new byte[] { (byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 13, 'I', 'H', 'D', 'R',
            0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0, 0, 0, 0, 0 };
        Files.write(dir.resolve("skin.png"), png);
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path item : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(item);
            }
        }
    }
}
