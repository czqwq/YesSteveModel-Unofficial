package com.fox.ysmu.model;

import java.awt.image.BufferedImage;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.imageio.ImageIO;

import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.util.IChatComponent;

import com.fox.ysmu.Config;
import com.fox.ysmu.Config.LoadingStatePosition;
import com.fox.ysmu.client.gui.overlay.LoadingStateScreen;
import com.fox.ysmu.command.YsmCommand;
import com.fox.ysmu.compat.ServerUtilitiesCompat;
import com.fox.ysmu.model.ReloadProgress.Mode;
import com.fox.ysmu.model.ReloadProgress.Phase;
import com.fox.ysmu.model.format.ModelScanWork;
import com.fox.ysmu.network.message.S2CReloadProgress;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.ModelIdUtil;

import io.netty.buffer.Unpooled;

/** Actual source/cache mutations in an isolated game directory, plus command and packet boundary checks. */
public final class ReloadModesCheck {
    private static int passed;

    public static void main(String[] args) throws Exception {
        loadingStateChecks();
        commandAndPacketChecks();
        workChecks();
        Path first = ServerModelManager.CUSTOM.resolve("reload_fixture_a");
        Path second = ServerModelManager.CUSTOM.resolve("reload_fixture_b");
        Path third = ServerModelManager.CUSTOM.resolve("reload_fixture_c");
        deleteTree(first);
        deleteTree(second);
        deleteTree(third);
        createSource(first);
        createSource(second);
        ServerModelManager.reloadPacks();
        int size = ServerModelManager.CACHE_NAME_INFO.size();
        check(size >= 28, "actual built-in corpus plus both flat fixtures loaded");
        ModelScanWork.resetTreeStats();
        ServerModelManager.reloadPacks();
        check(
            ModelScanWork.treeCaptureCount() == 3,
            "each root is captured once, sharing unchanged builtins with verification");
        check(ModelScanWork.fallbackWalkCount() == 0, "all five discovery steps replay the captured tree");
        Set<String> original = Set.copyOf(ServerModelManager.CACHE_NAME_INFO.keySet());
        ReloadProgress full = run(Mode.FULL);
        check(full.reused() == 0 && full.loaded() == size, "full rebuild bypasses all source-index hits");
        check(ServerModelManager.CACHE_NAME_INFO.keySet().equals(original), "full preserves complete model set");
        ReloadProgress fast = run(Mode.FAST);
        check(fast.reused() == size, "fast skips every unchanged source through validated cache");
        check(run(Mode.FAST).reused() == size, "consecutive fast reload preserves index hits after scope replacement");

        Path marker = first.resolve("hash-probe.txt");
        FileTime time = Files.getLastModifiedTime(marker);
        Files.writeString(marker, "B");
        Files.setLastModifiedTime(marker, time);
        check(run(Mode.FAST).reused() == size - 1, "equal-length byte change with unchanged mtime rebuilds only changed source");
        check(run(Mode.FAST).reused() == size, "changed source becomes reusable after successful rebuild");
        String firstId = ModelIdUtil.getInternalModelId("reload_fixture_a");
        Path cache = ServerModelManager.CACHE_SERVER.resolve(ServerModelManager.CACHE_NAME_INFO.get(firstId).getMd5());
        Files.write(cache, new byte[] { 1, 2, 3 });
        check(run(Mode.FAST).reused() == size - 1, "corrupt payload forces rebuild despite unchanged source hash");
        check(Files.size(cache) > 3, "corrupt payload repaired");
        deleteTree(second);
        ReloadProgress removed = run(Mode.FAST);
        check(removed.loaded() == size - 1 && removed.total() == size - 1, "deleted model disappears from loaded count and denominator");
        createSource(third);
        ReloadProgress added = run(Mode.FAST);
        check(added.loaded() == size && added.reused() == size - 1, "new model builds while existing sources reuse caches");
        AtomicBoolean failed = new AtomicBoolean();
        ServerModelManager.reloadPacksAsync(Mode.FAST, () -> { throw new IllegalStateException("fixture failure"); },
            ignored -> { throw new AssertionError("failure published"); }, ignored -> failed.set(true));
        waitUntil(failed);
        check(ServerModelManager.reloadProgress().phase() == Phase.FAILED && ServerModelManager.CACHE_NAME_INFO.size() == size,
            "failed status retains published catalog");
        statusCheck();
        System.out.println("RELOAD_MODES_RESULT pass=" + passed + " fail=0 models=" + size);
    }

