/*
 * Copyright (c) 2020.
 * Author: Bernie G. (Gecko)
 */
// TODO AnimationController 尚未检查完
package software.bernie.geckolib3.core.controller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.apache.commons.lang3.tuple.Pair;
import org.joml.Quaternionf;

import com.eliotlash.mclib.math.IValue;
import com.fox.ysmu.api.molang.MolangInputs;
import com.fox.ysmu.client.animation.AnimationExecutionTrace.Event;
import com.fox.ysmu.client.entity.CustomGuiPlayerEntity;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.client.gui.overlay.DebugAnimationScreen;

import software.bernie.geckolib3.core.AnimationState;
import software.bernie.geckolib3.core.IAnimatable;
import software.bernie.geckolib3.core.IAnimatableModel;
import software.bernie.geckolib3.core.PlayState;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.builder.AnimationBuilder;
import software.bernie.geckolib3.core.builder.ILoopType;
import software.bernie.geckolib3.core.builder.ILoopType.EDefaultLoopTypes;
import software.bernie.geckolib3.core.builder.RawAnimation;
import software.bernie.geckolib3.core.easing.EasingManager;
import software.bernie.geckolib3.core.easing.EasingType;
import software.bernie.geckolib3.core.event.CustomInstructionKeyframeEvent;
import software.bernie.geckolib3.core.event.ParticleKeyFrameEvent;
import software.bernie.geckolib3.core.event.SoundKeyframeEvent;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.core.keyframe.AnimationPoint;
import software.bernie.geckolib3.core.keyframe.AnimationPointQueue;
import software.bernie.geckolib3.core.keyframe.BoneAnimation;
import software.bernie.geckolib3.core.keyframe.BoneAnimationQueue;
import software.bernie.geckolib3.core.keyframe.EventKeyFrame;
import software.bernie.geckolib3.core.keyframe.KeyFrame;
import software.bernie.geckolib3.core.keyframe.KeyFrameLocation;
import software.bernie.geckolib3.core.keyframe.ParticleEventKeyFrame;
import software.bernie.geckolib3.core.keyframe.VectorKeyFrameList;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.MolangActionPermission;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.expressions.MolangExpression;
import software.bernie.geckolib3.core.processor.IBone;
import software.bernie.geckolib3.core.snapshot.BoneSnapshot;
import software.bernie.geckolib3.core.util.Axis;
import software.bernie.geckolib3.core.util.MathUtil;
import software.bernie.geckolib3.model.provider.IAnimatableModelProvider;

/**
 * The type Animation controller.
 *
 * @param <T> the type parameter
 */
public class AnimationController<T extends IAnimatable> {

    static List<ModelFetcher<?>> modelFetchers = new ArrayList<>();
    /**
     * "Could not load animation" notices, once per animation name.
     * <p>
     * The host installs a model's animation set lazily and (since the animation graph is built on its loader thread)
     * may answer "not installed" for a few frames after a model is first drawn; during that window a controller whose
     * selected clip is not in the built-in default file would print the same line every frame. Whether a name is
     * missing is a property of the model, not of the frame, so reporting it once per name is the information the line
     * actually carries - and it keeps a genuinely missing name visible instead of burying it in repetition.
     */
    private static final Set<String> MISSING_ANIMATION_REPORTED = ConcurrentHashMap.newKeySet();

    /** Reports a missing animation name once per process; see {@link #MISSING_ANIMATION_REPORTED}. */
    private static void reportMissingAnimation(String animationName) {
        if (MISSING_ANIMATION_REPORTED.add(animationName)) {
            System.out.printf("Could not load animation: %s. Is it missing?%n", animationName);
        }
    }

    /**
     * The Entity.
     */
    protected T animatable;
    /**
     * The animation predicate, is tested in every process call (i.e. every frame)
     */
    protected IAnimationPredicate<T> animationPredicate;

    /**
     * The name of the animation controller
     */
    private final String name;

    // ControllerExecutionState.java:8-17 and AnimationExecutionState.java:7-15. Opaque identities allow
    // providers to compare positions without handing out a mutable controller.
    private static final class InputTarget implements MolangInputs.Target {
    }

    private final InputTarget controllerTarget = new InputTarget();
    private final InputTarget playbackOwnerToken = new InputTarget();
    private java.util.function.Consumer<Object> playbackStopped = token -> {};
    private boolean emitting = true;
    private boolean beginningHold;
    private boolean bedrockPlayer;
    private double endingStarted = Double.NaN;
    private String concurrentHierarchy;
    private float clipWeight = 1;
    private float positionWeight = 1;

    // CodedAnimationController.java:238-317. Rotation blends toward the weighted target.
    // Position ramps from weight 1, while scale has no beginning transition.
    public float rotationWeight() {
        return concurrentMode || animationState == AnimationState.Transitioning ? 1 : clipWeight;
    }

    public float positionWeight() {
        return concurrentMode ? 1 : positionWeight;
    }

    public float weightedScale(float value) {
        return concurrentMode || clipWeight == 1 ? value : 1 + (value - 1) * clipWeight;
    }

    private float evaluateWeight(MolangParser parser) {
        if (currentAnimation.blendWeight == null) return 1;
        try {
            MolangExpression expression = currentAnimation.blendWeightExpression(parser);
            return expression == null ? 0 : (float) expression.get();
        } catch (Exception ignored) {
            return 0;
        }
    }

    private final Map<String, double[][]> endingOffsets = new HashMap<>();

    public Object getPlaybackOwnerToken() {
        return playbackOwnerToken;
    }

    public MolangInputs.Controller controllerInput() {
        return new MolangInputs.Controller(controllerTarget, animationsFinished(true), animationsFinished(false));
    }

    public MolangInputs.Animation animationInput() {
        return currentAnimation == null || concurrentMode ? null
            : new MolangInputs.Animation(playbackOwnerToken, (float) (getSyncTick() / 20));
    }

    public boolean allowsEmitting() {
        return emitting;
    }

    public void registerPlaybackStoppedListener(java.util.function.Consumer<Object> listener) {
        playbackStopped = listener == null ? token -> {} : listener;
    }

    private void stopPlaybackScope() {
        playbackStopped.accept(playbackOwnerToken);
    }

    private final List<ConcurrentPlayer<T>> concurrentPlayers = new ArrayList<>();
    private boolean concurrentMode;
    private Object concurrentStateKey;
    private double lastConcurrentPredicateTick = Double.NaN;
    private double concurrentStartTick;
    private BlendTransition concurrentTransition = BlendTransition.linear(0);
    private BlendTransition authoredCodedTransition;

    /** HybridAnimationController:73: only authored builtin handover overrides the coded player's curve. */
    public void setAuthoredCodedTransition(BlendTransition transition) {
        authoredCodedTransition = transition;
        if (transition != null) transitionLengthTicks = transition.length();
    }

    private final HashMap<String, BoneSnapshot> concurrentSnapshots = new HashMap<>();

    /**
     * Reused per-frame accumulators for {@link #processConcurrent}: bone name → per-channel sums. They used to be a
     * fresh {@code HashMap} plus a fresh {@code double[3][4]} per bone per child per frame; the arrays are reset
     * instead of reallocated. Keys are model bone names, so the map is bounded by the model.
     */
    private final HashMap<String, FoldedBone> concurrentFolded = new HashMap<>();
    /** Bone names touched by the current {@link #processConcurrent} call, in first-seen order (emission order). */
    private final ArrayList<String> concurrentFoldedOrder = new ArrayList<>();

    /** Controller-owned scratch, matching upstream BedrockAnimationController.java:433-475 active blend queues. */
    private static final class FoldedBone {

        final double[][] values = newConcurrentAccumulator();
        boolean active;
    }

    private final Quaternionf blendFrom = new Quaternionf();
    private final Quaternionf blendTo = new Quaternionf();
    /** Scratch per-channel fold result, reused for every queue in {@link #processConcurrent}. */
    private final double[][] concurrentRaw = newConcurrentAccumulator();
    /** Scratch child event, rebuilt only when the pass' event shape changes; see {@link #processConcurrent}. */
    private AnimationEvent<T> concurrentChildEvent;

    /**
     * The animation file the playing {@link #currentAnimation} was last resolved against; see
     * {@link #refreshCurrentAnimation}. {@code null} means "not resolved yet, or the model cannot name its file".
     */
    private Object resolvedAnimationLocation;
    /** The object the last successful resolution produced; see {@link #refreshCurrentAnimation}. */
    private Animation resolvedAnimation;

    /**
     * The loop type being played, or {@code null} while nothing plays; see {@link #currentLoopType()}.
     *
     * <p>
     * Upstream keeps this as per-playback state on the player ({@code currentLoopType}) instead of on the definition:
     * {@code tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/geckolib3/core/controller/AnimationPlayer.java:83,461}.
     */
    private ILoopType currentLoopType;
    /** The playing animation {@link #currentLoopType} describes; see {@link #currentLoopType()}. */
    private Animation currentLoopTypeAnimation;
    /** The play request {@link #currentLoopType} was derived from; see {@link #currentLoopType()}. */
    private AnimationBuilder currentLoopTypeRequest;

    /** Authored entry descriptors contain activation, not a sequential playlist. */
    public static final class ConcurrentAnimation {

        public final String name;
        public final boolean applies;

        public ConcurrentAnimation(String name, boolean applies) {
            this.name = name;
            this.applies = applies;
        }
    }

    /**
     * 并发子控制器，以及它要解析的 clip 名和"上一次解析时模型给出的答案"；见 {@link #retryConcurrentAnimation}。
     *
     * <p>
     * 上游的池化播放器由状态机每次状态变化重新发请求
     * （{@code tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/geckolib3/core/controller/BedrockAnimationController.java:315-340}），
     * 并且 {@code process} 每次开头都重试一个"不稳定"的请求（{@code AnimationPlayer#retryAnimation}，
     * {@code .../geckolib3/core/controller/AnimationPlayer.java:181,599-602}）。是否不稳定由解析结果自己回答：
     * {@code setAnimation} 把 {@code resolution.cacheable()} 存进 {@code stableRequest}（{@code :154}），
     * 而"上一次解析是缺席"会把它重新置为不稳定（{@code invalidateAnimationSource}，{@code :593-597}），
     * 所以解析失败的请求每帧都会被重新发起。这个类只保存重试所需的两个字段，没有宿主可见的新状态。
     */
    private static final class ConcurrentPlayer<A extends IAnimatable> {

        final AnimationController<A> controller;
        /** 该子控制器要解析的 clip 名（{@link #setConcurrentAnimations} 的条目名）。 */
        final String animationName;
        /** 上一次解析该名字时模型的动画文件答案，见 {@link #animationFileLocation}；可为 null。 */
        Object resolvedLocation;
        /** 模型不能命名动画文件（答案恒为 null）时剩下的重试次数；见 {@link #retryConcurrentAnimation}。 */
        int unnamedRetriesLeft = CONCURRENT_UNNAMED_RETRIES;
        boolean applies = true;

        ConcurrentPlayer(AnimationController<A> controller, String animationName) {
            this.controller = controller;
            this.animationName = animationName;
        }
    }

    /**
     * 模型不能命名动画文件时，一个并发子控制器最多重试解析多少次。
     * <p>
     * 能命名文件的模型（{@link IAnimatableModelProvider}）按答案变化重试，没有次数上限；不能命名的模型没有可
     * 比对的东西，只能在有界窗口里重试，之后回到修复前的"解析一次"行为。
     */
    private static final int CONCURRENT_UNNAMED_RETRIES = 100;

    public void setConcurrentAnimations(Object stateKey, List<ConcurrentAnimation> entries, BlendTransition transition,
        double absoluteTick) {
        setConcurrentAnimations(stateKey, entries, transition, absoluteTick, null);
    }

    public void setConcurrentAnimations(Object stateKey, List<ConcurrentAnimation> entries, BlendTransition transition,
        double absoluteTick, String hierarchy) {
        concurrentHierarchy = hierarchy;
        boolean changed = !concurrentMode || !Objects.equals(stateKey, concurrentStateKey);
        concurrentMode = true;
        if (changed) {
            for (ConcurrentPlayer<T> holder : concurrentPlayers) holder.controller.releaseAnimationResources();
            concurrentPlayers.clear();
            stopPlaybackScope();
            concurrentStateKey = stateKey;
            concurrentStartTick = absoluteTick;
            concurrentTransition = transition;
            concurrentSnapshots.clear();
            // 这次创建里模型给出的动画文件答案（"这个 clip 名现在怎么解析"），与子控制器无关，问一次就够。
            // 它是 retryConcurrentAnimation 的基线：只有答案变了，这个名字才可能已经解析得出来。
            Object locationAtCreation = entries.isEmpty() ? null : animationFileLocation(getModel(animatable));
            for (ConcurrentAnimation entry : entries) {
                ConcurrentPlayer<T> holder = new ConcurrentPlayer<>(
                    new AnimationController<>(animatable, name, 0, event -> {
                        event.getController()
                            .useBedrockCompletionBoundary(true);
                        return PlayState.CONTINUE;
                    }),
                    entry.name);
                holder.resolvedLocation = locationAtCreation;
                holder.controller.bedrockPlayer = true;
                holder.controller.soundListener = soundListener;
                holder.controller.particleListener = particleListener;
                holder.controller.customInstructionListener = customInstructionListener;
                holder.controller.playbackStopped = playbackStopped;
                holder.controller.timelinePlaybackListener = timelinePlaybackListener;
                holder.controller.setAnimation(new AnimationBuilder().addAnimation(entry.name));
                if (holder.controller.currentAnimation == null && holder.controller.animationQueue.isEmpty()) {
                    // AnimationPlayer:481-498（resetToIdle）：解析缺席时留在 IDLE，并如实报告 finished=true。
                    holder.controller.currentAnimationFinished = true;
                }
                concurrentPlayers.add(holder);
            }
        }
        for (int i = 0; i < concurrentPlayers.size(); i++) concurrentPlayers.get(i).applies = entries.get(i).applies;
    }

    public boolean concurrentAnimationFinished(int index) {
        return index < concurrentPlayers.size()
            && concurrentPlayers.get(index).controller.hasCurrentAnimationFinished();
    }

    public double concurrentAnimationTick(int index) {
        return index < concurrentPlayers.size() ? concurrentPlayers.get(index).controller.getSyncTick() : 0;
    }

