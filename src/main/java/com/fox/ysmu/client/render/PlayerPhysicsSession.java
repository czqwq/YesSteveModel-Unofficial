package com.fox.ysmu.client.render;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import com.eliotlash.mclib.math.IValue;
import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientProxy;
import com.fox.ysmu.client.compat.AngelicaCompat;
import com.fox.ysmu.client.render.PhysicsLodScheduler.Camera;
import com.fox.ysmu.client.render.PhysicsLodScheduler.Candidate;
import com.fox.ysmu.client.render.PhysicsLodScheduler.Mode;
import com.fox.ysmu.client.render.PhysicsLodScheduler.Settings;
import com.fox.ysmu.client.render.PlayerPoses.Source;
import com.fox.ysmu.client.renderer.CustomPlayerRenderer;
import com.fox.ysmu.client.renderer.VehicleRenderer;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.resource.mxc.PhysicsDebug;
import com.fox.ysmu.model.resource.mxc.PhysicsObservation;
import com.fox.ysmu.model.resource.mxc.PhysicsObservation.End;
import com.fox.ysmu.model.resource.mxc.PhysicsObservation.Reason;
import com.fox.ysmu.model.resource.mxc.PlayerPhysics.Prepared;
import com.fox.ysmu.nativebridge.NativePhysics;
import com.fox.ysmu.nativebridge.NativePhysics.Action;
import com.fox.ysmu.nativebridge.NativePhysics.Root;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.controller.PlaybackCapture;
import software.bernie.geckolib3.core.manager.AnimationData.PlayerSession;
import software.bernie.geckolib3.core.molang.MolangException;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.processor.IBone;
import software.bernie.geckolib3.geo.GeoReplacedEntityRenderer;
import software.bernie.geckolib3.geo.PhysicsRenderRoot;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * PlayerPoses.java:46-178 and PlayerPhysicsSession.java:23-234.
 * The 1.7 shared renderer owns installations by player and animation session generation.
 */
public final class PlayerPhysicsSession {

    private static final Map<EntityPlayer, PlayerPhysicsSession> ACTIVE = new LinkedHashMap<>();
    private static final PhysicsLodScheduler LOD = new PhysicsLodScheduler();
    private static final List<EntityPlayer> OWNERS = new ArrayList<>();
    private static final List<EntityPlayer> REMOTE = new ArrayList<>();
    private static final List<Candidate> CANDIDATES = new ArrayList<>();
    private static final List<Mode> MODES = new ArrayList<>();
    private static FrameCamera frameCamera;
    private static long frame;
    private final PlayerSession owner;
    private final Prepared plan;
    private final EnumMap<Source, History> histories = new EnumMap<>(Source.class);
    private PhysicsBonePose pose;
    private NativePhysics binding;
    private IValue[] programs;
    private float[] initial;
    private float[] parameters;
    private Mode mode = Mode.SUSPENDED;
    private Target target;

    public interface Interpolation {

        boolean ysmu$matches(double x, double y, double z);

        boolean ysmu$interpolating();
    }

    private record Target(double x, double y, double z) {

        boolean matches(Interpolation lerp) {
            return lerp.ysmu$matches(x, y, z);
        }

        boolean pending(EntityPlayer player, float partial) {
            if (!(player instanceof Interpolation lerp) || !matches(lerp)) return false;
            double dx = x - lerp(player.lastTickPosX, player.posX, partial);
            double dy = y - lerp(player.lastTickPosY, player.posY, partial);
            double dz = z - lerp(player.lastTickPosZ, player.posZ, partial);
            return dx * dx + dy * dy + dz * dz > 1E-12
                && (lerp.ysmu$interpolating() || player.getDistanceSq(x, y, z) <= 1E-12);
        }
    }

    public static synchronized void remoteTarget(EntityPlayer player, Interpolation lerp, double x, double y,
        double z) {
        var session = ACTIVE.get(player);
        if (session == null) return;
        var old = session.target;
        if (player.getDistanceSq(x, y, z) >= 256 || old != null && lerp.ysmu$interpolating()
            && old.matches(lerp)
            && player.getDistanceSq(old.x, old.y, old.z) > 1E-12
            && !lerp.ysmu$matches(x, y, z)) {
            session.debug = null;
            session.target = new Target(x, y, z);
            session.histories.values()
                .forEach(History::discontinuity);
        }
    }

    public static synchronized void localTeleport(EntityPlayer player) {
        var session = ACTIVE.get(player);
        if (session != null) {
            session.debug = null;
            session.histories.values()
                .forEach(History::discontinuity);
        }
    }