    private static void loadingStateChecks() {
        check(Config.SHOW_LOADING_PROGRESS && Config.LOADING_STATE_POSITION == LoadingStatePosition.TOP_CENTER,
            "loading overlay initially enabled at top center");
        check(!Config.PRINT_ANIMATION_ROULETTE_MSG, "roulette messages are opt-in");
        int[] textX = { 10, 219, 428, 428, 219, 10 };
        int[] barX = { 10, 195, 380, 380, 195, 10 };
        int[] textY = { 10, 10, 10, 300, 245, 300 };
        LoadingStatePosition position = LoadingStatePosition.TOP_LEFT;
        for (int i = 0; i < 6; i++) {
            check(position.x(540, 102) == textX[i] && position.x(540, 150) == barX[i]
                && position.y(330) == textY[i], "clockwise text and bar anchors " + i);
            position = position.next();
        }
        check(position == LoadingStatePosition.TOP_LEFT, "position wraps to top left");
        for (Phase phase : Phase.values()) {
            for (int total : new int[] { -1, 0, 10 }) {
                ReloadProgress state = new ReloadProgress(Mode.FAST, phase, 0, total, 0, 0, 1);
                int expected = phase == Phase.PROCESSING && total == 10 ? 10 : 0;
                check(LoadingStateScreen.barTotal(state) == expected, "bar visibility " + phase + " / " + total);
            }
        }
    }

    private static ReloadProgress run(Mode mode) throws Exception {
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        check(ServerModelManager.reloadPacksAsync(mode, () -> {}, ignored -> done.set(true), failure::set), "accept " + mode);
        int previous = 0;
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (!done.get() && failure.get() == null && System.nanoTime() < deadline) {
            ReloadProgress current = ServerModelManager.reloadProgress();
            if (current.processed() < previous) throw new AssertionError("progress regressed");
            previous = current.processed();
            DeferredWork.drainServer();
            Thread.sleep(2);
        }
        if (failure.get() != null) throw new AssertionError("scan failed", failure.get());
        ReloadProgress result = ServerModelManager.reloadProgress();
        check(done.get() && result.phase() == Phase.COMPLETE && result.mode() == mode
            && result.processed() == result.total(), "completed determinate progress " + mode);
        return result;
    }

    private static void commandAndPacketChecks() {
        check(YsmCommand.reloadMode(new String[] { "reload" }) == Mode.FULL, "bare reload defaults to full");
        check(YsmCommand.reloadMode(new String[] { "reload", "FAST" }) == Mode.FAST, "fast parameter accepts case variants");
        check(YsmCommand.reloadMode(new String[] { "reload", "full" }) == Mode.FULL, "explicit full parameter");
        for (String[] args : List.of(new String[] { "reload", "invalid" }, new String[] { "reload", "fast", "extra" })) {
            boolean refused = false;
            try { YsmCommand.reloadMode(args); } catch (WrongUsageException expected) { refused = true; }
            check(refused, "invalid mode/extra argument rejected");
        }
        check(ServerUtilitiesCompat.subcommand("reload_status") != null, "status has registered permission node");
        ReloadProgress value = new ReloadProgress(Mode.FAST, Phase.PROCESSING, 3, 10, 2, 3, 123);
        var encoded = Unpooled.buffer();
        new S2CReloadProgress(value).toBytes(encoded);
        var decoded = new S2CReloadProgress();
        decoded.fromBytes(encoded);
        check(value.equals(decoded.progress()), "progress packet round trip");
        for (int length = 0; length < 26; length++) {
            var truncated = encoded.copy(0, length);
            decoded.fromBytes(truncated);
            if (decoded.progress() != null) throw new AssertionError("truncated packet accepted");
            truncated.release();
        }
        check(true, "every truncated packet drops without throwing");
        encoded.setByte(0, 255);
        encoded.readerIndex(0);
        decoded.fromBytes(encoded);
        check(decoded.progress() == null, "invalid enum drops without throwing");
        encoded.release();
    }