    public boolean concurrentAnimationApplies(int index) {
        return index < concurrentPlayers.size() && concurrentPlayers.get(index).applies;
    }

    public void clearConcurrentAnimations() {
        for (ConcurrentPlayer<T> holder : concurrentPlayers) holder.controller.releaseAnimationResources();
        concurrentPlayers.clear();
        concurrentMode = false;
        concurrentStateKey = null;
        lastConcurrentPredicateTick = Double.NaN;
        concurrentSnapshots.clear();
        // Drop the reused child event so an inactive controller does not keep the last pass' event data alive.
        concurrentChildEvent = null;
    }

    protected AnimationState animationState = AnimationState.Stopped;

    /**
     * How long it takes to transition between animations
     */
    public double transitionLengthTicks;

    /**
     * The sound listener is called every time a sound keyframe is encountered (i.e.
     * every frame)
     */
    private ISoundListener<T> soundListener;

    /**
     * The particle listener is called every time a particle keyframe is encountered
     * (i.e. every frame)
     */
    private IParticleListener<T> particleListener;

    /**
     * The custom instruction listener is called every time a custom instruction
     * keyframe is encountered (i.e. every frame)
     */
    private ICustomInstructionListener<T> customInstructionListener;
    public List emitters;
    public boolean isJustStarting = false;
    public int particleUpdatesPerSecond = 20;

    public static void addModelFetcher(ModelFetcher<?> fetcher) {
        modelFetchers.add(fetcher);
    }

    public static void removeModelFetcher(ModelFetcher<?> fetcher) {
        Objects.requireNonNull(fetcher);
        modelFetchers.remove(fetcher);
    }

    /**
     * An AnimationPredicate is run every render frame for ever AnimationController.
     * The "test" method is where you should change animations, stop animations,
     * restart, etc.
     */
    @FunctionalInterface
    public interface IAnimationPredicate<P extends IAnimatable> {

        /**
         * An AnimationPredicate is run every render frame for ever AnimationController.
         * The "test" method is where you should change animations, stop animations,
         * restart, etc.
         *
         * @return CONTINUE if the animation should continue, STOP if it should stop.
         */
        PlayState test(AnimationEvent<P> event);
    }

    /**
     * Sound Listeners are run when a sound keyframe is hit. You can either return
     * the SoundEvent and geckolib will play the sound for you, or return null and
     * handle the sounds yourself.
     */
    @FunctionalInterface
    public interface ISoundListener<A extends IAnimatable> {

        /**
         * Sound Listeners are run when a sound keyframe is hit. You can either return
         * the SoundEvent and geckolib will play the sound for you, or return null and
         * handle the sounds yourself.
         */
        void playSound(SoundKeyframeEvent<A> event);
    }

    /**
     * Particle Listeners are run when a sound keyframe is hit. You need to handle
     * the actual playing of the particle yourself.
     */
    @FunctionalInterface
    public interface IParticleListener<A extends IAnimatable> {

        /**
         * Particle Listeners are run when a sound keyframe is hit. You need to handle
         * the actual playing of the particle yourself.
         */
        void summonParticle(ParticleKeyFrameEvent<A> event);
    }

    /**
     * Custom instructions can be added in blockbench by enabling animation effects
     * in Animation - Animate Effects. You can then add custom instruction keyframes
     * and use them as timecodes/events to handle in code.
     */
    @FunctionalInterface
    public interface ICustomInstructionListener<A extends IAnimatable> {

        /**
         * Custom instructions can be added in blockbench by enabling animation effects
         * in Animation - Animate Effects. You can then add custom instruction keyframes
         * and use them as timecodes/events to handle in code.
         */
        void executeInstruction(CustomInstructionKeyframeEvent<A> event);
    }

    /**
     * YSMU: narrow per-controller playback clock probe.
     * <p>
     * Unlike {@link ICustomInstructionListener} (which is bound to GeckoLib's own
     * keyframe list and fires at GeckoLib's dispatch point), this listener is called
     * exactly once per running frame for the animation currently being evaluated,
     * <em>after</em> the time update (animationSpeed, {@code anim_time_update}, loop
     * wrap and HOLD clamp) and <em>before</em> bone evaluation. That is the only
     * point at which {@code tick} is the animation's final playback time for the
     * frame, which is what the YSMU timeline scheduler needs.
     * <p>
     * The listener receives the animation instance being evaluated, so a listener
     * that belongs to a different controller state (or to a controller that was
     * retired by a model switch) can ignore the callback by identity.
     */
    @FunctionalInterface
    public interface ITimelinePlaybackListener {

        /**
         * @param animation the animation instance whose playback position is
         *                  reported (identity, never null)
         * @param tick      the final playback tick of this frame
         * @param delta     exact forward distance since the previous report, in ticks
         * @param wrapped   true when the tick was wrapped by a loop this frame
         */
        void onTimelinePlayback(Animation animation, double tick, double delta, boolean wrapped);

        /** A listener that ignores every callback, used to retire a timeline. */
        ITimelinePlaybackListener NONE = new ITimelinePlaybackListener() {

            @Override
            public void onTimelinePlayback(Animation animation, double tick, double delta, boolean wrapped) {
                // intentionally empty
            }
        };
    }

    private final HashMap<String, BoneAnimationQueue> boneAnimationQueues = new HashMap<>();
    private final List<BoneAnimationQueue> activeBoneAnimationQueues = new ArrayList<>();
    // YSMU perf: Pre-built bone name → IBone map — populated once per process() call,
    // reused by both the transition and running branches to avoid a second
    // HashMap build and to enable lazy BoneAnimationQueue creation.
    private Map<String, IBone> boneNameToBone = new HashMap<>();
    // YSMU: legacy coded `parallel` 片段的旋转与低优先级层相加；作者 Bedrock 状态机仍覆盖。
    // （"这个混合仅会混合旋转，不会混合位移和缩放"；OpenYSM 对 parallel 注册 deprecatedMode=true，
    // 走 `vector3f.add(value)`）。由 CustomPlayerEntity 在注册 parallel 族控制器时打开，
    // AnimationProcessor 通过 isAdditiveRotation 查询当前活动分支，决定累加还是覆盖。
    // 注意 pre_parallel 族**不是**叠加语义（它优先级最低、被主动画覆盖），不要一起打开。
    private boolean additiveRotation;
    // YSMU: tickOffset for animation frame time tracking
    public double tickOffset;
    // YSMU: the final playback tick of the frame currently being processed
    // (animationSpeed applied, anim_time_update resolved, loop wrapped, HOLD
    // clamped). It is assigned inside processCurrentAnimation() AFTER the time
    // update and BEFORE bone evaluation, which is the first point where it is the
    // value GeckoLib is actually about to evaluate the bones with.
    private double syncTick;
    // YSMU: the exact forward distance the playback clock travelled since the
    // previous report, measured in the same tick units as syncTick. It is the
    // position's own advance, except across a loop wrap where the position restarts
    // and the raw elapsed playback time is used instead; a seek/restart is reported
    // as delta 0 with a new position.
    private double syncDelta;
    // YSMU: the raw adjusted tick of the previous report, used only to detect a loop
    // wrap and to re-anchor; -1 means "re-anchor on the next report".
    private double lastSyncActualTick = -1.0d;
    // YSMU: whether processCurrentAnimation() emitted a playback report this frame.
    // The re-anchor below must key off "no report happened", not off a comparison with
    // the raw process() tick — since a loop wrap moves tickOffset, the adjusted tick and
    // the raw seek tick differ for every later frame, which used to re-anchor them all
    // (delta 0 forever, i.e. the timeline froze after the first loop).
    private boolean syncReportedThisFrame;
    // YSMU: listener notified once per frame from processCurrentAnimation() after
    // the time update and before bone evaluation; the YSMU timeline scheduler uses
    // it to dispatch on the real playback clock.
    private ITimelinePlaybackListener timelinePlaybackListener;
    public Queue<Animation> animationQueue = new LinkedList<>();
    public Animation currentAnimation;
    // Upstream AnimationPlayer:75,205-219,428: at least one real playback completed,
    // including LOOP/HOLD. Host conditions must not reconstruct another clock.
    private boolean currentAnimationFinished = true;
    private boolean bedrockCompletionBoundary;

    /** Opt-in for authored Bedrock controllers; legacy sequential controllers retain their >= boundary. */
    public void useBedrockCompletionBoundary(boolean enabled) {
        bedrockCompletionBoundary = enabled;
    }

    public boolean hasCurrentAnimationFinished() {
        return animationsFinished(true);
    }

    /** BedrockAnimationController.java:292-306. Only applying layers count. Both queries accept empty. */
    public boolean animationsFinished(boolean all) {
        if (!concurrentMode) return currentAnimationFinished;
        boolean selected = false;
        for (ConcurrentPlayer<T> holder : concurrentPlayers) {
            if (!holder.applies) continue;
            selected = true;
            if (holder.controller.currentAnimationFinished != all) return !all;
        }
        return all || !selected;
    }

    public AnimationBuilder currentAnimationBuilder = new AnimationBuilder();
    public boolean shouldResetTick = false;
    private final HashMap<String, BoneSnapshot> boneSnapshots = new HashMap<>();
    // YSMU: justStopped/justStartedTransition — fix PLAY_ONCE restart detection
    private boolean justStopped = false;
    protected boolean justStartedTransition = false;
    public Function<Double, Double> customEasingMethod;
    // YSMU: needsAnimationReload — signals rebuild when same builder is re-submitted
    protected boolean needsAnimationReload = false;
    // YSMU: animationSpeed — external control for pause/freeze (used by animation preview screen)
    public double animationSpeed = 1D;
    // YSMU: anim_time_update — Bedrock 风格逐动画自定义时间推进
    /** 上一次计算出的动画时间（tick）；-1 = 未初始化（新动画/重启时重置）。 */
    private double lastAnimTimeTick = -1;
    /** 计算 anim_time_update 时的动画实例（动画切换时重置 lastAnimTimeTick）。 */
    private Animation lastAnimTimeAnimation;
    /** 上一帧 actualTick（用于计算 query.delta_time）。 */
    private double lastActualTick = -1;
    /** anim_time_update 表达式解析缓存（按表达式文本，全局共享）。 */
    private static final ConcurrentHashMap<String, MolangExpression> ANIM_TIME_UPDATE_CACHE = new ConcurrentHashMap<>();

    /**
     * 清理 anim_time_update 表达式解析缓存（模型重载/资源清空时调用），
     * 避免模型反复重载后按表达式文本累积的解析结果无限增长。
     */
    public static void clearAnimTimeUpdateCache() {
        ANIM_TIME_UPDATE_CACHE.clear();
    }

    private final Set<EventKeyFrame<?>> executedKeyFrames = new HashSet<>();

    /**
     * This method sets the current animation with an animation builder. You can run
     * this method every frame, if you pass in the same animation builder every
     * time, it won't restart. Additionally, it smoothly transitions between
     * animation states.
     */
    public void setAnimation(AnimationBuilder builder) {
        if (concurrentMode) clearConcurrentAnimations();
        // YSMU: Handle same-builder resubmission — restart PLAY_ONCE when Stopped,
        // or restart LOOP when currentAnimation was lost (e.g. after cache clear).
        if (builder != null && !builder.getRawAnimationList()
            .isEmpty()) {
            String animName = builder.getRawAnimationList()
                .get(0).animationName;
            boolean animChanged = !builder.getRawAnimationList()
                .equals(this.currentAnimationBuilder.getRawAnimationList());
            if (builder.getRawAnimationList()
                .equals(this.currentAnimationBuilder.getRawAnimationList()) && !this.needsAnimationReload) {
                // Only re-arm the reload while Stopped (replay) or Running with a lost
                // animation. During an in-flight Transitioning the transition branch
                // will dequeue the queued animation itself; re-arming here would make
                // every same-builder setAnimation call restart the transition forever.
                // Upstream AnimationPlayer.java:139-153: unchanged stable requests preserve even finished playback.
                // Explicit indicateReload/markNeedsReload still restarts a same-name swing or use request.
                if (animationState == AnimationState.Stopped && !currentAnimationFinished
                    || (animationState != AnimationState.Transitioning && builder.getRawAnimationList()
                        .get(
                            builder.getRawAnimationList()
                                .size() - 1).loopType
                        == ILoopType.EDefaultLoopTypes.LOOP && currentAnimation == null)) {
                    needsAnimationReload = true;
                }
            }
        }
        // END YSMU
        IAnimatableModel<T> model = getModel(this.animatable);
        if (model != null) {
            if (builder == null || builder.getRawAnimationList()
                .size() == 0) {
                animationState = AnimationState.Stopped;
                // YSMU: the playback clock stopped; the next running report re-anchors.
                this.lastSyncActualTick = -1.0d;
            } else if (!builder.getRawAnimationList()
                .equals(currentAnimationBuilder.getRawAnimationList()) || needsAnimationReload) {
                    AtomicBoolean encounteredError = new AtomicBoolean(false);
                    // Convert the list of animation names to the actual list, keeping track of the
                    // loop boolean along the way
                    LinkedList<Animation> animations = builder.getRawAnimationList()
                        .stream()
                        .map((rawAnimation) -> {
                            Animation animation = model.getAnimation(rawAnimation.animationName, animatable);
                            // YSMU: Fallback removed — scanning ALL files in GeckoLibCache
                            // leaks per-model custom animations (e.g. another model's attack_1)
                            // into unrelated models, causing bone name mismatches.
                            // Each model must provide its own animations; the default
                            // model's animations are injected by YSMU's AnimationManager
                            // before calling setAnimation.
                            if (animation == null) {
                                reportMissingAnimation(rawAnimation.animationName);
                                encounteredError.set(true);
                            }
                            // The play call's loop type is kept as playback state, never written onto the definition
                            // (upstream AnimationPlayer.java:139-165,461) - see currentLoopType(). The host shares the
                            // built-in default's Animation instances across models, so writing one here changed the
                            // clip for every model that inherits it.
                            return animation;
                        })
                        .collect(Collectors.toCollection(LinkedList::new));

                    if (encounteredError.get()) {
                        return;
                    } else {
                        animationQueue = animations;
                    }
                    stopPlaybackScope();
                    currentAnimationBuilder = builder;

                    // Always clear stale currentAnimation when a new animation is queued,
                    // so that process() can dequeue it. Without this, a Running
                    // controller (e.g. playing "idle") keeps the old currentAnimation
                    // when setAnimation queues the next animation, and the Transitioning
                    // branch skips dequeuing because tick != 0, leaving the new
                    // animation stuck in the queue forever.
                    // The one-frame delay before the new animation starts is handled
                    // by the Transitioning→Running transition check in process() which
                    // polls from the queue when currentAnimation is null.
                    this.currentAnimation = null;
                    this.currentAnimationFinished = false;
                    this.endingStarted = Double.NaN;
                    this.endingOffsets.clear();
                    resetEventKeyFrames();

                    // Reset the adjusted tick to 0 on next animation process call
                    shouldResetTick = true;
                    this.animationState = AnimationState.Transitioning;
                    justStartedTransition = true;
                    needsAnimationReload = false;
                    // YSMU: a fresh animation starts its own clock; re-anchor the
                    // playback report so the first frame reports delta 0.
                    this.lastSyncActualTick = -1.0d;
                }
        }
    }

