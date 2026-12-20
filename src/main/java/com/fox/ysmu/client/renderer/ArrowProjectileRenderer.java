package com.fox.ysmu.client.renderer;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.projectile.EntityFishHook;
import net.minecraft.util.ResourceLocation;

import org.lwjgl.opengl.GL11;

import com.eliotlash.mclib.math.IValue;
import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ModelTargetRetention;
import com.fox.ysmu.client.animation.EntityQueryBindings;
import com.fox.ysmu.client.animation.FrameRenderQueries;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.ActiveAnimation;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.Frame;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.ProjectileState;
import com.fox.ysmu.client.animation.molang.MolangFrameContext;
import com.fox.ysmu.client.animation.molang.ProjectileQueries;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.compat.AngelicaCompat;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.client.gui.overlay.DebugAnimationScreen;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.client.particle.ParticleEffectUtil;
import com.fox.ysmu.client.render.ModelFailureNotifier;
import com.fox.ysmu.data.VehicleModelStates;
import com.fox.ysmu.util.IProjectileModelArrow;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.builder.ILoopType;
import software.bernie.geckolib3.core.easing.EasingManager;
import software.bernie.geckolib3.core.easing.EasingType;
import software.bernie.geckolib3.core.keyframe.BoneAnimation;
import software.bernie.geckolib3.core.keyframe.KeyFrame;
import software.bernie.geckolib3.core.keyframe.VectorKeyFrameList;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;
import software.bernie.geckolib3.core.processor.IBone;
import software.bernie.geckolib3.core.snapshot.BoneSnapshot;
import software.bernie.geckolib3.core.util.MathUtil;
import software.bernie.geckolib3.geo.GeoReplacedEntityRenderer;
import software.bernie.geckolib3.geo.IGeoRenderer;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

/**
 * Draws a pack's projectile sub-entity (the {@code files.projectiles} entry, e.g. {@code #arrow}) in place of a
 * vanilla entity. The dispatcher selects the projectile role before applying any vehicle seat transform.
 *
 * <p>
 * The controller frame applies the projectile pose before the shared geometry walker draws it. The
 * projectile owns its texture and render type even when the walker belongs to the player renderer.
 * </p>
 *
 * <h3>Why the lighting is turned off while drawing</h3>
 * <p>
 * Measured against the official client at the same angle, a projectile's white outline frame sits at about
 * 230/255 on its darkest edge and 255 everywhere else - effectively flat. 1.7.10 wraps its entity pass in
 * {@code RenderHelper.enableStandardItemLighting()} (ambient 0.4 plus two 0.6 directional lights plus
 * {@code GL_FLAT}), so a face whose normal points away from both lights lands exactly on 0.4. Projectile models
 * routinely squash a sub-model into a card with {@code scale} (this pack's {@code Arrow_E.scale = (1,1,0.01)}), and
 * the three faces keep the normals they had before the squash, so one of them is driven to 0.4 - which is what turned
 * a white frame into 101/255 and a translucent blue part into a visibly black-bottomed one. Disabling the directional
 * light for the duration of the draw puts every face at 1.0, within a hair of the measured 0.90.
 * </p>
 */
public final class ArrowProjectileRenderer {

    /** Rate limit for the per-arrow diagnostics: at most one line per arrow per 20 ticks. */
    private static final Map<Integer, Integer> LAST_DEBUG_DUMP_TICK = new HashMap<>();

    /** Projectile geometries whose bone tree has already been dumped, so DebugModelLoad does not reprint it. */
    private static final Set<ResourceLocation> DUMPED_TREES = Collections
        .newSetFromMap(new ConcurrentHashMap<ResourceLocation, Boolean>());

    /**
     * Dedup for the warnings on this per-frame path: a model missing its geometry or texture would otherwise print
     * once per frame, per arrow. Reset through {@link #clearDumpedTrees} on a reload.
     */
    private static final Set<String> LOGGED_RENDER_WARNS = Collections
        .newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private ArrowProjectileRenderer() {}

    /** Clears the once-per-model/per-message dedup tables, so they report again after a reload. */
    public static void clearDumpedTrees() {
        DUMPED_TREES.clear();
        LOGGED_RENDER_WARNS.clear();
        LAST_DEBUG_DUMP_TICK.clear();
    }

