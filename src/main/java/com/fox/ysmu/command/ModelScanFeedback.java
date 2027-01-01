package com.fox.ysmu.command;

import java.io.IOError;
import java.util.Locale;
import java.util.function.Consumer;

import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.IChatComponent;

import com.fox.ysmu.diagnostics.TraceText;
import com.fox.ysmu.model.catalog.ModelScanReport;
import com.fox.ysmu.model.catalog.ModelScanReport.Issue;
import com.fox.ysmu.model.catalog.ModelScanReport.Kind;
import com.fox.ysmu.ysmu;

/** Shared by the server and client. Upstream command/sub/ModelCommand.java:120-188. */
public final class ModelScanFeedback {

    private static final String PREFIX = "commands.yes_steve_model.model.scan.";

    private ModelScanFeedback() {}

    public static void reload(boolean local, int models, ModelScanReport report, Consumer<IChatComponent> feedback) {
        long warnings = report.visibleWarnings();
        var summary = new ChatComponentTranslation(
            PREFIX + "reloaded",
            Integer.toString(models),
            Integer.toString(report.errorCount()),
            Long.toString(warnings));
        if (report.errorCount() > 0 || warnings > 0) {
            summary.appendText(local ? " /ysmclient model errors" : " /ysm model errors");
        }
        feedback.accept(summary);
    }

    public static void errors(boolean local, ModelScanReport report, Consumer<IChatComponent> feedback) {
        feedback.accept(
            new ChatComponentTranslation(
                PREFIX + (local ? "local" : "server"),
                Integer.toString(report.errorCount()),
                Long.toString(report.visibleWarnings())));
        for (var error : report.errors()) line(error, true, feedback);
        for (var warning : report.warnings()) line(warning, false, feedback);
    }

    private static void line(Issue issue, boolean error, Consumer<IChatComponent> feedback) {
        var diagnostic = issue.diagnostic();
        if (diagnostic.kind() == Kind.MOLANG_SYNTAX_DEGRADED) return;
        String source = TraceText.field(issue.source(), 2048);
        String member = ModelScanReport.publicMember(diagnostic.field());
        String path = member.isEmpty() ? source : source + " / " + TraceText.field(member, 3072);
        feedback.accept(
            new ChatComponentTranslation(
                PREFIX + diagnostic.kind()
                    .name()
                    .toLowerCase(Locale.ROOT),
                path));
        if (diagnostic.reason()
            .isEmpty()) return;
        try {
            String detail = TraceText.field(diagnostic.reason(), 2048);
            if (error) ysmu.LOG.error("Model {}: {}", path, detail);
            else ysmu.LOG.warn("Model {} / {}: {}", source, TraceText.field(diagnostic.field(), 3072), detail);
        } catch (RuntimeException | IOError | LinkageError | AssertionError ignored) {
            // Host logging is independent of command delivery.
        }
    }
}
