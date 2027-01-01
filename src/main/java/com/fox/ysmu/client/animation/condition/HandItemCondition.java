package com.fox.ysmu.client.animation.condition;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.regex.Pattern;

import net.minecraft.item.EnumAction;
import net.minecraft.item.ItemStack;
import net.minecraftforge.oredict.OreDictionary;

/**
 * Shared 1.7 adapter for ConditionalHold.java:47-128 and ConditionalUse/ConditionalSwing.java:44-125.
 * Exact ids precede ordered tags, then the model's declared item class, then its use animation.
 */
final class HandItemCondition {

    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");

    private final String idPrefix;
    private final String orePrefix;
    private final String extraPrefix;
    private final String empty;
    // 1.7 registry ids can contain uppercase letters. Keep the actual clip name when comparing canonical keys.
    private final Map<String, String> ids = new HashMap<>();
    private final List<String> oreNames = new ArrayList<>();
    private final Set<EnumAction> actions = EnumSet.noneOf(EnumAction.class);
    private final Set<String> inner = new HashSet<>();

    HandItemCondition(String channel, boolean hold) {
        idPrefix = channel + "$";
        orePrefix = channel + "#";
        extraPrefix = channel + ":";
        empty = hold ? extraPrefix + "empty" : "";
    }

    void addTest(String name) {
        if (name.length() <= idPrefix.length()) return;
        if (name.startsWith(idPrefix)) {
            String id = canonicalId(name.substring(idPrefix.length()));
            if (!id.isEmpty()) ids.putIfAbsent(id, name);
        } else if (name.startsWith(orePrefix)) {
            // 1.7 ore-dictionary keys are case-sensitive and have no namespace requirement.
            oreNames.add(name.substring(orePrefix.length()));
        } else if (name.startsWith(extraPrefix)) {
            var suffix = name.substring(extraPrefix.length());
            if ("none".equals(suffix)) return;
            // EnumUtil.java:18-20 uses a case-insensitive enum lookup. Unknown suffixes are still legal clips.
            for (var action : EnumAction.values()) {
                if (action.name()
                    .equalsIgnoreCase(suffix)) {
                    actions.add(action);
                    break;
                }
            }
            inner.add(name);
        }
    }

    static String canonicalId(String value) {
        // ResourceLocation on 1.20 supplies the minecraft domain. InnerClassify.registryId normalizes
        // the mixed-case item registrations used by 1.7 mods to the same spelling.
        String id = value.toLowerCase(Locale.ROOT);
        if (id.startsWith(":")) id = "minecraft" + id;
        else if (id.indexOf(':') < 0) id = "minecraft:" + id;
        return ID.matcher(id)
            .matches() ? id : "";
    }

    String doTest(ItemStack held) {
        if (held == null || held.getItem() == null || held.stackSize <= 0) return empty;
        if (!ids.isEmpty()) {
            String match = doIdTest(InnerClassify.registryId(held));
            if (!match.isEmpty()) return match;
        }
        if (!oreNames.isEmpty()) {
            String match = doTagTest(OreDictionary.getOreIDs(held), OreDictionary::getOreName);
            if (!match.isEmpty()) return match;
        }
        if (inner.isEmpty() && actions.isEmpty()) return "";
        String match = doClassifyTest(InnerClassify.getItemType(held));
        return match.isEmpty() ? doActionTest(held.getItemUseAction()) : match;
    }

    String doClassifyTest(String kind) {
        if (kind.isEmpty()) return "";
        String candidate = extraPrefix + kind;
        return inner.contains(candidate) ? candidate : "";
    }

    String doIdTest(String registryName) {
        return ids.getOrDefault(registryName, "");
    }

    String doActionTest(EnumAction action) {
        return actions.contains(action) ? extraPrefix + action.name()
            .toLowerCase(Locale.US) : "";
    }

    String doTagTest(int[] ids, IntFunction<String> nameForId) {
        return firstOre(orePrefix, oreNames, ids, nameForId);
    }

    // ConditionalHold.java:102-112 and ConditionArmor.java:98-112 iterate declared tags, not registry ids.
    static String firstOre(String prefix, List<String> declared, int[] ids, IntFunction<String> nameForId) {
        for (String tag : declared) {
            for (int id : ids) if (tag.equals(nameForId.apply(id))) return prefix + tag;
        }
        return "";
    }
}
