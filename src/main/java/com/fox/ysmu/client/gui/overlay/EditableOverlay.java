package com.fox.ysmu.client.gui.overlay;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.util.MathHelper;

import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;

import com.fox.ysmu.client.input.ExtraPlayerConfigKey;
import com.fox.ysmu.client.input.KeyInputMatcher;

/** EditableOverlay.java:17-218. Session layout, independent of the paper doll's saved position. */
public abstract class EditableOverlay {

    private static final int HANDLE_SIZE = 8, MIN_HEIGHT = 36, FRAME = 0xFFCCCCCC;
    protected static final int MIN_WIDTH = 128;
    private static EditableOverlay active;
    private Bounds layout;
    protected float fontScale;
    protected boolean customScale;
    private LayoutEditor editor;

    protected EditableOverlay(float initialScale) {
        fontScale = initialScale;
    }

    public final boolean isVisible() {
        return active == this;
    }

    public final void show() {
        if (active == this) return;
        if (active != null) active.hide();
        active = this;
        visibilityChanged(true);
    }

    public final void hide() {
        if (active != this) return;
        active = null;
        visibilityChanged(false);
        if (editor != null && Minecraft.getMinecraft().currentScreen == editor) Minecraft.getMinecraft()
            .displayGuiScreen(null);
    }

    protected void visibilityChanged(boolean visible) {}

    public static boolean openEditor() {
        if (active == null) return false;
        Minecraft.getMinecraft()
            .displayGuiScreen(active.new LayoutEditor());
        return true;
    }

    public static void renderHud(ScaledResolution screen) {
        var panel = active;
        if (panel != null && panel.editor == null)
            panel.drawPanel(panel.bounds(screen.getScaledWidth(), screen.getScaledHeight()));
    }

    protected abstract Bounds defaultBounds(int width, int height);

    protected abstract Bounds drawPanel(Bounds bounds);

    protected final boolean customBounds() {
        return layout != null;
    }

    private Bounds bounds(int width, int height) {
        return (layout == null ? defaultBounds(width, height) : layout).clamp(width, height);
    }

    protected static void beginClip(int x, int y, int width, int height) {
        var client = Minecraft.getMinecraft();
        int factor = new ScaledResolution(client, client.displayWidth, client.displayHeight).getScaleFactor();
        GL11.glPushAttrib(GL11.GL_SCISSOR_BIT);
        GL11.glEnable(GL11.GL_SCISSOR_TEST);
        GL11.glScissor(x * factor, client.displayHeight - (y + height) * factor, width * factor, height * factor);
        GL11.glPushMatrix();
    }

    protected static void endClip() {
        GL11.glPopMatrix();
        GL11.glPopAttrib();
    }

    public record Bounds(int x, int y, int width, int height) {

        Bounds clamp(int screenWidth, int screenHeight) {
            int width = Math.min(this.width, screenWidth);
            int height = Math.min(this.height, screenHeight);
            return new Bounds(
                MathHelper.clamp_int(x, 0, screenWidth - width),
                MathHelper.clamp_int(y, 0, screenHeight - height),
                width,
                height);
        }

        public Bounds drag(int dx, int dy, boolean resizing, int screenWidth, int screenHeight) {
            if (!resizing) return new Bounds(x + dx, y + dy, width, height).clamp(screenWidth, screenHeight);
            int maxWidth = screenWidth - x;
            int maxHeight = screenHeight - y;
            return new Bounds(
                x,
                y,
                MathHelper.clamp_int(width + dx, Math.min(MIN_WIDTH, maxWidth), maxWidth),
                MathHelper.clamp_int(height + dy, Math.min(MIN_HEIGHT, maxHeight), maxHeight));
        }

        boolean contains(double mouseX, double mouseY) {
            return mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + height;
        }

        int handleLeft() {
            return x + Math.max(0, width - HANDLE_SIZE);
        }

        int handleTop() {
            return y + Math.max(0, height - HANDLE_SIZE);
        }
    }

    private final class LayoutEditor extends GuiScreen {

        private Bounds frame, dragOrigin;
        private int pressX, pressY;
        private boolean resizing;

        @Override
        public void onGuiClosed() {
            if (editor == this) editor = null;
        }

        @Override
        public boolean doesGuiPauseGame() {
            return false;
        }

        @Override
        public void initGui() {
            editor = this;
            dragOrigin = null;
            frame = bounds(width, height);
        }

        @Override
        public void drawScreen(int mouseX, int mouseY, float partial) {
            if (!isVisible()) {
                mc.displayGuiScreen(null);
                return;
            }
            frame = drawPanel(bounds(width, height));
            int x = frame.x, y = frame.y, right = x + frame.width, bottom = y + frame.height;
            drawRect(x, y, right, y + 1, FRAME);
            drawRect(x, bottom - 1, right, bottom, FRAME);
            drawRect(x, y, x + 1, bottom, FRAME);
            drawRect(right - 1, y, right, bottom, FRAME);
            drawRect(frame.handleLeft(), frame.handleTop(), right, bottom, FRAME);
        }

        @Override
        protected void mouseClicked(int x, int y, int button) {
            if (button - 100 == ExtraPlayerConfigKey.EXTRA_PLAYER_RENDER_KEY.getKeyCode()
                && KeyInputMatcher.isAltDown()) {
                mc.displayGuiScreen(null);
                return;
            }
            if (button != 0 || !frame.contains(x, y)) return;
            dragOrigin = frame;
            pressX = x;
            pressY = y;
            resizing = x >= frame.handleLeft() && y >= frame.handleTop();
        }

        @Override
        protected void mouseClickMove(int x, int y, int button, long elapsed) {
            if (button == 0 && dragOrigin != null)
                layout = dragOrigin.drag(x - pressX, y - pressY, resizing, width, height);
        }

        @Override
        protected void mouseMovedOrUp(int x, int y, int button) {
            if (button == 0) dragOrigin = null;
        }

        @Override
        public void handleMouseInput() {
            super.handleMouseInput();
            int delta = Mouse.getEventDWheel();
            if (delta != 0) {
                fontScale = MathHelper.clamp_float(fontScale + (delta > 0 ? 0.125f : -0.125f), 0.5f, 3f);
                customScale = true;
            }
        }

        @Override
        protected void keyTyped(char character, int key) {
            if (key == ExtraPlayerConfigKey.EXTRA_PLAYER_RENDER_KEY.getKeyCode() && KeyInputMatcher.isAltDown()) {
                if (!Keyboard.isRepeatEvent()) mc.displayGuiScreen(null);
            } else super.keyTyped(character, key);
        }
    }
}