    public boolean setAnimationPreservingTick(AnimationBuilder builder, double absoluteTick, double elapsedTick) {
        IAnimatableModel<T> model = getModel(this.animatable);
        if (model == null || builder == null
            || builder.getRawAnimationList()
                .isEmpty()) {
            return false;
        }
        AtomicBoolean encounteredError = new AtomicBoolean(false);
        LinkedList<Animation> animations = builder.getRawAnimationList()
            .stream()
            .map((rawAnimation) -> {
                Animation animation = model.getAnimation(rawAnimation.animationName, animatable);
                // Cross-model fallback removed — see setAnimation() for rationale.
                if (animation == null) {
                    reportMissingAnimation(rawAnimation.animationName);
                    encounteredError.set(true);
                }
                // As in setAnimation(): the requested loop type stays playback state, see currentLoopType().
                return animation;
            })
            .collect(Collectors.toCollection(LinkedList::new));
        if (encounteredError.get() || animations.isEmpty()) {
            return false;
        }
        // YSMU: remember what was playing and how far it actually got before this
        // swap. The incoming variant may only skip the sound keyframes the outgoing
        // animation really played (see carrySoundKeyFramesPassed).
        Animation outgoing = this.currentAnimation;
        double outgoingPosition = this.animationSpeed == 0.0D ? 0.0D
            : this.animationSpeed * Math.max(0.0D, absoluteTick - this.tickOffset);
        this.animationQueue = animations;
        this.currentAnimationBuilder = builder;
        this.currentAnimation = this.animationQueue.poll();
        tracePlayback(Event.PLAY, animationState.name());
        this.currentAnimationFinished = false;
        this.tickOffset = absoluteTick - Math.max(0.0D, elapsedTick);
        this.shouldResetTick = false;
        this.animationState = AnimationState.Running;
        this.justStartedTransition = false;
        this.justStopped = false;
        this.needsAnimationReload = false;
        // Do NOT call resetEventKeyFrames() here — this method preserves the
        // animation tick position when switching between conditional animation
        // variants within the same state (e.g. sword_attack_01 → sword_attack_run1
        // when the player starts/stops running while swinging). Resetting would
        // clear executedKeyFrames, causing sound keyframes at tick 0.0 to re-fire
        // even though the playback position is already past them. New Animation
        // objects create distinct EventKeyFrame instances, so old keyframes in the
        // set do not prevent new ones from executing at their appropriate ticks.
        // Those fresh instances are the remaining hole: the incoming variant's own
        // tick-0 sound keyframe is not in the set either, so it fires immediately
        // even though this swing already played its sound.
        carrySoundKeyFramesPassed(outgoing, outgoingPosition);
        // YSMU: the variant switch keeps the playback position but the listener must
        // re-anchor to the new animation instead of measuring a cross-animation jump
        // (the merged copy may have a different length, so a raw position delta would
        // look like a seek). The kept position is reported as the next anchor.
        this.lastSyncActualTick = -1.0d;
        return this.currentAnimation != null;
    }

    /**
     * YSMU: carries the "this sound already played" state across a preserved-tick
     * variant switch.
     * <p>
     * {@link #setAnimationPreservingTick} keeps the playback position when a
     * controller state swaps between its conditional animation entries — an attack
     * state moving from its standing entry to its walking or running entry
     * ({@code sword_idle_attack_01} → {@code sword_attack_run1}), all of which
     * author the swing sound at tick 0.0. The incoming animation owns fresh
     * {@code EventKeyFrame} instances, so nothing in {@code executedKeyFrames}
     * stops its tick-0 sound from firing again mid-swing.
     * <p>
     * Only sound keyframes the <em>outgoing</em> animation actually executed
     * behind the kept position are carried over. Two cases must not be suppressed:
     * the frame after a state entry, where the runtime re-enters this path because
     * its "active animation list" bookkeeping was not updated on the entry frame
     * (there the outgoing animation never got to run its keyframes), and a variant
     * whose predecessor had no sound at all (then the incoming sound has not been
     * heard yet and should play).
     */
    private void carrySoundKeyFramesPassed(Animation outgoing, double position) {
        if (this.currentAnimation == null || outgoing == null
            || position <= 0.0D
            || this.currentAnimation.soundKeyFrames == null
            || this.currentAnimation.soundKeyFrames.isEmpty()
            || outgoing.soundKeyFrames == null) {
            return;
        }
        boolean outgoingSoundPlayed = false;
        for (EventKeyFrame<String> soundKeyFrame : outgoing.soundKeyFrames) {
            if (soundKeyFrame.getStartTick() < position && this.executedKeyFrames.contains(soundKeyFrame)) {
                outgoingSoundPlayed = true;
                break;
            }
        }
        if (!outgoingSoundPlayed) {
            return;
        }
        for (EventKeyFrame<String> soundKeyFrame : this.currentAnimation.soundKeyFrames) {
            if (soundKeyFrame.getStartTick() < position) {
                this.executedKeyFrames.add(soundKeyFrame);
            }
        }
    }

    /**
     * By default Geckolib uses the easing types of every keyframe. If you want to
     * override that for an entire AnimationController, change this value.
     */
    public EasingType easingType = EasingType.NONE;

    /**
     * Instantiates a new Animation controller. Each animation controller can run
     * one animation at a time. You can have several animation controllers for each
     * entity, i.e. one animation to control the entity's size, one to control
     * movement, attacks, etc.
     *
     * @param animatable            The entity
     * @param name                  Name of the animation controller
     *                              (move_controller, size_controller,
     *                              attack_controller, etc.)
     * @param transitionLengthTicks How long it takes to transition between
     *                              animations (IN TICKS!!)
     */
    public AnimationController(T animatable, String name, float transitionLengthTicks,
        IAnimationPredicate<T> animationPredicate) {
        this.animatable = animatable;
        this.name = name;
        this.transitionLengthTicks = transitionLengthTicks;
        this.animationPredicate = animationPredicate;
        tickOffset = 0.0d;
    }

    /**
     * Instantiates a new Animation controller. Each animation controller can run
     * one animation at a time. You can have several animation controllers for each
     * entity, i.e. one animation to control the entity's size, one to control
     * movement, attacks, etc.
     *
     * @param animatable            The entity
     * @param name                  Name of the animation controller
     *                              (move_controller, size_controller,
     *                              attack_controller, etc.)
     * @param transitionLengthTicks How long it takes to transition between
     *                              animations (IN TICKS!!)
     * @param easingtype            The method of easing to use. The other
     *                              constructor defaults to no easing.
     */
    public AnimationController(T animatable, String name, float transitionLengthTicks, EasingType easingtype,
        IAnimationPredicate<T> animationPredicate) {
        this.animatable = animatable;
        this.name = name;
        this.transitionLengthTicks = transitionLengthTicks;
        this.easingType = easingtype;
        this.animationPredicate = animationPredicate;
        tickOffset = 0.0d;
    }

    /**
     * Instantiates a new Animation controller. Each animation controller can run
     * one animation at a time. You can have several animation controllers for each
     * entity, i.e. one animation to control the entity's size, one to control
     * movement, attacks, etc.
     *
     * @param animatable            The entity
     * @param name                  Name of the animation controller
     *                              (move_controller, size_controller,
     *                              attack_controller, etc.)
     * @param transitionLengthTicks How long it takes to transition between
     *                              animations (IN TICKS!!)
     * @param customEasingMethod    If you want to use an easing method that's not
     *                              included in the EasingType enum, pass your
     *                              method into here. The parameter that's passed in
     *                              will be a number between 0 and 1. Return a
     *                              number also within 0 and 1. Take a look at
     *                              {@link EasingManager}
     */
    public AnimationController(T animatable, String name, float transitionLengthTicks,
        Function<Double, Double> customEasingMethod, IAnimationPredicate<T> animationPredicate) {
        this.animatable = animatable;
        this.name = name;
        this.transitionLengthTicks = transitionLengthTicks;
        this.customEasingMethod = customEasingMethod;
        this.easingType = EasingType.CUSTOM;
        this.animationPredicate = animationPredicate;
        tickOffset = 0.0d;
    }

    /**
     * Gets the controller's name.
     *
     * @return the name
     */
    private void tracePlayback(Event event, String reason) {
        if (currentAnimation == null || !(animatable instanceof CustomPlayerEntity player)) return;
        var trace = DebugAnimationScreen.trace(player.getPlayer(), player instanceof CustomGuiPlayerEntity);
        event.record(trace, currentAnimation.animationName, reason);
    }

    public String getName() {
        return name;
    }

    /** YSMU: 见 {@link #additiveRotation}。由宿主在注册 `parallel` 族控制器时打开。 */
    public AnimationController<T> setAdditiveRotation(boolean additive) {
        this.additiveRotation = additive;
        return this;
    }

    /**
     * Upstream HybridAnimationController.java:30-36,112-113 delegates this to its active controller:
     * Bedrock uses IAnimationController.java:86-87 (false), while CodedAnimationController.java:221-223
     * enables the legacy parallel rotation addition only during RUNNING. The port's concurrent mode
     * is that Bedrock branch; adding its full pose to the coded main pose doubles authored leg rotations.
     */
    public boolean isAdditiveRotation() {
        return this.additiveRotation && !this.concurrentMode && this.animationState == AnimationState.Running;
    }

    /**
     * Gets the current animation. Can be null
     *
     * @return the current animation
     */

    public Animation getCurrentAnimation() {
        return currentAnimation;
    }

    /**
     * Returns the current state of this animation controller.
     */
    public AnimationState getAnimationState() {
        return animationState;
    }

    /**
     * Gets the current animation's bone animation queues.
     *
     * @return the bone animation queues
     */
    public HashMap<String, BoneAnimationQueue> getBoneAnimationQueues() {
        return boneAnimationQueues;
    }

    public List<BoneAnimationQueue> getActiveBoneAnimationQueues() {
        return activeBoneAnimationQueues;
    }

    /**
     * Registers a sound listener.
     */
    public void registerSoundListener(ISoundListener<T> soundListener) {
        this.soundListener = soundListener;
    }

    /**
     * Registers a particle listener.
     */
    public void registerParticleListener(IParticleListener<T> particleListener) {
        this.particleListener = particleListener;
    }

    /**
     * Registers a custom instruction listener.
     */
    public void registerCustomInstructionListener(ICustomInstructionListener<T> customInstructionListener) {
        this.customInstructionListener = customInstructionListener;
    }

    /**
     * Re-resolves the playing {@link #currentAnimation} against the model's animation file, but only when the file it
     * was last resolved against changed (or a new animation object was dequeued).
     *
     * <p>
     * <b>Upstream shape.</b> Upstream's {@code AnimationPlayer} holds its animation object and resolves a name only
     * when the playing animation changes ({@code AnimationPlayer#setAnimation}, {@code #loadNextAnim}). The vendored
     * GeckoLib 3 controller instead looks the playing animation's name up on <em>every</em> frame
     * ({@code AnimationController.process}). On this port that lookup walks the host's model selection
     * ({@code CustomPlayerModel#getAnimation} → {@code CustomPlayerEntity#getMainModel} / {@code ensureAnimations} /
     * {@code AnimationFile#getAnimation}) once per playing controller per frame, which a spark profile of the
     * stuttering ticks measured at ~2 % of the client thread. The result only has to change when either
     * <ul>
     * <li>the current animation object changed - the queue handed a new one, or {@code setAnimation} replaced it; or
     * <li>the animation file the model answers with changed - the host answers with the built-in default until a
     * parked payload's own animations are installed, and a model switch changes the answer as well.
     * </ul>
     * Both are detected here, and the frame path costs two identity/equality comparisons plus the model's cheap
     * "which file am I" answer ({@code getAnimationFileLocation}, which is a map membership test on the host side).
     * While the file says the name is unknown the old animation keeps playing, exactly as before.
     *
     * <p>
     * A model that cannot name its animation file ({@link IAnimatableModelProvider} not implemented → {@code null}
     * answer) keeps the previous uncached per-frame lookup, so the engine stays usable without that interface.
     *
     * <p>
     * <b>The loop type is re-derived per playback, never written onto a definition.</b> Which loop type is played is
     * decided by {@link #currentLoopType()} from two things that both belong to this side of the boundary: the play
     * request this controller was given, and the loop the resolved object was authored with. Nothing here assigns
     * {@link Animation#loop}. That matters because the loop of the animation being replaced belongs to the file that
     * animation came from, while the resolved object belongs to the file the animatable answers with now - two
     * different files whenever the answer changes (a model switch, or the host answering with the built-in default
     * while a newly selected model is still pending).
     *
     * <p>
     * Copying the replaced object's loop across was not cosmetic. The host's per-domain default fallback inserts the
     * <em>same</em> {@code Animation} instance into every model's file
     * ({@code ClientModelManager#registerAnimations}, the built-in default's clips are inherited by reference), so
     * writing the previous file's loop onto that instance changed the clip's loop for every model for the rest of the
     * session. Reported symptom: a {@code hold_mainhand:pickaxe} authored {@code hold_on_last_frame} (raise the tool,
     * then hold) started wrapping around and re-playing the raise every 2.5 s after a model switch - a model whose own
     * clip of the same name loops (e.g. 芙宁娜v3.14's {@code arm.animation.json} stub is {@code "loop": true}) had just
     * been played, and the switch resolved the name against the built-in default's file. Restarting the game restored
     * the authored loop, which is what made it look intermittent. Probe: {@code tmp/_probe/LoopCarryProbe.java}.
     */
    private void refreshCurrentAnimation(IAnimatableModel<T> model) {
        Animation current = this.currentAnimation;
        Object location = animationFileLocation(model);
        if (location != null && current == this.resolvedAnimation && location.equals(this.resolvedAnimationLocation)) {
            return;
        }
        Animation animation = model.getAnimation(current.animationName, this.animatable);
        // Cross-model fallback removed — see setAnimation() for rationale.
        if (animation != null) {
            // The resolved object is used as the file authored it: the loop type the controller plays is its own
            // state (currentLoopType()), so a re-resolve cannot write anything onto a definition shared between models.
            this.currentAnimation = animation;
        }
        // Remember the resolution even when the name is currently unknown: a missing name only becomes known once the
        // file answer changes (and a model switch also hands a different animation object through setAnimation).
        this.resolvedAnimation = this.currentAnimation;
        this.resolvedAnimationLocation = location;
    }

