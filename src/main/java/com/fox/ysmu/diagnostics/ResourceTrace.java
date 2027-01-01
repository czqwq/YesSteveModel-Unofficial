package com.fox.ysmu.diagnostics;

import java.io.IOException;
import java.util.concurrent.CancellationException;

import com.fox.ysmu.model.storage.CacheReadFailure;

/** Resource operations borrow the same synchronous request as the storage calls they make. */
public final class ResourceTrace {

    private ResourceTrace() {}

    public static TraceContext current() {
        var trace = StorageTrace.current();
        return trace == null ? RuntimeTrace.startup()
            .context() : trace;
    }

    /** Client-only 1.7 operations without a surrounding storage request run on the client owner. */
    public static TraceContext client() {
        var trace = StorageTrace.current();
        return trace == null ? RuntimeTrace.client()
            .context() : trace;
    }

    /** Preview storage is shared by the client and the integrated or dedicated server. */
    public static TraceContext server() {
        var trace = StorageTrace.current();
        if (trace != null) return trace;
        var scope = RuntimeTrace.server();
        return (scope == null ? RuntimeTrace.startup() : scope).context();
    }

    public static void info(TraceContext trace, String action, Object identity, String result) {
        if (trace.enabled(TraceCategory.RESOURCE))
            trace.info(TraceCategory.RESOURCE, action + " resource=" + identity + " result=" + result);
    }

    public static void error(TraceContext trace, String action, Object identity, Throwable failure) {
        if (trace.enabled(TraceCategory.RESOURCE))
            trace.error(TraceCategory.RESOURCE, action + " resource=" + identity + " result=failed", failure);
    }

    public static void cacheReadFailure(TraceContext trace, String action, Object identity, IOException failure)
        throws IOException {
        boolean cancelled = false;
        try {
            if (!CacheReadFailure.recoverable(failure)) throw failure;
        } catch (CancellationException cancellation) {
            cancelled = true;
            info(trace, action, identity, "cancelled");
            throw cancellation;
        } finally {
            if (!cancelled) {
                info(trace, action, identity, "failed");
                error(trace, action, identity, failure);
            }
        }
    }
}
