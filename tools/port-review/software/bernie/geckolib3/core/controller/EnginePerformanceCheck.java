package software.bernie.geckolib3.core.controller;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import org.apache.commons.lang3.tuple.Pair;
import org.joml.Quaternionf;

import net.minecraft.util.ResourceLocation;

import com.eliotlash.mclib.math.IValue;
import com.fox.ysmu.api.model.event.RegisterModelLocatorEvent;
import com.fox.ysmu.client.animation.controller.OpenYsmAnimationControllerRegistry;
import com.fox.ysmu.client.animation.molang.MolangEventCatalog;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.model.locator.FirstPersonLocator;
import com.fox.ysmu.client.model.locator.PlayerLocator;
import com.fox.ysmu.client.model.locator.ProjectileLocator;
import com.fox.ysmu.client.model.locator.VehicleLocator;

import software.bernie.geckolib3.core.builder.AnimationBuilder;
import com.fox.ysmu.client.render.PlayerPoses;
import com.fox.ysmu.client.render.PlayerPoses.Source;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.RiderPose;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.core.ConstantValue;
import software.bernie.geckolib3.core.IAnimatable;
import software.bernie.geckolib3.core.IAnimatableModel;
import software.bernie.geckolib3.core.PlayState;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.builder.ILoopType;
import software.bernie.geckolib3.core.easing.EasingType;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.core.keyframe.AnimationPoint;
import software.bernie.geckolib3.core.keyframe.AnimationPointQueue;
import software.bernie.geckolib3.core.keyframe.BoneAnimation;
import software.bernie.geckolib3.core.keyframe.BoneAnimationQueue;
import software.bernie.geckolib3.core.keyframe.KeyFrame;
import software.bernie.geckolib3.core.keyframe.VectorKeyFrameList;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.manager.AnimationFactory;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.processor.AnimationProcessor;
import software.bernie.geckolib3.core.processor.IBone;
import software.bernie.geckolib3.core.snapshot.BoneSnapshot;
import software.bernie.geckolib3.core.util.MathUtil;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.util.TessellatorBufferKeep;

/** Drives real concurrent engine players; also runs unchanged against the captured pre-edit class. */
public final class EnginePerformanceCheck {
    private static int passed;
    private static volatile double sink;

    public static void main(String[] args) throws Exception { run(); }

    public static void run() throws Exception {
        physicsChecks();
        locatorAndScriptChecks();
        playbackChecks();
        hybridHandoff();
        processorQueueOrder();
        processorSnapshotOwnership();
        batchCapacity();
        processorBenchmark();
        try (Fixture fixture = new Fixture()) {
            rotationParity(fixture.controller);
            channelParity(fixture.controller);
            for (int frame = 0; frame < 60; frame++) {
                fixture.process();
                check(fixture.controller.getActiveBoneAnimationQueues().size() == fixture.bones.size(),
                    "duplicate children emit each bone once");
                int index = 0;
                for (BoneAnimationQueue queue : fixture.controller.getActiveBoneAnimationQueues()) {
                    check(queue.bone.getName().equals("bone" + index++), "first-seen bone order retained");
                    check(Math.abs(queue.positionXQueue.peek().animationEndValue - 3) < 1e-6,
                        "weighted child positions summed without stale values");
                    check(Math.abs(queue.scaleXQueue.peek().animationEndValue - 3) < 1e-6,
                        "weighted child scales multiplied without stale values");
                }
                fixture.consume();
            }
            fixture.entries = List.of(new AnimationController.ConcurrentAnimation("a", false),
                new AnimationController.ConcurrentAnimation("b", false));
            fixture.process();
            for (BoneAnimationQueue queue : fixture.controller.getActiveBoneAnimationQueues())
                check(queue.positionXQueue.isEmpty() && queue.scaleXQueue.isEmpty(), "disabled children contribute no pose");
            fixture.consume();
            fixture.entries = List.of(new AnimationController.ConcurrentAnimation("a", true),
                new AnimationController.ConcurrentAnimation("b", true));
            fixture.process(); fixture.consume();
            for (int i = 0; i < 1200; i++) { fixture.process(); fixture.consume(); }
            long[] nanos = new long[5], allocated = new long[5];
            var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
            long id = Thread.currentThread().threadId();
            for (int trial = 0; trial < 5; trial++) {
                long bytes = bean.getThreadAllocatedBytes(id), start = System.nanoTime();
                for (int i = 0; i < 600; i++) { fixture.process(); fixture.consume(); }
                nanos[trial] = System.nanoTime() - start;
                allocated[trial] = bean.getThreadAllocatedBytes(id) - bytes;
            }
            Arrays.sort(nanos); Arrays.sort(allocated);
            Method rotation = AnimationController.class.getDeclaredMethod("blendRotation", double[].class,
                BoneSnapshot.class, BoneSnapshot.class, double.class);
            System.out.printf(Locale.ROOT, "ENGINE_BENCH variant=%s bones=%d children=2 ms_frame=%.6f bytes_frame=%.1f source=%s%n",
                Modifier.isStatic(rotation.getModifiers()) ? "baseline" : "optimized", fixture.bones.size(),
                nanos[2] / 600e6, allocated[2] / 600d,
                AnimationController.class.getProtectionDomain().getCodeSource().getLocation());
        }
        System.out.println("ENGINE_PERFORMANCE_RESULT pass=" + passed + " fail=0");
    }

