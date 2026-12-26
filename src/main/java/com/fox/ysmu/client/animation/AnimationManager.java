package com.fox.ysmu.client.animation;

import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityBoat;
import net.minecraft.entity.passive.EntityHorse;
import net.minecraft.entity.passive.EntityPig;
import net.minecraft.entity.passive.EntityTameable;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;

import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.condition.ConditionArmor;
import com.fox.ysmu.client.animation.condition.ConditionManager;
import com.fox.ysmu.client.animation.condition.ConditionalHold;
import com.fox.ysmu.client.animation.condition.ConditionalPassenger;
import com.fox.ysmu.client.animation.condition.ConditionalSwing;
import com.fox.ysmu.client.animation.condition.ConditionalUse;
import com.fox.ysmu.client.animation.condition.ConditionalVehicle;
import com.fox.ysmu.client.animation.condition.InnerClassify;
import com.fox.ysmu.client.animation.controller.HandItemController;
import com.fox.ysmu.client.animation.controller.OpenYsmAnimationControllerRegistry;
import com.fox.ysmu.client.animation.controller.OpenYsmPlayerControllerRuntime;
import com.fox.ysmu.client.animation.controller.OpenYsmScriptScope;
import com.fox.ysmu.client.animation.molang.AnimationControlResult;
import com.fox.ysmu.client.animation.molang.AnimationControlScripts;
import com.fox.ysmu.client.animation.molang.CtrlScriptBinding;
import com.fox.ysmu.client.animation.molang.MolangFrameContext;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.animation.molang.PackFunctionScript;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.animation.store.AnimationResolution;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.audio.MolangSoundContext;
import com.fox.ysmu.client.compat.tacz.TACZCompat;
import com.fox.ysmu.client.entity.CustomGuiPlayerEntity;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.compat.BackhandCompat;
import com.fox.ysmu.data.EntityClips;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.resource.ModelOriginVersion;
import com.fox.ysmu.util.ControllerUtils;
import com.fox.ysmu.ysmu;
import com.google.common.collect.Lists;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import software.bernie.geckolib3.core.IAnimatable;
import software.bernie.geckolib3.core.PlayState;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.builder.AnimationBuilder;
import software.bernie.geckolib3.core.builder.ILoopType;
import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

public final class AnimationManager {

    private static AnimationManager MANAGER;
    private final Int2ObjectOpenHashMap<LinkedList<AnimationState>> data = new Int2ObjectOpenHashMap<>();
    private final Map<UUID, Integer> swingProgressByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> useDurationByPlayer = new ConcurrentHashMap<>();
    /**
     * 格挡尾迹 tick 计数器（SOURCE {@code AnimationManager.java:89-96}，字段名与语义原样搬用）。
     * <p>
     * Battlegear2 的 shield flag ({@code battlegear2$isBlockingWithShield}) 只闪 1-2 tick，格挡标志
     * 一消失 {@link #predicateUse} 就会走"没在使用/格挡"那条分支把 {@code use_controller} 停掉，
     * 动画来不及播到盾牌格挡姿态。所以格挡期间每帧把这个计数器重置为 5，标志消失后由它再放行
     * 若干帧（返回 {@link PlayState#CONTINUE}，让当前姿态继续），归零那一帧才真正停。
     */
    private final Map<UUID, Integer> blockingTailTicks = new ConcurrentHashMap<>();

    public static AnimationManager getInstance() {
        if (MANAGER == null) {
            MANAGER = new AnimationManager();
        }
        return MANAGER;
    }

    /**
     * Idempotent "client disconnected / switched server" cleanup, the entry point `fix-core-ui`'s `CU-10` calls
     * (returned to `[animation]` by the phase 7 plan as `A-11`).
     *
     * <p>
     * Clears every per-player state this package keeps and never releases on its own:
     * <ul>
     * <li>{@code swingProgressByPlayer} / {@code useDurationByPlayer} / {@code blockingTailTicks}
     * (this class's three per-player tables, A-11)</li>
     * <li>{@link RemotePlayerAnimationQueries} (remote-player interpolation state)</li>
     * <li>{@link RemotePlayerMotionStates} (remote-player onGround/isFlying flags)</li>
     * </ul>
     * Idempotence: the body only empties concurrent maps
     * ({@code ConcurrentHashMap.clear()} and the two {@code RemotePlayer*}.clear() calls), it does not depend on
     * call order, and repeating it has no effect. When {@link #MANAGER} has not been created yet the three local
     * tables are simply skipped and the rest is still cleared.
     */
    public static void clearPlayerState() {
        AnimationManager manager = MANAGER;
        if (manager != null) {
            manager.swingProgressByPlayer.clear();
            manager.useDurationByPlayer.clear();
            manager.blockingTailTicks.clear();
        }
        RemotePlayerAnimationQueries.clear();
        RemotePlayerMotionStates.clear();
    }

    @NotNull
    private static <P extends IAnimatable> PlayState playLoopAnimation(AnimationEvent<P> event, String animationName) {
        return playAnimation(event, animationName, ILoopType.EDefaultLoopTypes.LOOP);
    }

    /** Throttle for {@link #logPlaybackDecision}; one line per controller+clip per second. */
    private static final Map<String, Long> PLAYBACK_DEBUG_LAST = new ConcurrentHashMap<>();

    @NotNull
    private static <P extends IAnimatable> PlayState playAnimation(AnimationEvent<P> event, String animationName,
        ILoopType loopType) {
        // 播放倍速（stride × anim_speed）：legacy 控制器共用入口，所有 legacy 控制器都生效；
        // 防滑步仅 main_controller，预览（player==null）在 applyPlaybackSpeed 内跳过。
        applyPlaybackSpeed(event, animationName);
        event.getController()
            .setAnimation(new AnimationBuilder().addAnimation(animationName, loopType));
        logPlaybackDecision(event, animationName, loopType);
        return PlayState.CONTINUE;
    }

    @NotNull
    private static <P extends IAnimatable> PlayState playAnimation(AnimationEvent<P> event, String animationName) {
        applyPlaybackSpeed(event, animationName);
        event.getController()
            .setAnimation(new AnimationBuilder().addAnimation(animationName));
        logPlaybackDecision(event, animationName, null);
        return PlayState.CONTINUE;
    }

    /**
     * One diagnostic line per second for the controller that drives the body, so an animation that "does not play" can
     * be told apart from one that plays the wrong clip, one that resolves through the built-in default fallback, and
     * one whose tick never advances. Gated by {@code Config.DEBUG_CONTROLLER} (same switch as {@code [YSMU-CTRL]}).
     */
    private static void logPlaybackDecision(AnimationEvent<?> event, String animationName,
        @Nullable ILoopType loopType) {
        if (!Config.DEBUG_CONTROLLER || event == null || event.getController() == null) {
            return;
        }
        AnimationController<?> controller = event.getController();
        String controllerName = controller.getName();
        if (!"main_controller".equals(controllerName)) {
            return;
        }
        String tag = controllerName + "|" + animationName;
        long now = System.currentTimeMillis();
        Long last = PLAYBACK_DEBUG_LAST.get(tag);
        if (last != null && now - last < 1000L) {
            return;
        }
        PLAYBACK_DEBUG_LAST.put(tag, now);
        String source = "?";
        Animation clip = null;
        if (event.getAnimatable() instanceof CustomPlayerEntity customPlayer) {
            AnimationStore store = ClientModelManager.animationStoreFor(customPlayer.getAnimation());
            if (store != null) {
                AnimationResolution resolution = store.resolve(animationName);
                clip = resolution.animation();
                source = clip == null ? "absent" : resolution.fallback() ? "default-fallback" : "own";
            }
        }
        EntityPlayer player = event.getAnimatable() instanceof CustomPlayerEntity customPlayer
            ? customPlayer.getPlayer()
            : null;
        ysmu.LOG.info(
            "[YSMU-ANIM] {} -> '{}' loop={} source={} len={} bones={} tick={} state={} limbSwing={} sneaking={} onGround={}",
            controllerName,
            animationName,
            loopType,
            source,
            clip == null ? "-" : clip.animationLength,
            clip == null || clip.boneAnimations == null ? "-" : clip.boneAnimations.size(),
            controller.getSyncTick(),
            controller.getAnimationState(),
            event.getLimbSwingAmount(),
            player != null && player.isSneaking(),
            player != null && player.onGround);
    }

    /**
     * 播放倍速（stride × anim_speed）：legacy 控制器路径。形状照参考分支
     * {@code AnimationManager.java:599-613}（在公共 {@code playAnimation} 入口调用），
     * 计算逻辑见 {@link MovementSpeedMatcher#applyPlaybackSpeed}。
     * <p>
     * 与参考的一处必要差异：参考直接取
     * {@code GeckoLibCache.getInstance().getAnimations().get(animId)}，因为它的动画在注册期就装好了；
     * 本仓的动画是按模型懒安装的（{@code ClientModelManager.animationStoreFor} 才安装），
     * 所以先 {@code ensureAnimations(mainModel)} 再取，否则会拿到内置 default 的文件。
     * <p>
     * 这条路径把模型自己的 {@link AnimationStore} 交给 {@link MovementSpeedMatcher#applyPlaybackSpeed}（读周期
     * 时长与 {@code anim_speed}），该类的参数同样是 {@code AnimationStore}，所以继承名由 store 的 fallback 提供。
     */
    private static void applyPlaybackSpeed(AnimationEvent<?> event, String animationName) {
        // 总开关先短路：关闭时（默认）这条路径不做任何玩家/动画文件查询。
        if (!MovementSpeedMatcher.isEnabled()) {
            return;
        }
        if (event == null || event.getController() == null || !(event.getAnimatable() instanceof CustomPlayerEntity)) {
            return;
        }
        CustomPlayerEntity animatable = (CustomPlayerEntity) event.getAnimatable();
        EntityPlayer player = animatable.getPlayer();
        if (player == null) {
            return;
        }
        ClientModelManager.ensureAnimations(animatable.getMainModel());
        ResourceLocation animId = animatable.getAnimation();
        AnimationStore store = animId == null ? null : ClientModelManager.animationStoreFor(animId);
        MovementSpeedMatcher.applyPlaybackSpeed(
            event.getController(),
            player,
            animationName,
            ControllerUtils.MAIN_CONTROLLER.equals(
                event.getController()
                    .getName()),
            store);
    }

