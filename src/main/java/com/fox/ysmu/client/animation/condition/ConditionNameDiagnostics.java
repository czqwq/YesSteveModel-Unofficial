package com.fox.ysmu.client.animation.condition;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.item.EnumAction;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.ysmu;

/**
 * ConditionManager.java:17-27 tests all clip names. ConditionalHold.java:63-69 and
 * ConditionalUse/ConditionalSwing.java:60-66 keep arbitrary colon names even when no UseAnim matches.
 * They are valid controller references. Only report an actual platform limitation as a warning.
 */
final class ConditionNameDiagnostics {

    private static final String[] HAND_PREFIXES = { "hold_mainhand:", "hold_offhand:", "use_mainhand:", "use_offhand:",
        "swing:", "swing_offhand:" };
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    private ConditionNameDiagnostics() {}

    static void warnIfUnclassifiable(ResourceLocation id, String name, boolean declaredByModel) {
        if (!declaredByModel || name == null || name.isEmpty()) return;
        if (needsWarning(name, declaredByModel)) {
            String reason = limitation(name);
            if (WARNED.add(id + "|" + name)) ysmu.LOG.warn(
                "Model {} clip '{}' has no 1.7.10 condition matcher for {}. "
                    + "Its animation controllers can still request the clip by name.",
                id,
                name,
                reason);
            return;
        }
        // Keep the port's classifier diagnostics available during explicit parser inspection.
        // A missing classification alone says nothing about whether an authored animation can play.
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_PARSE) {
            String suffix = handSuffix(name);
            if (!suffix.isEmpty() && !isHandSelector(suffix) && WARNED.add(id + "|" + name))
                ysmu.LOG.info("[YSMU-MODEL] Model {} declares clip '{}' outside the standard hand selectors", id, name);
        }
    }

    static boolean needsWarning(String name, boolean declaredByModel) {
        return declaredByModel && name != null && !limitation(name).isEmpty();
    }

    private static String limitation(String name) {
        // ConditionalVehicle.java and ConditionalPassenger.java:34-40,71-80 use Forge entity type tags.
        if (name.startsWith("vehicle#") || name.startsWith("passenger#")) return "entity type tags";
        // Item tags have the port's ore-dictionary adapter. These two UseAnim values have no 1.7 equivalent.
        return switch (handSuffix(name)) {
            case "toot_horn" -> "the goat horn use animation";
            case "brush" -> "the brush use animation";
            default -> "";
        };
    }

    private static String handSuffix(String name) {
        for (String prefix : HAND_PREFIXES) {
            if (name.startsWith(prefix)) return name.substring(prefix.length());
        }
        return "";
    }

    private static boolean isHandSelector(String suffix) {
        if (InnerClassify.isKnownTypeKeyword(suffix) || "empty".equals(suffix)
            || "fishing".equals(suffix)
            || "charged_crossbow".equals(suffix)) return true;
        for (var action : EnumAction.values()) if (action != EnumAction.none && action.name()
            .equalsIgnoreCase(suffix)) return true;
        return false;
    }

    static void clear() {
        WARNED.clear();
    }
}
