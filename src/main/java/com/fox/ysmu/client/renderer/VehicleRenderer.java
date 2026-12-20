package com.fox.ysmu.client.renderer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderLiving;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityList;
import net.minecraft.entity.EntityLiving;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityMinecart;
import net.minecraft.entity.passive.EntityHorse;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.Vec3;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientEventHandler;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ModelTargetRetention;
import com.fox.ysmu.client.animation.EntityQueryBindings;
import com.fox.ysmu.client.animation.FrameRenderQueries;
import com.fox.ysmu.client.animation.controller.VehicleControllerRuntime;
import com.fox.ysmu.client.animation.controller.VehicleControllerRuntime.VehicleState;
import com.fox.ysmu.client.animation.molang.MolangFrameContext;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.compat.AngelicaCompat;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.client.gui.overlay.DebugAnimationScreen;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.client.render.ModelFailureNotifier;
import com.fox.ysmu.client.render.ModelPoseSnapshot;
import com.fox.ysmu.client.roaming.ClientRoamingKeys;
import com.fox.ysmu.client.roaming.ClientRoamingStore;
import com.fox.ysmu.data.VehicleModelStates;
import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.mixin.client.RenderLivingInvoker;
import com.fox.ysmu.mixin.client.RendererLivingEntityInvoker;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.geo.GeoReplacedEntityRenderer;
import software.bernie.geckolib3.geo.IGeoRenderer;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.RiderPose;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

/**
 * Draws a pack's vehicle sub-entity (the {@code files.vehicles} entry, e.g. {@code #minecraft:boat}) in place of any
 * entity a pack's {@code match} list names. Called from the one dispatcher hook, {@code MixinRenderManager}, which
 * wraps the {@code render.doRender(...)} call inside {@code RenderManager.func_147939_a} - upstream's shape, whose
 * vehicle replacement is likewise a wrapper on the renderer call in its entity render dispatcher
 * ({@code mixin/client/EntityRenderDispatcherMixin.java:20-52}). Any entity type therefore qualifies, vanilla or
 * modded, as long as a loaded model declares it.
 *
 * <p>
 * The model is the one the vehicle's <b>owner</b> had when they mounted it, which is what upstream stores in the
 * vehicle's capability ({@code mixin/ServerPlayerMixin.java:14-29} → {@code CapabilityEvent.onVehicleSetModel:221-240})
 * and never clears, so a vehicle keeps its model after the owner dismounts. {@link VehicleModelStates} is the port's
 * copy of that fact; an entity with no entry draws vanilla, exactly as upstream's capability-less entity does
 * ({@code client/renderer/replace/EntityRendererReplace.java:16-23} returns "not handled" in that case).
 *
 * <p>
 * Failure is always "let the host draw": every early return here means the caller does <b>not</b> cancel the
 * vanilla renderer. A missing model, a missing geometry, a missing texture or a missing renderer therefore leaves the
 * entity's own renderer on screen. That is upstream's fallback rule (its product decisions
 * {@code docs/product-decisions/decisions/model-fallback.md:27} and {@code failure-and-recovery.md:22}: a render
 * failure restores the host's own draw) and it is the same contract {@code ArrowProjectileRenderer} keeps - this
 * renderer never substitutes the built-in default humanoid.
 *
 * <p>
 * Because the dispatcher's redirect replaces the entity's whole renderer call, the parts of the vanilla living
 * pass that live <em>inside</em> that call have to be replayed here, which is what upstream's own replaced-entity
 * renderer does: the name tag and its {@code RenderLivingEvent.Specials.Pre} come back through
 * {@link RendererLivingEntityInvoker#ysmu$passSpecialRender}, {@code RenderLivingEvent.Post} is posted after it
 * (upstream {@code GeoReplacedEntityRenderer.java:129-130}), and the leash comes back through
 * {@link RenderLivingInvoker#ysmu$renderLeash} (the port's own replaced-player renderer does the same at
 * {@code GeoReplacedEntityRenderer.java:145-150}). Shadow and fire are <b>not</b> replayed: they are drawn by
 * {@code Render#doRenderShadowAndFire}, which the dispatcher calls after the redirected call
 * ({@code RenderManager.java:309}).
 *
 * <p>
 * Animation is driven by hand: a vehicle is not an {@code IAnimatable}, so {@link #tickAnimation} selects the
 * active clips ({@link VehicleControllerRuntime}) and samples their keyframes onto the bones before the draw, exactly
 * as the projectile path does. The vehicle animation sets are forwarded and registered (see
 * {@code RawYsmModelAdapter} and {@code ClientModelManager#registerAnimations}).
 */
