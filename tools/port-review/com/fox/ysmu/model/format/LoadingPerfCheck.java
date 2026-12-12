package com.fox.ysmu.model.format;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.ClientPackInfo;
import com.fox.ysmu.client.ClientPackRegistry;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;

import rip.ysm.algorithms.YsmZstd;
import rip.ysm.security.YSMClientCache;
import rip.ysm.security.YsmCrypt;

/**
 * 评审 03/04/06a/07/08 的可重复夹具。
 *
 * <p>
 * 不启动客户端、不联网：现代 .ysm 只写到短头能识别的程度，索引命中在解析之前返回；本地缓存用例走真实的
 * 签名/转码/解密函数。计数来自 {@link LoadingPerf}，因此"热启动只整读一次"是可断言的，而不是只看日志。
 * </p>
 */
public final class LoadingPerfCheck {

    private static int passed;

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("ysmu-loading-perf-");
        try {
            Path root = Files.createDirectories(temp.resolve("custom"));
            checkSoundPolicyChangesCacheIdentity();
            checkModernHotReloadReadsSourceOnce(root, temp);
            checkIndexSaveSkipsUnchanged(temp);
            checkWhitespaceProbe(temp);
            checkLegacyScannerSkipsModernHeader(root);
            checkLegacyHeaderStillScanned(root);
            checkVerifiedLocalClientCacheHit(temp);
            checkZstdOwnedPathPreservesPublicSemantics();
            checkTextureConversionMemo();
            checkImagesAreLazy();
            System.out.println("LOADING_PERF_RESULT pass=" + passed + " fail=0");
        } finally {
            deleteTree(temp);
        }
    }

    /** 03：声音策略是载荷的一部分，必须进入传输缓存身份。 */
    private static void checkSoundPolicyChangesCacheIdentity() {
        boolean previous = Config.ACCEPT_SOUND_FX;
        try {
            Config.ACCEPT_SOUND_FX = true;
            String withSound = ModelCacheWriter.hashSourceFor(null, "same-content");
            Config.ACCEPT_SOUND_FX = false;
            String withoutSound = ModelCacheWriter.hashSourceFor(null, "same-content");
            check(!withSound.equals(withoutSound), "03 sound policy participates in cache identity");
        } finally {
            Config.ACCEPT_SOUND_FX = previous;
        }
    }

    /** 13：索引内容/作用域未变时不再重写侧车。 */
    private static void checkIndexSaveSkipsUnchanged(Path temp) throws Exception {
        Path cacheDir = temp.resolve("cache").resolve("server");
        Path index = cacheDir.resolve(ModelIndexCache.INDEX_FILE_NAME);
        byte[] before = Files.readAllBytes(index);
        FileTime modified = Files.getLastModifiedTime(index);
        ModelIndexCache cache = new ModelIndexCache(cacheDir, "perf-check", "server-key-fp", "password-fp");
        cache.load();
        check(cache.save(), "13 unchanged index save accepted");
        check(Arrays.equals(before, Files.readAllBytes(index)), "13 unchanged index keeps identical bytes");
        check(
            modified.equals(Files.getLastModifiedTime(index)),
            "13 unchanged index is not rewritten");
    }

    /** 13：空白判定不再整读大 JSON，但仍能区分"只有空白"和"有内容"。 */
    private static void checkWhitespaceProbe(Path temp) throws Exception {
        Path blank = Files.createDirectories(temp.resolve("blank_probe"));
        Files.writeString(blank.resolve("main.json"), " ".repeat(8192));
        Files.writeString(blank.resolve("arm.json"), "{}");
        Files.write(blank.resolve("skin.png"), new byte[] { 1 });
        check(!FolderFormat.isModelDirectory(blank), "13 whitespace-only main.json is rejected without a full read");

        Path model = Files.createDirectories(temp.resolve("model_probe"));
        Files.writeString(model.resolve("main.json"), "\n\t{\"minecraft:geometry\":[]}");
        Files.writeString(model.resolve("arm.json"), "{}");
        Files.write(model.resolve("skin.png"), new byte[] { 1 });
        check(FolderFormat.isModelDirectory(model), "13 non-blank main.json is still accepted");
    }

    /** 04：有有效索引的现代 .ysm 热启动只整读源文件一次（源指纹），而不是扫描器各读一次。 */
    private static void checkModernHotReloadReadsSourceOnce(Path root, Path temp) throws Exception {
        Path source = root.resolve("modern_hot.ysm");
        Files.write(source, modernHeaderBytes(256));
        String modelId = "modern_hot";
        long hash1 = 0x1234_5678_9abc_def0L;
        long hash2 = 0x0fed_cba9_8765_4321L;
        byte[] serverKey = new byte[56];
        for (int i = 0; i < serverKey.length; i++) {
            serverKey[i] = (byte) (i * 13 + 3);
        }
        byte[] clear = "index-hit-cache".getBytes(StandardCharsets.UTF_8);
        byte[] cacheBytes = YsmCrypt.encryptServerCache(clear, serverKey, hash1, hash2);
        Path cacheDir = Files.createDirectories(temp.resolve("cache").resolve("server"));
        String cacheFileName = String.format("%016x%016x", hash1, hash2);
        Files.write(cacheDir.resolve(cacheFileName), cacheBytes);

        ModelIndexCache cache = new ModelIndexCache(cacheDir, "perf-check", "server-key-fp", "password-fp");
        ModelIndexCache.Source modelSource = ModelIndexCache.Source.of(ModelIndexCache.Scanner.OPEN_YSM, root, source);
        ServerModelInfo info = new ServerModelInfo(new LinkedHashSet<>(List.of("skin.png")), Type.FOLDER);
        OpenYsmSyncInfo sync = new OpenYsmSyncInfo(modelId, cacheFileName, hash1, hash2, 32, false);
        cache.record(modelSource, modelId, info, sync, null);
        check(cache.save(), "04 index fixture saved");

        boolean previousProtocol = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL;
        Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = true;
        ModelIndexCache reloaded = new ModelIndexCache(cacheDir, "perf-check", "server-key-fp", "password-fp");
        reloaded.load();
        ModelIndexCache.install(reloaded);
        try {
            LoadingPerf.snapshotAndReset();
            OpenYsmFormat.cacheAllModels(root);
            LoadingPerf.Snapshot hit = LoadingPerf.snapshotAndReset();
            check(hit.indexHits == 1, "04 hot modern model took the index hit");
            check(hit.sourceFullReads == 1, "04 hot modern model read the source fully once, got " + hit.sourceFullReads);
            check(hit.sourceHeaderReads == 1, "04 hot modern model used one short header read");
            check(hit.indexSourceReadBytes == Files.size(source), "04 full read was the fingerprint read");
        } finally {
            ModelIndexCache.uninstall();
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = previousProtocol;
        }
    }

    /** 04：legacy 扫描器只看短头就放弃现代容器，零整读、零解包。 */
    private static void checkLegacyScannerSkipsModernHeader(Path root) throws Exception {
        Path source = root.resolve("modern_hot.ysm");
        check(Files.isRegularFile(source), "modern fixture exists");
        LoadingPerf.snapshotAndReset();
        YsmFormat.cacheAllModels(root);
        LoadingPerf.Snapshot skipped = LoadingPerf.snapshotAndReset();
        check(skipped.sourceFullReads == 0, "04 legacy scanner skipped modern source without a full read");
        check(skipped.sourceHeaderReads == 1, "04 legacy scanner used one header read");
    }

    /** 04 的反向保护：真正的 legacy YSGP 头仍由 legacy 扫描器读取，不能被短头分流误杀。 */
    private static void checkLegacyHeaderStillScanned(Path root) throws Exception {
        Path source = root.resolve("legacy_probe.ysm");
        byte[] legacy = new byte[32];
        legacy[0] = 'Y';
        legacy[1] = 'S';
        legacy[2] = 'G';
        legacy[3] = 'P';
        legacy[4] = 0;
        legacy[5] = 0;
        legacy[6] = 0;
        legacy[7] = 1;
        Files.write(source, legacy);
        LoadingPerf.snapshotAndReset();
        YsmFormat.cacheAllModels(root);
        LoadingPerf.Snapshot scanned = LoadingPerf.snapshotAndReset();
        check(scanned.sourceFullReads == 1, "04 legacy YSGP header is still read by the legacy scanner");
        Files.deleteIfExists(source);
    }

    /** 06a：有效 client/0 命中不读服务端缓存、不转码、不重写；损坏条目回退。 */
    private static void checkVerifiedLocalClientCacheHit(Path temp) throws Exception {
        byte[] serverKey = new byte[56];
        for (int i = 0; i < serverKey.length; i++) {
            serverKey[i] = (byte) (i * 7 + 11);
        }
        byte[] clientKey = OpenYsmModelSyncServer.createClientCacheKey(serverKey);
        long hash1 = 0x1111_2222_3333_4444L;
        long hash2 = 0x5555_6666_7777_8888L;
        byte[] clear = "local-cache-payload".getBytes(StandardCharsets.UTF_8);
        byte[] serverCache = YsmCrypt.encryptServerCache(clear, serverKey, hash1, hash2);
        YsmCrypt.TranscodeResult transcoded = YsmCrypt
            .transcodeServerDataToClientCacheWithClear(serverCache, serverKey, clientKey, hash1, hash2);
        byte[] clientCache = transcoded.clientCache();
        check(Arrays.equals(clear, transcoded.clearPayload()), "06b transcode returns the clear payload directly");
        check(
            Arrays.equals(clear, YsmCrypt.read(clientCache, clientKey)),
            "06b transcode clear payload matches the old decrypt-and-decompress path");
        String cacheFileName = YSMClientCache.generateCacheFileName(hash1, hash2, clientKey);
        Path cacheDir = Files.createDirectories(temp.resolve("client").resolve("0"));
        Path cacheFile = cacheDir.resolve(cacheFileName);
        Files.write(cacheFile, clientCache);
        OpenYsmSyncInfo info = new OpenYsmSyncInfo("local-fixture", cacheFileName, hash1, hash2, 32, false);
        byte[] read = OpenYsmModelSyncClient.readVerifiedLocalClientCache(info, clientKey, cacheDir.toFile());
        check(Arrays.equals(clear, read), "06a verified client/0 hit returns the clear payload without server IO");
        Files.write(cacheFile, new byte[] { 1, 2, 3 });
        check(
            OpenYsmModelSyncClient.readVerifiedLocalClientCache(info, clientKey, cacheDir.toFile()) == null,
            "06a corrupted client/0 entry is rejected");
    }

    /** 07：头像和封面只保存压缩字节，注册阶段不解码/上传。 */
    private static void checkImagesAreLazy() {
        RawYsmModel.RawMetadata.Author rawAuthor = new RawYsmModel.RawMetadata.Author();
        rawAuthor.name = "lazy-author";
        rawAuthor.avatarImage = new RawYsmModel.RawImage();
        rawAuthor.avatarImage.data = new byte[] { (byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10 };
        ResourceLocation modelId = new ResourceLocation("ysmu", "lazy_fixture");
        ClientModelMetadataRegistry.acceptStructuredAuthors(modelId, List.of(rawAuthor));
        ClientModelMetadataRegistry.Metadata metadata = ClientModelMetadataRegistry.get(modelId);
        check(metadata != null && metadata.authors.size() == 1, "07 author metadata registered");
        check(metadata.authors.get(0).avatar == null, "07 avatar upload is deferred until the page asks");

        ClientPackInfo pack = new ClientPackInfo("lazy_pack/", "Lazy", "", Collections.emptyMap(),
            new byte[] { (byte) 0x89, 'P', 'N', 'G' });
        ClientPackRegistry.accept(List.of(pack));
        check(pack.icon == null, "07 pack cover upload is deferred until the selection page asks");
        ClientPackRegistry.clear();
        ClientModelMetadataRegistry.clear();
    }

    /** 08：服务端信息阶段转换过的 RGBA 纹理，序列化器复用同一份 PNG，而不是再转一次。 */
    private static void checkTextureConversionMemo() throws Exception {
        RawYsmModel raw = new RawYsmModel();
        RawYsmModel.RawTexture texture = new RawYsmModel.RawTexture();
        texture.name = "skin";
        texture.sourceFileName = "skin.png";
        texture.imageFormat = -1;
        texture.width = 2;
        texture.height = 2;
        texture.data = new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 };
        raw.mainEntity.textures.put("skin", texture);
        RawYsmModelAdapter.toServerModelInfo(raw, "memo_fixture");
        byte[] converted = RawYsmModelAdapter.convertedPngFor(texture);
        check(converted != null, "08 metadata conversion produced a PNG");
        check(converted == texture.convertedPngData, "08 serializer reuses the metadata conversion result");
    }

    /** 12：私有数组走 owned 解压，省掉公共 API 的整份克隆；公共入口仍不修改调用方数组。 */
    private static void checkZstdOwnedPathPreservesPublicSemantics() throws Exception {
        byte[] clear = new byte[257];
        for (int i = 0; i < clear.length; i++) {
            clear[i] = (byte) (i * 37);
        }
        byte[] compressed = YsmZstd.compress(clear);
        byte[] ownedInput = compressed.clone();
        check(
            Arrays.equals(clear, YsmZstd.decompressOwned(ownedInput, Long.MAX_VALUE)),
            "12 owned zstd path returns the original bytes");
        byte[] sharedInput = compressed.clone();
        check(
            Arrays.equals(clear, YsmZstd.decompress(sharedInput, Long.MAX_VALUE)),
            "12 public zstd path returns the original bytes");
        check(Arrays.equals(compressed, sharedInput), "12 public zstd path leaves the caller array untouched");
    }

    private static byte[] modernHeaderBytes(int size) {
        byte[] bytes = new byte[size];
        bytes[0] = (byte) 0xEF;
        bytes[1] = (byte) 0xBB;
        bytes[2] = (byte) 0xBF;
        bytes[3] = 'Y';
        bytes[4] = 'S';
        bytes[5] = 'G';
        bytes[6] = 'P';
        return bytes;
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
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
