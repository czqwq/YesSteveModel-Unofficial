package com.fox.ysmu.client.debug;

import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.inventory.GuiContainerCreative;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.ScreenShotHelper;

import org.lwjgl.opengl.Display;

import com.fox.ysmu.client.gui.PlayerModelScreen;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.core.snapshot.BoneSnapshot;

/** Opt-in measurements in the capture harness' disposable world. No production rendering policy changes. */
final class PerformanceDebugProbe {

    private static final String[] SCENES = { "third_idle", "third_walk", "first_idle", "inventory", "catalog" };
    private static final int WARMUP_TICKS = 60;
    private static final int MEASURE_TICKS = 140;
    private final Minecraft mc = Minecraft.getMinecraft();
    private final ResourceLocation model;
    private final File output;
    private final String label;
    private final Method windowMarker;
    private final long[] intervals = new long[131072];
    private final long[] renders = new long[131072];
    private final int savedView;
    private final int savedLimit;
    private final boolean savedVsync;
    private final boolean savedHideGui;
    private int scene, tick, count, renderCount;
    private long lastEnd, renderStart, startEpoch;
    private double startX, startZ;
    private boolean measuring, done;

    static boolean enabled() {
        return "1".equals(System.getenv("YSMU_DEBUG_PERF"));
    }

    PerformanceDebugProbe(ResourceLocation model, File output, int index) {
        this.model = model;
        this.output = output;
        this.label = "model" + index;
        // Only capture-isolated.gradle supplies this JDK 25 helper. The shipped Java 8 mod has no JFR dependency.
        try {
            windowMarker = Boolean.getBoolean("ysmu.captureJfrMarkers")
                ? Class.forName("com.fox.ysmu.perf.PerformanceWindowEvent", true, ClassLoader.getSystemClassLoader())
                    .getMethod("mark", String.class, String.class, String.class, boolean.class)
                : null;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot load the isolated JFR window marker", failure);
        }
        savedView = mc.gameSettings.thirdPersonView;
        savedLimit = mc.gameSettings.limitFramerate;
        savedVsync = mc.gameSettings.enableVsync;
        savedHideGui = mc.gameSettings.hideGUI;
        mc.gameSettings.hideGUI = false;
        mc.gameSettings.limitFramerate = 260;
        mc.gameSettings.enableVsync = false;
        Display.setVSyncEnabled(false);
        ysmu.LOG.info(
            "[YSMU-PERF] engine={} resolution={}x{} native={} model={}",
            AnimationController.class.getProtectionDomain()
                .getCodeSource()
                .getLocation(),
            mc.displayWidth,
            mc.displayHeight,
            NativeLoader.status(),
            model);
        try {
            boolean baseline = Modifier.isStatic(
                AnimationController.class
                    .getDeclaredMethod(
                        "blendRotation",
                        double[].class,
                        BoneSnapshot.class,
                        BoneSnapshot.class,
                        double.class)
                    .getModifiers());
            ysmu.LOG.info("[YSMU-PERF] variant={}", baseline ? "baseline" : "optimized");
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot identify the loaded engine", failure);
        }
    }

    void frame(boolean start) {
        if (!measuring) return;
        long now = System.nanoTime();
        if (start) {
            renderStart = now;
            return;
        }
        if (lastEnd != 0 && count < intervals.length) intervals[count++] = now - lastEnd;
        if (renderStart != 0 && renderCount < renders.length) renders[renderCount++] = now - renderStart;
        lastEnd = now;
    }

