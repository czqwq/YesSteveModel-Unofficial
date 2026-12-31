package com.fox.ysmu.client.model;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientProxy;
import com.fox.ysmu.client.animation.AnimationRegister;
import com.fox.ysmu.client.animation.EntityQueryBindings;
import com.fox.ysmu.client.animation.FrameRenderQueries;
import com.fox.ysmu.client.animation.RemotePlayerAnimationQueries;
import com.fox.ysmu.client.animation.controller.OpenYsmAnimationControllerRegistry;
import com.fox.ysmu.client.animation.molang.MolangFrameContext;
import com.fox.ysmu.client.animation.molang.QueryDebugOutputFunction;
import com.fox.ysmu.client.animation.molang.YsmRequireResetFunction;
import com.fox.ysmu.client.animation.molang.YsmSyncFunction;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.entity.CustomFirstPersonArmEntity;
import com.fox.ysmu.client.entity.CustomGuiPlayerEntity;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.client.gui.overlay.DebugAnimationScreen;
import com.fox.ysmu.client.preview.DetachedPreviewTarget;
import com.fox.ysmu.client.render.PhysicsBonePose;
import com.fox.ysmu.client.render.PlayerPhysicsSession;
import com.fox.ysmu.client.render.PlayerPoses;
import com.fox.ysmu.client.renderer.CustomPlayerRenderer;
import com.fox.ysmu.client.roaming.ModelFormExecution;
import com.fox.ysmu.expression.host.MolangExtensionLoader;
import com.fox.ysmu.model.resource.client.ModelRenderTarget;
import com.fox.ysmu.model.resource.mxc.PhysicsDebug;
import com.fox.ysmu.nativebridge.NativeGeometry;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.IAnimatable;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.controller.PlaybackCapture;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;
import software.bernie.geckolib3.core.processor.IBone;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.model.AnimatedGeoModel;
import software.bernie.geckolib3.model.provider.data.EntityModelData;
import software.bernie.geckolib3.resource.GeckoLibCache;

@SuppressWarnings("all")
public class CustomPlayerModel extends AnimatedGeoModel {

    public static final ResourceLocation DEFAULT_MAIN_MODEL = ModelIdUtil
        .getMainId(new ResourceLocation(ysmu.MODID, "default"));
    public static final ResourceLocation DEFAULT_MAIN_ANIMATION = ModelIdUtil
        .getMainId(new ResourceLocation(ysmu.MODID, "default"));
    public static final ResourceLocation DEFAULT_TEXTURE = new ResourceLocation(ysmu.MODID, "default/default.png");
    /**
     * 首人称相机高度/头部偏移的移植锚点(R-10):**目前只写不读**,保留字段是为了将来接线;
     * 不要在没有消费方时依赖它的值。相机高度接线本身属非目标。
     */
    public static float FIRST_PERSON_HEAD_POS;
    private final Map<IBone, HeadPoseOffset> headPoseOffsets = new IdentityHashMap<>();

    @Override

    public ResourceLocation getModelLocation(Object object) {
        if (object instanceof CustomPlayerEntity customPlayer) {
            return customPlayer.getMainModel();
        }
        return DEFAULT_MAIN_MODEL;
    }

    @Override

    public ResourceLocation getTextureLocation(Object object) {
        // The per-frame cached resolution (upstream's data.texture shape); see CustomPlayerEntity#resolvedTexture.
        return object instanceof CustomPlayerEntity customPlayer ? customPlayer.resolvedTexture() : DEFAULT_TEXTURE;
    }