    public void register(AnimationState state) {
        if (data.containsKey(state.getPriority())) {
            data.get(state.getPriority())
                .add(state);
        } else {
            LinkedList<AnimationState> states = Lists.newLinkedList();
            states.add(state);
            data.put(state.getPriority(), states);
        }
    }

    public PlayState predicateParallel(AnimationEvent<CustomPlayerEntity> event, String animationName) {
        // ParallelPredicate.java:14-16 always requests the loop. The engine's clock freezes in a
        // paused world, while a GUI preview uses shouldPlayWhilePaused. STOP would restart both.
        return playParallelIfPresent(event, animationName);
    }

    /**
     * ParallelControllerDiscovery.java:46-72 creates implicit slots only for non-empty animations.
     * The 1.7.10 controller pool is shared across model changes, so resolve that membership on use.
     */
    static PlayState playParallelIfPresent(AnimationEvent<CustomPlayerEntity> event, String animationName) {
        if (animationName == null || animationName.isEmpty()) return PlayState.STOP;
        AnimationStore store = ensureAnimationStore(event);
        Animation clip = store == null ? null : store.get(animationName);
        if (clip == null) return PlayState.STOP;
        // ParallelControllerDiscovery.java:46-72 keeps a numbered event's clip even when the clip is
        // empty. Empty stand-alone placeholders do not create an implicit player.
        if (clip.isEmpty() && PackUserFunctions.scriptForController(
            event.getController()
                .getName())
            == null) {
            return PlayState.STOP;
        }
        return playLoopAnimation(event, animationName);
    }

    public PlayState predicateOpenYsmSlot(AnimationEvent<CustomPlayerEntity> event) {
        // The hybrid wrapper has already considered its authored state and the coded handler.
        return PlayState.STOP;
    }

    public PlayState predicateCap(AnimationEvent<CustomPlayerEntity> event) {
        CustomPlayerEntity animatable = event.getAnimatable();
        EntityPlayer player = animatable.getPlayer();
        if (player == null) {
            // GUI preview entity: upstream's CapPredicate plays the tile's preview channel (see
            // ModelPreviewAnimationState). Before this, nothing ever set the name and the tile stayed a frozen pose.
            return playPreviewChannel(
                event,
                animatable.getPreviewInfo()
                    .getPreview());
        }

        ExtendedModelInfo eep = ExtendedModelInfo.get(player);
        if (eep != null && eep.isPlayAnimation()) {
            if (eep.consumeReplayRequest() && event.getController() != null) {
                // A-05: pressing the same emote key again must restart its clip. The engine's setAnimation is a no-op
                // while it already holds that builder and was not told to reload, so the request has to be turned into
                // a reload - which is exactly what upstream's CapPredicate does with the entity's dirty flag
                // (client/animation/predicate/CapPredicate.java:23-28: clearExtraAnimationDirty + indicateReload).
                event.getController()
                    .markNeedsReload();
            }
            // The name comes from the EEP, which the *server* writes and broadcasts (`SetPlayAnimation` and the
            // `/ysm play` subcommand, both of which record a name without any existence check), so on this side it can
            // name a clip this model does not declare: the player switched models while the animation was playing.
            // Handing such a name over drives AnimationController#setAnimation into its "Could not load animation:
            // <name>. Is it missing?" branch once per frame and leaves the controller without a fallback - the same
            // defect the class's own playIfPresent exists for (see its javadoc), which is why the hand-over goes
            // through it: valid names behave exactly as before (no loop type given, so the file's own loop setting is
            // kept), a missing one answers STOP instead of spamming the log. STOP is not a new state-machine input
            // here - this method already answers STOP on the next line whenever the EEP is not playing, and the engine
            // turns STOP into AnimationState.Stopped and returns before touching bones
            // (software/bernie/geckolib3/core/controller/AnimationController.java:722-737).
            return playIfPresent(event, eep.getAnimation());
        }
        return PlayState.STOP;
    }

    /** The GUI preview's hover channel (upstream {@code HoverPredicate}). */
    public PlayState predicateHover(AnimationEvent<CustomPlayerEntity> event) {
        return playPreviewChannel(
            event,
            event.getAnimatable()
                .getPreviewInfo()
                .getHover());
    }

    /** The GUI preview's focus channel (upstream {@code FocusPredicate}). */
    public PlayState predicateFocus(AnimationEvent<CustomPlayerEntity> event) {
        return playPreviewChannel(
            event,
            event.getAnimatable()
                .getPreviewInfo()
                .getFocus());
    }

    /**
     * Plays one of the three preview channels, but only on a preview entity: a model in the world never gets its
     * preview channels applied, and a channel the model does not define (or the {@code empty} sentinel) stops the
     * controller instead of asking the engine for a missing animation.
     * <p>
     * <b>Port-specific addition, port-specific reason.</b> The reference branch's GUI preview hand-over is unguarded
     * too ({@code tmp/YesSteveModel-Unofficial-perf-previewUI/.../client/animation/AnimationManager.java:623-625}
     * {@code playGuiPreviewAnimation} -> {@code playAnimation}, called from its {@code :918-926}, where
     * {@code hasPreviewAnimation()} only tests for blankness), so this is not a shape copied from upstream. The port
     * added its own partial guard, {@code ModelPreviewRegistry#isPlayable}
     * ({@code client/gui/ModelPreviewRegistry.java:114-124}), and it is partial by construction: it answers
     * {@code true} for every non-blank name that is not the literal {@code empty}, and the only channel that is
     * checked before it is handed over is the model's declared {@code preview_animation}. That name is the pack's own
     * string ({@code model/resource/YSMFolderDeserializer.java:171} -> {@code
     * client/sync/OpenYsmModelSyncClient.java:488-493} -> {@code ModelPreviewRegistry.accept:40-55}), falls back to
     * {@code idle} when undeclared ({@code ModelPreviewRegistry.previewFor:73-76}) and is copied onto the preview
     * entity without an existence test ({@code ModelPreviewAnimationState.configure:59-68}, {@code :61-62}). This is
     * audit {@code tmp/unguarded-animation-names.md} §2.2, site C-2: a manifest {@code preview_animation} left over
     * from another model (or a pack whose models share one manifest) reaches
     * {@code AnimationController#setAnimation} and takes its early return
     * ({@code software/bernie/geckolib3/core/controller/AnimationController.java:345-358}), which prints
     * "Could not load animation: &lt;name&gt;. Is it missing?" once per frame and returns before updating
     * {@code currentAnimationBuilder} ({@code :362}), so the controller re-evaluates the same builder as "changed"
     * forever and the tile shows whatever it was showing.
     * <p>
     * The hover and focus channels are safe by a different route - they can only ever be {@code hover}/{@code
     * hover_fadeout}/{@code focus} or {@code empty}, and the first three are only configured when
     * {@code ModelPreviewRegistry.hasHover/hasFocus} found them ({@code ModelPreviewAnimationState.configure:52-55})
     * - which is exactly why the check below has to cover the preview channel rather than lean on that reasoning.
     * <p>
     * The guard itself is the same question {@code ModelPreviewRegistry} already asks for the sibling
     * {@code hover}/{@code focus} channels, asked through the registry's own file lookup
     * ({@code client/gui/ModelPreviewRegistry.java:126-133}) rather than through a second copy of it.
     */
    private static PlayState playPreviewChannel(AnimationEvent<CustomPlayerEntity> event, String animationName) {
        CustomPlayerEntity animatable = event.getAnimatable();
        if (animatable.getPlayer() != null || animatable.getMainModel() == null) {
            return PlayState.STOP;
        }
        // The file to ask is the one the engine will read for this animatable - CustomPlayerEntity#getAnimation,
        // which is what CustomPlayerModel#getAnimationFileLocation hands the renderer
        // (client/model/CustomPlayerModel.java:128-133). It is deliberately NOT getMainModel(): that answers the
        // built-in default while the requested model's geometry is not yet in the engine's cache
        // (CustomPlayerEntity.java:236-242), i.e. a different file from the one this hand-over feeds - a GUI tile whose
        // model has not been built yet would then be refused its own preview_animation.
        net.minecraft.util.ResourceLocation modelId = com.fox.ysmu.util.ModelIdUtil
            .getModelIdFromMainId(getAnimationId(event));
        if (!com.fox.ysmu.client.gui.ModelPreviewRegistry.isPlayable(modelId, animationName)) {
            return PlayState.STOP;
        }
        // isPlayable is the port's own sentinel check and answers true for any other non-blank name, so the name is
        // still only a pack's word at this point. Ask the model's real animation set - the lookup
        // ModelPreviewRegistry already performs for the sibling hover/focus channels
        // (client/gui/ModelPreviewRegistry.java:126-133) - before handing the name over.
        if (!com.fox.ysmu.client.gui.ModelPreviewRegistry.hasAnimation(modelId, animationName)) {
            return PlayState.STOP;
        }
        return playLoopAnimation(event, animationName);
    }