    /**
     * Turns off the fixed-pipeline directional light for the duration of a projectile draw.
     *
     * @return whether this call turned it off, i.e. whether it has to be restored
     */
    private static boolean beginFlatProjectileLighting() {
        if (!GL11.glIsEnabled(GL11.GL_LIGHTING)) {
            return false;
        }
        GL11.glDisable(GL11.GL_LIGHTING);
        return true;
    }

    /** Restores what {@link #beginFlatProjectileLighting()} turned off. */
    private static void endFlatProjectileLighting(boolean disabledByUs) {
        if (disabledByUs) {
            GL11.glEnable(GL11.GL_LIGHTING);
        }
    }

    /** A warning on the per-frame path, printed once per distinct message. */
    private static void warnOnce(String tag, String format, Object... args) {
        String message = String.format(Locale.ROOT, format, args);
        if (LOGGED_RENDER_WARNS.add(tag + "|" + message)) {
            ysmu.LOG.warn("[YSMU-ARROW] {}", message);
        }
    }

    /**
     * Tells the player that this projectile lost its YSM replacement, which is upstream's {@code STOPPED} outcome: the
     * outcome for the entities that have no fallback target at all, since a projectile's
     * {@code fallbackRenderTargetId()} is {@code null} ({@code CustomProjectileEntity:33-36}) and the replacement is
     * therefore revoked rather than replaced by the built-in default
     * ({@code ClientModelRenderTargetManager:246-250} picks STOPPED exactly then).
     * <p>
     * Only once the owner's model is really ready, or was refused: while its payload is still being built the arrow is
     * drawn vanilla for a frame or two, and that is preparation, not a failure - upstream's outcome comes from a
     * terminal {@code AcquireResult.Failed}, not from a pending one.
     */
    private static void reportReplacementRevoked(ResourceLocation modelId) {
        ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
        if (ClientModelManager.isModelPublished(mainId) || ClientModelManager.isGeometryFailed(mainId)) {
            ModelFailureNotifier.report(modelId, ModelFailureNotifier.Outcome.STOPPED);
        }
    }

    /**
     * EntityRenderDispatcherMixin.java:32-41 and ProjectileRendererReplace.java:9-16.
     * An arrow's watcher and the initial model message can straddle frames during a catalog move.
     */
    public static boolean renderAssigned(Entity entity, double x, double y, double z, float yaw, float partialTicks) {
        var assigned = VehicleModelStates.get(entity);
        if (assigned == null) return false;
        if (entity instanceof IProjectileModelArrow arrow && !assigned.snapshot()
            .model()
            .equals(arrow.ysmu$getProjectileModelId())) return false;
        var modelId = ServerSwitchState.resolveServerModel(
            assigned.getModelId(),
            assigned.snapshot()
                .stableId(),
            assigned.use());
        if (modelId == null) {
            ProjectileControllerRuntime.cleanupEntity(entity.getEntityId());
            return false;
        }
        var renderer = GeoReplacedEntityRenderer.getRenderer(CustomPlayerEntity.class);
        if (renderer == null || !render(entity, x, y, z, yaw, partialTicks, modelId, renderer)) return false;
        if (entity instanceof EntityFishHook hook && hook.field_146042_b != null) {
            try {
                FishingLineRenderer.render(hook, x, y, z, partialTicks);
            } catch (RuntimeException failure) {
                warnOnce("fishing-line", "Could not render the fishing line for %s: %s", modelId, failure);
            }
        }
        return true;
    }