    /**
     * The texture to bind for an entity, resolved the way upstream resolves it: through the model's own texture list.
     * <p>
     * Upstream's render target owns its texture id, so the selection is looked up inside the model that was loaded and
     * can never name a texture that model does not have. YSMU receives the selection as an id from the server instead,
     * so the same guarantee has to be re-established here: an id that is not one of this model's textures is not
     * bindable, and the model's own default stands in for it - upstream's {@code playerResources()
     * .defaultTextureName()}. That covers a selection left over from a pack that renamed its files, and a mismatched
     * pair, without inventing a rule upstream does not have.
     * <p>
     * While the model is not a ready target the renderer is drawing the built-in default (see {@link #getModel}), so
     * the default's texture is the one that belongs with it.
     * <p>
     * A texture deliberately outside the model - the player's own Minecraft skin for the built-in {@code steve} /
     * {@code alex} models, or one a companion mod supplies - never travels through here: it is carried by
     * {@code SpecialPlayerRenderEvent#getTextureLocationOverride} and preferred by the renderer and the arm, which is
     * the seam upstream uses for exactly that case.
     */
    public static ResourceLocation textureFor(CustomPlayerEntity customPlayer) {
        ResourceLocation requested = customPlayer.getRequestedMainModel();
        if (!ClientModelManager.isModelReady(requested)) {
            return DEFAULT_TEXTURE;
        }
        ResourceLocation modelId = ModelIdUtil.getModelIdFromMainId(requested);
        return resolveTexture(
            modelId,
            ClientModelManager.MODELS.get(modelId),
            customPlayer.getTexture(),
            ClientModelManager.DECLARED_DEFAULT_TEXTURES.get(modelId));
    }

    /**
     * The texture to bind, resolved the way upstream resolves it: inside the model that was loaded, so it can never
     * name a texture that model does not have.
     * <p>
     * Upstream's ladder ({@code format/schema/model/ModelManifestLookup.java:10-29}) is the requested name, then the
     * model's own declared {@code settings.defaultTexture} - which {@code RawModelAssembler:189-196} fills with the
     * first declared texture when the pack declares none - and only then the first entry. Every rung is checked
     * against this model's texture list, which is what upstream's {@code containsTexture} does, so a stale or
     * misspelled declaration falls through rather than binding a texture the model does not have.
     * <p>
     * {@code Config.DEFAULT_MODEL_TEXTURE} stays as one more rung between the declared default and the first entry:
     * it is also the initial per-player selection ({@code ExtendedModelInfo:31}), and a selection made for a model
     * that has since been replaced has to land somewhere defined.
     */
    public static ResourceLocation resolveTexture(ResourceLocation modelId, @Nullable List<ResourceLocation> textures,
        @Nullable ResourceLocation selected, @Nullable ResourceLocation declaredDefault) {
        if (textures == null || textures.isEmpty()) {
            return DEFAULT_TEXTURE;
        }
        if (selected != null && textures.contains(selected)) {
            return selected;
        }
        if (declaredDefault != null && textures.contains(declaredDefault)) {
            return declaredDefault;
        }
        ResourceLocation configured = ModelIdUtil.getSubModelId(modelId, Config.DEFAULT_MODEL_TEXTURE);
        if (textures.contains(configured)) {
            return configured;
        }
        return textures.get(0);
    }

    @Override

    public ResourceLocation getAnimationFileLocation(Object object) {
        if (object instanceof CustomPlayerEntity customPlayer) {
            return customPlayer.getAnimation();
        }
        return DEFAULT_MAIN_ANIMATION;
    }

    /**
     * Installs a model's animations the first time anything asks for one of them.
     * <p>
     * Animations are the largest part of a synced payload and nothing needs them in order to list the models, so the
     * client parks them at registration and this is the single choke point every play path already goes through -
     * the engine looks an animation up by name both when one is requested and again on every frame for the one
     * already playing. After the first call this is one lookup in a map that only holds the models not yet drawn.
     */
    @Override
    public Animation getAnimation(String name, IAnimatable animatable) {
        if (!(animatable instanceof CustomPlayerEntity customPlayer)) {
            // Only the port's player animatables have a store; the engine's generic lookup (the old GeckoLibCache map)
            // no longer holds animation files, so anything else answers absence.
            return null;
        }
        // Keyed on the requested model, not on getAnimation() or getMainModel(): both answer with the built-in
        // default until this model is a ready target (animation install included), so asking them first would
        // install the default's payload instead of this model's.
        ClientModelManager.ensureAnimations(customPlayer.getRequestedMainModel());
        // The store owns the clips: this model's own set first, then the built-in default's pinned store as the
        // fallback (upstream's per-target stores plus the shared default source, PlayerModelResources.java:17-28 and
        // DefaultAnimationRuntime.java:11,25-47). A name this model does not define therefore never enters its own map,
        // which is what makes one model's playback unable to affect another model's clip. While the model's own store
        // does not exist yet, `getAnimation()` answers the built-in default's animation id (CustomPlayerEntity), so the
        // engine keeps drawing the default clips exactly as it did when the lookup read the merged file.
        AnimationStore store = ClientModelManager.animationStoreFor(customPlayer.getAnimation());
        return store == null ? null : store.get(name);
    }

