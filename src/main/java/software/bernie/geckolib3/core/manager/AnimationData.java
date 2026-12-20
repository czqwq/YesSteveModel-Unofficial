/*
 * Copyright (c) 2020.
 * Author: Bernie G. (Gecko)
 */

package software.bernie.geckolib3.core.manager;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;

import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;

import org.apache.commons.lang3.tuple.Pair;

import com.fox.ysmu.client.entity.AnimatableEntity;
import com.fox.ysmu.client.render.PlayerPhysicsSession;
import com.fox.ysmu.client.render.PlayerPoses;

import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.core.controller.PlaybackCapture;
import software.bernie.geckolib3.core.molang.MolangPhysicsState;
import software.bernie.geckolib3.core.processor.IBone;
import software.bernie.geckolib3.core.snapshot.BoneSnapshot;
import software.bernie.geckolib3.geo.ImmutableFramePose;
import software.bernie.geckolib3.geo.RenderContext;

public class AnimationData {

    // Weak membership lets resource eviction find consumers without owning their entities.
    private static final java.util.Set<AnimationData> LIVE = java.util.Collections
        .newSetFromMap(new java.util.WeakHashMap<AnimationData, Boolean>());
    private ResourceLocation animationFile;

    // AnimationSession.java:36 and CustomPlayerEntity.java:67-75. Object identity is the
    // installation generation. A texture change retains the session and its pending request.
    public static final class PlayerSession {

        private final ResourceLocation mainModel;
        public final PlayerPoses poses = new PlayerPoses();
        private boolean resetRequested;
        private final MolangPhysicsState physics = new MolangPhysicsState();
        private MolangPhysicsState alternatePhysics;

        // EntityAnimation.java:125-127,160-167. Inventory has a separate history on world players.
        public MolangPhysicsState physics(RenderContext context, boolean preview) {
            if (context.immutable() || context.firstPersonMod()
                || context.paperDoll()
                || context.irisShadow()
                || preview) return physics;
            if (alternatePhysics == null) alternatePhysics = new MolangPhysicsState();
            return alternatePhysics;
        }

        private PlayerSession(ResourceLocation mainModel) {
            this.mainModel = mainModel;
        }

        public ResourceLocation mainModel() {
            return mainModel;
        }

        public void requireReset() {
            resetRequested = true;
        }

        public boolean resetRequested() {
            return resetRequested;
        }
    }

    private PlayerSession session;
    private AnimatableEntity<?> declarationOwner;

    /** AnimationSession.java:54-95,123-153. The shared renderer's per-entity data owns the component lifetime. */
    public AnimatableEntity<?> declarationOwner(Entity subject, boolean preview, boolean arm) {
        if (declarationOwner == null || declarationOwner.getEntity() != subject) {
            releaseDeclarationOwner();
            declarationOwner = new AnimatableEntity<>(subject, preview, arm);
        }
        return declarationOwner;
    }

    public void releaseDeclarationOwner() {
        var previous = declarationOwner;
        declarationOwner = null;
        if (previous != null) previous.retire();
    }

    /** AnimationParallelTicker.java:189-212 retires departed owners even when no further render is submitted. */
    public static void releaseUnloadedOwners(World world) {
        synchronized (LIVE) {
            for (var data : LIVE) {
                if (data.session != null) data.session.poses.releaseUnloaded(world);
                var owner = data.declarationOwner;
                if (owner == null || owner.isFakePlayer()) continue;
                var entity = owner.getEntity();
                if (world == null || entity.worldObj != world
                    || entity.isDead
                    || world.getEntityByID(entity.getEntityId()) != entity) data.releaseDeclarationOwner();
            }
        }
    }

    public PlayerSession bindPlayerSession(ResourceLocation mainModel) {
        if (session == null || !session.mainModel.equals(mainModel)) {
            if (declarationOwner != null) declarationOwner.retire();
            if (session != null) session.poses.clear();
            PlayerPhysicsSession.replaced(session);
            session = new PlayerSession(mainModel);
        }
        return session;
    }

    public PlayerSession playerSession(ResourceLocation mainModel) {
        return session != null && session.mainModel.equals(mainModel) ? session : null;
    }

    private HashMap<String, Pair<IBone, BoneSnapshot>> boneSnapshotCollection;
    private HashMap<String, AnimationController> animationControllers = new LinkedHashMap<>();
    public double tick;
    public boolean isFirstTick = true;
    // YSM AnimationData.java:16-22, AnimationPlayer.java:79.
    public static final int DEFAULT_ENDING_TRANSITION_LENGTH = 3;
    private double resetTickLength = DEFAULT_ENDING_TRANSITION_LENGTH;
    public Double startTick;
    public Object ticker;
    public boolean shouldPlayWhilePaused = false;

