package com.fox.ysmu.client.animation.controller;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import net.minecraft.entity.item.EntityEnderPearl;
import net.minecraft.entity.item.EntityExpBottle;
import net.minecraft.entity.projectile.EntityArrow;
import net.minecraft.entity.projectile.EntityEgg;
import net.minecraft.entity.projectile.EntityFishHook;
import net.minecraft.entity.projectile.EntityPotion;
import net.minecraft.entity.projectile.EntitySmallFireball;
import net.minecraft.entity.projectile.EntitySnowball;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;

import com.eliotlash.mclib.math.Constant;
import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;
import com.fox.ysmu.client.animation.AnimationRegister;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.ActiveAnimation;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.ProjectileState;
import com.fox.ysmu.client.animation.controller.VehicleControllerRuntime.VehicleState;
import com.fox.ysmu.client.animation.molang.CtrlScriptBinding;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.animation.molang.ProjectileQueries;
import com.fox.ysmu.client.animation.molang.YsmSyncFunction;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.audio.MolangSoundContext;
import com.fox.ysmu.client.particle.SubEntityParticleCheck;
import com.fox.ysmu.client.renderer.SubEntityMaterialsCheck;
import com.fox.ysmu.client.renderer.VehicleRenderer;
import com.fox.ysmu.data.EntityModelSnapshot;
import com.fox.ysmu.data.VehicleModelStates;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.network.message.S2CVehicleModelState;
import com.fox.ysmu.util.ModelIdUtil;

import io.netty.buffer.Unpooled;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.builder.ILoopType.EDefaultLoopTypes;
import software.bernie.geckolib3.core.keyframe.BoneAnimation;
import software.bernie.geckolib3.core.keyframe.EventKeyFrame;
import software.bernie.geckolib3.core.keyframe.KeyFrame;
import software.bernie.geckolib3.core.keyframe.VectorKeyFrameList;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.MolangActionPermission;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

public final class SubControllerCheck {

    private static final ResourceLocation ID = new ResourceLocation("ysmu", "probe/projectile_arrow");
    private static final List<Sample> SAMPLES = new ArrayList<>();
    private static int checks;

    private record Sample(Object owner, Object token, boolean allowed) {}

    /** Read actual state/clip sound contexts and action permissions without opening a device. */
    public static final class Probe extends Function {
        public Probe(IValue[] arguments, String name) throws Exception {
            super(arguments, name);
        }

        @Override
        public int getRequiredArguments() {
            return 0;
        }

        @Override
        public double get() {
            var context = MolangSoundContext.current();
            SAMPLES.add(new Sample(context.owner(), context.manager(false),
                context.allowsEmitting() && MolangActionPermission.isAllowed()));
            return 1;
        }
    }

    private SubControllerCheck() {}

    public static void main(String[] args) throws Exception {
        AnimationRegister.registerMolangHooks();
        var parser = GeckoLibCache.getInstance().parser;
        parser.functions.put("ysm.sub_probe", Probe.class);
        parser.setValue("true", 1);
        parser.setValue("false", 0);
        try {
            ProjectileTimelineRuntime.beginRenderFrame();
            stateMachine();
            missingStates();
            lifecycle();
            vehicle();
            orderedPoses();
            scriptedSlots();
            transitions();
            projectileSnapshot();
            projectileTypes();
            vehicleTypes();
            checks += SubEntityMaterialsCheck.run();
            checks += SubEntityParticleCheck.run();
            check(MolangSoundContext.current() == null && MolangActionPermission.isAllowed(), "restored contexts");
        } finally {
            ProjectileControllerRuntime.clear();
            OpenYsmAnimationControllerRegistry.clear();
            parser.functions.remove("ysm.sub_probe");
        }
        System.out.println("SUB_CONTROLLER_RESULT pass=" + checks + " fail=0");
    }

    private static void register(String controllers) {
        OpenYsmAnimationControllerRegistry.register(ID, List.of(("{\"animation_controllers\":{" + controllers + "}}")
            .getBytes(StandardCharsets.UTF_8)));
    }

    private static Animation clip(String name, String event) {
        var result = new Animation();
        result.animationName = name;
        result.animationLength = 4d;
        result.boneAnimations = new ArrayList<>();
        result.loop = EDefaultLoopTypes.HOLD_ON_LAST_FRAME;
        result.customInstructionKeyframes.add(new EventKeyFrame<>(0d, event));
        return result;
    }