    /**
     * Draws the model that has been asked for, or the built-in default until it is a ready render target.
     * <p>
     * Geometry is built on demand rather than at registration, so the first frames a model is wanted it is still
     * being parsed. Returning the default for those frames is what makes the change invisible to the player, and it is
     * the same thing the engine would do if the model were genuinely absent, minus the warning. "Ready" includes the
     * animation install ({@link ClientModelManager#isModelReady}): drawing the model's own geometry while the engine
     * still lacks its animation file left every part visible, because the clips that hide them were not playing yet.
     * <p>
     * This is also where the build is requested, which is deliberate: every path that draws a model comes through
     * here, including the GUI tiles, so no caller can forget to ask for it.
     */
    @Override
    public GeoModel getModel(ResourceLocation location) {
        var target = DetachedPreviewTarget.current(location);
        if (target != null && target.mainId()
            .equals(location)) return useModel(target.model());
        // The cache test is not redundant with ensureGeometry: a model can be "not pending" without being drawable -
        // quarantined after a failed build, or registered through a low-level entry point that does not mark it -
        // and AnimatedGeoModel.getModel throws when the location is absent, on a path the GUI does not guard. The
        // quarantine is tested explicitly because the engine's cache can still hold geometry for such a model from an
        // earlier connection, and that geometry is not what this connection asked for.
        if (ClientModelManager.isGeometryFailed(location) || !ClientModelManager.ensureGeometry(location)
            || !ClientModelManager.isModelReady(location)
            || GeckoLibCache.getInstance()
                .getGeoModels()
                .get(location) == null) {
            return super.getModel(DEFAULT_MAIN_MODEL);
        }
        return super.getModel(location);
    }

    @Override
    public void setLivingAnimations(IAnimatable animatable, Integer instanceId, AnimationEvent animationEvent) {
        clearHeadPoseOffsets();
        var manager = animatable.getFactory()
            .getOrCreateAnimationData(instanceId);
        var local = Minecraft.getMinecraft().thePlayer;
        var session = local != null && animatable instanceof CustomPlayerEntity owner
            && !(owner instanceof CustomGuiPlayerEntity)
            && owner.firesHumanoidHooks()
            && owner.getPlayer() == local ? manager.bindPlayerSession(owner.getMainModel()) : null;
        RenderContext previousRenderContext = MolangFrameContext.swapRenderContext(animationEvent.getRenderContext());
        var previous = YsmRequireResetFunction.bind(session);
        try (var sync = YsmSyncFunction.begin(local, manager, session)) {
            evaluateAnimations(animatable, instanceId, animationEvent, manager, sync);
        } finally {
            YsmRequireResetFunction.bind(previous);
            MolangFrameContext.swapRenderContext(previousRenderContext);
        }
    }

