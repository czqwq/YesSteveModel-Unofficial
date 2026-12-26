package com.fox.ysmu.network;

import javax.annotation.Nullable;

import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.diagnostics.TraceCounter;
import com.fox.ysmu.diagnostics.TraceText;

/** PlayerStateHandler.java:111-116, SessionProtocolHandler.java:405-408 and ClientPlayerStateOwner.java:143-158. */
public final class PlayerStateTrace {

    private static final TraceCounter TEXTURE = TraceCounter.info(TraceCategory.ANIMATION, 32, "remote-texture");

    private PlayerStateTrace() {}

    public static void selection(int subject, Object model, long intent, boolean accepted, String reason) {
        var server = RuntimeTrace.server();
        if (server != null && server.context()
            .enabled(TraceCategory.ENTITY))
            server.context()
                .info(
                    TraceCategory.ENTITY,
                    "server-selection subject=" + subject
                        + " model="
                        + model
                        + " intent="
                        + intent
                        + " result="
                        + (accepted ? "committed" : "default")
                        + " reason="
                        + reason);
    }

    public static void assignment(int subject, Object model) {
        var server = RuntimeTrace.server();
        if (server != null && server.context()
            .enabled(TraceCategory.ENTITY))
            server.context()
                .info(
                    TraceCategory.ENTITY,
                    "server-assignment subject=" + subject + " model=" + model + " result=committed");
    }

    // PlayerStateTrace.java:13-15,35-39. Texture-only updates keep the remote selection and intent.
    public static void remote(@Nullable TraceContext trace, int subject, Object model, long intent, Object texture,
        boolean changed, boolean forcedDefault) {
        if (trace == null) return;
        if (changed && trace.enabled(TraceCategory.ENTITY)) trace.info(
            TraceCategory.ENTITY,
            "remote-selection subject=" + subject
                + " model="
                + model
                + " intent="
                + intent
                + " result=accepted"
                + (forcedDefault ? " reason=server-default" : ""));
        if (trace.enabled(TraceCategory.ANIMATION)) trace.count(
            TEXTURE,
            1,
            () -> "subject=" + subject
                + " intent="
                + intent
                + " texture="
                + TraceText.field(String.valueOf(texture), 60));
    }
}