public final class VehicleRenderer {

    // YSM VehicleFrame.java:15-49,76-87. 1.7.10 has one passenger and samples on the render
    // thread. The first draw prepares both outputs, even when the rider is dispatched first.
    private record VehicleFrame(GeoModel model, VehicleModelStates.State selection, Entity passenger,
        float partialTicks, ModelPoseSnapshot body, @Nullable Matrix4f seat) {}

    private static final Map<Entity, VehicleFrame> FRAMES = new IdentityHashMap<>();

    public static void clearFrames() {
        for (VehicleFrame frame : FRAMES.values()) frame.body.release();
        FRAMES.clear();
    }

    /** The rail offset {@code RenderMinecart} samples its tangent at, as the float literal it is in vanilla. */
    private static final double MINECART_TANGENT_OFFSET = (double) 0.3F;

    /**
     * Dedup for the per-frame warnings: a model missing its geometry would otherwise print once per vehicle per frame.
     */
    private static final Set<String> LOGGED_RENDER_WARNS = Collections
        .newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private VehicleRenderer() {}

    /** A warning on the per-frame path, printed once per distinct message. */
    private static void warnOnce(String tag, String format, Object... args) {
        String message = String.format(Locale.ROOT, format, args);
        if (LOGGED_RENDER_WARNS.add(tag + "|" + message)) {
            ysmu.LOG.warn("[YSMU-VEHICLE] {}", message);
        }
    }

    /** Clears the once-per-message dedup table, so it reports again after a reload. */
    public static void clearWarnings() {
        LOGGED_RENDER_WARNS.clear();
    }

    /**
     * Tells the player that this vehicle lost its YSM replacement, which is upstream's {@code STOPPED} outcome: the
     * outcome for the entities that have no fallback target at all, since a vehicle's
     * {@code fallbackRenderTargetId()} is {@code null} ({@code CustomVehicleEntity:37-40}) and the replacement is
     * therefore revoked rather than replaced by the built-in default
     * ({@code ClientModelRenderTargetManager:246-250} picks STOPPED exactly then).
     * <p>
     * Only once the owner's model is really ready, or was refused: while its payload is still being built the vehicle
     * is drawn vanilla for a frame or two, and that is preparation, not a failure - upstream's outcome comes from a
     * terminal {@code AcquireResult.Failed}, not from a pending one.
     */
    private static void reportReplacementRevoked(ResourceLocation modelId) {
        ResourceLocation mainId = ModelIdUtil.getMainId(modelId);
        if (ClientModelManager.isModelPublished(mainId) || ClientModelManager.isGeometryFailed(mainId)) {
            ModelFailureNotifier.report(modelId, ModelFailureNotifier.Outcome.STOPPED);
        }
    }

    /**
     * The model the vehicle's owner had when they mounted, or {@code null} when this client has no state for the
     * entity. The state is the server's, so this is not "who is riding now": a vehicle whose owner dismounted keeps
     * the model, and a passenger who was not the owner cannot change it.
     */
    @Nullable
    public static ResourceLocation ownerModelId(Entity vehicle) {
        VehicleModelStates.State state = VehicleModelStates.get(vehicle);
        if (state == null) return null;
        var model = ServerSwitchState.resolveServerModel(
            state.getModelId(),
            state.snapshot()
                .stableId(),
            state.use());
        if (model == null) VehicleControllerRuntime.cleanupEntity(vehicle.getEntityId());
        return model;
    }

