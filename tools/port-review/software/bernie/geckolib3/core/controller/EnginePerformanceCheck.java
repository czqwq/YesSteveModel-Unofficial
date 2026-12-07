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

import com.eliotlash.mclib.math.IValue;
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

/** Drives real concurrent engine players; also runs unchanged against the captured pre-edit class. */
public final class EnginePerformanceCheck {
    private static int passed;
    private static volatile double sink;

    public static void main(String[] args) throws Exception { run(); }

    public static void run() throws Exception {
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

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); passed++; }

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
