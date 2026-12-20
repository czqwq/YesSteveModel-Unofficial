package com.fox.ysmu.client.input;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;

import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;

import com.fox.ysmu.client.gui.debug.DebugOverlay;

/** Input helpers for shortcuts which have to recognize their actual event, including remapped mouse buttons. */
public final class KeyInputMatcher {

    private static boolean modifierStateInitialized;
    private static boolean leftAltDown;
    private static boolean rightAltDown;

    private KeyInputMatcher() {}

    /**
     * Matches the keyboard event currently being dispatched. Forge 1.7.10 {@code KeyBinding} stores only one binding
     * per key unless a compatibility mod replaces that map, so chord shortcuts must not depend on its press counter.
     */
    public static boolean matchesKeyboardPress(KeyBinding binding) {
        observeModifierState();
        int eventKey = Keyboard.getEventKey();
        if (eventKey != binding.getKeyCode()) {
            return false;
        }
        // Keep the KeyBinding's one-shot count drained for callers and compatibility mods which still inspect it.
        binding.isPressed();
        return eventKey > Keyboard.KEY_NONE && Keyboard.getEventKeyState() && !Keyboard.isRepeatEvent();
    }

    /** Matches a remapped mouse button, whose 1.7.10 binding code is {@code button - 100}. */
    public static boolean matchesMousePress(KeyBinding binding) {
        int button = Mouse.getEventButton();
        if (button < 0 || button - 100 != binding.getKeyCode()) {
            return false;
        }
        binding.isPressed();
        return Mouse.getEventButtonState();
    }

    public static boolean isAltDown() {
        if (!modifierStateInitialized) {
            return Keyboard.isKeyDown(Keyboard.KEY_LMENU) || Keyboard.isKeyDown(Keyboard.KEY_RMENU);
        }
        return leftAltDown || rightAltDown;
    }

    /**
     * Replays Alt press/release events in queue order. Reading only {@code Keyboard.isKeyDown} at the Y event can miss
     * a quick Alt+Y tap when both releases have already updated lwjgl3ify's physical-state buffer.
     */
    public static void observeModifierState() {
        if (!modifierStateInitialized) {
            leftAltDown = Keyboard.isKeyDown(Keyboard.KEY_LMENU);
            rightAltDown = Keyboard.isKeyDown(Keyboard.KEY_RMENU);
            modifierStateInitialized = true;
        }
        int eventKey = Keyboard.getEventKey();
        if (eventKey == Keyboard.KEY_LMENU) {
            leftAltDown = Keyboard.getEventKeyState();
        } else if (eventKey == Keyboard.KEY_RMENU) {
            rightAltDown = Keyboard.getEventKeyState();
        }
    }

    public static void resetModifierState() {
        modifierStateInitialized = false;
        leftAltDown = false;
        rightAltDown = false;
    }

    /** Keep shortcuts inactive while the player is typing into the debug overlay's filter. */
    public static boolean isShortcutSuppressed() {
        return DebugOverlay.isSearching();
    }

    public static boolean isInGame() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc != null && mc.thePlayer != null && mc.currentScreen == null && mc.inGameHasFocus;
    }
}
