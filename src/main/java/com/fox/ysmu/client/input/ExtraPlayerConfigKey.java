package com.fox.ysmu.client.input;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;

import org.lwjgl.input.Keyboard;

import com.fox.ysmu.client.gui.ExtraPlayerConfigScreen;
import com.fox.ysmu.client.gui.overlay.EditableOverlay;
import com.gtnewhorizon.gtnhlib.eventbus.EventBusSubscriber;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.InputEvent;
import cpw.mods.fml.relauncher.Side;

@EventBusSubscriber(side = Side.CLIENT)
public class ExtraPlayerConfigKey {

    public static final KeyBinding EXTRA_PLAYER_RENDER_KEY = new KeyBinding(
        "key.yes_steve_model.open_extra_player_render.desc",
        Keyboard.KEY_P,
        "key.category.yes_steve_model");

    @SubscribeEvent
    public static void onKeyboardInput(InputEvent.KeyInputEvent event) {
        // Match the current event as upstream InputCheckUtil.keyIsMatch does
        // (tmp/YesSteveModel-dev-1.20/.../client/input/ExtraPlayerConfigKey.java:32-37 and InputCheckUtil.java:10-13).
        if (!KeyInputMatcher.matchesKeyboardPress(EXTRA_PLAYER_RENDER_KEY)) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.currentScreen != null || mc.thePlayer == null
            || !mc.inGameHasFocus
            || KeyInputMatcher.isShortcutSuppressed()) {
            return;
        }
        if (KeyInputMatcher.isAltDown()) {
            if (!EditableOverlay.openEditor()) mc.displayGuiScreen(new ExtraPlayerConfigScreen());
        }
    }

    @SubscribeEvent
    public static void onMouseInput(InputEvent.MouseInputEvent event) {
        if (KeyInputMatcher.matchesMousePress(EXTRA_PLAYER_RENDER_KEY) && KeyInputMatcher.isInGame()
            && !KeyInputMatcher.isShortcutSuppressed()
            && KeyInputMatcher.isAltDown()) {
            if (!EditableOverlay.openEditor()) Minecraft.getMinecraft()
                .displayGuiScreen(new ExtraPlayerConfigScreen());
        }
    }
}
