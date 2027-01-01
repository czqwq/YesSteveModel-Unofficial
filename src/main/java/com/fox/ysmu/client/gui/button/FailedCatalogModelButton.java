package com.fox.ysmu.client.gui.button;

import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.util.EnumChatFormatting;

import com.fox.ysmu.client.ClientFailedCatalogEntry;
import com.fox.ysmu.client.gui.ModelBrowserState;

/** FailedCatalogModelButton.java:17-52. A failed publication has no selectable render target. */
public final class FailedCatalogModelButton extends GuiButton {

    private final ClientFailedCatalogEntry entry;

    public FailedCatalogModelButton(int id, int x, int y, ClientFailedCatalogEntry entry) {
        super(id, x, y, 52, 90, ModelBrowserState.modelTitle(entry.displayPath()));
        this.entry = entry;
        enabled = false;
    }

    public String displayPath() {
        return entry.displayPath();
    }

    public boolean containsPoint(int mx, int my) {
        return visible && mx >= xPosition && mx < xPosition + width && my >= yPosition && my < yPosition + height;
    }

    public List<String> tooltips() {
        return List.of(EnumChatFormatting.GRAY + displayPath(), EnumChatFormatting.RED + entry.error());
    }

    @Override
    public void drawButton(Minecraft mc, int mouseX, int mouseY) {
        if (!visible) return;
        var font = mc.fontRenderer;
        int center = xPosition + width / 2;
        drawGradientRect(xPosition, yPosition, xPosition + width, yPosition + height, 0xFF2E2E2E, 0xFF2E2E2E);
        drawCenteredString(font, "!", center, yPosition + (height - 20) / 2, 0xFFE57373);
        List<String> lines = font.listFormattedStringToWidth(displayString, 45);
        int y = yPosition + height - (lines.size() > 1 ? 19 : 15);
        for (int i = 0; i < Math.min(2, lines.size()); i++) {
            drawCenteredString(font, lines.get(i), center, y + i * 9, 0xFF9E9E9E);
        }
    }
}
