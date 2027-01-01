package com.fox.ysmu.client.debug;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.util.ScreenShotHelper;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientReloadProgress;
import com.fox.ysmu.model.ReloadProgress;
import com.fox.ysmu.model.ReloadProgress.Mode;
import com.fox.ysmu.model.ReloadProgress.Phase;
import com.fox.ysmu.ysmu;

/** Opt-in actual command/network/HUD check in ModelDebugCapture's disposable integrated world. */
final class ReloadDebugProbe {

    private final Minecraft mc;
    private final File output;
    private final List<String> results = new ArrayList<>();
    private int ticks;
    private int stage;
    private int wait;
    private boolean fullShot;
    private boolean fastShot;

    ReloadDebugProbe(Minecraft mc, File output) {
        this.mc = mc;
        this.output = output;
        Config.SHOW_LOADING_PROGRESS = true;
        mc.gameSettings.hideGUI = false;
    }

    boolean tick() {
        try {
            if (++ticks > 3600) {
                results.add("FAIL\ttimeout");
                return finish();
            }
            if (stage == 0 && ticks >= 100) {
                mc.thePlayer.sendChatMessage("/ysm reload full");
                stage = 1;
            }
            ReloadProgress progress = ClientReloadProgress.current();
            if (stage == 1 && progress != null && progress.mode() == Mode.FULL) {
                if (!fullShot && progress.phase() == Phase.PROCESSING
                    && progress.total() > 0
                    && progress.processed() >= Math.max(1, progress.total() / 4)) {
                    shot("reload-full-progress.png");
                    fullShot = true;
                }
                if (progress.phase() == Phase.COMPLETE) {
                    results.add(
                        (progress.reused() == 0 && progress.total() == progress.processed() ? "PASS" : "FAIL")
                            + "\tfull-complete\t"
                            + progress);
                    results.add((fullShot ? "PASS" : "FAIL") + "\tfull-progress-visible");
                    mc.thePlayer.sendChatMessage("/ysm reload_status");
                    stage = 2;
                    wait = 20;
                }
            } else if (stage == 2 && --wait <= 0) {
                shot("reload-full-status.png");
                mc.thePlayer.sendChatMessage("/ysm reload fast");
                stage = 3;
            } else if (stage == 3 && progress != null && progress.mode() == Mode.FAST) {
                if (!fastShot && progress.phase() == Phase.PROCESSING
                    && progress.total() > 0
                    && progress.processed() >= Math.max(1, progress.total() / 4)) {
                    shot("reload-fast-progress.png");
                    fastShot = true;
                }
                if (progress.phase() == Phase.COMPLETE) {
                    results.add(
                        (progress.reused() > 0 && progress.processed() == progress.total() ? "PASS" : "FAIL")
                            + "\tfast-complete\t"
                            + progress);
                    results.add((fastShot ? "PASS" : "FAIL") + "\tfast-progress-visible");
                    mc.thePlayer.sendChatMessage("/ysm reload_status");
                    stage = 4;
                    wait = 20;
                }
            } else if (stage == 4 && --wait <= 0) {
                shot("reload-fast-status.png");
                return finish();
            }
            return false;
        } catch (Throwable failure) {
            ysmu.LOG.error("Reload capture failed", failure);
            results.add("FAIL\t" + failure);
            return finish();
        }
    }

    private void shot(String name) {
        ScreenShotHelper.saveScreenshot(output, name, mc.displayWidth, mc.displayHeight, mc.getFramebuffer());
    }

    private boolean finish() {
        try {
            Files.write(
                output.toPath()
                    .resolve("reload-check.tsv"),
                results);
        } catch (Exception failure) {
            ysmu.LOG.error("Cannot write reload capture results", failure);
        }
        ysmu.LOG.info("RELOAD_CAPTURE_RESULT {}", results);
        return true;
    }
}
