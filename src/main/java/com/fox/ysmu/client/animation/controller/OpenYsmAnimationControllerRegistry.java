package com.fox.ysmu.client.animation.controller;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.minecraft.util.ResourceLocation;

import org.apache.commons.lang3.StringUtils;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.AnimationDomain;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.AnimationEntry;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.Controller;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.ControllerSet;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.State;
import com.fox.ysmu.client.animation.controller.OpenYsmControllerDefinitions.Transition;
import com.fox.ysmu.client.animation.molang.MolangEventCatalog;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.client.preview.DetachedPreviewTarget;
import com.fox.ysmu.util.ControllerUtils;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.builder.controller.AnimationControllerData;
import software.bernie.geckolib3.core.controller.BlendTransition;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.MolangStringPool;

public final class OpenYsmAnimationControllerRegistry {

    private static final Map<ResourceLocation, ControllerSet> CONTROLLERS = new ConcurrentHashMap<>();
    private static final Set<String> WARNED = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private OpenYsmAnimationControllerRegistry() {}

    public static void register(ResourceLocation animationId, Iterable<byte[]> controllerFiles) {
        register(animationId, controllerFiles, null);
    }

    /**
     * @param animationNames effective main-domain animation names (light name scan,
     *                       available in both eager and lazy animation mode). Used to
     *                       synthesise the implicit parallel controllers that OpenYSM
     *                       builds from the animation list rather than from
     *                       {@code controller/*.json}. A name whose animation is
     *                       installed here with no keyframes is skipped; see
     *                       {@link #synthesizeImplicitParallelControllers}. Pass
     *                       {@code null} for non-player/sub-model registrations
     *                       (e.g. projectiles).
     */
    public static void register(ResourceLocation animationId, Iterable<byte[]> controllerFiles,
        Iterable<String> animationNames) {
        if (animationId == null || controllerFiles == null) {
            return;
        }
        var prepared = prepare(animationId, controllerFiles, animationNames);
        ControllerSet set = prepared.controllers;
        if (set.controllers.isEmpty()) {
            release(animationId);
            return;
        }
        CONTROLLERS.put(animationId, set);
        SLOT_CACHE.remove(animationId);
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_PARSE) {
            ysmu.LOG.info(
                "YSM client registered OpenYSM controllers for {}: files={}, controllers={}",
                animationId,
                prepared.fileCount,
                set.controllers.size());
        }
    }

    /** A detached model owns both its controller table and the derived extra-slot cache. */
    public static final class Prepared {

        private final ControllerSet controllers;
        private final int fileCount;
        private SlotCache slots;

        private Prepared(ControllerSet controllers, int fileCount) {
            this.controllers = controllers;
            this.fileCount = fileCount;
        }
    }

    public static Prepared prepare(ResourceLocation animationId, Iterable<byte[]> controllerFiles,
        Iterable<String> animationNames) {
        return prepare(
            animationId,
            controllerFiles,
            animationNames,
            animationNames == null ? null : ClientModelManager.animationStoreFor(animationId));
    }

    /** Detached GUI targets supply their own store. Never install a pending world model by name. */
    public static Prepared prepare(ResourceLocation animationId, Iterable<byte[]> controllerFiles,
        Iterable<String> animationNames, AnimationStore store) {
        ControllerSet set = new ControllerSet();
        int fileCount = 0;
        for (byte[] bytes : controllerFiles) {
            if (bytes == null || bytes.length == 0) {
                continue;
            }
            fileCount++;
            try {
                parseControllerFile(set, bytes);
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to parse OpenYSM animation controller for {}", animationId, e);
            }
        }
        // OpenYSM's ParallelProcessor also emits a controller for every animation
        // named pre_parallel0..7 / parallel0..7 that the model does not declare an
        // entry for: CompositeAnimationController then falls back to a
        // NamedAnimationPredicate that plays that raw animation. Without this,
        // a model that only declares player.parallel_0..7 never plays
        // pre_parallel1..7 — the animations that scale MHat/MCape/LeftShoes/
        // Left_Sword/face effects from v.roaming.* — so every 轮盘 checkbox and
        // radio silently did nothing and the parts stayed visible.
        synthesizeImplicitParallelControllers(set, animationId, animationNames, store);
        return new Prepared(set, fileCount);
    }

    /** CustomHumanoidEntity.java:230-232, CustomFirstPersonArmEntity.java:164-166. */
    public static AnimationControllerData controllerData(ResourceLocation animationId, String name) {
        if (animationId == null || name == null) return null;
        var set = get(AnimationDomain.controllerSetId(animationId));
        var controller = set == null ? null : set.controllers.get(name);
        if (controller == null || controller.implicitParallel) return null;
        var states = new LinkedHashMap<Integer, AnimationControllerData.State>();
        for (var state : controller.states.values()) {
            int id = MolangStringPool.intern(state.name);
            var animations = new ArrayList<AnimationControllerData.Entry>();
            for (var entry : state.animations)
                animations.add(new AnimationControllerData.Entry(entry.animationName, entry.condition));
            var transitions = new ArrayList<AnimationControllerData.Transition>();
            for (var step : state.transitions) transitions
                .add(new AnimationControllerData.Transition(MolangStringPool.intern(step.targetState), step.condition));
            states.put(
                id,
                new AnimationControllerData.State(
                    state.name,
                    id,
                    animations,
                    transitions,
                    state.soundEffects,
                    state.onEntry,
                    state.onExit,
                    state.blendTransition,
                    state.blendViaShortestPath));
        }
        return new AnimationControllerData(MolangStringPool.intern(controller.initialState), states);
    }

    static ControllerSet get(ResourceLocation animationId) {
        var preview = DetachedPreviewTarget.current(animationId);
        return preview == null ? CONTROLLERS.get(animationId) : preview.controllers().controllers;
    }

    /**
     * {@code pre_parallelN} / {@code parallelN} — OpenYSM's ParallelProcessor
     * animation-name matcher ({@code ^(pre_)?parallel[0-7]$}).
     */
    private static final Pattern IMPLICIT_PARALLEL_ANIMATION = Pattern.compile("^(pre_parallel|parallel)([0-7])$");

    /**
     * Creates {@code player.pre_parallel_N} / {@code player.parallel_N} controllers
     * for parallel animations that have no declared controller entry, mirroring
     * OpenYSM's {@code ParallelProcessor}. A declared entry always wins
     * ({@code CompositeAnimationController.init} prefers the animation entry), so
     * an existing controller with the same name is left untouched. Missing and
     * empty animations are skipped as in {@code ParallelControllerDiscovery.java:66-74}:
     * a controller built for it would have nothing to play, and the raw slot would
     * keep answering for that name.
     */
    private static void synthesizeImplicitParallelControllers(ControllerSet set, ResourceLocation animationId,
        Iterable<String> animationNames, AnimationStore store) {
        if (animationNames == null) {
            return;
        }
        // A caller supplying names alone has no store to query. With a store, an indexed name whose
        // binder failed and which has no fallback must not create an implicit slot.
        for (String animationName : animationNames) {
            if (animationName == null) {
                continue;
            }
            Matcher matcher = IMPLICIT_PARALLEL_ANIMATION.matcher(animationName);
            if (!matcher.matches()) {
                continue;
            }
            String controllerName = "player." + matcher.group(1) + "_" + matcher.group(2);
            String shortName = matcher.group(1) + "_" + matcher.group(2);
            if (set.controllers.containsKey(controllerName) || set.controllers.containsKey(shortName)
                || set.declaredNames.contains(controllerName)
                || set.declaredNames.contains(shortName)) {
                continue;
            }
            if (store != null) {
                Animation animation = store.get(animationName);
                if (animation == null || animation.isEmpty()) {
                    continue;
                }
            }
            State state = new State();
            state.name = "default";
            state.animations.add(new AnimationEntry(animationName, ""));
            Controller controller = new Controller();
            controller.name = controllerName;
            controller.initialState = state.name;
            // Upstream's counterpart is not a state machine: ParallelControllerDiscovery builds the controller
            // around ParallelPredicate, whose whole body is playLoopAnimation(event, animationName)
            // (ParallelControllerDiscovery.java:70-79, predicate/ParallelPredicate.java:18-20). Marking the
            // synthesized controller lets the runtime leave it to the raw slot path instead of playing the clip
            // through a concurrent child, which would honour the authored loop (PLAY_ONCE for physics clips).
            controller.implicitParallel = true;
            controller.states.put(state.name, state);
            set.controllers.put(controllerName, controller);
            if (Config.DEBUG_CONTROLLER) {
                ysmu.LOG.info("[YSMU-CTRL] implicit parallel controller {} -> '{}'", controllerName, animationName);
            }
        }
    }

    /** Returns true if the model has an OpenYSM controller with the given name. */
    public static boolean hasController(ResourceLocation animationId, String controllerName) {
        ControllerSet set = get(animationId);
        return set != null && set.controllers.containsKey(controllerName);
    }

    /**
     * {@code player.<slot>_<后缀>} 的槽位族名（{@code slot}，如 {@code pre_main}）；不是
     * 槽位后缀控制器返回 {@code null}（基槽位 {@code player.pre_main} 本身也算"不是"）。
     * <p>
     * 官方对同一槽位下带后缀的名字也发独立控制器（OpenYSM {@code ControllerSlotBinder} 的
     * {@code controllerNameMatcher = ^player\.<slot>(_.+){0,1}$}），族名就是匹配到的那一段。
     */
    public static String slotFamilyOf(String controllerName) {
        if (controllerName == null) {
            return null;
        }
        String name = controllerName.startsWith("player.") ? controllerName.substring("player.".length())
            : controllerName;
        for (String slot : ControllerUtils.OPENYSM_SLOTS) {
            if (name.length() > slot.length() + 1 && name.startsWith(slot) && name.charAt(slot.length()) == '_') {
                return slot;
            }
        }
        return null;
    }

    /** 槽位后缀控制器的一项：承载它的池控制器需要知道"属于哪个槽位族"以及要跑哪个 JSON 控制器。 */
    public static final class SlotExtra {

        /** 槽位族名（{@code pre_main} / {@code post_main} / …），决定 Root 骨骼与组顺序的处理。 */
        public final String family;
        /**
         * 控制脚本槽位名（{@code <slot>_<后缀>}）。
         * 官方对 {@code @player_ctrl_<slot>_<后缀>.molang} 也发控制器，所以池控制器同样按这个名字
         * 去查控制脚本；模型没写这个脚本时查不到，回落到 JSON 控制器。
         */
        public final String controlSlot;
        /** 当前模型里这个后缀对应的 JSON 控制器键（{@code ControllerSet#controllers} 里的原拼写）。 */
        public final String controllerKey;

        SlotExtra(String family, String controlSlot, String controllerKey) {
            this.family = family;
            this.controlSlot = controlSlot;
            this.controllerKey = controllerKey;
        }

        @Override
        public String toString() {
            return controllerKey;
        }
    }

    /** Sorted union of model declarations and script-only slots. Script reload invalidates both. */
    public static List<SlotExtra> slotExtraControllers(ResourceLocation animationId) {
        return animationId == null ? List.of() : discover(animationId).slots;
    }

    /** Bind the Gecko controller pool to this model's actual discovery order before evaluation. */
    public static void prepareControllerOrder(ResourceLocation animationId, AnimationData data,
        CustomPlayerEntity owner) {
        if (animationId == null) return;
        var cache = discover(animationId);
        cache.order.apply(data, owner, AnimationDomain.isFirstPersonId(animationId));
    }

    private record SlotCache(ControllerSet set, long generation, Set<String> events, List<SlotExtra> slots,
        Map<String, List<String>> parallels, PlayerControllerOrder order) {}

    private static final Map<ResourceLocation, SlotCache> SLOT_CACHE = new ConcurrentHashMap<>();
    private static final List<String> FAMILIES = List.of("pre_parallel", "parallel", "fp.arm.parallel");

    /** MultiControllerDiscovery.java:29-50 and ParallelControllerDiscovery.java:37-79 share one event inventory. */
    private static SlotCache discover(ResourceLocation animationId) {
        var mainId = AnimationDomain.controllerSetId(animationId);
        long generation = MolangScriptRegistry.generation();
        var events = PackUserFunctions.eventNames(mainId);
        ControllerSet set = get(mainId);
        var preview = DetachedPreviewTarget.current(mainId);
        SlotCache cached = preview == null ? SLOT_CACHE.get(mainId) : preview.controllers().slots;
        if (cached != null && cached.set == set && cached.generation == generation && cached.events == events) {
            return cached;
        }

        TreeMap<String, SlotExtra> ordered = new TreeMap<>();
        var scriptControllers = new ArrayList<String>();
        for (String event : events) scriptControllers.add(MolangEventCatalog.controllerName(event));
        for (String slot : MolangScriptRegistry.controlSlots(mainId)) scriptControllers.add("player." + slot);
        if (set != null) {
            // MultiControllerDiscovery.java:29-46 and ParallelControllerDiscovery.java:38-50
            // sort declared names verbatim. Only the matching event name is case-insensitive.
            var boundEvents = new HashSet<String>();
            for (String name : set.controllers.keySet()) {
                collectSlot(name, ordered);
                String qualified = name.startsWith("player.") || name.startsWith(ControllerUtils.FP_ARM_CATEGORY + ".")
                    ? name
                    : "player." + name;
                boundEvents.add(MolangEventCatalog.controllerEventName(qualified));
            }
            scriptControllers.removeIf(name -> boundEvents.contains(MolangEventCatalog.controllerEventName(name)));
            // An inserted or removed script-only slot can shift every following pool index.
            set.routeCache.clear();
        }
        for (String name : scriptControllers) collectSlot(name, ordered);
        List<SlotExtra> slots = List.copyOf(ordered.values());
        var parallels = new TreeMap<String, List<String>>();
        for (String family : FAMILIES) {
            TreeMap<String, String> suffixes = new TreeMap<>();
            if (set != null) {
                collectNamedParallelSlots(set.controllers.keySet(), family, suffixes);
                collectNamedParallelSlots(set.declaredNames, family, suffixes);
            }
            collectNamedParallelSlots(scriptControllers, family, suffixes);
            parallels.put(family, List.copyOf(suffixes.values()));
        }
        var result = new SlotCache(
            set,
            generation,
            events,
            slots,
            parallels,
            new PlayerControllerOrder(slots, parallels));
        if (preview == null) SLOT_CACHE.put(mainId, result);
        else preview.controllers().slots = result;
        return result;
    }

    private static void collectSlot(String name, Map<String, SlotExtra> ordered) {
        String family = slotFamilyOf(name);
        if (family == null) return;
        String controlSlot = name.startsWith("player.") ? name.substring("player.".length()) : name;
        ordered.putIfAbsent(controlSlot, new SlotExtra(family, controlSlot, name));
    }

    /**
     * True when the model declares any parallel controller
     * ({@code player.pre_parallel_*} / {@code player.parallel_*}).
     * <p>
     * A model that ships parallel controllers owns those animations: it
     * commonly merges several raw {@code pre_parallelN} animations into one
     * state (one {@code player.pre_parallel_0} plays {@code pre_parallel1..7}),
     * so the legacy per-slot controllers must not replay them as well. Every
     * {@code pre_parallelN}/{@code parallelN} animation the model actually defines
     * gets its own controller from {@link #synthesizeImplicitParallelControllers},
     * so nothing is lost by suppressing the raw per-slot fallback.
     */
    public static boolean hasParallelController(ResourceLocation animationId) {
        ControllerSet set = get(animationId);
        if (set == null) {
            return false;
        }
        for (String name : set.controllers.keySet()) {
            if (name != null && name.contains("parallel")) {
                return true;
            }
        }
        return false;
    }

    /** Named suffixes in one domain. Numeric 0..7 already have dedicated Gecko controllers. */
    public static List<String> namedParallelSlots(ResourceLocation animationId, String family) {
        if (animationId == null || family == null) return List.of();
        return discover(animationId).parallels.getOrDefault(family, List.of());
    }

    private static void collectNamedParallelSlots(Iterable<String> names, String family, Map<String, String> out) {
        boolean arm = family.startsWith(ControllerUtils.FP_ARM_CATEGORY + ".");
        String prefix = family + "_";
        for (String name : names) {
            if (name == null) continue;
            if (!arm && name.startsWith("player.")) name = name.substring("player.".length());
            if (!name.startsWith(prefix) || name.length() == prefix.length()) continue;
            String suffix = name.substring(prefix.length());
            if (suffix.length() == 1 && suffix.charAt(0) >= '0' && suffix.charAt(0) <= '7') continue;
            out.putIfAbsent(suffix, suffix);
        }
    }

    public static String resolveParallelSlotKey(ResourceLocation animationId, String family, String slot) {
        if (animationId == null || family == null || slot == null) return null;
        ControllerSet set = get(AnimationDomain.controllerSetId(animationId));
        if (set == null) return null;
        String key = family + "_" + slot;
        if (!family.startsWith(ControllerUtils.FP_ARM_CATEGORY + ".")) {
            String prefixed = "player." + key;
            if (set.controllers.containsKey(prefixed) || set.declaredNames.contains(prefixed)) return prefixed;
        }
        return set.controllers.containsKey(key) || set.declaredNames.contains(key) ? key : null;
    }

    /**
     * Returns true if any of the given OpenYSM controllers actually handles sneak,
     * i.e. references sneak in its state animations, transition/animation
     * conditions or entry/exit statements. Used to decide whether the legacy
     * sneak/sneaking states on the main_controller should be skipped: only models
     * whose own body controller drives sneak (e.g. a player.pre_main with
     * Start_Sneak/Sneak/Sneaking states) should suppress the legacy fallback.
     * A model may own a player.main controller that only handles idle
     * — in that case legacy sneak must keep playing.
     */
    public static boolean hasControllerSneakHandling(ResourceLocation animationId, String... controllerNames) {
        ControllerSet set = get(animationId);
        if (set == null || controllerNames == null) {
            return false;
        }
        for (String controllerName : controllerNames) {
            Controller ctrl = set.controllers.get(controllerName);
            if (ctrl == null) {
                continue;
            }
            for (State s : ctrl.states.values()) {
                for (AnimationEntry ae : s.animations) {
                    if (containsSneak(ae.animationName) || containsSneak(ae.condition)) {
                        return true;
                    }
                }
                for (Transition t : s.transitions) {
                    if (containsSneak(t.condition)) {
                        return true;
                    }
                }
                for (String stmt : s.onEntry) {
                    if (containsSneak(stmt)) {
                        return true;
                    }
                }
                for (String stmt : s.onExit) {
                    if (containsSneak(stmt)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean containsSneak(String text) {
        return text != null && text.toLowerCase(java.util.Locale.ROOT)
            .contains("sneak");
    }

    /** AnimationStore.java:390-401. The 1.7 declaration and derived slot tables live outside the owning store. */
    public static void release(ResourceLocation animationId) {
        CONTROLLERS.remove(animationId);
        SLOT_CACHE.remove(animationId);
    }

    public static void clear() {
        CONTROLLERS.clear();
        SLOT_CACHE.clear();
        WARNED.clear();
        OpenYsmPlayerControllerRuntime.clear();
        ProjectileControllerRuntime.clear();
    }

    static void warnOnce(String key, String message) {
        if (WARNED.add(key)) {
            ysmu.LOG.warn(message);
        }
    }

    /**
     * 测试/诊断用：这个提示键是否已经出现过（与 {@code QueryItemTagFunction.reportedTagCount()} 同类）。
     * <p>
     * 控制器路径上的"这个名字答不了"是一次性提示，而**答不了与"识别了但没有实体所以答 0"在数值上
     * 无法区分**（都是 0）。单测据此反证某个名字确实被路由到了真分支，而不是落到
     * {@code Context#unsupportedFunction}。
     */
    static boolean hasWarned(String key) {
        return WARNED.contains(key);
    }

    /**
     * 测试/诊断用：清空一次性提示日志（与 {@code QueryItemTagFunction#clearReportedTags} 同类）。
     * <p>
     * 日志是**整个 JVM 一份**的去重集合，而"这个名字答不了"与"名字认识、只是实参个数不对"共用
     * 同一个 {@code func:<name>} 键（两者都经 {@code Context#unsupportedFunction} 落键）。所以
     * 同 JVM 里先跑过的用例会把一个**真分支**的名字记进来，{@link #hasWarned} 的反证就失去意义：
     * 断言前先复位，测的才是"本次这些调用有没有落到不支持分支"。
     */
    static void clearWarnings() {
        WARNED.clear();
    }

    private static void parseControllerFile(ControllerSet set, byte[] bytes) {
        JsonElement element = new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8));
        if (element == null || !element.isJsonObject()) {
            return;
        }
        JsonObject root = element.getAsJsonObject();
        if (!hasObject(root, "animation_controllers")) {
            return;
        }
        JsonObject controllers = root.getAsJsonObject("animation_controllers");
        for (Map.Entry<String, JsonElement> entry : controllers.entrySet()) {
            if (!entry.getValue()
                .isJsonObject()) {
                continue;
            }
            Controller controller = parseController(
                entry.getKey(),
                entry.getValue()
                    .getAsJsonObject());
            // Every declared name is recorded, including entries whose "states" is empty or absent: such an entry
            // still declares the controller, and OpenYSM's CompositeAnimationController prefers a declared animation
            // entry over the implicit named-animation predicate, so it has to shadow
            // synthesizeImplicitParallelControllers (models commonly declare empty player.pre_parallel_1..7
            // placeholders).
            set.declaredNames.add(controller.name);
            // AnimationProtoMapper.java:45-58 retains empty declarations. An existing definition selects the
            // Bedrock branch even if there is no initial state (HybridAnimationController.java:59-69,86-102).
            if (set.controllers.containsKey(controller.name)) {
                // S-04: the main/arm/extra controller files of one model are merged into a single ControllerSet, and a
                // repeated controller name used to be overwritten silently (1.20.1 merges by name as well).
                warnOnce(
                    "duplicate-controller:" + controller.name,
                    "Duplicate OpenYSM animation controller '" + controller.name
                        + "': the later definition overrides the earlier one");
            }
            set.controllers.put(controller.name, controller);
        }
    }

    private static Controller parseController(String name, JsonObject json) {
        Controller controller = new Controller();
        controller.name = name;
        controller.initialState = getString(json, "initial_state", "default");
        if (hasObject(json, "states")) {
            JsonObject states = json.getAsJsonObject("states");
            for (Map.Entry<String, JsonElement> entry : states.entrySet()) {
                if (!entry.getValue()
                    .isJsonObject()) {
                    continue;
                }
                State state = parseState(
                    entry.getKey(),
                    entry.getValue()
                        .getAsJsonObject());
                controller.states.put(state.name, state);
            }
        }
        return controller;
    }

    private static State parseState(String name, JsonObject json) {
        State state = new State();
        state.name = name;
        parseAnimations(state, json.get("animations"));
        parseTransitions(state, json.get("transitions"));
        parseStringArray(state.onEntry, json.get("on_entry"));
        parseStringArray(state.onExit, json.get("on_exit"));
        parseSoundEffects(state, json.get("sound_effects"));
        parseBlendTransition(state, json.get("blend_transition"));
        state.blendViaShortestPath = getBoolean(json, "blend_via_shortest_path", false);
        return state;
    }

    private static void parseAnimations(State state, JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (element.isJsonArray()) {
            JsonArray array = element.getAsJsonArray();
            for (JsonElement entry : array) {
                parseAnimationEntry(state, entry);
            }
        } else {
            parseAnimationEntry(state, element);
        }
    }

    private static void parseAnimationEntry(State state, JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (element.isJsonPrimitive()) {
            state.animations.add(new AnimationEntry(element.getAsString(), ""));
        } else if (element.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject()
                .entrySet()) {
                state.animations.add(new AnimationEntry(entry.getKey(), getElementString(entry.getValue())));
            }
        }
    }

    private static void parseTransitions(State state, JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (!element.isJsonArray()) {
            return;
        }
        for (JsonElement entry : element.getAsJsonArray()) {
            if (!entry.isJsonObject()) {
                continue;
            }
            for (Map.Entry<String, JsonElement> transition : entry.getAsJsonObject()
                .entrySet()) {
                state.transitions.add(new Transition(transition.getKey(), getElementString(transition.getValue())));
            }
        }
    }

    private static void parseStringArray(List<String> target, JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (element.isJsonArray()) {
            for (JsonElement entry : element.getAsJsonArray()) {
                target.add(entry.isJsonNull() ? "" : entry.getAsString());
            }
        } else {
            target.add(getElementString(element));
        }
    }

    private static void parseSoundEffects(State state, JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (element.isJsonArray()) {
            for (JsonElement entry : element.getAsJsonArray()) {
                addSoundEffect(state, entry);
            }
        } else {
            addSoundEffect(state, element);
        }
    }

    private static void addSoundEffect(State state, JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (element.isJsonObject()) {
            String effect = getString(element.getAsJsonObject(), "effect", "");
            if (StringUtils.isNotBlank(effect)) {
                state.soundEffects.add(effect);
            }
        } else {
            state.soundEffects.add(getElementString(element));
        }
    }

    private static void parseBlendTransition(State state, JsonElement element) {
        // AnimationProtoMapper.java:97-107. Only coded slots inherit their authored default duration.
        state.blendTransitionTicks = 0;
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive()
            .isNumber()) {
            state.blendTransitionTicks = Math.max(0f, element.getAsFloat() * 20f);
        } else if (element.isJsonObject()) {
            SortedMap<Double, Double> points = new TreeMap<>();
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject()
                .entrySet()) {
                try {
                    points.put(
                        Double.parseDouble(entry.getKey()) * 20d,
                        entry.getValue()
                            .getAsDouble());
                } catch (NumberFormatException ignored) {}
            }
            // AnimationProtoMapper.java:97-117 ignores singletons. SegmentedBlendTransition.java:12-16
            // converts the authored *outgoing* fraction into progress toward the new pose.
            if (points.size() >= 2) {
                double[] ticks = new double[points.size()];
                double[] values = new double[points.size()];
                int i = 0;
                for (Map.Entry<Double, Double> point : points.entrySet()) {
                    ticks[i] = point.getKey();
                    values[i++] = 1 - point.getValue();
                }
                state.blendTransition = new BlendTransition(ticks, values);
                state.blendTransitionTicks = (float) ticks[ticks.length - 1];
            }
        }
    }

    private static boolean hasObject(JsonObject json, String name) {
        return json.has(name) && json.get(name)
            .isJsonObject();
    }

    private static String getString(JsonObject json, String name, String defaultValue) {
        return json.has(name) && !json.get(name)
            .isJsonNull() ? json.get(name)
                .getAsString() : defaultValue;
    }

    private static boolean getBoolean(JsonObject json, String name, boolean defaultValue) {
        return json.has(name) && !json.get(name)
            .isJsonNull() ? json.get(name)
                .getAsBoolean() : defaultValue;
    }

    private static String getElementString(JsonElement element) {
        return element == null || element.isJsonNull() ? "" : element.getAsString();
    }

}