    /**
     * The loop type this controller's current playlist explicitly asks for, or {@code null} when it leaves the choice
     * to the animation file.
     *
     * <p>
     * This is upstream's {@code loopTypeOverride} argument of {@code AnimationPlayer#setAnimation(String, LoopType)}
     * ({@code AnimationPlayer.java:139}), read back from the play request the controller was given - the engine's
     * {@link AnimationBuilder} carries it per {@link RawAnimation}. The first playlist entry with that name is the one
     * that was resolved - the legacy controllers this matters for always pass a single-entry builder.
     */
    private ILoopType requestedLoopType(String animationName) {
        for (RawAnimation raw : this.currentAnimationBuilder.getRawAnimationList()) {
            if (raw.animationName != null && raw.animationName.equals(animationName)) {
                return raw.loopType;
            }
        }
        return null;
    }

    /**
     * The loop type played for {@link #currentAnimation}, or {@code null} while nothing plays.
     *
     * <p>
     * Upstream shape: the loop of the playing animation is playback state, and the definition is never touched.
     * {@code Animation.loop} is {@code final}
     * ({@code tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/geckolib3/core/builder/Animation.java:19}); a
     * play call stores {@code loopTypeOverride != null ? loopTypeOverride : animation.loop} in {@code nextAnim}
     * ({@code .../core/controller/AnimationPlayer.java:139-165}); {@code loadNextAnim} copies that first element into
     * {@code currentLoopType} ({@code :461}); {@code process} branches on {@code currentLoopType}
     * ({@code :195,240,249}).
     * This method is that state for the vendored controller: the controller's own request
     * ({@link #requestedLoopType}) wins, and the loop the file authored answers otherwise.
     *
     * <p>
     * <b>Why the two identities are cached.</b> Both inputs are replaced, never mutated: a play request always installs
     * a new {@link #currentAnimationBuilder} identity ({@code setAnimation} and {@code setAnimationPreservingTick} -
     * every caller, host or engine, builds a fresh builder), and a queue advance always installs a new
     * {@link #currentAnimation} identity. Those are exactly the two "re-resolve only when the inputs change" checks
     * {@link #refreshCurrentAnimation} makes for the animation object itself.
     */
    private ILoopType currentLoopType() {
        Animation current = this.currentAnimation;
        if (current == null) {
            this.currentLoopType = null;
            this.currentLoopTypeAnimation = null;
            this.currentLoopTypeRequest = null;
            return null;
        }
        if (current != this.currentLoopTypeAnimation || this.currentAnimationBuilder != this.currentLoopTypeRequest) {
            ILoopType requested = requestedLoopType(current.animationName);
            this.currentLoopTypeAnimation = current;
            this.currentLoopTypeRequest = this.currentAnimationBuilder;
            this.currentLoopType = requested != null ? requested : current.loop;
        }
        return this.currentLoopType;
    }

    /**
     * The animation file the model currently resolves animation names against, or {@code null} when it cannot say;
     * see {@link #refreshCurrentAnimation}.
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    private Object animationFileLocation(IAnimatableModel<T> model) {
        if (model instanceof IAnimatableModelProvider) {
            return ((IAnimatableModelProvider) model).getAnimationFileLocation(this.animatable);
        }
        return null;
    }

    /**
     * This method is called every frame in order to populate the animation point
     * queues, and process animation state logic.
     *
     * @param tick                   The current tick + partial tick
     * @param event                  The animation test event
     * @param boneByName             当前模型的"骨骼名 -> IBone"索引（由 AnimationProcessor 按模型
     *                               维护并整体换掉，控制器直接复用，不再每帧自己从骨骼表重建）
     * @param boneSnapshotCollection The bone snapshot collection
     */
    public void process(double tick, AnimationEvent<T> event, Map<String, IBone> boneByName,
        HashMap<String, Pair<IBone, BoneSnapshot>> boneSnapshotCollection, MolangParser parser,
        boolean crashWhenCantFindBone) {
        if (concurrentMode && boneNameToBone != boneByName) clearConcurrentAnimations();
        // HybridAnimationController.java:86-102 evaluates the coded branch once on ysm-builtin entry.
        // Our predicate can itself switch out of concurrent mode. Reuse its decision on this same call.
        PlayState concurrentResult = null;
        if (concurrentMode) {
            event.setController(this);
            concurrentResult = Double.compare(tick, lastConcurrentPredicateTick) == 0 ? PlayState.CONTINUE
                : testAnimationPredicate(event);
            lastConcurrentPredicateTick = tick;
            if (concurrentResult == PlayState.STOP) {
                clearConcurrentAnimations();
                stopPlaybackScope();
                discardPendingPoints();
                animationState = AnimationState.Stopped;
                return;
            }
            if (concurrentMode) {
                processConcurrent(tick, event, boneByName, boneSnapshotCollection, parser, crashWhenCantFindBone);
                return;
            }
        }
        parser.setValue("query.life_time", tick / 20);
        if (currentAnimation != null) {
            IAnimatableModel<T> model = getModel(this.animatable);
            if (model != null) {
                refreshCurrentAnimation(model);
            }
        }

        double actualTick = tick;
        boolean tickWasReset = false;
        double afterReset = adjustTick(tick);
        if (afterReset == 0.0D && tick != 0.0D) {
            tickWasReset = true;
        }
        tick = afterReset;
        // Transition period has ended, reset the tick and set the animation to running.
        // NOTE: this must compare the ADJUSTED tick (elapsed since the transition
        // started), not the raw `tick` argument. The raw value is a global seek
        // counter (manager.tick + renderPartialTicks) that is almost always
        // >= transitionLengthTicks after the first few ticks of play, so the old
        // pre-adjustTick check fired on the very first transition frame and flipped
        // straight to Running — the Transitioning blend branch never ran and no
        // transition was ever visible. adjustTick() resets tickOffset to the
        // current raw tick on the first transition frame (shouldResetTick=true)
        // and returns the elapsed time on later frames, which is exactly how long
        // the current transition has been running.
        if (animationState == AnimationState.Transitioning && tick >= transitionLengthTicks) {
            // AnimationPlayer.java:243-248 keeps the fractional overshoot on the first running frame.
            if (animationSpeed > 0) tickOffset += transitionLengthTicks / animationSpeed;
            animationState = AnimationState.Running;
            // Ensure currentAnimation is set from the queue if not already
            if (this.currentAnimation == null && this.animationQueue.size() != 0) {
                this.currentAnimation = this.animationQueue.poll();
                tracePlayback(Event.PLAY, animationState.name());
                this.currentAnimationFinished = false;
            }
        }
        if (animationState == AnimationState.Running) {
            tick = adjustTick(actualTick);
            // If the first adjustTick performed a reset (shouldResetTick was true),
            // the second adjustTick should not undo it — it returned the original
            // actualTick because shouldResetTick was already cleared. In that case,
            // honour the reset and keep tick at 0 so the animation starts from the
            // beginning (e.g. after a setAnimation triggered by a Stopped→Running
            // transition).
            if (tickWasReset) {
                tick = 0.0D;
            }
        }

        assert tick >= 0 : "GeckoLib: Tick was less than zero";

        // YSMU: `tick` here is still the predicate-time value. It is NOT the final
        // playback time for this frame — processCurrentAnimation() may replace it
        // from anim_time_update and/or wrap it for the loop / clamp it for HOLD.
        // The timeline scheduler must not read it from this point; the definitive
        // report is emitted inside processCurrentAnimation() below.
        // This tests the animation predicate
        PlayState playState = concurrentResult;
        if (playState == null) {
            ITimelinePlaybackListener previousTimelineListener = this.timelinePlaybackListener;
            this.timelinePlaybackListener = ITimelinePlaybackListener.NONE;
            this.bedrockCompletionBoundary = false;
            playState = this.testAnimationPredicate(event);
            if (bedrockPlayer && this.timelinePlaybackListener == ITimelinePlaybackListener.NONE)
                this.timelinePlaybackListener = previousTimelineListener;
        }
        if (concurrentMode) {
            lastConcurrentPredicateTick = actualTick;
            processConcurrent(actualTick, event, boneByName, boneSnapshotCollection, parser, crashWhenCantFindBone);
            return;
        }
        // Upstream AnimationPlayer.java:190-205 keeps an ended player idle until a new request/reload.
        // CONTINUE from SwingPredicate lets the tail finish; it must not revive that finished clip and
        // dispatch its already-drained timeline again (e.g. swing:sword's t=0 combo trigger).
        PlaybackCapture capture = event.playback();
        if (capture != null) capture.select(name, null, 0);
        if (playState == PlayState.STOP || (currentAnimation == null && animationQueue.isEmpty())
            || (animationState == AnimationState.Stopped && currentAnimationFinished && animationQueue.isEmpty())) {
            if (animationState != AnimationState.Stopped) {
                stopPlaybackScope();
                // CodedAnimationController.java:84-98. AnimationProcessor owns the return to bind
                // pose in this renderer. Report the interruption before releasing the queues.
                currentAnimationFinished = true;
                endingStarted = actualTick;
                animationQueue.clear();
                // Upstream CodedAnimationController.java:80-85 rearms an interrupted, active request.
                needsAnimationReload = true;
            }
            if (capture != null && currentAnimation != null
                && !Double.isNaN(endingStarted)
                && actualTick - endingStarted < AnimationData.DEFAULT_ENDING_TRANSITION_LENGTH) {
                capture.add(
                    currentAnimation.animationName,
                    PlaybackCapture.Phase.ENDING_TRANSITION,
                    (float) (actualTick - endingStarted),
                    actualTick == endingStarted ? null : clipWeight);
            }
            // The animation should transition to the model's initial state
            animationState = AnimationState.Stopped;
            justStopped = true;
            // YSMU: Clear bone animation queues when the controller stops.
            // Without this, stale queues from the last non-STOP frame persist
            // and their animation points continue to override bones set by
            // other controllers (e.g. cap_controller's "hover" pose lingers
            // after the hover ends, corrupting the main controller's preview
            // animation).
            // 只需要倒掉待消费的点：queue 对象本身留着下帧复用（见 createInitialQueues）。
            discardPendingPoints();
            // YSMU: no playback while stopped; the next running frame re-anchors.
            this.lastSyncActualTick = -1.0d;
            return;
        }

        // Defer queue creation until we know the controller is active (not STOP).
        // This saves 13%+ overhead for idle controllers that return STOP from
        // their predicate (e.g. OpenYSM slot controllers with no matching definition).
        createInitialQueues(boneByName);
        if (justStartedTransition && (shouldResetTick || justStopped)) {
            justStopped = false;
            tick = adjustTick(actualTick);
        } else if (currentAnimation == null && this.animationQueue.size() != 0) {
            this.shouldResetTick = true;
            this.animationState = AnimationState.Transitioning;
            justStartedTransition = true;
            needsAnimationReload = false;
            tick = adjustTick(actualTick);
        } else {
            if (animationState != AnimationState.Transitioning) {
                animationState = AnimationState.Running;
            }
        }

        // CodedAnimationController.java:98-102,184-190. Pause advances silently and contributes no pose.
        boolean paused = playState == PlayState.PAUSE;
        boolean previousEmitting = emitting;
        if (paused) emitting = false;
        try {
            advancePlayback(tick, actualTick, parser, crashWhenCantFindBone, boneSnapshotCollection);
            if (capture != null && currentAnimation != null) {
                if (animationState == AnimationState.Transitioning) {
                    capture.add(
                        currentAnimation.animationName,
                        PlaybackCapture.Phase.BEGINNING_TRANSITION,
                        (float) tick,
                        clipWeight);
                } else if (animationState == AnimationState.Stopped && !Double.isNaN(endingStarted)) {
                    capture.add(currentAnimation.animationName, PlaybackCapture.Phase.ENDING_TRANSITION, 0, clipWeight);
                } else if (animationState == AnimationState.Running) {
                    capture.add(
                        currentAnimation.animationName,
                        PlaybackCapture.Phase.RUNNING,
                        (float) getSyncTick(),
                        clipWeight);
                }
            }
        } finally {
            emitting = previousEmitting;
            if (paused) discardPendingPoints();
        }
    }