    private static void rotationParity(AnimationController<?> controller) throws Exception {
        Method blend = AnimationController.class.getDeclaredMethod("blendRotation", double[].class,
            BoneSnapshot.class, BoneSnapshot.class, double.class);
        blend.setAccessible(true);
        Random random = new Random(913); GeoBone bone = new GeoBone(); bone.name = "rotation";
        BoneSnapshot from = new BoneSnapshot(bone), initial = new BoneSnapshot(bone);
        for (int i = 0; i < 10000; i++) {
            from.rotationValueX = random.nextFloat() * 100 - 50;
            from.rotationValueY = random.nextFloat() * 100 - 50;
            from.rotationValueZ = random.nextFloat() * 100 - 50;
            initial.rotationValueX = random.nextFloat() * 8 - 4;
            initial.rotationValueY = random.nextFloat() * 8 - 4;
            initial.rotationValueZ = random.nextFloat() * 8 - 4;
            double progress = i % 3 == 0 ? 0 : i % 3 == 1 ? 1 : random.nextDouble();
            double[] expected = {random.nextDouble() * 20 - 10, random.nextDouble() * 20 - 10, random.nextDouble() * 20 - 10};
            double[] actual = expected.clone();
            oldBlend(expected, from, initial, progress);
            blend.invoke(controller, actual, from, initial, progress);
            for (int axis = 0; axis < 3; axis++) check(Double.doubleToRawLongBits(actual[axis])
                == Double.doubleToRawLongBits(expected[axis]), "quaternion raw-bit parity including scratch reuse");
        }
    }

    private static void oldBlend(double[] target, BoneSnapshot from, BoneSnapshot initial, double progress) {
        Quaternionf a = new Quaternionf().rotateZYX(from.rotationValueZ, from.rotationValueY, from.rotationValueX);
        Quaternionf b = new Quaternionf().rotateZYX((float) target[2] + initial.rotationValueZ,
            (float) target[1] + initial.rotationValueY, (float) target[0] + initial.rotationValueX);
        a.nlerp(b, (float) progress, b);
        target[0] = Math.atan2(b.y * b.z + b.w * b.x, 0.5 - b.x * b.x - b.y * b.y) - initial.rotationValueX;
        target[1] = Math.asin(Math.max(-1, Math.min(1, -2 * (b.x * b.z - b.w * b.y)))) - initial.rotationValueY;
        target[2] = Math.atan2(b.x * b.y + b.w * b.z, 0.5 - b.y * b.y - b.z * b.z) - initial.rotationValueZ;
    }