    private void evaluateAnimations(IAnimatable animatable, Integer instanceId, AnimationEvent animationEvent,
        AnimationData manager, YsmSyncFunction.Evaluation sync) {
        List extraData = animationEvent.getExtraData();
        if (!(animatable instanceof CustomGuiPlayerEntity) && extraData.size() == 1
            && (!Minecraft.getMinecraft()
                .isGamePaused() || getCurrentModel() != null && getCurrentModel().playerPhysics != null)
            && extraData.get(0) instanceof EntityModelData data
            && animatable instanceof CustomPlayerEntity customPlayer
            && customPlayer.getPlayer() != null) {
            EntityPlayer player = customPlayer.getPlayer();
            RenderContext pass = animationEvent.getRenderContext();
            GeoModel model = getCurrentModel();
            var properties = model == null ? null : model.properties;
            Minecraft client = Minecraft.getMinecraft();
            var source = PlayerPoses.select(
                pass,
                player == client.thePlayer && client.gameSettings.thirdPersonView == 0,
                properties != null && properties.individualExtraPlayerUpdate(),
                properties != null && properties.individualShadowPlayerUpdate());
            var slots = model != null && source != null && customPlayer.firesHumanoidHooks()
                ? manager.bindPlayerSession(customPlayer.getMainModel()).poses
                    .slots(player, model, customPlayer.resolvedTexture())
                : null;
            if (slots != null) {
                var head = slots.begin(
                    source,
                    pass,
                    player,
                    animationEvent.getPartialTick(),
                    () -> headAngles(animationEvent, player, data));
                if (head != null) {
                    codeAnimation(customPlayer, head);
                    applyPhysics(manager, customPlayer, source, animationEvent, data, false, null);
                    slots.complete(source, pass);
                    return;
                }
                animationEvent.setRenderContext(source.context);
                MolangFrameContext.swapRenderContext(source.context);
            }
            try {
                if (slots != null && source == PlayerPoses.Source.WORLD
                    && PhysicsDebug.recording(player)
                    && animationEvent.playback() == null) animationEvent.setPlaybackCapture(new PlaybackCapture());
                evaluateFresh(animatable, instanceId, animationEvent, manager, sync, data, slots, source, pass);
            } finally {
                animationEvent.setRenderContext(pass);
                QueryDebugOutputFunction.clear();
                MolangPhysicsRuntime.end();
            }
        } else {
            try {
                evaluateFresh(
                    animatable,
                    instanceId,
                    animationEvent,
                    manager,
                    sync,
                    null,
                    null,
                    null,
                    animationEvent.getRenderContext());
            } finally {
                QueryDebugOutputFunction.clear();
                MolangPhysicsRuntime.end();
            }
        }
    }

    /**
     * EntityAnimation.java:184-197,342-381. A reused player pose above needs no fresh component round.
     * The 1.7 scope includes timeline callbacks and physics parameter evaluation on this same parser.
     */
    private void evaluateFresh(IAnimatable animatable, Integer instanceId, AnimationEvent event, AnimationData manager,
        YsmSyncFunction.Evaluation sync, @Nullable EntityModelData data, @Nullable PlayerPoses.Slots slots,
        @Nullable PlayerPoses.Source source, RenderContext pass) {
        var host = MolangExtensionLoader.host();
        if (host != null && !host.declarations()
            .isEmpty()
            && animatable instanceof CustomPlayerEntity player
            && player.getMolangEntity() != null
            && getCurrentModel() != null) {
            manager.bindPlayerSession(player.getMainModel());
            boolean preview = player instanceof CustomGuiPlayerEntity;
            boolean arm = player instanceof CustomFirstPersonArmEntity;
            var owner = manager.declarationOwner(player.getMolangEntity(), preview, arm);
            var target = ModelRenderTarget.installed(player, getCurrentModel(), owner.getModelRenderTarget());
            if (target != null) {
                // AnimatedGeoModel.java:48-51,68,83-84 initializes this clock immediately before setup. Hooks
                // borrow the event one step earlier, so use that same clock, including its pause semantics.
                event.animationTick = animationTime(manager);
                event.renderTicks = (float) event.animationTick;
                boolean advance = preview || arm
                    || source == PlayerPoses.Source.WORLD
                    || source == null && !event.getRenderContext()
                        .inventory();
                owner.evaluate(
                    host,
                    target,
                    event,
                    advance,
                    getAnimationProcessor(),
                    () -> evaluateBody(animatable, instanceId, event, manager, sync, data, slots, source, pass));
                return;
            }
            manager.releaseDeclarationOwner();
        }
        evaluateBody(animatable, instanceId, event, manager, sync, data, slots, source, pass);
    }

