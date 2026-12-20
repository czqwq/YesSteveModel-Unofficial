package com.fox.ysmu.model.catalog;

/**
 * Scan origin. Upstream 9f11443 model/domain/CatalogRoot.java:3-25 distinguishes global, local and
 * builtin. The old auth folder remains a separately restricted local source on 1.7.
 */
public enum CatalogRootKind {

    BUILTIN("builtin", AccessPolicy.PUBLIC),
    GLOBAL("global", AccessPolicy.PUBLIC),
    CUSTOM("custom", AccessPolicy.PUBLIC),
    AUTH("auth", AccessPolicy.SESSION_AUTHORIZED);

    private final String namespace;
    private final AccessPolicy accessPolicy;

    CatalogRootKind(String namespace, AccessPolicy accessPolicy) {
        this.namespace = namespace;
        this.accessPolicy = accessPolicy;
    }

    /** Namespace for scan diagnostics. */
    public String namespace() {
        return namespace;
    }

    /** Whether a model from this root is public or needs a per-player grant; upstream's field of the same name. */
    public AccessPolicy accessPolicy() {
        return accessPolicy;
    }
}
