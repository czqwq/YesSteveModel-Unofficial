package com.fox.ysmu.client.model;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.annotation.Nullable;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.util.Md5Utils;

/**
 * AnimationInputStore.java:60-115,134-183. This port's unbound JSON input is an ordered map of clip texts.
 * The file key identifies the target and expression set. Binding still belongs to JsonAnimationBinder.
 * Structured files are already split by clip. Never reuse BakedAnimationCache's serialized execution objects.
 */
public final class AnimationInputCache {

    private static final int MAX_CLIPS = 1 << 18;
    private static final int MAX_NAME_BYTES = 1 << 20;
    private final SharedBakeCache entry;

    private AnimationInputCache(SharedBakeCache entry) {
        this.entry = entry;
    }

    @Nullable
    public static AnimationInputCache open(@Nullable String identity, String file, byte[] input) {
        if (!Config.ENABLE_BAKED_ANIMATION_CACHE || identity == null || identity.isEmpty() || !GlobalCache.enabled())
            return null;
        String digest = Md5Utils.toHexString(
            SharedBakeCache.sha256()
                .digest(input));
        return new AnimationInputCache(
            SharedBakeCache.of(GlobalCache.ANIMATION, GlobalCache.ANIMATION_VERSION, identity, file, digest));
    }

    @Nullable
    public Map<String, String> load() {
        return entry.load(AnimationInputCache::read);
    }

    public void store(Map<String, String> clips) {
        entry.store(out -> write(out, clips));
    }

    static Map<String, String> read(DataInputStream in) throws IOException {
        int size = SharedBakeCache.count(in, MAX_CLIPS, 10);
        Map<String, String> clips = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            String name = SharedBakeCache.readText(in, MAX_NAME_BYTES);
            String text = SharedBakeCache.readText(in, SharedBakeCache.LIMIT);
            if (!text.startsWith("{") || !text.endsWith("}") || clips.put(name, text) != null)
                throw new IOException("Malformed animation input");
        }
        return clips;
    }

    static void write(DataOutputStream out, Map<String, String> clips) throws IOException {
        if (clips.size() > MAX_CLIPS) throw new IOException("Oversize animation input");
        out.writeInt(clips.size());
        for (var clip : clips.entrySet()) {
            SharedBakeCache.writeText(out, clip.getKey(), MAX_NAME_BYTES);
            SharedBakeCache.writeText(out, clip.getValue(), SharedBakeCache.LIMIT);
        }
    }
}
