package com.fox.ysmu.client.audio;

import com.fox.ysmu.api.client.audio.AudioBackend;
import com.fox.ysmu.util.Md5Utils;

/** AudioCacheKey.java:9-21. Keep the immutable media signature, never an asset, its bytes or a playback cursor. */
record AudioCacheKey(String representation, String mediaIdentity, int channels, long frames, int preSkip,
    int outputGain, int outputFormatVersion) {

    static AudioCacheKey from(String representation, AudioBackend.Media media) {
        return new AudioCacheKey(
            representation,
            Md5Utils.toHexString(media.identity()),
            media.channels(),
            media.frames(),
            media.preSkip(),
            media.outputGain(),
            1);
    }
}
