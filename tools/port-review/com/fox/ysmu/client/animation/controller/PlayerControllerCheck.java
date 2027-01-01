package com.fox.ysmu.client.animation.controller;

import static com.fox.ysmu.util.ControllerUtils.*;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.AnimationDomain;
import com.fox.ysmu.client.animation.AnimationManager;
import com.fox.ysmu.client.animation.AnimationRegister;
import com.fox.ysmu.client.animation.condition.ConditionArmor;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.AnimationEntry;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.State;
import com.fox.ysmu.client.animation.controller.OpenYsmPlayerControllerRuntime.RuntimeState;
import com.fox.ysmu.client.animation.molang.CtrlScriptBinding;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.asset.provider.AnimationProvider;
import com.fox.ysmu.client.audio.MolangSoundContext;
import com.fox.ysmu.client.audio.MolangSoundPlayback;
import com.fox.ysmu.client.entity.CustomFirstPersonArmEntity;
import com.fox.ysmu.client.entity.CustomGuiPlayerEntity;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.YsmControllerResources;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.util.ModelIdUtil;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;

import software.bernie.geckolib3.core.PlayState;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.core.keyframe.BoneAnimationQueue;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangStringPool;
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
            controllerBindings();
            hands();
            completion();
            reset();
            scriptDispatch();
            registration();
            inventory();
            caseSensitiveNames();
            overflowInventory();
            replaceInstalledModel();
        } finally {
            PackUserFunctions.clear();
            MolangScriptRegistry.clear();
            OpenYsmAnimationControllerRegistry.clear();
        }
        System.out.println("PLAYER_CONTROLLER_RESULT pass=" + checks + " fail=0");
    }

    private static void controllerBindings() {
        var context = new OpenYsmControllerExpressionEvaluator.Context(null, null, null);
        var parser = new MolangParser();
        parser.setValue("ctrl.tac_hold_gun", 1);
        parser.setValue("ctrl.tac_gun_type", MolangStringPool.intern("rifle"));
        try {
            check(OpenYsmControllerExpressionEvaluator.evaluateCondition(
                "ctrl.tac_hold_gun&&ctrl.tac_gun_type=='rifle'&&ctrl.tac_gun_type!='pistol'", context),
                "TACZ controller reads the keyframe binding and string pool");
            check(OpenYsmControllerExpressionEvaluator.evaluateNumber("ysm.perlin_noise(1,0.32)", context)
                == -0.2590316f, "one-dimensional STB controller noise");
            check(OpenYsmControllerExpressionEvaluator.evaluateNumber("ysm.perlin_noise(1,0.32,-0.75)", context)
                == -0.43509963f, "two-dimensional STB controller noise");
        } finally {
            parser.setValue("ctrl.tac_hold_gun", 0);
            parser.setValue("ctrl.tac_gun_type", MolangStringPool.EMPTY_ID);
        }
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

    /** Only identity is read by these constant programs. The normal player constructor requires a live world. */
    private static final class OfflinePlayer extends EntityOtherPlayerMP {
        private static final UUID ID = new UUID(0, 94);

        private OfflinePlayer(GameProfile profile) { super(null, profile); }

        @Override
        public UUID getUniqueID() { return ID; }
    }

    private static AnimationEvent<CustomPlayerEntity> eventFor(CustomPlayerEntity owner, String name) {
        var event = new AnimationEvent<CustomPlayerEntity>(owner, 0, 0, 0, false, List.of());
        event.setController(new AnimationController<>(owner, name, 0, e -> PlayState.STOP));
        return event;
    }

    private static void dispatch(AnimationEvent<CustomPlayerEntity> event, PlayState expected, boolean builtin,
        String label) {
        var outer = MolangSoundContext.current();
        int[] calls = { 0 };
        var result = AnimationManager.getInstance().predicateWithPackScript(event, frame -> {
            calls[0]++;
            var sound = MolangSoundContext.current();
            check(frame == event && sound != null && sound != outer && sound.owner() == frame.getAnimatable().getPlayer()
                && sound.manager(false) == frame.getController().getPlaybackOwnerToken(), label + " sound context");
            return PlayState.PAUSE;
        });
        check(result == expected && calls[0] == (builtin ? 1 : 0) && MolangSoundContext.current() == outer, label);
    }

    private static void scriptDispatch() {
        var player = new GsonBuilder().excludeFieldsWithoutExposeAnnotation().create().fromJson("{}", OfflinePlayer.class);
        var body = new CustomPlayerEntity() {
            @Override
            public ResourceLocation getMainModel() { return MAIN; }
            @Override
            public ResourceLocation getAnimation() { return MAIN; }
        };
        body.setPlayer(player);
        body.setMainModel(MAIN);
        var arm = new CustomFirstPersonArmEntity();
        arm.setPlayer(player);
        arm.setArmModel(ARM);
        var main = eventFor(body, MAIN_CONTROLLER);
        var misc = eventFor(arm, FP_ARM_MISC_CONTROLLER);
        boolean original = Config.MOLANG_CONTROL_SCRIPTS;
        String stop = "return ctrl.state_stop;";
        check(MolangSoundContext.current() == null, "no sound scope before evaluation");
        try (var outer = MolangSoundContext.push(player, player, MAIN, new Object(), false, true)) {
            Config.MOLANG_CONTROL_SCRIPTS = true;
            dispatch(main, PlayState.PAUSE, true, "no programs");
            var failure = new IllegalStateException("predicate failure");
            try {
                AnimationManager.getInstance().predicateWithPackScript(main, frame -> { throw failure; });
                throw new AssertionError("predicate unexpectedly succeeded");
            } catch (IllegalStateException thrown) {
                check(thrown == failure && MolangSoundContext.current() == outer, "throw restores outer sound scope");
            }
            MolangScriptRegistry.register(MAIN, Map.of(), Map.of(), Map.of("main", stop, "cap", stop));
            MolangScriptRegistry.register(ARM, Map.of(), Map.of(), Map.of("fp.arm.misc", stop));
            dispatch(main, PlayState.STOP, false, "legacy-only controller");
            dispatch(misc, PlayState.PAUSE, true, "arm never uses the legacy interpreter");
            Config.MOLANG_CONTROL_SCRIPTS = false;
            dispatch(main, PlayState.PAUSE, true, "disabled legacy interpreter");
            PackUserFunctions.register(MODEL, Map.of(
                "@player_ctrl_main.molang", new RawDataFile("", stop.getBytes(StandardCharsets.UTF_8)),
                "@fp_ctrl_arm_ctrl_misc.molang", new RawDataFile("", "return ctrl.state_continue;".getBytes(StandardCharsets.UTF_8))));
            try (var hooks = new PackUserFunctions.Scope(MAIN)) {
                dispatch(main, PlayState.STOP, false, "compiled body hook independent of legacy switch");
                dispatch(misc, PlayState.CONTINUE, false, "qualified arm hook");
                OpenYsmAnimationControllerRegistry.register(MAIN, List.of("""
                    {"animation_controllers":{"player.main":{"states":{"default":{}}}}}
                    """.getBytes(StandardCharsets.UTF_8)));
                dispatch(main, PlayState.CONTINUE, false, "authored state precedes coded hook");
                OpenYsmAnimationControllerRegistry.register(MAIN, List.of("""
                    {"animation_controllers":{"player.main":{"initial_state":"ysm-builtin","states":{"ysm-builtin":{}}}}}
                    """.getBytes(StandardCharsets.UTF_8)));
                dispatch(main, PlayState.STOP, false, "explicit builtin delegates to the coded hook");
            }
            Config.MOLANG_CONTROL_SCRIPTS = true;
            PackUserFunctions.register(MODEL, Map.of("@player_ctrl_main.molang",
                new RawDataFile("", "return ctrl.state_bypass;".getBytes(StandardCharsets.UTF_8))));
            try (var hooks = new PackUserFunctions.Scope(MAIN)) {
                dispatch(main, PlayState.PAUSE, true, "compiled bypass skips legacy");
                dispatch(eventFor(body, CAP_CONTROLLER), PlayState.STOP, false, "unrelated hook permits legacy");
            }
            PackUserFunctions.register(MODEL, Map.of());
            dispatch(main, PlayState.STOP, false, "removed hook restores legacy");
        } finally {
            Config.MOLANG_CONTROL_SCRIPTS = original;
            OpenYsmPlayerControllerRuntime.clearPlayer(player.getUniqueID());
            OpenYsmAnimationControllerRegistry.release(MAIN);
            PackUserFunctions.register(MODEL, Map.of());
            MolangScriptRegistry.register(MAIN, Map.of(), Map.of(), Map.of());
            MolangScriptRegistry.register(ARM, Map.of(), Map.of(), Map.of());
            MolangSoundPlayback.releaseOwner(player);
        }
        check(MolangSoundContext.current() == null, "outermost sound scope clears the owner");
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
            arm.setArmModel(ARM);
            var pairedMain = arm.getRequestedMainModel();
            var firstLookup = arm.getAnimation();
            check(firstLookup == ARM && arm.getAnimation() == firstLookup && MAIN == pairedMain,
                "all arm slots use the supplied geometry key and keep the body binding");
            var nextArm = ModelIdUtil.getArmId(MODEL);
            arm.setArmModel(nextArm);
            check(arm.getAnimation() == nextArm && arm.getRequestedMainModel() == pairedMain,
                "repeated bindings refresh the arm key without allocating another body key");
            check(AnimationDomain.controllerSetId(ARM, pairedMain) == pairedMain,
                "the paired controller lookup reuses the requested body key");
            var nested = new ResourceLocation("ysmu", "pack/nested/main");
            var nestedArm = ModelIdUtil.getArmId(nested);
            var nestedMain = ModelIdUtil.getMainId(nested);
            arm.setArmModel(nestedArm);
            check(arm.getAnimation() == nestedArm && nestedMain.equals(arm.getRequestedMainModel()),
                "rebinding a nested model replaces both keys");
            check(nestedMain.equals(AnimationDomain.controllerSetId(nestedArm, pairedMain))
                && nestedMain.equals(AnimationDomain.controllerSetId(nestedArm,
                    new ResourceLocation("other", nestedMain.getResourcePath())))
                && nestedMain.equals(AnimationDomain.controllerSetId(nestedArm,
                    new ResourceLocation("ysmu", "pack/nested/maIn/main"))),
                "a different root, domain or case cannot supply the arm controller key");
            check(AnimationDomain.controllerSetId(MAIN, nestedMain) == MAIN
                && AnimationDomain.controllerSetId(null, nestedMain) == null,
                "fallback and missing animation keys keep their own controller routing");
            arm.setMainModel(MAIN);
            check(ARM.equals(arm.getAnimation()), "a body-only rebind releases the old arm source");
            arm.setMainModel(null);
            check(arm.getAnimation() == null, "an unbound arm cannot use an old source");
            arm.setMainModel(MAIN);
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
            check("parallel_10".equals(OpenYsmPlayerControllerRuntime.namedParallelControlSlot(MAIN,
                "player.parallel_extra_00_controller")), "qualified pool with leading zero");
            check(OpenYsmPlayerControllerRuntime.routeNamedParallel(MAIN, "parallel_extra_7_controller") != null
                && OpenYsmPlayerControllerRuntime.namedParallelControlSlot(MAIN, "parallel_extra_7_controller") == null,
                "unused parallel pool does not fall through to numbered slots");
            for (String invalid : List.of("", "-1", "x", "1_2", "1 ", "１")) {
                check(OpenYsmPlayerControllerRuntime.routeNamedParallel(MAIN, "parallel_extra_" + invalid
                    + "_controller") == null, "reject malformed named index");
                check(!OpenYsmPlayerControllerRuntime.isSlotExtraController("openysm_slot_extra_" + invalid
                    + "_controller"), "reject malformed suffix index");
            }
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
            check(OpenYsmPlayerControllerRuntime.namedParallelControlSlot(ARM, "fp.arm.parallel_extra_1_controller")
                == null, "script-only arm route cleared on reload");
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

    private static void replaceInstalledModel() throws ReflectiveOperationException {
        ClientModelManager.markClientThread();
        var model = new ResourceLocation("ysmu", "pack/replaced_controller");
        var main = ModelIdUtil.getMainId(model);
        var arm = ModelIdUtil.getArmId(model);
        var arrow = ModelIdUtil.getSubModelId(model, "projectile_arrow");
        var boat = ModelIdUtil.getSubModelId(model, "vehicle_boat");
        var controllers = """
            {"animation_controllers":{
                "fp.arm.misc":{"states":{"default":{}}},
                "fp.arm.parallel_wave":{"states":{"default":{}}},
                "player.parallel_4":{"states":{"default":{}}}
            }}
            """.getBytes(StandardCharsets.UTF_8);
        var bodyClips = """
            {"animations":{"parallel0":{"bones":{"body":{"rotation":[1,2,3]}}}}}
            """.getBytes(StandardCharsets.UTF_8);
        var armClips = """
            {"animations":{"parallel3":{"bones":{"arm":{"rotation":[4,5,6]}}}}}
            """.getBytes(StandardCharsets.UTF_8);
        var first = new ModelData(model.getResourcePath(), Type.FOLDER, Map.of(), Map.of(),
            Map.of("main", bodyClips, "fp_arm", armClips, YsmControllerResources.resourceName("routes", 0), controllers,
                "projectile_ctrl_arrow", controllers, "vehicle_ctrl_boat", controllers));
        var replacement = new ModelData(model.getResourcePath(), Type.FOLDER, Map.of(), Map.of(),
            Map.of("main", armClips, "fp_arm", bodyClips));
        try {
            ClientModelManager.registerAll(first, "o:controller_a", false);
            ClientModelManager.ensureAnimations(main);
            ClientModelManager.ensureAnimationsImmediately(main);
            var oldMain = ClientModelManager.animationStoreFor(main);
            var oldArm = ClientModelManager.animationStoreFor(arm);
            check(oldMain != null && oldArm != null && oldArm.get("parallel3") != null,
                "both stores installed before replacement");
            check(OpenYsmAnimationControllerRegistry.hasController(main, "player.parallel_0")
                && !OpenYsmAnimationControllerRegistry.hasController(main, "player.parallel_3"),
                "implicit player slots use body clips only");
            OpenYsmAnimationControllerRegistry.register(main, List.of(controllers), List.of("parallel0", "parallel3"));
            check(!OpenYsmAnimationControllerRegistry.hasController(main, "player.parallel_3"),
                "an indexed name with no resolvable clip cannot synthesize a player slot");
            check(OpenYsmAnimationControllerRegistry.hasController(main, "player.parallel_4")
                && OpenYsmAnimationControllerRegistry.hasController(main, "fp.arm.misc")
                && OpenYsmAnimationControllerRegistry.namedParallelSlots(arm, "fp.arm.parallel")
                    .equals(List.of("wave")),
                "explicit body and arm declarations survive domain-specific discovery");
            check(OpenYsmAnimationControllerRegistry.get(arrow) != null
                && OpenYsmAnimationControllerRegistry.get(boat) != null,
                "sub-model controller tables installed");
            var bodyPlayback = seedPlayback(main);
            var armPlayback = seedPlayback(arm);
            var otherPlayback = seedPlayback(ARM);
            ClientModelManager.registerAll(first, "o:controller_a", false);
            check(ClientModelManager.animationStoreFor(main) == oldMain
                && ClientModelManager.animationStoreFor(arm) == oldArm
                && !bodyPlayback.lastSelectedAnimation.isEmpty() && !armPlayback.lastSelectedAnimation.isEmpty(),
                "identical catalog content retains installed stores and playback");
            ClientModelManager.registerAll(replacement, "o:controller_b", false);
            check(oldMain.isClosed() && oldArm.isClosed() && !ClientModelManager.isAnimationStoreInstalled(main)
                && !ClientModelManager.isAnimationStoreInstalled(arm),
                "new content retires installed stores before demand");
            check(bodyPlayback.lastSelectedAnimation.isEmpty() && armPlayback.lastSelectedAnimation.isEmpty()
                && !otherPlayback.lastSelectedAnimation.isEmpty(),
                "retire both playback domains of only the replaced model");
            check(OpenYsmAnimationControllerRegistry.get(main) == null
                && OpenYsmAnimationControllerRegistry.get(arrow) == null
                && OpenYsmAnimationControllerRegistry.get(boat) == null,
                "replacement drops player and sub-model declarations");
            ClientModelManager.ensureAnimations(main);
            ClientModelManager.ensureAnimationsImmediately(main);
            check(ClientModelManager.animationStoreFor(main).localNames().equals(Set.of("parallel3"))
                && ClientModelManager.animationStoreFor(arm).localNames().equals(Set.of("parallel0")),
                "first demand installs only the replacement clips");
            check(OpenYsmAnimationControllerRegistry.get(main) == null
                && OpenYsmAnimationControllerRegistry.namedParallelSlots(arm, "fp.arm.parallel").isEmpty(),
                "clip-only replacement inherits neither controller declarations nor discovered slots");
        } finally {
            AnimationProvider.releaseInstalled(main);
        }
    }

    /** Exercise both id-keyed runtimes without constructing a world or adding a production test hook. */
    @SuppressWarnings("unchecked")
    private static RuntimeState seedPlayback(ResourceLocation id) throws ReflectiveOperationException {
        var runtime = OpenYsmPlayerControllerRuntime.class;
        var states = runtime.getDeclaredField("STATES");
        states.setAccessible(true);
        var key = Class.forName(runtime.getName() + "$StateKey")
            .getDeclaredConstructor(UUID.class, ResourceLocation.class, String.class, String.class);
        key.setAccessible(true);
        var playback = new RuntimeState();
        playback.lastSelectedAnimation = "selected";
        var target = (Map<Object, RuntimeState>) states.get(null);
        target.put(key.newInstance(new UUID(0, 1), id, "slot", "slot"), playback);
        return playback;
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