    private static void stateMachine() {
        var clip = clip("sample", "v.calls=v.calls+1;ysm.sub_probe();");
        clip.soundKeyFrames.add(new EventKeyFrame<>(0d, "idle"));
        register("""
            "projectile.main":{"states":{
              "default":{"on_entry":["v.seq=1;ysm.sub_probe();"],"on_exit":["v.seq=v.seq*10+2;"],
                "animations":["sample",{"sample":"0"}],"sound_effects":[{"effect":"start"}],
                "transitions":[{"next":"1"}]},
              "next":{"on_entry":["v.seq=v.seq*10+3;"],"animations":["sample"]}}},
            "projectile.post_main":{"states":{"default":{"on_entry":["v.after=v.calls;"]}}},
            "projectile.main.orphan":{"states":{"default":{"on_entry":["v.seq=99;"]}}}
            """);
        try (var store = AnimationStore.eager(Map.of("sample", clip))) {
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 11)) {
                var entries = frame.projectile(ProjectileState.AIRBORNE);
                check(entries.size() == 1 && entries.get(0).startTick == 11, "initial nonempty state holds");
                check(value("seq") == 1 && value("after") == 2, "timeline before next controller");
                check(value("calls") == 2 && SAMPLES.size() == 3, "conditional player still runs instructions");
                var state = SAMPLES.get(0);
                var first = SAMPLES.get(1);
                var second = SAMPLES.get(2);
                check(state.owner == first.owner && state.owner == second.owner, "one stable sound owner");
                check(state.token != first.token && first.token != second.token, "separate state and clip managers");
                check(state.allowed && first.allowed && !second.allowed, "conditional action suppression");
            }
            check(value("calls") == 0, "no unscoped write");
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 12)) {
                var entries = frame.projectile(ProjectileState.AIRBORNE);
                check(value("seq") == 123, "exit before entry");
                check(value("calls") == 3 && entries.get(0).startTick == 12, "same clip restarts on transition");
            }
            try (var frame = ProjectileControllerRuntime.begin(2, ID, store, 12)) {
                frame.projectile(ProjectileState.AIRBORNE);
                check(value("seq") == 1 && value("calls") == 2, "entity scope isolated");
            }
            ProjectileControllerRuntime.cleanupEntity(1);
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 15)) {
                frame.projectile(ProjectileState.AIRBORNE);
                check(value("seq") == 1 && value("calls") == 2, "entity id reuse starts clean");
            }
        }
    }

    private static void missingStates() {
        try (var store = AnimationStore.eager(Map.of("ground", clip("ground", "v.ground=1;"),
            "air", clip("air", "v.air=1;")))) {
            var ground = ProjectileState.of(true, false, false);
            register("""
                "projectile.main":{"initial_state":"absent","states":{"other":{"animations":["air"]}}}
                """);
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 1)) {
                check(frame.projectile(ground).isEmpty(), "missing initial state masks coded branch");
            }
            register("\"projectile.main\":{}");
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 2)) {
                check(frame.projectile(ground).isEmpty(), "empty declaration masks coded branch");
            }
            register("""
                "projectile.main":{"states":{
                  "default":{"transitions":[{"a":"q.all_animations_finished"}]},
                  "a":{"transitions":[{"b":"1"}]},"b":{"transitions":[{"c":"1"}]},
                  "c":{"transitions":[{"d":"1"}]},"d":{"transitions":[{"e":"1"}]},
                  "e":{"transitions":[{"chosen":"1"}]},
                  "chosen":{"animations":["air"],"transitions":[{"absent":"1"},{"other":"1"}]},
                  "other":{"animations":["ground"]}}}
                """);
            for (int tick = 3; tick <= 4; tick++) {
                try (var frame = ProjectileControllerRuntime.begin(1, ID, store, tick)) {
                    names(frame.projectile(ground), "air");
                }
            }
            register("""
                "projectile.main":{"states":{"default":{"on_entry":["v.hit=v.hit+1;"],"transitions":[{"b":"1"}]},
                  "b":{"on_entry":["v.hit=v.hit+1;"],"transitions":[{"default":"1"}]}}}
                """);
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 5)) {
                check(frame.projectile(ground).isEmpty() && value("hit") == 2, "empty cycle guard");
            }
            register("""
                "projectile.main":{"initial_state":"ysm-entry-sub","states":{
                  "ysm-entry-sub":{"on_exit":["v.order=v.order*10+3;"],"transitions":[{"ysm-builtin":"v.ready"}]},
                  "ysm-builtin":{"on_entry":["v.order=v.order*10+4;"]}}},
                "projectile.main.sub":{"states":{"default":{"animations":["air"],"on_entry":["v.ready=1;v.order=1;"],
                  "on_exit":["v.order=v.order*10+2;"]}}}
                """);
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 6)) {
                names(frame.projectile(ground), "air");
                check(value("order") == 1, "subcontroller entry");
            }
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 7)) {
                names(frame.projectile(ground), "ground");
                check(value("order") == 1234, "nested exit then parent exit and coded fallback");
            }
        }
    }

    private static void lifecycle() {
        var once = clip("once", "v.once=v.once+1;");
        once.loop = EDefaultLoopTypes.PLAY_ONCE;
        once.customInstructionKeyframes.add(new EventKeyFrame<>(4d, "v.end=v.end+1;"));
        var parallel = clip("parallel0", "v.parallel=v.parallel+1;");
        parallel.loop = EDefaultLoopTypes.PLAY_ONCE;
        register("""
            "projectile.main":{"states":{"default":{"animations":["once"],
              "transitions":[{"done":"q.any_animation_finished && q.all_animations_finished"}]},
              "done":{"on_entry":["v.done=1;"]}}}
            """);
        try (var store = AnimationStore.eager(Map.of("once", once, "parallel0", parallel))) {
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 0)) {
                names(frame.projectile(ProjectileState.AIRBORNE), "once", "parallel0");
            }
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 4)) {
                names(frame.projectile(ProjectileState.AIRBORNE), "parallel0");
                check(value("once") == 1 && value("end") == 1 && value("done") == 0, "play-once drains once");
                check(value("parallel") == 1, "loop boundary is strict");
            }
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 5)) {
                var entries = frame.projectile(ProjectileState.AIRBORNE);
                check(value("done") == 1 && value("parallel") == 2, "completion and forced coded loop");
                check(entries.get(0).startTick == 0 && entries.get(0).sampleTick == 1, "independent parallel clock");
            }
        }
        register("");
        try (var store = AnimationStore.eager(Map.of("water", clip("water", "0;"), "fire", clip("fire", "0;"),
            "ground", clip("ground", "0;"), "air", clip("air", "0;")))) {
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 10)) {
                names(frame.projectile(ProjectileState.of(true, true, true)), "water");
            }
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 11)) {
                names(frame.projectile(ProjectileState.of(true, false, true)), "fire");
            }
            try (var frame = ProjectileControllerRuntime.begin(1, ID, store, 12)) {
                var entries = frame.projectile(ProjectileState.of(true, false, false));
                names(entries, "ground");
                check(entries.get(0).startTick == 12, "landing starts a new clip");
            }
        }
    }

    private static void vehicle() {
        register("""
            "vehicle.post_main":{"states":{"default":{"animations":["post"]}}},
            "vehicle.main":{"states":{"default":{"animations":["own"]}}},
            "vehicle.pre_main":{"states":{"default":{"animations":["pre"]}}}
            """);
        var clips = new LinkedHashMap<String, Animation>();
        for (String name : List.of("parallel0", "pre_parallel0", "pre", "post", "own", "ground", "forward",
            "idle", "has_ride", "not_ride")) clips.put(name, clip(name, "0;"));
        try (var store = AnimationStore.eager(clips)) {
            UUID owner = new UUID(0, 3);
            try (var frame = ProjectileControllerRuntime.begin(3, ID, store, 1)) {
                frame.adoptRoaming(owner, Map.of("v.roaming.keep", 1d));
                check(value("roaming.keep") == 1, "initial vehicle owner fields");
                MolangPhysicsRuntime.setVariable("v.roaming.keep", 5);
                var entries = VehicleControllerRuntime.getActiveAnimationEntries(frame,
                    new VehicleState(false, true, false, false));
                names(entries, "pre_parallel0", "pre", "own", "idle", "not_ride", "post", "parallel0");
                check(!entries.get(0).additiveRotation && entries.get(6).additiveRotation, "coded parallel rotation");
            }
            try (var frame = ProjectileControllerRuntime.begin(3, ID, store, 2)) {
                frame.adoptRoaming(owner, Map.of("v.roaming.keep", 1d, "v.roaming.other", 2d));
                check(value("roaming.keep") == 5 && value("roaming.other") == 2, "vehicle owner patch");
                frame.adoptRoaming(null, Map.of());
                check(value("roaming.keep") == 0 && value("roaming.other") == 0, "vehicle owner release");
                var entries = VehicleControllerRuntime.getActiveAnimationEntries(frame,
                    new VehicleState(false, true, true, true));
                names(entries, "pre_parallel0", "pre", "own", "forward", "has_ride", "post", "parallel0");
                check(entries.get(2).startTick == 1 && entries.get(3).startTick == 2, "vehicle slot independence");
            }
        }
    }

    private static void orderedPoses() throws Exception {
        register("""
            "projectile.main":{"states":{"default":{"animations":["pose","pose"]}}}
            """);
        var pose = clip("pose", "0;");
        pose.blendWeight = "0.5";
        var boneTrack = new BoneAnimation();
        boneTrack.boneName = "root";
        var key = new KeyFrame<IValue>(4d, new Constant(2), new Constant(2));
        boneTrack.positionKeyFrames = new VectorKeyFrameList<>(List.of(key), List.of(key), List.of(key));
        pose.boneAnimations.add(boneTrack);
        var model = new GeoModel();
        var bone = new GeoBone();
        bone.name = "root";
        model.topLevelBones.add(bone);
        bone.saveInitialSnapshot();
        try (var store = AnimationStore.eager(Map.of("pose", pose));
            var frame = ProjectileControllerRuntime.begin(4, ID, store, 0)) {
            var entries = frame.projectile(ProjectileState.AIRBORNE);
            names(entries, "pose", "pose");
            frame.applyPose(model);
            check(bone.getPositionX() == 2f, "weighted duplicate channels accumulate");
        }
    }

    private static RawDataFile script(String body) {
        return new RawDataFile("", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void scriptedSlots() throws Exception {
        var parser = GeckoLibCache.getInstance().parser;
        CtrlScriptBinding.register(parser, List.of());
        PackUserFunctions.installResolver(parser);
        var parent = ModelIdUtil.getParentModelId(ID);
        var other = new ResourceLocation("ysmu", "outer");
        var scripts = new LinkedHashMap<String, RawDataFile>();
        scripts.put("bump.molang", script("return v.source + 2;"));
        scripts.put("a@projectile_ctrl_main.molang", script("""
            v.result=fn.bump();
            ctrl.set_beginning_transition_length(0);
            v.reload ? { ctrl.indicate_reload(); };
            v.reset ? { ctrl.reset(); return ctrl.state_continue; };
            v.stop ? { return ctrl.state_stop; };
            v.bypass ? { return ctrl.state_bypass; };
            ctrl.set_animation('custom', ctrl.loop);
            v.pause ? { return ctrl.state_pause; };
            return 2.9;
            """));
        scripts.put("b@projectile_ctrl_main.molang", script("v.second=1;return 3;"));
        scripts.put("@projectile_ctrl_parallel_3.molang", script("""
            ctrl.set_animation('custom_layer',ctrl.hold_on_last_frame); return ctrl.state_continue;
            """));
        scripts.put("@vehicle_ctrl_move.molang", script("""
            ctrl.set_beginning_transition_length(0); ctrl.set_animation('wheel',ctrl.play_once);
            return ctrl.state_continue;
            """));
        scripts.put("@sync.molang", script("v.received=1;"));
        scripts.put("@player_init.molang", script("v.initialized=1;"));
        PackUserFunctions.register(parent, scripts);
        PackUserFunctions.register(other, Map.of("@projectile_ctrl_main.molang", script("return 3;")));
        PackUserFunctions.begin(ModelIdUtil.getMainId(other));
        var outer = PackUserFunctions.scriptForController("projectile.main");
        check(outer != null, "outer function context");
        register("");
        var manager = new AnimationData();
        var custom = clip("custom", "v.played=v.played+1;ysm.sync(42);");
        custom.customInstructionKeyframes.add(new EventKeyFrame<>(1d, "v.paused=v.paused+1;ysm.sub_probe();"));
        var clips = Map.of("custom", custom, "custom_layer", clip("custom_layer", "v.layer=1;"),
            "wheel", clip("wheel", "v.wheel=v.wheel+1;"), "ground", clip("ground", "v.fallback=1;"));
        var ground = ProjectileState.of(true, false, false);
        try (var store = AnimationStore.eager(clips);
            var caller = YsmSyncFunction.begin(null, manager, manager.bindPlayerSession(ModelIdUtil.getMainId(other)))) {
            try (var frame = ProjectileControllerRuntime.begin(30, ID, store, 0)) {
                MolangPhysicsRuntime.setVariable("v.source", 8);
                names(frame.projectile(ground), "custom", "custom_layer");
                check(value("result") == 10 && value("second") == 0, "first handler and nested user function");
                check(value("played") == 1 && value("layer") == 1, "scripted main and script-only parallel");
                check(value("received") == 0 && value("initialized") == 0, "no player-only callbacks");
            }
            var events = YsmSyncFunction.Evaluation.class.getDeclaredField("events");
            events.setAccessible(true);
            check(events.get(caller) == null, "replacement cannot enqueue on enclosing player");
            check(PackUserFunctions.scriptForController("projectile.main") == outer, "restored outer functions");
            try (var frame = ProjectileControllerRuntime.begin(30, ID, store, 1)) {
                MolangPhysicsRuntime.setVariable("v.pause", 1);
                int before = SAMPLES.size();
                names(frame.projectile(ground), "custom_layer");
                check(value("paused") == 1 && SAMPLES.size() == before + 1 && !SAMPLES.get(before).allowed,
                    "pause advances the script without emitting");
            }
            try (var frame = ProjectileControllerRuntime.begin(30, ID, store, 2)) {
                MolangPhysicsRuntime.setVariable("v.pause", 0);
                var entries = frame.projectile(ground);
                check(entries.get(0).sampleTick == 2 && value("played") == 1, "resume preserves clock");
            }
            try (var frame = ProjectileControllerRuntime.begin(30, ID, store, 3)) {
                MolangPhysicsRuntime.setVariable("v.reload", 1);
                check(frame.projectile(ground).get(0).sampleTick == 0 && value("played") == 2, "indicate reload");
            }
            try (var frame = ProjectileControllerRuntime.begin(30, ID, store, 4)) {
                MolangPhysicsRuntime.setVariable("v.reload", 0);
                MolangPhysicsRuntime.setVariable("v.stop", 1);
                names(frame.projectile(ground), "custom_layer");
            }
            try (var frame = ProjectileControllerRuntime.begin(30, ID, store, 5)) {
                MolangPhysicsRuntime.setVariable("v.stop", 0);
                MolangPhysicsRuntime.setVariable("v.bypass", 1);
                names(frame.projectile(ground), "ground", "custom_layer");
                check(value("fallback") == 1, "script delegates to the original predicate");
            }
            try (var frame = ProjectileControllerRuntime.begin(30, ID, store, 6)) {
                MolangPhysicsRuntime.setVariable("v.reset", 1);
                names(frame.projectile(ground), "custom_layer");
            }
            register("\"projectile.main\":{\"states\":{\"default\":{\"animations\":[\"ground\"]}}}");
            try (var frame = ProjectileControllerRuntime.begin(30, ID, store, 7)) {
                names(frame.projectile(ground), "ground", "custom_layer");
                check(value("result") == 0, "authored branch precedes script");
            }
            register("\"projectile.main\":{\"initial_state\":\"ysm-builtin\",\"states\":{\"ysm-builtin\":{}}}");
            try (var frame = ProjectileControllerRuntime.begin(30, ID, store, 8)) {
                names(frame.projectile(ground), "custom", "custom_layer");
            }
            register("");
            var vehicle = new VehicleState(false, false, false, false);
            try (var frame = ProjectileControllerRuntime.begin(31, ID, store, 0)) {
                names(VehicleControllerRuntime.getActiveAnimationEntries(frame, vehicle), "wheel");
                check(value("wheel") == 1, "vehicle script-only controller");
            }
            try (var frame = ProjectileControllerRuntime.begin(31, ID, store, 5)) {
                names(VehicleControllerRuntime.getActiveAnimationEntries(frame, vehicle));
                check(value("wheel") == 1, "script play-once stays stopped");
            }
        } finally {
            PackUserFunctions.end();
            PackUserFunctions.clear();
        }
    }

    private static Animation position(String name, double value) {
        var result = clip(name, "v." + name + "=v." + name + "+1;");
        var track = new BoneAnimation();
        track.boneName = "root";
        var key = new KeyFrame<IValue>(4d, new Constant(value), new Constant(value));
        track.positionKeyFrames = new VectorKeyFrameList<>(List.of(key), List.of(key), List.of(key));
        result.boneAnimations.add(track);
        return result;
    }

    private static void transitions() {
        var model = new GeoModel();
        var bone = new GeoBone();
        bone.name = "root";
        model.topLevelBones.add(bone);
        bone.saveInitialSnapshot();
        var first = position("first", 2);
        var second = position("second", 10);
        var once = position("once", 6);
        once.loop = EDefaultLoopTypes.PLAY_ONCE;
        register("""
            "projectile.main":{"states":{
              "default":{"animations":["first"],"transitions":[{"next":"1"}]},
              "next":{"blend_transition":{"0.2":0,"0":1,"0.1":0.25},"animations":["second"]}}}
            """);
        try (var store = AnimationStore.eager(Map.of("first", first, "second", second, "once", once))) {
            try (var frame = ProjectileControllerRuntime.begin(40, ID, store, 0)) {
                frame.projectile(ProjectileState.AIRBORNE);
                frame.applyPose(model);
                check(bone.getPositionX() == 2 && value("first") == 1, "no authored transition by default");
            }
            bone.setPositionX(99);
            try (var frame = ProjectileControllerRuntime.begin(40, ID, store, 1)) {
                frame.projectile(ProjectileState.AIRBORNE);
                frame.applyPose(model);
                check(bone.getPositionX() == 2 && value("second") == 0, "entry uses this entity's previous pose");
            }
            try (var frame = ProjectileControllerRuntime.begin(40, ID, store, 3)) {
                frame.projectile(ProjectileState.AIRBORNE);
                frame.applyPose(model);
                check(Math.abs(bone.getPositionX() - 8) < 1e-5 && value("second") == 0, "outgoing blend curve");
            }
            try (var frame = ProjectileControllerRuntime.begin(40, ID, store, 5)) {
                var entries = frame.projectile(ProjectileState.AIRBORNE);
                frame.applyPose(model);
                check(bone.getPositionX() == 10 && entries.get(0).sampleTick == 0 && value("second") == 1,
                    "events begin after transition");
            }
            register("""
                "projectile.main":{"states":{"default":{"blend_transition":{"0.25":0.3},"animations":["once"]}}}
                """);
            try (var frame = ProjectileControllerRuntime.begin(41, ID, store, 0)) {
                frame.projectile(ProjectileState.AIRBORNE);
                frame.applyPose(model);
                check(bone.getPositionX() == 6 && value("once") == 1, "single transition point is immediate");
            }
            try (var frame = ProjectileControllerRuntime.begin(41, ID, store, 4)) {
                frame.projectile(ProjectileState.AIRBORNE);
                frame.applyPose(model);
                check(bone.getPositionX() == 6 && value("once") == 1, "ending starts at final displayed offset");
            }
            try (var frame = ProjectileControllerRuntime.begin(41, ID, store, 5.5)) {
                frame.projectile(ProjectileState.AIRBORNE);
                frame.applyPose(model);
                check(Math.abs(bone.getPositionX() - 1.5) < 1e-5, "Bedrock fades the weight and layered output");
            }
            try (var frame = ProjectileControllerRuntime.begin(41, ID, store, 10)) {
                frame.projectile(ProjectileState.AIRBORNE);
                frame.applyPose(model);
                check(bone.getPositionX() == 0, "released channel returns to bind");
            }
        }
        register("");
        try (var store = AnimationStore.eager(Map.of("ground", position("ground", 10)))) {
            var ground = ProjectileState.of(true, false, false);
            for (int tick = 0; tick <= 2; tick++) {
                try (var frame = ProjectileControllerRuntime.begin(42, ID, store, tick)) {
                    frame.projectile(ground);
                    frame.applyPose(model);
                    check(Math.abs(bone.getPositionX() - tick * 5) < 1e-5, "coded two-tick blend " + tick);
                    check(value("ground") == (tick == 2 ? 1 : 0), "coded entry event " + tick);
                }
            }
        }
    }

    private static void projectileTypes() {
        var arrow = ProjectileQueries.vanillaProjectileType(EntityArrow.class);
        check(ProjectileQueries.matches("arrow", arrow) && ProjectileQueries.matches("#arrow", arrow)
            && ProjectileQueries.matches("minecraft:arrow", arrow), "all historical arrow declarations");
        check(!ProjectileQueries.matches("minecraft:spectral_arrow", arrow)
            && !ProjectileQueries.matches("other:arrow", arrow) && !ProjectileQueries.matches("narrow", arrow),
            "projectile selection requires an exact entity type");
        check(ProjectileQueries.matches("minecraft:small_fireball",
            ProjectileQueries.vanillaProjectileType(EntitySmallFireball.class)), "fireball family keeps its subtype");
        check(ProjectileQueries.matches("fishing_bobber", ProjectileQueries.vanillaProjectileType(EntityFishHook.class))
            && ProjectileQueries.throwableItem(EntityFishHook.class).isEmpty(), "fish hook has no default throwable item");
        check("minecraft:potion".equals(ProjectileQueries.vanillaProjectileType(EntityPotion.class))
            && "minecraft:splash_potion".equals(ProjectileQueries.throwableItem(EntityPotion.class)),
            "potion entity and item identifiers are distinct");
        check("minecraft:experience_bottle".equals(ProjectileQueries.throwableItem(EntityExpBottle.class))
            && "minecraft:ender_pearl".equals(ProjectileQueries.throwableItem(EntityEnderPearl.class))
            && "minecraft:egg".equals(ProjectileQueries.throwableItem(EntityEgg.class))
            && "minecraft:snowball".equals(ProjectileQueries.throwableItem(EntitySnowball.class)),
            "1.7 throwable names map to the model's vocabulary");
    }

    // ModelIdUtil.java:64-85. Exercise the renderer's actual candidate comparison without a world or GL.
    private static void vehicleTypes() throws Exception {
        var matches = VehicleRenderer.class.getDeclaredMethod("matchNames", String.class, List.class);
        matches.setAccessible(true);
        var vanilla = List.of("minecraft:minecartrideable", "minecraft:minecart");
        for (String id : List.of("minecart", "minecraft:minecart", "#minecart", "#minecraft:minecart")) {
            check((boolean) matches.invoke(null, id, vanilla), "vehicle declaration " + id);
        }
        check((boolean) matches.invoke(null, "boat", List.of("minecraft:boat"))
            && !(boolean) matches.invoke(null, "boat", List.of("other:boat"))
            && !(boolean) matches.invoke(null, "other:boat", List.of("minecraft:boat"))
            && (boolean) matches.invoke(null, "other:boat", List.of("other:boat")),
            "vehicle default namespace cannot cross mod boundaries");
    }

    private static void projectileSnapshot() {
        Map<String, Float> input = new LinkedHashMap<>();
        input.put("shot", 3.25f);
        input.put("v.custom", 17f);
        var identity = ModelId.parse("Test/Model@1.2.3");
        var location = CatalogLocation.parse("local:Pack/Foo.MXC");
        var snapshot = new EntityModelSnapshot("ysmu:probe", PublishedModelId.model(identity), location, input);
        input.put("shot", 9f);
        check(snapshot.values().get("shot") == 3.25, "later player changes cannot mutate the shot");
        var parent = new NBTTagCompound();
        snapshot.write(parent);
        var restored = EntityModelSnapshot.read(parent);
        check(restored != null && restored.model().equals(snapshot.model()) && restored.values().equals(snapshot.values()),
            "saved projectile model and values");
        check(identity.toString().equals(restored.stableId()) && location.equals(restored.location()),
            "saved stable entity identity and case-sensitive catalog location");
        check(restored.recover(restored.resource(), identity) == restored, "same publication keeps the assignment");
        var moved = restored.recover(new ResourceLocation("ysmu:moved"), identity);
        check(moved != restored && moved.values().equals(restored.values()) && location.equals(moved.location())
            && identity.toString().equals(moved.stableId()), "stable identity moves without losing fields");
        var changed = moved.recover(moved.resource(), ModelId.parse("Test/Replacement"));
        check(!changed.samePublication(moved) && changed.values().isEmpty() && location.equals(changed.location()),
            "replacement at the saved address starts with an empty namespace");
        check(changed.recover(changed.resource(), null) == null, "confirmed removal revokes the assignment");
        parent.setByteArray("model_location", new byte[] { (byte) 0xf0 });
        var damagedLocation = EntityModelSnapshot.read(parent);
        check(damagedLocation != null && damagedLocation.location() == null && damagedLocation.samePublication(restored),
            "invalid saved address cannot discard a valid publication");
        var packet = S2CVehicleModelState.projectile(19, restored);
        var decoded = roundTrip(packet);
        check(decoded.getEntityId() == 19 && decoded.getProjectile() != null
            && decoded.getProjectile().values().equals(snapshot.values()), "tracking and retracking full values");
        check(decoded.isProjectile() && decoded.getProjectile().samePublication(snapshot)
            && decoded.getProjectile().location() == null, "send stable identity but keep server catalog address private");
        register("""
            "projectile.main":{"states":{"default":{"on_entry":["v.received=v.roaming.shot;"]}}}
            """);
        try (var store = AnimationStore.eager(Map.of());
            var frame = ProjectileControllerRuntime.begin(19, ID, store, 0)) {
            frame.adoptRoaming(null, decoded.getProjectile().roaming());
            frame.projectile(ProjectileState.AIRBORNE);
            check(value("received") == 3.25, "assignment precedes first on_entry");
            check(value("roaming.v.custom") == 17 && value("custom") == 0,
                "a v. suffix stays inside the roaming namespace");
        }
        var empty = roundTrip(S2CVehicleModelState.projectile(22,
            new EntityModelSnapshot("ysmu:empty", Map.of())));
        check(empty.getProjectile() != null && empty.getProjectile().values().isEmpty(), "empty snapshot retains role");
        UUID owner = new UUID(88, 123);
        var vehicle = roundTrip(new S2CVehicleModelState(25, ID, owner));
        check(vehicle.getProjectile() == null && vehicle.getOwnerId().equals(owner)
            && vehicle.getModelId().equals(ID.toString()) && vehicle.getAssignment().values().isEmpty(),
            "empty vehicle assignment retains the owner and model");
        var mounted = roundTrip(S2CVehicleModelState.vehicle(25, snapshot, owner));
        check(!mounted.isProjectile() && mounted.getAssignment().samePublication(snapshot)
            && mounted.getAssignment().values().equals(snapshot.values()) && owner.equals(mounted.getOwnerId()),
            "nonempty vehicle assignment retains the owner, model and initial values");
        var state = new VehicleModelStates.State(mounted.getAssignment(), owner);
        check(state.roaming().equals(snapshot.roaming()), "vehicle receives initial values without the passenger");
        var exported = new LinkedHashMap<>(Map.of("v.roaming.shot", 5d));
        state.adoptRoamingChanges(owner, exported);
        exported.put("v.roaming.shot", 8d);
        state.adoptRoamingChanges(new UUID(88, 124), exported);
        check(state.roaming().get("v.roaming.shot") == 5 && state.roaming().get("v.roaming.v.custom") == 17
            && state.snapshot().values().get("shot") == 3.25,
            "vehicle retains projected values after dismount and ignores another producer");
        var revokeArrow = roundTrip(S2CVehicleModelState.projectile(19, null));
        check(revokeArrow.isProjectile() && revokeArrow.getAssignment() == null, "arrow revocation retains role");
        var revokeMount = roundTrip(S2CVehicleModelState.vehicle(25, null, owner));
        check(!revokeMount.isProjectile() && revokeMount.getAssignment() == null && revokeMount.getOwnerId() == null,
            "vehicle revocation clears the assignment and owner");
        malformedAssignments(packet);
        Map<String, Double> full = new LinkedHashMap<>();
        for (int i = 0; i < 128; i++) full.put("x".repeat(29) + i, (double) i);
        var maximum = roundTrip(S2CVehicleModelState.projectile(28, new EntityModelSnapshot("ysmu:max", full)));
        check(maximum.getProjectile().values().equals(full), "full 128-entry projectile payload");
        full.put("extra", -1d);
        try {
            new EntityModelSnapshot("ysmu:max", full);
            throw new AssertionError("accepted oversize payload");
        } catch (IllegalArgumentException expected) {
            check(true, "reject extra fields");
        }
        parent.getCompoundTag("molang_vars_server_bound")
            .setFloat("bad", Float.NaN);
        check(EntityModelSnapshot.read(parent) == null, "nonfinite NBT rejects entire assignment");
    }

    private static void malformedAssignments(S2CVehicleModelState packet) {
        var data = Unpooled.buffer();
        try {
            var decoded = new S2CVehicleModelState();
            packet.toBytes(data);
            int length = data.writerIndex();
            decoded.fromBytes(data.slice(0, length - 1));
            check(!decoded.isParsed(), "a truncated assignment cannot revoke an active model");
            data.writeByte(0);
            decoded.fromBytes(data.duplicate());
            check(!decoded.isParsed(), "an assignment cannot contain trailing bytes");
            data.writerIndex(length);
            data.setFloat(length - 4, Float.NaN);
            decoded.fromBytes(data.duplicate());
            check(!decoded.isParsed(), "a nonfinite field rejects the complete batch");
            data.clear();
            S2CVehicleModelState.projectile(19, null).toBytes(data);
            data.setByte(6, 2);
            decoded.fromBytes(data.duplicate());
            check(!decoded.isParsed(), "invalid role cannot masquerade as a vehicle revocation");
            data.setByte(6, 1);
            data.setByte(4, 2);
            decoded.fromBytes(data.duplicate());
            check(!decoded.isParsed(), "invalid presence flag cannot masquerade as a revocation");
        } finally {
            data.release();
        }
    }

    private static S2CVehicleModelState roundTrip(S2CVehicleModelState message) {
        var data = Unpooled.buffer();
        try {
            message.toBytes(data);
            var decoded = new S2CVehicleModelState();
            decoded.fromBytes(data);
            check(decoded.isParsed() && data.readableBytes() == 0, "consumed the whole valid entity packet");
            return decoded;
        } finally {
            data.release();
        }
    }

    private static void names(List<ActiveAnimation> entries, String... names) {
        check(entries.stream().map(entry -> entry.name).toList().equals(List.of(names)),
            "expected " + List.of(names) + " got " + entries);
    }

    private static double value(String name) {
        return MolangPhysicsRuntime.getVariable("v." + name, 0);
    }

    private static void check(boolean passed, String reason) {
        if (!passed) throw new AssertionError(reason);
        checks++;
    }
}
