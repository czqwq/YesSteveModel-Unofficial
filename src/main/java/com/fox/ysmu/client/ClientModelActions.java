package com.fox.ysmu.client;

import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.SetPlayAnimation;

/** ClientModelActions.java:46-70 applies the local action before reporting it to the selection owner. */
public final class ClientModelActions {

    private ClientModelActions() {}

    public static void playSelfAnimation(ExtendedModelInfo info, String animation) {
        info.playAnimation(animation);
        if (reportsToServer(info)) NetworkHandler.CHANNEL.sendToServer(new SetPlayAnimation(animation));
    }

    public static void stopSelfAnimation(ExtendedModelInfo info) {
        info.stopAnimation();
        if (reportsToServer(info)) NetworkHandler.CHANNEL.sendToServer(SetPlayAnimation.stop());
    }

    private static boolean reportsToServer(ExtendedModelInfo info) {
        return !ClientSelectionOwner.isLocal() && !ClientModelManager.isClientOnlyModel(info.getModelId());
    }
}
