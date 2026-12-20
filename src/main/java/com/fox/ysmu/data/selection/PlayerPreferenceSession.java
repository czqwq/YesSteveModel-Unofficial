package com.fox.ysmu.data.selection;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import com.fox.ysmu.model.storage.PlayerPreferences;
import com.fox.ysmu.ysmu;

/**
 * Upstream model/selection/PlayerPreferenceSession.java:25-92,183-249 (81509d78): an adopted producer
 * owns persistence permission; a completion never resolves whichever player happens to be current later.
 * The port's database owner uses CompletableFuture instead of the upstream storage-query handle.
 */
public final class PlayerPreferenceSession {

    public record Scope(UUID player, Object authority, String identity, long intentId) {}

    private Scope scope;
    private boolean persistable;
    // RoamingAccumulator.java:5-34. Only the producer mutates fields. Published snapshots stay immutable.
    private final Map<String, Double> fields = new LinkedHashMap<>();
    private Map<String, Double> cached = Collections.emptyMap();

    public Scope select(UUID player, Object authority, String identity, long intentId, Map<String, Double> initial,
        boolean persistable) {
        if (intentId <= 0) {
            throw new IllegalArgumentException("Selection intent must be positive");
        }
        scope = new Scope(
            Objects.requireNonNull(player),
            Objects.requireNonNull(authority),
            Objects.requireNonNull(identity),
            intentId);
        cached = Map.copyOf(initial);
        fields.clear();
        fields.putAll(cached);
        this.persistable = persistable;
        return scope;
    }

    public void retire() {
        scope = null;
        fields.clear();
        cached = Collections.emptyMap();
        persistable = false;
    }

    public Scope scope() {
        return scope;
    }

    public boolean persistable(Scope producer) {
        return producer != null && producer == scope && persistable;
    }

    /** PlayerPreferenceSession.java:190-222. Even a temporary scope adopts local edits in memory. */
    public void observed(Scope producer, Map<String, Double> values) {
        if (producer == null || producer != scope) return;
        // The 1.7 sampler supplies a map of observed values instead of an exported delta.
        Map<String, Double> delta = null;
        for (var entry : values.entrySet()) {
            String name = Objects.requireNonNull(entry.getKey());
            Double value = Objects.requireNonNull(entry.getValue());
            if (value.equals(fields.get(name))) continue;
            if (delta == null) delta = new LinkedHashMap<>();
            delta.put(name, value);
        }
        if (delta == null) return;
        fields.putAll(delta);
        cached = null;
        if (persistable) observe(
            PlayerPreferences.get()
                .patchRoaming(producer.player(), producer.identity(), delta));
    }

    public Map<String, Double> snapshot(Scope producer) {
        if (producer == null || producer != scope) return null;
        if (cached == null) cached = Map.copyOf(fields);
        return cached;
    }

    /** An explicit empty write stays in the database FIFO before any later producer writes. */
    public void clear(Scope producer) {
        if (producer == null || producer != scope) {
            return;
        }
        fields.clear();
        cached = Collections.emptyMap();
        persistable = true;
        observe(
            PlayerPreferences.get()
                .writeRoaming(producer.player(), producer.identity(), cached));
    }

    /** PlayerPreferenceSession.java:156-177. A committed selection survives synchronous validation failure. */
    static void observeWrite(Supplier<CompletableFuture<?>> operation) {
        try {
            observe(operation.get());
        } catch (IllegalArgumentException failure) {
            reportFailure(failure);
        }
    }

    public static void observe(CompletableFuture<?> write) {
        write.whenComplete((ignored, failure) -> { if (failure != null) reportFailure(failure); });
    }

    private static void reportFailure(Throwable failure) {
        ysmu.LOG.warn("Failed to save local YSM player preferences", failure);
    }
}
