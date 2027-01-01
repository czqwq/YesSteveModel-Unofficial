package com.fox.ysmu.client.animation.molang;

import java.util.Locale;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

/** Controller event identity from YSM 9f11443f expression/inventory/MolangEventCatalog.java:24-26,68-84. */
public final class MolangEventCatalog {

    private MolangEventCatalog() {}

    private static final String CONTROLLER_SEPARATOR = "_ctrl_";
    private static final Pattern CODED_CONTROLLER = Pattern
        .compile("(fp_ctrl_arm|fp\\.arm|[a-z0-9_]+?)" + CONTROLLER_SEPARATOR + "(.+)");

    /** Canonicalize before assigning declaration ordinals so aliases share first-handler selection. */
    public static String normalizeSuffix(String suffix) {
        var normalized = suffix.toLowerCase(Locale.ROOT);
        return normalized.indexOf('.') >= 0 && CODED_CONTROLLER.matcher(normalized)
            .matches() ? controllerEventName(normalized) : normalized;
    }

    /** MolangEventCatalog.java:29-39,84-100. Undeclared event-only functions are not MAIN programs. */
    @Nullable
    public static String declaredSuffix(String suffix) {
        String value = normalizeSuffix(suffix);
        return switch (value) {
            case "player_init", "player_update", "sync" -> value;
            default -> CODED_CONTROLLER.matcher(value)
                .matches() ? value : null;
        };
    }

    public static String controllerEventName(String controller) {
        return controller.toLowerCase(Locale.ROOT)
            .replace(".", CONTROLLER_SEPARATOR);
    }

    public static String controllerName(String event) {
        // The separator can also occur inside an authored name, e.g. parallel_ctrl_fast.
        var matcher = CODED_CONTROLLER.matcher(event);
        return matcher.matches() ? matcher.group(1)
            .replace(CONTROLLER_SEPARATOR, ".") + "."
            + matcher.group(2) : event;
    }

}
