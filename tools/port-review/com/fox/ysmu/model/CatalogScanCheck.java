package com.fox.ysmu.model;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.CatalogRootKind;
import com.fox.ysmu.model.catalog.ModelScanReport;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.model.format.BuiltinModelIndex;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.format.ModelScanWork;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.nativebridge.AssetDirectoryCheck;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.ModelIdUtil;

/** Runs startup and asynchronous rescanning against the actual bundled model corpus in a dedicated test directory. */
public final class CatalogScanCheck {
    private static int passed;

    /**
     * 一个能被 legacy 平铺解析器认领的几何 JSON：{@code FolderFormat.getBytes} 只要求它是带
     * {@code minecraft:geometry} 的对象，服务端缓存原样保存文本。
     */
    private static final String FLAT_GEOMETRY = "{\"minecraft:geometry\":[]}";

    public static void main(String[] args) throws Exception {
        Path sandbox = Files.createTempDirectory("ysmu-global-root-");
        try {
            Path game = Files.createDirectories(sandbox.resolve("game"));
            AssetDirectoryCheck.run(game, sandbox);
            Path home = sandbox.resolve("shared");
            ServerModelManager.initializeModelRoots(game, Map.of("YSM_HOME", home.toString()));
            AssetDirectoryCheck.verifyGlobalPreferences(home);
            Path global = home.resolve("model");
            check(Files.isSameFile(ServerModelManager.defaultModelsRoot(), global), "global default source folder");
            check(ServerModelManager.rootKindOf(global) == CatalogRootKind.GLOBAL, "global origin");
            check(ModelIndexCache.Source.namespaceOf(global).equals("global"), "global sidecar scope");
            writeFlatZip(global.resolve("zip_fixture.zip"), 2);
            runScan(global.resolve("zip_fixture.zip"));
        } finally {
            deleteTree(sandbox);
        }
    }

