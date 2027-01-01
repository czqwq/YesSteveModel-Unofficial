package com.fox.ysmu.client.audio;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import com.fox.ysmu.api.client.audio.AudioBackend.CancelReason;
import com.fox.ysmu.expression.host.ModelSoundId;

/** Upstream SoundInstanceManager:47-108: named instances replace only on request; id 0 is anonymous. */
final class SoundInstanceRegistry {

    interface Instance {

        boolean isStopped();

        void stop();

        default void stop(CancelReason reason) {
            stop();
        }
    }

    private final Map<ModelSoundId, Instance> named = new HashMap<>();
    private final ArrayList<Instance> unnamed = new ArrayList<>();

    boolean play(ModelSoundId id, boolean replace, Supplier<Instance> create) {
        if (!id.playable()) return false;
        Instance old = named.get(id);
        // SoundInstanceManager.java:69-91 retires the previous playback before acquiring the new one.
        if (old != null && !old.isStopped()) {
            if (!replace) return false;
            named.remove(id, old);
            old.stop(CancelReason.FORCE_REPLACED);
        }
        Instance next = create.get();
        if (next == null || next.isStopped()) return false;
        if (id instanceof ModelSoundId.Numeric numeric && numeric.value() == 0) unnamed.add(next);
        else named.put(id, next);
        return true;
    }

    boolean stop(ModelSoundId id) {
        if (!id.playable() || id instanceof ModelSoundId.Numeric numeric && numeric.value() == 0) return false;
        Instance instance = named.remove(id);
        if (instance == null) return false;
        instance.stop(CancelReason.AUTHOR_STOP);
        return true;
    }

    void stopAll() {
        var instances = new ArrayList<>(named.values());
        instances.addAll(unnamed);
        named.clear();
        unnamed.clear();
        for (var instance : instances) instance.stop(CancelReason.SCOPE_RETIRED);
    }

    boolean isEmpty() {
        return named.isEmpty() && unnamed.isEmpty();
    }

    void trim() {
        named.values()
            .removeIf(Instance::isStopped);
        unnamed.removeIf(Instance::isStopped);
    }
}
