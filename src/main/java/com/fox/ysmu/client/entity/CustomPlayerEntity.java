package com.fox.ysmu.client.entity;

import static com.fox.ysmu.util.ControllerUtils.*;

import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.AnimationManager;
import com.fox.ysmu.client.animation.condition.ConditionArmor;
import com.fox.ysmu.client.animation.controller.HandItemController;
import com.fox.ysmu.client.animation.molang.MolangInstructionExecutor;
import com.fox.ysmu.client.audio.MolangSoundContext;
import com.fox.ysmu.client.audio.MolangSoundPlayback;
import com.fox.ysmu.client.audio.YSMSoundManager;
import com.fox.ysmu.client.compat.tacz.TACZCompat;
import com.fox.ysmu.client.model.CustomPlayerModel;

import software.bernie.geckolib3.core.IAnimatable;
import software.bernie.geckolib3.core.PlayState;
import software.bernie.geckolib3.core.builder.AnimationBuilder;
import software.bernie.geckolib3.core.builder.ILoopType;
import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.manager.AnimationFactory;
import software.bernie.geckolib3.core.molang.IMolangPhysicsScope;
import software.bernie.geckolib3.util.GeckoLibUtil;

public class CustomPlayerEntity implements IAnimatable, IMolangPhysicsScope {

    private final AnimationFactory factory = GeckoLibUtil.createFactory(this, true);
    private ResourceLocation mainModel = CustomPlayerModel.DEFAULT_MAIN_MODEL;
    private ResourceLocation texture = CustomPlayerModel.DEFAULT_TEXTURE;
    private final com.fox.ysmu.client.gui.PreviewAnimationInfo previewInfo = new com.fox.ysmu.client.gui.PreviewAnimationInfo();
    private EntityLivingBase entity = null;

    @NotNull
    private static <P extends IAnimatable> PlayState playLoopAnimation(AnimationEvent<P> event, String animationName) {
        event.getController()
            .setAnimation(new AnimationBuilder().addAnimation(animationName, ILoopType.EDefaultLoopTypes.LOOP));
        return PlayState.CONTINUE;
    }

    /**
     * 越往后优先级越高
     * <p>
     * Transition lengths are upstream's, from
     * {@code client/controller/collections/PlayerControllerCollection.java:31-71}: the parallel axes, the pre/post
     * slots and the armor slots are 0, {@code main} is 0.1 seconds (2 ticks), both hold controllers are 0.1 seconds (2
     * ticks), {@code swing} is 0,
     * {@code use} is 0.1 seconds (2 ticks), {@code cap} is 0 and the two GUI preview channels are 0. They are not
     * cosmetic: the engine
     * pins a controller's clock at 0 in {@code AnimationState.Transitioning} until {@code tick >=
     * transitionLengthTicks} ({@code AnimationController#process}), so a longer length spends the first frames of
     * every state change blending into the clip's first frame and cuts the tail off short one-shots. A model may
     * still override one per state through {@code blend_transition}
     * ({@code OpenYsmPlayerControllerRuntime}).
     */
    @Override