    private void evaluateBody(IAnimatable animatable, Integer instanceId, AnimationEvent event, AnimationData manager,
        YsmSyncFunction.Evaluation sync, @Nullable EntityModelData data, @Nullable PlayerPoses.Slots slots,
        @Nullable PlayerPoses.Source source, RenderContext pass) {
        super.setLivingAnimations(animatable, instanceId, event);
        sync.finish(true);
        if (data == null) {
            if (animatable instanceof CustomGuiPlayerEntity preview && preview.getQueryPlayer() != null)
                ModelFormExecution.drain(preview);
            return;
        }
        var customPlayer = (CustomPlayerEntity) animatable;
        var player = customPlayer.getPlayer();
        if (customPlayer.firesHumanoidHooks()) ModelFormExecution.drain(customPlayer);
        if (slots != null && source == PlayerPoses.Source.WORLD)
            DebugAnimationScreen.after(player, GeckoLibCache.getInstance().parser, manager);
        // Keep the pre-offset bones and the source angles together, even across a temporary GUI rotation.
        var head = headAngles(event, player, data);
        if (slots != null) slots.publish(source, head);
        codeAnimation(customPlayer, head);
        if (slots != null) {
            applyPhysics(manager, customPlayer, source, event, data, true, event.playback());
            slots.complete(source, pass);
        }
    }

    private static PlayerPoses.Head headAngles(AnimationEvent event, EntityPlayer player, EntityModelData data) {
        return new PlayerPoses.Head(
            (float) Math.toRadians(data.headPitch),
            (float) Math.toRadians(
                RemotePlayerAnimationQueries.get(event, player, data.netHeadYaw)
                    .headYaw()));
    }

    /**
     * The humanoid head locator group. Upstream rotates <b>every</b> member of it, not one bone: a pack expresses an
     * extra or transformed head by numbering the bone ({@code Head2}/{@code Head3}/{@code Head5}), the group rule
     * strips the trailing digits ({@code GeoLocatorType#getByBoneName:33-47}), and
     * {@code client/entity/CustomHumanoidEntity.java:68-89} adds {@code headPitch}/{@code netHeadYaw} to each member of
     * {@code model.locatorGroup(head)}. The port used to take the single exact-named {@code Head}, so an extra head
     * kept
     * its bind rotation and did not follow the camera.
     * <p>
     * Only the group's <b>top-most</b> members are rotated ({@link GeoModel#locatorGroupRoots}): a member that is a
     * descendant of another member already inherits that member's rotation, so rotating it again applies the camera
     * twice. LaPluma's {@code Head3} sits under {@code FaceHead} under {@code Head} and is exactly that case - rotating
     * every member made the head misalign when turning it.
     */
    private static final String HEAD_LOCATOR_GROUP = "Head";

    /** The exact-named head, the one whose pivot defines the first-person head position (write-only today, R-10). */
    private static final String HEAD_BONE = "Head";

    private void codeAnimation(CustomPlayerEntity player, PlayerPoses.Head angles) {
        // FIXME: 2023/6/21 这一块设计应该改成 molang 的，而且这个寻找效率低下
        FIRST_PERSON_HEAD_POS = 24;
        // R-10: getCurrentModel() is a plain field read and can be null when the model was never resolved, so it is
        // resolved once here and guarded (the group accessor lives on the model).
        GeoModel currentModel = getCurrentModel();
        if (currentModel != null) {
            List<GeoBone> heads = currentModel.locatorGroupRoots(HEAD_LOCATOR_GROUP);
            if (!heads.isEmpty()) {
                float headPitch = angles.pitch();
                float headYaw = angles.yaw();
                float heightScale = player.getHeightScale();
                for (GeoBone head : heads) {
                    head.setRotationX(head.getRotationX() + headPitch);
                    head.setRotationY(head.getRotationY() + headYaw);
                    // Same offset/undo carrier as the single-bone version, one entry per head: clearHeadPoseOffsets()
                    // at the start of the next setLivingAnimations subtracts exactly what this frame added, which is
                    // what keeps the world draw, the HUD paper doll's second draw of the same frame and the GUI
                    // preview's write-back idempotent (upstream's headRotBackup/recoverLastCodedAnimation pair,
                    // CustomHumanoidEntity.java:70-111, expressed as an offset so a repeated draw re-applies rather
                    // than needing a separate recover call).
                    headPoseOffsets.put(head, new HeadPoseOffset(headPitch, headYaw));
                    if (HEAD_BONE.equals(head.name)) {
                        FIRST_PERSON_HEAD_POS = head.getPivotY() * heightScale;
                    }
                }
            }
        }
        GeoBone locator = currentModel == null ? null : currentModel.firstPersonViewLocator;
        if (locator != null) {
            float heightScale = player.getHeightScale();
            FIRST_PERSON_HEAD_POS = locator.getPivotY() * heightScale;
        }
    }

