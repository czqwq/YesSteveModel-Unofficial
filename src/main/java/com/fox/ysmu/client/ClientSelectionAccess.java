package com.fox.ysmu.client;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedAuthModels;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.ServerModelManager;

/**
 * MinecraftSelectionHost.java:97-116 and PlayerModelScreen.java:351-371 use the local player's grants for a
 * local catalog and the session publication for a remote catalog. Both the picker and its selection owner must
 * consult the same authority, including when a texture page stays open across a grant change.
 */
public final class ClientSelectionAccess {

    private static final ResourceLocation DEFAULT = ExtendedModelInfo.intrinsicDefaultModelId();

    private ClientSelectionAccess() {}

    public static boolean requiresAuth(@Nullable ResourceLocation model) {
        if (model == null || DEFAULT.equals(model)) return false;
        return ClientSelectionOwner.isLocal() ? ServerModelManager.isAuthModel(model)
            : ClientModelAccess.requiresAuth(model);
    }

    public static boolean needsAuth(@Nullable ResourceLocation model) {
        if (model == null || DEFAULT.equals(model)) return false;
        if (!ClientSelectionOwner.isLocal()) return ClientModelAccess.needsAuth(model);
        if (!ServerModelManager.isAuthModel(model)) return false;
        var client = Minecraft.getMinecraft();
        var auth = client == null || client.thePlayer == null ? null : ExtendedAuthModels.get(client.thePlayer);
        return auth == null || !auth.containModel(model);
    }
}