    public static synchronized void releaseGeometry(PlayerSession owner, Set<IBone> bones) {
        if (owner == null) return;
        ACTIVE.values()
            .removeIf(session -> {
                if (session.owner != owner || session.pose == null || !session.pose.uses(bones)) return false;
                session.close();
                return true;
            });
    }

    private PlayerPhysicsSession(PlayerSession owner, GeoModel model, MolangParser parser) {
        this.owner = owner;
        plan = model.playerPhysics;
        try {
            programs = new IValue[plan.programs()
                .size()];
            for (int i = 0; i < programs.length; i++) programs[i] = parser.parseExpression(
                plan.programs()
                    .get(i));
            pose = new PhysicsBonePose(model, plan.bones, plan.dynamicCount);
            initial = plan.newInitial();
            parameters = plan.newSample();
            binding = new NativePhysics(plan, initial, parameters);
        } catch (MolangException | RuntimeException | LinkageError failure) {
            ysmu.LOG.warn("Cannot install visual physics", failure);
        }
    }

    public static synchronized PlayerPhysicsSession installed(EntityPlayer player) {
        return ACTIVE.get(player);
    }

    private PhysicsDebugSnapshot debug;
    private String diagnostic;

    public PhysicsObservation.Header recordingHeader() {
        var world = histories.get(Source.WORLD);
        if (binding == null || !Config.PHYSICS_ENABLED || world != null && world.failed) return null;
        return PhysicsObservation.Header.read(plan, binding, owner.mainModel());
    }

    public static long frameId() {
        return frame;
    }

    /**
     * RenderBuiltins.java:70-84 always reads the main camera, including in the HUD and GUI previews.
     * World scheduling captures it before the first local sample. beginFrame and endFrame discard the view.
     */
    public static FrameCamera mainCamera() {
        var current = frameCamera;
        if (current == null || current.pose == null) return null;
        var mc = Minecraft.getMinecraft();
        return mc != null && mc.theWorld != null
            && mc.renderViewEntity == current.view
            && current.view.worldObj == mc.theWorld ? current : null;
    }

    public static final class FrameCamera {

        private final Entity view;
        private final Camera pose;
        private final float pitch;
        private final float yaw;

        FrameCamera(Entity view, Camera pose, float pitch, float yaw, boolean front) {
            this.view = view;
            this.pose = pose;
            this.pitch = front ? -pitch : pitch;
            this.yaw = front ? yaw + 180f : yaw;
        }

        // 1.7 EntityRenderer.java:592-599,622-645. The inverse view contains the collision-clipped position.
        // Euler angles retain whole turns and yaw at vertical pitch. Inferring them from the look vector
        // would lose both and include view bobbing and hurt effects.
        static FrameCamera capture(Minecraft mc, FloatBuffer modelView, float partial) {
            var view = mc.renderViewEntity;
            var pose = Camera.fromView(
                modelView,
                lerp(view.lastTickPosX, view.posX, partial),
                lerp(view.lastTickPosY, view.posY, partial),
                lerp(view.lastTickPosZ, view.posZ, partial));
            float pitch = view.prevRotationPitch + (view.rotationPitch - view.prevRotationPitch) * partial;
            float yaw = view.prevRotationYaw + (view.rotationYaw - view.prevRotationYaw) * partial;
            boolean front = mc.gameSettings.thirdPersonView == 2 && !view.isPlayerSleeping();
            return new FrameCamera(view, pose, pitch, yaw, front);
        }

        public float distanceTo(double x, double y, double z) {
            double dx = pose.x() - x;
            double dy = pose.y() - y;
            double dz = pose.z() - z;
            float distance = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            return Float.isFinite(distance) ? distance : 0;
        }

        public float rotationToCamera(int axis) {
            float result = axis == 0 ? -pitch : axis == 1 ? 180f + yaw : 0;
            return Float.isFinite(result) ? result : 0;
        }
    }

    public Prepared definition() {
        return plan;
    }

    public PhysicsDebugSnapshot debugSnapshot() {
        return debug;
    }

    public String diagnostic() {
        return diagnostic;
    }

    public boolean startDebug() {
        if (binding == null || !Config.PHYSICS_ENABLED) return false;
        var world = histories.get(Source.WORLD);
        if (world != null && world.failed) return false;
        binding.setDebugContactCapture(Source.WORLD.ordinal(), true);
        try {
            if (world != null && world.root != null) debug = binding.snapshot(Source.WORLD.ordinal(), false);
        } catch (RuntimeException | Error failure) {
            binding.setDebugContactCapture(Source.WORLD.ordinal(), false);
            throw failure;
        }
        return true;
    }