    @SuppressWarnings("all")
    public void registerControllers(AnimationData data) {
        AnimationManager manager = AnimationManager.getInstance();
        // B-06: every predicate is wrapped in `manager.scripted(...)`, which lets a pack script bound to that
        // controller decide first (`functions/<anything>@player_ctrl_<name>.molang`). Upstream does the same thing in
        // one place - its shared CodedAnimationController - and the wrapper costs one map lookup when the model binds
        // no script to that controller, which is the usual case.
        for (int i = 0; i < 8; i++) {
            String controllerName = String.format("pre_parallel_%d_controller", i);
            String animationName = String.format("pre_parallel%d", i);
            data.addAnimationController(
                new AnimationController<>(
                    this,
                    controllerName,
                    0,
                    manager.scripted(e -> manager.predicateParallel(e, animationName))));
        }
        // Preallocate only the reserve. PlayerControllerOrder binds every discovered name before evaluation.
        for (int i = 0; i < Config.NAMED_PARALLEL_EXTRA_SLOTS; i++) {
            data.addAnimationController(
                new AnimationController(
                    this,
                    String.format("pre_parallel_extra_%d_controller", i),
                    0,
                    manager.scripted(manager::predicateOpenYsmSlot)));
        }
        // B-04: upstream registers `player.vehicle` with a 0.1-second transition
        // (client/controller/collections/PlayerControllerCollection.java:36). The local GeckoLib 3 constructor
        // stores ticks, so 0.1 seconds is 2 ticks here.
        data.addAnimationController(
            new AnimationController(this, VEHICLE_CONTROLLER, 2.0f, manager.scripted(manager::predicateVehicle)));
        data.addAnimationController(
            new AnimationController(
                this,
                OPENYSM_PRE_MAIN_CONTROLLER,
                0,
                manager.scripted(manager::predicateOpenYsmSlot)));
        // Upstream PlayerControllerCollection.java:40 uses 0.1 seconds. This constructor is tick-based.
        data.addAnimationController(
            new AnimationController(this, MAIN_CONTROLLER, 2.0f, manager.scripted(manager::predicateMain)));
        data.addAnimationController(
            new AnimationController(
                this,
                OPENYSM_POST_MAIN_CONTROLLER,
                0,
                manager.scripted(manager::predicateOpenYsmSlot)));
        data.addAnimationController(
            new AnimationController(
                this,
                OPENYSM_PRE_HOLD_CONTROLLER,
                0,
                manager.scripted(manager::predicateOpenYsmSlot)));
        data.addAnimationController(
            new HandItemController(this, HOLD_OFFHAND_CONTROLLER, manager.scripted(manager::predicateOffhandHold)));
        data.addAnimationController(
            new HandItemController(this, HOLD_MAINHAND_CONTROLLER, manager.scripted(manager::predicateMainhandHold)));
        data.addAnimationController(
            new AnimationController(
                this,
                OPENYSM_POST_HOLD_CONTROLLER,
                0,
                manager.scripted(manager::predicateOpenYsmSlot)));
        // Upstream registers its gun one-shot channel between `post_hold` and `pre_swing`, only when a gun-compat mod
        // is installed (client/controller/collections/PlayerControllerCollection.java:50-52).
        if (TACZCompat.isInstalled()) {
            data.addAnimationController(
                new AnimationController(this, FIRE_CONTROLLER, 0f, manager.scripted(manager::predicateGunFire)));
        }
        data.addAnimationController(
            new AnimationController(
                this,
                OPENYSM_PRE_SWING_CONTROLLER,
                0,
                manager.scripted(manager::predicateOpenYsmSlot)));
        data.addAnimationController(
            new AnimationController(this, SWING_CONTROLLER, 0f, manager.scripted(manager::predicateSwing)));
        data.addAnimationController(
            new AnimationController(
                this,
                OPENYSM_POST_SWING_CONTROLLER,
                0,
                manager.scripted(manager::predicateOpenYsmSlot)));
        data.addAnimationController(
            new AnimationController(
                this,
                OPENYSM_PRE_USE_CONTROLLER,
                0,
                manager.scripted(manager::predicateOpenYsmSlot)));
        // Upstream PlayerControllerCollection.java:59 uses 0.1 seconds. This constructor is tick-based.
        data.addAnimationController(
            new AnimationController(this, USE_CONTROLLER, 2.0f, manager.scripted(manager::predicateUse)));
        data.addAnimationController(
            new AnimationController(
                this,
                OPENYSM_POST_USE_CONTROLLER,
                0,
                manager.scripted(manager::predicateOpenYsmSlot)));
        // Upstream registers `player.passenger` after the use axis at 0.1 seconds
        // (PlayerControllerCollection.java:62-63). This constructor is tick-based.
        data.addAnimationController(
            new AnimationController(this, PASSENGER_CONTROLLER, 2.0f, manager.scripted(manager::predicatePassenger)));
        // PlayerControllerOrder moves the bound pool entries beside their owning pre/post family.
        for (int i = 0; i < Config.SLOT_EXTRA_CONTROLLERS; i++) {
            data.addAnimationController(
                new AnimationController(
                    this,
                    slotExtraControllerName(i),
                    0,
                    manager.scripted(manager::predicateOpenYsmSlot)));
        }
        // 轮盘动画（cap 控制器）注册在并行族**之前**（SOURCE CustomPlayerEntity.java:117-118；上游
        // PlayerControllerCollection.java:64 的 cap 也在 :68 的 parallel 之前）。注册顺序就是应用顺序，
        // parallel 族的旋转是"相加"（见下），必须在 cap 之后注册才能叠加到 cap 的旋转上；反过来的话
        // cap 会以覆盖方式写回同一根骨骼，把 parallel 的旋转贡献整条抹掉。
        data.addAnimationController(
            new AnimationController(this, CAP_CONTROLLER, 0f, manager.scripted(manager::predicateCap)));
        // PlayerControllerCollection.java:67-76,97-100. Preview-only channels precede additive parallel clips.
        if (this instanceof CustomGuiPlayerEntity) {
            data.addAnimationController(
                new AnimationController(this, HOVER_CONTROLLER, 0f, manager.scripted(manager::predicateHover)));
            data.addAnimationController(
                new AnimationController(this, FOCUS_CONTROLLER, 0f, manager.scripted(manager::predicateFocus)));
        }
        for (int i = 0; i < 8; i++) {
            String controllerName = String.format("parallel_%d_controller", i);
            String animationName = String.format("parallel%d", i);
            data.addAnimationController(
                new AnimationController<>(
                    this,
                    controllerName,
                    0,
                    manager.scripted(e -> manager.predicateParallel(e, animationName)))
                        // wiki「并行动画」：parallel 族是特殊混合动画，**旋转相加**而不是覆盖（仅旋转，
                        // 不含位移/缩放）。见 AnimationController#setAdditiveRotation。
                        .setAdditiveRotation(true));
        }
        // 高优先级并行族的具名槽位，同样的预留池（parallel_* 有旋转叠加语义，
        // 池控制器走同一条 predicateOpenYsmSlot → tryApplyController 混合路径）。
        for (int i = 0; i < Config.NAMED_PARALLEL_EXTRA_SLOTS; i++) {
            data.addAnimationController(
                new AnimationController(
                    this,
                    String.format("parallel_extra_%d_controller", i),
                    0,
                    manager.scripted(manager::predicateOpenYsmSlot))
                        // SOURCE CustomPlayerEntity.java:133 同样给具名并行池打开旋转叠加。
                        .setAdditiveRotation(true));
        }
        // ArmorControllerDiscovery.java:49-55 excludes preview subjects, including their scripted slots.
        if (!(this instanceof CustomGuiPlayerEntity)) {
            for (int slotIndex : ConditionArmor.EQUIPMENT_SLOTS) {
                String controllerName = ConditionArmor.bodyControllerName(slotIndex);
                data.addAnimationController(
                    new AnimationController(
                        this,
                        controllerName,
                        0,
                        manager.scripted(e -> manager.predicateArmor(e, slotIndex))));
            }
        }
        wireControllerListeners(data);
    }