    boolean tick() {
        if (done) return true;
        try {
            if (tick == 0) {
                KeyBinding.setKeyBindState(mc.gameSettings.keyBindForward.getKeyCode(), scene == 1);
                mc.gameSettings.thirdPersonView = scene == 2 ? 0 : 2;
                mc.thePlayer.setPositionAndUpdate(0.5, 5, 0.5);
                mc.thePlayer.rotationYaw = 0;
                mc.thePlayer.rotationPitch = 0;
                if (scene == 3) mc.displayGuiScreen(new GuiInventory(mc.thePlayer));
                else if (scene == 4) mc.displayGuiScreen(new PlayerModelScreen());
                else mc.displayGuiScreen(null);
                ysmu.LOG.info("[YSMU-PERF] model={} scene={} warmup", model, SCENES[scene]);
            }
            tick++;
            if (scene == 1) KeyBinding.setKeyBindState(mc.gameSettings.keyBindForward.getKeyCode(), true);
            if (tick == WARMUP_TICKS) {
                count = 0;
                renderCount = 0;
                lastEnd = 0;
                renderStart = 0;
                startX = mc.thePlayer.posX;
                startZ = mc.thePlayer.posZ;
                startEpoch = boundary(true);
                measuring = true;
            }
            if (tick >= WARMUP_TICKS + MEASURE_TICKS) {
                measuring = false;
                report();
                // Screenshots and disk output are outside the measurement window.
                ScreenShotHelper.saveScreenshot(
                    output,
                    label + "-perf-" + SCENES[scene] + ".png",
                    mc.displayWidth,
                    mc.displayHeight,
                    mc.getFramebuffer());
                if (++scene == SCENES.length) {
                    close();
                    return true;
                }
                tick = 0;
            }
        } catch (Exception failure) {
            close();
            ysmu.LOG.error("[YSMU-PERF] RESULT fail=1 model=" + model, failure);
        }
        return done;
    }

    private long boundary(boolean start) throws ReflectiveOperationException {
        if (windowMarker == null) return System.currentTimeMillis();
        return (long) windowMarker.invoke(null, label, ModelIdUtil.getModelDisplayName(model), SCENES[scene], start);
    }

    private void report() throws Exception {
        long endEpoch = boundary(false);
        if (count < 60 || renderCount < 60 || count == intervals.length)
            throw new IllegalStateException("insufficient or overflowing frame capture: " + count);
        double distance = Math.hypot(mc.thePlayer.posX - startX, mc.thePlayer.posZ - startZ);
        if (scene == 1 && distance < 1) throw new IllegalStateException("walking scene did not move: " + distance);
        if (scene == 3 && !(mc.currentScreen instanceof GuiInventory)
            && !(mc.currentScreen instanceof GuiContainerCreative))
            throw new IllegalStateException("inventory scene lost its screen");
        if (scene == 4 && !(mc.currentScreen instanceof PlayerModelScreen))
            throw new IllegalStateException("catalog scene lost its screen");
        long total = 0;
        int slow = 0;
        for (int i = 0; i < count; i++) {
            total += intervals[i];
            if (intervals[i] > 50_000_000L) slow++;
        }
        Arrays.sort(intervals, 0, count);
        Arrays.sort(renders, 0, renderCount);
        String row = String.format(
            Locale.ROOT,
            "%s\t%s\t%s\t%d\t%d\t%d\t%.3f\t%.3f\t%.3f\t%.3f\t%.3f\t%d\t%.3f%n",
            label,
            ModelIdUtil.getModelDisplayName(model),
            SCENES[scene],
            startEpoch,
            endEpoch,
            count,
            count * 1e9 / total,
            percentile(intervals, count, .5),
            percentile(intervals, count, .95),
            percentile(intervals, count, .99),
            percentile(renders, renderCount, .95),
            slow,
            distance);
        File report = new File(output, "performance.tsv");
        if (!report.isFile()) Files.write(
            report.toPath(),
            ("model\tname\tscene\tstart_epoch_ms\tend_epoch_ms\tframes\tfps\tp50_ms\tp95_ms\tp99_ms\trender_p95_ms\tover50ms\tdistance\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(report.toPath(), row.getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);
        ysmu.LOG.info("[YSMU-PERF] PASS {}", row.trim());
    }

    private static double percentile(long[] values, int count, double p) {
        return values[Math.min(count - 1, (int) Math.ceil(count * p) - 1)] / 1e6;
    }

    void close() {
        measuring = false;
        done = true;
        KeyBinding.setKeyBindState(mc.gameSettings.keyBindForward.getKeyCode(), false);
        mc.displayGuiScreen(null);
        mc.gameSettings.thirdPersonView = savedView;
        mc.gameSettings.limitFramerate = savedLimit;
        mc.gameSettings.enableVsync = savedVsync;
        mc.gameSettings.hideGUI = savedHideGui;
        Display.setVSyncEnabled(savedVsync);
    }
}
