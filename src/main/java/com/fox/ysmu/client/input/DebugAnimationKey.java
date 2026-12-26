package com.fox.ysmu.client.input;

import net.minecraft.client.settings.KeyBinding;

import org.lwjgl.input.Keyboard;

import com.fox.ysmu.client.gui.overlay.DebugAnimationScreen;
import com.gtnewhorizon.gtnhlib.eventbus.EventBusSubscriber;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.InputEvent;
import cpw.mods.fml.relauncher.Side;

/** DebugAnimationKey.java:17-40. Use the existing 1.7 chord matcher. */
@EventBusSubscriber(side = Side.CLIENT)
public final class DebugAnimationKey {

    public static final KeyBinding KEY = new KeyBinding(
        "key.yes_steve_model.debug_animation.desc",
        Keyboard.KEY_B,
        "key.category.yes_steve_model");

    @SubscribeEvent
    public static void onKeyboard(InputEvent.KeyInputEvent event) {
        if (KeyInputMatcher.matchesKeyboardPress(KEY)) toggle();
    }

    @SubscribeEvent
    public static void onMouse(InputEvent.MouseInputEvent event) {
        if (KeyInputMatcher.matchesMousePress(KEY)) toggle();
    }

    private static void toggle() {
        if (KeyInputMatcher.isInGame() && KeyInputMatcher.isAltDown() && !KeyInputMatcher.isShortcutSuppressed())
            DebugAnimationScreen.toggle();
    }
}