    private static void statusCheck() {
        List<IChatComponent> messages = new ArrayList<>();
        ICommandSender sender = (ICommandSender) Proxy.newProxyInstance(ICommandSender.class.getClassLoader(),
            new Class<?>[] { ICommandSender.class }, (proxy, method, args) -> {
                if (method.getName().equals("addChatMessage")) { messages.add((IChatComponent) args[0]); return null; }
                if (method.getReturnType() == boolean.class) return true;
                if (method.getReturnType() == String.class) return "reload fixture";
                return null;
            });
        new YsmCommand().processCommand(sender, new String[] { "reload_status" });
        check(messages.size() == 1 && messages.get(0).toString().contains("model.reload.status"),
            "reload_status prints snapshot through command dispatcher");
        check(new YsmCommand().addTabCompletionOptions(sender, new String[] { "reload", "f" }).containsAll(List.of("fast", "full")),
            "reload completes both modes");
    }

    private static void workChecks() {
        List<ModelScanWork.Counts> observations = new ArrayList<>();
        AtomicBoolean processed = new AtomicBoolean();
        ModelScanWork.execute(() -> {
            ModelScanWork.submit(Path.of("a"), () -> { processed.set(true); ModelScanWork.reused(); });
            ModelScanWork.submit(Path.of("a"), () -> {});
            ModelScanWork.submit(Path.of("b"), () -> { throw new IllegalArgumentException("bad model fixture"); });
            if (processed.get()) throw new AssertionError("processed during discovery");
        }, observations::add);
        var last = observations.get(observations.size() - 1);
        check(last.processed() == 2 && last.total() == 2 && last.reused() == 1,
            "discovery deduplicates sources and accounts for failed models");
    }

    private static void createSource(Path dir) throws Exception {
        Files.createDirectories(dir);
        String geometry = "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":{\"identifier\":\"geometry.reload\",\"texture_width\":16,\"texture_height\":16},\"bones\":[{\"name\":\"body\",\"pivot\":[0,0,0],\"cubes\":[{\"origin\":[-4,0,-2],\"size\":[8,12,4],\"uv\":[0,0]}]}]}]}";
        // The sources must represent different models even before the hash-probe.txt edits.
        Files.writeString(dir.resolve("main.json"), geometry.replace("geometry.reload", "geometry." + dir.getFileName()));
        Files.writeString(dir.resolve("arm.json"), geometry);
        Files.writeString(dir.resolve("hash-probe.txt"), "A");
        ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), "png", dir.resolve("skin.png").toFile());
    }

    private static void deleteTree(Path path) throws Exception {
        Path allowed = ServerModelManager.CUSTOM.toAbsolutePath().normalize();
        Path target = path.toAbsolutePath().normalize();
        if (!target.startsWith(allowed) || target.equals(allowed)) throw new IllegalArgumentException("Outside fixture root");
        if (!Files.exists(path)) return;
        try (var paths = Files.walk(path)) {
            for (Path item : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(item);
        }
    }

    private static void waitUntil(AtomicBoolean completed) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!completed.get() && System.nanoTime() < deadline) { DeferredWork.drainServer(); Thread.sleep(2); }
        if (!completed.get()) throw new AssertionError("callback timeout");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
