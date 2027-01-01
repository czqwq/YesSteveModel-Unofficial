package com.fox.ysmu.client.roaming;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import javax.annotation.Nullable;

import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.model.roaming.ModelRoamingLimits;

/**
 * Selection snapshots retained for loading models, previews and owner-driven replacements.
 * A local installation keeps all fields. Remote projections are limited by the wire dictionary
 * (RoamingDictionary.java:34-37 and ClientRoamingSession.java:336-345).
 * The 1.7 channel separates selection from its initial snapshot, so an empty snapshot is itself a baseline.
 */
public final class ClientRoamingStore {

    public static final int MAX_VARIABLES_PER_MODEL = ModelRoamingLimits.MAX_VARIABLES_PER_MODEL;
    public static final int MAX_MODELS_PER_PLAYER = ModelRoamingLimits.MAX_MODELS_PER_PLAYER;
    public static final int MAX_VARIABLE_NAME_LENGTH = ModelRoamingLimits.MAX_NAME_LENGTH;

    private record Snapshot(long intent, Map<String, Double> values) {}

    private static final Map<UUID, Map<Integer, Snapshot>> BY_PLAYER = new HashMap<>();

    private ClientRoamingStore() {}

    private static Map<Integer, Snapshot> player(UUID id) {
        return BY_PLAYER.computeIfAbsent(id, ignored -> new LinkedHashMap<>(16, 0.75f, true) {

            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, Snapshot> eldest) {
                return size() > MAX_MODELS_PER_PLAYER;
            }
        });
    }

    /** Source names are the successfully restored or sampled MAIN suffixes of this local installation. */
    public static synchronized Map<String, Double> installLocal(UUID id, int key, Map<String, Double> suffixes) {
        Map<String, Double> values = new LinkedHashMap<>();
        suffixes.forEach((name, value) -> values.put(ModelRoamingLimits.fullName(name), value));
        Map<String, Double> published = Collections.unmodifiableMap(values);
        player(id).put(key, new Snapshot(0L, published));
        return published;
    }

    public static void acceptState(UUID id, int key, @Nullable Map<String, Double> values, boolean full) {
        acceptState(id, key, 0L, values, full);
    }

    public static synchronized boolean acceptState(UUID id, int key, long intent, @Nullable Map<String, Double> values,
        boolean full) {
        if (id == null || intent < 0L) return false;
        Snapshot previous = full ? null : snapshot(id, key);
        if (!full && (previous == null || previous.intent != intent)) return false;
        Map<String, Double> current = previous == null ? null : previous.values;
        var merged = current == null ? new LinkedHashMap<String, Double>() : new LinkedHashMap<>(current);
        if (values != null) {
            for (var entry : values.entrySet()) {
                String name = entry.getKey();
                Double value = entry.getValue();
                if (isAcceptableName(name) && value != null
                    && isAcceptableValue(value)
                    && (merged.size() < MAX_VARIABLES_PER_MODEL || merged.containsKey(name))) {
                    merged.put(name, value);
                }
            }
        }
        player(id).put(key, new Snapshot(intent, Collections.unmodifiableMap(merged)));
        return true;
    }

    @Nullable
    private static Snapshot snapshot(@Nullable UUID id, int key) {
        var models = BY_PLAYER.get(id);
        return models == null ? null : models.get(key);
    }

    public static synchronized Map<String, Double> valuesFor(@Nullable UUID id, int key) {
        var state = snapshot(id, key);
        return state == null ? Collections.emptyMap() : state.values;
    }

    public static Map<String, Double> localValuesFor(@Nullable UUID id, int key) {
        return valuesFor(id, key);
    }

    public static synchronized boolean isAuthoritative(@Nullable UUID id, int key) {
        return snapshot(id, key) != null;
    }

    public static synchronized boolean matches(@Nullable UUID id, int key, long intent) {
        var state = snapshot(id, key);
        return state != null && state.intent == intent;
    }

    static synchronized boolean containsModel(int key) {
        for (var models : BY_PLAYER.values()) if (models.containsKey(key)) return true;
        return false;
    }

    public static synchronized void clear() {
        BY_PLAYER.clear();
    }

    public static synchronized void clear(UUID id) {
        BY_PLAYER.remove(id);
    }

    /** A local clear is an explicit empty baseline. It must survive until the next report. */
    public static void forget(UUID id, int key) {
        if (id == null) return;
        ClientSelectionOwner.get()
            .clearRoaming(id, key);
        installLocal(id, key, Collections.emptyMap());
    }

    public static boolean isAcceptableName(@Nullable String name) {
        return ModelRoamingLimits.isAcceptableName(name);
    }

    public static boolean isAcceptableValue(double value) {
        return ModelRoamingLimits.isAcceptableValue(value);
    }
}
