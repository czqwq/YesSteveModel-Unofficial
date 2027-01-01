package com.fox.ysmu.client.animation.controller;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;

import org.apache.commons.lang3.StringUtils;

import com.fox.ysmu.api.rendering.BonePoseView;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.AnimationEntry;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.Controller;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.ControllerSet;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.State;
import com.fox.ysmu.client.animation.controller.ProjectileTimelineRuntime.Player;
import com.fox.ysmu.client.animation.molang.CtrlScriptBinding;
import com.fox.ysmu.client.animation.molang.MolangFrameContext;
import com.fox.ysmu.client.animation.molang.MolangInstructionExecutor;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.animation.molang.YsmSoundFunction;
import com.fox.ysmu.client.animation.molang.YsmSyncFunction;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.audio.MolangSoundContext;
import com.fox.ysmu.client.audio.MolangSoundPlayback;
import com.fox.ysmu.client.gui.overlay.DebugAnimationScreen;
import com.fox.ysmu.client.render.WorldPose;
import com.fox.ysmu.client.renderer.ReplacementPose;
import com.fox.ysmu.expression.host.ModelSoundId;
import com.fox.ysmu.expression.host.MolangExecutionFailures;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.core.PlayState;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.builder.ILoopType.EDefaultLoopTypes;
import software.bernie.geckolib3.core.controller.BlendTransition;
import software.bernie.geckolib3.core.molang.MolangActionPermission;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;
import software.bernie.geckolib3.core.molang.expressions.MolangExpression;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

/**
 * 1.7 arrows and vehicles share geometry, but each replacement owns its controllers, expression scope and
 * playback clocks. See CustomProjectileEntity.java:49-87 and CustomVehicleEntity.java:46-93 at 9f11443.
 */
public final class ProjectileControllerRuntime {

    private static final Map<Integer, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final int MAX_DEPTH = 5;

    private ProjectileControllerRuntime() {}

    /** Extension point retained for callers supplying a custom set of implicit clips. */
    public interface ImplicitAnimationSelector {

        void select(ResourceLocation animId, List<ActiveAnimation> result, Set<String> managedAnims, double ageInTicks);
    }

    public static final class ProjectileState {

        public static final ProjectileState AIRBORNE = new ProjectileState(true, false, false, false);

        final boolean inAir;
        final boolean inGround;
        final boolean onFire;
        final boolean inWater;

        public ProjectileState(boolean inAir, boolean inGround, boolean onFire, boolean inWater) {
            this.inAir = inAir;
            this.inGround = inGround;
            this.onFire = onFire;
            this.inWater = inWater;
        }

        public static ProjectileState of(boolean inGround, boolean inWater, boolean onFire) {
            return new ProjectileState(!inGround, inGround, onFire, inWater);
        }
    }

    /** The same clip may occupy several slots with different clocks. Never merge by animation name. */
    public static final class ActiveAnimation {

        public final String name;
        public final double startTick;
        public final double sampleTick;
        public final boolean additiveRotation;
        public final String controller;
        public final float weight;
        public final ReplacementPose.Track track;
        public final boolean coded;
        /** NaN when the channel is in its ordinary running phase. */
        public final float beginning;
        public final float ending;

        ActiveAnimation(String name, double startTick) {
            this(name, startTick, 0, false, name, 1, new ReplacementPose.Track(), false, Float.NaN, Float.NaN);
        }