    /**
     * Wires the two per-controller listeners every controller of this animatable needs, once its set is complete.
     * <p>
     * Upstream gets both from its shared controller class, so any controller family it builds has them; the port's
     * controller set is assembled by hand at each registration site, so a second family (the first-person arm's
     * {@code CustomFirstPersonArmEntity#registerControllers}) has to call this too or its clips' timeline instructions
     * and {@code sound_effects} keyframes would be parsed and then never run.
     */
    protected void wireControllerListeners(AnimationData data) {
        data.getAnimationControllers()
            .values()
            .forEach(this::wireController);
    }

    /** Extra discovered names receive the same script, timeline, sound and stop hooks as the initial set. */
    public void registerExtraController(AnimationData data, String name, boolean additive) {
        AnimationManager manager = AnimationManager.getInstance();
        var controller = new AnimationController<CustomPlayerEntity>(
            this,
            name,
            0,
            manager.scripted(manager::predicateOpenYsmSlot)).setAdditiveRotation(additive);
        wireController(controller);
        data.addAnimationController(controller);
    }

    private void wireController(AnimationController<?> controller) {
        controller.registerPlaybackStoppedListener(MolangSoundPlayback::stopAll);
        controller.registerCustomInstructionListener(event -> {
            try (MolangSoundContext ignored = soundContext(event.getController())) {
                // Diagnostic attribution (controller name) rides along so a malformed timeline instruction
                // failure names its controller instead of leaving a bare fragment.
                MolangInstructionExecutor.execute(
                    event.program,
                    event.getController()
                        .getName());
            }
        });
        // Player/NPC world sounds belong to their real entity, not the renderer's shared animatable.
        // Detached GUI tiles own an independent UI scope; each concurrent holder owns its local token.
        controller.registerSoundListener(event -> {
            try (MolangSoundContext ignored = soundContext(event.getController())) {
                String ctrlName = event.getController()
                    .getName();
                YSMSoundManager.onSoundKeyframe(getPlayer(), ctrlName, event.sound, getMainModel());
            }
        });
    }