    @NotNull
    public PlayState predicateMain(AnimationEvent<CustomPlayerEntity> event) {
        EntityPlayer player = event.getAnimatable()
            .getPlayer();
        if (player == null) {
            // Non-player animatables (NPCs and companions handed to YSM by another mod) have no player
            // state, so the player-typed state machine below can never match and the main controller would
            // stop outright - meaning such an entity never played walk/idle at all. Drive the same
            // locomotion states from the animatable's own entity instead.
            return predicateEntityLocomotion(event);
        }
        // The vehicle controller owns the riding pose, including the clip's leg and skirt bones.
        if (player.ridingEntity != null && player.ridingEntity.isEntityAlive()) {
            rememberMainState(player, "");
            return PlayState.STOP;
        }
        for (int i = Priority.HIGHEST; i <= Priority.LOWEST; i++) {
            if (!data.containsKey(i)) {
                continue;
            }
            LinkedList<AnimationState> states = data.get(i);
            for (AnimationState state : states) {
                if (state.getPredicate()
                    .test(player, event)) {
                    String animationName = state.getAnimationName();
                    if (!definesAnimation(event, animationName)) {
                        // The model does not define this state's animation. Handing it over anyway drives
                        // AnimationController#setAnimation into its "Could not load animation: ... Is it missing?"
                        // branch, which prints to stdout and leaves the controller with no fallback at all - so the
                        // model keeps whatever it was showing. For a model without `run` that is exactly "walking
                        // animates, sprinting does not". Fall through to the next matching state instead, which is
                        // what predicateEntityLocomotion has always done (a70479ad) and what playIfPresent does for
                        // the hold/swing controllers (D-A5).
                        warnMissingState(animationName, event);
                        continue;
                    }
                    ILoopType loopType = state.getLoopType();
                    // TacZ (upstream client/animation/predicate/PlayerMainPredicate.java:76-84): a gun in the main hand
                    // may override the state's clip with `tac:<state name>`; no such clip means the normal state plays.
                    PlayState gunMainAnimation = TACZCompat.playGunMainAnimation(event, animationName, loopType);
                    if (gunMainAnimation != null) {
                        rememberMainState(player, animationName);
                        return gunMainAnimation;
                    }
                    rememberMainState(player, animationName);
                    return playAnimation(event, animationName, loopType);
                }
            }
        }
        rememberMainState(player, "");
        return PlayState.STOP;
    }

    /**
     * The main controller's currently selected state, per player - upstream's {@code HumanoidStateTracker}
     * main-animation cache, which its {@code ctrl.<state>} queries test against
     * ({@code CtrlBinding#testCondition}, {@code client/animation/molang/CtrlBinding.java:136-141}).
     * <p>
     * Written by {@link #predicateMain} and read by the scripts of the controllers registered before `main`
     * (`pre_parallel`, `vehicle`, `pre_main`), so those see the previous frame's value. Upstream has the same
     * ordering, for the same reason: the cache is filled as the frame's controllers are processed in order.
     */
    private final Map<UUID, String> mainAnimationCache = new ConcurrentHashMap<>();

    private void rememberMainState(EntityPlayer player, String animationName) {
        if (animationName == null || animationName.isEmpty()) {
            mainAnimationCache.remove(player.getUniqueID());
        } else {
            mainAnimationCache.put(player.getUniqueID(), animationName);
        }
    }

    /**
     * The main controller's current state name for {@code player}, or {@code null} when no state matched this frame.
     * <p>
     * Upstream's {@code StateTracker#getMainAnimationCache()} read path: the {@code ctrl.<state>} binding answers from
     * it for <em>every</em> MoLang evaluation, not only while a pack script runs
     * ({@code client/animation/molang/CtrlBinding.java:129,136-141}). The script path passes its own copy in
     * {@code CtrlScriptBinding.Frame}; animation-file expressions have no frame and read this instead.
     */
    @Nullable
    public String mainStateOf(EntityPlayer player) {
        return mainAnimationCache.get(player.getUniqueID());
    }

    /**
     * Every registered main-state name. The {@code ctrl.<state>} script queries are keyed by this vocabulary, so it is
     * read off the state table rather than listing the names a second time.
     */
    public Set<String> registeredStateNames() {
        Set<String> names = new LinkedHashSet<>();
        for (LinkedList<AnimationState> states : data.values()) {
            for (AnimationState state : states) {
                names.add(state.getAnimationName());
            }
        }
        return names;
    }

    /** 控制脚本动态覆盖动画名的日志（每个 模型×槽位 只打一条，避免每帧刷屏）。 */
    private static final java.util.Set<String> LOGGED_CONTROL_SCRIPT = java.util.concurrent.ConcurrentHashMap
        .newKeySet();

