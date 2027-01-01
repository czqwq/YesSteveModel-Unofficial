package com.fox.ysmu.model.resource.mxc;

import java.util.ArrayList;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.resources.I18n;

import org.lwjgl.opengl.GL11;

import com.fox.ysmu.client.gui.overlay.EditableOverlay;

/** PhysicsDebugHud.java:23-121. The default frame follows its content until edited. */
final class PhysicsOverlay extends EditableOverlay {

    static final PhysicsOverlay INSTANCE = new PhysicsOverlay();

    private PhysicsOverlay() {
        super(1);
    }

    @Override
    protected Bounds defaultBounds(int width, int height) {
        int panel = Math.min(Math.min(432, width - 12), Math.max(112, width / 2 - 12));
        return new Bounds(6, 6, Math.max(0, panel), Math.max(0, height - 12));
    }

    @Override
    protected Bounds drawPanel(Bounds bounds) {
        var client = Minecraft.getMinecraft();
        int width = bounds.width(), height = bounds.height() - 12;
        if (PhysicsDebug.target() == null || client.gameSettings.hideGUI
            || client.fontRenderer == null
            || width <= 12
            || height <= 0) return bounds;
        var font = client.fontRenderer;
        int line = font.FONT_HEIGHT + 1;
        var lines = PhysicsDebugHud.lines(PhysicsDebug.view());
        var rows = new ArrayList<String>();
        if (!customScale) fontScale = 1;
        float scale = Math.min(fontScale, (float) height / line);
        for (String value : lines)
            rows.addAll(font.listFormattedStringToWidth(value, Math.max(1, (int) ((width - 12) / scale))));
        if (!customScale && rows.size() * line > height && scale > 0.75f) {
            scale = fontScale = 0.75f;
            rows.clear();
            for (String value : lines)
                rows.addAll(font.listFormattedStringToWidth(value, (int) ((width - 12) / scale)));
        }
        int limit = (int) (height / (line * scale));
        if (limit < 1) return bounds;
        int count = rows.size() <= limit ? limit : Math.max(1, limit - 1);
        int pages = Math.max(1, (rows.size() + count - 1) / count);
        int page = PhysicsDebug.publishPageCount(pages);
        int first = (page - 1) * count, end = Math.min(rows.size(), first + count);
        boolean footer = pages > 1 && limit > 1;
        int x = bounds.x(), y = bounds.y();
        int panelHeight = 12 + (int) Math.ceil((end - first + (footer ? 1 : 0)) * line * scale);
        Gui.drawRect(x, y, x + width, y + panelHeight, 0xE51B212B);
        beginClip(x, y, width, panelHeight);
        try {
            GL11.glTranslatef(x + 6, y + 6, 0);
            GL11.glScalef(scale, scale, 1);
            for (int i = first; i < end; i++) font.drawString(rows.get(i), 0, (i - first) * line, 0xFFE8ECF3);
            if (footer) {
                String text = I18n.format("hud.ysm.physics.page", page, pages);
                float fit = Math.min(1, (width - 12) / (scale * font.getStringWidth(text)));
                GL11.glTranslatef(0, (end - first) * line, 0);
                GL11.glScalef(fit, fit, 1);
                font.drawString(text, 0, 0, 0xFFB9C5D6);
            }
        } finally {
            endClip();
        }
        return customBounds() ? bounds : new Bounds(x, y, width, panelHeight);
    }
}