    private void advancePlayback(double tick, double actualTick, MolangParser parser, boolean crashWhenCantFindBone,
        HashMap<String, Pair<IBone, BoneSnapshot>> boneSnapshotCollection) {
        // Handle transitioning to a different animation (or just starting one)
        if (animationState == AnimationState.Transitioning) {
            // Just started transitioning, so set the current animation to the first one.
            // Only dequeue when currentAnimation is actually missing: on later frames
            // tick can legitimately be 0 (a leftover shouldResetTick from the previous
            // setAnimation call), and re-polling an already-consumed queue here would
            // null a valid currentAnimation. A nulled currentAnimation then re-arms
            // setAnimation's needsAnimationReload loop, trapping the controller in a
            // perpetual Transitioning (tick stuck below transitionLengthTicks) with
            // bones frozen at the transition-start pose — the "HUD model has no
            // walk/swing animation" bug seen with shaders + first person + FBO off.
            if ((tick == 0 || isJustStarting) && this.currentAnimation == null) {
                justStartedTransition = false;
                this.currentAnimation = animationQueue.poll();
                tracePlayback(Event.PLAY, animationState.name());
                resetEventKeyFrames();
                saveSnapshotsForAnimation(currentAnimation, boneSnapshotCollection);
            }
            if (currentAnimation != null) {
                setAnimTime(parser, 0);
                double transitionPointTick = authoredCodedTransition == null ? tick
                    : authoredCodedTransition.progress(tick) * transitionLengthTicks;
                clipWeight = bedrockPlayer ? 1 : evaluateWeight(parser);
                double progress = transitionLengthTicks > 0 ? transitionPointTick / transitionLengthTicks : 1;
                positionWeight = (float) (1 + (clipWeight - 1) * progress);
                // Reuse boneNameToBone map built by createInitialQueues instead
                // of building a second HashMap from modelRendererList.
                for (BoneAnimation boneAnimation : currentAnimation.boneAnimations) {
                    BoneAnimationQueue boneAnimationQueue = getOrCreateQueue(boneAnimation.boneName);
                    BoneSnapshot boneSnapshot = this.boneSnapshots.get(boneAnimation.boneName);
                    IBone first = this.boneNameToBone.get(boneAnimation.boneName);
                    if (first == null) {
                        if (crashWhenCantFindBone) {
                            throw new RuntimeException("Could not find bone: " + boneAnimation.boneName);
                        } else {
                            continue;
                        }
                    }
                    markActiveBoneAnimationQueue(boneAnimationQueue);
                    BoneSnapshot initialSnapshot = first.getInitialSnapshot();
                    assert boneSnapshot != null : "Bone snapshot was null";

                    VectorKeyFrameList<KeyFrame<IValue>> rotationKeyFrames = boneAnimation.rotationKeyFrames;
                    VectorKeyFrameList<KeyFrame<IValue>> positionKeyFrames = boneAnimation.positionKeyFrames;
                    VectorKeyFrameList<KeyFrame<IValue>> scaleKeyFrames = boneAnimation.scaleKeyFrames;

                    // Adding the initial positions of the upcoming animation, so the model
                    // transitions to the initial state of the new animation
                    if (!rotationKeyFrames.xKeyFrames.isEmpty()) {
                        AnimationPoint xPoint = getAnimationPointAtTick(rotationKeyFrames.xKeyFrames, 0, true, Axis.X);
                        AnimationPoint yPoint = getAnimationPointAtTick(rotationKeyFrames.yKeyFrames, 0, true, Axis.Y);
                        AnimationPoint zPoint = getAnimationPointAtTick(rotationKeyFrames.zKeyFrames, 0, true, Axis.Z);
                        boneAnimationQueue.rotationXQueue.add(
                            AnimationPoint.obtain(
                                null,
                                transitionPointTick,
                                transitionLengthTicks,
                                boneSnapshot.rotationValueX - initialSnapshot.rotationValueX,
                                xPoint.animationStartValue * clipWeight));
                        boneAnimationQueue.rotationYQueue.add(
                            AnimationPoint.obtain(
                                null,
                                transitionPointTick,
                                transitionLengthTicks,
                                boneSnapshot.rotationValueY - initialSnapshot.rotationValueY,
                                yPoint.animationStartValue * clipWeight));
                        boneAnimationQueue.rotationZQueue.add(
                            AnimationPoint.obtain(
                                null,
                                transitionPointTick,
                                transitionLengthTicks,
                                boneSnapshot.rotationValueZ - initialSnapshot.rotationValueZ,
                                zPoint.animationStartValue * clipWeight));
                        xPoint.recycle();
                        yPoint.recycle();
                        zPoint.recycle();
                    }

                    if (!positionKeyFrames.xKeyFrames.isEmpty()) {
                        AnimationPoint xPoint = getAnimationPointAtTick(positionKeyFrames.xKeyFrames, 0, false, Axis.X);
                        AnimationPoint yPoint = getAnimationPointAtTick(positionKeyFrames.yKeyFrames, 0, false, Axis.Y);
                        AnimationPoint zPoint = getAnimationPointAtTick(positionKeyFrames.zKeyFrames, 0, false, Axis.Z);
                        boneAnimationQueue.positionXQueue.add(
                            AnimationPoint.obtain(
                                null,
                                transitionPointTick,
                                transitionLengthTicks,
                                boneSnapshot.positionOffsetX,
                                xPoint.animationStartValue));
                        boneAnimationQueue.positionYQueue.add(
                            AnimationPoint.obtain(
                                null,
                                transitionPointTick,
                                transitionLengthTicks,
                                boneSnapshot.positionOffsetY,
                                yPoint.animationStartValue));
                        boneAnimationQueue.positionZQueue.add(
                            AnimationPoint.obtain(
                                null,
                                transitionPointTick,
                                transitionLengthTicks,
                                boneSnapshot.positionOffsetZ,
                                zPoint.animationStartValue));
                        xPoint.recycle();
                        yPoint.recycle();
                        zPoint.recycle();
                    }

                    if (!scaleKeyFrames.xKeyFrames.isEmpty()) {
                        AnimationPoint xPoint = getAnimationPointAtTick(scaleKeyFrames.xKeyFrames, 0, false, Axis.X);
                        AnimationPoint yPoint = getAnimationPointAtTick(scaleKeyFrames.yKeyFrames, 0, false, Axis.Y);
                        AnimationPoint zPoint = getAnimationPointAtTick(scaleKeyFrames.zKeyFrames, 0, false, Axis.Z);
                        boneAnimationQueue.scaleXQueue.add(
                            AnimationPoint.obtain(
                                null,
                                transitionLengthTicks,
                                transitionLengthTicks,
                                boneSnapshot.scaleValueX,
                                xPoint.animationStartValue));
                        boneAnimationQueue.scaleYQueue.add(
                            AnimationPoint.obtain(
                                null,
                                transitionLengthTicks,
                                transitionLengthTicks,
                                boneSnapshot.scaleValueY,
                                yPoint.animationStartValue));
                        boneAnimationQueue.scaleZQueue.add(
                            AnimationPoint.obtain(
                                null,
                                transitionLengthTicks,
                                transitionLengthTicks,
                                boneSnapshot.scaleValueZ,
                                zPoint.animationStartValue));
                        xPoint.recycle();
                        yPoint.recycle();
                        zPoint.recycle();
                    }
                }
            }
        } else if (getAnimationState() == AnimationState.Running) {
            // Actually run the animation
            processCurrentAnimation(tick, actualTick, parser, crashWhenCantFindBone);
        }
    }

    /**
     * 并发子控制器在上一次解析缺席后重新发起同一个请求；{@link #processConcurrent} 每帧、每个未解析的子控制器
     * 执行一次（在 {@code child.process} 之前，所以同一帧就能开始播放）。
     *
     * <p>
     * <b>为什么需要它。</b>{@link #setConcurrentAnimations} 只在状态变化时创建子控制器并 {@code setAnimation}
     * 一次；{@link #setAnimation} 在 clip 解析失败时提前返回（不发队列、不更新 {@code currentAnimationBuilder}），
     * 而 {@code process} 只在 {@code currentAnimation != null} 时刷新动画。于是宿主把模型动画 store 的安装推迟到
     * loader 线程（{@code ClientModelManager#ensureAnimations}）的那几帧里创建的子控制器会一直停在 IDLE，
     * {@code post_main} 不输出骨骼，可见结果就是包作者的待机/走路片段从未播放（站立 A-Pose、走路无动作，
     * 而 run 有编码主控制器的真片段兜底所以正常）。
     *
     * <p>
     * <b>上游形状。</b>{@code AnimationPlayer#process} 每次开头调 {@code retryAnimation()}
     * （{@code tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/geckolib3/core/controller/AnimationPlayer.java:181,599-602}）：
     * 请求被记在 {@code lastSetAnim}（{@code :139-153}），只有"稳定"的请求才不重试——稳定与否由解析结果给出
     * （{@code stableRequest = resolution.cacheable()}，{@code :154}），而一次缺席会让它变回不稳定
     * （{@code invalidateAnimationSource}，{@code :593-597}）。这里问的是同一件事的移植版：模型对"这个 clip 名
     * 怎么解析"的答案由它给出的动画文件决定（{@link #animationFileLocation}，宿主在模型自己的动画 store 安装前
     * 一律回答内置 default，装好后回答包自己的文件），所以答案变了才重试——答案没变时再问一次只会得到同一个
     * null，那正是上游"稳定请求不重试"的含义。不能命名文件的模型没有可比的答案，按
     * {@link #CONCURRENT_UNNAMED_RETRIES} 的有界次数重试。
     *
     * <p>
     * <b>失败时保持的契约。</b>仍解析不出来时子控制器保持 IDLE 且 {@code currentAnimationFinished = true}
     * （{@code AnimationPlayer.java:481-498} 的 {@code resetToIdle}），与创建时一致。
     */
    private void retryConcurrentAnimation(ConcurrentPlayer<T> holder) {
        AnimationController<T> child = holder.controller;
        if (child.currentAnimation != null || !child.animationQueue.isEmpty()) return;
        // 不能命名文件的模型重试窗口用尽后连模型都不问：getModel 对未注册的 animatable 每次都会打一行警告。
        if (holder.resolvedLocation == null && holder.unnamedRetriesLeft <= 0) return;
        IAnimatableModel<T> model = getModel(this.animatable);
        Object location = model == null ? null : animationFileLocation(model);
        if (location != null) {
            if (Objects.equals(location, holder.resolvedLocation)) return;
        } else {
            if (holder.unnamedRetriesLeft <= 0) return;
            holder.unnamedRetriesLeft--;
        }
        holder.resolvedLocation = location;
        child.setAnimation(new AnimationBuilder().addAnimation(holder.animationName));
        if (child.currentAnimation == null && child.animationQueue.isEmpty()) {
            // AnimationPlayer:481-498（resetToIdle）：仍未解析的条目留在 IDLE，并如实把"已结束"报给状态机。
            child.currentAnimationFinished = true;
        }
    }

    private void processConcurrent(double tick, AnimationEvent<T> event, Map<String, IBone> bones,
        HashMap<String, Pair<IBone, BoneSnapshot>> snapshots, MolangParser parser, boolean crash) {
        createInitialQueues(bones);
        if (concurrentSnapshots.isEmpty()) {
            snapshots.forEach((name, pair) -> concurrentSnapshots.put(name, new BoneSnapshot(pair.getRight())));
        }
        double elapsed = Math.max(0, tick - concurrentStartTick);
        boolean beginning = elapsed < concurrentTransition.length();
        double progress = beginning ? concurrentTransition.progress(elapsed) : 1;
        resetConcurrentFolded();
        // BedrockAnimationController.java:146-162 advances all layers before sampling their bone points.
        for (ConcurrentPlayer<T> holder : concurrentPlayers) {
            AnimationController<T> child = holder.controller;
            // 上一次解析缺席时，若模型"怎么解析这个名字"的答案已经变了，就在本帧的 process 之前重试。
            retryConcurrentAnimation(holder);
            child.emitting = holder.applies && !beginning;
            child.beginningHold = beginning;
            double speed = getAnimationSpeed();
            Animation speedAnimation = child.currentAnimation != null ? child.currentAnimation
                : child.animationQueue.peek();
            if (speedAnimation != null && speedAnimation.animSpeed != null) {
                parser.setValue("query.anim_time", child.getSyncTick() / 20d);
                // Parsed once per (animation, text) and cached on the animation: this used to be a full Molang
                // parse for every concurrent child on every frame. See Animation#parsedAnimSpeed.
                try {
                    MolangExpression speedExpression = speedAnimation.animSpeedExpression(parser);
                    speed = speedExpression == null ? 1 : speed * speedExpression.get();
                } catch (Exception ignored) {
                    speed = 1;
                }
            }
            child.setAnimationSpeed(speed);
            // Reused child event; a fresh one per child per frame was an allocation on the animation hot path.
            AnimationEvent<T> childEvent = concurrentChildEvent;
            if (childEvent == null || !sameEventShape(childEvent, event)) {
                childEvent = new AnimationEvent<>(
                    animatable,
                    event.getLimbSwing(),
                    event.getLimbSwingAmount(),
                    event.getPartialTick(),
                    event.isMoving(),
                    event.getExtraData());
                concurrentChildEvent = childEvent;
            }
            childEvent.animationTick = event.animationTick;
            // Each child used to get a fresh event, i.e. RenderContext.NONE; keep that (the children are engine
            // players, not a pass of their own).
            childEvent.setRenderContext(null);
            childEvent.setController(child);
            // Beginning blend holds all child playback clocks at zero, then advances them together.
            try {
                child.process(
                    beginning ? concurrentStartTick : tick - concurrentTransition.length(),
                    childEvent,
                    bones,
                    snapshots,
                    parser,
                    crash);
            } finally {
                event.setController(this);
            }
        }
        int layer = 0;
        for (ConcurrentPlayer<T> holder : concurrentPlayers) {
            AnimationController<T> child = holder.controller;
            int index = layer++;
            if (child.currentAnimation == null) continue;
            setAnimTime(parser, child.getSyncTick());
            Animation animation = child.currentAnimation;
            float weight = child.evaluateWeight(parser);
            boolean ending = !Double.isNaN(child.endingStarted);
            double endingTick = tick - concurrentTransition.length() - child.endingStarted;
            double fade = ending ? Math.max(0, 1 - endingTick / AnimationData.DEFAULT_ENDING_TRANSITION_LENGTH) : 1;
            if (event.playback() != null && fade > 0) {
                PlaybackCapture capture = event.playback();
                capture.select(name, concurrentHierarchy, index);
                capture.add(
                    animation.animationName,
                    ending ? PlaybackCapture.Phase.ENDING_TRANSITION
                        : beginning ? PlaybackCapture.Phase.BEGINNING_TRANSITION : PlaybackCapture.Phase.RUNNING,
                    (float) (ending ? endingTick : beginning ? elapsed : child.getSyncTick()),
                    weight);
            }
            for (BoneAnimationQueue queue : child.getActiveBoneAnimationQueues()) {
                resetConcurrentAccumulator(concurrentRaw);
                double[][] raw = concurrentRaw;
                foldChannel(
                    raw[0],
                    queue.rotationXQueue,
                    queue.rotationYQueue,
                    queue.rotationZQueue,
                    1,
                    false,
                    true,
                    child);
                foldChannel(
                    raw[1],
                    queue.positionXQueue,
                    queue.positionYQueue,
                    queue.positionZQueue,
                    1,
                    false,
                    true,
                    child);
                foldChannel(raw[2], queue.scaleXQueue, queue.scaleYQueue, queue.scaleZQueue, 1, true, true, child);
                String boneName = queue.bone.getName();
                if (ending) {
                    raw = child.endingOffsets.getOrDefault(boneName, concurrentRaw);
                } else {
                    // The scratch is overwritten by the next queue, so the offsets the ending blend will start from
                    // have to live in a per-bone array; computeIfAbsent allocates it once per bone, not per frame.
                    double[][] stored = child.endingOffsets
                        .computeIfAbsent(boneName, ignored -> newConcurrentAccumulator());
                    copyConcurrentAccumulator(stored, raw);
                }
                FoldedBone folded = concurrentFolded.get(boneName);
                if (folded == null) {
                    folded = new FoldedBone();
                    concurrentFolded.put(boneName, folded);
                }
                if (!folded.active) {
                    folded.active = true;
                    concurrentFoldedOrder.add(boneName);
                }
                double[][] values = folded.values;
                // A child whose blend weight evaluates to zero contributes nothing: its pose must not be emitted at
                // all, otherwise the fold would hand this controller an identity (rest) pose for every bone the clip
                // touches and overwrite the pose the earlier controllers just produced. That is what a pack's
                // `blend_weight: ysm.second_order('walk',ctrl.walk,...)` turns into while `ctrl.walk` is false
                // (upstream AnimationPlayer:318 uses the weight to scale this player's contribution, zero meaning
                // none), and it is how a 0-weight walk clip flattened a crouch pose to a tilted body with straight
                // legs.
                double contribution = weight * fade;
                if (holder.applies && contribution > 0) {
                    for (int channel = 0; channel < 3; channel++) {
                        if (raw[channel][3] == 0) continue;
                        for (int axis = 0; axis < 3; axis++) {
                            values[channel][axis] = channel == 2
                                ? values[channel][axis] * (1 + (raw[channel][axis] - 1) * contribution)
                                : values[channel][axis] + raw[channel][axis] * contribution;
                        }
                        values[channel][3] = 1;
                    }
                }
            }
        }
        event.setController(this);
        for (String boneName : concurrentFoldedOrder) {
            IBone bone = bones.get(boneName);
            if (bone == null) continue;
            BoneAnimationQueue queue = getOrCreateQueue(boneName);
            markActiveBoneAnimationQueue(queue);
            double[][] v = concurrentFolded.get(boneName).values;
            BoneSnapshot from = concurrentSnapshots.get(boneName);
            if (beginning && from != null) {
                if (v[0][3] != 0) blendRotation(v[0], from, bone.getInitialSnapshot(), progress);
                if (v[1][3] != 0) {
                    v[1][0] = from.positionOffsetX + progress * (v[1][0] - from.positionOffsetX);
                    v[1][1] = from.positionOffsetY + progress * (v[1][1] - from.positionOffsetY);
                    v[1][2] = from.positionOffsetZ + progress * (v[1][2] - from.positionOffsetZ);
                }
                if (v[2][3] != 0) {
                    v[2][0] = from.scaleValueX + progress * (v[2][0] - from.scaleValueX);
                    v[2][1] = from.scaleValueY + progress * (v[2][1] - from.scaleValueY);
                    v[2][2] = from.scaleValueZ + progress * (v[2][2] - from.scaleValueZ);
                }
            }
            emitFold(v[0], queue.rotationXQueue, queue.rotationYQueue, queue.rotationZQueue);
            emitFold(v[1], queue.positionXQueue, queue.positionYQueue, queue.positionZQueue);
            emitFold(v[2], queue.scaleXQueue, queue.scaleYQueue, queue.scaleZQueue);
        }
    }