    private static void runScan(Path globalFixture) throws Exception {
        Thread owner = Thread.currentThread();
        // 评审 17 的两条来源夹具必须在本轮第一次扫描之前就位：ZIP 走暂存目录（不在扫描快照里，必须回退到
        // FileUtils.listFiles），符号链接 main.json 走 NOFOLLOW 节点的链接回退。
        boolean symlinked = prepareScanSourceFixtures();
        Path index = ServerModelManager.CACHE_SERVER.resolve(ModelIndexCache.INDEX_FILE_NAME);
        Files.deleteIfExists(index);
        ServerModelManager.reloadPacks();
        Set<String> original = Set.copyOf(ServerModelManager.CACHE_NAME_INFO.keySet());
        check(!original.isEmpty(), "real built-in corpus was discovered and baked");
        check(
            original.contains("zip_fixture"),
            "17 a .zip source still registers through the staging-directory fallback");
        if (symlinked) {
            // SourceStamp.java:18-84,110-120. A linked file may be drawn by the legacy scanner,
            // but an unverified inventory must not replace the index. Re-scan regular files below.
            check(Files.notExists(index), "a linked source prevents publication of an unverified index");
            check(
                original.contains("symlinked_model"),
                "17 a symlinked main.json is still a flat model (the NOFOLLOW snapshot defers to the filesystem)");
        } else {
            System.out.println("SKIP 17 symbolic link fixture unavailable here; LoadingPerfCheck pins the NOFOLLOW rule");
        }
        check(
            original.containsAll(BuiltinModelIndex.declaredInternalIds()),
            "17 the built-in contract's model ids are all still registered");
        checkAddresses();
        checkScanAttribution();
        checkBuiltinContractReport();
        checkReservedIdentities();
        byte[] password = Files.readAllBytes(ServerModelManager.PASSWORD_FILE);
        byte[] key = ServerModelManager.OPEN_YSM_SERVER_KEY.clone();
        var oldIteration = ServerModelManager.CACHE_NAME_INFO.entrySet();
        // Exercise parsing/baking on the worker too, rather than validating only the warm-index fast path.
        if (symlinked) {
            Path link = ServerModelManager.CUSTOM.resolve("symlinked_model/main.json");
            check(Files.isSymbolicLink(link), "linked source remains intact after discovery");
            Files.delete(link);
            Files.copy(ServerModelManager.CUSTOM.resolve("symlink_main_source.json"), link);
        } else {
            Files.delete(index);
        }
        var retainedFile = ServerModelManager.CACHE_SERVER.resolve("00000000000000000000000000000000");
        Files.write(retainedFile, new byte[]{1, 2, 3});
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean completed = new AtomicBoolean();
        AtomicReference<Throwable> error = new AtomicReference<>();
        check(ServerModelManager.reloadPacksAsync(() -> {
            if (Thread.currentThread() == owner) throw new AssertionError("disk validation ran on owner");
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("release timed out");
            } catch (InterruptedException failure) {
                throw new AssertionError(failure);
            }
        }, elapsed -> {
            check(Thread.currentThread() == owner, "real scan completion runs on owner thread");
            completed.set(true);
        }, error::set), "production asynchronous reload accepted");
        check(entered.await(10, TimeUnit.SECONDS), "production validation runs on worker");
        check(ServerModelManager.CACHE_NAME_INFO.keySet().equals(original), "online catalog is intact during blocked validation");
        check(!ServerModelManager.reloadPacksAsync(() -> {}, ignored -> {}, error::set), "production reload rejects overlap");
        release.countDown();
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        int ownerTurns = 0;
        while (!completed.get() && error.get() == null && System.nanoTime() < deadline) {
            DeferredWork.drainServer();
            ownerTurns++;
            Thread.sleep(10);
        }
        if (error.get() != null) throw new AssertionError("real async scan failed", error.get());
        check(completed.get() && ownerTurns > 0, "owner continues processing while real corpus rescans");
        check(Files.isRegularFile(index), "a complete inventory publishes its source index");
        check(ServerModelManager.CACHE_NAME_INFO.keySet().equals(original), "real rescan publishes the complete same model set");
        checkAddresses();
        check(oldIteration.size() == original.size(), "old iteration survives real rescan");
        check(Arrays.equals(password, Files.readAllBytes(ServerModelManager.PASSWORD_FILE))
            && Arrays.equals(key, ServerModelManager.OPEN_YSM_SERVER_KEY), "live reload keeps both session encryption keys stable");
        check(Files.exists(retainedFile), "live reload retains old cache files for in-flight transfers");
        String winner = ModelIdUtil.getInternalModelId("global:zip_fixture");
        String identity = ServerModelManager.CONFIG_DECLARATIONS.get(winner).stableModelId;
        Files.delete(globalFixture);
        ServerModelManager.reloadPacks();
        check(!ServerModelManager.CACHE_NAME_INFO.containsKey(winner)
            && ServerModelManager.CACHE_NAME_INFO.containsKey("shadowed")
            && identity.equals(ServerModelManager.CONFIG_DECLARATIONS.get("shadowed").stableModelId)
            && ServerModelManager.modelConflictCount() == 0,
            "removing the winning address promotes the identical local source");
        System.out.println("CATALOG_SCAN_RESULT pass=" + passed + " fail=0 models=" + original.size() + " ownerTurns=" + ownerTurns);
    }

    /**
     * 评审 17 的归因：扫描期间有多少目录探测由快照直接回答，以及 {@code BuiltinModelIndex.verifyActual} 是否只用一次
     * 树捕获。两个数一起打印，HEAD 上分别是"没有这个计数"和 {@code treeCaptures=0}（旧路径是 walkFileTree 一遍 +
     * 每个模型目录 Files.walk + 每个文件 readAttributes）。
     */
    private static void checkScanAttribution() throws Exception {
        Long answers;
        try {
            answers = (Long) ModelScanWork.class.getMethod("snapshotAnswerCount")
                .invoke(null);
        } catch (NoSuchMethodException missing) {
            answers = null;
        }
        ModelScanWork.resetTreeStats();
        BuiltinModelIndex.Report report = BuiltinModelIndex.verifyActual(ServerModelManager.BUILT);
        long captures = ModelScanWork.treeCaptureCount();
        long fallbackWalks = ModelScanWork.fallbackWalkCount();
        System.out.println(
            "[17] snapshotAnswers=" + (answers == null ? "absent" : answers)
                + " builtinTreeCaptures="
                + captures
                + " builtinFallbackWalks="
                + fallbackWalks);
        check(report.contractAvailable(), "17 the built-in contract is readable");
        check(report.missing().isEmpty(), "17 no contract model is missing from the extracted tree");
        check(report.unexpected().isEmpty(), "17 no undeclared model appeared under the built-in root: " + report.unexpected());
        check(
            report.forbiddenPresent().isEmpty(),
            "17 no intentionally-absent model is shipped: " + report.forbiddenPresent());
        check(report.hashMismatch().isEmpty(), "17 every built-in model still matches its content digest");
        check(captures == 1, "17 builtin verify captures the tree exactly once, treeCaptures=" + captures);
        check(fallbackWalks == 0, "17 builtin verify needs no fallback walk, fallbackWalks=" + fallbackWalks);
        check(
            answers != null && answers > 0,
            "17 scanners answer directory probes from the captured tree, snapshotAnswers=" + answers);
    }

    /** 评审 17：快照重写不得改变报告语义——unexpected / hashMismatch / forbidden / missing 仍然逐项给出。 */
    private static void checkBuiltinContractReport() throws Exception {
        Path root = Files.createTempDirectory("ysmu-builtin-contract-");
        try {
            writeModelDirectory(root.resolve("default"), "ysm.json");
            writeModelDirectory(root.resolve("rogue"), "ysm.json");
            String absent = BuiltinModelIndex.intentionallyAbsent()
                .keySet()
                .stream()
                .findFirst()
                .orElse(null);
            if (absent != null) {
                writeModelDirectory(root.resolve(absent), "ysm.json");
            }
            BuiltinModelIndex.Report report = BuiltinModelIndex.verifyActual(root);
            check(report.contractAvailable(), "17 contract available for the synthetic tree");
            check(
                report.unexpected()
                    .equals(List.of("rogue")),
                "17 an undeclared model directory is still reported as unexpected: " + report.unexpected());
            check(
                report.hashMismatch()
                    .equals(List.of("default")),
                "17 a declared directory with different content is still a hash mismatch: " + report.hashMismatch());
            if (absent != null) {
                check(
                    report.forbiddenPresent()
                        .equals(List.of(absent)),
                    "17 an intentionally-absent model in the tree is still reported: " + report.forbiddenPresent());
            }
            check(!report.missing().isEmpty(), "17 contract models absent from the tree are still reported as missing");
        } finally {
            deleteTree(root);
        }
    }

    /**
     * 扫描根里两条"快照回答不了"的来源：{@code .zip} 解到 {@code cache/server/.zip-tmp}（不在任何捕获树里），以及
     * 目录里链接到别处的 {@code main.json}（快照按 NOFOLLOW 记成链接节点）。
     *
     * @return 符号链接是否真的建起来了（没有权限时 Windows 会拒绝，规则本身由 LoadingPerfCheck 的假属性夹具守着）
     */
    private static boolean prepareScanSourceFixtures() throws Exception {
        Path custom = ServerModelManager.CUSTOM;
        Files.createDirectories(custom);
        writeFlatZip(custom.resolve("zip_fixture.zip"), 3);
        writeFlatZip(custom.resolve("shadowed.zip"), 2);

        Path source = custom.resolve("symlink_main_source.json");
        Files.write(source, FLAT_GEOMETRY.getBytes(StandardCharsets.UTF_8));
        Path model = Files.createDirectories(custom.resolve("symlinked_model"));
        Files.write(model.resolve("arm.json"), FLAT_GEOMETRY.getBytes(StandardCharsets.UTF_8));
        Files.write(model.resolve("skin.png"), new byte[] { 1 });
        Path link = model.resolve("main.json");
        try {
            // The earlier fixture used the relative custom/... path as the link target, which Java resolves relative
            // to the link's own directory and therefore pointed at a non-existent nested path. Use an absolute target
            // and repair a link left behind by an earlier failed run.
            if (Files.isSymbolicLink(link) && Files.isRegularFile(link)) {
                return true;
            }
            Files.deleteIfExists(link);
            Files.createSymbolicLink(link, source.toAbsolutePath());
            return Files.isRegularFile(link);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            System.out.println("SKIP 17 cannot create a symbolic link here: " + unavailable.getMessage());
            return false;
        }
    }

    private static void checkReservedIdentities() throws Exception {
        var contract = BuiltinModelIndex.shipped();
        var identities = contract.reservedIdentities();
        check(identities.size() == contract.modelPaths().size() && !identities.isEmpty(), "all builtin identities reserved");
        for (var pair : identities.entrySet()) {
            String key = ModelIdUtil.getInternalModelId(pair.getValue());
            check(pair.getKey().equals(ServerModelSelectors.identity(ServerModelManager.CONFIG_DECLARATIONS.get(key))),
                "contract matches scanned identity " + pair.getValue());
        }
        var generated = BuiltinModelIndex.render(ServerModelManager.BUILT, contract.intentionallyAbsent());
        check(identities.equals(BuiltinModelIndex.parse(generated.getBytes(StandardCharsets.UTF_8)).reservedIdentities()),
            "regenerating the contract from the extracted tree preserves all identities");
        var copy = new ConfigDeclarations();
        copy.stableModelId = identities.keySet().iterator().next().toString();
        var root = ServerModelManager.CUSTOM;
        var missing = ServerModelManager.prepareCatalog(() -> ServerModelManager.registerModel("copy",
            new ServerModelInfo(Set.of("skin.png"), Type.FOLDER), null, root.resolve("copy"), root, copy));
        check(missing.models.isEmpty() && missing.modelSources.isEmpty() && missing.declarations.isEmpty()
            && missing.report.errorCount() == 1 && missing.report.errors().get(0).diagnostic().kind() == ModelScanReport.Kind.DUPLICATE,
            "a missing built-in cannot be impersonated by a custom registration");
    }

    private static void checkAddresses() {
        String global = ModelIdUtil.getInternalModelId("global:zip_fixture");
        check(ServerModelManager.CACHE_NAME_INFO.containsKey(global), "global and local same-name models coexist");
        check(CatalogLocation.parse("global:zip_fixture.zip").equals(ServerModelManager.registeredLocation(global)),
            "global source has the qualified address");
        check(CatalogLocation.parse("local:zip_fixture.zip").equals(ServerModelManager.registeredLocation("zip_fixture")),
            "local source keeps its original address");
        check(!ServerModelManager.CACHE_NAME_INFO.containsKey("shadowed")
            && !ServerModelManager.OPEN_YSM_SYNC_INFO.containsKey("shadowed")
            && !ServerModelManager.CONFIG_DECLARATIONS.containsKey("shadowed")
            && ServerModelManager.registeredLocation("shadowed") == null,
            "the global address wins a duplicate stable identity before publication");
        check(ServerModelManager.modelConflictCount() == 1 && ServerModelManager.lastReport().errors().stream()
            .anyMatch(issue -> issue.root() == CatalogRootKind.CUSTOM && issue.entry().equals("shadowed.zip")
                && issue.diagnostic().kind() == ModelScanReport.Kind.DUPLICATE),
            "the discarded source is reported as a duplicate");
    }

    private static void writeFlatZip(Path archive, int skin) throws IOException {
        try (OutputStream out = Files.newOutputStream(archive); ZipOutputStream zip = new ZipOutputStream(out)) {
            writeEntry(zip, "main.json", FLAT_GEOMETRY.getBytes(StandardCharsets.UTF_8));
            writeEntry(zip, "arm.json", FLAT_GEOMETRY.getBytes(StandardCharsets.UTF_8));
            writeEntry(zip, "skin.png", new byte[] { (byte) skin });
        }
    }

    private static void writeEntry(ZipOutputStream zip, String name, byte[] data) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    private static void writeModelDirectory(Path dir, String manifest) throws IOException {
        Files.createDirectories(dir);
        Files.write(dir.resolve(manifest), "{}".getBytes(StandardCharsets.UTF_8));
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path item : paths.sorted(Comparator.reverseOrder())
                .toList()) {
                Files.deleteIfExists(item);
            }
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
