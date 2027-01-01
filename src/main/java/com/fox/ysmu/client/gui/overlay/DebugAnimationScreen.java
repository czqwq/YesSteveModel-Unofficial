package com.fox.ysmu.client.gui.overlay;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.world.World;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientProxy;
import com.fox.ysmu.client.animation.EntityQueryBindings;
import com.fox.ysmu.client.animation.controller.OpenYsmPlayerControllerRuntime;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.animation.store.AnimationStore.ExpressionWarning;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.client.renderer.VehicleRenderer;
import com.fox.ysmu.client.roaming.ClientRoamingKeys;
import com.fox.ysmu.command.ModelSelectorArgument;
import com.fox.ysmu.data.VehicleModelStates;
import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.diagnostics.TraceScope;
import com.fox.ysmu.diagnostics.TraceSubject;
import com.fox.ysmu.expression.host.MolangExtensionLoader;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.MolangException;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.processor.DebugInfo;
import software.bernie.geckolib3.core.processor.DebugInfo.Phase;

/** DebugAnimationScreen.java:32-183 and ClientTrace.java:19-59. Main-thread only. */
public final class DebugAnimationScreen {

    private static final DebugInfo WATCHES = new DebugInfo();
    private static final List<String> CONTROLLERS = new ArrayList<>();
    private static final Map<String, String> STATES = new HashMap<>();
    private static final List<Request> REQUESTS = new ArrayList<>();
    private static final WarningTracker MAIN_WARNINGS = new WarningTracker();
    private static final WarningTracker ARM_WARNINGS = new WarningTracker();
    private static WeakReference<Entity> selected;
    private static TraceSubject subject;
    private static DebugInfo.Evaluation programs;
    private static Object installation;
    private static World world;

    private record Request(Entity target, EntityPlayer player, String source) {}

    private DebugAnimationScreen() {}

    public static void start() {
        RuntimeTrace.client()
            .setDisplay(TraceOverlay.get()::accept);
    }

    public static void tick() {
        var mc = Minecraft.getMinecraft();
        if (world != mc.theWorld) {
            disable();
            REQUESTS.clear();
            RuntimeTrace.client()
                .clearPending();
            TraceOverlay.get()
                .clear();
            world = mc.theWorld;
        }
        if (selected != null && target() == null) disable();
        if (!REQUESTS.isEmpty()) REQUESTS.removeIf(r -> r.player != mc.thePlayer || !live(r.target));
    }

    private static boolean live(Entity entity) {
        return entity != null && !entity.isDead
            && world != null
            && entity.worldObj == world
            && world.getEntityByID(entity.getEntityId()) == entity;
    }

    private static Entity target() {
        if (selected == null) return null;
        Entity entity = selected.get();
        return live(entity) ? entity : null;
    }

    public static String traceTargetName() {
        var entity = target();
        return entity == null ? "unavailable" : entity.getCommandSenderName() + " (#" + entity.getEntityId() + ")";
    }

    public static void toggle() {
        tick();
        if (target() != null) disable();
        else {
            var mc = Minecraft.getMinecraft();
            var hit = mc.objectMouseOver;
            enable(hit != null && hit.entityHit != null ? hit.entityHit : mc.thePlayer);
        }
    }

    private static boolean enable(Entity entity) {
        if (!live(entity) || !(entity instanceof EntityPlayer || VehicleModelStates.isProjectile(entity))
            && VehicleRenderer.ownerModelId(entity) == null) return false;
        var previous = target();
        if (previous == entity) return true;
        resetWarnings();
        installation = null;
        programs = null;
        STATES.clear();
        selected = new WeakReference<>(entity);
        subject = new TraceSubject();
        var scope = RuntimeTrace.client();
        scope.panelTarget(subject);
        if (previous == null) TraceOverlay.get()
            .show();
        scope.context()
            .debug(
                (previous == null ? "panel entered" : "panel target changed") + " target="
                    + entity.getUniqueID()
                    + " id="
                    + entity.getEntityId()
                    + " name="
                    + entity.getCommandSenderName());
        return true;
    }

    private static void disable() {
        if (selected == null) return;
        selected = null;
        subject = null;
        resetWarnings();
        installation = null;
        programs = null;
        STATES.clear();
        RuntimeTrace.client()
            .panelTarget(null);
        if (!TraceOverlay.get()
            .manualVisible())
            TraceOverlay.get()
                .hide();
        RuntimeTrace.client()
            .context()
            .debug("panel exited");
    }

    public static TraceContext trace(Entity entity, boolean gui) {
        var scope = RuntimeTrace.clientIfStarted();
        if (scope == null) return null;
        boolean watched = entity != null && selected != null && selected.get() == entity && !gui;
        if (!watched && !scope.mayTraceAnimation(null)) return null;
        var context = watched ? scope.context()
            .withSubject(subject, false) : scope.context();
        return gui ? context.withGui() : context;
    }