    /** A fresh per-channel fold accumulator in its default state; see {@link #processConcurrent}. */
    private static double[][] newConcurrentAccumulator() {
        double[][] values = new double[3][4];
        resetConcurrentAccumulator(values);
        return values;
    }

    /** Resets a fold accumulator to the state a new one starts in: rotation/position 0, scale 1, all channels unset. */
    private static void resetConcurrentAccumulator(double[][] values) {
        for (int channel = 0; channel < 3; channel++) {
            double[] row = values[channel];
            row[3] = 0;
            row[0] = channel == 2 ? 1 : 0;
            row[1] = channel == 2 ? 1 : 0;
            row[2] = channel == 2 ? 1 : 0;
        }
    }

    private static void copyConcurrentAccumulator(double[][] target, double[][] source) {
        for (int channel = 0; channel < 3; channel++) {
            System.arraycopy(source[channel], 0, target[channel], 0, 4);
        }
    }

    /** Clears the reused {@link #processConcurrent} accumulators; see {@link #concurrentFolded}. */
    private void resetConcurrentFolded() {
        // Only last frame's touched bones can contain values. No HashSet nodes are recreated per frame.
        for (int i = 0; i < concurrentFoldedOrder.size(); i++) {
            FoldedBone folded = concurrentFolded.get(concurrentFoldedOrder.get(i));
            resetConcurrentAccumulator(folded.values);
            folded.active = false;
        }
        concurrentFoldedOrder.clear();
    }

    /**
     * Whether the reusable child event still matches this pass' event shape, so it can be reused; see
     * {@link #concurrentChildEvent}. The mutable members (tick, controller, render context) are set per child.
     */
    private static boolean sameEventShape(AnimationEvent<?> childEvent, AnimationEvent<?> event) {
        return childEvent.getAnimatable() == event.getAnimatable()
            && Float.compare(childEvent.getLimbSwing(), event.getLimbSwing()) == 0
            && Float.compare(childEvent.getLimbSwingAmount(), event.getLimbSwingAmount()) == 0
            && Float.compare(childEvent.getPartialTick(), event.getPartialTick()) == 0
            && childEvent.isMoving() == event.isMoving()
            && childEvent.getExtraData() == event.getExtraData();
    }

    private static void foldChannel(double[] result, AnimationPointQueue x, AnimationPointQueue y,
        AnimationPointQueue z, double weight, boolean scale, boolean applies, AnimationController<?> child) {
        AnimationPoint px = x.poll(), py = y.poll(), pz = z.poll();
        if (px != null && py != null && pz != null && applies) {
            for (int i = 0; i < 3; i++) {
                double value = MathUtil
                    .lerpValues(i == 0 ? px : i == 1 ? py : pz, child.easingType, child.customEasingMethod);
                result[i] = scale ? result[i] * (1 + (value - 1) * weight) : result[i] + value * weight;
            }
            result[3] = 1;
        }
        if (px != null) px.recycle();
        if (py != null) py.recycle();
        if (pz != null) pz.recycle();
    }

    private static void emitFold(double[] values, AnimationPointQueue x, AnimationPointQueue y, AnimationPointQueue z) {
        if (values[3] == 0) return;
        x.add(AnimationPoint.obtain(null, 0, 0, values[0], values[0]));
        y.add(AnimationPoint.obtain(null, 0, 0, values[1], values[1]));
        z.add(AnimationPoint.obtain(null, 0, 0, values[2], values[2]));
    }

    /** Upstream MathUtil:26-46: quaternion nlerp once after summing rotation targets. */
    private void blendRotation(double[] target, BoneSnapshot from, BoneSnapshot initial, double progress) {
        Quaternionf a = blendFrom.identity()
            .rotateZYX(from.rotationValueZ, from.rotationValueY, from.rotationValueX);
        Quaternionf b = blendTo.identity()
            .rotateZYX(
                (float) target[2] + initial.rotationValueZ,
                (float) target[1] + initial.rotationValueY,
                (float) target[0] + initial.rotationValueX);
        a.nlerp(b, (float) progress, b);
        target[0] = Math.atan2(b.y * b.z + b.w * b.x, 0.5 - b.x * b.x - b.y * b.y) - initial.rotationValueX;
        target[1] = Math.asin(Math.max(-1, Math.min(1, -2 * (b.x * b.z - b.w * b.y)))) - initial.rotationValueY;
        target[2] = Math.atan2(b.x * b.y + b.w * b.z, 0.5 - b.y * b.y - b.z * b.z) - initial.rotationValueZ;
    }

    private void setAnimTime(MolangParser parser, double tick) {
        parser.setValue("query.anim_time", tick / 20);
    }

    private IAnimatableModel<T> getModel(T animatable) {
        for (ModelFetcher<?> modelFetcher : modelFetchers) {
            IAnimatableModel<T> model = (IAnimatableModel<T>) modelFetcher.apply(animatable);
            if (model != null) {
                return model;
            }
        }
        System.out.printf(
            "Could not find suitable model for animatable of type %s. Did you register a Model Fetcher?%n",
            animatable.getClass());
        return null;
    }

    protected PlayState testAnimationPredicate(AnimationEvent<T> event) {
        return this.animationPredicate.test(event);
    }

    // At the beginning of a new transition, save a snapshot of the model's
    // rotation, position, and scale values as the initial value to lerp from
    private void saveSnapshotsForAnimation(Animation animation,
        HashMap<String, Pair<IBone, BoneSnapshot>> boneSnapshotCollection) {
        // Pre-build a set of bone animation names to avoid stream().anyMatch() per snapshot
        java.util.Set<String> animBoneNames = java.util.Collections.emptySet();
        if (animation != null && animation.boneAnimations != null) {
            animBoneNames = new java.util.HashSet<>();
            for (software.bernie.geckolib3.core.keyframe.BoneAnimation ba : animation.boneAnimations) {
                animBoneNames.add(ba.boneName);
            }
        }
        for (Pair<IBone, BoneSnapshot> snapshot : boneSnapshotCollection.values()) {
            if (!animBoneNames.isEmpty() && animBoneNames.contains(
                snapshot.getLeft()
                    .getName())) {
                this.boneSnapshots.put(
                    snapshot.getLeft()
                        .getName(),
                    new BoneSnapshot(snapshot.getRight()));
            }
        }
    }

