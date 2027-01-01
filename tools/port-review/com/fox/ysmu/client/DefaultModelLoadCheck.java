package com.fox.ysmu.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.ServerModelManager;

/**
 * 评审 14 的默认模型加载夹具：后台解析、资源重载复用、同名磁盘副本隔离、断线后重载。
 *
 * <p>
 * 不发布模型、不触 GL：只验证客户端 tick 之前的准备状态和进程级解析缓存。真正的 tick 安装仍由客户端
 * 的 {@code ClientModelManager.tick()} 完成，实机验收在 {@code docs/LOADING_PERF_OPTIMIZATION.md}。
 * </p>
 */
public final class DefaultModelLoadCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            // ThreadTools.THREAD_POOL is non-daemon (it is the game's shared IO pool); a JavaExec task must exit explicitly.
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        Path customDefault = ServerModelManager.CUSTOM.resolve("default");
        Path builtinDefault = ServerModelManager.BUILT.resolve("default");
        Files.createDirectories(ServerModelManager.BUILT);
        Path temp = Files.createTempDirectory(ServerModelManager.BUILT.getParent(), "ysmu-default-model-");
        Path backup = temp.resolve("builtin");
        Path customBackup = temp.resolve("custom");
        if (Files.exists(customDefault)) Files.move(customDefault, customBackup);
        try {
            ServerModelManager.reloadPacks();
            check(Files.isDirectory(builtinDefault), "built-in default is extracted");

            checkResourceReloadReusesParse();
            checkIntrinsicDefaultIgnoresDiskCopies(builtinDefault, backup, customDefault);
            checkDisconnectReload(customDefault);
            System.out.println("DEFAULT_MODEL_LOAD_RESULT pass=" + passed + " fail=0");
        } finally {
            deleteTree(customDefault);
            if (Files.exists(backup)) {
                Files.move(backup, builtinDefault, StandardCopyOption.REPLACE_EXISTING);
            }
            if (Files.exists(customBackup)) Files.move(customBackup, customDefault);
            ClientModelManager.resetDefaultModelStateForTest();
            deleteTree(temp);
        }
    }

    private static void checkResourceReloadReusesParse() throws Exception {
        ClientModelManager.resetDefaultModelStateForTest();
        ClientModelManager.loadDefaultModel();
        ClientModelManager.loadDefaultModel();
        ModelData first = waitForPending();
        check(first != null, "default parse reaches the client tick queue");
        check(ClientModelManager.defaultParseCount() == 1, "in-flight resource reload is coalesced");
        ClientModelManager.takePendingDefaultModelForTest();
        waitForIdle();

        ClientModelManager.loadDefaultModel();
        ModelData second = waitForPending();
        check(second != null, "second resource reload prepares a default again");
        check(ClientModelManager.defaultParseCount() == 2, "second reload runs one parse task");
        check(ClientModelManager.defaultCacheReuseCount() == 1, "second reload reuses the cached built-in parse");
        ClientModelManager.takePendingDefaultModelForTest();
    }

    private static void checkIntrinsicDefaultIgnoresDiskCopies(Path builtinDefault, Path backup, Path customDefault)
        throws Exception {
        ClientModelManager.resetDefaultModelStateForTest();
        Files.move(builtinDefault, backup, StandardCopyOption.REPLACE_EXISTING);
        Files.createDirectories(customDefault);
        Files.copy(backup.resolve("models/main.json"), customDefault.resolve("main.json"));
        Files.copy(backup.resolve("models/arm.json"), customDefault.resolve("arm.json"));
        Files.copy(backup.resolve("textures/default.png"), customDefault.resolve("skin.png"));

        ClientModelManager.loadDefaultModel();
        ModelData intrinsic = waitForPending();
        waitForIdle();
        check(ClientModelManager.defaultParseCount() == 1, "missing extracted default needs no second parse");
        check(intrinsic != null && intrinsic.getAnimation().containsKey("fp_arm"),
            "a same-name legacy folder cannot replace the shipped first-person source");
        check(!Files.exists(builtinDefault) && Files.mismatch(backup.resolve("textures/default.png"),
            customDefault.resolve("skin.png")) == -1, "the reader leaves both disk locations untouched");

        deleteTree(customDefault);
        Files.move(backup, builtinDefault, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void checkDisconnectReload(Path customDefault) throws Exception {
        deleteTree(customDefault);
        ClientModelManager.resetDefaultModelStateForTest();
        ClientModelManager.loadDefaultModel();
        check(waitForPending() != null, "default prepared before disconnect");
        ClientModelManager.takePendingDefaultModelForTest();

        ClientModelManager.clearConnectionState();
        ClientModelManager.loadDefaultModel();
        check(waitForPending() != null, "default reprepares after disconnect");
        check(ClientModelManager.defaultCacheReuseCount() >= 1, "disconnect reload reuses the built-in parse");
        ClientModelManager.takePendingDefaultModelForTest();
    }

    private static ModelData waitForPending() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (ClientModelManager.hasPendingDefaultModelForTest()) {
                check(ClientModelManager.isFallbackInitializing(), "a prepared default waiting for tick is still initializing");
                return ClientModelManager.takePendingDefaultModelForTest();
            }
            Thread.sleep(5L);
        }
        return null;
    }

    private static void waitForIdle() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (!ClientModelManager.hasPendingDefaultModelForTest()
                && !ClientModelManager.defaultPreparationInFlightForTest()) {
                // Give a failing worker one more scheduling window to publish a late pending value.
                Thread.sleep(50L);
                if (!ClientModelManager.hasPendingDefaultModelForTest()
                    && !ClientModelManager.defaultPreparationInFlightForTest()) return;
            }
            Thread.sleep(5L);
        }
        throw new AssertionError("default preparation did not settle");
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