    /** PlayerAnimatableCapability.java:174-181. Sync handler errors also need an owner when INFO is disabled. */
    public static TraceContext syncTrace(Entity entity) {
        var context = trace(entity, false);
        return context != null ? context
            : RuntimeTrace.client()
                .context();
    }

    public static void before(Entity entity, Object model, MolangParser parser) {
        if (entity == null || selected == null || selected.get() != entity) return;
        if (programs == null || installation != model) {
            programs = new DebugInfo.Evaluation();
            installation = model;
        }
        STATES.clear();
        programs.process(WATCHES, parser, Phase.PRE_ANIMATION);
    }

    public static boolean watches(Entity entity, String name) {
        return entity != null && selected != null && selected.get() == entity && CONTROLLERS.contains(name);
    }

    public static void state(Entity entity, String name, String value) {
        if (selected != null && selected.get() == entity && !CONTROLLERS.isEmpty()) STATES.put(name, value);
    }

    public static void after(Entity entity, MolangParser parser, AnimationData data) {
        if (entity == null) return;
        if (!REQUESTS.isEmpty()) execute(entity, parser);
        if (selected == null || selected.get() != entity || programs == null) return;
        programs.process(WATCHES, parser, Phase.POST_ANIMATION);
        if (data == null) return;
        for (String name : CONTROLLERS) {
            AnimationController controller = data.getAnimationControllers()
                .get(name);
            if (controller == null || STATES.containsKey(name)) continue;
            var clip = controller.getCurrentAnimation();
            STATES.put(
                name,
                clip == null || controller.hasCurrentAnimationFinished() ? "Coded" : "Coded -> " + clip.animationName);
        }
    }

    private static void execute(Entity entity, MolangParser parser) {
        for (var it = REQUESTS.iterator(); it.hasNext();) {
            var task = it.next();
            if (task.target != entity) continue;
            it.remove();
            if (task.player != Minecraft.getMinecraft().thePlayer) continue;
            String key = "result";
            String text;
            try {
                text = DebugInfo.display(
                    parser.parseExpression(task.source)
                        .get());
            } catch (MolangException failure) {
                key = "parser_error";
                text = DebugInfo.error(failure);
            } catch (RuntimeException failure) {
                text = DebugInfo.error(failure);
            }
            task.player.addChatMessage(
                new ChatComponentTranslation("message.yes_steve_model.model.debug_animation." + key, text));
        }
    }

    public static void render(int width) {
        Entity entity = target();
        if (entity == null) return;
        observeWarnings(entity);
        int[] y = { 5 };
        WATCHES.enumerate((name, value) -> draw(y, width, name, value));
        for (String name : CONTROLLERS) draw(y, width, name, STATES.getOrDefault(name, "(N/A)"));
    }

    // Upstream DebugAnimationScreen.java:185-236. The 1.7 player owns two stores through its installed session.
    // Sub-entities have just the store passed to before(), and no arm installation.
    private static void observeWarnings(Entity entity) {
        AnimationStore main = null;
        AnimationStore arm = null;
        if (installation instanceof AnimationData.PlayerSession session && entity instanceof EntityPlayer player) {
            var renderer = ClientProxy.getInstance();
            var id = session.mainModel();
            if (renderer != null && renderer.installedSession(player, id) == session
                && ClientModelManager.isAnimationStoreInstalled(id)) {
                main = ClientModelManager.animationStoreFor(id);
                var armId = ModelIdUtil.getArmId(ModelIdUtil.getParentModelId(id));
                if (ClientModelManager.isAnimationStoreInstalled(armId))
                    arm = ClientModelManager.animationStoreFor(armId);
            }
        } else if (installation instanceof AnimationStore store) {
            main = store;
        }
        if (main == null || main.isClosed()) {
            resetWarnings();
            return;
        }
        var scope = RuntimeTrace.client();
        var tracked = subject;
        if (!tracksWarnings(scope, tracked)) return;
        Predicate<ExpressionWarning> sender = warning -> {
            if (target() != entity || !tracksWarnings(scope, tracked) || Minecraft.getMinecraft().thePlayer == null)
                return false;
            var message = new ChatComponentTranslation(
                "message.yes_steve_model.model.debug_animation.statement_warning",
                warning.modelPath(),
                warning.sourceLocation(),
                warning.detail());
            scope.context()
                .debug(EnumChatFormatting.getTextWithoutFormattingCodes(message.getUnformattedText()));
            return true;
        };
        MAIN_WARNINGS.observe(main.statementWarnings(), sender);
        if (arm == null || arm.isClosed()) ARM_WARNINGS.reset();
        else ARM_WARNINGS.observe(arm.statementWarnings(), sender);
    }

