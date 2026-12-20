package com.fox.ysmu.model.catalog;

import java.util.ArrayList;
import java.util.List;

import javax.annotation.Nullable;

/**
 * One immutable, fully validated candidate. Upstream model/session/server/RestrictedModelPolicy.java:14-79.
 * Paths and identities are matched verbatim, including case, extensions, version and build metadata.
 */
public final class RestrictedModelPolicy {

    private record Rule(boolean path, String pattern) {}

    private final List<Rule> rules;

    private RestrictedModelPolicy(List<Rule> rules) {
        this.rules = List.copyOf(rules);
    }

    public static RestrictedModelPolicy parse(Object candidate) {
        if (!(candidate instanceof List<?>list))
            throw new IllegalArgumentException("RestrictedModelList must be a string list");
        List<Rule> rules = new ArrayList<>();
        for (Object value : list) {
            if (!(value instanceof String text))
                throw new IllegalArgumentException("RestrictedModelList contains a non-string value");
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (Character.isHighSurrogate(ch)) {
                    if (++i == text.length() || !Character.isLowSurrogate(text.charAt(i)))
                        throw new IllegalArgumentException("RestrictedModelList contains invalid Unicode");
                } else if (Character.isLowSurrogate(ch)) {
                    throw new IllegalArgumentException("RestrictedModelList contains invalid Unicode");
                }
            }
            boolean path = text.startsWith("path:");
            int prefix = path ? 5 : text.startsWith("id:") ? 3 : -1;
            if (prefix < 0 || text.length() == prefix)
                throw new IllegalArgumentException("RestrictedModelList requires path:<glob> or id:<glob>");
            rules.add(new Rule(path, text.substring(prefix)));
        }
        return new RestrictedModelPolicy(rules);
    }

    /** Legacy registrations without a stable identity can still match their actual published position. */
    public boolean restricted(@Nullable String address, @Nullable ModelId id) {
        for (Rule rule : rules) {
            if (rule.path ? address != null && CatalogGlob.matches(rule.pattern, address)
                : id != null && CatalogGlob.matches(rule.pattern, id.toString())) return true;
        }
        return false;
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }
}