    /**
     * Tries to draw a custom projectile model for {@code entity}.
     *
     * @return {@code true} when a custom model was drawn, so the caller must skip vanilla rendering; {@code false}
     *         when there is nothing to draw, so vanilla should proceed
     */
    public static boolean render(Entity entity, double x, double y, double z, float yaw, float partialTicks,
        ResourceLocation modelId, IGeoRenderer<?> geoRenderer) {
        if (modelId == null || entity == null) {
            return false;
        }
        // CustomProjectileEntity.java:54-57 and GeoProjectilesRenderer.java:29-46.
        if (Config.DISABLE_PROJECTILE_MODEL) return false;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.thePlayer == null) return false;
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_RENDER) {
            ysmu.LOG.info("[YSMU-ARROW] render start: modelId={}, entityId={}", modelId, entity.getEntityId());
        }

        List<String> projectileTypes = ClientModelManager.PROJECTILE_MODEL_IDS.get(modelId);
        if (projectileTypes == null) {
            warnOnce("no-projectile-models", "no projectile sub-entity is registered for {}", modelId);
            return false;
        }

        String entityType = ProjectileQueries.entityType(entity);
        String match = null;
        for (String type : projectileTypes) {
            if (ProjectileQueries.matches(type, entityType)) {
                match = type;
                break;
            }
        }
        if (match == null) return false;
        ResourceLocation projectileGeoId = ModelIdUtil.getSubModelId(modelId, "projectile_" + match);
        // A projectile can be drawn before its owner's model has ever been: it may belong to another player, or the
        // shooter may have left. This client parks geometry and animations until something asks for them, so ask here.
        // A build takes a frame or two, during which this returns false and the arrow is drawn vanilla - which is the
        // correct fallback rather than an invisible arrow.
        ModelTargetRetention.request(entity, modelId);
        ClientModelManager.ensureGeometry(modelId);
        var mainId = ModelIdUtil.getMainId(modelId);
        ClientModelManager.ensureAnimations(mainId);
        // ModelRenderTargetLoader.java:500-502. Installing the animation domain can withdraw this match.
        if (ClientModelManager.animationsPending(mainId) || !projectileTypes.contains(match)) return false;
        GeoModel projectileModel = GeckoLibCache.getInstance()
            .getGeoModels()
            .get(projectileGeoId);
        if (projectileModel == null) {
            warnOnce("geo-not-found", "projectile geometry {} is not registered for {}", projectileGeoId, modelId);
            reportReplacementRevoked(modelId);
            return false;
        }

        ResourceLocation projectileTextureId = SubEntityMaterials
            .texture(projectileGeoId, projectileModel, ClientModelManager.PROJECTILE_TEXTURE_IDS.get(modelId));
        if (projectileTextureId == null) {
            warnOnce("no-texture", "no projectile texture is registered for {}", modelId);
            return false;
        }

        if (entity.isInvisibleToPlayer(mc.thePlayer)) return true;

        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_RENDER && DUMPED_TREES.add(projectileGeoId)) {
            ysmu.LOG.info("[YSMU-ARROW] bone tree of {}:", projectileGeoId);
            dumpBoneTree(projectileModel.topLevelBones, 0);
        }

        boolean lightingDisabled = false;
        boolean drawn = false;
        GL11.glPushMatrix();
        try {
            GL11.glTranslated(x, y, z);

            // GeoProjectilesRenderer.java:49-51 and CustomProjectileEntity.java:26-29.
            float interpYaw = entity.prevRotationYaw + (entity.rotationYaw - entity.prevRotationYaw) * partialTicks;
            float interpPitch = entity instanceof EntityFishHook ? 0F
                : entity.prevRotationPitch + (entity.rotationPitch - entity.prevRotationPitch) * partialTicks;
            GL11.glRotatef(interpYaw - 90.0F, 0.0F, 1.0F, 0.0F);
            GL11.glRotatef(interpPitch, 0.0F, 0.0F, 1.0F);
            GL11.glScalef(0.7f, 0.7f, 0.7f);

            Minecraft.getMinecraft().renderEngine.bindTexture(projectileTextureId);

            applyProjectileAnimations(projectileModel, entity, partialTicks, projectileGeoId, modelId);

            lightingDisabled = beginFlatProjectileLighting();
            SubEntityMaterials.draw(geoRenderer, entity, projectileModel, projectileTextureId);
            drawn = true;
        } catch (Throwable failure) {
            // A per-frame path: even an Error has to be caught, or vanilla builds a CrashReport per frame. Dedup by
            // content so one broken model cannot flood the log.
            String key = "render|" + failure.getClass()
                .getName() + '|' + failure.getMessage();
            if (LOGGED_RENDER_WARNS.add(key)) {
                ysmu.LOG.warn("[YSMU-ARROW] projectile model render failed", failure);
            }
        } finally {
            // In a finally block: an exception mid-draw must not leave the light off for the rest of the frame.
            endFlatProjectileLighting(lightingDisabled);
            GL11.glPopMatrix();
        }
        if (!drawn) {
            // Upstream ProjectileRendererReplace.java:9-15 returns control to the host renderer when replacement fails.
            reportReplacementRevoked(modelId);
            return false;
        }
        ModelTargetRetention.recordDelivery(entity, modelId);
        var assigned = VehicleModelStates.get(entity);
        if (assigned != null) assigned.use()
            .installed();
        return true;
    }

    /** Samples the active projectile animations onto the target bones before the draw. */
    private static void applyProjectileAnimations(GeoModel model, Entity projectile, float partialTicks,
        ResourceLocation projectileGeoId, ResourceLocation modelId) {
        // The projectile's own animation store: one store per projectile sub-model id, holding only that set's clips
        // (ClientModelManager#installSubModelAnimationStores). It is the store replacement for the whole-file read this
        // used to do; a missing store is the missing file it used to be - the set is not installed yet, so there is
        // nothing to sample and the geometry stays in its bind pose.
        AnimationStore animationStore = ClientModelManager.animationStoreFor(projectileGeoId);
        if (animationStore == null) {
            return;
        }

        double ageInTicks = projectile.ticksExisted + partialTicks;

        // Publish the frame's subject and its entity-derived query values, exactly as the world path does
        // (AnimationRegister#setParserValue:478-496). One table for both kinds: without this a projectile animation
        // asking query.is_in_water answered with the local player's state, because these are live suppliers in a
        // shared table rather than a per-draw snapshot.
        MolangFrameContext.begin(
            projectile,
            ModelIdUtil.getMainId(modelId),
            AngelicaCompat.isRenderingShadow() ? RenderContext.SHADOW : RenderContext.NONE);
        try {
            EntityQueryBindings.apply(GeckoLibCache.getInstance().parser, projectile, partialTicks);
            FrameRenderQueries.bind(GeckoLibCache.getInstance().parser, projectile, null);

            if (projectile.isDead) {
                ProjectileControllerRuntime.cleanupEntity(projectile.getEntityId());
                return;
            }
            boolean isInGround = ProjectileQueries.inGround(projectile);
            boolean debugThisTick = Config.DEBUG_ANIMATION
                && allowArrowDebug(projectile.getEntityId(), projectile.ticksExisted);

            // Reset to the bind pose before sampling, and remember it the first time this geometry is drawn.
            saveInitialSnapshots(model.topLevelBones);
            resetBonesToSnapshot(model.topLevelBones);

            DebugAnimationScreen.before(projectile, animationStore, GeckoLibCache.getInstance().parser);
            try {
                var state = ProjectileState.of(isInGround, projectile.isInWater(), projectile.isBurning());
                runSubEntity(projectile, projectileGeoId, animationStore, ageInTicks, model, frame -> {
                    var assigned = VehicleModelStates.get(projectile);
                    if (assigned != null) frame.adoptRoaming(null, assigned.roaming());
                    return frame.projectile(state);
                }, debugThisTick);
            } finally {
                DebugAnimationScreen.after(projectile, GeckoLibCache.getInstance().parser, null);
            }
        } finally {
            MolangFrameContext.end();
        }
    }

    /**
     * The same subject and bones must be available to state instructions and timeline events.
     * Each controller advances in collection order before the pose queues are sampled (AnimationPlayer.java:252-278).
     */
    static void runSubEntity(Entity entity, ResourceLocation geoId, AnimationStore store, double age, GeoModel model,
        Function<Frame, List<ActiveAnimation>> select, boolean debug) {
        Entity previous = ParticleEffectUtil.getCurrentEntity();
        ParticleEffectUtil.setCurrentEntity(entity);
        Map<String, IBone> previousBones = MolangPhysicsRuntime.beginProjectileBones(model.topLevelBones);
        try (Frame frame = ProjectileControllerRuntime.begin(entity.getEntityId(), geoId, store, age)) {
            var entries = select.apply(frame);
            if (debug) ysmu.LOG.info("[YSMU-ARROW] entity={} active={}", entity.getEntityId(), entries);
            frame.applyPose(model);
        } catch (RuntimeException failure) {
            String key = "replacement|" + failure.getClass()
                .getName() + "|" + failure.getMessage();
            if (LOGGED_RENDER_WARNS.add(key))
                ysmu.LOG.warn("[YSMU] replacement controller update failed for {}", geoId, failure);
        } finally {
            MolangPhysicsRuntime.endProjectileBones(previousBones);
            ParticleEffectUtil.setCurrentEntity(previous);
        }
    }

    /**
     * Writes the keyframes of {@code activeAnimations} onto {@code model}'s bones, in list order: a later animation
     * overwrites an earlier one bone by bone, which is how {@link ProjectileControllerRuntime}'s priority is realised.
     *
     * <p>
     * Package-visible and free of entity and GL state on purpose, so a plain unit test can replay a real model's
     * projectile animations and inspect the resulting transforms.
     * </p>
     *
     * <p>
     * This compatibility overload samples the entity age. The runtime keeps independent slot clocks in ReplacementPose.
     * </p>
     */
    static void applyActiveAnimations(GeoModel model, AnimationStore animationStore, List<String> activeAnimations,
        double ageInTicks, boolean debugThisTick) {
        applyActiveAnimations(
            model,
            animationStore,
            activeAnimations,
            Collections.emptyMap(),
            ageInTicks,
            debugThisTick);
    }

    /**
     * As above, with each animation's clock origin; a missing origin means origin 0 (the entity's age).
     *
     * <p>
     * The clips come from the sub-entity's own {@link AnimationStore} rather than from an
     * {@code AnimationFile#animations} map: {@code get(name)} is that map's {@code get} with the store's own
     * ownership and laziness, and a name the set does not define still answers {@code null} here, so the
     * skip-the-bone-list behaviour is unchanged.
     */
    static void applyActiveAnimations(GeoModel model, AnimationStore animationStore, List<String> activeAnimations,
        Map<String, Double> clockOrigins, double ageInTicks, boolean debugThisTick) {
        for (String animationName : activeAnimations) {
            Animation animation = animationStore.get(animationName);
            if (animation == null || animation.boneAnimations == null) {
                continue;
            }
            Double clockOrigin = clockOrigins.get(animationName);
            double animationAge = ageInTicks - (clockOrigin != null ? clockOrigin : 0.0d);

            double animationLength = animation.animationLength != null ? animation.animationLength : 0;
            double animationTick;
            if (animationLength > 0) {
                // A one-shot clip is clamped, not wrapped: wrapping restarts it repeatedly, which makes a bone scale
                // oscillate between 0 and 1 instead of settling. The test is upstream's exact one - only LOOP repeats
                // (AnimationPlayer.java:209-224 branches `currentLoopType == LoopType.LOOP` for the wrap,
                // `HOLD_ON_LAST_FRAME` for the clamp and PLAY_ONCE for neither). It is deliberately not
                // `isRepeatingAfterEnd()`: HOLD_ON_LAST_FRAME answers true there because the engine's own controller
                // checks HOLD before repeating (ILoopType.java:54-72, AnimationController.java:1314-1316), so the
                // predicate alone would restart a "hold on last frame" clip.
                boolean isLooping = animation.loop == ILoopType.EDefaultLoopTypes.LOOP;
                animationTick = isLooping ? animationAge % animationLength : Math.min(animationAge, animationLength);
            } else {
                animationTick = animationAge;
            }

            applyClip(model, animation, animationTick, 1, false, null, debugThisTick);
        }
    }

    private static void applyClip(GeoModel model, Animation animation, double tick, float weight, boolean addRotation,
        Map<GeoBone, Integer> channels, boolean debug) {
        for (BoneAnimation track : animation.boneAnimations) {
            GeoBone bone = findBone(model.topLevelBones, track.boneName);
            if (bone == null) continue;
            BoneSnapshot base = bone.getInitialSnapshot();
            int mask = channels == null ? 0 : channels.getOrDefault(bone, 0);
            if (hasAllAxes(track.rotationKeyFrames)) {
                boolean add = addRotation || (mask & 1) != 0;
                var value = evaluateKeyFrameList(track.rotationKeyFrames, tick);
                bone.setRotationX((float) ((add ? bone.getRotationX() : base.rotationValueX) + weight * value[0]));
                bone.setRotationY((float) ((add ? bone.getRotationY() : base.rotationValueY) + weight * value[1]));
                bone.setRotationZ((float) ((add ? bone.getRotationZ() : base.rotationValueZ) + weight * value[2]));
                mask |= 1;
            }
            if (hasAllAxes(track.positionKeyFrames)) {
                boolean add = (mask & 2) != 0;
                var value = evaluateKeyFrameList(track.positionKeyFrames, tick);
                bone.setPositionX((float) ((add ? bone.getPositionX() : base.positionOffsetX) + weight * value[0]));
                bone.setPositionY((float) ((add ? bone.getPositionY() : base.positionOffsetY) + weight * value[1]));
                bone.setPositionZ((float) ((add ? bone.getPositionZ() : base.positionOffsetZ) + weight * value[2]));
                mask |= 2;
            }
            if (hasAllAxes(track.scaleKeyFrames)) {
                boolean add = (mask & 4) != 0;
                var value = evaluateKeyFrameList(track.scaleKeyFrames, tick);
                bone.setScaleX((float) ((add ? bone.getScaleX() : base.scaleValueX) * weightedScale(value[0], weight)));
                bone.setScaleY((float) ((add ? bone.getScaleY() : base.scaleValueY) * weightedScale(value[1], weight)));
                bone.setScaleZ((float) ((add ? bone.getScaleZ() : base.scaleValueZ) * weightedScale(value[2], weight)));
                mask |= 4;
            }
            if (channels != null) channels.put(bone, mask);
        }
    }

    // MathUtil.java:88-95.
    private static float weightedScale(float scale, float weight) {
        return 1f + (scale - 1f) * weight;
    }

    /**
     * Package-visible rather than private since the vehicle path shares it ({@code VehicleRenderer}): a sub-entity
     * that is not an {@code IAnimatable} has no {@code AnimationProcessor} to reset its bones, so both kinds reset
     * them the same way before sampling - otherwise a bone the previous frame's animation moved and this frame's does
     * not touch keeps the stale pose (for the built-in boat: its {@code water} clip offsets the {@code Boat} bone, and
     * without the reset the boat stays lifted after leaving the water).
     */
    static void saveInitialSnapshots(List<GeoBone> bones) {
        if (bones == null) {
            return;
        }
        for (GeoBone bone : bones) {
            bone.saveInitialSnapshot();
            saveInitialSnapshots(bone.childBones);
        }
    }

    /** Package-visible for the same reason as {@link #saveInitialSnapshots}. */
    static void resetBonesToSnapshot(List<GeoBone> bones) {
        if (bones == null) {
            return;
        }
        for (GeoBone bone : bones) {
            // Clear persistent hiding: renderRecursively's "any scale axis is 0" check is the only visibility gate
            // that should decide, and a stale hidden flag would outlive the animation that set it.
            if (bone.isHidden()) {
                bone.setHidden(false);
            }
            BoneSnapshot snapshot = bone.getInitialSnapshot();
            if (snapshot != null) {
                bone.setRotationX(snapshot.rotationValueX);
                bone.setRotationY(snapshot.rotationValueY);
                bone.setRotationZ(snapshot.rotationValueZ);
                bone.setPositionX((float) snapshot.positionOffsetX);
                bone.setPositionY((float) snapshot.positionOffsetY);
                bone.setPositionZ((float) snapshot.positionOffsetZ);
                bone.setScaleX((float) snapshot.scaleValueX);
                bone.setScaleY((float) snapshot.scaleValueY);
                bone.setScaleZ((float) snapshot.scaleValueZ);
            }
            resetBonesToSnapshot(bone.childBones);
        }
    }

    private static GeoBone findBone(List<GeoBone> bones, String name) {
        if (bones == null) {
            return null;
        }
        for (GeoBone bone : bones) {
            if (bone.name.equals(name)) {
                return bone;
            }
            GeoBone found = findBone(bone.childBones, name);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * Whether a bone channel carries data on all three axes.
     *
     * <p>
     * This has to be an "all three axes" test rather than a {@code frames != null} test. The parser leaves a
     * present-but-empty {@code VectorKeyFrameList} behind for a channel the model never wrote, {@link #evaluateAxis}
     * answers 0 for each of its empty axes, and so an animation that only rotates would write scale 0 over whatever a
     * previous animation had set. A real case: one projectile's outer bone is scaled to 0.9 by {@code parallel2} and
     * only rotated by {@code parallel3}, and the scale ended up pinned at 0, so the rotating hexagon was invisible
     * once it landed. The engine's own player path writes a channel only when all of its points are non-empty.
     * </p>
     */
    static boolean hasAllAxes(VectorKeyFrameList<KeyFrame<IValue>> frames) {
        return frames != null && frames.xKeyFrames != null
            && !frames.xKeyFrames.isEmpty()
            && frames.yKeyFrames != null
            && !frames.yKeyFrames.isEmpty()
            && frames.zKeyFrames != null
            && !frames.zKeyFrames.isEmpty();
    }

    /** Evaluates a three-axis channel at {@code tick}, returning {@code [x, y, z]}. */
    static float[] evaluateKeyFrameList(VectorKeyFrameList<KeyFrame<IValue>> frames, double tick) {
        if (frames == null) {
            return null;
        }
        float[] result = new float[3];
        result[0] = evaluateAxis(frames.xKeyFrames, tick);
        result[1] = evaluateAxis(frames.yKeyFrames, tick);
        result[2] = evaluateAxis(frames.zKeyFrames, tick);
        return result;
    }

    /** Evaluates one axis of a channel at {@code tick}, easing between the surrounding keyframes. */
    private static float evaluateAxis(List<KeyFrame<IValue>> keyFrames, double tick) {
        if (keyFrames == null || keyFrames.isEmpty()) {
            return 0;
        }
        if (keyFrames.size() == 1) {
            return (float) keyFrames.get(0)
                .getEndValueDouble();
        }
        double totalTime = 0;
        for (int i = 0; i < keyFrames.size(); i++) {
            KeyFrame<IValue> frame = keyFrames.get(i);
            double frameLength = frame.getLength() != null ? frame.getLength() : 0;
            double nextTotal = totalTime + frameLength;
            if (nextTotal > tick || i == keyFrames.size() - 1) {
                double localTick = tick - totalTime;
                double progress = frameLength > 0 ? Math.min(localTick / frameLength, 1.0) : 1.0;
                EasingType easing = frame.easingType != null ? frame.easingType : EasingType.Linear;
                double easedProgress = EasingManager.ease(progress, easing, frame.easingArgs);
                return (float) MathUtil.lerp(easedProgress, frame.getStartValueDouble(), frame.getEndValueDouble());
            }
            totalTime = nextTotal;
        }
        return (float) keyFrames.get(keyFrames.size() - 1)
            .getEndValueDouble();
    }

    /**
     * Rate limit for the per-arrow diagnostics: at most one line per arrow per 20 ticks.
     * <p>
     * The convention for a permanent diagnostic is that it needs both a debug switch and a rate limit - otherwise an
     * arrow sitting on screen prints a line every frame and the log is unusable exactly when it is needed.
     */
    private static boolean allowArrowDebug(int entityId, int entityTicks) {
        Integer last = LAST_DEBUG_DUMP_TICK.get(entityId);
        if (last != null && entityTicks - last < 20) {
            return false;
        }
        if (LAST_DEBUG_DUMP_TICK.size() > 512) {
            LAST_DEBUG_DUMP_TICK.clear();
        }
        LAST_DEBUG_DUMP_TICK.put(entityId, entityTicks);
        return true;
    }

    /** Dumps a geometry's bone tree, once per model, under DebugModelLoad + DebugModelRender. */
    private static void dumpBoneTree(List<GeoBone> bones, int indent) {
        if (bones == null) {
            return;
        }
        for (GeoBone bone : bones) {
            if (bone == null) {
                continue;
            }
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < indent; i++) {
                line.append("  ");
            }
            line.append("bone '")
                .append(bone.name)
                .append("' cubes=")
                .append(bone.childCubes != null ? bone.childCubes.size() : 0)
                .append(" childBones=")
                .append(bone.childBones != null ? bone.childBones.size() : 0)
                .append(" hidden=")
                .append(bone.isHidden());
            ysmu.LOG.info("[YSMU-ARROW] {}", line);
            dumpBoneTree(bone.childBones, indent + 1);
        }
    }
}