    public void stopDebug() {
        if (binding != null) binding.setDebugContactCapture(Source.WORLD.ordinal(), false);
        debug = null;
    }

    private void close() {
        PhysicsDebug.retire(this);
        if (binding != null) binding.close();
        binding = null;
        histories.clear();
    }

    public static void retire(PlayerSession owner) {
        retire(owner, End.RETIRED);
    }

    public static void replaced(PlayerSession owner) {
        retire(owner, End.REPLACED);
    }

    private static synchronized void retire(PlayerSession owner, End reason) {
        if (owner == null) return;
        ACTIVE.values()
            .removeIf(session -> {
                if (session.owner != owner) return false;
                PhysicsDebug.retire(session, reason);
                session.close();
                return true;
            });
    }

    // GameRendererMixin.java:17-20. Revoke disabled and removed owners even when no level is drawn.
    public static synchronized void beginFrame(Minecraft mc) {
        frame++;
        frameCamera = null;
        if (!Config.PHYSICS_ENABLED || mc.theWorld == null || ACTIVE.isEmpty()) LOD.clear();
        var it = ACTIVE.entrySet()
            .iterator();
        while (it.hasNext()) {
            var entry = it.next();
            var player = entry.getKey();
            var session = entry.getValue();
            if (player.isDead || mc.theWorld == null
                || player.worldObj != mc.theWorld
                || player != mc.thePlayer && mc.theWorld.getEntityByID(player.getEntityId()) != player) {
                PhysicsDebug.retire(session, End.LEFT_WORLD);
                session.close();
                it.remove();
                continue;
            }
            session.mode = Mode.SUSPENDED;
            if (!Config.PHYSICS_ENABLED) session.suspendAll();
        }
    }

    // AnimatableEntity.java:640-662, CustomHumanoidEntity.java:152-164, CustomPlayerEntity.java:33-45.
    // The local producer publishes animation changes even when its body is hidden. Consumers stop updating.
    static boolean runRequired(boolean local, boolean hideOthers, boolean disabled) {
        return local || !(hideOthers || disabled);
    }

    private static boolean runRequired(Minecraft mc, EntityPlayer player) {
        var info = ExtendedModelInfo.get(player);
        return runRequired(player == mc.thePlayer, Config.DISABLE_OTHER_MODEL, info != null && info.isDisabled());
    }

