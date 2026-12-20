package com.fox.ysmu.client.animation.controller;

import static com.fox.ysmu.util.ControllerUtils.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.animation.AnimationManager;
import com.fox.ysmu.client.animation.AnimationRegister;
import com.fox.ysmu.client.animation.condition.ConditionArmor;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.AnimationEntry;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.State;
import com.fox.ysmu.client.animation.controller.OpenYsmPlayerControllerRuntime.RuntimeState;
import com.fox.ysmu.client.animation.molang.CtrlScriptBinding;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.entity.CustomFirstPersonArmEntity;
import com.fox.ysmu.client.entity.CustomGuiPlayerEntity;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.core.PlayState;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.core.keyframe.BoneAnimationQueue;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.resource.GeckoLibCache;

public final class PlayerControllerCheck {

    private static final ResourceLocation MODEL = new ResourceLocation("ysmu", "player_controller_check");
    private static final ResourceLocation MAIN = ModelIdUtil.getMainId(MODEL);
    private static final ResourceLocation ARM = ModelIdUtil.getArmId(MODEL);
    private static final String ARM_EXTRA = "fp.arm.parallel_extra_0_controller";
    private static int checks;

    private PlayerControllerCheck() {}

    public static void main(String[] args) throws Exception {
        try {
            AnimationRegister.registerMolangHooks();
            hands();
            completion();
            reset();
            registration();
            inventory();
            caseSensitiveNames();
            overflowInventory();
        } finally {
            PackUserFunctions.clear();
            MolangScriptRegistry.clear();
            OpenYsmAnimationControllerRegistry.clear();
        }
        System.out.println("PLAYER_CONTROLLER_RESULT pass=" + checks + " fail=0");
    }

    private static void hands() {
        var item = new Item() {};
        var other = new Item() {};
        var one = new ItemStack(item);
        var two = new ItemStack(item);
        check(HandItemController.sameItem(null, null), "empty hands");
        check(!HandItemController.sameItem(one, null) && !HandItemController.sameItem(null, one), "equip and clear");
        check(HandItemController.sameItem(one, two), "identical stacks");
        check(!HandItemController.sameItem(one, new ItemStack(other)), "different item with same clip");
        two.stackSize = 2;
        check(!HandItemController.sameItem(one, two), "stack count");
        two.stackSize = 1;
        two.setTagCompound(new NBTTagCompound());
        two.getTagCompound().setInteger("state", 3);
        check(!HandItemController.sameItem(one, two), "tag change");
        var tool = new Item() {
            {
                setMaxDamage(100);
            }
        };
        check(HandItemController.sameItem(new ItemStack(tool, 1, 2), new ItemStack(tool, 1, 3)),
            "damage does not restart a damaged item");
        check(!HandItemController.sameItem(new ItemStack(tool, 1, 2), one), "damaged item replaced");
    }

    private static void completion() {
        RuntimeState runtime = new RuntimeState();
        var state = new State();
        state.animations.add(new AnimationEntry("ignored", ""));
        runtime.activeState = state;
        for (String name : List.of("ysm-builtin", "ysm-entry-child")) {
            state.name = name;
            var result = runtime.finishedAnimations(entry -> true, entry -> false);
            check(result.any && result.all, "non-playing special state " + name);
        }
        state.name = "loop";
        var result = runtime.finishedAnimations(entry -> true, entry -> false);
        check(!result.any && !result.all, "active unfinished entry");
        var visited = new HashSet<String>();
        var transitions = new ArrayList<String>();
        var next = OpenYsmPlayerControllerRuntime.advanceStates(state, false, visited, current -> current,
            (previous, target) -> transitions.add(target.name));
        check(next == state && visited.contains("loop") && transitions.equals(List.of("loop")),
            "self transition reenters once");
    }