    /** Detached GUI animatables override the query owner without changing preview predicate routing. */
    public EntityPlayer getQueryPlayer() {
        return getPlayer();
    }

    private MolangSoundContext soundContext(AnimationController<?> controller) {
        net.minecraft.entity.Entity entity = getMolangEntity();
        boolean ui = entity == null || this instanceof CustomGuiPlayerEntity;
        // World renderer reuses one animatable: the real entity is the stable owner.
        Object owner = ui ? this : entity == null ? this : entity;
        return MolangSoundContext.push(
            owner,
            ui ? null : entity,
            getMainModel(),
            controller.getPlaybackOwnerToken(),
            ui,
            controller.allowsEmitting());
    }

    public ResourceLocation getMainModel() {
        // The engine's cache alone is not enough to answer this: it outlives a connection, so a model the previous
        // server had by this name is still in it. Asking whether *this connection* made the model a ready target is
        // what keeps the answer agreeing with the renderer - if it disagreed, the renderer would substitute the
        // built-in default while this method still handed out the foreign id. Ready includes the animation install,
        // so a model whose animations are still parked keeps the previous answer (upstream's Pending target).
        if (ClientModelManager.isModelReady(this.mainModel)) {
            return mainModel;
        }
        return CustomPlayerModel.DEFAULT_MAIN_MODEL;
    }

    public void setMainModel(ResourceLocation mainModel) {
        this.mainModel = mainModel;
    }

    /**
     * The model this entity was asked for, before any substitution.
     * <p>
     * {@link #getMainModel()} deliberately answers with the built-in default while the requested model is not in the
     * engine's cache, which is right for everything that draws and wrong for anything that has to know *which* model
     * it is talking about - for example deciding whether that model's textures have been uploaded yet.
     */
    public ResourceLocation getRequestedMainModel() {
        return this.mainModel;
    }

    public ResourceLocation getAnimation() {
        ResourceLocation animationFile = getAnimationFileId();
        if (animationFile != null && ClientModelManager.isAnimationStoreInstalled(animationFile)) {
            return animationFile;
        }
        return CustomPlayerModel.DEFAULT_MAIN_ANIMATION;
    }

    /**
     * The animation file this animatable reads from, i.e. the domain it belongs to
     * ({@link com.fox.ysmu.client.animation.AnimationDomain}).
     * <p>
     * The model proper is the main domain, which is what every existing render path wants. Upstream splits the
     * first-person arm out into its own animatable whose animation lookup reads the {@code fp_arm} store
     * ({@code client/entity/CustomFirstPersonArmEntity.java:90}), which is why that arm is the one override here.
     */
    protected ResourceLocation getAnimationFileId() {
        return this.mainModel;
    }

    /**
     * Whether this animatable is one of upstream's <em>humanoid</em> entities, which is the only kind whose per-frame
     * pre-animation setup fires the two humanoid script hooks - {@code player_init} once per model and
     * {@code player_update} every frame ({@code client/entity/CustomHumanoidEntity.java:195-218}, ported in
     * {@code AnimationRegister#setParserValue}).
     * <p>
     * Upstream's first-person arm entity is a plain {@code CustomEntity}, not a {@code CustomHumanoidEntity}
     * ({@code client/entity/CustomFirstPersonArmEntity.java:16}), so its tick publishes the MoLang values without
     * running those hooks; firing them a second time per frame for the same player would run a pack's
     * {@code @player_update} body once more than upstream does.
     */
    public boolean firesHumanoidHooks() {
        return true;
    }

    public float getHeightScale() {
        // getMainModel(), not the raw field: while this model is still being built the renderer draws the built-in
        // default in its place, so the scale must be read for the model that is actually being drawn. The raw field
        // would only ever answer with the fallback below, which happens to match today and would silently stop
        // matching the moment the built-in default's scale changes.
        if (ClientModelManager.SCALE_INFO.containsKey(getMainModel())) {
            return ClientModelManager.SCALE_INFO.get(getMainModel())
                .left()
                .floatValue();
        }
        return 0.7f;
    }

