package com.fox.ysmu.model.preview;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.util.Md5Utils;

/**
 * The 1.7 catalog exposes a resource id and an immutable bake identity in place of ModelFileIdentity.
 * RequestLoadModel and OpenYsmModelSyncClient already use these exact keys for registration.
 */
public record PreviewKey(String model, String signature) {

    private static final Pattern SIGNATURE = Pattern.compile("l:[0-9a-fA-F]{32}|o:[0-9a-f]{1,16}:[0-9a-f]{1,16}");
    public static final int MAX_NAME_BYTES = 4096;

    public PreviewKey {
        if (model == null || model.isBlank()
            || model.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES
            || !validSignature(signature)) {
            throw new IllegalArgumentException("Invalid preview identity");
        }
    }

    /** Both the presentation cache and remote usage consume the verified registration identity. */
    public static boolean validSignature(String signature) {
        return signature != null && SIGNATURE.matcher(signature)
            .matches();
    }

    public static PreviewKey of(String id, ServerModelInfo legacy, OpenYsmSyncInfo open) {
        if (open != null) return new PreviewKey(
            id,
            "o:" + Long.toHexString(open.getHash1()) + ":" + Long.toHexString(open.getHash2()));
        if (legacy == null || !ServerModelInfo.hasWellFormedCacheFileName(legacy.getMd5())) return null;
        return new PreviewKey(id, "l:" + legacy.getMd5());
    }

    /** PreviewStore.java:318-356 binds the cache entry to the container. Never resolve a supplied model path. */
    String cacheName() {
        byte[] key = Blake3.initHash()
            .update(signature.getBytes(StandardCharsets.UTF_8))
            .doFinalize(32);
        return Md5Utils.toHexString(key) + ".preview";
    }
}