    /**
     * 本帧已经产出过的不可变姿势（{@link ImmutableFramePose}），{@code null} 表示还没产出过。
     *
     * <p>
     * 按 animatable 存放：{@code AnimationData} 就是 animatable 的逐实例状态（一个 animatable 一个
     * uniqueID），而 {@code AnimatedGeoModel} 是所有 animatable 共用的一份模型。上游把这份状态直接放在
     * animatable 自己身上（{@code tmp/YesSteveModel-dev-1.20 .../geckolib3/model/AnimatableEntity.java:52} 的
     * {@code mainRenderData}，配合 {@code :55-58} 的帧标志），本仓的 animatable 是宿主类、只实现
     * {@code IAnimatable}，所以唯一能放它的地方就是这里。
     * </p>
     */
    public ImmutableFramePose immutableFrame;

    /** Detached values for the local debug capture only. No live player or bone references. */
    public List<PlaybackCapture.Sample> lastPlayback;

    /**
     * Instantiates a new Animation controller collection.
     */
    public AnimationData() {
        super();
        boneSnapshotCollection = new HashMap<>();
        synchronized (LIVE) {
            LIVE.add(this);
        }
    }

    /**
     * This method is how you register animation controllers, without this, your
     * AnimationPredicate method will never be called
     *
     * @param value The value
     * @return the animation controller
     */
    public AnimationController addAnimationController(AnimationController value) {
        return this.animationControllers.put(value.getName(), value);
    }

    public HashMap<String, Pair<IBone, BoneSnapshot>> getBoneSnapshotCollection() {
        return boneSnapshotCollection;
    }

    public void setBoneSnapshotCollection(HashMap<String, Pair<IBone, BoneSnapshot>> boneSnapshotCollection) {
        this.boneSnapshotCollection = boneSnapshotCollection;
    }

    public void clearSnapshotCache() {
        this.boneSnapshotCollection = new HashMap<>();
    }

    public void bindAnimationFile(net.minecraft.util.ResourceLocation location) {
        animationFile = location;
    }

    /** Geometry eviction keeps playback clocks, but releases every bone binding to that geometry. */
    public void releaseGeometry(java.util.Set<IBone> bones, java.util.Map<String, IBone> index) {
        var target = declarationOwner == null ? null : declarationOwner.getModelRenderTarget();
        if (target != null && target.uses(bones)) releaseDeclarationOwner();
        if (session != null) session.poses.releaseGeometry(bones);
        PlayerPhysicsSession.releaseGeometry(session, bones);
        boneSnapshotCollection.entrySet()
            .removeIf(
                entry -> bones.contains(
                    entry.getValue()
                        .getLeft()));
        for (AnimationController controller : animationControllers.values()) {
            controller.releaseBoneReferences(index);
        }
    }

    private void releaseAnimationResources() {
        releaseDeclarationOwner();
        if (session != null) session.poses.clear();
        PlayerPhysicsSession.retire(session);
        session = null;
        immutableFrame = null;
        lastPlayback = null;
        boneSnapshotCollection.clear();
        for (AnimationController controller : animationControllers.values()) {
            controller.releaseAnimationResources();
        }
    }

    public static void releaseAnimationFile(net.minecraft.util.ResourceLocation location) {
        synchronized (LIVE) {
            for (AnimationData data : LIVE) {
                if (location.equals(data.animationFile)) data.releaseAnimationResources();
            }
        }
    }

    /** Used at cache/session teardown, distinct from geometry eviction which preserves the clock. */
    public void dispose() {
        if (ticker instanceof software.bernie.geckolib3.animation.AnimationTicker) {
            ((software.bernie.geckolib3.animation.AnimationTicker) ticker).stop();
        }
        ticker = null;
        releaseAnimationResources();
    }

    public static void disposeAll() {
        synchronized (LIVE) {
            for (AnimationData data : LIVE) data.dispose();
        }
    }

    public double getResetSpeed() {
        return resetTickLength;
    }

    /**
     * This is how long it takes for any bones that don't have an animation to
     * revert back to their original position
     *
     * @param resetTickLength The amount of ticks it takes to reset. Cannot be
     *                        negative.
     */
    public void setResetSpeedInTicks(double resetTickLength) {
        this.resetTickLength = resetTickLength < 0 ? 0 : resetTickLength;
    }

    public HashMap<String, AnimationController> getAnimationControllers() {
        return animationControllers;
    }
}