    private void processCurrentAnimation(double tick, double actualTick, MolangParser parser,
        boolean crashWhenCantFindBone) {
        assert currentAnimation != null;
        // Upstream AnimationPlayer:83,461: the loop type played is the playback's own state, not the definition's.
        // Read once so every decision below describes the same playback.
        ILoopType playedLoopType = currentLoopType();
        boolean wrappedThisFrame = false;
        this.syncReportedThisFrame = false;
        // YSMU: anim_time_update — 逐动画自定义时间推进（Bedrock 风格）。
        // 表达式每帧求值，返回动画时间（秒）；query.anim_time = 上一帧时间，
        // query.delta_time = 本帧时间增量（秒）。未提供该字段时走默认时间推进。
        boolean customTime = !beginningHold && currentAnimation.animTimeUpdate != null
            && !currentAnimation.animTimeUpdate.isEmpty();
        if (customTime) {
            if (this.lastAnimTimeAnimation != currentAnimation) {
                this.lastAnimTimeAnimation = currentAnimation;
                this.lastAnimTimeTick = -1;
            }
            double prevSeconds = this.lastAnimTimeTick >= 0 ? this.lastAnimTimeTick / 20.0 : 0.0;
            double deltaSeconds = actualTick - this.lastActualTick;
            if (deltaSeconds <= 0.0 || deltaSeconds > 1.0) {
                deltaSeconds = 1.0 / 20.0; // 兜底：一 tick
            }
            this.lastActualTick = actualTick;
            parser.setValue("query.anim_time", prevSeconds);
            parser.setValue("query.delta_time", deltaSeconds);
            try {
                MolangExpression expr = ANIM_TIME_UPDATE_CACHE
                    .computeIfAbsent(currentAnimation.animTimeUpdate.toLowerCase(Locale.ROOT), s -> {
                        try {
                            return parser.parseExpression(s);
                        } catch (Exception e) {
                            return null;
                        }
                    });
                if (expr != null) {
                    double newSeconds = expr.get();
                    if (newSeconds < 0.0) {
                        newSeconds = 0.0;
                    }
                    tick = newSeconds * 20.0;
                }
            } catch (Exception ignored) {
                // 表达式出错：回退到默认时间推进
            }
        } else {
            // 非 anim_time_update 动画：query.delta_time 固定为 1 tick（1/20 秒）。
            // 否则会残留上一个 anim_time_update 动画设置的真实增量值，导致
            // 普通动画关键帧 Molang 引用 query.delta_time 时读到陈旧/跨动画的值。
            parser.setValue("query.delta_time", 1.0 / 20.0);
        }
        // Preserve the evaluated pre-wrap position: raw wall-time deltas are not
        // equivalent when anim_time_update or animationSpeed changes.
        double timelineUnwrappedTick = tick;
        if (bedrockPlayer && !beginningHold
            && playedLoopType == EDefaultLoopTypes.PLAY_ONCE
            && tick >= currentAnimation.animationLength) {
            // AnimationPlayer:163-168,286-313: once enters ending at >= and immediately reports finished.
            currentAnimationFinished = true;
            if (Double.isNaN(endingStarted)) {
                tracePlayback(Event.COMPLETE, "play-once");
                endingStarted = actualTick;
                stopPlaybackScope();
            }
            tick = currentAnimation.animationLength;
        }
        // Upstream AnimationPlayer:205-219 uses strict > for LOOP/HOLD.
        if (tick > currentAnimation.animationLength) {
            currentAnimationFinished = true;
        }
        // AnimationPlayer.java:205-212,251-271. LOOP and HOLD sample the last frame at equality.
        // The Bedrock PLAY_ONCE branch above holds its last sample throughout the ending transition.
        if (tick > currentAnimation.animationLength
            || (!bedrockCompletionBoundary && playedLoopType == EDefaultLoopTypes.PLAY_ONCE
                && tick >= currentAnimation.animationLength)) {
            if (playedLoopType == EDefaultLoopTypes.HOLD_ON_LAST_FRAME) {
                tick = Math.max(0.0D, currentAnimation.animationLength);
            } else if (!playedLoopType.isRepeatingAfterEnd()) {
                processKeyFrameEvents(currentAnimation.animationLength, parser);
                resetEventKeyFrames();
                // YSMU: report the terminal tick before the state leaves Running, so a
                // timeline on a PLAY_ONCE animation still sees its final position
                // (otherwise the last events before the stop would be skipped).
                reportTimelinePlayback(currentAnimation.animationLength, currentAnimation.animationLength, false);
                // Pull the next animation from the queue
                Animation peek = animationQueue.peek();
                if (peek == null) {
                    tracePlayback(Event.COMPLETE, "play-once");
                    // No more animations left, stop the animation controller
                    this.animationState = AnimationState.Stopped;
                    this.currentAnimationFinished = true;
                    endingStarted = actualTick;
                    stopPlaybackScope();
                    this.lastSyncActualTick = -1.0d;
                    return;
                } else {
                    // Otherwise, set the state to transitioning and start transitioning to the next
                    // animation next frame
                    this.animationState = AnimationState.Transitioning;
                    shouldResetTick = true;
                    currentAnimation = this.animationQueue.peek();
                }
            } else {
                processKeyFrameEvents(currentAnimation.animationLength, parser);
                resetEventKeyFrames();
                tick = wrapLoopTick(actualTick, tick, currentAnimation.animationLength);
                wrappedThisFrame = true;
            }
        }
        if (customTime) {
            this.lastAnimTimeTick = tick;
        }
        // YSMU: definitive playback report for this frame. Everything above (loop
        // wrap, HOLD clamp, anim_time_update) has already resolved `tick`, and bone
        // evaluation below has not run yet — the timeline scheduler dispatches here.
        reportTimelinePlayback(tick, wrappedThisFrame ? timelineUnwrappedTick : tick, wrappedThisFrame);
        setAnimTime(parser, tick);
        processKeyFrameEvents(tick, parser);
        clipWeight = positionWeight = bedrockPlayer ? 1 : evaluateWeight(parser);

        // Loop through every boneanimation in the current animation and process the
        // values
        List<BoneAnimation> boneAnimations = currentAnimation.boneAnimations;
        for (BoneAnimation boneAnimation : boneAnimations) {
            BoneAnimationQueue boneAnimationQueue = getOrCreateQueue(boneAnimation.boneName);
            if (boneAnimationQueue == null) {
                if (crashWhenCantFindBone) {
                    throw new RuntimeException("Could not find bone: " + boneAnimation.boneName);
                } else {
                    continue;
                }
            }
            markActiveBoneAnimationQueue(boneAnimationQueue);

            VectorKeyFrameList<KeyFrame<IValue>> rotationKeyFrames = boneAnimation.rotationKeyFrames;
            VectorKeyFrameList<KeyFrame<IValue>> positionKeyFrames = boneAnimation.positionKeyFrames;
            VectorKeyFrameList<KeyFrame<IValue>> scaleKeyFrames = boneAnimation.scaleKeyFrames;

            if (!rotationKeyFrames.xKeyFrames.isEmpty()) {
                boneAnimationQueue.rotationXQueue
                    .add(getAnimationPointAtTick(rotationKeyFrames.xKeyFrames, tick, true, Axis.X));
                boneAnimationQueue.rotationYQueue
                    .add(getAnimationPointAtTick(rotationKeyFrames.yKeyFrames, tick, true, Axis.Y));
                boneAnimationQueue.rotationZQueue
                    .add(getAnimationPointAtTick(rotationKeyFrames.zKeyFrames, tick, true, Axis.Z));
            }

            if (!positionKeyFrames.xKeyFrames.isEmpty()) {
                boneAnimationQueue.positionXQueue
                    .add(getAnimationPointAtTick(positionKeyFrames.xKeyFrames, tick, false, Axis.X));
                boneAnimationQueue.positionYQueue
                    .add(getAnimationPointAtTick(positionKeyFrames.yKeyFrames, tick, false, Axis.Y));
                boneAnimationQueue.positionZQueue
                    .add(getAnimationPointAtTick(positionKeyFrames.zKeyFrames, tick, false, Axis.Z));
            }

            if (!scaleKeyFrames.xKeyFrames.isEmpty()) {
                boneAnimationQueue.scaleXQueue
                    .add(getAnimationPointAtTick(scaleKeyFrames.xKeyFrames, tick, false, Axis.X));
                boneAnimationQueue.scaleYQueue
                    .add(getAnimationPointAtTick(scaleKeyFrames.yKeyFrames, tick, false, Axis.Y));
                boneAnimationQueue.scaleZQueue
                    .add(getAnimationPointAtTick(scaleKeyFrames.zKeyFrames, tick, false, Axis.Z));
            }
        }
        if (this.transitionLengthTicks == 0 && shouldResetTick && this.animationState == AnimationState.Transitioning) {
            this.currentAnimation = animationQueue.poll();
            tracePlayback(Event.PLAY, animationState.name());
        }
        // YSMU: a frame that ends in Transitioning (a non-looping animation handing
        // over to the next one) may not report a playback delta. Re-anchor here so the
        // next report measures from the state it actually resumes at instead of counting
        // the whole hand-over frame as forward playback. Use the per-frame report flag:
        // comparing against the raw process() tick would differ from the adjusted tick
        // on every frame after a loop wrap and re-anchor them all.
        if (!this.syncReportedThisFrame) {
            this.lastSyncActualTick = -1.0d;
        }
    }

    private double wrapLoopTick(double actualTick, double tick, double animationLength) {
        if (animationLength <= 0.0D) {
            this.tickOffset = actualTick;
            this.shouldResetTick = false;
            return 0.0D;
        }
        double wrappedTick = tick % animationLength;
        if (Double.isNaN(wrappedTick) || Double.isInfinite(wrappedTick)) {
            wrappedTick = 0.0D;
        }
        this.tickOffset = this.animationSpeed == 0.0D ? actualTick : actualTick - wrappedTick / this.animationSpeed;
        this.shouldResetTick = false;
        return wrappedTick;
    }

    private void processKeyFrameEvents(double tick, MolangParser parser) {
        if (beginningHold) return;
        if (soundListener != null) {
            for (EventKeyFrame<String> soundKeyFrame : currentAnimation.soundKeyFrames) {
                if (!this.executedKeyFrames.contains(soundKeyFrame) && tick >= soundKeyFrame.getStartTick()) {
                    // YSMU: only a keyframe that was really emitted may be marked as executed. The holder's
                    // `emitting` is `applies && !beginning` (see setConcurrentAnimations), so on the frame a state
                    // enters its clip `emitting` is false for the not-yet-applying holder - marking the frame there
                    // consumed it silently and forever, which is why a sound authored at tick 0 (the swing's
                    // `minecraft:item.trident.throw` in LaPluma2.5.3) never reached the listener while the one at
                    // 2.625s, emitted many frames later, did.
                    if (emitting) {
                        SoundKeyframeEvent<T> event = new SoundKeyframeEvent<>(
                            this.animatable,
                            tick,
                            soundKeyFrame.getEventData(),
                            this);
                        soundListener.playSound(event);
                    }
                    this.executedKeyFrames.add(soundKeyFrame);
                }
            }
        }

        if (particleListener != null) {
            for (ParticleEventKeyFrame particleEventKeyFrame : currentAnimation.particleKeyFrames) {
                if (!this.executedKeyFrames.contains(particleEventKeyFrame)
                    && tick >= particleEventKeyFrame.getStartTick()) {
                    ParticleKeyFrameEvent<T> event = new ParticleKeyFrameEvent<>(
                        this.animatable,
                        tick,
                        particleEventKeyFrame.effect,
                        particleEventKeyFrame.locator,
                        particleEventKeyFrame.script,
                        this);
                    if (emitting) particleListener.summonParticle(event);

                    this.executedKeyFrames.add(particleEventKeyFrame);
                }
            }
        }

        if (customInstructionListener != null) {
            // Parsed once per animation (Animation#instructionKeyframes), never per dispatch: upstream parses an
            // instruction keyframe's source at bake time and only evaluates it here
            // (AnimationProtoMapper.java:77-87 -> InstructionKeyFrameExecutor.java:18-35).
            for (EventKeyFrame<MolangExpression> customInstructionKeyFrame : currentAnimation
                .instructionKeyframes(parser)) {
                if (!this.executedKeyFrames.contains(customInstructionKeyFrame)
                    && tick >= customInstructionKeyFrame.getStartTick()) {
                    CustomInstructionKeyframeEvent<T> event = new CustomInstructionKeyframeEvent<>(
                        this.animatable,
                        tick,
                        customInstructionKeyFrame.getEventData(),
                        this);
                    try (MolangActionPermission ignored = MolangActionPermission.push(emitting)) {
                        customInstructionListener.executeInstruction(event);
                    }

                    this.executedKeyFrames.add(customInstructionKeyFrame);
                }
            }
        }
    }

    // Helper method to populate all the initial animation point queues
    private void createInitialQueues(Map<String, IBone> boneByName) {
        if (boneNameToBone != boneByName) {
            // 换了模型（或首次）：旧队列绑的是上一个模型的 IBone，不能跨模型复用。
            // 名字索引由 AnimationProcessor 按当前模型维护（模型切换时才换），这里整体换上即可。
            // 旧实现每帧、每个控制器都把整张骨骼表重新 put 进一个 HashMap
            // （预览页 13 个模型各十来个控制器，实测 self 624 ms + HashMap.clear 176 ms）。
            // BoneAnimationQueue 仍然是懒创建：只有真的被动画引用到的骨骼才会有队列。
            discardPendingPoints();
            boneAnimationQueues.clear();
            boneNameToBone = boneByName;
            return;
        }
        // 同一个模型：queue 对象（每骨骼 1 个 + 9 条 LinkedList）留着下一帧继续用。
        // 旧实现每帧 clear() 整张表再逐个懒创建，于是每帧都要重新 new 一遍 ——
        // 实测堆里同时躺着 539,173 个 BoneAnimationQueue 与 4,852,557 条
        // AnimationPointQueue（= 539,173 × 9），全是等 GC 的垃圾，占了 Eden 的一大块。
        // 真正需要清空的只有"上一帧没被 AnimationProcessor poll 走的动画点"，而那只可能
        // 出现在上一帧的活跃骨骼上，所以只处理 activeBoneAnimationQueues 就够了。
        discardPendingPoints();
    }

    /** Detach geometry without restarting animation clocks or retiring timeline events. */
    public void releaseBoneReferences(Map<String, IBone> index) {
        if (index != null && boneNameToBone != index) return;
        discardPendingPoints();
        boneAnimationQueues.clear();
        boneNameToBone = java.util.Collections.emptyMap();
        boneSnapshots.clear();
    }

    /** Called only when the animation resource/session itself is retired. */
    public void releaseAnimationResources() {
        resetPlayback();
        releaseBoneReferences(null);
        timelinePlaybackListener = ITimelinePlaybackListener.NONE;
    }

    /**
     * AnimationPlayer.java:506-524,597-616 separates a coded reset from retiring its model.
     * Keep the bound bone queues and listeners available to a new request in this same evaluation.
     */
    public final void resetPlayback() {
        clearConcurrentAnimations();
        stopPlaybackScope();
        discardPendingPoints();
        boneSnapshots.clear();
        animationQueue.clear();
        currentAnimation = null;
        currentAnimationFinished = true;
        endingStarted = Double.NaN;
        endingOffsets.clear();
        animationState = AnimationState.Stopped;
        // Drop the resolved-animation cache with the animation it describes; the next play resolves afresh.
        resolvedAnimation = null;
        resolvedAnimationLocation = null;
        // Same for the played loop type: it identifies the animation being released and must not keep it alive.
        currentLoopType = null;
        currentLoopTypeAnimation = null;
        currentLoopTypeRequest = null;
        lastAnimTimeAnimation = null;
        lastAnimTimeTick = -1;
        lastActualTick = -1;
        currentAnimationBuilder = new AnimationBuilder();
        if (kfCache != null) kfCache.clear();
        currentKeyFrame = null;
        executedKeyFrames.clear();
        lastSyncActualTick = -1.0d;
        needsAnimationReload = true;
        shouldResetTick = true;
    }

    /** 倒掉上一帧没被消费的动画点，把 AnimationPoint 还回对象池；queue 对象本身保留复用。 */
    private void discardPendingPoints() {
        for (int i = 0, size = activeBoneAnimationQueues.size(); i < size; i++) {
            recycleQueue(activeBoneAnimationQueues.get(i));
        }
        activeBoneAnimationQueues.clear();
    }

    private static void recycleQueue(BoneAnimationQueue queue) {
        queue.activeThisTick = false;
        recycle(queue.rotationXQueue);
        recycle(queue.rotationYQueue);
        recycle(queue.rotationZQueue);
        recycle(queue.positionXQueue);
        recycle(queue.positionYQueue);
        recycle(queue.positionZQueue);
        recycle(queue.scaleXQueue);
        recycle(queue.scaleYQueue);
        recycle(queue.scaleZQueue);
    }

    private static void recycle(AnimationPointQueue queue) {
        AnimationPoint point;
        while ((point = queue.poll()) != null) {
            point.recycle();
        }
    }

    /**
     * Ensures a BoneAnimationQueue exists for the given bone name, creating
     * one lazily if needed. Returns the queue, or null if the bone name is
     * not in the current model renderer list.
     */
    private BoneAnimationQueue getOrCreateQueue(String boneName) {
        BoneAnimationQueue q = boneAnimationQueues.get(boneName);
        if (q == null) {
            IBone bone = boneNameToBone.get(boneName);
            if (bone != null) {
                q = new BoneAnimationQueue(bone);
                boneAnimationQueues.put(boneName, q);
            }
        }
        return q;
    }

    private void markActiveBoneAnimationQueue(BoneAnimationQueue boneAnimationQueue) {
        // Queue identity is stable across frames, so the membership test is the queue's own flag rather than a
        // linear scan of every bone marked active (R14 of .agent/perf-audit-frame-cpu.md). The flag is cleared by
        // discardPendingPoints, which is the only place the list is emptied.
        if (boneAnimationQueue != null && !boneAnimationQueue.activeThisTick) {
            boneAnimationQueue.activeThisTick = true;
            activeBoneAnimationQueues.add(boneAnimationQueue);
        }
    }

    // Used to reset the "tick" everytime a new animation starts, a transition
    // starts, or something else of importance happens
    public double adjustTick(double tick) {
        if (shouldResetTick) {
            if (getAnimationState() == AnimationState.Transitioning) {
                this.tickOffset = tick;
            } else if (getAnimationState() == AnimationState.Running) {
                this.tickOffset = tick;
            }
            shouldResetTick = false;
            return 0;
        } else {
            // assert tick - this.tickOffset >= 0;
            return animationSpeed * Math.max(tick - tickOffset, 0.0D);
        }
    }