    static boolean tracksWarnings(TraceScope scope, TraceSubject tracked) {
        return scope.animationRange() == TraceScope.AnimationRange.GLOBAL && scope.panelTracks(tracked);
    }

    private static void resetWarnings() {
        MAIN_WARNINGS.reset();
        ARM_WARNINGS.reset();
    }

    static final class WarningTracker {

        // Each 1.7 store has one stable warning view per execution. It does not retain the model or the binder.
        private List<ExpressionWarning> generation;
        private int delivered;

        void observe(List<ExpressionWarning> warnings, Predicate<ExpressionWarning> sender) {
            if (generation != warnings) {
                generation = warnings;
                delivered = 0;
            }
            while (delivered < warnings.size() && sender.test(warnings.get(delivered))) delivered++;
        }

        void reset() {
            generation = null;
            delivered = 0;
        }
    }

    private static void draw(int[] y, int width, String name, String value) {
        Gui.drawRect(2, y[0] - 1, width, y[0] + 9, (y[0] - 5) % 20 == 0 ? 0xc0505050 : 0xc0506050);
        var font = Minecraft.getMinecraft().fontRenderer;
        font.drawStringWithShadow(name, 5, y[0], 0xffffff);
        font.drawStringWithShadow(value, width / 2, y[0], 0xffffff);
        y[0] += 10;
    }

    public static boolean handles(String name) {
        return "debug".equalsIgnoreCase(name) || "watch".equalsIgnoreCase(name) || "molang".equalsIgnoreCase(name);
    }

    public static String[] suggest(String[] args) {
        var options = new ArrayList<String>();
        if ("debug".equals(args[0])) {
            options.add("@s");
            var level = Minecraft.getMinecraft().theWorld;
            if (level != null) for (Object entry : level.loadedEntityList) {
                if (!(entry instanceof Entity entity)) continue;
                options.add(Integer.toString(entity.getEntityId()));
                if (entity instanceof EntityPlayer player) options.add(player.getCommandSenderName());
            }
        } else if ("watch".equals(args[0]) && args.length == 2) return new String[] { "var", "state", "clear" };
        else if ("molang".equals(args[0])) {
            if (args.length == 2) return new String[] { "watch", "execute" };
            if (args.length == 3 && "watch".equals(args[1])) return new String[] { "add", "remove", "clear" };
            if (args.length == 4 && "add".equals(args[2])) return new String[] { "pre", "post" };
        }
        if (args.length >= 3
            && ("var".equals(args[1]) || "state".equals(args[1]) || "execute".equals(args[1]) || args.length >= 6))
            return watchOptions("state".equals(args[1]));
        return options.toArray(new String[0]);
    }

    // RoamingMember.java:7-19. These are the published spellings, including the historical hairderss.
    private static final List<String> ROAMING = List.of(
        "a",
        "b",
        "back",
        "bagemotion",
        "c",
        "car",
        "car_can_horn",
        "car_can_horn1",
        "car_gt_suit",
        "car_hood",
        "car_hood_state",
        "car_left_door",
        "car_left_door_state",
        "car_right_door",
        "car_right_door_state",
        "car_trunk",
        "car_trunk_state",
        "d",
        "emotion",
        "end_rod",
        "eye",
        "eyestyle",
        "f",
        "face",
        "g",
        "gun",
        "h",
        "hairderss",
        "helmet",
        "horn_checker",
        "humujing",
        "is_comfortable",
        "isn_comfortable",
        "mouth",
        "player",
        "red_bow_headdress",
        "rocate",
        "s",
        "smallfox_size",
        "umbrella",
        "w",
        "wb",
        "wheelrocate",
        "wings",
        "wu",
        "yushe");

    // ClientRootCommand.java:70-145. Read the current installation, never the parser shared by every model.
    private static String[] watchOptions(boolean controllers) {
        var entity = target();
        if (entity == null) entity = Minecraft.getMinecraft().thePlayer;
        if (entity == null) return new String[0];
        if (entity instanceof EntityPlayer player) {
            var applied = AppliedModelRegistry.applied(player);
            var renderer = ClientProxy.getInstance();
            if (applied == null || renderer == null) return new String[0];
            var main = applied.mainModelId();
            if (renderer.installedSession(player, main) == null || !ClientModelManager.isAnimationStoreInstalled(main))
                return new String[0];
            if (controllers) {
                var data = renderer.getCustomPlayerEntity()
                    .getFactory()
                    .existing(renderer.getUniqueID(player));
                if (data == null) return new String[0];
                return OpenYsmPlayerControllerRuntime.watchControllers(
                    main,
                    data.getAnimationControllers()
                        .keySet())
                    .toArray(new String[0]);
            }
            return variables(
                ClientRoamingKeys.isKnown(ModelIdUtil.getParentModelId(main)),
                PackUserFunctions.functionNames(main));
        }
        var sub = ProjectileControllerRuntime.watchTarget(entity);
        if (sub == null) return new String[0];
        if (controllers) return sub.controllers()
            .toArray(new String[0]);
        return variables(sub.roaming(), PackUserFunctions.functionNames(sub.model()));
    }