    private PhysicsBonePose physicsPose;

    private void applyPhysics(AnimationData manager, CustomPlayerEntity owner, PlayerPoses.Source source,
        AnimationEvent event, EntityModelData data, boolean eligible, PlaybackCapture playback) {
        GeoModel model = getCurrentModel();
        physicsPose = PlayerPhysicsSession.draw(
            manager.playerSession(owner.getMainModel()),
            owner.getPlayer(),
            model,
            source,
            event.getPartialTick(),
            data.isSitting,
            eligible,
            GeckoLibCache.getInstance().parser,
            playback);
        if (physicsPose == null) event.setPhysicsSample(null, null);
        else event.setPhysicsSample(physicsPose.sampleIdentity(), physicsPose.renderRoot());
    }

    public void clearHeadPoseOffsets() {
        if (physicsPose != null) {
            physicsPose.restore();
            physicsPose = null;
        }
        if (headPoseOffsets.isEmpty()) {
            return;
        }
        for (Map.Entry<IBone, HeadPoseOffset> entry : headPoseOffsets.entrySet()) {
            IBone bone = entry.getKey();
            HeadPoseOffset offset = entry.getValue();
            bone.setRotationX(bone.getRotationX() - offset.rotationX);
            bone.setRotationY(bone.getRotationY() - offset.rotationY);
        }
        headPoseOffsets.clear();
    }

    private static final class HeadPoseOffset {

        private final float rotationX;
        private final float rotationY;

        private HeadPoseOffset(float rotationX, float rotationY) {
            this.rotationX = rotationX;
            this.rotationY = rotationY;
        }
    }

    /**
     * 资源框架释放一份几何（{@code ReleaseMode.DROP_HEAP}）时调用，把 {@code model}
     * 转达给渲染器持有的那一个模型实例，让它松手（丢骨骼登记 + 清 {@code currentModel}）。
     *
     * <p>
     * 见 {@link AnimatedGeoModel#onModelReleased(GeoModel)}：不这么做的话，"最后渲染过的
     * 那份几何"会一直被强引用，{@code DROP_HEAP} 只搬走了 GeckoLibCache 里的登记项，
     * 堆内存并没有真的释放。渲染器实例在客户端初始化后才存在，所以这里全程容错：
     * 拿不到实例（关服/早期）就没有东西需要松手。
     *
     * <p>
     * Reference {@code CustomPlayerModel.java:421-438}。
     */
    public static void onGeoModelReleased(GeoModel model) {
        if (model == null) {
            return;
        }
        // The model may own native geometry (ClientModelManager#buildGeoNative). Release it first and clear
        // the field so a second release (releaseEngineCaches and this hook both run for connection clears)
        // is a no-op; NativeGeometry.release is idempotent as well.
        long nativeHandle = model.nativeHandle;
        if (nativeHandle != 0L) {
            model.nativeHandle = 0L;
            NativeGeometry.release(nativeHandle);
        }
        try {
            CustomPlayerRenderer renderer = ClientProxy.getInstance();
            if (renderer == null) {
                return;
            }
            AnimatedGeoModel provider = renderer.getGeoModelProvider();
            if (provider != null) {
                provider.onModelReleased(model);
            }
            // The renderer keeps the last geometry it drew for its public getGeoModel()/preview readers; that is a
            // third strong reference, and leaving it is what would keep one released model alive for the whole
            // session. See ClientModelManager.releaseEngineCaches.
            renderer.onGeoModelReleased(model);
        } catch (Throwable ignored) {
            // 未初始化 / 正在关闭：没有需要松手的登记项。
        }
    }

    @Override

    @Nullable
    public IBone getBone(String boneName) {
        return getAnimationProcessor().getBone(boneName);
    }