    public float getWidthScale() {
        if (ClientModelManager.SCALE_INFO.containsKey(getMainModel())) {
            return ClientModelManager.SCALE_INFO.get(getMainModel())
                .right()
                .floatValue();
        }
        return 0.7f;
    }

    /**
     * Whether this model's layers - held item, armor, back attachments - are drawn before the model instead of after
     * it, which the pack declares with {@code render_layers_first}.
     * <p>
     * Upstream reads the same flag from the model's player settings ({@code CustomHumanoidEntity#renderLayersFirst})
     * and the engine asks for it through {@code IGeoRenderer#shouldRenderLayersFirst}. Defaults to {@code false}, the
     * order every model had before the flag was honoured.
     */
    public boolean shouldRenderLayersFirst() {
        return Boolean.TRUE.equals(ClientModelManager.RENDER_LAYERS_FIRST.get(getMainModel()));
    }

    /**
     * Whether this model has a vertex drawn translucently, which is the question upstream asks its baked model state
     * before choosing a render type ({@code GeoModelState#hasTranslucentVertices}, {@code nativeState
     * .getTranslucentVertexCount() != 0}, {@code geckolib3/geo/animated/GeoModelState.java:73-74}). A translucent
     * model is drawn with upstream's {@code CustomTranslucentRenderType} - blending and back-face culling - and a
     * flat decal depends on the culling, because the pack zeroes the uvs of the face it does not want and those faces
     * are still built.
     * <p>
     * Upstream's count is native and cannot be read here, so the port answers with the same input its bake has: the
     * texture that is about to be bound, sampled at the uvs of the faces the model actually draws (see
     * {@code ClientModelManager#TRANSLUCENT_TEXTURES}). Defaults to {@code false}, the cutout branch every model had
     * before this existed.
     */
    public boolean hasTranslucentVertices() {
        // resolvedTexture() instead of a fourth textureFor() per frame: the same value the bind is about to use, and
        // cached with the model/selection/publication/sync key (R8).
        return ClientModelManager.TRANSLUCENT_TEXTURES.contains(resolvedTexture());
    }

    /** The rendered entity, player or not. */
    public EntityLivingBase getEntity() {
        return entity;
    }

    public void setEntity(EntityLivingBase entity) {
        this.entity = entity;
    }

    /**
     * The rendered entity when it is a player.
     *
     * @return the player, or {@code null} for a non-player entity.
     */
    @Nullable
    public EntityPlayer getPlayer() {
        return entity instanceof EntityPlayer ? (EntityPlayer) entity : null;
    }

    public void setPlayer(EntityPlayer player) {
        this.entity = player;
    }

    // IMolangPhysicsScope: lets the GeckoLib engine key its per-frame MoLang scope on this animatable.

    /**
     * The player whose roaming variables a GUI preview tile is drawing, or {@code null} for anything else.
     * <p>
     * This is deliberately not {@link #entity}: setting that field would make {@link #getPlayer()} non-null, and the
     * preview predicates branch on exactly that to decide whether to play the tile's preview animation or the world
     * state machine, so the preview would stop animating. The owner only exists so the tile reads the same
     * {@code v.roaming.*} namespace the previewed model would read in the world; upstream has the same shape, where
     * the animation processor is handed a roaming struct for the entity behind the preview.
     */
    @Nullable
    private EntityPlayer previewOwner;

    /** Sets (or with {@code null} clears) the owner of the preview currently being drawn. */
    public void setPreviewOwner(@Nullable EntityPlayer previewOwner) {
        this.previewOwner = previewOwner;
    }

    /**
     * The roaming variables the tile should read. A world animatable is seeded from
     * {@code RemoteAnimationVariables} by the engine itself, so only a detached preview answers here.
     */
    @Override
    @Nullable
    public java.util.Map<String, Double> getMolangVariables() {
        EntityPlayer owner = this.previewOwner;
        if (owner == null || this.entity != null) {
            return null;
        }
        net.minecraft.util.ResourceLocation previewed = com.fox.ysmu.util.ModelIdUtil
            .getModelIdFromMainId(getMainModel());
        return com.fox.ysmu.client.roaming.ClientRoamingStore
            .valuesFor(owner.getUniqueID(), com.fox.ysmu.client.roaming.ClientRoamingKeys.keyFor(previewed));
    }

