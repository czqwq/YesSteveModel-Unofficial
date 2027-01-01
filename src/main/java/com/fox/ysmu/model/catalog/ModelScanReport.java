package com.fox.ysmu.model.catalog;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Upstream ModelScanReport.java:6-40, ModelScanError.java:28-74, ModelScanWarning.java:8-32.
 * The port has three physical roots. Only their public namespaces and relative entries may reach chat.
 */
public record ModelScanReport(Instant startedAt, Instant completedAt, List<Issue> errors, List<Issue> warnings) {

    public ModelScanReport {
        errors = List.copyOf(errors);
        warnings = List.copyOf(warnings);
    }

    public static ModelScanReport empty() {
        var now = Instant.now();
        return new ModelScanReport(now, now, List.of(), List.of());
    }

    public enum Kind {
        INVALID,
        ACCESS,
        DUPLICATE,
        UNKNOWN_AUDIO,
        INVALID_AUDIO,
        IMAGE,
        MODE2,
        MOLANG_SYNTAX_DEGRADED
    }

    /** One occurrence. The reason is for the local log only. */
    public record Diagnostic(Kind kind, String field, String reason, int segmentIndex, int sourceOffset) {

        public Diagnostic(Kind kind, String field, String reason) {
            this(kind, field, reason, -1, -1);
        }

        public Diagnostic {
            Objects.requireNonNull(kind);
            field = Objects.requireNonNullElse(field, "");
            reason = Objects.requireNonNullElse(reason, "");
        }
    }

    public record Issue(CatalogRootKind root, String entry, Diagnostic diagnostic) {

        public Issue {
            Objects.requireNonNull(root);
            entry = publicMember(entry);
            Objects.requireNonNull(diagnostic);
        }

        public String source() {
            return root.namespace() + ":" + entry;
        }
    }

    /** RawSourceFailure carries the actual member through nested loaders, separately from exception text. */
    public static final class RawSourceFailure extends IOException {

        private final String member;

        public RawSourceFailure(String member, String reason, Throwable cause) {
            super(reason, cause);
            this.member = member;
        }
    }

    /** ModelPath.java:36-53 rejects empty segments, absolute paths and malformed Unicode. */
    public static String publicMember(String path) {
        if (path == null) return "";
        var normalized = path.replace('\\', '/');
        for (String part : normalized.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return "";
        }
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c == ':' || Character.isISOControl(c)) return "";
            if (Character.isHighSurrogate(c)) {
                if (++i == normalized.length() || !Character.isLowSurrogate(normalized.charAt(i))) return "";
            } else if (Character.isLowSurrogate(c)) return "";
        }
        return normalized;
    }

    public int errorCount() {
        return errors.size();
    }

    public long visibleWarnings() {
        return warnings.stream()
            .filter(
                issue -> issue.diagnostic()
                    .kind() != Kind.MOLANG_SYNTAX_DEGRADED)
            .count();
    }

    /** Only the current candidate owns this collection. Scan workers complete before the publication barrier. */
    public static final class Builder {

        private final Instant startedAt = Instant.now();
        private final List<Issue> errors = new ArrayList<>();
        private final List<Issue> warnings = new ArrayList<>();

        public void failure(CatalogRootKind root, String entry, Throwable error) {
            // PublicFailure.java:10-23. Never use exception text as a command translation argument.
            Kind kind = Kind.INVALID;
            String member = "";
            String detail = "";
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof FileSystemException || cause instanceof SecurityException) kind = Kind.ACCESS;
                if (cause instanceof RawSourceFailure raw) {
                    member = raw.member;
                    detail = raw.getMessage();
                }
                if (cause.getCause() == cause) break;
            }
            addError(new Issue(root, entry, new Diagnostic(kind, member, detail)));
        }

        public void conflict(CatalogRootKind root, String entry) {
            addError(new Issue(root, entry, new Diagnostic(Kind.DUPLICATE, "", "")));
        }

        private synchronized void addError(Issue issue) {
            errors.add(issue);
        }

        public synchronized void warning(CatalogRootKind root, String entry, Diagnostic diagnostic) {
            warnings.add(new Issue(root, entry, diagnostic));
        }

        public synchronized ModelScanReport finish() {
            // Parallel completion order is arbitrary. Keep entries from the same source in their original order.
            errors.sort(Comparator.comparing(Issue::source));
            warnings.sort(Comparator.comparing(Issue::source));
            return new ModelScanReport(startedAt, Instant.now(), errors, warnings);
        }
    }
}