        ActiveAnimation(String name, double startTick, double sampleTick, boolean additiveRotation, String controller,
            float weight, ReplacementPose.Track track, boolean coded, float beginning, float ending) {
            this.track = track;
            this.coded = coded;
            this.beginning = beginning;
            this.ending = ending;
            this.name = name;
            this.startTick = startTick;
            this.sampleTick = sampleTick;
            this.additiveRotation = additiveRotation;
            this.controller = controller;
            this.weight = weight;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private static final class Session {

        final Entity entity;
        final ResourceLocation model;
        final ResourceLocation animId;
        final ControllerSet definitions;
        final AnimationStore store;
        final MolangPhysicsRuntime.SubEntityScope scope = new MolangPhysicsRuntime.SubEntityScope();
        final ReplacementPose history = new ReplacementPose();
        WorldPose worldPose;
        final Map<String, RuntimeState> controllers = new HashMap<>();
        final Map<String, MolangExpression> programs = new HashMap<>();
        final List<Player> flatPlayers = new ArrayList<>();

        Session(Entity entity, ResourceLocation model, ResourceLocation animId, ControllerSet definitions,
            AnimationStore store) {
            this.entity = entity;
            this.model = model;
            this.animId = animId;
            this.definitions = definitions;
            this.store = store;
        }

        void retire() {
            // Server disconnect may clear the model catalog off the client thread.
            var mc = Minecraft.getMinecraft();
            if (mc != null && !mc.func_152345_ab()) mc.func_152344_a(this::release);
            else release();
        }

        void release() {
            if (worldPose != null) worldPose.invalidate();
            worldPose = null;
            MolangSoundPlayback.releaseOwner(this);
        }
    }

    private static final class RuntimeState {

        final Set<String> visited = new HashSet<>();
        final List<Player> players = new ArrayList<>();
        State state;
        BlendTransition transition = BlendTransition.linear(0);
        RuntimeState child;
        Player coded;
        boolean anyFinished;
        boolean allFinished;

        void publishCompletion() {
            var parser = GeckoLibCache.getInstance().parser;
            parser.setValue("query.any_animation_finished", anyFinished ? 1 : 0);
            parser.setValue("query.all_animations_finished", allFinished ? 1 : 0);
        }

        void resetPlayers() {
            for (Player player : players) player.reset();
            players.clear();
            if (coded != null) {
                coded.reset();
                coded = null;
            }
        }
    }

    /**
     * The renderer keeps this scope open through pose sampling. A replacement of the actual entity,
     * animation store or controller definitions retires the old owner even if the numeric id is reused.
     */
    public static Frame begin(int entityId, ResourceLocation animId, AnimationStore store, double ageInTicks) {
        Entity entity = MolangFrameContext.getFrameEntity();
        ResourceLocation model = MolangFrameContext.getMainModelId();
        if (model == null) model = ModelIdUtil.getMainId(ModelIdUtil.getParentModelId(animId));
        ControllerSet definitions = OpenYsmAnimationControllerRegistry.get(animId);
        Session session = SESSIONS.get(entityId);
        if (session == null || session.entity != entity
            || !session.model.equals(model)
            || !session.animId.equals(animId)
            || session.definitions != definitions
            || session.store != store) {
            if (session != null) session.retire();
            session = new Session(entity, model, animId, definitions, store);
            SESSIONS.put(entityId, session);
        }
        return new Frame(session, ageInTicks);
    }

    /** EntityRenderOutputs.java:50-62. Both replacement renderers use the submodel id as their store key. */
    public static BonePoseView previousModelState(Entity entity) {
        var session = SESSIONS.get(entity.getEntityId());
        if (session == null || session.entity != entity
            || session.worldPose == null
            || entity.isDead
            || session.store == null
            || session.store.isClosed()) return null;
        var current = GeckoLibCache.getInstance()
            .getGeoModels()
            .get(session.animId);
        return session.worldPose.matches(current) ? session.worldPose.borrow() : null;
    }

    /** ClientRootCommand.java:70-126. Ignore retired installations and recycled entity ids. */
    public record WatchTarget(ResourceLocation model, Set<String> controllers, boolean roaming) {}

    public static WatchTarget watchTarget(Entity entity) {
        var session = SESSIONS.get(entity.getEntityId());
        if (session == null || session.entity != entity || session.store == null || session.store.isClosed())
            return null;
        return new WatchTarget(
            session.model,
            Set.copyOf(session.controllers.keySet()),
            session.scope.hasRoamingOwner());
    }

    public static final class Frame implements AutoCloseable {

        private final Session session;
        private final MolangPhysicsRuntime.Scope scope;
        private final PackUserFunctions.Scope functions;
        private final YsmSyncFunction.Evaluation sync;
        private final boolean allowEmitting;
        final double age;
        final List<ActiveAnimation> poses = new ArrayList<>();

        private Frame(Session session, double age) {
            this.session = session;
            this.age = age;
            this.scope = session.scope.open(session.model, age);
            this.functions = new PackUserFunctions.Scope(session.model);
            this.sync = YsmSyncFunction.withoutPlayer();
            this.allowEmitting = !MolangFrameContext.getRenderContext()
                .irisShadow() && (session.entity == null || !session.entity.isDead);
        }

        @Override
        public void close() {
            try {
                sync.close();
            } finally {
                try {
                    functions.close();
                } finally {
                    scope.close();
                }
            }
        }

        public void applyPose(GeoModel model) {
            session.history.apply(model, session.store, poses, age);
            if (session.entity == null || !MolangFrameContext.getRenderContext()
                .isWorldBody()) return;
            if (session.worldPose == null || !session.worldPose.matches(model)) {
                if (session.worldPose != null) session.worldPose.invalidate();
                session.worldPose = new WorldPose(model);
            }
            session.worldPose.extract();
        }

        ReplacementPose history() {
            return session.history;
        }

        Animation clip(String name) {
            return session.store == null || name == null ? null : session.store.get(name);
        }

        public void adoptRoaming(UUID owner, Map<String, Double> values) {
            session.scope.adoptRoaming(owner, values);
        }

        /** ProjectileControllerCollection.java:26-36 and ProjectileMainPredicate.java:12-30. */
        public List<ActiveAnimation> projectile(ProjectileState state) {
            slot("projectile.pre_main", null, false);
            String main = state.inWater ? "water" : state.onFire ? "fire" : state.inGround ? "ground" : "air";
            // The upstream discovery table uses "fly", although its predicate selects "air" in flight.
            if (declared("projectile.main") || PackUserFunctions.scriptForController("projectile.main") != null
                || present("water")
                || present("ground")
                || present("fly")
                || present("fire")) slot("projectile.main", main, false);
            slot("projectile.post_main", null, false);
            parallel("projectile", "parallel");
            return poses;
        }

        private boolean declared(String name) {
            return session.definitions != null && session.definitions.declaredNames.contains(name);
        }

        private boolean present(String name) {
            Animation clip = clip(name);
            return clip != null && (clip.boneAnimations != null && !clip.boneAnimations.isEmpty()
                || clip.soundKeyFrames != null && !clip.soundKeyFrames.isEmpty()
                || clip.particleKeyFrames != null && !clip.particleKeyFrames.isEmpty()
                || clip.customInstructionKeyframes != null && !clip.customInstructionKeyframes.isEmpty());
        }

        /** ParallelControllerDiscovery.java:28-31,66-79. Each slot has a distinct hybrid controller. */
        void parallel(String category, String family) {
            for (int i = 0; i < 8; i++) {
                String name = family + i;
                slot(category + "." + family + "_" + i, present(name) ? name : null, true);
            }
        }

        void slot(String name, String fallback, boolean parallel) {
            Controller definition = session.definitions == null ? null : session.definitions.controllers.get(name);
            if (definition == null && declared(name)) return;
            var script = PackUserFunctions.scriptForController(name);
            if (definition == null && fallback == null && script == null) return;
            RuntimeState runtime = session.controllers.computeIfAbsent(name, ignored -> new RuntimeState());
            // HybridAnimationController.java:86-102. A missing initial state cannot select the coded branch.
            if (definition != null) {
                advance(runtime, definition, 1);
                if (runtime.state == null || !"ysm-builtin".equals(runtime.state.name)) {
                    if (DebugAnimationScreen.watches(session.entity, name))
                        DebugAnimationScreen.state(session.entity, name, stateName(runtime));
                    return;
                }
            }
            if (runtime.coded == null) {
                // Both collections use 0.1 s on main/move/ride and no transition on pre/post/parallel.
                boolean moving = name.equals("projectile.main") || name.equals("vehicle.main")
                    || name.equals("vehicle.move")
                    || name.equals("vehicle.ride");
                runtime.coded = new Player(
                    definition == null ? BlendTransition.linear(moving ? 2 : 0) : runtime.transition,
                    true);
            }
            Player player = runtime.coded;
            PlayState choice = null;
            // CodedAnimationController.java:68-126,139-146. Only the first bound handler runs. A return
            // outside 2/3/4 delegates to the original predicate after retaining immediate script effects.
            if (script != null) {
                runtime.anyFinished = runtime.allFinished = player.finished();
                runtime.publishCompletion();
                var parser = GeckoLibCache.getInstance().parser;
                parser.setValue("query.anim_time", player.sampleTick() / 20);
                try (var sounds = soundScope(player, true); var actions = MolangActionPermission.push(allowEmitting)) {
                    choice = CtrlScriptBinding.evaluateReplacement(script, parser, player);
                }
            }
            if (choice == null) {
                choice = fallback == null ? PlayState.STOP : PlayState.CONTINUE;
                if (fallback != null) player.setAnimation(fallback, parallel ? EDefaultLoopTypes.LOOP : null);
            }
            player.advance(this, name, choice, name.contains(".parallel_"));
            if (DebugAnimationScreen.watches(session.entity, name)) DebugAnimationScreen
                .state(session.entity, name, (definition == null ? "" : "[builtin] ") + player.debugState());
        }

        // BedrockAnimationController.java:190-205, HybridAnimationController.java:45-52.
        private static String stateName(RuntimeState runtime) {
            String path = "";
            while (runtime.child != null && runtime.state != null && runtime.state.subEntryName() != null) {
                path += (path.isEmpty() ? "" : ".") + runtime.state.subEntryName();
                runtime = runtime.child;
            }
            if (runtime.state == null) return "(null)";
            return path.isEmpty() ? runtime.state.name : "[" + path + "] " + runtime.state.name;
        }

        private void advance(RuntimeState runtime, Controller definition, int depth) {
            try (var sounds = soundScope(runtime, true); var actions = MolangActionPermission.push(allowEmitting)) {
                advanceState(runtime, definition, depth);
            }
        }

        private void advanceState(RuntimeState runtime, Controller definition, int depth) {
            boolean initializing = runtime.state == null;
            runtime.publishCompletion();
            if (initializing) {
                State initial = definition.getInitialState();
                if (initial == null) return;
                transition(runtime, initial, definition.name);
            }
            // BedrockAnimationController.java:105-116,258-306. Follow empty states only, guarding each batch.
            State state = OpenYsmPlayerControllerRuntime.advanceStates(
                runtime.state,
                initializing,
                runtime.visited,
                current -> next(runtime, definition, current),
                (previous, target) -> transition(runtime, target, definition.name));
            if (state.subEntryName() != null) {
                if (depth < MAX_DEPTH) {
                    var child = session.definitions.controllers.get(definition.name + "." + state.subEntryName());
                    if (child != null) {
                        if (runtime.child == null) runtime.child = new RuntimeState();
                        advance(runtime.child, child, depth + 1);
                    }
                }
                return;
            }
            boolean any = false;
            boolean all = true;
            for (int i = 0; i < state.playerCount(); i++) {
                AnimationEntry entry = state.animations.get(i);
                boolean applies = condition(entry.condition);
                if (runtime.players.size() == i) runtime.players.add(new Player(runtime.transition, false));
                Player player = runtime.players.get(i);
                player.setAnimation(entry.animationName, null);
                player.process(this, definition.name, applies, false, false);
                if (applies) {
                    any |= player.finished();
                    all &= player.finished();
                }
            }
            runtime.anyFinished = any || all;
            runtime.allFinished = all;
        }

        private State next(RuntimeState runtime, Controller definition, State current) {
            if (current.playerCount() == 0) {
                runtime.anyFinished = runtime.allFinished = true;
                runtime.publishCompletion();
            }
            for (var edge : current.transitions) {
                // A true edge to a missing target stops this batch before later conditions are evaluated.
                if (condition(edge.condition)) return definition.states.get(edge.targetState);
            }
            return null;
        }

        private void transition(RuntimeState runtime, State target, String name) {
            // BedrockAnimationController.java:309-371. Controller sounds and each animation's sounds are distinct.
            MolangSoundPlayback.stopAll(runtime);
            if (runtime.child != null) {
                runtime.child.publishCompletion();
                transition(runtime.child, null, name + "." + runtime.state.subEntryName());
                runtime.child = null;
                runtime.publishCompletion();
            }
            try (var sounds = soundScope(runtime, true); var actions = MolangActionPermission.push(allowEmitting)) {
                if (runtime.state != null) execute(runtime.state.onExit, name);
                if (target != null) {
                    execute(target.onEntry, name);
                    for (String sound : target.soundEffects) {
                        if (StringUtils.isNotBlank(sound)) play(sound);
                    }
                }
            }
            runtime.resetPlayers();
            runtime.state = target;
            if (target != null) runtime.transition = target.blendTransition == null
                ? BlendTransition.linear(Math.max(0, target.blendTransitionTicks))
                : target.blendTransition;
        }

        private boolean condition(String text) {
            if (StringUtils.isBlank(text)) return true;
            try {
                return Math.abs(
                    session.programs.computeIfAbsent(text, ProjectileControllerRuntime::compile)
                        .get())
                    > 0.000001d;
            } catch (RuntimeException failure) {
                MolangExecutionFailures.rethrowIfExtensionFailure(failure);
                OpenYsmAnimationControllerRegistry.warnOnce(
                    "sub-condition:" + text,
                    "Failed to evaluate replacement condition " + text + ": " + failure);
                return false;
            }
        }

        private void execute(List<String> statements, String controller) {
            for (String text : statements) {
                if (StringUtils.isNotBlank(text)) {
                    var program = session.programs.computeIfAbsent(text, ProjectileControllerRuntime::compile);
                    MolangInstructionExecutor.execute(program, controller);
                }
            }
        }

        MolangSoundContext soundScope(Object token, boolean applies) {
            return MolangSoundContext.push(session, session.entity, session.model, token, false, allows(applies));
        }

        boolean allows(boolean applies) {
            return applies && allowEmitting;
        }

        void play(String sound) {
            YsmSoundFunction.play(session.entity, ModelSoundId.numeric(0), sound, 0, 1, 1);
        }

        void legacy(List<String> names) {
            var players = session.flatPlayers;
            while (players.size() > names.size()) players.remove(players.size() - 1)
                .reset();
            for (int i = 0; i < names.size(); i++) {
                if (players.size() == i) players.add(new Player(BlendTransition.linear(0), false));
                String name = names.get(i);
                var player = players.get(i);
                player.setAnimation(name, null);
                player.process(this, name, true, false, false);
            }
        }
    }

    private static MolangExpression compile(String text) {
        try {
            return GeckoLibCache.getInstance().parser.parseExpression(text);
        } catch (Exception failure) {
            OpenYsmAnimationControllerRegistry
                .warnOnce("sub-program:" + text, "Failed to parse replacement program " + text + ": " + failure);
            return MolangParser.ZERO;
        }
    }

    private static double eval(String expression) {
        return StringUtils.isBlank(expression) ? 1 : compile(expression).get();
    }

    public static List<String> getActiveAnimations(int entityId, ResourceLocation animId, double ageInTicks) {
        return getActiveAnimations(entityId, animId, ageInTicks, ProjectileState.AIRBORNE);
    }

    public static List<String> getActiveAnimations(int entityId, ResourceLocation animId, double ageInTicks,
        ProjectileState state) {
        List<String> names = new ArrayList<>();
        for (var entry : getActiveAnimationEntries(entityId, animId, ageInTicks, state)) names.add(entry.name);
        return names;
    }

    public static List<ActiveAnimation> getActiveAnimationEntries(int entityId, ResourceLocation animId,
        double ageInTicks, ProjectileState state) {
        try (Frame frame = begin(entityId, animId, ClientModelManager.animationStoreFor(animId), ageInTicks)) {
            return frame.projectile(state);
        }
    }

    public static List<ActiveAnimation> getActiveAnimationEntries(int entityId, ResourceLocation animId,
        double ageInTicks, ImplicitAnimationSelector selector) {
        try (Frame frame = begin(entityId, animId, ClientModelManager.animationStoreFor(animId), ageInTicks)) {
            ControllerSet set = frame.session.definitions;
            Set<String> managed = set == null ? Collections.emptySet() : new HashSet<>();
            if (set != null) {
                for (Controller controller : set.controllers.values()) {
                    if (controller.name.indexOf('.', controller.name.indexOf('.') + 1) >= 0) continue;
                    frame.slot(controller.name, null, false);
                    for (State state : controller.states.values())
                        for (AnimationEntry entry : state.animations) managed.add(entry.animationName);
                }
            }
            selector.select(animId, frame.poses, managed, ageInTicks);
            return frame.poses;
        }
    }

    public static void clear() {
        SESSIONS.values()
            .forEach(Session::retire);
        SESSIONS.clear();
    }

    public static void cleanupEntity(int entityId) {
        Session previous = SESSIONS.remove(entityId);
        if (previous != null) previous.retire();
    }

    static void forget(int entityId, ResourceLocation animId) {
        Session previous = SESSIONS.get(entityId);
        if (previous != null && previous.animId.equals(animId) && SESSIONS.remove(entityId, previous))
            previous.retire();
    }

    public static void cleanupAnimation(ResourceLocation animId) {
        SESSIONS.forEach(
            (id, session) -> { if (session.animId.equals(animId) && SESSIONS.remove(id, session)) session.retire(); });
    }

    static void retireRemovedEntities() {
        SESSIONS.forEach((id, session) -> {
            Entity entity = session.entity;
            if (entity == null) return;
            if ((entity.isDead || entity.worldObj == null || entity.worldObj.getEntityByID(id) != entity)
                && SESSIONS.remove(id, session)) session.retire();
        });
    }
}
