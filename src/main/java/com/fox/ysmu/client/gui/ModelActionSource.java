package com.fox.ysmu.client.gui;

import java.util.Objects;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedModelInfo;

/**
 * ClientModelActions.AnimationSource (upstream ClientModelActions.java:24-44) is shared by the wheel and
 * its settings. This port uses two screens, and its player session can first become available after initGui.
 */
final class ModelActionSource {

    private final EntityPlayer player;
    private final ResourceLocation model;
    private ClientSelectionOwner.ResetSource installed;
    private boolean resetAccepted;

    ModelActionSource(EntityPlayer player, ResourceLocation model) {
        this.player = player;
        this.model = model;
        this.installed = ClientSelectionOwner.get()
            .resetSource();
    }

    boolean canInteract(GuiScreen screen) {
        Minecraft client = Minecraft.getMinecraft();
        if (resetAccepted || player == null || client.thePlayer != player || client.currentScreen != screen)
            return false;
        var info = ExtendedModelInfo.get(player);
        if (info == null || !Objects.equals(model, info.getModelId())) return false;
        var current = ClientSelectionOwner.get()
            .resetSource();
        if (installed != null && (current == null || installed.operation() != current.operation()
            || installed.session() != current.session())) return false;
        installed = current;
        return true;
    }

    boolean resetRequested() {
        return !resetAccepted && installed != null
            && Objects.equals(model, installed.model())
            && ClientSelectionOwner.get()
                .resetRequested(installed);
    }

    // AnimationRouletteScreen.java:413-437. A refusal still consumes the original reset click.
    void confirmReset(GuiScreen screen) {
        Minecraft client = Minecraft.getMinecraft();
        if (resetAccepted || client.currentScreen != screen || client.thePlayer != player) return;
        if (ClientSelectionOwner.get()
            .confirmReset(installed)) {
            resetAccepted = true;
            client.displayGuiScreen(null);
        } else {
            player.addChatMessage(new ChatComponentTranslation("gui.yes_steve_model.roulette.reset_unavailable"));
        }
    }
}
