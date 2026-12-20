package com.fox.ysmu.model.catalog;

/** Public region namespace; access policy is a separate catalog fact. */
public enum CatalogRoot {

    GLOBAL("global:"),
    LOCAL("local:"),
    BUILTIN("builtin:");

    private final String prefix;

    CatalogRoot(String prefix) {
        this.prefix = prefix;
    }

    public String prefix() {
        return prefix;
    }

    public static CatalogRoot local(CatalogRootKind kind) {
        return switch (kind) {
            case BUILTIN -> BUILTIN;
            case GLOBAL -> GLOBAL;
            case CUSTOM, AUTH -> LOCAL;
        };
    }
}
