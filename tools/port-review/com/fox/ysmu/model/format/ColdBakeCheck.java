package com.fox.ysmu.model.format;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import com.fox.ysmu.model.ServerModelManager;

/**
 * 评审 13：服务端冷烘焙夹具。第一次 reload 必须为所有发现的模型写出客户端载荷缓存（legacy MD5 或
 * OpenYSM 哈希文件）；第二次 reload 必须由索引命中复用、零重写；改一个源字节后必须重新烘焙。
 */
public final class ColdBakeCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("COLD_BAKE_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        deleteTree(Path.of("config"));
        Path repoRoot = Path.of(System.getProperty("ysmu.repoRoot", "."))
            .toAbsolutePath()
            .normalize();
        Path source = repoRoot.resolve("src/main/resources/assets/ysmu/builtin/default");
        if (!Files.isDirectory(source)) {
            throw new AssertionError("missing fixture source " + source);
        }
        Path model = Path.of("config", "ysmu", "custom", "cold_model");
        copyTree(source, model);
        // CatalogReconciler.java:213-217,265-266 rejects a verbatim copy of a reserved builtin.
        // Give the custom source a distinct identity before exercising the cold and hot paths.
        Path manifest = model.resolve("ysm.json");
        String original = Files.readString(manifest);
        String custom = original.replace("\"Default\"", "\"Cold bake fixture\"");
        check(!custom.equals(original), "13 fixture has a distinct source identity");
        Files.writeString(manifest, custom);

        Path notice = ServerModelManager.BUILT.resolve("notice.txt");
        check(Files.notExists(notice), "13 first extraction starts without a notice");
        long coldStarted = System.nanoTime();
        ServerModelManager.reloadPacks();
        long coldMs = (System.nanoTime() - coldStarted) / 1_000_000L;
        checkInventories("cold");
        String shippedNotice = Files.readString(notice);
        check(!shippedNotice.isEmpty(), "13 first extraction writes the notice");
        var noticeTime = Files.getLastModifiedTime(notice);
        long coldWrites = ModelCacheWriter.legacyWrites() + ModelCacheWriter.openYsmWrites();
        long coldReuses = ModelCacheWriter.legacyReuses() + ModelCacheWriter.openYsmReuses();
        int coldFiles = cacheFileCount();
        check(coldWrites > 0, "13 cold reload bakes client payload caches (" + coldWrites + ")");
        check(hasModel("cold_model"), "13 cold reload registers the custom model");
        System.out.println(
            "[YSMU-PERF] cold bake coldMs=" + coldMs
                + " writes=" + coldWrites
                + " reuses=" + coldReuses
                + " cacheFiles=" + coldFiles);

        long hotStarted = System.nanoTime();
        ServerModelManager.reloadPacks();
        long hotMs = (System.nanoTime() - hotStarted) / 1_000_000L;
        checkInventories("hot");
        check(noticeTime.equals(Files.getLastModifiedTime(notice)), "13 unchanged notice is left in place");
        long hotWrites = ModelCacheWriter.legacyWrites() + ModelCacheWriter.openYsmWrites();
        int hotFiles = cacheFileCount();
        check(hotWrites == 0, "13 hot reload does not re-bake (" + hotWrites + ")");
        check(hotFiles == coldFiles, "13 hot reload keeps the same cache files");
        check(hasModel("cold_model"), "13 hot reload keeps the custom model");
        System.out.println(
            "[YSMU-PERF] cold bake hotMs=" + hotMs
                + " writes=" + hotWrites
                + " cacheFiles=" + hotFiles);

        Files.writeString(notice, "outdated notice");
        Files.writeString(manifest, custom.replace("Cold bake fixture", "Cold bake fixture 2"));
        long changedStarted = System.nanoTime();
        ServerModelManager.reloadPacks();
        long changedMs = (System.nanoTime() - changedStarted) / 1_000_000L;
        checkInventories("changed");
        check(shippedNotice.equals(Files.readString(notice)), "13 changed notice is restored before capture");
        long changedWrites = ModelCacheWriter.legacyWrites() + ModelCacheWriter.openYsmWrites();
        check(changedWrites > 0, "13 changed source invalidates and re-bakes (" + changedWrites + ")");
        check(hasModel("cold_model"), "13 changed source keeps the custom model registered");
        System.out.println(
            "[YSMU-PERF] cold bake changedMs=" + changedMs
                + " writes=" + changedWrites
                + " cacheFiles=" + cacheFileCount());
    }

    // CatalogReconciler.java:95-119. This standalone fixture has custom, auth and builtin roots.
    private static void checkInventories(String run) {
        long captures = ModelScanWork.treeCaptureCount();
        check(captures == 3, "13 " + run + " reload captures one inventory per root (" + captures + ")");
        check(ModelScanWork.fallbackWalkCount() == 0, "13 " + run + " all scanners replay their inventory");
    }

    private static boolean hasModel(String name) {
        return ServerModelManager.CACHE_NAME_INFO.containsKey(name);
    }

    private static int cacheFileCount() throws IOException {
        if (!Files.isDirectory(ServerModelManager.CACHE_SERVER)) {
            return 0;
        }
        try (Stream<Path> files = Files.list(ServerModelManager.CACHE_SERVER)) {
            return (int) files.filter(Files::isRegularFile)
                .count();
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        List<Path> paths;
        try (Stream<Path> stream = Files.walk(root)) {
            paths = stream.sorted((a, b) -> b.getNameCount() - a.getNameCount())
                .toList();
        }
        for (Path path : paths) {
            Files.deleteIfExists(path);
        }
    }

    private static void copyTree(Path source, Path target) throws IOException {
        List<Path> paths;
        try (Stream<Path> stream = Files.walk(source)) {
            paths = stream.toList();
        }
        for (Path path : paths) {
            Path relative = source.relativize(path);
            Path destination = target.resolve(relative.toString());
            if (Files.isDirectory(path)) {
                Files.createDirectories(destination);
            } else {
                Files.createDirectories(destination.getParent());
                Files.copy(path, destination);
            }
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