    /**
     * ActiveRenderInfo may run twice for stereo. Both eyes use the same frame and published player poses.
     * AnimationParallelTicker.java:143-223 prepares registered players before the level renderer. The 1.7
     * parser and bones are shared and mutable, so the pose work stays on the client thread.
     */
    public static void scheduleWorld(Minecraft mc, FloatBuffer modelView) {
        if (frameCamera != null || mc == null
            || modelView == null
            || mc.theWorld == null
            || mc.thePlayer == null
            || mc.renderViewEntity == null
            || CustomPlayerRenderer.isPreviewRendering()
            || AngelicaCompat.isRenderingShadow()) return;
        float partial = mc.timer.renderPartialTicks;
        frameCamera = FrameCamera.capture(mc, modelView, partial);
        var camera = frameCamera.pose;
        var renderer = ClientProxy.getInstance();
        if (renderer == null) return;
        var frameConfig = Settings.current();
        // WorldEntityUpdates.java:248-278,343-364. Presentation and physics gates cannot stop the
        // local producer. Publish its WORLD pose once, even without a native physics binding.
        if (!mc.thePlayer.isDead && mc.thePlayer.worldObj == mc.theWorld && !mc.isGamePaused()) {
            sample(renderer, mc.thePlayer, partial);
        }
        double ticks = mc.theWorld.getTotalWorldTime() + (double) partial;
        try {
            // WorldEntityUpdates.java:127-133,248-278. Resolve only selected world players, never GUI tiles.
            // A new remote installation cannot take a budget slot until the next ranking.
            for (Object value : mc.theWorld.playerEntities) {
                if (!(value instanceof EntityPlayer player) || player.isDead
                    || player.worldObj != mc.theWorld
                    || player == mc.thePlayer
                    || !runRequired(mc, player)) continue;
                try {
                    var model = renderer.worldModel(player);
                    var session = installed(player);
                    if (session != null && (model == null || model.playerPhysics != session.plan))
                        replaced(session.owner);
                    if (model != null) REMOTE.add(player);
                } catch (RuntimeException | LinkageError failure) {
                    ysmu.LOG.warn("Cannot resolve world model for player {}", player.getEntityId(), failure);
                }
            }

            if (frameConfig.enabled() && camera != null) {
                // Preserve registration order for tied distances, without holding the registry during callbacks.
                synchronized (PlayerPhysicsSession.class) {
                    for (var entry : ACTIVE.entrySet()) {
                        var player = entry.getKey();
                        var session = entry.getValue();
                        var world = session.histories.get(Source.WORLD);
                        if (session.binding == null || world != null && world.failed) continue;
                        if (!runRequired(mc, player)) {
                            session.suspendWorld();
                            continue;
                        }
                        boolean exempt = player == mc.thePlayer || PhysicsDebug.selected(session);
                        OWNERS.add(player);
                        CANDIDATES.add(
                            camera.candidate(
                                player.getEntityId(),
                                exempt,
                                lerp(player.lastTickPosX, player.posX, partial),
                                lerp(player.lastTickPosY, player.posY, partial) - player.yOffset + player.height * 0.5,
                                lerp(player.lastTickPosZ, player.posZ, partial)));
                    }
                }
                LOD.evaluate(CANDIDATES, frameConfig, frame, ticks, MODES);
                for (int i = 0; i < OWNERS.size(); i++) {
                    var session = installed(OWNERS.get(i));
                    if (session == null) continue;
                    session.mode = MODES.get(i);
                    if (session.mode == Mode.SUSPENDED) session.suspendWorld();
                }
            }
            // WorldEntityUpdates.java:248-278,316-333. Physics LOD only controls the physics step.
            // Every assigned remote consumer participates in the ordinary animation rate decision.
            if (!mc.isGamePaused()) {
                for (var player : REMOTE) sample(renderer, player, partial);
            }
        } finally {
            OWNERS.clear();
            REMOTE.clear();
            CANDIDATES.clear();
            MODES.clear();
        }
    }

    private static void sample(CustomPlayerRenderer renderer, EntityPlayer player, float partial) {
        try {
            renderer.sampleWorldPose(player, partial);
        } catch (RuntimeException | LinkageError failure) {
            ysmu.LOG.warn("Cannot sample world pose for player {}", player.getEntityId(), failure);
        }
    }

    /**
     * PlayerPhysicsSession.java:68-79. A new discontinuity can land before the next animation
     * tick, even when no admitted tick saw the intervening interpolation.
     */
    static boolean landed(EntityPlayer player, float partial) {
        var session = installed(player);
        if (session == null || session.target == null
            || session.binding == null
            || session.initial != null
            || !Config.PHYSICS_ENABLED
            || session.mode == Mode.SUSPENDED && !PhysicsDebug.selected(session)) return false;
        var world = session.histories.get(Source.WORLD);
        return world != null && world.needsLanding() && !session.target.pending(player, partial);
    }

    private void suspendAll() {
        debug = null;
        histories.values()
            .forEach(History::suspend);
    }

    private void suspendWorld() {
        var world = histories.get(Source.WORLD);
        if (world != null) world.suspend();
        debug = null;
    }

    public static void endFrame() {
        frameCamera = null;
    }

    public static synchronized PhysicsBonePose draw(PlayerSession owner, EntityPlayer player, GeoModel model,
        Source source, float partial, boolean seated, boolean eligible, MolangParser parser, PlaybackCapture playback) {
        var session = ACTIVE.get(player);
        if (session != null && (owner != session.owner || model.playerPhysics != session.plan)) {
            ACTIVE.remove(player);
            PhysicsDebug.retire(session, End.REPLACED);
            session.close();
            session = null;
        }
        if (!Config.PHYSICS_ENABLED || !runRequired(Minecraft.getMinecraft(), player)) {
            if (session != null) session.suspendAll();
            return null;
        }
        if (model.playerPhysics == null || owner == null || !NativePhysics.available()) return null;
        if (session == null) {
            if (!eligible) return null;
            session = new PlayerPhysicsSession(owner, model, parser);
            ACTIVE.put(player, session);
        }
        if (session.binding == null) return null;
        if (source == Source.WORLD && frameCamera != null
            && session.mode == Mode.SUSPENDED
            && player != Minecraft.getMinecraft().thePlayer
            && !PhysicsDebug.selected(session)) return null;
        try {
            return session.update(player, source, partial, seated, eligible, playback);
        } catch (RuntimeException | LinkageError failure) {
            session.pose.restore();
            session.close();
            ysmu.LOG.warn("Visual physics disabled for entity {}", player.getEntityId(), failure);
            return null;
        } catch (OutOfMemoryError failure) {
            session.pose.restore();
            session.close();
            throw failure;
        }
    }

