package com.fox.ysmu.model;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import com.fox.ysmu.model.format.ModelCacheWriter;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.util.DeferredWork;

/**
 * 评审 13：专服启动异步化夹具。目录/密钥同步准备好后，普通目录扫描必须立刻返回并在后台完成；
 * 回调通过 DeferredWork.server 回到服务端 tick，完成后模型表非空、冷烘焙计数非零。
 */
public final class StartupAsyncCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("STARTUP_ASYNC_RESULT pass=" + passed + " fail=0");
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
        copyTree(source, Path.of("config", "ysmu", "custom", "startup_model"));

        NativeLoader.ensureLoaded();
        check(NativeLoader.status() != null, "13 native preload has a status before scanning");

        long started = System.nanoTime();
        ServerModelManager.startDedicatedReload();
        long returnedMs = (System.nanoTime() - started) / 1_000_000L;
        check(ServerModelManager.isStartupReloadingForTest(), "13 dedicated reload returns while scanning");
        check(returnedMs < 5000L, "13 dedicated preInit does not wait for the full scan (" + returnedMs + " ms)");

        long deadline = System.nanoTime() + 120_000_000_000L;
        while (ServerModelManager.isStartupReloadingForTest() && System.nanoTime() < deadline) {
            DeferredWork.drainServer();
            Thread.sleep(10L);
        }
        check(!ServerModelManager.isStartupReloadingForTest(), "13 async startup reload completes");
        check(!ServerModelManager.CACHE_NAME_INFO.isEmpty(), "13 async reload publishes the model catalog");
        check(
            ModelCacheWriter.legacyWrites() + ModelCacheWriter.openYsmWrites() > 0,
            "13 async reload still performs the cold bake");
        System.out.println(
            "[YSMU-PERF] startup async returnedMs=" + returnedMs
                + " models=" + ServerModelManager.CACHE_NAME_INFO.size()
                + " elapsedMs=" + ServerModelManager.LAST_LOAD_TIME_MS);
    }

    private static void deleteTree(Path root) throws Exception {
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

    private static void copyTree(Path source, Path target) throws Exception {
        List<Path> paths;
        try (Stream<Path> stream = Files.walk(source)) {
            paths = stream.toList();
        }
        for (Path path : paths) {
            Path destination = target.resolve(source.relativize(path)
                .toString());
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