    private static void reset() {
        var parser = GeckoLibCache.getInstance().parser;
        CtrlScriptBinding.register(parser, List.of());
        PackUserFunctions.register(MODEL, Map.of("@player_ctrl_main.molang", new RawDataFile("",
            "ctrl.set_beginning_transition_length(0.25);ctrl.reset();return ctrl.state_continue;"
                .getBytes(StandardCharsets.UTF_8))));
        PackUserFunctions.begin(MAIN);
        try {
            var controller = new HandItemController(new CustomPlayerEntity(), "hold", event -> PlayState.CONTINUE);
            var stack = new ItemStack(new Item() {});
            controller.observe(stack);
            var queue = new BoneAnimationQueue(new GeoBone());
            controller.getBoneAnimationQueues().put("arm", queue);
            queue.activeThisTick = true;
            controller.getActiveBoneAnimationQueues().add(queue);
            controller.currentAnimation = new Animation();
            controller.animationQueue.add(new Animation());
            var result = CtrlScriptBinding.evaluate(PackUserFunctions.scriptForController("player.main"), parser,
                null, controller, "", MAIN);
            check(result == PlayState.CONTINUE, "scripted coded result");
            check(controller.transitionLengthTicks == 5, "scripted transition duration");
            check(controller.currentAnimation == null && controller.animationQueue.isEmpty()
                && controller.hasCurrentAnimationFinished(), "reset clears both pending and active playback");
            check(controller.getActiveBoneAnimationQueues().isEmpty() && !queue.activeThisTick
                && controller.getBoneAnimationQueues().get("arm") == queue, "reset retires samples but keeps the rig");
            controller.observe(stack);
            check(controller.hasCurrentAnimationFinished(), "unchanged hand after reset does not request another restart");
            controller.releaseAnimationResources();
            controller.observe(stack);
            check(!controller.hasCurrentAnimationFinished() && controller.getBoneAnimationQueues().isEmpty(),
                "model retirement releases both hand tracking and the rig");
        } finally {
            PackUserFunctions.end();
            PackUserFunctions.register(MODEL, Map.of());
        }
    }

    private static void registration() {
        var body = new CustomPlayerEntity();
        var arm = new CustomFirstPersonArmEntity();
        var gui = new CustomGuiPlayerEntity();
        var bodyData = body.getFactory().getOrCreateAnimationData(1);
        var armData = arm.getFactory().getOrCreateAnimationData(2);
        var guiData = gui.getFactory().getOrCreateAnimationData(gui.hashCode());
        try {
            var real = bodyData.getAnimationControllers();
            var preview = guiData.getAnimationControllers();
            check(!real.containsKey(HOVER_CONTROLLER) && !real.containsKey(FOCUS_CONTROLLER), "no GUI slots in world");
            check(real.get(HOLD_MAINHAND_CONTROLLER) instanceof HandItemController
                && real.get(HOLD_OFFHAND_CONTROLLER) instanceof HandItemController, "hand tracker per controller");
            check(real.containsKey("head_controller") && !preview.containsKey("head_controller"), "preview omits armor");
            order(guiData, CAP_CONTROLLER, HOVER_CONTROLLER, FOCUS_CONTROLLER, "parallel_0_controller");
            check(guiData.shouldPlayWhilePaused && !bodyData.shouldPlayWhilePaused, "each owner controls its pause clock");
            var event = new AnimationEvent<CustomPlayerEntity>(gui, 0, 0, 0, false, List.of());
            event.setController(preview.get("parallel_0_controller"));
            check(AnimationManager.getInstance().predicateParallel(event, "parallel0") == PlayState.STOP,
                "an unbound preview queries its own slot without requiring a global Minecraft pause state");
            check(armData.getAnimationControllers().containsKey(ARM_EXTRA), "arm named parallel pool");
            arm.setMainModel(MAIN);
            check(ARM.equals(arm.getAnimation()), "missing arm store never aliases body");
            check("head".equals(OpenYsmPlayerControllerRuntime.armorSlotOf("head_controller")), "armor slot");
            order(bodyData, "player.armor_mainhand", "player.armor_offhand", "feet_controller", "head_controller");
            order(armData, "fp.arm.armor_mainhand", "fp.arm.armor_offhand", "fp.arm.armor_feet");
            var conditions = new ConditionArmor();
            conditions.addTest("mainhand$minecraft:stick");
            conditions.addTest("offhand#ingotIron");
            check(conditions.hasTest(ConditionArmor.MAIN_HAND) && conditions.hasTest(ConditionArmor.OFF_HAND),
                "equipment hand vocabulary");
        } finally {
            body.getFactory().dispose();
            arm.getFactory().dispose();
            gui.getFactory().dispose();
        }
    }