    private PhysicsBonePose update(EntityPlayer player, Source source, float partial, boolean seated, boolean eligible,
        PlaybackCapture playback) {
        History history = histories.computeIfAbsent(source, ignored -> new History(plan.dynamicCount));
        if (history.failed) return null;
        // PlayerPhysicsSession.java:98-107. Only a fresh evaluation can supply parameters. A skipped
        // animation frame can draw the existing physics delta without sampling the borrowed parser.
        if (history.dimension != player.dimension) history.suspend();
        if (!eligible && !history.hasDelta) return null;
        float[] attributes = pose.capture();
        boolean interpolating = target != null && target.pending(player, partial);
        if (eligible && (history.processed != frame || history.held && !interpolating)) {
            var captured = root(player, source, partial, seated);
            Root root = new Root(
                captured.x(),
                captured.y(),
                captured.z(),
                captured.qx(),
                captured.qy(),
                captured.qz(),
                captured.qw());
            double ticks = player.worldObj.getTotalWorldTime() + (double) partial;
            boolean skip = source == Source.WORLD && mode == Mode.REUSE_ONLY;
            var action = history.decide(frame, ticks, player.dimension, root, skip, interpolating);
            history.held = false;
            history.processed = frame;
            history.renderRoot = captured;
            if (action != null) {
                boolean evaluate = action == Action.RESET || action == Action.ADVANCE;
                if (evaluate && initial != null && !plan.initialize(programs, initial)) {
                    ysmu.LOG.warn("Invalid initial physics values for entity {}", player.getEntityId());
                    PhysicsDebug.failure(this, Reason.INITIAL_VALUES, null);
                    close();
                    return null;
                }
                boolean valid = !evaluate || plan.sample(programs, parameters);
                if (evaluate && initial != null) {
                    if (!binding.resolve(initial)) {
                        ysmu.LOG.warn("Invalid physics configuration for entity {}", player.getEntityId());
                        PhysicsDebug.failure(this, Reason.CONFIGURATION, null);
                        close();
                        return null;
                    }
                    initial = null;
                }
                if (!valid) {
                    if (source == Source.WORLD) PhysicsDebug.failure(this, Reason.INVALID_INPUT, null);
                    invalid(source, history, player, "invalid sample parameters");
                    return null;
                }
                double dt = history.root == null ? 0 : (ticks - history.ticks) / 20;
                var result = binding.process(
                    source.ordinal(),
                    action,
                    dt,
                    root,
                    attributes,
                    evaluate ? parameters : null,
                    history.delta);
                switch (result) {
                    case OK, RESET -> {
                        Root previous = history.root;
                        history.root = root;
                        history.ticks = ticks;
                        history.dimension = player.dimension;
                        history.published = frame;
                        history.hasDelta = result == NativePhysics.Result.OK;
                        history.sample = history.hasDelta ? new Object() : null;
                        if (source == Source.WORLD) {
                            diagnostic = null;
                            if (PhysicsDebug.selected(this)) {
                                boolean recording = PhysicsDebug.recording(player);
                                try {
                                    debug = binding.snapshot(source.ordinal(), recording);
                                } catch (IllegalStateException failure) {
                                    debug = null;
                                    ysmu.LOG.warn("Cannot read visual physics snapshot", failure);
                                }
                                if (recording) PhysicsDebug.sample(
                                    this,
                                    root,
                                    previous,
                                    dt,
                                    attributes,
                                    history.delta,
                                    !history.hasDelta,
                                    playback,
                                    debug);
                            }
                        }
                    }
                    case INVALID_INPUT -> {
                        if (source == Source.WORLD)
                            PhysicsDebug.failure(this, Reason.INVALID_INPUT, binding.diagnostic());
                        invalid(source, history, player, binding.invalidInput());
                    }
                    case SKIPPED -> history.held = action == Action.HOLD;
                    case CREATION_FAILURE, SOLVER_FAULT -> {
                        if (source == Source.WORLD) {
                            debug = null;
                            PhysicsDebug.failure(
                                this,
                                result == NativePhysics.Result.CREATION_FAILURE ? Reason.WORLD_CREATION
                                    : Reason.SOLVER_FAULT,
                                null);
                        }
                        history.failed = true;
                        history.hasDelta = false;
                        ysmu.LOG.warn("Visual physics {} for entity {}", result, player.getEntityId());
                    }
                }
            }
        }
        if (!history.hasDelta) return null;
        pose.apply(binding, history.delta);
        // PlayerPhysicsSession.java:228-237. A held sample can outlive its frame transform.
        pose.sample = history.sample;
        pose.root = history.processed == frame ? history.renderRoot : null;
        return pose;
    }

