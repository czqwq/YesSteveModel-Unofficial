package com.fox.ysmu.client.animation.condition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import net.minecraft.item.EnumAction;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.controller.OpenYsmAnimationControllerRegistry;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public final class ConditionPortCheck {
    private static final ResourceLocation BODY = new ResourceLocation("ysmu", "conditions/main");
    private static final ResourceLocation ARM = new ResourceLocation("ysmu", "conditions/arm");
    private static int passed;

    public static void main(String[] args) throws IOException {
        try {
            checkSelectors();
            checkReplacement();
            checkDiagnostics();
            checkControllerClips("misc/4_default_controllers", Set.of("swing:fishing_rod2", "hold_offhand:sword_idle",
                "hold_offhand:sword_not_idle", "hold_mainhand:bow_shoot", "hold_offhand:bow_shoot",
                "hold_mainhand:spear_idle", "hold_mainhand:spear_not_idle", "hold_offhand:spear_idle",
                "hold_offhand:spear_not_idle", "hold_mainhand:crossbow_shoot", "hold_offhand:crossbow_shoot"));
            checkControllerClips("wine_fox/14_momo", Set.of("use_mainhand:pre_eat", "use_mainhand:pre_eat2",
                "use_offhand:pre_eat", "use_offhand:pre_eat2"));
            System.out.println("CONDITION_PORT_RESULT pass=" + passed + " fail=0");
        } finally {
            ConditionManager.clear();
            OpenYsmAnimationControllerRegistry.clear();
        }
    }

    private static void checkSelectors() {
        var channels = List.of("hold_mainhand", "hold_offhand", "use_mainhand", "use_offhand", "swing", "swing_offhand");
        for (String channel : channels) {
            for (String suffix : List.of("$example:Tool", "$stick", "#oreModelFirst", "#oreRegistryFirst",
                ":sword", ":sword_idle", ":none", ":EAT")) ConditionManager.addTest(BODY, channel + suffix, true);
        }
        var selectors = List.of(ConditionManager.getHoldMainhand(BODY).conditions,
            ConditionManager.getHoldOffhand(BODY).conditions, ConditionManager.getUseMainhand(BODY).conditions,
            ConditionManager.getUseOffhand(BODY).conditions, ConditionManager.getSwing(BODY).conditions,
            ConditionManager.getSwingOffhand(BODY).conditions);
        for (int i = 0; i < channels.size(); i++) {
            var channel = channels.get(i);
            var selector = selectors.get(i);
            check(selector.doTest(null).equals(channel.startsWith("hold_") ? channel + ":empty" : ""),
                "empty hand " + channel);
            check(selector.doIdTest("example:tool").equals(channel + "$example:Tool"), "mixed-case 1.7 id");
            check(selector.doIdTest("minecraft:stick").equals(channel + "$stick"), "default namespace");
            check(selector.doTagTest(new int[] { 0, 1 }, id -> id == 0 ? "oreRegistryFirst" : "oreModelFirst")
                .equals(channel + "#oreModelFirst"), "model order over registry order " + channel);
            check(selector.doTagTest(new int[] { 0 }, id -> "oremodelfirst").isEmpty(), "ore case preserved");
            check(selector.doClassifyTest("sword").equals(channel + ":sword"), "inner kind " + channel);
            check(selector.doActionTest(EnumAction.eat).equals(channel + ":eat"), "enum lookup " + channel);
            check(selector.doActionTest(EnumAction.none).isEmpty(), "none excluded");
        }
        check(HandItemCondition.canonicalId("m:sub/tool").equals("m:sub/tool"), "single letter namespace");
        check(HandItemCondition.canonicalId("m:missing path").isEmpty(), "invalid item id");
        check(HandItemCondition.firstOre("head#", List.of("oreB", "oreA"), new int[] { 0, 1 },
            id -> id == 0 ? "oreA" : "oreB").equals("head#oreB"), "armor tag order");
    }

    private static void checkReplacement() {
        try (var defaults = AnimationStore.lazy(List.of("swing:sword", "head#oreArmor"), null, null);
            var body = AnimationStore.lazy(List.of("hold_mainhand:sword", "chest$mod:vest"), null, defaults);
            var other = AnimationStore.lazy(List.of("hold_mainhand:bow"), null, null);
            var arm = AnimationStore.lazy(List.of("feet#boots"), null, null)) {
            ConditionManager.install(BODY, body);
            ConditionManager.install(ARM, arm);
            check(ConditionManager.getSwing(BODY).conditions.doClassifyTest("sword").equals("swing:sword"),
                "built-in fallback registered");
            check(ConditionManager.armorFor(BODY).hasTest(4) && ConditionManager.armorFor(BODY).hasTest(3)
                && !ConditionManager.armorFor(BODY).hasTest(1), "body armor domain");
            check(ConditionManager.armorFor(ARM).hasTest(1) && !ConditionManager.armorFor(ARM).hasTest(4),
                "first person armor domain");
            var previous = ConditionManager.getHoldMainhand(BODY);
            ConditionManager.install(BODY, other);
            check(ConditionManager.getHoldMainhand(BODY) != previous, "new table on replacement");
            check(ConditionManager.getHoldMainhand(BODY).conditions.doClassifyTest("sword").isEmpty()
                && ConditionManager.getHoldMainhand(BODY).conditions.doClassifyTest("bow").equals("hold_mainhand:bow"),
                "removed conditions cannot survive a same-id replacement");
            check(!ConditionManager.armorFor(BODY).hasTest(4) && ConditionManager.armorFor(ARM).hasTest(1),
                "arm survives body replacement");
            ConditionManager.release(BODY);
            check(ConditionManager.getSwing(BODY) == null && ConditionManager.getVehicle(BODY) == null
                && ConditionManager.tacFor(BODY) == null && ConditionManager.armorFor(ARM) != null,
                "retired exact body domain");
            ConditionManager.release(ARM);
            check(ConditionManager.armorFor(ARM) == null, "retired arm domain");
        }
    }

    private static void checkDiagnostics() {
        for (String name : List.of("hold_mainhand:lance", "swing:lance", "use_mainhand:lance", "hold_offhand:lance",
            "use_offhand:lance", "swing:sword2", "hold_mainhand:bow2", "hold_offhand:shield_end",
            "hold_mainhand:sword_idle", "use_offhand:pre_eat", "swing:fishing_rod2")) {
            check(!ConditionNameDiagnostics.needsWarning(name, true), "named clip accepted " + name);
        }
        for (String name : List.of("vehicle#example:horse", "passenger#example:player", "use_mainhand:toot_horn",
            "use_offhand:brush")) {
            check(ConditionNameDiagnostics.needsWarning(name, true), "real platform limitation " + name);
            check(!ConditionNameDiagnostics.needsWarning(name, false), "inherited name is not diagnosed again");
        }
    }

    private static void checkControllerClips(String model, Set<String> expected) throws IOException {
        var player = json(file(model, "ysm.json")).getAsJsonObject("files").getAsJsonObject("player");
        var clips = json(file(model, player.getAsJsonObject("animation").get("arm").getAsString()))
            .getAsJsonObject("animations");
        var definitions = new ArrayList<byte[]>();
        for (var entry : player.getAsJsonArray("animation_controllers")) definitions.add(file(model, entry.getAsString()));
        var found = new LinkedHashSet<String>();
        OpenYsmAnimationControllerRegistry.register(BODY, definitions);
        for (var bytes : definitions) {
            for (var controller : json(bytes).getAsJsonObject("animation_controllers").entrySet()) {
                if (!OpenYsmAnimationControllerRegistry.hasController(BODY, controller.getKey())) continue;
                var states = controller.getValue().getAsJsonObject().getAsJsonObject("states");
                // Empty parallel slot declarations contribute no clips.
                if (states == null) continue;
                for (var state : states.entrySet()) {
                    var animations = state.getValue().getAsJsonObject().getAsJsonArray("animations");
                    if (animations == null) continue;
                    for (var animation : animations) {
                        if (animation.isJsonPrimitive()) found.add(animation.getAsString());
                        else for (var pair : animation.getAsJsonObject().entrySet()) found.add(pair.getKey());
                    }
                }
            }
        }
        for (String name : expected) {
            check(clips.has(name) && found.contains(name), model + " declared and controller-referenced " + name);
            check(!ConditionNameDiagnostics.needsWarning(name, true), "custom controller selection " + name);
        }
    }

    private static JsonObject json(byte[] bytes) {
        return new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static byte[] file(String model, String name) throws IOException {
        String path = "/assets/ysmu/builtin/" + model + "/" + name;
        try (var stream = ConditionPortCheck.class.getResourceAsStream(path)) {
            if (stream == null) throw new IOException("missing model resource " + path);
            return stream.readAllBytes();
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++;
    }
}