    private static void inventory() {
        var json = """
            {"animation_controllers":{
                "player.pre_main_z":{"states":{"default":{}}},
                "player.post_main_b":{"states":{"default":{}}},
                "player.parallel_body":{"states":{"default":{}}},
                "fp.arm.parallel_arm":{"states":{"default":{}}},
                "fp.arm.parallel_0":{"states":{"default":{}}}
            }}
            """;
        OpenYsmAnimationControllerRegistry.register(MAIN, List.of(json.getBytes(StandardCharsets.UTF_8)));
        var set = OpenYsmAnimationControllerRegistry.get(MAIN);
        var definition = OpenYsmPlayerControllerRuntime.resolveControllers(set, MAIN, slotExtraControllerName(0));
        check(definition.size() == 1, "initial pool route");
        var scripts = new LinkedHashMap<String, RawDataFile>();
        for (String event : List.of("fp_ctrl_arm_ctrl_parallel_script", "player_ctrl_pre_main_a",
            "player_ctrl_parallel_10", "player_ctrl_armor_head")) {
            scripts.put("@" + event + ".molang", new RawDataFile("", "return 3;".getBytes(StandardCharsets.UTF_8)));
        }
        PackUserFunctions.register(MODEL, scripts);
        PackUserFunctions.begin(MAIN);
        var bodyData = new AnimationData();
        var armData = new AnimationData();
        try {
            var body = new CustomPlayerEntity();
            var arm = new CustomFirstPersonArmEntity();
            body.registerControllers(bodyData);
            arm.registerControllers(armData);
            var controller = bodyData.getAnimationControllers().get(MAIN_CONTROLLER);
            OpenYsmAnimationControllerRegistry.prepareControllerOrder(MAIN, bodyData, body);
            OpenYsmAnimationControllerRegistry.prepareControllerOrder(ARM, armData, arm);
            check(OpenYsmAnimationControllerRegistry.namedParallelSlots(MAIN, "parallel")
                .equals(List.of("10", "body")), "body named inventory");
            check(OpenYsmAnimationControllerRegistry.namedParallelSlots(ARM, "fp.arm.parallel")
                .equals(List.of("arm", "script")), "arm named inventory including script-only");
            check(OpenYsmAnimationControllerRegistry.resolveParallelSlotKey(ARM, "fp.arm.parallel", "arm")
                .equals("fp.arm.parallel_arm"), "arm route uses shared definitions");
            var route = OpenYsmPlayerControllerRuntime.routeNamedParallel(ARM, ARM_EXTRA);
            check("fp.arm.parallel_arm".equals(route.controllerKey), "first arm route");
            String script = OpenYsmPlayerControllerRuntime.namedParallelControlSlot(ARM,
                "fp.arm.parallel_extra_1_controller");
            check("fp.arm.parallel_script".equals(script) && PackUserFunctions.scriptForController(script) != null,
                "arm script event");
            check(PackUserFunctions.scriptForController("player.armor_head") != null, "armor event");
            check(OpenYsmPlayerControllerRuntime.resolveControllers(set, MAIN, slotExtraControllerName(0))
                .size() == 1, "unchanged pool route");
            check(OpenYsmPlayerControllerRuntime.resolveControllers(set, MAIN, slotExtraControllerName(1)).isEmpty(),
                "new script-only slot");
            order(bodyData, OPENYSM_PRE_MAIN_CONTROLLER, slotExtraControllerName(1), slotExtraControllerName(2),
                MAIN_CONTROLLER, OPENYSM_POST_MAIN_CONTROLLER, slotExtraControllerName(0), OPENYSM_PRE_HOLD_CONTROLLER);
            order(bodyData, "parallel_1_controller", "parallel_extra_0_controller", "parallel_2_controller",
                "parallel_7_controller", "parallel_extra_1_controller", "feet_controller");
            order(armData, "fp.arm.parallel_7", ARM_EXTRA, "fp.arm.parallel_extra_1_controller", "fp.arm.armor_feet");
            PackUserFunctions.register(MODEL, Map.of());
            OpenYsmAnimationControllerRegistry.prepareControllerOrder(MAIN, bodyData, body);
            check(!OpenYsmPlayerControllerRuntime.resolveControllers(set, MAIN, slotExtraControllerName(1)).isEmpty(),
                "removed script invalidates an empty cached route");
            order(bodyData, OPENYSM_PRE_MAIN_CONTROLLER, slotExtraControllerName(1), MAIN_CONTROLLER,
                OPENYSM_POST_MAIN_CONTROLLER, slotExtraControllerName(0));
            check(bodyData.getAnimationControllers().get(MAIN_CONTROLLER) == controller, "reorder keeps player");
        } finally {
            bodyData.dispose();
            armData.dispose();
            PackUserFunctions.end();
        }
    }