    private static final RenderContext WORLD_PHYSICS = RenderContext.levelImmutable();

    // EntityAnimation.java:362-375. Update physics and install the scope before dispatching player events.
    @Override
    protected void preAnimationSetup(AnimationData manager, AnimationEvent event) {
        if (!(event.getAnimatable() instanceof CustomPlayerEntity owner)) {
            super.preAnimationSetup(manager, event);
            return;
        }
        ClientModelManager.ensureAnimations(owner.getMainModel());
        OpenYsmAnimationControllerRegistry.prepareControllerOrder(owner.getAnimation(), manager, owner);
        var session = manager.bindPlayerSession(owner.getMainModel());
        var context = event.getRenderContext();
        // The old renderer has no level flag. Its ordinary world pass corresponds to levelImmutable().
        if (context.isWorldBody()) {
            context = WORLD_PHYSICS;
        }
        var physics = session.physics(context, owner instanceof CustomGuiPlayerEntity);
        var poses = owner.firesHumanoidHooks() && owner.getPlayer() != null && !context.firstPersonMod()
            ? session.poses.installed(owner.getPlayer(), getCurrentModel(), owner.resolvedTexture())
            : null;
        MolangPhysicsRuntime.begin(owner, event.getAnimationTick(), getAnimationProcessor(), physics, poses);
        MolangParser parser = GeckoLibCache.getInstance().parser;
        if (owner instanceof CustomGuiPlayerEntity preview && preview.getQueryPlayer() != null) {
            // Upstream CustomGuiPlayerEntity owns its query entity, physics and processor. The approved off-model
            // forms use the same shape, not the world owner temporarily posed by an inventory renderer.
            //
            // The two head angles are stored with the engine's signs: EntityModelData.headPitch is the negated raw
            // pitch (up-positive) and netHeadYaw is negated too. Upstream builds them that way
            // (AnimatableEntity.java:324-327) and this port's engine does the same for every event it builds
            // (GeoReplacedEntityRenderer#buildAnimationEvent:236-260). This branch exists because the preview draw
            // hands setLivingAnimations an event with no EntityModelData of its own
            // (RenderUtil#drawPreviewModel), so the convention is rebuilt here from the raw entity fields.
            //
            // Inert today: the preview bracket pins the query player's pitch to zero and both yaw fields to the
            // same value (RenderUtil#renderModel:512-517), exactly as upstream zeroes its preview entity
            // (util/RenderUtil.java:360-368), and this branch does not run codeAnimation - so only the MoLang names
            // read these values and both measurements are 0 whichever sign is used. The negation keeps
            // query.head_y_rotation / ysm.head_pitch (and the yaw twins) pointing the same way as the world pass if
            // a preview ever draws a subject whose angles are not pinned.
            EntityModelData previewData = new EntityModelData();
            previewData.isSitting = preview.getQueryPlayer()
                .isRiding();
            previewData.isChild = preview.getQueryPlayer()
                .isChild();
            previewData.netHeadYaw = -(preview.getQueryPlayer().rotationYawHead
                - preview.getQueryPlayer().renderYawOffset);
            previewData.headPitch = -preview.getQueryPlayer().rotationPitch;
            AnimationRegister.setParserValue(event, parser, previewData, preview.getQueryPlayer(), false);
        } else if (!Minecraft.getMinecraft()
            .isGamePaused()
            && event.getExtraData()
                .size() == 1
            && event.getExtraData()
                .get(0) instanceof EntityModelData data
            && owner.getPlayer() != null) {
                AnimationRegister.setParserValue(event, parser, data, owner.getPlayer(), owner.firesHumanoidHooks());
            } else {
                if (owner.getPlayer() == null && owner.getEntity() != null) {
                    EntityQueryBindings.apply(parser, owner.getEntity(), event.getPartialTick());
                }
                FrameRenderQueries.bind(parser, owner.getEntity(), event);
            }
    }

    @Override

    public void setMolangQueries(IAnimatable animatable, double seekTime) {
        if (animatable instanceof CustomPlayerEntity customPlayer) {
            MolangPhysicsRuntime.begin(customPlayer, seekTime, getAnimationProcessor());
        }
    }
}