    /**
     * The entity ids a pack's {@code match} entry may name for this entity.
     * <p>
     * Upstream compares the entity <b>type's</b> {@code ResourceLocation} against the pack's match list
     * ({@code client/entity/CustomVehicleEntity.java:29-35}), which is what makes its vehicle replacement work for any
     * entity type. 1.7.10 has no such registry - {@code EntityList.getEntityString} is an exact class lookup
     * ({@code EntityList.java:258-261}) returning the string the entity was registered with, and that string is
     * neither the same text nor always the same shape:
     * <ul>
     * <li>vanilla entities use bare names ({@code "Boat"}, {@code "Pig"}, {@code "EntityHorse"}, and seven different
     * {@code "Minecart*"} names for the minecart family, {@code EntityList.java:298-305,325,335});</li>
     * <li>FML registers a mod entity as {@code "<modid>.<name>"} ({@code EntityRegistry.java:162-167}), which is
     * upstream's {@code "modid:name"} with the separator spelled differently.</li>
     * </ul>
     * So each entity yields the id(s) a pack could reasonably have written, and a match is an exact comparison against
     * one of them (after stripping upstream's {@code #} entity-tag prefix, which 1.7.10 cannot resolve - there are no
     * data-driven entity tags here). The result is never null: an entity type nothing names simply matches nothing.
     */
    private static List<String> matchCandidates(Entity entity) {
        List<String> candidates = new ArrayList<>(3);
        String registryName = EntityList.getEntityString(entity);
        if (registryName != null && !registryName.isEmpty()) {
            String lowered = registryName.toLowerCase(Locale.ROOT);
            if (lowered.indexOf(':') >= 0) {
                candidates.add(lowered);
            } else {
                int dot = lowered.indexOf('.');
                if (dot > 0 && dot < lowered.length() - 1) {
                    // FML's "<modid>.<name>" in upstream's "modid:name" spelling.
                    candidates.add(lowered.substring(0, dot) + ":" + lowered.substring(dot + 1));
                }
                candidates.add("minecraft:" + lowered);
            }
        }
        // The two vanilla families 1.7.10 registers under a name upstream does not use. Without these the built-in
        // default's own `minecraft:minecart` entry could never match anything, because every concrete minecart class
        // is registered as "Minecart<something>" and EntityMinecart itself is abstract (EntityMinecart.java:31).
        if (entity instanceof EntityMinecart) {
            candidates.add("minecraft:minecart");
        } else if (entity instanceof EntityHorse) {
            candidates.add("minecraft:horse");
        }
        return candidates;
    }