    private void invalid(Source source, History history, EntityPlayer player, String reason) {
        if (source == Source.WORLD) {
            debug = null;
            diagnostic = reason;
        }
        history.invalid(player, reason);
    }

    static final class History {

        final float[] delta;
        long processed = Long.MIN_VALUE, published;
        double ticks;
        Root root;
        Object sample;
        PhysicsRenderRoot renderRoot;
        int dimension;
        boolean hasDelta, reported, failed, held;

        void suspend() {
            root = null;
            sample = null;
            renderRoot = null;
            hasDelta = false;
        }

        void discontinuity() {
            suspend();
            processed = Long.MIN_VALUE;
        }

        boolean needsLanding() {
            return !failed && (processed == Long.MIN_VALUE || held);
        }

        History(int count) {
            delta = new float[7 * count];
        }

        Action decide(long id, double now, int level, Root current, boolean reuseOnly, boolean interpolating) {
            if (level != dimension) suspend();
            if (root == null) return interpolating ? Action.HOLD : Action.RESET;
            if (current.distanceSquared(root) >= 256 || now - ticks >= 5) return Action.RESET;
            if (reuseOnly && id - published == 1) return null;
            return now <= ticks ? Action.REUSE : Action.ADVANCE;
        }

        void invalid(EntityPlayer player, String diagnostic) {
            root = null;
            sample = null;
            renderRoot = null;
            hasDelta = false;
            if (!reported) ysmu.LOG.warn("Invalid physics input for entity {}: {}", player.getEntityId(), diagnostic);
            reported = true;
        }
    }

    private static double lerp(double from, double to, float partial) {
        return from + (to - from) * partial;
    }

    // WorldEntityUpdates.java:488-543 and PhysicsRenderRoot.java:19-29,55-77.
    private static PhysicsRenderRoot root(EntityPlayer player, Source source, float partial, boolean seated) {
        boolean inventory = source == Source.INVENTORY;
        float yaw = GeoReplacedEntityRenderer.bodyYaw(player, partial, seated && !inventory);
        if (inventory) return PhysicsRenderRoot.inventory(yaw);
        float angle = (float) Math.toRadians(180 - yaw);
        var q = new Quaternionf().rotationY(angle);
        var local = new Matrix4f();
        if (!player.isPlayerSleeping()) local.rotate(q);
        if (player.deathTime > 0) {
            float amount = (float) Math.sqrt((player.deathTime + partial - 1) / 20 * 1.6f);
            local.rotateZ((float) Math.toRadians(90 * Math.min(1, amount)));
        } else if (player.isPlayerSleeping()) {
            local.rotateY((float) Math.toRadians(GeoReplacedEntityRenderer.playerSleepRotation(player, yaw)))
                .rotateX((float) (-Math.PI / 2))
                .translate(0, -1.8f, 0);
        }
        local.translate(0, 0.01f, 0)
            .getNormalizedRotation(q)
            .normalize();
        float dx = local.m30(), dy = local.m31(), dz = local.m32();
        Matrix4f seat = VehicleRenderer.currentSeat(player, partial);
        var draw = seat == null ? null : new Quaternionf(q);
        if (seat != null) {
            local.mulLocal(seat);
            var forward = local.getColumn(2, new Vector3f())
                .normalize();
            var right = local.getColumn(1, new Vector3f())
                .cross(forward)
                .normalize();
            var up = forward.cross(right, new Vector3f());
            new Matrix3f(right, up, forward).getNormalizedRotation(q)
                .normalize();
        }
        return new PhysicsRenderRoot(
            lerp(player.lastTickPosX, player.posX, partial) + local.m30(),
            lerp(player.lastTickPosY, player.posY, partial) + local.m31(),
            lerp(player.lastTickPosZ, player.posZ, partial) + local.m32(),
            dx,
            dy,
            dz,
            q.x,
            q.y,
            q.z,
            q.w,
            seat,
            draw);
    }
}