    /** {@link #predicateSwing} 的解析诊断（每 玩家×手×解析结果 只打一条，见那里的说明）。 */
    private static final Set<String> SWING_TRACE = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * GeckoLib 控制器名 → wiki 的槽位名（{@code @player_ctrl_<槽位>.molang} 里那个槽位）。
     *
     * <p>
     * 两种命名都要认：OpenYSM 槽位形如 {@code player.pre_main} / {@code player.parallel_6}
     * （wiki 的控制器名把 {@code .} 换成 {@code _ctrl_}），legacy 控制器形如
     * {@code main_controller} / {@code use_controller} / {@code parallel_6_controller}。
     * 认不出（例如具名并行备用池 {@code pre_parallel_extra_0_controller}）返回 null ——
     * 它的槽位名要问运行时路由结果，这里不猜；{@link #controlSlotFor} 会用
     * {@link OpenYsmPlayerControllerRuntime#namedParallelControlSlot} 把这块补上。
     * </p>
     */
    @Nullable
    static String controlSlotName(@Nullable String geckoControllerName) {
        if (geckoControllerName == null || geckoControllerName.isEmpty()) {
            return null;
        }
        // 具名并行备用池（pre_parallel_extra_N_controller / parallel_extra_N_controller）是 YSMU
        // 的实现细节，模型里没有对应槽位名：要控制的是运行时路由到的**具名**槽位
        // （如 parallel_6），那个名字只有 OpenYsmPlayerControllerRuntime 知道，这里不猜。
        if (geckoControllerName.startsWith("pre_parallel_extra_")
            || geckoControllerName.startsWith("parallel_extra_")) {
            return null;
        }
        // 槽位后缀备用池（openysm_slot_extra_N_controller）同理：要控制的是运行时路由到的
        // player.<slot>_<后缀>（如 pre_main_mecha_mgr），名字只有运行时路由知道。
        if (geckoControllerName.startsWith(ControllerUtils.SLOT_EXTRA_CONTROLLER_PREFIX)) {
            return null;
        }
        if (ControllerUtils.HOVER_CONTROLLER.equals(geckoControllerName)) return "gui_hover";
        String armorSlot = OpenYsmPlayerControllerRuntime.armorSlotOf(geckoControllerName);
        if (armorSlot != null) return "armor_" + armorSlot;
        if (geckoControllerName.startsWith(ControllerUtils.FP_ARM_CATEGORY + ".")) {
            return geckoControllerName.startsWith(ControllerUtils.FP_ARM_PARALLEL_CONTROLLER_PREFIX + "extra_") ? null
                : geckoControllerName;
        }
        if (ControllerUtils.FOCUS_CONTROLLER.equals(geckoControllerName)) return "gui_focus";
        if (geckoControllerName.startsWith("player.")) {
            return geckoControllerName.substring("player.".length());
        }
        if (geckoControllerName.endsWith("_controller")) {
            return geckoControllerName.substring(0, geckoControllerName.length() - "_controller".length());
        }
        return null;
    }

    /**
     * 这一帧要交给动画控制脚本的槽位名：普通槽位由 {@link #controlSlotName} 从控制器名推导；
     * 具名并行备用池（{@code *_extra_N_controller}）的槽位名取决于**当前模型**的槽位表，
     * 只有 {@link OpenYsmPlayerControllerRuntime#namedParallelControlSlot} 知道，在这里补齐。
     * <p>
     * 不补的话，模型给具名并行槽位写的 {@code @player_ctrl_<槽位>.molang} 永远拿不到控制权：
     * 池控制器的谓词每帧先查脚本，查到的槽位名是 null，脚本阶段直接跳过。
     */
    @Nullable
    static String controlSlotFor(AnimationEvent<CustomPlayerEntity> event) {
        if (event == null || event.getController() == null) {
            return null;
        }
        String name = event.getController()
            .getName();
        String slot = controlSlotName(name);
        if (slot != null) {
            return slot;
        }
        // Upstream event programs are compiled independently of the optional legacy script interpreter.
        CustomPlayerEntity animatable = event.getAnimatable();
        ResourceLocation animId = animatable == null ? null : animatable.getAnimation();
        if (animId == null || !PackUserFunctions.hasBoundEvents()
            && (!Config.MOLANG_CONTROL_SCRIPTS || !MolangScriptRegistry.hasScripts(animId))) return null;
        if (OpenYsmPlayerControllerRuntime.isSlotExtraController(name)) {
            return OpenYsmPlayerControllerRuntime.slotExtraControlSlot(animId, name);
        }
        return OpenYsmPlayerControllerRuntime.namedParallelControlSlot(animId, name);
    }

    /**
     * 某个槽位的动画控制脚本本帧的决定 → {@code PlayState}；没有脚本/交回内置逻辑返回 null。
     *
     * <p>
     * 有决定时在这里就把动画播出去（走 {@link #playAnimation}，所以过渡时长、播放倍速、
     * 脚本里的循环类型都会生效），调用方直接返回该 {@code PlayState}。
     * </p>
     */
    @Nullable
    static PlayState applyControlScript(AnimationEvent<CustomPlayerEntity> event, @Nullable String slot) {
        if (!Config.MOLANG_CONTROL_SCRIPTS || event == null || slot == null || event.getAnimatable() == null) {
            return null;
        }
        CustomPlayerEntity animatable = event.getAnimatable();
        ResourceLocation animId = animatable.getAnimation();
        if (animId == null || !MolangScriptRegistry.hasScripts(animId)) {
            // 绝大多数模型没有任何 .molang 脚本：一次 map 查询就退出，不做后面的动画表查询。
            return null;
        }
        // The model's own clips plus the built-in default's through the store's fallback - the same set the merged file
        // held, asked through the store the rest of the animation path now reads (see
        // AnimationManager#ensureAnimationStore).
        AnimationStore store = ClientModelManager.animationStoreFor(animId);
        AnimationControlResult result = AnimationControlScripts.evaluate(animId, slot, () -> {
            EntityPlayer player = animatable.getPlayer();
            return player == null ? null
                : new OpenYsmScriptScope(player, event, animId, java.util.Collections.emptyList());
        });
        if (result == null) {
            return null;
        }
        EntityPlayer player = animatable.getPlayer();
        if (player == null) {
            return null;
        }
        AnimationControlResult.LoopType scriptLoop = result.loopType();
        ControlScriptDecision decision = decideControlScript(result, store, null, animId, slot);
        if (decision == null) {
            return null;
        }
        if (decision.stop) {
            applyControlScriptStop(animId, slot, event, decision.reset);
            return PlayState.STOP;
        }
        if (result.action() == AnimationControlResult.Action.PAUSE) {
            if (result.indicateReload() && event.getController() != null) {
                event.getController()
                    .markNeedsReload();
            }
            return PlayState.PAUSE;
        }
        if (decision.animationName == null) {
            return null;
        }
        ILoopType loopType = loopTypeOf(scriptLoop);
        // wiki：若要重载当前动画，必须在 ctrl.set_animation **之前**调用 ctrl.indicate_reload ——
        // 同名动画否则会被忽略。所以在 playAnimation 之前 markNeedsReload，让 setAnimation 的
        // "同名但 needsAnimationReload" 分支走重载。
        if (decision.indicateReload && event.getController() != null) {
            event.getController()
                .markNeedsReload();
        }
        PlayState state = loopType == null ? playAnimation(event, decision.animationName)
            : playAnimation(event, decision.animationName, loopType);
        // 过渡时长放在 playAnimation 之后：applyMolangPlaybackHints 可能用静态提取的 map 设过它，
        // 而脚本本帧真正执行出来的值更权威。
        if (decision.transitionSeconds != null && decision.transitionSeconds >= 0.0d && event.getController() != null) {
            event.getController().transitionLengthTicks = decision.transitionSeconds * 20.0d;
        }
        return state;
    }

    /** 脚本给出的循环类型 → GeckoLib 的 loop 类型；没写（null）返回 null（用动画自带的）。 */
    @Nullable
    private static ILoopType loopTypeOf(@Nullable AnimationControlResult.LoopType type) {
        if (type == null) {
            return null;
        }
        switch (type) {
            case LOOP:
                return ILoopType.EDefaultLoopTypes.LOOP;
            case PLAY_ONCE:
                return ILoopType.EDefaultLoopTypes.PLAY_ONCE;
            case HOLD_ON_LAST_FRAME:
                return ILoopType.EDefaultLoopTypes.HOLD_ON_LAST_FRAME;
            default:
                return null;
        }
    }

    /** 控制脚本对本帧的决定：要播哪个动画、要不要中止当前动画、要不要重置控制器状态。 */
    static final class ControlScriptDecision {

        @Nullable
        final String animationName;
        /** {@code state_stop} / {@code ctrl.reset}：中止当前动画（{@code PlayState.STOP}）。 */
        final boolean stop;
        /** {@code ctrl.reset}：同时清掉该槽位的控制器运行时状态（回到初始状态）。 */
        final boolean reset;
        /**
         * 脚本**本帧**给的过渡时长（秒，{@code ctrl.set_beginning_transition_length}）；null = 没给。
         * <p>
         * 注册期静态提取的 {@code MOLANG_TRANSITION_MAP} 只能绑定字面量动画名，动态算出来的
         * 名字绑不上 —— 这个字段是那条路径的补充。
         */
        @Nullable
        final Double transitionSeconds;
        /**
         * 脚本**本帧**调用了 {@code ctrl.indicate_reload}。wiki 明确要求它在
         * {@code ctrl.set_animation} **之前**调用才生效（否则同名动画会被忽略而不是重载），
         * 所以应用方必须先 markNeedsReload 再播。
         */
        final boolean indicateReload;

        ControlScriptDecision(@Nullable String animationName, boolean stop, boolean reset) {
            this(animationName, stop, reset, null, false);
        }

        ControlScriptDecision(@Nullable String animationName, boolean stop, boolean reset,
            @Nullable Double transitionSeconds, boolean indicateReload) {
            this.animationName = animationName;
            this.stop = stop;
            this.reset = reset;
            this.transitionSeconds = transitionSeconds;
            this.indicateReload = indicateReload;
        }
    }

    /**
     * 控制脚本结果 → 本帧决定（纯逻辑，便于单测）；副作用只在
     * {@link #applyControlScriptStop} 里做。
     *
     * <p>
     * 规则：只在**明确的 {@code state_continue} + 具体动画名 + 该动画确实存在于模型里**时
     * 覆盖调用方的目标；{@code state_bypass}/{@code NONE}/脚本报错/动画不存在一律返回 null，
     * 让调用方沿用内置逻辑与静态映射 —— 开启这个功能不会把本来能动的模型弄坏。
     * </p>
     */
    @Nullable
    static ControlScriptDecision decideControlScript(AnimationControlResult result, @Nullable AnimationStore store,
        @Nullable String fallbackName, ResourceLocation animId, String slot) {
        if (result == null) {
            return null;
        }
        AnimationControlResult.Action action = result.action();
        String name = result.animationName();
        if (result.reset()) {
            // wiki：ctrl.reset = 立刻重置控制器至初始状态、粗暴中止当前动画，并含 indicate_reload。
            if (Config.DEBUG_CONTROLLER && LOGGED_CONTROL_SCRIPT.add(animId + "|" + slot + "|reset")) {
                ysmu.LOG.info(
                    "[YSMU-CTRLSCRIPT] {} slot '{}' ctrl.reset -> aborting the current animation and resetting the "
                        + "controller state",
                    animId,
                    slot);
            }
            return new ControlScriptDecision(null, true, true);
        }
        if (action == AnimationControlResult.Action.PAUSE) {
            // The GeckoLib controller advances the clip while suppressing this frame's keyframe actions and bone
            // output, matching YSM CodedAnimationController.java:91-95.
            if (Config.DEBUG_CONTROLLER && LOGGED_CONTROL_SCRIPT.add(animId + "|" + slot + "|pause")) {
                ysmu.LOG.info("[YSMU-CTRLSCRIPT] {} slot '{}' -> state_pause", animId, slot);
            }
            return new ControlScriptDecision(null, false, false);
        }
        if (action == AnimationControlResult.Action.STOP) {
            // Upstream CodedAnimationController.java:81-97 enters its ending transition after state_stop.
            // The vendored processor starts its bind-pose reset at the current seekTime, so the default three-tick
            // reset is the 1.7.10 equivalent of that ending transition.
            if (Config.DEBUG_CONTROLLER && LOGGED_CONTROL_SCRIPT.add(animId + "|" + slot + "|stop")) {
                ysmu.LOG
                    .info("[YSMU-CTRLSCRIPT] {} slot '{}' -> state_stop (three-tick fade to bind pose)", animId, slot);
            }
            return new ControlScriptDecision(null, true, false);
        }
        if (store != null && name != null && !store.contains(name)) {
            // 脚本算出了一个模型里不存在的动画：不覆盖（否则看起来像"动画丢了"）。
            if (Config.DEBUG_CONTROLLER && LOGGED_CONTROL_SCRIPT.add(animId + "|" + slot + "|missing")) {
                ysmu.LOG.info(
                    "[YSMU-CTRLSCRIPT] {} slot '{}' set_animation('{}') but that animation is not in the file; keeping '{}'",
                    animId,
                    slot,
                    name,
                    fallbackName);
            }
            return null;
        }
        if (action != AnimationControlResult.Action.CONTINUE || name == null) {
            // bypass / NONE：脚本明确要求交回内置逻辑。
            return null;
        }
        if (!name.equals(fallbackName) && Config.DEBUG_CONTROLLER
            && LOGGED_CONTROL_SCRIPT.add(animId + "|" + slot + "|override|" + name)) {
            if (fallbackName == null) {
                ysmu.LOG.info("[YSMU-CTRLSCRIPT] {} slot '{}' -> '{}'", animId, slot, name);
            } else {
                ysmu.LOG.info(
                    "[YSMU-CTRLSCRIPT] {} slot '{}' -> '{}' (script overrides static mapping '{}')",
                    animId,
                    slot,
                    name,
                    fallbackName);
            }
        }
        return new ControlScriptDecision(name, false, false, result.transitionSeconds(), result.indicateReload());
    }

    /**
     * 应用 {@code ctrl.reset} / {@code state_stop}：中止当前动画，并（reset 时）清掉该槽位的
     * 控制器运行时状态，让内置逻辑从初始状态重新评估。
     */
    private static void applyControlScriptStop(ResourceLocation animId, String slot,
        AnimationEvent<CustomPlayerEntity> event, boolean reset) {
        if (event != null && event.getController() != null) {
            // CodedAnimationController.java:84-98,191-193 resets immediately only for ctrl.reset.
            if (reset) event.getController()
                .resetPlayback();
            else event.getController()
                .markNeedsReload();
        }
        if (!reset || animId == null || event == null) {
            return;
        }
        EntityPlayer player = event.getAnimatable() == null ? null
            : event.getAnimatable()
                .getPlayer();
        if (player != null) {
            // 这里只给得出 wiki 槽位名（如 parallel_6）；clearControllerState 内部会把
            // player. 前缀 / _controller 后缀归一化后再匹配，因此具名并行备用池承载的
            // 槽位（运行时键是 player.parallel_6 或短名）也能被 reset 到。
            OpenYsmPlayerControllerRuntime.clearControllerState(player.getUniqueID(), animId, "player." + slot);
        }
    }

    /** HybridAnimationController.java:86-102 selects an authored state before evaluating a coded hook. */
    public AnimationController.IAnimationPredicate<CustomPlayerEntity> scripted(
        AnimationController.IAnimationPredicate<CustomPlayerEntity> fallback) {
        return event -> predicateWithPackScript(event, fallback::test);
    }

    // PlayerControllerCollection.java:33-77. Cap and the two UI slots are coded-only controllers.
    static boolean hybridSlot(String name) {
        return !ControllerUtils.CAP_CONTROLLER.equals(name) && !ControllerUtils.HOVER_CONTROLLER.equals(name)
            && !ControllerUtils.FOCUS_CONTROLLER.equals(name);
    }

    /** The coded branch invokes one bound script, then its predicate on bypass (CodedAnimationController:68-77). */
    public PlayState predicateWithPackScript(AnimationEvent<CustomPlayerEntity> event,
        Function<AnimationEvent<CustomPlayerEntity>, PlayState> fallback) {
        var animatable = event.getAnimatable();
        EntityPlayer player = animatable.getQueryPlayer();
        var controller = event.getController();
        if (player == null || controller == null) return fallback.apply(event);
        String controllerName = controller.getName();
        if (hybridSlot(controllerName)) {
            PlayState authored = OpenYsmPlayerControllerRuntime.tryApply(event);
            if (authored != null) {
                if (ControllerUtils.MAIN_CONTROLLER.equals(controllerName)) rememberMainState(player, "");
                return authored;
            }
        }
        boolean ui = animatable instanceof CustomGuiPlayerEntity;
        try (var sound = MolangSoundContext.push(
            ui ? animatable : player,
            player,
            animatable.getMainModel(),
            controller.getPlaybackOwnerToken(),
            ui,
            controller.allowsEmitting())) {
            return codedPredicate(event, player, controllerName, fallback);
        }
    }

    private PlayState codedPredicate(AnimationEvent<CustomPlayerEntity> event, EntityPlayer player,
        String controllerName, Function<AnimationEvent<CustomPlayerEntity>, PlayState> fallback) {
        // Upstream CodedAnimationController.java:140-145,113-121,68-76 binds the first program once and
        // calls the predicate directly when absent. Our shared controllers resolve the current model's
        // slots at evaluation time. Skip name conversion when neither interpreter can supply a program.
        if (controllerName == null) return fallback.apply(event);
        boolean arm = controllerName.startsWith(ControllerUtils.FP_ARM_CATEGORY + ".");
        boolean hooks = PackUserFunctions.hasBoundEvents();
        if (!hooks
            && (arm || !Config.MOLANG_CONTROL_SCRIPTS || !MolangScriptRegistry.hasScripts(getAnimationId(event))))
            return fallback.apply(event);
        String slot = controlSlotFor(event);
        // An unassigned pool controller has no upstream event name. Its synthetic name must never be dispatched.
        if (slot == null) return fallback.apply(event);
        PackFunctionScript script = hooks ? PackUserFunctions.scriptForController(arm ? slot : "player." + slot) : null;
        if (script == null) {
            // Only use the compatibility interpreter when no compiled hook was selected.
            // CodedAnimationController.java:70-78 delegates bypass directly to the predicate.
            PlayState legacy = arm ? null : applyControlScript(event, slot);
            return legacy == null ? fallback.apply(event) : legacy;
        }
        PlayState scripted = CtrlScriptBinding.evaluate(
            script,
            GeckoLibCache.getInstance().parser,
            player,
            event.getController(),
            mainStateOf(player),
            // The animation file id the engine will read for this controller's animatable
            // (CustomPlayerModel#getAnimationFileLocation -> CustomPlayerEntity#getAnimation). `ctrl.set_animation`
            // carries only a name, so without this the script path cannot tell a clip the model declares from one it
            // does not - see CtrlScriptBinding.SetAnimationFunction.
            getAnimationId(event));
        return scripted == null ? fallback.apply(event) : scripted;
    }

    /** States already reported as missing, so a state evaluated every frame warns once per model. */
    private static final java.util.Set<String> REPORTED_MISSING_STATES = java.util.concurrent.ConcurrentHashMap
        .newKeySet();

    /**
     * Whether the model defines an animation, answering {@code true} when its animation file is unknown.
     * <p>
     * Fail-open on purpose: {@link #hasAnimation} answers {@code false} for an unknown file, which is right where a
     * caller can stop, but in the main state loop it would skip every state and freeze a model whose animations simply
     * had not been registered yet.
     */
    private static boolean definesAnimation(AnimationEvent<CustomPlayerEntity> event, String animationName) {
        AnimationStore store = ensureAnimationStore(event);
        return store == null || store.contains(animationName);
    }

    /**
     * The animation store for this event, installing the model's animations first if they are still parked.
     * <p>
     * A model's animations are installed on first use rather than at registration, and both of the lookups below
     * *decide* whether anything will ever ask the engine for an animation: {@link #hasAnimation} gates the non-player
     * locomotion states, so a model whose animations were never installed would answer "no" to every state, select
     * nothing, and never reach the engine lookup that would have installed them. Asking here closes that loop.
     * <p>
     * The store answers for this model's own clips <em>and</em>, through its fallback pointer, for the built-in
     * default's - the same set the merged animation file held after the default was inserted into it, without the
     * copy ({@code client/animation/store/AnimationStore.java}, {@code ClientModelManager#animationStoreFor}).
     * {@link AnimationStore#contains} keeps the old map test's answer exactly, including the {@code empty} asymmetry:
     * the built-in no-op clip is answered by {@link AnimationStore#get} but is not a declared name, which is what these
     * checks have always asked.
     */
    @Nullable
    private static AnimationStore ensureAnimationStore(AnimationEvent<CustomPlayerEntity> event) {
        CustomPlayerEntity animatable = event.getAnimatable();
        // Keyed on the model: getAnimation() answers with the built-in default until this model's own animations
        // exist, so resolving the animation id first would install the wrong model's payload.
        ClientModelManager.ensureAnimations(animatable.getMainModel());
        return ClientModelManager.animationStoreFor(getAnimationId(event));
    }

    /** Whether the model backing this animation event actually defines the named animation. */
    private static boolean hasAnimation(AnimationEvent<CustomPlayerEntity> event, String animationName) {
        AnimationStore store = ensureAnimationStore(event);
        return store != null && store.contains(animationName);
    }

    /**
     * Whether {@code event}'s model can actually play the extra-animation request {@code name} - the test upstream runs
     * before it lights its flag: {@code client/entity/CustomPlayerEntity#playExtraAnimation}
     * ({@code tmp/YesSteveModel-dev-1.20 .../client/entity/CustomPlayerEntity.java:91-103}) only assigns the name and
     * sets {@code isPlayingExtraAnimation} when {@code getAnimation(animationName) != null}, and clears the flag
     * otherwise.
     *
     * <p>
     * The caller is {@code OpenYsmControllerExpressionEvaluator#isPlayingExtraAnimation}, i.e. the source of
     * {@code ctrl.playing_extra_animation}. That flag is written by the <em>server</em> ({@code SetPlayAnimation},
     * {@code /ysm play}) and is never cleared when the client switches models, so it can accompany a name the current
     * model does not declare. Answering the flag alone then claimed an extra animation was playing for ever, which shut
     * the packs' {@code 空闲 -> 待机} gate ({@code 待机} holds the idle pose, {@code 空闲} is a 0-bone clip) and left the
     * model in its bind pose.
     *
     * <p>
     * Answering through {@link #hasAnimation} - the same existence test {@link #playParallelIfPresent} and
     * {@code playIfPresent} use, so the condition and the hand-over answer alike - makes "no answer available yet" a
     * conservative {@code false}: while the model's animations are still parked nothing is claimed, and the answer
     * turns true by itself on the frame the store is installed, so this can never be wrong for longer than the model
     * takes to load. A blank name is not a request at all, and an animatable that is not this port's player entity has
     * no model to ask, so both are {@code false}.
     */
    public static boolean canPlayExtraAnimation(@Nullable AnimationEvent<?> event, @Nullable String name) {
        if (event == null || StringUtils.isBlank(name)) {
            return false;
        }
        if (!(event.getAnimatable() instanceof CustomPlayerEntity)) {
            return false;
        }
        @SuppressWarnings("unchecked")
        AnimationEvent<CustomPlayerEntity> playerEvent = (AnimationEvent<CustomPlayerEntity>) event;
        return hasAnimation(playerEvent, name);
    }

    private static void warnMissingState(String animationName, AnimationEvent<CustomPlayerEntity> event) {
        String key = getAnimationId(event) + "|" + animationName;
        if (!REPORTED_MISSING_STATES.add(key)) {
            return;
        }
        ysmu.LOG.warn(
            "Model {} does not define the '{}' state; the next matching state is used instead, so that state falls "
                + "back rather than leaving the main controller without an animation",
            getAnimationId(event),
            animationName);
    }

    /**
     * Animation for a non-player animatable, in the order the answers are trusted.
     * <p>
     * A host mod that owns the animation logic for the entity - Touhou Little Maid decides a maid's clip from
     * its own priority table, {@code sit} included - pushes the single resulting clip through
     * {@code EntityAnimationApi}. That clip wins outright: the host has already resolved every rule this
     * method could re-derive, and the clip is replayed with the loop mode the host asked for.
     * <p>
     * Otherwise the model's own seat and locomotion states are used, and only states the model actually
     * defines are selected, so a model without {@code run}/{@code walk}/{@code idle} keeps the controller
     * stopped instead of being handed a missing animation.
     */
    @NotNull
    private PlayState predicateEntityLocomotion(AnimationEvent<CustomPlayerEntity> event) {
        EntityLivingBase entity = event.getAnimatable()
            .getEntity();
        if (entity == null) {
            return PlayState.STOP;
        }
        // A-05 / A-06③: a non-player animatable never reaches AnimationRegister#setParserValue (it takes an
        // EntityPlayer), so this is where the per-frame MoLang context - current entity plus per-axis movement -
        // is published. The player branch publishes the same context in setParserValue, which runs before any
        // controller is evaluated. The model id travels with it so ysm.play_sound resolves against the right pack.
        MolangFrameContext.begin(
            entity,
            event.getAnimatable() == null ? null
                : event.getAnimatable()
                    .getMainModel(),
            event.getRenderContext());
        // The pack's own scripts resolve fn.<name> against the frame's model; a non-player animatable never reaches
        // AnimationRegister#setParserValue, so this is its publish point.
        PackUserFunctions.begin(
            event.getAnimatable() == null ? null
                : event.getAnimatable()
                    .getMainModel());
        // Already resolved by whoever owns the animation logic for this entity; replay it verbatim.
        EntityClips.Clip pushed = EntityClips.get(entity);
        String animationName;
        ILoopType loopType = ILoopType.EDefaultLoopTypes.LOOP;
        if (pushed != null && hasAnimation(event, pushed.getName())) {
            animationName = pushed.getName();
            loopType = pushed.getLoopType();
        } else {
            String heldAnimation = findEntityHoldAnimation(event, entity);
            if (heldAnimation != null) {
                return playLoopAnimation(event, heldAnimation);
            }
            if (entity instanceof EntityTameable && ((EntityTameable) entity).isSitting()
                && hasAnimation(event, "sit")) {
                animationName = "sit";
                loopType = ILoopType.EDefaultLoopTypes.HOLD_ON_LAST_FRAME;
            } else if (entity.onGround && entity.isSprinting() && hasAnimation(event, "run")) {
                animationName = "run";
            } else if (entity.onGround && Math.abs(event.getLimbSwingAmount()) > 0.05F && hasAnimation(event, "walk")) {
                animationName = "walk";
            } else if (hasAnimation(event, "idle")) {
                animationName = "idle";
            } else {
                return PlayState.STOP;
            }
        }
        // Upstream YsmMaidMainPredicate lets the held gun override the selected main clip.
        PlayState gunMainAnimation = TACZCompat.playGunMainAnimation(event, animationName, loopType);
        return gunMainAnimation == null ? playAnimation(event, animationName, loopType) : gunMainAnimation;
    }

    public PlayState predicateOffhandHold(AnimationEvent<CustomPlayerEntity> event) {
        EntityPlayer player = event.getAnimatable()
            .getPlayer();
        if (player == null) {
            return PlayState.STOP;
        }

        // A-01: 1.7.10 has no vanilla offhand slot (Backhand provides it). With Backhand present an *empty*
        // offhand must still reach ConditionalHold#doTest so it can answer `hold_offhand:empty`, so the
        // "offhand must hold something" precondition is gone; the slot's existence is what is checked now.
        if (!BackhandCompat.isBackhandLoaded()) {
            // Without the off-hand slot there is no off-hand pose to hold.
            return PlayState.STOP;
        }
        if (checkSwingAndUse(player, false)) {
            // TiCon 十字弩已装填 → 显示副手蓄能待机动画（参考库同一分支：
            // reference branch AnimationManager.java:1258-1264）。
            if (com.fox.ysmu.compat.TinkersCrossbowCompat.isCrossbowLoaded(BackhandCompat.getOffhandItem(player))) {
                PlayState charged = playCompatIfPresent(
                    event,
                    "hold_offhand:charged_crossbow",
                    ILoopType.EDefaultLoopTypes.LOOP);
                if (charged != PlayState.STOP) {
                    return charged;
                }
            }
            if (event.getController() instanceof HandItemController hand) {
                hand.observe(BackhandCompat.getOffhandItem(player));
            }
            return playCompatIfPresent(
                event,
                findHoldAnimation(event, player, false),
                ILoopType.EDefaultLoopTypes.LOOP);
        }
        // A-07: upstream answers PAUSE here, not STOP (client/animation/predicate/OffhandPredicate.java:27-29).
        // Stopping made the off-hand clip reload mid-swing; pause yields the pose while advancing silently.
        return PlayState.PAUSE;
    }

    public PlayState predicateMainhandHold(AnimationEvent<CustomPlayerEntity> event) {
        EntityPlayer player = event.getAnimatable()
            .getPlayer();
        if (player == null) {
            EntityLivingBase entity = event.getAnimatable()
                .getEntity();
            if (entity == null || !TACZCompat.isMainhandHoldingGun(entity)) {
                return PlayState.STOP;
            }
            if (entity.isSwingInProgress) {
                return PlayState.PAUSE;
            }
            PlayState gunHoldAnimation = TACZCompat.playGunHoldAnimation(entity.getHeldItem(), event);
            return gunHoldAnimation == null ? PlayState.STOP : gunHoldAnimation;
        }
        // Upstream MainhandPredicate#test:78-83 yields first, then asks the gun channel, then the crossbow/fishing
        // branches, then the held-item conditions. The yield is the port's checkSwingAndUse (it also folds in
        // Backhand's off-hand swing bookkeeping).
        if (!checkSwingAndUse(player, true)) {
            // A-07: upstream answers PAUSE here, not STOP (client/animation/predicate/MainhandPredicate.java:31-33).
            // Stopping made the held-item clip reload mid-swing; pause yields the pose while advancing silently.
            return PlayState.PAUSE;
        }
        // TacZ hold channel (upstream MainhandPredicate.java:35-38): tac:hold/aim/run/climb:<type> while a gun is held.
        PlayState gunHoldAnimation = TACZCompat.playGunHoldAnimation(player.getHeldItem(), event);
        if (gunHoldAnimation != null) {
            return gunHoldAnimation;
        }
        // 1.7.10 没有**原版**弩（Items.CROSSBOW / CrossbowItem.isCharged 不存在），但 Tinkers' Construct
        // 的十字弩就是 1.7.10 上的那把弩：装填状态在物品 NBT（InfiTool.Loaded）里，
        // TinkersCrossbowCompat 读它。所以蓄能待机分支不是"不可能命中"，而是走 TiCon 这一路。
        // (reference branch AnimationManager.java:1313-1319；参考库把这条判断放在同一位置)
        if (com.fox.ysmu.compat.TinkersCrossbowCompat.isCrossbowLoaded(player.getHeldItem())) {
            PlayState charged = playCompatIfPresent(
                event,
                "hold_mainhand:charged_crossbow",
                ILoopType.EDefaultLoopTypes.LOOP);
            if (charged != PlayState.STOP) {
                return charged;
            }
        }
        if (player.fishEntity != null) {
            // D-A5: exist-checked, so a model without `hold_mainhand:fishing` gets STOP instead of driving
            // AnimationController#setAnimation into its "Could not load animation" branch every frame.
            return playCompatIfPresent(event, "hold_mainhand:fishing", ILoopType.EDefaultLoopTypes.LOOP);
        }

        // A-01: the "main hand must hold something" precondition is gone - an empty hand now reaches
        // ConditionalHold#doTest, which answers `hold_mainhand:empty` (1.20.1 MainHandHoldPredicate does the same).
        if (event.getController() instanceof HandItemController hand) hand.observe(player.getHeldItem());
        return playCompatIfPresent(event, findHoldAnimation(event, player, true), ILoopType.EDefaultLoopTypes.LOOP);
    }

    /**
     * The TacZ one-shot channel, upstream {@code client/animation/predicate/GunFirePredicate.java:15-33}: reload &gt;
     * melee &gt; fire, on its own controller so a clip with a recovery tail can run past the transition
     * ({@code CustomPlayerEntity} registers it only when TacZ is installed, like upstream's
     * {@code PlayerControllerCollection.java:50-52}).
     */
    @NotNull
    public PlayState predicateGunFire(AnimationEvent<CustomPlayerEntity> event) {
        EntityLivingBase entity = event.getAnimatable()
            .getEntity();
        if (entity == null) {
            return PlayState.STOP;
        }
        if (!entity.isSwingInProgress && !(entity instanceof EntityPlayer && ((EntityPlayer) entity).isUsingItem())) {
            PlayState result = TACZCompat.playGunOnceAnimation(entity.getHeldItem(), event);
            return result == null ? PlayState.STOP : result;
        }
        return PlayState.STOP;
    }

    public PlayState predicateSwing(AnimationEvent<CustomPlayerEntity> event) {
        EntityPlayer player = event.getAnimatable()
            .getPlayer();
        if (player == null) {
            return PlayState.STOP;
        }
        // 1.7.10: 剑/盾右键格挡会触发 isSwingInProgress，但不应播放挥动动画。
        // 依据 SOURCE OpenYsmPlayerControllerRuntime.java:1557-1566：格挡期间把 swing /
        // swing_sword 清零，不让 OpenYSM 控制器播放挥动动画；内置模型没有 OpenYSM 控制器
        // 或已转入 ysm-builtin 时，才在这里处理原版挥动。
        // 上游没有对应机制：1.20 的 SwingPredicate.java:50 只看 entity.swinging，而 1.20 的盾牌
        // 格挡不会把它置起；1.7.10 的右键格挡会（Minecraft.java:1532 的 swingItem()）。
        if (swingMustYieldToBlocking(com.fox.ysmu.compat.BlockingCompat.isBlocking(player))) {
            // 连挥动沿的采样一起清掉：解格挡后第一次挥动必须被 markSwingStart 认成新沿。
            swingProgressByPlayer.remove(player.getUniqueID());
            return PlayState.STOP;
        }
        if (!player.isSwingInProgress) {
            swingProgressByPlayer.remove(player.getUniqueID());
            // Upstream SwingPredicate.java:50-70: keep the current one-shot running through its authored tail.
            return PlayState.CONTINUE;
        }
        if (!player.isPlayerSleeping()) {
            if (markSwingStart(player)) {
                event.getController().shouldResetTick = true;
                event.getController()
                    .markNeedsReload();
                event.getController()
                    .adjustTick(0);
                if (Config.DEBUG_CONTROLLER) {
                    // One line per new swing, whatever the model: the swing clips carry their own tick-0 timeline
                    // instructions that drive the per-swing variation (`v.qh` / `v.qh2` cycle 1-2-3, `v.random`), so
                    // reading them at the edge says whether those instructions actually re-ran. A model whose
                    // controller set has no `post_swing` prints nothing from the controller-side diagnostic, which is
                    // exactly the models most likely to be missed.
                    ysmu.LOG.info(
                        "[YSMU-SWING-VARS] qh={} qh2={} random={} jump={} swing_sword={}",
                        software.bernie.geckolib3.core.molang.MolangPhysicsRuntime.getVariable("v.qh", Double.NaN),
                        software.bernie.geckolib3.core.molang.MolangPhysicsRuntime.getVariable("v.qh2", Double.NaN),
                        software.bernie.geckolib3.core.molang.MolangPhysicsRuntime.getVariable("v.random", Double.NaN),
                        software.bernie.geckolib3.core.molang.MolangPhysicsRuntime.getVariable("v.jump", Double.NaN),
                        software.bernie.geckolib3.core.molang.MolangPhysicsRuntime
                            .getVariable("v.swing_sword", Double.NaN));
                }
            }
            boolean isMainHand = BackhandCompat.swingingArm(player);
            String conditionalAnimation = findSwingAnimation(event, player, isMainHand);
            String fallbackAnimation = isMainHand ? "swing_hand" : "swing_offhand";
            if (Config.DEBUG_CONTROLLER) {
                // 一次挥动一行，回答"为什么没看见挥动动画"：是判定没到这一步、条件名解析不出来，还是名字不在模型里。
                // 名称与存在性一起记，因为两者都会让控制器停在旧动画且不报错（unconditional 分支照上游不查存在性）。
                String key = player.getEntityId() + "|" + isMainHand + "|" + conditionalAnimation;
                if (SWING_TRACE.add(key) && SWING_TRACE.size() <= 64) {
                    ysmu.LOG.info(
                        "[YSMU-SWING] swinging={} mainHand={} conditional='{}' conditionalPresent={} fallback='{}' fallbackPresent={}",
                        player.isSwingInProgress,
                        isMainHand,
                        conditionalAnimation,
                        hasAnimation(event, conditionalAnimation),
                        fallbackAnimation,
                        hasAnimation(event, fallbackAnimation));
                }
            }
            if (StringUtils.isNoneBlank(conditionalAnimation)) {
                return playCompatAnimation(event, conditionalAnimation, ILoopType.EDefaultLoopTypes.PLAY_ONCE);
            }
            // A-02: the offhand fallback name is `swing_offhand` (1.20.1 ItemHoldAnimationPredicate), and both
            // fallbacks go through the exist-check so a model without them stops instead of spamming the log.
            return playCompatIfPresent(event, fallbackAnimation, ILoopType.EDefaultLoopTypes.PLAY_ONCE);
        }
        return PlayState.CONTINUE;
    }

    /**
     * 格挡中的挥动抑制：true = 本帧 {@code swing_controller} 必须放弃挥动动画。
     * <p>
     * 依据 SOURCE 的抑制分支（{@code OpenYsmPlayerControllerRuntime.java:1557-1566}）：格挡期间把
     * {@code swing} / {@code swing_sword} 清零，不让控制器播放挥动动画。上游没有对应机制
     * （1.20 的 {@code SwingPredicate.java:50} 只看 {@code entity.swinging}），这条是 1.7.10 专属：
     * 右键格挡会置起 {@code isSwingInProgress}（{@code Minecraft.java:1532}）。
     * </p>
     * <p>
     * 做成纯谓词是为了可单测：调用点 {@link #predicateSwing} 需要完整的 {@code AnimationEvent} /
     * {@code CustomPlayerEntity} 客户端上下文，而 {@link com.fox.ysmu.compat.BlockingCompat#isBlocking}
     * 自己也没法在测试 JVM 里跑 —— 它的第三条兜底路径解引用 {@code Minecraft.getMinecraft()}
     * （测试里是 null），"未格挡"那一半必然 NPE。所以 {@code SwingBlockingSuppressionTest}
     * 锁的是这条规则本身。
     * </p>
     */
    static boolean swingMustYieldToBlocking(boolean blocking) {
        return blocking;
    }

    private boolean markSwingStart(EntityPlayer player) {
        UUID playerId = player.getUniqueID();
        if (!player.isSwingInProgress) {
            swingProgressByPlayer.remove(playerId);
            return false;
        }
        int currentProgress = player.swingProgressInt;
        Integer previousProgress = swingProgressByPlayer.put(playerId, currentProgress);
        return previousProgress == null || currentProgress < previousProgress;
    }

    /**
     * The {@code use_controller}: the model's use pose, and - in 1.7.10 - its block pose.
     *
     * <p>
     * 上游没有"格挡"这条独立分支：{@code UsePredicate.java:24-47} 只问 {@code entity.isUsingItem()}
     * 一次，1.20 的盾牌格挡本身就是"正在使用物品"（{@code LivingEntity#startUsingItem}），
     * 于是格挡自然落到 use 分支；挥动动画由 {@code MainhandPredicate#checkSwingAndUse:78-83} 让位。
     * 1.7.10 没有盾牌物品类，Battlegear2 的格挡标记（以及右键兜底）可以完全不进
     * {@code isUsingItem()}，所以"格挡也算在用物品"这一步必须显式写出来 —— 这就是 SOURCE
     * {@code AnimationManager.java:1474-1515} 的形状：{@code isUsingItem || isBlocking}，条件动画与
     * 回退名都用 {@code HOLD_ON_LAST_FRAME} 播（格挡是一个姿态，不是一个循环），回退名在格挡时
     * 走 {@link #playBlockingAnimation}。
     *
     * <p>
     * 与 SOURCE 的一处差异，是本树既有结构决定的，不是遗漏：回退名先过 {@link #hasAnimation} ——
     * 本仓对每个"模型未必定义"的名字都这样判（{@link #playIfPresent} 一族）。SOURCE 直接播
     * {@code use_mainhand}，而多数 1.7.10 模型只定义 {@code use_mainhand$<id>} 之类的条件名，
     * 无条件播缺失名会把 {@code AnimationController#setAnimation} 打进 "Could not load animation"
     * 分支并留下一个没有回退的控制器。名字缺失时这里返回 {@link PlayState#STOP} 并顺手清掉本帧
     * 状态，让尾迹计数器当帧就归零 —— 与"动画结束"是同一个结尾，而不是又起一段 5 tick 空转。
     * <p>
     * 格挡保留宿主适配的 HOLD_ON_LAST_FRAME；普通使用走上游 UsePredicate.java:35-47 的来源版本兼容规则。
     */
    public PlayState predicateUse(AnimationEvent<CustomPlayerEntity> event) {
        EntityPlayer player = event.getAnimatable()
            .getPlayer();
        if (player == null) {
            return PlayState.STOP;
        }
        // SOURCE AnimationManager.java:1474-1477: 使用物品，或 TiCon 十字弩正在装填（1.7.10 的
        // "拉弦"没有 isUsingItem 标志），或正在格挡；睡觉时不播。
        boolean isUsingItem = (player.isUsingItem()
            || com.fox.ysmu.compat.TinkersCrossbowCompat.isCrossbowReloading(player.getHeldItem()))
            && !player.isPlayerSleeping();
        boolean isBlocking = com.fox.ysmu.compat.BlockingCompat.isBlocking(player);
        UUID playerId = player.getUniqueID();

        if (isUsingItem || isBlocking) {
            // 格挡期间每帧重置尾迹：标志消失后再放行 5 帧（SOURCE :1487）。
            // UsePredicate.java:24-50 ends ordinary use immediately. Only the 1.7.10 blocking flag needs a tail.
            if (isBlocking) blockingTailTicks.put(playerId, BLOCKING_TAIL_TICKS);
            else blockingTailTicks.remove(playerId);

            boolean needReset = isUsingItem && markUseStart(player);
            if (needReset || isBlocking && event.getController()
                .getAnimationState() == software.bernie.geckolib3.core.AnimationState.Stopped) {
                event.getController().shouldResetTick = true;
                event.getController()
                    .markNeedsReload();
                event.getController()
                    .adjustTick(0);
            }

            // Battlegear2 的盾牌永远在副手，而 SOURCE :1501 的意思是"只在格挡、没有在用自己的
            // 主手物品时才把姿态算到副手" —— 剑右键格挡（EnumAction.block 走标准使用链）仍然是主手。
            boolean isMainHand = !isBlocking || isUsingItem ? BackhandCompat.getUsedItemHand(player) : false;
            String conditionalAnimation = findUseAnimation(event, player, isMainHand);
            if (StringUtils.isNoneBlank(conditionalAnimation)) {
                return isBlocking
                    ? playAnimation(event, conditionalAnimation, ILoopType.EDefaultLoopTypes.HOLD_ON_LAST_FRAME)
                    : playCompatAnimation(event, conditionalAnimation, ILoopType.EDefaultLoopTypes.LOOP);
            }
            String fallbackAnim = isMainHand ? "use_mainhand" : "use_offhand";
            if (hasAnimation(event, fallbackAnim)) {
                return isBlocking ? playBlockingAnimation(event, fallbackAnim)
                    : playCompatAnimation(event, fallbackAnim, ILoopType.EDefaultLoopTypes.LOOP);
            }
            // 模型既没有条件名也没有回退名：没有姿态可播，当帧结束（见方法说明第①条）。
            blockingTailTicks.remove(playerId);
            useDurationByPlayer.remove(playerId);
            return PlayState.STOP;
        }

        // 不使用物品也不格挡：由尾迹计数器决定何时停（SOURCE :1517-1523）。
        int tail = blockingTailTicks.getOrDefault(playerId, 0);
        if (tail > 0) {
            blockingTailTicks.put(playerId, tail - 1);
            return PlayState.CONTINUE;
        }
        blockingTailTicks.remove(playerId);
        useDurationByPlayer.remove(playerId);
        return PlayState.STOP;
    }

    /**
     * 格挡尾迹长度（tick）。SOURCE 在 {@code AnimationManager.java:1487} 直接写死 {@code 5}；
     * 这里给它一个名字，因为上面那条"模型没有可用姿态"的提前返回也要用到同一个值。
     */
    private static final int BLOCKING_TAIL_TICKS = 5;

    /**
     * 播放盾牌/剑格挡姿态（SOURCE {@code AnimationManager.java:720-738}，逐行搬用）。
     * <p>
     * 把动画长度改成 2.0s，再以 {@code HOLD_ON_LAST_FRAME} 播放：动画播完后停在最后一帧，也就是
     * 包作者画的格挡姿态，而不是回到第一帧或回到绑定姿势。{@code animationLength} 是引擎
     * {@code Animation} 上的可变字段，包本身多半声明了更短的长度，格挡姿态通常画在末尾几帧上，
     * 所以这里必须就地加长。
     */
    private static PlayState playBlockingAnimation(AnimationEvent<CustomPlayerEntity> event, String fallbackAnim) {
        AnimationStore store = ensureAnimationStore(event);
        if (store != null) {
            Animation animation = store.get(fallbackAnim);
            if (animation != null) {
                animation.animationLength = 2.0;
            }
        }
        return playAnimation(event, fallbackAnim, ILoopType.EDefaultLoopTypes.HOLD_ON_LAST_FRAME);
    }

    private boolean markUseStart(EntityPlayer player) {
        UUID playerId = player.getUniqueID();
        if (!player.isUsingItem()) {
            useDurationByPlayer.remove(playerId);
            return false;
        }
        int currentDuration = player.getItemInUseDuration();
        Integer previousDuration = useDurationByPlayer.put(playerId, currentDuration);
        return previousDuration == null || currentDuration < previousDuration;
    }

    public PlayState predicateArmor(AnimationEvent<CustomPlayerEntity> event, int slotIndex) {
        EntityPlayer player = event.getAnimatable()
            .getPlayer();
        if (player == null) {
            return PlayState.STOP;
        }
        if (ConditionArmor.handSlot(slotIndex)) {
            // ArmorControllerDiscovery.java:36-47 only discovers hands from an explicit controller or event.
            // A standalone mainhand:default or offhand:default clip must not create another hold animation.
            String name = event.getController()
                .getName();
            if (!OpenYsmAnimationControllerRegistry
                .hasController(AnimationDomain.controllerSetId(getAnimationId(event)), name)
                && PackUserFunctions.scriptForController(name) == null) return PlayState.STOP;
        }
        ItemStack itemBySlot = ConditionArmor.equippedItem(player, slotIndex);
        if (itemBySlot == null || itemBySlot.getItem() == null || itemBySlot.stackSize <= 0) {
            return PlayState.STOP;
        }

        String conditionalAnimation = findArmorAnimation(event, player, slotIndex);
        if (StringUtils.isNoneBlank(conditionalAnimation)) {
            return playLoopAnimation(event, conditionalAnimation);
        }

        AnimationStore store = ensureAnimationStore(event);
        String slotName = ConditionArmor.getSlotNameFromIndex(slotIndex);
        String defaultName = slotName + ":default";
        if (store != null && store.contains(defaultName)) {
            return playAnimation(event, defaultName, ILoopType.EDefaultLoopTypes.LOOP);
        }
        return PlayState.STOP;
    }

    /**
     * The {@code player.vehicle} controller (B-04): the per-vehicle clip a model declares, else the legacy riding
     * states.
     * <p>
     * The order is upstream's ({@code client/animation/predicate/VehiclePredicate.java:51-96}): the {@code vehicle$…}
     * condition name first, then the pig / saddleable / boat fallbacks, then {@code sit}. Upstream's mod-specific
     * branches (SWEM, the Touhou chair, CarryOn, maid vehicles) have no 1.7.10 counterpart, and its {@code Saddleable}
     * group is exactly the pig and the horse here. Falling through with {@code hasAnimation} rather than playing
     * unconditionally is this port's rule for every state that a model may not define.
     */
    public PlayState predicateVehicle(AnimationEvent<CustomPlayerEntity> event) {
        EntityPlayer player = event.getAnimatable()
            .getPlayer();
        if (player == null || player.ridingEntity == null || !player.ridingEntity.isEntityAlive()) {
            return PlayState.STOP;
        }
        ConditionalVehicle condition = ConditionManager.getVehicle(getAnimationId(event));
        if (condition != null) {
            String name = condition.doTest(player);
            if (StringUtils.isNoneBlank(name) && hasAnimation(event, name)) {
                return playLoopAnimation(event, name);
            }
        }
        Entity vehicle = player.ridingEntity;
        if (vehicle instanceof EntityPig && hasAnimation(event, "ride_pig")) {
            return playLoopAnimation(event, "ride_pig");
        }
        if (vehicle instanceof EntityHorse && hasAnimation(event, "ride")) {
            return playLoopAnimation(event, "ride");
        }
        if (vehicle instanceof EntityBoat && hasAnimation(event, "boat")) {
            return playLoopAnimation(event, "boat");
        }
        return hasAnimation(event, "sit") ? playLoopAnimation(event, "sit") : PlayState.STOP;
    }

    /**
     * The {@code player.passenger} controller (B-04): the clip a model declares for whoever is riding the player
     * ({@code passenger$…}), and nothing otherwise - upstream's predicate has no fallback either
     * ({@code client/animation/predicate/PassengerPredicate.java:23-35}).
     */
    public PlayState predicatePassenger(AnimationEvent<CustomPlayerEntity> event) {
        EntityPlayer player = event.getAnimatable()
            .getPlayer();
        if (player == null || player.riddenByEntity == null || !player.riddenByEntity.isEntityAlive()) {
            return PlayState.STOP;
        }
        ConditionalPassenger condition = ConditionManager.getPassenger(getAnimationId(event));
        if (condition == null) {
            return PlayState.STOP;
        }
        String name = condition.doTest(player);
        if (StringUtils.isNoneBlank(name) && hasAnimation(event, name)) {
            return playLoopAnimation(event, name);
        }
        return PlayState.STOP;
    }

    private static ResourceLocation getAnimationId(AnimationEvent<CustomPlayerEntity> event) {
        return event.getAnimatable()
            .getAnimation();
    }

    /** Upstream IAnimationPredicate.java:26-33. Read the drawn target, and resolve in this animatable's own domain. */
    private static PlayState playCompatAnimation(AnimationEvent<CustomPlayerEntity> event, String animationName,
        ILoopType legacyLoop) {
        GeoModel model = GeckoLibCache.getInstance()
            .getGeoModels()
            .get(
                event.getAnimatable()
                    .getMainModel());
        Integer declared = model == null || model.properties == null ? null : model.properties.getOriginVersion();
        int origin = declared == null ? ModelOriginVersion.CURRENT : declared;
        AnimationStore store = origin < ModelOriginVersion.FILE_HAND_LOOP ? ensureAnimationStore(event) : null;
        AnimationResolution resolution = store == null ? null : store.resolve(animationName);
        return ModelOriginVersion.usesFileHandLoop(origin, resolution != null && resolution.fallback())
            ? playAnimation(event, animationName)
            : playAnimation(event, animationName, legacyLoop);
    }

    private static PlayState playCompatIfPresent(AnimationEvent<CustomPlayerEntity> event, String animationName,
        ILoopType legacyLoop) {
        return StringUtils.isBlank(animationName) || !hasAnimation(event, animationName) ? PlayState.STOP
            : playCompatAnimation(event, animationName, legacyLoop);
    }

    private static PlayState playIfPresent(AnimationEvent<CustomPlayerEntity> event, String animationName) {
        return playIfPresent(event, animationName, null);
    }

    /**
     * Plays the name only when the model actually defines it (D-A5).
     *
     * <p>
     * Conditional names (`hold_mainhand:empty`, `swing_offhand`, the `held-item` fallbacks) are not part of every
     * model; calling {@code playAnimation} for a missing one drives {@code AnimationController#setAnimation} into
     * its "Could not load animation: ... Is it missing?" branch, which prints to stdout and leaves the controller
     * without a fallback. 1.20.1 guards the same calls with {@code playAnimationWithValid}. A {@code null}
     * loop type keeps the animation file's own loop setting, exactly like the previous behaviour.
     */
    private static PlayState playIfPresent(AnimationEvent<CustomPlayerEntity> event, String animationName,
        ILoopType loopType) {
        if (StringUtils.isBlank(animationName) || !hasAnimation(event, animationName)) {
            return PlayState.STOP;
        }
        return loopType == null ? playAnimation(event, animationName) : playAnimation(event, animationName, loopType);
    }

    /**
     * The held-item animation for an entity that is not a player, or null when the model has none for what she holds.
     * <p>
     * The id form is the one that answers "a sword in her hand": the same
     * {@code hold_mainhand$<registry name>} shape {@code ConditionalHold} tests, built by the single shared helper
     * {@link InnerClassify#holdConditionName} (D-A3), and it is only answered when the model has that clip, so a
     * model that does not name its items by registry id simply says nothing here. The ore-dictionary and "kind"
     * forms the player path also tries are not consulted on this path yet.
     */
    private static String findEntityHoldAnimation(AnimationEvent<CustomPlayerEntity> event, EntityLivingBase entity) {
        String byId = InnerClassify.holdConditionName(entity.getHeldItem(), true);
        if (StringUtils.isBlank(byId) || !hasAnimation(event, byId)) {
            return null;
        }
        return byId;
    }

    private static String findHoldAnimation(AnimationEvent<CustomPlayerEntity> event, EntityPlayer player,
        boolean isMainHand) {
        ResourceLocation id = getAnimationId(event);
        ConditionalHold conditionalHold = isMainHand ? ConditionManager.getHoldMainhand(id)
            : ConditionManager.getHoldOffhand(id);
        return conditionalHold == null ? null : conditionalHold.doTest(player, isMainHand);
    }

    private static String findSwingAnimation(AnimationEvent<CustomPlayerEntity> event, EntityPlayer player,
        boolean isMainHand) {
        // A-02: main hand and off hand have separate prefix sets (swing_offhand$/#/: on the off hand), so the
        // table is chosen by which arm is swinging rather than by handing both cases the main-hand table.
        ConditionalSwing conditionalSwing = ConditionManager.getSwing(getAnimationId(event), isMainHand);
        return conditionalSwing == null ? null : conditionalSwing.doTest(player, isMainHand);
    }

    private static String findUseAnimation(AnimationEvent<CustomPlayerEntity> event, EntityPlayer player,
        boolean isMainHand) {
        ResourceLocation id = getAnimationId(event);
        ConditionalUse conditionalUse = isMainHand ? ConditionManager.getUseMainhand(id)
            : ConditionManager.getUseOffhand(id);
        return conditionalUse == null ? null : conditionalUse.doTest(player, isMainHand);
    }

    private static String findArmorAnimation(AnimationEvent<CustomPlayerEntity> event, EntityPlayer player,
        int slotIndex) {
        // The table is chosen by the asking animatable's domain, which is upstream's split between
        // `ConditionManager#getArmor` (the body's controllers) and `getFPArmConditionManager().getArmor()`
        // (client/animation/predicate/FPArmArmorPredicate.java:36, the `fp.arm.armor_<slot>` family). The animation
        // id is the same key those tables are registered under, so `armorFor` answers this without a second rule.
        ConditionArmor conditionArmor = ConditionManager.armorFor(getAnimationId(event));
        return conditionArmor == null ? null : conditionArmor.doTest(player, slotIndex);
    }

    private boolean checkSwingAndUse(EntityPlayer player, boolean isMainHand) {
        if (player.isSwingInProgress && BackhandCompat.swingingArm(player) == isMainHand) {
            return false;
        }
        return !player.isUsingItem() || BackhandCompat.getUsedItemHand(player) != isMainHand;
    }
}
