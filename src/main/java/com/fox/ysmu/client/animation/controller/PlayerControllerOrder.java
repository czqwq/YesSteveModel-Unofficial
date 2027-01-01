package com.fox.ysmu.client.animation.controller;

import static com.fox.ysmu.util.ControllerUtils.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.animation.condition.ConditionArmor;
import com.fox.ysmu.client.animation.controller.OpenYsmAnimationControllerRegistry.SlotExtra;
import com.fox.ysmu.client.entity.CustomPlayerEntity;

import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.core.manager.AnimationData;

/**
 * PlayerControllerCollection.java:33-77 and FPArmControllerCollection.java:28-34.
 * The 1.7.10 animation factory retains controllers across model switches. Move their existing instances
 * into discovery order without discarding in-progress players or re-registering listeners.
 */
final class PlayerControllerOrder {

    private final List<String> body;
    private final List<String> arm;
    private final Pool preParallel;
    private final Pool mainParallel;
    private final Pool armParallel;
    private final Pool suffixes;

    // ParallelControllerDiscovery.java:37-79 and MultiControllerDiscovery.java:29-51 have no
    // declaration limit. Keep the port's configured reserve and release overflow on model changes.
    // These sizes and names belong to the immutable model inventory, never to a particular player.
    private record Pool(String prefix, int count, boolean additive, String last, String next) {

        Pool(String prefix, int reserve, int declared, boolean additive) {
            this(prefix, reserve == 0 ? 0 : Math.max(reserve, declared), additive);
        }

        private Pool(String prefix, int count, boolean additive) {
            this(prefix, count, additive, prefix + (count - 1) + "_controller", prefix + count + "_controller");
        }

        void bind(AnimationData data, CustomPlayerEntity owner) {
            var controllers = data.getAnimationControllers();
            if (count > 0 && !controllers.containsKey(last)) {
                for (int i = 0; i < count; i++) {
                    String name = prefix + i + "_controller";
                    if (!controllers.containsKey(name)) owner.registerExtraController(data, name, additive);
                }
            }
            if (controllers.containsKey(next)) {
                var released = new HashSet<AnimationController<?>>();
                for (int i = count;; i++) {
                    var removed = controllers.remove(prefix + i + "_controller");
                    if (removed == null) break;
                    released.add(removed);
                    removed.releaseAnimationResources();
                }
                OpenYsmPlayerControllerRuntime.releaseControllers(released);
            }
        }
    }

    PlayerControllerOrder(List<SlotExtra> slots, Map<String, List<String>> parallels) {
        int reserve = Config.NAMED_PARALLEL_EXTRA_SLOTS;
        preParallel = new Pool(
            "pre_parallel_extra_",
            reserve,
            parallels.get("pre_parallel")
                .size(),
            false);
        mainParallel = new Pool(
            "parallel_extra_",
            reserve,
            parallels.get("parallel")
                .size(),
            true);
        armParallel = new Pool(
            "fp.arm.parallel_extra_",
            reserve,
            parallels.get("fp.arm.parallel")
                .size(),
            true);
        suffixes = new Pool(SLOT_EXTRA_CONTROLLER_PREFIX, Config.SLOT_EXTRA_CONTROLLERS, slots.size(), false);
        body = slots.isEmpty() && parallels.get("pre_parallel")
            .isEmpty()
            && parallels.get("parallel")
                .isEmpty() ? List.of() : body(slots, parallels);
        arm = parallels.get("fp.arm.parallel")
            .isEmpty() ? List.of() : arm(parallels);
    }

    private static List<String> body(List<SlotExtra> slots, Map<String, List<String>> parallels) {
        var keys = new ArrayList<String>();
        parallel(keys, "pre_parallel", parallels);
        keys.add(VEHICLE_CONTROLLER);
        for (String name : List.of(
            OPENYSM_PRE_MAIN_CONTROLLER,
            MAIN_CONTROLLER,
            OPENYSM_POST_MAIN_CONTROLLER,
            OPENYSM_PRE_HOLD_CONTROLLER,
            HOLD_OFFHAND_CONTROLLER,
            HOLD_MAINHAND_CONTROLLER,
            OPENYSM_POST_HOLD_CONTROLLER,
            FIRE_CONTROLLER,
            OPENYSM_PRE_SWING_CONTROLLER,
            SWING_CONTROLLER,
            OPENYSM_POST_SWING_CONTROLLER,
            OPENYSM_PRE_USE_CONTROLLER,
            USE_CONTROLLER,
            OPENYSM_POST_USE_CONTROLLER)) {
            keys.add(name);
            for (int i = 0; i < slots.size(); i++) {
                if (name.equals("player." + slots.get(i).family)) keys.add(slotExtraControllerName(i));
            }
        }
        Collections.addAll(keys, PASSENGER_CONTROLLER, CAP_CONTROLLER, HOVER_CONTROLLER, FOCUS_CONTROLLER);
        parallel(keys, "parallel", parallels);
        for (int i : ConditionArmor.EQUIPMENT_SLOTS) keys.add(ConditionArmor.bodyControllerName(i));
        return keys;
    }

    private static List<String> arm(Map<String, List<String>> parallels) {
        var keys = new ArrayList<String>();
        keys.add(FP_ARM_MISC_CONTROLLER);
        parallel(keys, "fp.arm.parallel", parallels);
        for (int i : ConditionArmor.EQUIPMENT_SLOTS) {
            keys.add(FP_ARM_ARMOR_CONTROLLER_PREFIX + ConditionArmor.getSlotNameFromIndex(i));
        }
        return keys;
    }

    /** ParallelControllerDiscovery.java:38-78 sorts numbered and named controllers in a single tree. */
    private static void parallel(List<String> keys, String family, Map<String, List<String>> parallels) {
        var names = new TreeMap<String, String>();
        for (int i = 0; i < FP_ARM_PARALLEL_SLOTS; i++) {
            String key = family + "_" + i;
            names.put(String.valueOf(i), family.startsWith(FP_ARM_CATEGORY + ".") ? key : key + "_controller");
        }
        var extras = parallels.get(family);
        for (int i = 0; i < extras.size(); i++) {
            names.put(extras.get(i), family + "_extra_" + i + "_controller");
        }
        keys.addAll(names.values());
    }

    void apply(AnimationData data, CustomPlayerEntity owner, boolean firstPerson) {
        if (firstPerson) {
            armParallel.bind(data, owner);
        } else {
            preParallel.bind(data, owner);
            mainParallel.bind(data, owner);
            suffixes.bind(data, owner);
        }
        var controllers = data.getAnimationControllers();
        var keys = firstPerson ? arm : body;
        if (keys.isEmpty()) return;
        var actual = controllers.keySet()
            .iterator();
        for (String key : keys) {
            if (!controllers.containsKey(key)) continue;
            if (actual.hasNext() && actual.next()
                .equals(key)) continue;
            var ordered = new LinkedHashMap<String, AnimationController>();
            for (String name : keys) {
                if (controllers.containsKey(name)) ordered.put(name, controllers.get(name));
            }
            // Optional host controllers and unused pool slots retain their relative order.
            ordered.putAll(controllers);
            controllers.clear();
            controllers.putAll(ordered);
            return;
        }
    }
}