    private static void channelParity(AnimationController<?> controller) throws Exception {
        Method fold = AnimationController.class.getDeclaredMethod("foldChannel", double[].class,
            AnimationPointQueue.class, AnimationPointQueue.class, AnimationPointQueue.class,
            double.class, boolean.class, boolean.class, AnimationController.class);
        fold.setAccessible(true);
        for (EasingType easing : new EasingType[] {EasingType.Linear, EasingType.Catmullrom, EasingType.CUSTOM})
        for (int mask = 0; mask < 8; mask++) for (boolean applies : new boolean[] {true, false})
        for (boolean scale : new boolean[] {true, false}) for (double weight : new double[] {0, .5, 1, -1}) {
            controller.easingType = easing; controller.customEasingMethod = x -> x * x;
            AnimationPointQueue[] queues = {new AnimationPointQueue(), new AnimationPointQueue(), new AnimationPointQueue()};
            double[] actual = {scale ? 1 : 0, scale ? 1 : 0, scale ? 1 : 0, 0};
            double[] expected = actual.clone();
            for (int axis = 0; axis < 3; axis++) if ((mask & (1 << axis)) != 0) {
                AnimationPoint p = AnimationPoint.obtain(null, .3, 1, axis - 2, axis + 2);
                if (mask == 7 && applies) {
                    double value = MathUtil.lerpValues(p, easing, controller.customEasingMethod);
                    expected[axis] = scale ? expected[axis] * (1 + (value - 1) * weight) : expected[axis] + value * weight;
                    expected[3] = 1;
                }
                queues[axis].add(p);
            }
            fold.invoke(null, actual, queues[0], queues[1], queues[2], weight, scale, applies, controller);
            check(Arrays.equals(actual, expected), "channel fold parity");
            for (AnimationPointQueue queue : queues) check(queue.isEmpty(), "even incomplete triples drain");
        }
        controller.easingType = EasingType.Linear; controller.customEasingMethod = null;
    }