    /** Whether a pack's declared match id names one of the candidate entity ids. */
    private static boolean matchNames(String declared, List<String> candidates) {
        String normalized = declared.startsWith("#") ? declared.substring(1) : declared;
        normalized = normalized.toLowerCase(Locale.ROOT);
        for (String candidate : candidates) {
            if (candidate.equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Tries to draw a custom vehicle model for {@code entity}.
     *
     * @param vanillaRenderer the entity's own renderer, which the dispatcher was about to call. It is not called here
     *                        - the caller does that when this returns {@code false} - but its living half is what the
     *                        special pass (name tag, leash) is replayed through.
     * @return {@code true} when a custom model was drawn, so the caller must skip the vanilla renderer;
     *         {@code false} when there is nothing to draw, so vanilla should proceed
     */
    public static boolean render(Entity entity, double x, double y, double z, float yaw, float partialTicks,
        Render vanillaRenderer) {
        Target target = resolve(entity);
        if (target == null) return false;
        if (target == INVISIBLE) return true;
        GeoModel model = target.model;
        ResourceLocation modelId = target.modelId;
        ResourceLocation textureId = target.textureId;
        IGeoRenderer<?> geoRenderer = target.renderer;
        float dispatcherYaw = yaw;
        yaw = vehicleYaw(entity, yaw, partialTicks);
        prepare(entity, target, partialTicks, yaw);

        // CustomVehicleEntity.java:96-105 and GeoEntityRenderer.java:45-48 use unit scale and yaw only.
        boolean drawn = false;
        GL11.glPushMatrix();
        try {
            GL11.glTranslated(x, y, z);
            GL11.glRotatef(180.0F - yaw, 0.0F, 1.0F, 0.0F);
            // Vanilla's own transform ends with glScalef(-1,-1,1) before it draws its model (RenderBoat.java:55,
            // RenderMinecart.java:116). That mirror is a ModelBoat/ModelMinecart authoring artifact - it is a 180
            // degree rotation about Z - and a Bedrock model is authored in the standard orientation instead, which is
            // why this engine applies no such mirror to a player (GeoReplacedEntityRenderer.doRender:84-101). So it is
            // deliberately not reproduced.
            //
            // Also deliberately not reproduced: the damage wobble (RenderBoat.java:38-49, RenderMinecart.java:86-97),
            // the minecart's deterministic position jitter (:42-47) and its cargo display block (:99-114). Upstream
            // reproduces none of them either - its EntityRendererReplace only fixes the yaw
            // (client/renderer/replace/EntityRendererReplace.java:26-35).
            Minecraft.getMinecraft().renderEngine.bindTexture(textureId);
            SubEntityMaterials.draw(geoRenderer, entity, model, textureId);
            drawn = true;
        } catch (Throwable failure) {
            // A per-frame path: even an Error has to be caught, or vanilla builds a CrashReport per frame. Dedup by
            // content so one broken model cannot flood the log.
            warnOnce(
                "render|" + failure.getClass()
                    .getName() + '|' + failure.getMessage(),
                "vehicle model render failed for {} ({}): {}",
                modelId,
                target.geoId,
                failure.toString());
        } finally {
            GL11.glPopMatrix();
        }
        if (!drawn) {
            // A failed replacement must return control to the dispatcher so the host renderer can recover. The
            // specials pass is replayed only for a successful replacement, otherwise the vanilla renderer owns it.
            reportReplacementRevoked(modelId);
            return false;
        }
        ModelTargetRetention.recordDelivery(entity, modelId);
        var selected = VehicleModelStates.get(entity);
        if (selected != null) selected.use()
            .installed();
        replayLivingSpecials(vanillaRenderer, entity, x, y, z, dispatcherYaw, partialTicks);
        return true;
    }

    private record Target(ResourceLocation modelId, ResourceLocation geoId, GeoModel model, ResourceLocation textureId,
        IGeoRenderer<?> renderer) {}

    private static final Target INVISIBLE = new Target(null, null, null, null, null);

    @Nullable
    private static Target resolve(Entity entity) {
        if (entity == null) {
            return null;
        }
        // CustomVehicleEntity.java:51-54 and EntityRenderDispatcherMixin.java:32-44.
        if (Config.DISABLE_VEHICLE_MODEL || entity instanceof EntityPlayer || VehicleModelStates.isProjectile(entity))
            return null;
        ResourceLocation modelId = ownerModelId(entity);
        if (modelId == null) {
            return null;
        }
        List<String> candidates = matchCandidates(entity);
        List<String> declared = ClientModelManager.VEHICLE_MODEL_IDS.get(modelId);
        if (declared == null) {
            warnOnce("no-vehicle-models", "no vehicle sub-entity is registered for {}", modelId);
            return null;
        }
        String match = null;
        for (String type : declared) {
            if (matchNames(type, candidates)) {
                match = type;
                break;
            }
        }
        if (match == null) {
            warnOnce("no-vehicle-type", "no vehicle entry among {} for {} matches {}", declared, modelId, candidates);
            return null;
        }

        // Upstream's own guard, first statement of its vehicle renderer: an entity invisible to the local player is
        // not drawn at all (CustomVehicleRenderer.java:22). Its dispatcher wrapper has already suppressed the vanilla
        // renderer by then, so the answer is "claimed, nothing drawn" - which is also what vanilla does for an entity
        // invisible to this player. Reachable here for a living vehicle: an invisible horse or pig still carries a
        // YSM model. A boat or minecart is never invisible, so this changes nothing for them.
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.thePlayer == null || entity.isInvisibleToPlayer(mc.thePlayer)) {
            return INVISIBLE;
        }

        ResourceLocation geoId = ModelIdUtil.getSubModelId(modelId, "vehicle_" + match);
        // A vehicle can be drawn before its owner's model has ever been: it may belong to another player, or the owner
        // may have left. This client parks geometry and animations until something asks for them, so ask here. A build
        // takes a frame or two, during which this returns false and the vehicle is drawn vanilla - which is the
        // correct fallback rather than an invisible vehicle.
        ModelTargetRetention.request(entity, modelId);
        ClientModelManager.ensureGeometry(modelId);
        var mainId = ModelIdUtil.getMainId(modelId);
        ClientModelManager.ensureAnimations(mainId);
        // ModelRenderTargetLoader.java:500-502. Installing the animation domain can withdraw this match.
        if (ClientModelManager.animationsPending(mainId) || !declared.contains(match)) return null;
        GeoModel model = GeckoLibCache.getInstance()
            .getGeoModels()
            .get(geoId);
        if (model == null) {
            warnOnce("geo-not-found", "vehicle geometry {} is not registered for {}", geoId, modelId);
            reportReplacementRevoked(modelId);
            return null;
        }

        ResourceLocation textureId = SubEntityMaterials
            .texture(geoId, model, ClientModelManager.VEHICLE_TEXTURE_IDS.get(modelId));
        if (textureId == null) {
            warnOnce("no-texture", "no vehicle texture is registered for {} ({})", modelId, match);
            return null;
        }

        IGeoRenderer<?> geoRenderer = GeoReplacedEntityRenderer.getRenderer(CustomPlayerEntity.class);
        if (geoRenderer == null) {
            return null;
        }

        return new Target(modelId, geoId, model, textureId, geoRenderer);
    }

    // RenderUtil.java:61-78. EntityPlayer.getYOffset() on 1.7 includes the eye offset
    // already subtracted by RenderPlayer and ClientEventHandler.onRender.
    @Nullable
    public static Matrix4f currentSeat(Entity rider, float partialTicks) {
        VehicleFrame frame = FRAMES.get(rider.ridingEntity);
        return frame != null && frame.passenger == rider && frame.partialTicks == partialTicks ? frame.seat : null;
    }

    @Nullable
    public static Matrix4f passengerPose(Entity rider, float partialTicks) {
        if (rider.ridingEntity == null || ClientEventHandler.isSelfPreview(rider)
            || CustomPlayerRenderer.isPreviewRendering()) return null;
        return worldPassengerPose(rider, partialTicks);
    }

    /**
     * AnimationParallelTicker.java:163-186 schedules the vehicle before a seated physics owner. A level can
     * have a GUI open before Forge has assigned a render pass, so do not infer a preview from the open screen.
     */
    @Nullable
    static Matrix4f worldPassengerPose(Entity rider, float partialTicks) {
        Entity vehicle = rider.ridingEntity;
        if (vehicle == null || vehicle.riddenByEntity != rider
            || Config.DISABLE_VEHICLE_MODEL
            || VehicleModelStates.isProjectile(rider)) return null;
        Target target = resolve(vehicle);
        if (target == null || target == INVISIBLE || target.model.passengerBone(0) == null) return null;
        float yaw = vehicle.prevRotationYaw + (vehicle.rotationYaw - vehicle.prevRotationYaw) * partialTicks;
        return prepare(vehicle, target, partialTicks, vehicleYaw(vehicle, yaw, partialTicks));
    }

    @Nullable
    private static Matrix4f prepare(Entity vehicle, Target target, float partialTicks, float yaw) {
        GeoModel model = target.model;
        Entity rider = vehicle.riddenByEntity;
        GeoBone seat = rider == null ? null : model.passengerBone(0);
        VehicleModelStates.State selection = VehicleModelStates.get(vehicle);
        VehicleFrame frame = FRAMES.get(vehicle);
        if (frame != null && frame.model == model
            && frame.selection == selection
            && frame.passenger == rider
            && frame.partialTicks == partialTicks) {
            frame.body.apply();
            return frame.seat;
        }
        if (frame != null) FRAMES.remove(vehicle).body.release();
        tickAnimation(vehicle, model, target.geoId, target.modelId, partialTicks);
        if (seat == null) return null;
        double offset = -vehicle.getMountedYOffset() - rider.getYOffset();
        if (rider instanceof EntityPlayer) offset += rider.yOffset - 0.5;
        Matrix4f pose = RiderPose.capture(seat, yaw, offset);
        FRAMES.put(
            vehicle,
            new VehicleFrame(model, selection, rider, partialTicks, ModelPoseSnapshot.capture(model), pose));
        return pose;
    }

    // EntityRendererReplace.java:25-80. The seat and hull must use the same rail tangent.
    private static float vehicleYaw(Entity entity, float yaw, float partialTicks) {
        if (entity instanceof EntityLivingBase living) {
            return GeoReplacedEntityRenderer
                .bodyYaw(living, partialTicks, living.ridingEntity != null && living.ridingEntity.shouldRiderSit());
        }
        if (entity instanceof EntityMinecart cart) {
            double x = entity.lastTickPosX + (entity.posX - entity.lastTickPosX) * partialTicks;
            double y = entity.lastTickPosY + (entity.posY - entity.lastTickPosY) * partialTicks;
            double z = entity.lastTickPosZ + (entity.posZ - entity.lastTickPosZ) * partialTicks;
            Vec3 rail = cart.func_70489_a(x, y, z);
            if (rail != null) {
                Vec3 front = cart.func_70495_a(x, y, z, MINECART_TANGENT_OFFSET);
                Vec3 back = cart.func_70495_a(x, y, z, -MINECART_TANGENT_OFFSET);
                if (front == null) front = rail;
                if (back == null) back = rail;
                Vec3 direction = back.addVector(-front.xCoord, -front.yCoord, -front.zCoord);
                if (direction.lengthVector() != 0) {
                    return (float) Math.toDegrees(Math.atan2(direction.zCoord, direction.xCoord));
                }
            }
        }
        return yaw;
    }

    /**
     * Replays the vanilla living pass that the replaced {@code render.doRender(...)} call would have run.
     *
     * <p>
     * The dispatcher's redirect replaces the entity's <em>whole</em> renderer call, so everything 1.7.10 draws
     * inside it is skipped unless it is replayed here. Three things live there:
     * <ul>
     * <li>the name tag and its {@code RenderLivingEvent.Specials.Pre}, both inside
     * {@code RendererLivingEntity#passSpecialRender} ({@code RendererLivingEntity.java:466-471}, called from
     * {@code :296}); upstream replays the same pass through an accessor of its own replaced-entity renderer
     * ({@code GeoReplacedEntityRenderer.java:129});</li>
     * <li>{@code RenderLivingEvent.Post}, posted by vanilla immediately after it
     * ({@code RendererLivingEntity.java:297})
     * and by upstream at {@code GeoReplacedEntityRenderer.java:130};</li>
     * <li>the leash, drawn by {@code RenderLiving#doRender} <b>after</b> the model pass
     * ({@code RenderLiving.java:36-37}); the port's own replaced-player renderer re-draws it for the same reason
     * ({@code GeoReplacedEntityRenderer.java:145-150}).</li>
     * </ul>
     *
     * <p>
     * Shadow and fire are deliberately <b>not</b> replayed: they are {@code Render#doRenderShadowAndFire}
     * ({@code Render.java:311-320}), which the dispatcher calls itself after the redirected call
     * ({@code RenderManager.java:309}), together with the F3+B bounding box at {@code :316-326}.
     *
     * <p>
     * A non-living entity has no specials pass in vanilla either - {@code RenderBoat} and {@code RenderMinecart}
     * draw no name tag - so nothing is restored for a boat or a minecart.
     */
    private static void replayLivingSpecials(Render vanillaRenderer, Entity entity, double x, double y, double z,
        float yaw, float partialTicks) {
        if (!(entity instanceof EntityLivingBase living)
            || !(vanillaRenderer instanceof RendererLivingEntity livingRenderer)) {
            return;
        }
        try {
            ((RendererLivingEntityInvoker) livingRenderer).ysmu$passSpecialRender(living, x, y, z);
        } catch (Throwable failure) {
            // The model is already on screen: a broken name tag must not take the frame (or the client) down, and it
            // must not make the model invisible either - that is what "restore the host's draw" means here.
            warnOnce(
                "specials|" + failure.getClass()
                    .getName() + '|' + failure.getMessage(),
                "vehicle name tag pass failed for {}: {}",
                entity,
                failure.toString());
        } finally {
            MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Post(living, livingRenderer, x, y, z));
        }
        if (entity instanceof EntityLiving leashEntity && vanillaRenderer instanceof RenderLiving leashRenderer) {
            try {
                // The vanilla method, on the entity's own renderer - not a copy. Its own first statement is the
                // "is anything leashed to me" test (RenderLiving.java:47-49), so an unleashed entity costs one field
                // read. Its yaw argument is unused by the vanilla body (RenderLiving.java:45-...), so the dispatcher's
                // value is passed exactly as vanilla does.
                ((RenderLivingInvoker) leashRenderer).ysmu$renderLeash(leashEntity, x, y, z, yaw, partialTicks);
            } catch (Throwable failure) {
                warnOnce(
                    "leash|" + failure.getClass()
                        .getName() + '|' + failure.getMessage(),
                    "vehicle leash pass failed for {}: {}",
                    entity,
                    failure.toString());
            }
        }
    }

    /**
     * Poses the model for this frame: selects the vehicle's active clips and samples their keyframes onto the bones.
     *
     * <p>
     * Upstream ticks a real animatable every frame ({@code client/entity/CustomVehicleEntity.java:20-125}) and its
     * renderer drives a real controller set ({@code VehicleControllerCollection.java:19-44}). A 1.7.10 vehicle is not
     * an {@code IAnimatable} and never enters an {@code AnimationProcessor} - the engine's replaced-entity renderer is
     * {@code RendererLivingEntity}-typed and cannot draw a boat - so its clips are selected and sampled by hand,
     * exactly as the projectile path does it ({@code ArrowProjectileRenderer.applyProjectileAnimations:348-381}): the
     * same shared sampler, the same bind-pose reset, a different selector
     * ({@link VehicleControllerRuntime} vs {@code ProjectileControllerRuntime}).
     */
    private static void tickAnimation(Entity entity, GeoModel model, ResourceLocation geoId, ResourceLocation modelId,
        float partialTicks) {
        // The vehicle's own animation store, keyed by its sub-model id and holding only that set's clips
        // (ClientModelManager#installSubModelAnimationStores) - the store replacement for the whole-file read this used
        // to do. No store means the set is not installed yet, which is the missing file it used to be: nothing to
        // sample, so the geometry stays in its bind pose.
        AnimationStore animationStore = ClientModelManager.animationStoreFor(geoId);
        if (animationStore == null) {
            return;
        }
        double ageInTicks = entity.ticksExisted + partialTicks;

        // Publish the frame's subject and its entity-derived query values exactly as the world path does
        // (AnimationRegister#setParserValue:478-496): query.position_delta(...), ctrl.hold and the particle/bone
        // functions read the subject from here, and query.* / ysm.* are bound by the one shared table. Without this
        // a vehicle's animation read the local player's state - the values are live suppliers, not a snapshot.
        MolangFrameContext.begin(
            entity,
            ModelIdUtil.getMainId(modelId),
            AngelicaCompat.isRenderingShadow() ? RenderContext.SHADOW : RenderContext.NONE);
        try {
            EntityQueryBindings.apply(GeckoLibCache.getInstance().parser, entity, partialTicks);
            FrameRenderQueries.bind(GeckoLibCache.getInstance().parser, entity, null);
            // Reset to the bind pose before sampling, so a bone the previous frame's clip moved and this frame's does
            // not touch cannot keep the stale pose.
            ArrowProjectileRenderer.saveInitialSnapshots(model.topLevelBones);
            ArrowProjectileRenderer.resetBonesToSnapshot(model.topLevelBones);

            DebugAnimationScreen.before(entity, animationStore, GeckoLibCache.getInstance().parser);
            if (entity.isDead) {
                VehicleControllerRuntime.cleanupEntity(entity.getEntityId());
                return;
            }
            VehicleModelStates.State selected = VehicleModelStates.get(entity);
            if (selected == null) return;
            projectPassenger(entity, modelId, selected);
            ArrowProjectileRenderer.runSubEntity(entity, geoId, animationStore, ageInTicks, model, frame -> {
                frame.adoptRoaming(selected.getOwnerId(), selected.roaming());
                return VehicleControllerRuntime.getActiveAnimationEntries(frame, VehicleState.of(entity));
            }, false);
        } finally {
            DebugAnimationScreen.after(entity, GeckoLibCache.getInstance().parser, null);
            MolangFrameContext.end();
        }
    }

    // AnimationParallelTicker.java:301-317 and ClientRoamingSession.java:372-406,425-435.
    // 1.7 publishes a named snapshot per player. Read it only while this producer still owns the mount.
    private static void projectPassenger(Entity vehicle, ResourceLocation modelId, VehicleModelStates.State selected) {
        if (!(vehicle.riddenByEntity instanceof EntityPlayer passenger) || passenger.ridingEntity != vehicle
            || !passenger.getUniqueID()
                .equals(selected.getOwnerId()))
            return;
        var info = ExtendedModelInfo.get(passenger);
        if (info == null || !info.hasSelection() || !modelId.equals(info.getModelId())) return;
        int key = ClientRoamingKeys.keyFor(modelId);
        UUID id = passenger.getUniqueID();
        if (passenger == Minecraft.getMinecraft().thePlayer) {
            if (!ClientSelectionOwner.get()
                .ownsRoaming(passenger, modelId) || !ClientRoamingStore.isAuthoritative(id, key)) return;
        } else if (!ClientRoamingStore.matches(id, key, info.getSelectionIntent())) {
            return;
        }
        selected.adoptRoamingChanges(id, ClientRoamingStore.valuesFor(id, key));
    }
}
