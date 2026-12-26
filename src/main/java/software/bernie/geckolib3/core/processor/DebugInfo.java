package software.bernie.geckolib3.core.processor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

import com.eliotlash.mclib.math.IValue;

import software.bernie.geckolib3.core.molang.MolangActionPermission;
import software.bernie.geckolib3.core.molang.MolangException;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangStringPool;

/** User-visible watch definitions; compiled leases remain entity-runtime owned. */
public final class DebugInfo {

    private static final int MAX_WATCHES = 64;
    private final LinkedHashMap<String, Entry> items = new LinkedHashMap<>();
    private long revision;

    public synchronized void add(Phase phase, String name, String source) {
        Objects.requireNonNull(phase, "phase");
        if (Objects.requireNonNull(name, "name")
            .isBlank()) {
            throw new IllegalArgumentException("watch name must not be blank");
        }
        if (!items.containsKey(name) && items.size() == MAX_WATCHES) {
            throw new IllegalStateException("watch count exceeds " + MAX_WATCHES);
        }
        items.put(name, new Entry(name, Objects.requireNonNull(source, "source"), phase, ++revision, "Compiling..."));
    }

    public synchronized void remove(String name) {
        if (items.remove(name) != null) {
            revision++;
        }
    }

    public synchronized void clear() {
        if (!items.isEmpty()) {
            items.clear();
            revision++;
        }
    }

    synchronized List<Entry> entries() {
        return List.copyOf(new ArrayList<>(items.values()));
    }

    synchronized void result(String name, long itemRevision, String result) {
        var current = items.get(name);
        if (current != null && current.revision() == itemRevision) {
            items.put(
                name,
                new Entry(
                    current.name(),
                    current.source(),
                    current.phase(),
                    current.revision(),
                    Objects.requireNonNull(result, "result")));
        }
    }

    public synchronized void enumerate(BiConsumer<String, String> enumerator) {
        items.values()
            .forEach(item -> enumerator.accept(item.name(), item.result()));
    }

    record Entry(String name, String source, Phase phase, long revision, String result) {}

    // AnimationProcessor.java:434-520,730-751. The shared parser binds live variables on the render thread.
    // Own one program for each revision in the selected installation. A failed one stays failed until replaced.
    public static final class Evaluation {

        private final Map<String, Watch> watches = new HashMap<>();
        private long revision = -1;

        private record Watch(long revision, IValue program) {}

        public void process(DebugInfo definitions, MolangParser parser, Phase phase) {
            synchronized (definitions) {
                if (revision != definitions.revision) {
                    watches.keySet()
                        .retainAll(definitions.items.keySet());
                    revision = definitions.revision;
                }
                try (var ignored = MolangActionPermission.push(false)) {
                    for (var entry : definitions.items.values()) {
                        if (entry.phase() != phase) continue;
                        var state = watches.get(entry.name());
                        try {
                            if (state == null || state.revision != entry.revision()) {
                                state = new Watch(entry.revision(), parser.parseExpression(entry.source()));
                                watches.put(entry.name(), state);
                            }
                            if (state.program != null)
                                definitions.result(entry.name(), entry.revision(), display(state.program.get()));
                        } catch (MolangException | RuntimeException failure) {
                            watches.put(entry.name(), new Watch(entry.revision(), null));
                            definitions.result(entry.name(), entry.revision(), error(failure));
                        }
                    }
                }
            }
        }
    }

    public static String display(double value) {
        int id = (int) value;
        String text = value == id && MolangStringPool.isStringId(id) ? MolangStringPool.get(id) : null;
        return text == null ? Float.toString((float) value) : bounded("'" + text + "'");
    }

    public static String error(Throwable failure) {
        String message = failure.getMessage();
        return bounded(
            "Error: " + (message == null ? failure.getClass()
                .getSimpleName() : message));
    }

    private static String bounded(String value) {
        return value.length() > 1024 ? value.substring(0, 1024) : value;
    }

    public enum Phase {
        PRE_ANIMATION,
        POST_ANIMATION
    }
}