    static String[] variables(boolean roaming, Iterable<String> functions) {
        var options = new LinkedHashSet<String>();
        if (roaming) for (var member : ROAMING) options.add("v.roaming." + member);
        // RenderTargetExpressionModule.java:156-159. Only admitted declarations publish symbols.
        // Built-in entity queries live in the interpreter on 1.7 (MolangExtensions.java:118).
        for (String name : EntityQueryBindings.PUBLISHED_NAMES)
            options.add(name.startsWith("query.") ? "q." + name.substring(6) : name);
        var host = MolangExtensionLoader.host();
        if (host != null) for (var declaration : host.declarations()) {
            for (var member : declaration.members()) {
                var name = sourceName(
                    member.schema()
                        .symbol());
                if (name != null) options.add(name);
            }
        }
        for (var name : functions) options.add("fn." + name);
        return options.toArray(new String[0]);
    }

    static String sourceName(String id) {
        int split = id.indexOf(':');
        if (split < 0) return null;
        String member = id.substring(split + 1);
        return switch (id.substring(0, split)) {
            case "query" -> "q." + member;
            case "global" -> member;
            default -> id.substring(0, split) + "." + member;
        };
    }

    private static String tail(String[] args, int start) {
        return String.join(" ", Arrays.copyOfRange(args, start, args.length));
    }

    private static Entity find(String id) {
        if ("@s".equals(id)) return Minecraft.getMinecraft().thePlayer;
        if (world == null) return null;
        for (Object entry : world.loadedEntityList) {
            if (entry instanceof Entity entity && (id.equalsIgnoreCase(
                entity.getUniqueID()
                    .toString())
                || entity instanceof EntityPlayer && id.equalsIgnoreCase(entity.getCommandSenderName()))) return entity;
        }
        try {
            return world.getEntityByID(Integer.parseInt(id));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    // DebugCommand.java:27-71, SimpleWatchCommand.java:36-110, MolangCommand.java:37-141.
    public static void command(ICommandSender sender, String[] args) {
        tick();
        var player = Minecraft.getMinecraft().thePlayer;
        if ("debug".equalsIgnoreCase(args[0])) {
            Entity entity = find(args.length < 2 ? "@s" : tail(args, 1));
            if (!enable(entity)) throw new CommandException("commands.generic.player.notFound");
            sender.addChatMessage(new ChatComponentText("YSM debug target: " + entity.getCommandSenderName()));
            return;
        }
        if (player == null) return;
        var usage = new WrongUsageException("message.yes_steve_model.debug.ysmclient.help." + args[0]);
        if (args.length < 2) throw usage;
        try {
            if ("watch".equalsIgnoreCase(args[0])) {
                if (args.length == 2 && "clear".equals(args[1])) {
                    WATCHES.clear();
                    CONTROLLERS.clear();
                    return;
                }
                if (args.length < 3) throw usage;
                String expression = tail(args, 2);
                if ("var".equals(args[1])) WATCHES.add(Phase.POST_ANIMATION, expression, expression);
                else if ("state".equals(args[1])) CONTROLLERS.add(0, expression);
                else throw usage;
                if (target() == null) enable(player);
                return;
            }
            if ("execute".equals(args[1]) && args.length >= 3) {
                Entity owner = target() == null ? player : target();
                if (REQUESTS.size() >= 32 || !live(owner)) {
                    sender.addChatMessage(new ChatComponentText("YSM Molang: no active expression target"));
                    return;
                }
                REQUESTS.add(new Request(owner, player, tail(args, 2)));
                return;
            }
            if (!"watch".equals(args[1]) || args.length < 3) throw usage;
            if ("clear".equals(args[2]) && args.length == 3) WATCHES.clear();
            else if ("remove".equals(args[2]) && args.length >= 4) {
                var name = ModelSelectorArgument.stringArgument(args, 3);
                if (name.next() != args.length) throw usage;
                WATCHES.remove(name.value());
            } else if ("add".equals(args[2]) && args.length >= 6) {
                Phase phase = switch (args[3]) {
                    case "pre" -> Phase.PRE_ANIMATION;
                    case "post" -> Phase.POST_ANIMATION;
                    default -> throw usage;
                };
                var name = ModelSelectorArgument.stringArgument(args, 4);
                if (name.next() >= args.length) throw usage;
                WATCHES.add(phase, name.value(), tail(args, name.next()));
            } else throw usage;
        } catch (IllegalArgumentException | IllegalStateException failure) {
            sender.addChatMessage(new ChatComponentText(DebugInfo.error(failure)));
        }
    }
}