    private static void caseSensitiveNames() {
        var json = """
            {"animation_controllers":{
                "player.pre_main_z":{"states":{}},
                "player.pre_main_Z":{"states":{}},
                "fp.arm.parallel_Z":{"states":{}},
                "fp.arm.parallel_b":{"states":{}}
            }}
            """;
        OpenYsmAnimationControllerRegistry.register(MAIN, List.of(json.getBytes(StandardCharsets.UTF_8)));
        var script = new RawDataFile("", "return 3;".getBytes(StandardCharsets.UTF_8));
        PackUserFunctions.register(MODEL, Map.of("@fp_ctrl_arm_ctrl_parallel_z.molang", script,
            "@player_ctrl_pre_main_z.molang", script));
        var slots = OpenYsmAnimationControllerRegistry.slotExtraControllers(MAIN);
        check(slots.size() == 2 && slots.get(0).controlSlot.equals("pre_main_Z")
            && slots.get(1).controlSlot.equals("pre_main_z"), "declared names retain their spelling and natural order");
        check(OpenYsmAnimationControllerRegistry.namedParallelSlots(ARM, "fp.arm.parallel")
            .equals(List.of("Z", "b")), "matching lower-case event does not duplicate its declared controller");
    }

    private static void overflowInventory() {
        int parallel = Config.NAMED_PARALLEL_EXTRA_SLOTS;
        int suffix = Config.SLOT_EXTRA_CONTROLLERS;
        var body = new CustomPlayerEntity();
        var arm = new CustomFirstPersonArmEntity();
        var bodyData = new AnimationData();
        var armData = new AnimationData();
        try {
            Config.NAMED_PARALLEL_EXTRA_SLOTS = 1;
            Config.SLOT_EXTRA_CONTROLLERS = 1;
            body.registerControllers(bodyData);
            arm.registerControllers(armData);
            var definitions = new ArrayList<String>();
            for (String family : List.of("player.pre_main", "player.parallel", "player.pre_parallel", "fp.arm.parallel")) {
                for (int i = 100; i < 120; i++) {
                    definitions.add("\"" + family + "_test" + i + "\":{\"states\":{\"default\":{"
                        + "\"transitions\":[{\"optional\":\"ctrl.tac_hold_gun\"},{\"normal\":\"1\"}]},"
                        + "\"optional\":{},\"normal\":{\"animations\":[\"idle\"]}}}");
                }
            }
            String json = "{\"animation_controllers\":{" + String.join(",", definitions) + "}}";
            PackUserFunctions.register(MODEL, Map.of());
            OpenYsmAnimationControllerRegistry.register(MAIN, List.of(json.getBytes(StandardCharsets.UTF_8)));
            OpenYsmAnimationControllerRegistry.prepareControllerOrder(MAIN, bodyData, body);
            OpenYsmAnimationControllerRegistry.prepareControllerOrder(ARM, armData, arm);
            String last = "parallel_extra_19_controller";
            var lastPlayer = bodyData.getAnimationControllers().get(last);
            order(bodyData, "pre_parallel_extra_19_controller", VEHICLE_CONTROLLER, OPENYSM_PRE_MAIN_CONTROLLER,
                slotExtraControllerName(19), MAIN_CONTROLLER, "parallel_extra_0_controller", last, "feet_controller");
            order(armData, ARM_EXTRA, "fp.arm." + last, "fp.arm.armor_feet");
            check("parallel_test119".equals(OpenYsmPlayerControllerRuntime.namedParallelControlSlot(MAIN, last)),
                "named slot past the reserve");
            check("fp.arm.parallel_test119".equals(OpenYsmPlayerControllerRuntime.namedParallelControlSlot(ARM,
                "fp.arm." + last)), "arm slot past the reserve");
            check("pre_main_test119".equals(OpenYsmPlayerControllerRuntime.slotExtraControlSlot(MAIN,
                slotExtraControllerName(19))), "action suffix past the reserve");
            var set = OpenYsmAnimationControllerRegistry.get(MAIN);
            check(OpenYsmPlayerControllerRuntime.resolveControllers(set, MAIN, last).size() == 1,
                "mixed optional and ordinary conditions keep their controller");
            var definition = set.controllers.get("player.parallel_test119");
            var selected = OpenYsmPlayerControllerRuntime.selectTransition(definition, definition.getInitialState(),
                new OpenYsmControllerExpressionEvaluator.Context(null, null, null));
            check(selected == definition.states.get("normal"), "optional false does not mask a regular transition");
            OpenYsmAnimationControllerRegistry.prepareControllerOrder(MAIN, bodyData, body);
            check(bodyData.getAnimationControllers().get(last) == lastPlayer, "keep existing overflow players");
            lastPlayer.currentAnimation = new Animation();
            OpenYsmAnimationControllerRegistry.register(MAIN, List.of());
            OpenYsmAnimationControllerRegistry.prepareControllerOrder(MAIN, bodyData, body);
            OpenYsmAnimationControllerRegistry.prepareControllerOrder(ARM, armData, arm);
            check(!bodyData.getAnimationControllers().containsKey(last) && lastPlayer.currentAnimation == null,
                "release overflow players after model replacement");
            check(!armData.getAnimationControllers().containsKey("fp.arm." + last)
                && armData.getAnimationControllers().containsKey(ARM_EXTRA), "restore arm reserve");
            check(bodyData.getAnimationControllers().containsKey(slotExtraControllerName(0))
                && !bodyData.getAnimationControllers().containsKey(slotExtraControllerName(1)), "restore suffix reserve");
        } finally {
            bodyData.dispose();
            armData.dispose();
            Config.NAMED_PARALLEL_EXTRA_SLOTS = parallel;
            Config.SLOT_EXTRA_CONTROLLERS = suffix;
        }
    }

    private static void order(AnimationData data, String... names) {
        var keys = new ArrayList<>(data.getAnimationControllers().keySet());
        int previous = -1;
        for (String name : names) {
            int index = keys.indexOf(name);
            check(index > previous, "controller order " + name + " in " + keys);
            previous = index;
        }
    }

    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        checks++;
    }
}