    private static void physicsChecks() {
        AnimationData manager = new AnimationData();
        ResourceLocation model = new ResourceLocation("ysmu", "physics");
        var session = manager.bindPlayerSession(model);
        var world = session.physics(RenderContext.NONE.withImmutable(true), false);
        var inventory = session.physics(RenderContext.inventoryPass(), false);
        check(world != inventory, "separate inventory history");
        check(world == session.physics(RenderContext.inventoryPass(), true), "preview owns its main history");
        check(world == session.physics(RenderContext.SHADOW, false), "shadow history");
        check(world == session.physics(RenderContext.paperDollPass(), false), "paper doll history");
        check(world == session.physics(RenderContext.firstPersonPass(), false), "first-person history");
        world.update(1);
        check(world.sample(0, 42, true, 1, 1, 1) == 0, "empty key");
        check(world.sample(1, 4, true, 2, 1, 1) == 4, "first call returns input");
        world.update(11);
        check(world.sample(1, 8, false, 2, 1, 1) == 1, "same key shares first equation");
        world.update(11);
        world.update(10);
        check(world.sample(1, 8, true, 2, 1, 1) == 1, "repeated and stale samples");
        world.update(21);
        check(world.sample(1, 8, true, 2, 1, 1) == 2.75F, "integration uses previous arguments");
        check(inventory.sample(1, 7, true, 1, 1, 1) == 7, "inventory starts independently");
        check(world.sample(2, 3, false, 0, 1, 1) == 3, "second order initial input");
        world.update(22);
        check(world.sample(2, 3, false, 0, 1, 1) == 0, "zero frequency does not advance");
        world.sample(3, 1, false, 1, 0, 1);
        world.update(23);
        check(world.sample(3, 1, false, 1, 0, 1) == 0, "second order first velocity step");
        world.update(24);
        check(Math.abs(world.sample(3, 1, false, 1, 0, 1) - Math.PI * Math.PI / 100) < 1e-6,
            "second order displacement");
        check(manager.bindPlayerSession(model) == session, "stable installation");
        manager.bindPlayerSession(new ResourceLocation("ysmu", "other"));
        check(manager.bindPlayerSession(model).physics(RenderContext.SHADOW, false) != world, "reinstallation");
        manager.bindAnimationFile(model);
        AnimationData.releaseAnimationFile(model);
        check(manager.playerSession(model) == null, "release retires physics and reset request");
        manager.dispose();
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); passed++; }

    private static void locatorAndScriptChecks() {
        List<RegisterModelLocatorEvent> registrations = new ArrayList<>();
        PlayerLocator.init(event -> {
            registrations.add(event);
            check(event.register("Tail") == event.register("Tail"), "duplicate registration");
        });
        FirstPersonLocator.init(registrations::add);
        ProjectileLocator.init(registrations::add);
        VehicleLocator.init(registrations::add);
        check(registrations.size() == 4, "four locator domains");
        try {
            registrations.get(0).register("Late");
            throw new AssertionError("registration after freeze");
        } catch (IllegalStateException expected) {
            check(true, "frozen");
        }
        GeoModel model = new GeoModel();
        for (String name : List.of("Tail2", "PassengerLocator2", "PassengerLocator01", "PassengerLocator",
            "PassengerLocator2147483648")) {
            GeoBone bone = new GeoBone();
            bone.name = name;
            model.topLevelBones.add(bone);
        }
        var tail = PlayerLocator.get().getByBoneName("Tail2");
        model.bindLocators(PlayerLocator.get());
        check(model.locatorGroup(tail).size() == 1, "extension locator");
        model.bindLocators(VehicleLocator.get());
        check(model.locatorGroup(tail).isEmpty(), "locator domain isolation");
        check(model.passengerBone(0) == model.topLevelBones.get(3)
            && model.passengerBone(1) == model.topLevelBones.get(1)
            && model.passengerBone(2) == null && model.passengerBone(-1) == null, "canonical seat names");
        // PassengerLocatorIntegrationTest.java:30-64. The captured matrix must outlive the shared pose.
        GeoBone root = new GeoBone();
        GeoBone seat = model.passengerBone(0);
        GeoBone glow = new GeoBone();
        glow.setModelRendererName("ysmGlowHalo");
        check(glow.getRenderGlow() == 15, "prefix supplies initial light");
        glow.setRenderGlow(-1);
        check(glow.getRenderGlow() == -1, "prefix allows explicit ambient light");
        glow.resetRenderState();
        check(glow.getRenderGlow() == 15, "new scope restores prefix");
        glow.setModelRendererName("ysmglowHalo");
        check(glow.getRenderGlow() == -1, "prefix is case sensitive");
        glow.setModelRendererName("head.ysmGlow");
        glow.resetRenderState();
        check(glow.getRenderGlow() == -1, "only an initial prefix glows");
        check(PlayerPoses.select(RenderContext.firstPersonPass(), true, true, true) == null, "arm excluded");
        for (boolean local : new boolean[] { true, false }) {
            for (boolean extra : new boolean[] { true, false }) {
                for (boolean shadow : new boolean[] { true, false }) {
                    check(PlayerPoses.select(RenderContext.NONE, local, extra, shadow) == Source.WORLD, "world");
                    check(PlayerPoses.select(RenderContext.inventoryPass(), local, extra, shadow) == Source.INVENTORY,
                        "inventory");
                    check(PlayerPoses.select(RenderContext.paperDollPass(), local, extra, shadow)
                        == (extra ? Source.PAPER_DOLL : Source.WORLD), "paper doll");
                    check(PlayerPoses.select(RenderContext.SHADOW, local, extra, shadow)
                        == (shadow && local ? Source.SHADOW : Source.WORLD), "shadow");
                }
            }
        }
        var poses = new PlayerPoses();
        var slots = poses.slots(null, model, new ResourceLocation("ysmu", "first"));
        var worldHead = new PlayerPoses.Head(1, 2);
        var dollHead = new PlayerPoses.Head(-1, -2);
        slots.publish(Source.WORLD, worldHead);
        seat.setRenderGlow(9);
        seat.setRenderTransparency(11);
        seat.setRenderColor(1, 2, 255);
        seat.setHidden(false, true);
        seat.setCubesHidden(true);
        seat.setPivotX(23);
        seat.setRotationY(1.5f);
        slots.publish(Source.PAPER_DOLL, dollHead);
        slots.publish(Source.INVENTORY, dollHead);
        check(slots.reuse(Source.INVENTORY) == null, "inventory always resamples");
        check(slots.reuse(Source.WORLD) == worldHead && seat.getRenderGlow() == -1 && !seat.childBonesAreHiddenToo()
            && !seat.cubesAreHidden() && seat.getPivotX() == 0 && seat.getRotationY() == 0, "restore world");
        check(slots.reuse(Source.PAPER_DOLL) == dollHead && seat.getRenderColor() == 0xff0201 && seat.getRenderGlow() == 9
            && seat.getRenderTransparency() == 11 && seat.childBonesAreHiddenToo() && seat.cubesAreHidden()
            && seat.getRotationY() == 1.5f && seat.getPivotX() == 23, "restore complete doll");
        slots.reuse(Source.WORLD);
        check(poses.slots(null, model, new ResourceLocation("ysmu", "second")).reuse(Source.WORLD) == null,
            "texture change retires outputs");
        poses.clear();
        check(slots.reuse(Source.WORLD) == null, "frame released");
        seat.parent = root;
        root.setPositionY(8);
        root.setScaleY(2);
        seat.setPivotY(16);
        seat.setScaleY(.5f);
        var original = RiderPose.capture(seat, 180, 0);
        check(original.m31() == 2.5f && original.m11() == 1, "seat pivot and inherited scale");
        root.setPositionY(16);
        root.setCubesHidden(true);
        check(RiderPose.capture(seat, 180, -.5).m31() == 2.5f, "seat offset and hidden parent cubes");
        root.setHidden(false, true);
        check(RiderPose.capture(seat, 0, 0) == null, "hidden subtree");
        root.setHidden(false);
        seat.setHidden(true);
        check(RiderPose.capture(seat, 0, 0) == null, "hidden seat");
        seat.setHidden(false);
        root.setScaleY(0);
        check(RiderPose.capture(seat, 0, 0) == null, "collapsed subtree");
        root.setScaleY(1);
        seat.setPositionX(16);
        var turned = RiderPose.capture(seat, 90, 0);
        check(Math.abs(turned.m32() - 1) < 1e-5 && Math.abs(turned.m00() - 1) < 1e-5,
            "seat translation follows yaw without rotating passenger twice");
        check(original.m31() == 2.5f && original.m11() == 1, "detached seat");
        check("fp_ctrl_arm_ctrl_misc".equals(MolangEventCatalog.normalizeSuffix("FP.Arm_ctrl_Misc")), "arm alias");
        check("player.parallel_ctrl_fast".equals(MolangEventCatalog.controllerName("player_ctrl_parallel_ctrl_fast")),
            "embedded separator");
        ResourceLocation id = new ResourceLocation("ysmu", "test/main");
        MolangScriptRegistry.register(id, Map.of(), Map.of(), Map.of("pre_main_abc", "return 3;"));
        check(OpenYsmAnimationControllerRegistry.slotExtraControllers(id).size() == 1, "script-only controller");
        MolangScriptRegistry.clear();
        check(OpenYsmAnimationControllerRegistry.slotExtraControllers(id).isEmpty(), "script reload");
    }

    private static void hybridHandoff() {
        try (Fixture f = new Fixture()) {
            int[] calls = { 0 };
            var controller = new AnimationController<Entity>(f.entity, "player.main", 0, event -> {
                calls[0]++;
                if (event.animationTick == 0) {
                    event.getController().setConcurrentAnimations("entry", f.entries, BlendTransition.linear(0), 0);
                } else {
                    event.getController().clearConcurrentAnimations();
                    event.getController().setAnimation(new AnimationBuilder().addAnimation("a"));
                }
                return PlayState.CONTINUE;
            });
            f.event.setController(controller);
            for (int tick = 0; tick <= 2; tick++) {
                f.event.animationTick = tick;
                controller.process(tick, f.event, f.bones, f.snapshots, f.parser, true);
                check(calls[0] == tick + 1, "hybrid handoff evaluates the predicate once per frame");
            }
            controller.releaseAnimationResources();
        }
    }

    private static void playbackChecks() {
        try (Fixture f = new Fixture()) {
            PlayState[] decision = { PlayState.CONTINUE };
            AnimationController<Entity> coded = new AnimationController<>(f.entity, "player.main", 2, event -> {
                if (decision[0] == PlayState.CONTINUE) event.getController().setAnimation(
                    new AnimationBuilder().addAnimation("a", ILoopType.EDefaultLoopTypes.LOOP));
                return decision[0];
            });
            f.event.setController(coded);
            for (int tick = 0; tick <= 6; tick++) {
                decision[0] = tick == 3 ? PlayState.PAUSE : tick == 5 ? PlayState.STOP : PlayState.CONTINUE;
                f.event.animationTick = tick;
                PlaybackCapture capture = new PlaybackCapture();
                f.event.setPlaybackCapture(capture);
                if (tick == 1) {
                    // Detach while the two-tick transition is live, as on a fast catalog reload.
                    coded.releaseBoneReferences(f.bones);
                    f.snapshots.values().forEach(pair -> pair.getRight().rotationValueX = .375f);
                }
                coded.process(tick, f.event, f.bones, f.snapshots, f.parser, true);
                if (tick == 1) {
                    var queues = coded.getActiveBoneAnimationQueues();
                    check(queues.size() == f.bones.size()
                        && queues.get(0).rotationXQueue.getFirst().animationStartValue == .375f,
                        "rebind transition from the current pose after geometry release");
                }
                var sample = capture.samples().get(0);
                if (tick == 0 || tick == 6) check(sample.phase() == PlaybackCapture.Phase.BEGINNING_TRANSITION,
                    "entry and same-clip restart");
                if (tick < 5) check(sample.blendWeight() == 0.5f && coded.weightedScale(3) == 2,
                    "coded weight and scale");
                if (tick == 1) check(coded.rotationWeight() == 1 && coded.positionWeight() == .75f,
                    "entry rotates toward weighted target and ramps position");
                if (tick == 2) check(coded.rotationWeight() == .5f && coded.positionWeight() == .5f,
                    "running rotation and position weight");
                if (tick == 3) check(coded.getActiveBoneAnimationQueues().isEmpty() && coded.getSyncTick() == 1,
                    "silent pause advances without pose");
                if (tick == 4) check(sample.clipSeconds() == 0.1f && !coded.getActiveBoneAnimationQueues().isEmpty(),
                    "resume at current time");
                if (tick == 5) check(coded.hasCurrentAnimationFinished() && sample.clipSeconds() == null
                    && sample.transitionSeconds() == 0, "explicit stop completion");
            }
            f.event.animationTick = 8.25;
            f.event.setPlaybackCapture(new PlaybackCapture());
            coded.process(8.25, f.event, f.bones, f.snapshots, f.parser, true);
            check(f.event.playback().samples().get(0).clipSeconds() == .0125f, "transition preserves fraction");
            f.event.animationTick = 28;
            coded.process(28, f.event, f.bones, f.snapshots, f.parser, true);
            check(coded.getSyncTick() == 20 && !coded.hasCurrentAnimationFinished(), "loop endpoint sampled");
            f.event.animationTick = 28.25;
            coded.process(28.25, f.event, f.bones, f.snapshots, f.parser, true);
            check(coded.getSyncTick() == .25 && coded.hasCurrentAnimationFinished(), "loop wrap fraction");
            coded.releaseAnimationResources();
            f.event.setPlaybackCapture(new PlaybackCapture());
            f.model.animations.get("a").animationLength = 0.05;
            f.process();
            f.consume();
            f.process();
            check(f.controller.animationsFinished(false) && !f.controller.animationsFinished(true),
                "mixed layer completion");
            check(f.event.playback().samples().size() == 4 && f.event.playback().samples().get(1).layer() == 1,
                "capture in layer order");
            f.entries = List.of(new AnimationController.ConcurrentAnimation("a", false),
                new AnimationController.ConcurrentAnimation("b", false));
            f.process();
            check(f.controller.animationsFinished(false) && f.controller.animationsFinished(true), "empty selection");
        }
    }

    /** Exercise the processor itself. Fixture.consume() only observes the controller's output. */
    private static void processorQueueOrder() {
        try (Fixture f = new Fixture()) {
            var processor = new AnimationProcessor<Entity>(f.model);
            var writes = new ArrayList<String>();
            var expected = new ArrayList<>(f.bones.keySet());
            for (String name : expected) {
                var bone = new GeoBone() {
                    @Override
                    public void setPositionX(float value) {
                        super.setPositionX(value);
                        writes.add(getName());
                    }
                };
                bone.name = name;
                processor.registerModelRenderer(bone);
            }
            var data = f.entity.factory.getOrCreateAnimationData(1);
            var empty = new AnimationController<>(f.entity, "empty", 0, e -> PlayState.STOP);
            data.addAnimationController(empty);
            data.addAnimationController(f.controller);
            for (int tick = 0; tick < 3; tick++) {
                writes.clear();
                f.event.animationTick = tick;
                processor.tickAnimation(f.entity, 1, tick, f.event, f.parser, true);
                check(empty.getActiveBoneAnimationQueues().isEmpty(), "stopped controller produces no queues");
                check(writes.equals(expected), "each bone written once in first-seen order after an empty controller");
                var active = f.controller.getActiveBoneAnimationQueues();
                check(active.size() == expected.size(), "processor preserves the controller's active list");
                for (int i = 0; i < active.size(); i++) {
                    var q = active.get(i);
                    check(q.bone.getName().equals(expected.get(i)) && q.activeThisTick
                        && q.rotationXQueue.isEmpty() && q.positionXQueue.isEmpty() && q.scaleXQueue.isEmpty(),
                        "processor consumes points without retiring the active queue");
                    check(Math.abs(q.bone.getPositionX() - 3) < 1e-6 && Math.abs(q.bone.getScaleX() - 3) < 1e-6,
                        "concurrent child positions and scales reach the bone");
                }
            }
            f.entity.factory.dispose(1);
        }
    }

    private static void processorSnapshotOwnership() {
        try (Fixture f = new Fixture()) {
            var processor = new AnimationProcessor<Entity>(f.model);
            GeoBone first = new GeoBone(), last = new GeoBone(), late = new GeoBone();
            first.name = last.name = "duplicate";
            late.name = "late";
            processor.registerModelRenderer(first);
            processor.registerModelRenderer(last);
            var one = f.entity.factory.getOrCreateAnimationData(1);
            var two = f.entity.factory.getOrCreateAnimationData(2);
            processor.tickAnimation(f.entity, 1, 1, f.event, f.parser, true);
            var original = one.getBoneSnapshotCollection().get(first.name);
            check(original.getLeft() == first && processor.getBoneByNameMap().get(first.name) == last,
                "duplicate names retain first snapshot and last controller bone");
            processor.registerModelRenderer(late);
            processor.tickAnimation(f.entity, 2, 2, f.event, f.parser, true);
            check(two.getBoneSnapshotCollection().containsKey(late.name)
                && two.getBoneSnapshotCollection().get(first.name).getRight() != original.getRight(),
                "new bone and separate entity snapshot on shared geometry");
            one.clearSnapshotCache();
            processor.tickAnimation(f.entity, 1, 3, f.event, f.parser, true);
            check(one.getBoneSnapshotCollection().get(first.name).getRight() != original.getRight()
                && one.getBoneSnapshotCollection().containsKey(late.name), "rebind after snapshot reset");
            f.entity.factory.dispose(1);
            f.entity.factory.dispose(2);
        }
    }

    private static void batchCapacity() {
        for (int stride : new int[] { 8, 14, 18, 24 }) {
            int faces = 0, probes = 0;
            for (int i = 0; i < 16000; i++) {
                int index = faces * 4 * stride;
                if (TessellatorBufferKeep.shouldProbe(faces)) {
                    probes++;
                    if (TessellatorBufferKeep.nearlyFull(index)) {
                        faces = 0;
                        index = 0;
                    }
                }
                if (stride == 8 && TessellatorBufferKeep.nearlyFull(index))
                    throw new AssertionError("vanilla flush was delayed");
                if (index + 4 * stride + 32 >= TessellatorBufferKeep.SHRINK_THRESHOLD)
                    throw new AssertionError("growth guard reached at stride " + stride);
                faces++;
            }
            check(probes < 280, "bounded capacity probes, stride " + stride);
        }
    }

    /** Exercise the full processor including idle bones and the per-frame Molang bindings. */
    private static void processorBenchmark() {
        try (Fixture f = new Fixture()) {
            var processor = new AnimationProcessor<Entity>(f.model);
            for (IBone bone : f.bones.values()) processor.registerModelRenderer(bone);
            for (int i = 0; i < 416; i++) {
                GeoBone bone = new GeoBone();
                bone.name = "idle" + i;
                processor.registerModelRenderer(bone);
            }
            var data = f.entity.factory.getOrCreateAnimationData(1);
            data.addAnimationController(f.controller);
            for (int i = 0; i < 48; i++)
                data.addAnimationController(new AnimationController<>(f.entity, "empty" + i, 0, e -> PlayState.STOP));
            long[] times = new long[7];
            int frame = 0;
            for (int trial = -3; trial < times.length; trial++) {
                long start = System.nanoTime();
                for (int i = 0; i < 1000; i++) {
                    f.event.animationTick = ++frame;
                    processor.tickAnimation(f.entity, 1, frame, f.event, f.parser, true);
                }
                if (trial >= 0) times[trial] = System.nanoTime() - start;
            }
            Arrays.sort(times);
            System.out.printf(Locale.ROOT, "PROCESSOR_BENCH bones=512 active=96 stopped=48 us_frame=%.3f%n",
                times[3] / 1e6);
            check(data.getBoneSnapshotCollection().size() == 512 && f.controller.getActiveBoneAnimationQueues().size() == 96,
                "benchmark processed complete pose");
            f.entity.factory.dispose(1);
        }
    }

    private static final class Entity implements IAnimatable {
        final AnimationFactory factory = new AnimationFactory(this);
        public void registerControllers(AnimationData data) {}
        public AnimationFactory getFactory() { return factory; }
    }
    private static final class Model implements IAnimatableModel<Entity> {
        final Map<String, Animation> animations = new HashMap<>();
        public void setLivingAnimations(Entity e, Integer id, AnimationEvent event) {}
        public AnimationProcessor getAnimationProcessor() { return null; }
        public Animation getAnimation(String name, IAnimatable e) { return animations.get(name); }
        public void setMolangQueries(IAnimatable e, double tick) {}
    }
    private static final class Fixture implements AutoCloseable {
        final Entity entity = new Entity(); final Model model = new Model();
        final AnimationController.ModelFetcher<Entity> fetcher = a -> model;
        final Map<String, IBone> bones = new LinkedHashMap<>();
        final HashMap<String, Pair<IBone, BoneSnapshot>> snapshots = new HashMap<>();
        final MolangParser parser = new MolangParser();
        final AnimationEvent<Entity> event = new AnimationEvent<>(entity, 0, 0, 0, false, new ArrayList<>());
        List<AnimationController.ConcurrentAnimation> entries = List.of(new AnimationController.ConcurrentAnimation("a", true),
            new AnimationController.ConcurrentAnimation("b", true));
        final AnimationController<Entity> controller;
        double tick;
        Fixture() {
            for (int i = 0; i < 96; i++) {
                GeoBone bone = new GeoBone(); bone.name = "bone" + i; bone.saveInitialSnapshot();
                bones.put(bone.name, bone); snapshots.put(bone.name, Pair.of(bone, new BoneSnapshot(bone)));
            }
            animation("a", 2, 2); animation("b", 4, 3);
            AnimationController.addModelFetcher(fetcher);
            controller = new AnimationController<>(entity, "perf", 0, e -> {
                e.getController().setConcurrentAnimations("stable", entries, BlendTransition.linear(0), e.animationTick);
                return PlayState.CONTINUE;
            });
        }
        void animation(String name, double position, double scale) {
            Animation a = new Animation(); a.animationName = name; a.animationLength = 20d;
            a.loop = ILoopType.EDefaultLoopTypes.LOOP; a.blendWeight = "0.5"; a.boneAnimations = new ArrayList<>();
            for (String bone : bones.keySet()) {
                BoneAnimation b = new BoneAnimation(); b.boneName = bone;
                b.rotationKeyFrames = new VectorKeyFrameList<>(frames(.1), frames(.2), frames(.3));
                b.positionKeyFrames = new VectorKeyFrameList<>(frames(position), frames(0), frames(0));
                b.scaleKeyFrames = new VectorKeyFrameList<>(frames(scale), frames(1), frames(1));
                a.boneAnimations.add(b);
            }
            model.animations.put(name, a);
        }
        List<KeyFrame<IValue>> frames(double value) {
            return new ArrayList<>(List.of(new KeyFrame<>(20d, new ConstantValue(value), new ConstantValue(value))));
        }
        void process() {
            event.animationTick = tick; event.setController(controller);
            controller.process(tick, event, bones, snapshots, parser, true); tick += .1;
        }
        void consume() {
            for (BoneAnimationQueue q : controller.getActiveBoneAnimationQueues()) {
                drain(q.rotationXQueue); drain(q.rotationYQueue); drain(q.rotationZQueue);
                drain(q.positionXQueue); drain(q.positionYQueue); drain(q.positionZQueue);
                drain(q.scaleXQueue); drain(q.scaleYQueue); drain(q.scaleZQueue);
            }
        }
        void drain(AnimationPointQueue queue) { AnimationPoint p; while ((p = queue.poll()) != null) {sink = p.animationEndValue; p.recycle();} }
        public void close() { controller.releaseAnimationResources(); AnimationController.removeModelFetcher(fetcher); }
    }
}
