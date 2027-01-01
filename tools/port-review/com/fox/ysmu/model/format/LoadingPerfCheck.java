package com.fox.ysmu.model.format;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.ClientPackInfo;
import com.fox.ysmu.client.ClientPackRegistry;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;

import com.fox.ysmu.util.Md5Utils;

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
            checkStreamingCacheVerification(temp);
            checkModernHotReloadReadsSourceOnce(root, temp);
            checkIndexSaveSkipsUnchanged(temp);
            checkWhitespaceProbe(temp);
            checkFolderPredicateChecksPngFirst(temp);
            checkScanTreeIndex(temp);
            checkBuiltinDirectoryDigest(temp);
            checkLegacyScannerSkipsModernHeader(root);
            checkLegacyHeaderStillScanned(root);
            checkVerifiedLocalClientCacheHit(temp);
            checkZstdOwnedPathPreservesPublicSemantics();
            checkTextureConversionMemo();
            checkImagesAreLazy();
            passed += BuiltinMxcCheck.check(temp);
            System.out.println("LOADING_PERF_RESULT pass=" + passed + " fail=0");
        } finally {
            deleteTree(temp);
        }
    }

    /** Fixed values from the pre-streaming implementation (466c509), including overlapping tail blocks. */
    private static void checkStreamingCacheVerification(Path temp) throws Exception {
        int[] lengths = { 0, 1, 16, 17, 32, 33, 63, 64, 65, 127, 128, 129, 65535, 65536, 65537, 131072, 131073, 1048583 };
        long[] expected = {
            0x04cdab54cef05fc2L, 0x41bf6a131b6097ceL, 0xe24a3fa23bb1785cL, 0xd2da32fb845e17b2L,
            0xb51de8e35a6324bfL, 0x1221aeaa2f258ce4L, 0x2b48556154a0973dL, 0x1a8aebdebc2db259L,
            0x302a72abc1925e87L, 0xe972bb86d3f271fbL, 0x641006c3a84ab6e4L, 0xfc3c399313660705L,
            0x486531582ba460abL, 0xb7ae685cd6e180d9L, 0x3bc284c5e3d13d80L, 0x96ac0541de1ace23L,
            0xf6e1b8c188b0696cL, 0xe8ce53f2c373547dL };
        Path file = temp.resolve("signed-cache");
        for (int i = 0; i < lengths.length; i++) {
            int length = lengths[i];
            byte[] data = new byte[length + 8];
            new Random(726L).nextBytes(data);
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putLong(length, expected[i] ^ 11L ^ 22L);
            Files.write(file, data);
            check(YsmCrypt.verifyServerCache(data, 11, 22), "old array vector " + length);
            check(ModelCacheWriter.isStoredOpenYsmCacheValid(file.toFile(), 11, 22), "file vector " + length);
            data[length / 2] ^= 1;
            Files.write(file, data);
            check(!ModelCacheWriter.isStoredOpenYsmCacheValid(file.toFile(), 11, 22), "reject mutation " + length);
        }
        Files.write(file, new byte[7]);
        check(!ModelCacheWriter.isStoredOpenYsmCacheValid(file.toFile(), 11, 22), "truncated trailer");
        byte[] legacy = new byte[131073];
        new Random(42L).nextBytes(legacy);
        String name = Md5Utils.md5Hex(legacy);
        Path cache = Files.write(temp.resolve(name), legacy);
        check(ModelCacheWriter.isStoredLegacyCacheValid(cache.toFile(), name), "stream legacy cache");
        legacy[65536] ^= 1;
        Files.write(cache, legacy);
        check(!ModelCacheWriter.isStoredLegacyCacheValid(cache.toFile(), name), "reject corrupt legacy block");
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

    /**
     * 评审 17：{@code isModelDirectory} 先看文件名单里有没有 {@code .png}，没有就不再打开 main.json/arm.json。
     * 打开次数由 {@code FolderFormat} 的夹具计数按前后差读出；HEAD 没有这个计数，断言因此红灯（消息里写明）。
     */
    private static void checkFolderPredicateChecksPngFirst(Path temp) throws Exception {
        Path noPng = Files.createDirectories(temp.resolve("no_png_probe"));
        Files.writeString(noPng.resolve("main.json"), "{\"minecraft:geometry\":[]}");
        Files.writeString(noPng.resolve("arm.json"), "{}");
        Long before = folderOpenCounter();
        check(!FolderFormat.isModelDirectory(noPng), "17 main.json + arm.json without a png is not a flat model");
        Long after = folderOpenCounter();
        check(
            before != null && after != null && after - before == 0,
            "17 the png check answers before main.json/arm.json are opened, opens=" + openDelta(before, after));

        Path withPng = Files.createDirectories(temp.resolve("png_probe"));
        Files.writeString(withPng.resolve("main.json"), "{\"minecraft:geometry\":[]}");
        Files.writeString(withPng.resolve("arm.json"), "{}");
        Files.write(withPng.resolve("skin.png"), new byte[] { 1 });
        before = folderOpenCounter();
        check(FolderFormat.isModelDirectory(withPng), "17 a directory with a png still gets the full check");
        after = folderOpenCounter();
        check(
            before != null && after != null && after - before == 2,
            "17 a directory with a png still opens both model files once each, opens=" + openDelta(before, after));
    }

    /** {@code FolderFormat} 的模型文件打开计数；HEAD 没有这个方法，返回 {@code null}（不是异常）。 */
    private static Long folderOpenCounter() throws Exception {
        try {
            return (Long) FolderFormat.class.getDeclaredMethod("modelFileOpenCount")
                .invoke(null);
        } catch (NoSuchMethodException missing) {
            return null;
        }
    }

    private static String openDelta(Long before, Long after) {
        if (before == null || after == null) {
            return "unavailable (HEAD has no counter and still opens main.json/arm.json)";
        }
        return String.valueOf(after - before);
    }

    /**
     * 评审 17：{@link ModelScanWork.ScanTree} 按规范化路径索引节点，{@code hasChild}/{@code attributesOf} 不再从根递归
     * {@code find}，也不再为每个候选目录 {@code stat}；符号链接节点必须交回 {@link Files#isRegularFile}。
     * <p>
     * 新方法用反射调用：HEAD 上它们不存在，取不到就是一条带名字的红灯，而不是编译失败。
     * </p>
     */
    private static void checkScanTreeIndex(Path temp) throws Exception {
        Path root = Files.createDirectories(temp.resolve("scan_tree_probe"));
        Path model = Files.createDirectories(root.resolve("group/model"));
        Files.writeString(model.resolve("main.json"), "{\"minecraft:geometry\":[]}");
        Files.writeString(model.resolve("arm.json"), "{}");
        Files.write(model.resolve("skin.png"), new byte[] { 1 });
        Files.createDirectories(root.resolve("empty"));

        ModelScanWork.ScanTree tree = ModelScanWork.ScanTree.capture(root);
        check(tree != null, "17 the scan root is captured once");
        List<Path> direct = tree.regularFilesUnder(model);
        check(direct != null && direct.size() == 3, "17 regularFilesUnder still lists the three direct files");
        check(tree.regularFilesUnder(root.resolve("empty")).isEmpty(), "17 an empty directory answers with an empty list");
        check(tree.regularFilesUnder(root.resolve("missing")) == null, "17 a directory outside the snapshot stays unknown");

        check(
            Boolean.TRUE.equals(
                snapshotCall(tree, "hasChild", new Class<?>[] { Path.class, String.class }, model, "main.json")),
            "17 hasChild answers a direct child from the snapshot index");
        check(
            Boolean.FALSE.equals(
                snapshotCall(tree, "hasChild", new Class<?>[] { Path.class, String.class }, model, "absent.json")),
            "17 hasChild answers absence without a filesystem probe");
        check(
            snapshotCall(tree, "attributesOf", new Class<?>[] { Path.class }, model.resolve("skin.png")) != null,
            "17 attributesOf returns the attributes captured with the tree");

        // NOFOLLOW 语义：快照里的链接节点不算普通文件，扫描器必须回退到跟随链接的旧判定。
        check(
            snapshotCall(tree, "isRegularFile", new Class<?>[] { Path.class }, model.resolve("skin.png")) == Boolean.TRUE,
            "17 a real regular file is answered from the snapshot");
        check(
            Boolean.TRUE.equals(nextRegularFileRule(model.resolve("skin.png"), new LinkAttributes())),
            "17 a symbolic-link node defers to Files.isRegularFile, so link targets still count");

        try {
            Path link = root.resolve("linked.png");
            Files.deleteIfExists(link);
            Files.createSymbolicLink(link, model.resolve("skin.png"));
            ModelScanWork.ScanTree linkedTree = ModelScanWork.ScanTree.capture(root);
            BasicFileAttributes captured = (BasicFileAttributes) snapshotCall(
                linkedTree,
                "attributesOf",
                new Class<?>[] { Path.class },
                link);
            check(captured != null && captured.isSymbolicLink(), "17 the snapshot keeps the link itself (NOFOLLOW)");
            check(
                snapshotCall(linkedTree, "isRegularFile", new Class<?>[] { Path.class }, link) == null,
                "17 a link node is unknown to the snapshot, so the caller must fall back");
            check(
                Boolean.TRUE.equals(nextRegularFileRule(link, captured)),
                "17 the fallback still follows the link and sees the png target");
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            System.out.println("SKIP 17 symbolic link fixture unavailable: " + unavailable.getMessage());
        }
    }

    /** Compare the streamed 1.7 contract with the original whole-file canonical form, including a failed scan. */
    private static void checkBuiltinDirectoryDigest(Path temp) throws Exception {
        Path model = Files.createDirectories(temp.resolve("builtin_digest"));
        Files.createDirectories(model.resolve("a"));
        List<String> names = List.of("a/空.bin", "b.bin", "c.bin", "d.bin", "z.bin");
        int[] sizes = { 0, 65535, 65536, 65537, 2 * 1024 * 1024 + 7 };
        for (int i = names.size() - 1; i >= 0; i--) {
            byte[] data = new byte[sizes[i]];
            for (int j = 0; j < data.length; j++) data[j] = (byte) (31 * j + i);
            Files.write(model.resolve(names.get(i)), data);
        }
        var sha256 = MessageDigest.getInstance("SHA-256");
        var hex = HexFormat.of();
        var canonical = new StringBuilder();
        for (String name : names) {
            canonical.append(name).append('\u0000')
                .append(hex.formatHex(sha256.digest(Files.readAllBytes(model.resolve(name)))))
                .append('\n');
        }
        String expected = hex.formatHex(sha256.digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
        var tree = ModelScanWork.ScanTree.capture(model);
        Path last = model.resolve("z.bin");
        Path moved = Files.move(last, temp.resolve("held.bin"));
        var trace = RuntimeTrace.client();
        boolean enabled = trace.setting(TraceCategory.STORAGE);
        var events = new ArrayList<String>();
        trace.set(TraceCategory.STORAGE, true);
        trace.setDisplay((time, level, scope, line) -> {
            if (line.contains("target=MODEL")) events.add(line);
        });
        try (var binding = StorageTrace.use(trace.context())) {
            try {
                BuiltinModelIndex.sha256OfModelDir(model, tree);
                throw new AssertionError("builtin digest silently accepted a missing file");
            } catch (NoSuchFileException expectedFailure) {
                check(events.size() == names.size() && events.get(names.size() - 1)
                    .contains("file_read_failed operation=file target=MODEL"), "missing file emits one failed read");
            }
            Files.move(moved, last);
            events.clear();
            check(expected.equals(BuiltinModelIndex.sha256OfModelDir(model, tree)),
                "retry hashes each complete file and preserves the UTF-8 directory digest");
            check(events.size() == names.size() && events.stream()
                .allMatch(line -> line.contains("file_read operation=file target=MODEL")),
                "one whole-file event per member, including empty and multi-chunk files");
            events.clear();
            check(expected.equals(BuiltinModelIndex.sha256OfModelDir(model)) && events.isEmpty(),
                "unchanged directory reuses the same digest across snapshot and filesystem paths");
            Files.write(last, new byte[] { 1 });
            check(!expected.equals(BuiltinModelIndex.sha256OfModelDir(model)) && events.size() == names.size(),
                "a changed file invalidates the directory digest");
        } finally {
            trace.setDisplay(null);
            trace.set(TraceCategory.STORAGE, enabled);
        }
    }

    /** 评审 17 的计数/规则探针：HEAD 上不存在，取不到就以断言失败报出来。 */
    private static Object snapshotCall(Object tree, String name, Class<?>[] types, Object... args) throws Exception {
        try {
            return tree.getClass()
                .getMethod(name, types)
                .invoke(tree, args);
        } catch (NoSuchMethodException missing) {
            throw new AssertionError(
                "review 17: ScanTree." + name + "() is missing; HEAD still finds nodes by recursion / stats on demand");
        }
    }

    private static Object nextRegularFileRule(Path path, BasicFileAttributes attributes) throws Exception {
        try {
            return ModelScanWork.class.getMethod("isRegularFile", Path.class, BasicFileAttributes.class)
                .invoke(null, path, attributes);
        } catch (NoSuchMethodException missing) {
            throw new AssertionError("review 17: ModelScanWork.isRegularFile(Path, BasicFileAttributes) is missing");
        }
    }

    /** 假装是符号链接的节点属性；用来在没有建链接权限的机器上也能钉住 NOFOLLOW 回退规则。 */
    private static final class LinkAttributes implements BasicFileAttributes {

        @Override
        public FileTime lastModifiedTime() {
            return FileTime.fromMillis(0);
        }

        @Override
        public FileTime lastAccessTime() {
            return FileTime.fromMillis(0);
        }

        @Override
        public FileTime creationTime() {
            return FileTime.fromMillis(0);
        }

        @Override
        public boolean isRegularFile() {
            return false;
        }

        @Override
        public boolean isDirectory() {
            return false;
        }

        @Override
        public boolean isSymbolicLink() {
            return true;
        }

        @Override
        public boolean isOther() {
            return false;
        }

        @Override
        public long size() {
            return 0;
        }

        @Override
        public Object fileKey() {
            return null;
        }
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
        ServerModelInfo info = new ServerModelInfo(new LinkedHashSet<>(List.of("skin.png", "variant.png")),
            Type.FOLDER, "variant.png");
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
            check("variant.png".equals(ServerModelManager.CACHE_NAME_INFO.get(modelId).getDeclaredDefaultTexture()),
                "04 hot model keeps the declared default player texture");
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
