package com.fox.ysmu.client.input;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;

import org.lwjgl.input.Keyboard;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.gui.ConfigScreen;
import com.fox.ysmu.client.gui.DisclaimerScreen;
import com.fox.ysmu.client.gui.PlayerModelScreen;
import com.gtnewhorizon.gtnhlib.eventbus.EventBusSubscriber;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.InputEvent;
import cpw.mods.fml.relauncher.Side;

@EventBusSubscriber(side = Side.CLIENT)
public class PlayerModelScreenKey {

    public static final KeyBinding PLAYER_MODEL_KEY = new KeyBinding(
        "key.yes_steve_model.player_model.desc",
        Keyboard.KEY_Y,
        "key.category.yes_steve_model");

    @SubscribeEvent
    public static void onKeyboardInput(InputEvent.KeyInputEvent event) {
        // Match the current press like upstream
        // tmp/YesSteveModel-dev-1.20/.../client/input/PlayerModelScreenKey.java:33-47 and InputCheckUtil.java:10-13,
        // rather than trusting the 1.7.10 KeyBinding press counter. Vanilla's key map can retain only one binding per
        // code, and other key listeners can consume that counter before this subscriber runs.
        if (!KeyInputMatcher.matchesKeyboardPress(PLAYER_MODEL_KEY)) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        // CU-03: thePlayer == null（主菜单/已断开）时打开模型界面会在渲染时 NPE，
        // 因此这里必须先判空，并把玩家显式传给界面（不再走无参构造器 / 不把 null 交给 ModelSelectionTarget.of）。
        if (mc.currentScreen != null || mc.thePlayer == null
            || !mc.inGameHasFocus
            || KeyInputMatcher.isShortcutSuppressed()) {
            return;
        }
        if (!KeyInputMatcher.isAltDown()) {
            return;
        }
        // Upstream (client/input/PlayerModelScreenKey.java:41-44): with a remote YSM channel present and the server's
        // CanSwitchModel off, the key opens the settings screen instead of the model screen - switching is refused
        // server-side anyway (network/message/SetModelAndTexture), so opening the picker would only offer clicks that
        // cannot land. The port's "remote channel present" is ServerSwitchState (see its javadoc: 1.7.10 has no
        // Forge config sync, so the flag arrives with S2CServerConfig in answer to the handshake).
        openPlayerModelScreen(mc);
    }

    @SubscribeEvent
    public static void onMouseInput(InputEvent.MouseInputEvent event) {
        if (!KeyInputMatcher.matchesMousePress(PLAYER_MODEL_KEY) || !KeyInputMatcher.isInGame()
            || KeyInputMatcher.isShortcutSuppressed()
            || !KeyInputMatcher.isAltDown()) {
            return;
        }
        openPlayerModelScreen(Minecraft.getMinecraft());
    }

    private static void openPlayerModelScreen(Minecraft mc) {
        if (ServerSwitchState.isModelSwitchBlocked()) {
            mc.displayGuiScreen(new ConfigScreen(null));
        } else if (Config.DISCLAIMER_SHOW) {
            mc.displayGuiScreen(new DisclaimerScreen());
        } else {
            mc.displayGuiScreen(new PlayerModelScreen(mc.thePlayer));
        }
    }
}
