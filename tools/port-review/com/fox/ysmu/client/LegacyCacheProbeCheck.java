package com.fox.ysmu.client;

import java.nio.file.Path;
import java.util.List;

/** Allows the network fixture to exercise the actual worker without scheduling a Minecraft callback. */
public final class LegacyCacheProbeCheck {

    private LegacyCacheProbeCheck() {}

    public static String[] probe(Path cache, List<String> offered, long generation) {
        return ClientModelManager.verifiedLegacyCandidates(cache, offered, generation, null);
    }
}
