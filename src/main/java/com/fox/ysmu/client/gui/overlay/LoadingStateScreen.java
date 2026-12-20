package com.fox.ysmu.client.gui.overlay;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.StatCollector;

import com.fox.ysmu.Config;
import com.fox.ysmu.Config.LoadingStatePosition;
import com.fox.ysmu.client.ClientReloadProgress;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.model.ReloadProgress;
import com.fox.ysmu.model.ReloadProgress.Phase;

/** LoadingStateScreen.java:15-56 and CatalogProgressText.java:9-15 from the 1.20 client. */
public final class LoadingStateScreen {

    private static final int BAR_WIDTH = 150;

    private LoadingStateScreen() {}

    public static void render(int width, int height) {
        if (!Config.SHOW_LOADING_PROGRESS) return;
        ReloadProgress progress = ClientReloadProgress.current();
        boolean scanning = progress != null && progress.active();
        boolean syncing = OpenYsmModelSyncClient.isSyncInProgress();
        if (!scanning && !syncing) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null || mc.fontRenderer == null) return;
        LoadingStatePosition position = Config.LOADING_STATE_POSITION;
        int y = position.y(height);
        if (scanning) {
            String text = StatCollector
                .translateToLocalFormatted("gui.yes_steve_model.sync_hint.title", detail(progress));
            draw(mc.fontRenderer, position, width, y, text, progress.processed(), barTotal(progress));
            // The 1.7 transport can also be transferring a previously published catalog.
            y += y == 10 ? 26 : -26;
        }
        if (syncing) {
            int loaded = OpenYsmModelSyncClient.syncLoaded();
            int total = OpenYsmModelSyncClient.syncTotal();
            String status = total > 0 ? loaded + " / " + total
                : StatCollector.translateToLocal("gui.yes_steve_model.sync_waiting");
            String text = StatCollector.translateToLocal("gui.yes_steve_model.sync_model") + " " + status;
            draw(mc.fontRenderer, position, width, y, text, loaded, total);
            if (total <= 0) {
                int x = position.x(width, BAR_WIDTH);
                int pulse = (int) ((System.currentTimeMillis() % 2000L) / 2000.0f * BAR_WIDTH);
                Gui.drawRect(x, y + 12, x + BAR_WIDTH, y + 22, 0xFF555555);
                Gui.drawRect(x + pulse, y + 12, x + Math.min(pulse + BAR_WIDTH / 4, BAR_WIDTH), y + 22, 0xFF00FF00);
            }
        }
    }

    public static int barTotal(ReloadProgress progress) {
        return progress.phase() == Phase.PROCESSING && progress.total() > 0 ? progress.total() : 0;
    }

    private static String detail(ReloadProgress progress) {
        return switch (progress.phase()) {
            case DISCOVERING -> EnumChatFormatting.LIGHT_PURPLE
                + StatCollector.translateToLocal("gui.yes_steve_model.catalog_progress.discovering");
            case PROCESSING -> EnumChatFormatting.GREEN + StatCollector.translateToLocalFormatted(
                "gui.yes_steve_model.catalog_progress.processing",
                progress.processed(),
                progress.total());
            case FINALIZING -> EnumChatFormatting.GOLD
                + StatCollector.translateToLocal("gui.yes_steve_model.catalog_progress.finalizing");
            default -> StatCollector.translateToLocal(progress.phaseKey());
        };
    }

    private static void draw(FontRenderer font, LoadingStatePosition position, int width, int y, String text,
        int loaded, int total) {
        font.drawStringWithShadow(text, position.x(width, font.getStringWidth(text)), y, 0xFFFFFF);
        if (total <= 0) return;
        int x = position.x(width, BAR_WIDTH);
        int barY = y + 12;
        int fill = Math.min(BAR_WIDTH, (int) (BAR_WIDTH * ((float) loaded / total)));
        Gui.drawRect(x, barY, x + BAR_WIDTH, barY + 10, 0xFF555555);
        Gui.drawRect(x, barY, x + fill, barY + 10, 0xFF00FF00);
    }
}
