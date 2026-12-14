package com.fox.ysmu.data.selection;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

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
    private Map<String, Double> previous = Collections.emptyMap();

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
        previous = Map.copyOf(initial);
        this.persistable = persistable;
        return scope;
    }

    public void retire() {
        scope = null;
        previous = Collections.emptyMap();
        persistable = false;
    }

    public Scope scope() {
        return scope;
    }

    public void observed(Scope producer, Map<String, Double> values) {
        if (producer == null || producer != scope || !persistable || previous.equals(values)) {
            return;
        }
        previous = Map.copyOf(values);
        observe(
            PlayerPreferences.get()
                .writeRoaming(producer.player(), producer.identity(), previous));
    }

    /** An explicit empty write stays in the database FIFO before any later producer writes. */
    public void clear(Scope producer) {
        if (producer == null || producer != scope) {
            return;
        }
        previous = Collections.emptyMap();
        persistable = true;
        observe(
            PlayerPreferences.get()
                .writeRoaming(producer.player(), producer.identity(), previous));
    }

    public static void observe(CompletableFuture<?> write) {
        write.whenComplete((ignored, failure) -> {
            if (failure != null) {
                ysmu.LOG.warn("Failed to save local YSM player preferences", failure);
            }
        });
    }
}
