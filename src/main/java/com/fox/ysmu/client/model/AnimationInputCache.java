package com.fox.ysmu.client.model;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.annotation.Nullable;

import com.fox.ysmu.Config;
import com.fox.ysmu.diagnostics.ResourceTrace;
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
    // RegionalBakeStores.java:22-34 and AnimationInputStore.java:28-51,189-210. This port has one
    // process-wide shared region. Local and built-in models never enter it. Only disk I/O is opt-in.
    private static final int MAX_RESIDENT = 16;
    private static volatile Map<String, Map<String, String>> region = new LinkedHashMap<>(MAX_RESIDENT, 0.75f, true);
    private final Map<String, Map<String, String>> memory;
    private final SharedBakeCache entry;

    private AnimationInputCache(Map<String, Map<String, String>> memory, SharedBakeCache entry) {
        this.memory = memory;
        this.entry = entry;
    }

    // RegionalBakeStores.java:45-50. Detach the entire region. In-flight loaders may finish with their
    // own references, but cannot repopulate the client after shutdown.
    public static void shutdown() {
        region = null;
    }

    @Nullable
    public static AnimationInputCache open(@Nullable String identity, String file, byte[] input) {
        var memory = region;
        if (memory == null || identity == null
            || identity.isEmpty()
            || !GlobalCache.enabled()
            || input.length > SharedBakeCache.LIMIT) return null;
        String digest = Md5Utils.toHexString(
            SharedBakeCache.sha256()
                .digest(input));
        return new AnimationInputCache(
            memory,
            SharedBakeCache.of(GlobalCache.ANIMATION, GlobalCache.ANIMATION_VERSION, identity, file, digest));
    }

    @Nullable
    public Map<String, String> load() {
        if (memory != region || !GlobalCache.enabled()) return null;
        Map<String, String> resident;
        synchronized (memory) {
            resident = memory.get(entry.key());
        }
        if (resident != null) {
            ResourceTrace.info(ResourceTrace.client(), "animation_set_reuse", entry.key(), "resident");
            return resident;
        }
        if (!Config.ENABLE_BAKED_ANIMATION_CACHE) return null;
        var disk = entry.load(AnimationInputCache::read);
        return disk == null ? null : remember(Collections.unmodifiableMap(disk));
    }

    // AnimationInputStore.java:65-122. Racing loaders share the first complete result. Only its producer
    // offers persistence. A binder owns its mutable copy and can discard individual texts after binding.
    public Map<String, String> store(Map<String, String> clips) {
        if (memory != region || !GlobalCache.enabled() || clips.size() > MAX_CLIPS) return clips;
        var snapshot = Collections.unmodifiableMap(new LinkedHashMap<>(clips));
        var winner = remember(snapshot);
        if (winner == snapshot) {
            ResourceTrace.info(ResourceTrace.client(), "animation_set_prepare", entry.key(), "success");
            if (Config.ENABLE_BAKED_ANIMATION_CACHE) entry.storeImmutable(out -> write(out, snapshot));
        }
        return winner;
    }

    private Map<String, String> remember(Map<String, String> clips) {
        String retired;
        synchronized (memory) {
            var winner = memory.putIfAbsent(entry.key(), clips);
            if (winner != null) return winner;
            if (memory.size() <= MAX_RESIDENT) return clips;
            retired = memory.keySet()
                .iterator()
                .next();
            memory.remove(retired);
        }
        ResourceTrace.info(ResourceTrace.client(), "anim-input-evict", retired, "retired");
        return clips;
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