    @Override
    @Nullable
    public EntityLivingBase getMolangEntity() {
        return entity;
    }

    @Override
    public ResourceLocation getMolangModelId() {
        return getMainModel();
    }

    @Override
    public ResourceLocation getMolangAnimationId() {
        return getAnimation();
    }

    @Override

    public AnimationFactory getFactory() {
        return this.factory;
    }

    /**
     * The texture to draw. N-1: never returns {@code null} - the engine hands this straight to
     * {@code TextureManager.bindTexture(ResourceLocation)}, and a {@code null} there ends in a
     * {@code ReportedException("Registering texture")} crash. The field starts at the built-in default and
     * {@link #setTexture(ResourceLocation)} ignores {@code null}, so this is a second line of defence for
     * an override that was stored half-filled (for example a player selection whose texture string was
     * empty, which {@code SetModelAndTexture} decodes as {@code null}).
     */
    public ResourceLocation getTexture() {
        return texture == null ? CustomPlayerModel.DEFAULT_TEXTURE : texture;
    }

    /**
     * Sets the texture. A {@code null} argument is ignored rather than stored: the previous (non-null)
     * texture is kept, so the animatable can never hold a value that would crash the render path (N-1).
     */
    public void setTexture(ResourceLocation texture) {
        if (texture != null) {
            this.texture = texture;
        }
    }

    /**
     * The texture the current draw binds, resolved once per (requested model, selection, publication, sync round).
     * <p>
     * Upstream resolves this once per frame into its render data ({@code AnimatableEntity:255-263} sets
     * {@code data.texture}, and the renderer, the render-type choice and the layer pass all read that field).
     * This port resolved it from scratch at every use site - the texture bind, the render-type question, the
     * applied-model record and the translucency question, four times per drawn entity per frame - and each
     * resolution rebuilt two {@link ResourceLocation}s and scanned the model's texture list twice
     * ({@link CustomPlayerModel#textureFor}). R8 of .agent/perf-audit-frame-cpu.md.
     * <p>
     * The cache key includes the connection's sync generation because a re-sync re-registers a model id with a new
     * texture list; without it the same selection would keep answering with an id from the previous payload.
     */
    public ResourceLocation resolvedTexture() {
        ResourceLocation requested = getRequestedMainModel();
        ResourceLocation selected = getTexture();
        boolean ready = ClientModelManager.isModelReady(requested);
        long generation = ClientModelManager.currentGeneration();
        if (textureCacheValue != null && requested == textureCacheRequested
            && selected == textureCacheSelected
            && ready == textureCacheReady
            && generation == textureCacheGeneration) {
            return textureCacheValue;
        }
        ResourceLocation resolved = CustomPlayerModel.textureFor(this);
        textureCacheRequested = requested;
        textureCacheSelected = selected;
        textureCacheReady = ready;
        textureCacheGeneration = generation;
        textureCacheValue = resolved;
        return resolved;
    }

    private ResourceLocation textureCacheRequested;
    private ResourceLocation textureCacheSelected;
    private boolean textureCacheReady;
    private long textureCacheGeneration = -1L;
    private ResourceLocation textureCacheValue;

    public String getPreviewAnimation() {
        return previewInfo.getPreview();
    }

    public void setPreviewAnimation(String previewAnimation) {
        previewInfo.setPreview(previewAnimation);
    }

    public void clearPreviewAnimation() {
        previewInfo.clear();
    }

    public boolean hasPreviewAnimation() {
        return previewInfo.hasPreview();
    }

    public boolean hasPreviewAnimation(String previewAnimation) {
        return previewInfo.hasPreview(previewAnimation);
    }

    /**
     * The preview channels this entity should play, mirroring upstream's {@code PreviewAnimationInfo}: the GUI drives
     * it (preview/hover/focus) and the cap, hover and focus controllers read it back.
     */
    public com.fox.ysmu.client.gui.PreviewAnimationInfo getPreviewInfo() {
        return previewInfo;
    }
}
