package com.fox.ysmu.client;

import com.fox.ysmu.model.ReloadProgress;

/** Connection-owned view of the server's scan, separate from the client's asset-transfer progress. */
public final class ClientReloadProgress {

    private static volatile ReloadProgress progress;

    private ClientReloadProgress() {}

    public static ReloadProgress current() {
        return progress;
    }

    public static void accept(ReloadProgress value) {
        progress = value;
    }

    public static void reset() {
        progress = null;
    }
}