    // Helper method to transform the current keyframe into an AnimationPoint
    private AnimationPoint getAnimationPointAtTick(List<KeyFrame<IValue>> frames, double tick, boolean isRotation,
        Axis axis) {
        findCurrentKeyFrame(frames, tick);
        KeyFrame<IValue> currentFrame = currentKeyFrame;
        double startValue = currentFrame.getStartValueDouble();
        double endValue = currentFrame.getEndValueDouble();

        if (isRotation) {
            // Primitive-inlined values were pre-converted by JsonKeyFrameUtils;
            // Molang-expression values need runtime conversion.
            startValue = convertKeyFrameValue(startValue, currentFrame.isStartPrimitive(), true, axis);
            endValue = convertKeyFrameValue(endValue, currentFrame.isEndPrimitive(), true, axis);
        }

        // A Catmull-Rom segment needs the two keyframes just outside it, and its curve therefore cannot live in
        // the shared point lerp alone. Upstream builds a CatmullRomKeyFrame per segment from
        // keyFrames[max(0,i-2)].post / [i-1].post / [i].pre / [min(size-1,i+1)].pre
        // (tmp/YesSteveModel-dev-1.20 .../core/keyframe/bone/EasingType.java:45-55). This engine's frame[i]
        // carries exactly that segment: its start is entry (i-1) and its end is entry i, so
        // begin = frame[i].startValue, end = frame[i].endValue (already converted above)
        // left = entry (i-2) = frames[i-1].startValue
        // right = entry (i+1) = frames[i+1].endValue
        // and upstream's max(0, i-2) / min(size-1, i+1) clamps are the two fallbacks below, which reuse the
        // already-converted begin/end instead of converting a clamped neighbour twice.
        if (currentFrame.easingType == EasingType.Catmullrom) {
            int index = currentKeyFrameIndex;
            int size = frames.size();
            double controlLeft = startValue;
            double controlRight = endValue;
            if (index >= 2) {
                KeyFrame<IValue> leftFrame = frames.get(index - 1);
                controlLeft = leftFrame.getStartValueDouble();
                if (isRotation) {
                    controlLeft = convertKeyFrameValue(controlLeft, leftFrame.isStartPrimitive(), true, axis);
                }
            }
            if (index + 1 < size) {
                KeyFrame<IValue> rightFrame = frames.get(index + 1);
                controlRight = rightFrame.getEndValueDouble();
                if (isRotation) {
                    controlRight = convertKeyFrameValue(controlRight, rightFrame.isEndPrimitive(), true, axis);
                }
            }
            return AnimationPoint.obtainWithControls(
                currentFrame,
                currentKeyFrameTick,
                currentFrame.getLengthPrimitive(),
                startValue,
                endValue,
                controlLeft,
                controlRight);
        }

        return AnimationPoint
            .obtain(currentFrame, currentKeyFrameTick, currentFrame.getLengthPrimitive(), startValue, endValue);
    }

    /**
     * The one value conversion a keyframe endpoint travels through, so a rotation's own degree&rarr;radian and
     * X/Y sign rule is applied once per value, with the flag belonging to the frame the value came from.
     *
     * <p>
     * {@code primitive} means {@code JsonKeyFrameUtils} already stored the value in engine units (radians,
     * with X and Y negated) - see the conversion in {@code JsonKeyFrameUtils.convertJson}: only
     * {@code ConstantValue} endpoints are pre-converted, a Molang expression stays in degrees and is converted
     * where it is evaluated. A control value read from a <em>different</em> keyframe therefore has to use that
     * keyframe's flag, which is why this is a method taking the flag rather than an inline branch.
     * </p>
     */
    private static double convertKeyFrameValue(double value, boolean primitive, boolean isRotation, Axis axis) {
        if (!isRotation || primitive) {
            return value;
        }
        double converted = Math.toRadians(value);
        if (axis == Axis.X || axis == Axis.Y) {
            converted = -converted;
        }
        return converted;
    }

    /**
     * Cache entry for {@link #getCurrentKeyFrameLocation} — remembers the last
     * returned keyframe index and its cumulative end time so that subsequent
     * calls (with monotonically increasing tick) can skip the linear scan from
     * index 0 and start from the cached position instead.
     */
    private static final class KfCacheEntry {

        int index;
        double cumulativeTime;
        double ageInTicks;

        KfCacheEntry() {}

        KfCacheEntry(int index, double cumulativeTime, double ageInTicks) {
            set(index, cumulativeTime, ageInTicks);
        }

        void set(int index, double cumulativeTime, double ageInTicks) {
            this.index = index;
            this.cumulativeTime = cumulativeTime;
            this.ageInTicks = ageInTicks;
        }
    }

    private java.util.IdentityHashMap<List<KeyFrame<IValue>>, KfCacheEntry> kfCache;

    /**
     * {@link #findCurrentKeyFrame} 的两个结果。写成字段而不是每帧 new 一个
     * {@code KeyFrameLocation} —— 堆快照里同时躺着 173 万个，全是这一处造的垃圾。
     */
    private KeyFrame<IValue> currentKeyFrame;
    private double currentKeyFrameTick;
    /**
     * Index of {@link #currentKeyFrame} inside the list it was found in. Only the catmullrom branch of
     * {@link #getAnimationPointAtTick} reads it, to pick the two neighbouring keyframes that supply the spline's
     * outer control points (upstream {@code EasingType.buildCatmullRomKeyFrame} does the same with
     * {@code index-2}/{@code index+1}).
     */
    private int currentKeyFrameIndex;

    /**
     * 定位 {@code ageInTicks} 落在哪个关键帧，结果写进 {@link #currentKeyFrame} /
     * {@link #currentKeyFrameTick}（当前关键帧 + 该帧内已经过的时间）。
     *
     * <p>
     * 用一份可变的"当前帧位置"而不是每次返回新对象：调用方
     * （{@link #getAnimationPointAtTick}）每帧每通道都要问一次，而且拿到后立刻就
     * 用掉，没有重入的可能。
     *
     * <p>
     * Uses a per-list index cache to avoid re-scanning from index 0 every call
     * — tick increases monotonically within a running animation, so we can
     * start from the last known position and only scan forward.
     **/
    void findCurrentKeyFrame(List<KeyFrame<IValue>> frames, double ageInTicks) {
        if (kfCache != null) {
            KfCacheEntry cached = kfCache.get(frames);
            if (cached != null) {
                if (ageInTicks < cached.ageInTicks) {
                    // tick went backwards (animation looped) — clear this entry
                    kfCache.remove(frames);
                } else if (ageInTicks < cached.cumulativeTime) {
                    // Same keyframe as last call — return immediately
                    KeyFrame<IValue> frame = frames.get(cached.index);
                    double prevTotal = cached.cumulativeTime - frame.getLengthPrimitive();
                    double tick = ageInTicks - prevTotal;
                    // 手里已经有这个 entry 了，直接改它。原来写的是
                    // kfCache.computeIfAbsent(frames, k -> new KfCacheEntry()).set(...) —— 又查一次表、
                    // 又分配一个 lambda（实测 Map.computeIfAbsent 独占客户端线程 9.2ms/s）。
                    cached.set(cached.index, cached.cumulativeTime, ageInTicks);
                    currentKeyFrame = frame;
                    currentKeyFrameTick = tick;
                    currentKeyFrameIndex = cached.index;
                    return;
                } else {
                    // Moved to a later keyframe — scan from cached index + 1
                    double totalTimeTracker = cached.cumulativeTime;
                    for (int i = cached.index + 1; i < frames.size(); i++) {
                        KeyFrame<IValue> frame = frames.get(i);
                        double newTotal = totalTimeTracker + frame.getLengthPrimitive();
                        if (newTotal > ageInTicks) {
                            double tick = ageInTicks - totalTimeTracker;
                            cached.set(i, newTotal, ageInTicks);
                            currentKeyFrame = frame;
                            currentKeyFrameTick = tick;
                            currentKeyFrameIndex = i;
                            return;
                        }
                        totalTimeTracker = newTotal;
                    }
                    // Past all frames — return last
                    int last = frames.size() - 1;
                    cached.set(last, totalTimeTracker, ageInTicks);
                    currentKeyFrame = frames.get(last);
                    currentKeyFrameTick = ageInTicks;
                    currentKeyFrameIndex = last;
                    return;
                }
            }
        }

        // Full scan from beginning (first call, or after loop)
        // 走到这里说明 kfCache 里没有 frames 这一项（cached == null，或刚被 remove），
        // 所以直接 put 新 entry 即可：computeIfAbsent 在这里只会多跑一次必然落空的查找。
        double totalTimeTracker = 0;
        for (int i = 0; i < frames.size(); i++) {
            KeyFrame<IValue> frame = frames.get(i);
            totalTimeTracker += frame.getLengthPrimitive();
            if (totalTimeTracker > ageInTicks) {
                double tick = ageInTicks - (totalTimeTracker - frame.getLengthPrimitive());
                if (kfCache == null) {
                    kfCache = new java.util.IdentityHashMap<>();
                }
                kfCache.put(frames, new KfCacheEntry(i, totalTimeTracker, ageInTicks));
                currentKeyFrame = frame;
                currentKeyFrameTick = tick;
                currentKeyFrameIndex = i;
                return;
            }
        }
        int last = frames.size() - 1;
        if (kfCache == null) {
            kfCache = new java.util.IdentityHashMap<>();
        }
        kfCache.put(frames, new KfCacheEntry(last, totalTimeTracker, ageInTicks));
        currentKeyFrame = frames.get(last);
        currentKeyFrameTick = ageInTicks;
        currentKeyFrameIndex = last;
    }

    /** 旧的"返回一个新对象"取法，保留给测试；生产路径见 {@link #findCurrentKeyFrame}。 */
    KeyFrameLocation<KeyFrame<IValue>> getCurrentKeyFrameLocation(List<KeyFrame<IValue>> frames, double ageInTicks) {
        findCurrentKeyFrame(frames, ageInTicks);
        return new KeyFrameLocation<>(currentKeyFrame, currentKeyFrameTick);
    }

    private void resetEventKeyFrames() {
        this.executedKeyFrames.clear();
    }

    public void markNeedsReload() {
        clearConcurrentAnimations();
        stopPlaybackScope();
        this.needsAnimationReload = true;
        this.currentAnimationFinished = false;
    }

    public void clearAnimationCache() {
        clearConcurrentAnimations();
        stopPlaybackScope();
        this.currentAnimationBuilder = new AnimationBuilder();
        this.currentAnimationFinished = false;
    }

    public double getAnimationSpeed() {
        return animationSpeed;
    }

    /**
     * YSMU: report this frame's final playback position to the registered timeline
     * listener. Called from {@link #processCurrentAnimation} after the time update
     * and before bone evaluation (and once more at the terminal tick before a
     * non-looping animation leaves Running).
     * <p>
     * The forward distance is the playback position's own advance, so it stays exact
     * when {@link #animationSpeed} changes between frames and when
     * {@code anim_time_update} drives the clock; only a loop wrap (where the position
     * restarts) falls back to the raw elapsed playback time so the distance is never
     * negative. A report that re-anchors (new animation, restart, resume) carries
     * delta 0 with the new position, which the consumer treats as a rebase instead of
     * a replay. Exceptions from the listener never break playback.
     */
    private void reportTimelinePlayback(double tick, double actualTick, boolean wrapped) {
        double delta = 0.0d;
        if (this.lastSyncActualTick >= 0.0d) {
            if (wrapped) {
                // The position restarted at the wrap, so the forward distance is the
                // raw elapsed playback time, not the position difference.
                double playbackDelta = actualTick - this.syncTick;
                if (Double.isFinite(playbackDelta) && playbackDelta > 0.0d) {
                    delta = playbackDelta;
                }
            } else {
                // No wrap: the position difference IS the forward distance, and it
                // stays exact even when animationSpeed changed between the two frames
                // (a raw time difference times the new speed would not).
                double tickDelta = tick - this.syncTick;
                if (Double.isFinite(tickDelta) && tickDelta > 0.0d) {
                    delta = tickDelta;
                }
            }
        }
        if (!Double.isFinite(delta) || delta < 0.0d) {
            delta = 0.0d;
        }
        this.syncTick = tick;
        this.syncDelta = delta;
        this.lastSyncActualTick = actualTick;
        this.syncReportedThisFrame = true;
        ITimelinePlaybackListener listener = this.timelinePlaybackListener;
        if (emitting && listener != null && listener != ITimelinePlaybackListener.NONE) {
            try {
                listener.onTimelinePlayback(currentAnimation, tick, delta, wrapped);
            } catch (RuntimeException ignored) {
                // A broken timeline must not take the animation down with it.
                this.timelinePlaybackListener = ITimelinePlaybackListener.NONE;
            }
        }
    }

    /**
     * YSMU: installs (or retires, with {@link ITimelinePlaybackListener#NONE}) the
     * timeline playback listener. There is at most one listener per controller, so
     * a model switch that retires the old runtime cannot leave a stale listener
     * dispatching another model's timeline.
     */
    public void setTimelinePlaybackListener(ITimelinePlaybackListener listener) {
        this.timelinePlaybackListener = listener == null ? ITimelinePlaybackListener.NONE : listener;
    }

    public ITimelinePlaybackListener getTimelinePlaybackListener() {
        return this.timelinePlaybackListener;
    }

    /**
     * YSMU: the final playback tick reported for the frame being evaluated. See
     * {@link #reportTimelinePlayback}. Read-only probe; it does not mutate
     * controller state.
     */
    public double getSyncTick() {
        return syncTick;
    }

    /**
     * YSMU: the exact forward playback distance since the previous report, in ticks
     * and before loop wrapping (see {@link #reportTimelinePlayback}).
     */
    public double getSyncDelta() {
        return syncDelta;
    }

    public void setAnimationSpeed(double animationSpeed) {
        this.animationSpeed = animationSpeed;
    }

    @FunctionalInterface
    public interface ModelFetcher<T> extends Function<IAnimatable, IAnimatableModel<T>> {
    }
}
