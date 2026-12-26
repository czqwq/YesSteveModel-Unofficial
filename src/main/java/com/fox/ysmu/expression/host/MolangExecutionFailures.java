package com.fox.ysmu.expression.host;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Lets Molang helpers preserve terminal failures while handling ordinary query errors locally. */
public final class MolangExecutionFailures {

    private MolangExecutionFailures() {}

    /** Rethrows an extension failure even when an intermediate adapter wrapped it. */
    public static void rethrowIfExtensionFailure(Throwable failure) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = failure; current != null && visited.add(current); current = current.getCause()) {
            if (current instanceof MolangExtensionExecutionFailure extensionFailure) throw extensionFailure;
        }
    }
}
