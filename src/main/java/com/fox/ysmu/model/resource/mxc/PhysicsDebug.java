package com.fox.ysmu.model.resource.mxc;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import net.minecraft.client.Minecraft;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.ChatComponentTranslation;

import org.lwjgl.opengl.GL11;

import com.fox.ysmu.client.render.PlayerPhysicsSession;
import com.fox.ysmu.model.resource.mxc.PhysicsObservation.End;
import com.fox.ysmu.model.resource.mxc.PhysicsObservation.Reason;
import com.fox.ysmu.model.resource.mxc.PhysicsWire.PhysicsModelProto;
import com.fox.ysmu.nativebridge.NativePhysics.Action;
import com.fox.ysmu.nativebridge.NativePhysics.InvalidInputDiagnostic;
import com.fox.ysmu.nativebridge.NativePhysics.Root;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.Quat;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.Vec3;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.controller.PlaybackCapture;
import software.bernie.geckolib3.geo.RenderContext;

/**
 * Client-only adapter for PhysicsCommand.java:60-97,148-313 and PhysicsDebugController.java:20-105,216-259.
 * Kept beside PhysicsWire to avoid exposing mutable model descriptions as public API.
 */
public final class PhysicsDebug {

    enum Kind {
        ALL,
        NODE,
        PAIR,
        CONSTRAINT
    }

    enum Layer {
        ALL,
        BODIES,
        JOINTS,
        LIMITS,
        CONTACTS
    }

    record Selection(Kind kind, int first, int second) {}

    record View(PhysicsModelProto definition, PhysicsDebugSnapshot snapshot, Layer layer, Selection selection,
        String lastInvalidInput) {}

    private static final String PREFIX = "commands.ysmclient.physics.";
    private static final Selection ALL = new Selection(Kind.ALL, -1, -1);
    private static PlayerPhysicsSession active;
    private static EntityPlayer target;
    private static boolean manual;
    private static PhysicsRecordings recordings;
    private static Observation observation;

    // PhysicsCapture.java:24-99. The 1.7 renderer hands off synchronously in the successful step.
    private static final class Observation {

        final NetHandlerPlayClient connection;
        final UUID id;
        final PhysicsObservation.Receiver receiver;
        final long firstFrame = PlayerPhysicsSession.frameId();
        final long start = System.nanoTime();
        boolean continuous;

        Observation(NetHandlerPlayClient connection, UUID id, PhysicsObservation.Receiver receiver) {
            this.connection = connection;
            this.id = id;
            this.receiver = receiver;
        }

        void send(PhysicsObservation.Result result) {
            if (!current(connection)) {
                disable(End.LEFT_WORLD);
                return;
            }
            continuous = result instanceof PhysicsObservation.Sample;
            try {
                if (receiver.accept(
                    new PhysicsObservation.Update(
                        id,
                        PlayerPhysicsSession.frameId() - firstFrame,
                        (System.nanoTime() - start) * 1e-9,
                        result))
                    && !(result instanceof PhysicsObservation.Failure failure && failure.terminal())) return;
            } catch (RuntimeException failure) {
                ysmu.LOG.warn("Could not deliver physics observation", failure);
                receiver.ended(id, End.INCOMPLETE);
            }
            stopObserving(id);
        }
    }

    static EntityPlayer target() {
        return target;
    }

    public static boolean recording(EntityPlayer player) {
        return observation != null && target == player;
    }

    private static boolean current(NetHandlerPlayClient connection) {
        var mc = Minecraft.getMinecraft();
        return connection != null && mc.getNetHandler() == connection
            && connection.getNetworkManager()
                .isChannelOpen()
            && mc.theWorld != null
            && target != null
            && !target.isDead
            && mc.theWorld.getEntityByID(target.getEntityId()) == target;
    }

    static PhysicsObservation.Header observe(EntityPlayer player, UUID id, PhysicsObservation.Receiver receiver) {
        var connection = Minecraft.getMinecraft()
            .getNetHandler();
        if (observation != null || target != null && target != player || connection == null) return null;
        boolean temporary = active == null;
        if (temporary && !select(player)) return null;
        try {
            if (!current(connection)) return null;
            var header = active.recordingHeader();
            if (header != null) {
                observation = new Observation(connection, id, receiver);
                if (temporary) PhysicsOverlay.INSTANCE.show();
            }
            return header;
        } finally {
            if (observation == null && !manual) disable(End.DEBUG_OFF);
        }
    }

    static void stopObserving(UUID id) {
        if (observation == null || !observation.id.equals(id)) return;
        observation = null;
        if (!manual) disable(End.DEBUG_OFF);
    }

    public static void sample(PlayerPhysicsSession session, Root root, Root previous, double dt, float[] attributes,
        float[] delta, boolean reset, PlaybackCapture playback, PhysicsDebugSnapshot snapshot) {
        var receiver = observation;
        if (receiver == null || !selected(session)) return;
        if (snapshot == null || !snapshot.hasGravityFactors()
            || attributes.length != session.definition().bones.size() * 14
            || delta.length != session.definition().dynamicCount * 7) {
            receiver.receiver.ended(receiver.id, End.INCOMPLETE);
            stopObserving(receiver.id);
            return;
        }
        Vec3 displacement = !reset && receiver.continuous && previous != null
            ? new Vec3(
                (float) (root.x() - previous.x()),
                (float) (root.y() - previous.y()),
                (float) (root.z() - previous.z()))
            : null;
        receiver.send(
            new PhysicsObservation.Sample(
                reset ? Action.RESET : Action.ADVANCE,
                reset ? 0 : dt,
                new Quat(root.qx(), root.qy(), root.qz(), root.qw()),
                displacement,
                playback == null ? null : playback.samples(),
                new PhysicsObservation.Pose(attributes),
                new PhysicsObservation.Delta(delta, reset),
                snapshot));
    }

    public static void failure(PlayerPhysicsSession session, Reason reason, InvalidInputDiagnostic diagnostic) {
        if (observation != null && selected(session))
            observation.send(new PhysicsObservation.Failure(reason, diagnostic));
    }

    public static void disconnected(NetworkManager connection) {
        if (observation != null && observation.connection.getNetworkManager() == connection) disable(End.LEFT_WORLD);
    }

    public static void tick() {
        if (observation != null && !current(observation.connection)) disable(End.LEFT_WORLD);
        if (recordings != null) recordings.tick();
    }

    public static void close() {
        if (recordings != null) recordings.close();
    }

    private static Selection selection = ALL;
    private static Layer layer = Layer.ALL;
    private static int page = 1, pages = 1;

    private PhysicsDebug() {}

    public static boolean selected(PlayerPhysicsSession session) {
        return active != null && active == session;
    }

    public static void retire(PlayerPhysicsSession session) {
        retire(session, End.RETIRED);
    }

    public static void retire(PlayerPhysicsSession session, End reason) {
        if (!selected(session)) return;
        var previous = observation;
        observation = null;
        if (previous != null)
            previous.receiver.ended(previous.id, current(previous.connection) ? reason : End.LEFT_WORLD);
        active = null;
        target = null;
        manual = false;
        PhysicsOverlay.INSTANCE.hide();
        selection = ALL;
        page = pages = 1;
        layer = Layer.ALL;
    }

    private static boolean select(EntityPlayer player) {
        var next = PlayerPhysicsSession.installed(player);
        if (next == null || !next.startDebug()) return false;
        active = next;
        target = player;
        return true;
    }

    private static void disable(End reason) {
        if (active == null) return;
        active.stopDebug();
        retire(active, reason);
    }

    static View view() {
        return new View(active.definition().definition, active.debugSnapshot(), layer, selection, active.diagnostic());
    }

    private static EntityPlayer find(String id) {
        var mc = Minecraft.getMinecraft();
        if ("@s".equals(id)) return mc.thePlayer;
        if (mc.theWorld == null) return null;
        for (Object entry : mc.theWorld.playerEntities) {
            if (entry instanceof EntityPlayer player && (id.equalsIgnoreCase(
                player.getUniqueID()
                    .toString())
                || id.equals(Integer.toString(player.getEntityId())))) return player;
        }
        return mc.theWorld.getPlayerEntityByName(unquote(id));
    }

    private static String unquote(String token) {
        return token.length() >= 2
            && (token.startsWith("\"") && token.endsWith("\"") || token.startsWith("'") && token.endsWith("'"))
                ? token.substring(1, token.length() - 1)
                : token;
    }

    private static List<String> names(boolean constraints) {
        var names = new ArrayList<String>();
        if (active == null) return names;
        var data = active.definition().definition;
        if (constraints) {
            for (var entry : data.joints()) names.add(
                entry.name()
                    .orElse(""));
            for (var entry : data.distanceJoints()) names.add(
                entry.name()
                    .orElse(""));
        } else for (var entry : data.rigidBodies()) names.add(
            entry.name()
                .orElse(""));
        return names;
    }

    private static int resolve(ICommandSender sender, String token, boolean constraint) {
        var names = names(constraint);
        if (token.matches("[+-]?[0-9]+")) {
            try {
                int index = Integer.parseInt(token);
                if (index >= 0 && index < names.size()) return index;
            } catch (NumberFormatException ignored) {}
            sender.addChatMessage(new ChatComponentTranslation(PREFIX + "invalid_index", token));
        } else {
            String name = unquote(token);
            int index = name.isEmpty() ? -1 : names.indexOf(name);
            if (index >= 0 && names.lastIndexOf(name) == index) return index;
            sender.addChatMessage(
                new ChatComponentTranslation(PREFIX + (index < 0 ? "unknown_id" : "ambiguous_name"), name));
        }
        return -1;
    }

    public static String[] suggestions(String[] args) {
        if (args.length == 2) return new String[] { "debug", "record", "select", "layers", "page" };
        if (args.length < 3) return new String[0];
        var values = new ArrayList<String>();
        switch (args[1]) {
            case "debug", "record" -> {
                if ("record".equals(args[1])) {
                    if (args.length == 3) return new String[] { "start", "stop", "status" };
                    if (args.length != 4 || !"start".equals(args[2])) return new String[0];
                }
                values.add("@s");
                if ("debug".equals(args[1])) values.add("off");
                var world = Minecraft.getMinecraft().theWorld;
                if (world != null) for (Object entry : world.playerEntities) {
                    if (!(entry instanceof EntityPlayer player)) continue;
                    String name = player.getCommandSenderName();
                    values.add(name.equals("off") || name.matches("[0-9]+") ? "\"" + name + "\"" : name);
                    values.add(
                        player.getUniqueID()
                            .toString());
                    values.add(Integer.toString(player.getEntityId()));
                }
            }
            case "select" -> {
                if (args.length == 3) return new String[] { "node", "pair", "constraint" };
                int index = 0;
                for (String name : names("constraint".equals(args[2]))) {
                    values.add(Integer.toString(index++));
                    if (!name.isEmpty())
                        values.add(name.contains(" ") || name.matches("[+-]?[0-9]+") ? "\"" + name + "\"" : name);
                }
            }
            case "layers" -> {
                for (Layer item : Layer.values()) values.add(
                    item.name()
                        .toLowerCase(Locale.ROOT));
            }
            case "page" -> {
                values.add("next");
                values.add("prev");
                for (int i = 1; i <= pages; i++) values.add(Integer.toString(i));
            }
        }
        return values.toArray(new String[0]);
    }

    // CommandHandler splits on spaces before dispatch. Restore quoted physics names, including numeric names.
    static String[] arguments(String[] input) {
        var output = new ArrayList<String>();
        for (int i = 0; i < input.length; i++) {
            String token = input[i];
            if (token.startsWith("\"") || token.startsWith("'")) {
                String quote = token.substring(0, 1);
                while (i + 1 < input.length && (token.length() == 1 || !token.endsWith(quote)))
                    token += " " + input[++i];
            }
            output.add(token);
        }
        return output.toArray(new String[0]);
    }

    // PhysicsCommand.java:99-147. File paths are proposals until publication completes.
    private static ChatComponentTranslation recordCommand(String[] args) {
        String key = PREFIX + "record.";
        if (recordings == null) recordings = new PhysicsRecordings(
            Minecraft.getMinecraft().mcDataDir.toPath()
                .resolve("config")
                .resolve("ysmu")
                .resolve("physics-recordings"));
        if (args.length == 3 && ("stop".equals(args[2]) || "status".equals(args[2]))) {
            if ("stop".equals(args[2])) recordings.stop();
            var status = recordings.status();
            if (status == null) return new ChatComponentTranslation(key + "idle");
            String id = status.id()
                .toString();
            if (status.reason() == null)
                return new ChatComponentTranslation(key + "active", id, status.samples(), status.events());
            var reason = new ChatComponentTranslation(
                key + "reason."
                    + status.reason()
                        .toLowerCase(Locale.ROOT));
            if (status.writing())
                return new ChatComponentTranslation(key + "writing", id, status.samples(), status.events(), reason);
            return new ChatComponentTranslation(
                key + (status.error() == null ? "saved" : "failed"),
                id,
                status.samples(),
                status.events(),
                reason,
                status.error() == null ? status.file()
                    .toString() : status.error());
        }
        if (args.length < 3 || args.length > 5 || !"start".equals(args[2]))
            return new ChatComponentTranslation(key + "help");
        int limit;
        try {
            limit = args.length == 5 ? Integer.parseInt(args[4]) : 600;
        } catch (NumberFormatException ignored) {
            return new ChatComponentTranslation(key + "help");
        }
        if (limit < 1 || limit > 1200) return new ChatComponentTranslation(key + "help");
        var player = find(args.length > 3 ? args[3] : "@s");
        if (player == null) return new ChatComponentTranslation("commands.generic.player.notFound");
        var result = recordings.start(player, limit);
        if (result instanceof PhysicsRecordings.Refusal reason) return new ChatComponentTranslation(
            key + reason.name()
                .toLowerCase(Locale.ROOT));
        var job = (PhysicsRecordings.Destination) result;
        return new ChatComponentTranslation(
            key + "started",
            job.id()
                .toString(),
            player.getCommandSenderName(),
            limit,
            job.file()
                .toString());
    }

    public static void command(ICommandSender sender, String[] input) {
        String[] args = arguments(input);
        if (args.length >= 2 && "record".equals(args[1])) {
            sender.addChatMessage(recordCommand(args));
            return;
        }
        if (args.length >= 2 && "debug".equals(args[1]) && args.length <= 3) {
            String id = args.length == 3 ? args[2] : "@s";
            if (id.equals("off")) {
                disable(End.DEBUG_OFF);
                sender.addChatMessage(new ChatComponentTranslation(PREFIX + "disabled"));
                return;
            }
            var player = find(id);
            if (player == null) {
                sender.addChatMessage(new ChatComponentTranslation("commands.generic.player.notFound"));
                return;
            }
            if (!selected(PlayerPhysicsSession.installed(player))) {
                disable(End.TARGET_CHANGED);
                if (!select(player)) {
                    sender.addChatMessage(
                        new ChatComponentTranslation(PREFIX + "no_installation", player.getCommandSenderName()));
                    return;
                }
            }
            manual = true;
            PhysicsOverlay.INSTANCE.show();
            sender.addChatMessage(new ChatComponentTranslation(PREFIX + "enabled", player.getCommandSenderName()));
            return;
        }
        if (active == null) {
            sender.addChatMessage(new ChatComponentTranslation(PREFIX + "debug_disabled"));
            return;
        }
        try {
            if (args.length == 3 && "layers".equals(args[1])) {
                layer = Layer.valueOf(args[2].toUpperCase(Locale.ROOT));
                return;
            }
            if (args.length == 3 && "page".equals(args[1])) {
                int next = switch (args[2]) {
                    case "next" -> page + 1;
                    case "prev" -> page - 1;
                    default -> Integer.parseInt(args[2]);
                };
                page = Math.max(1, Math.min(next, pages));
                return;
            }
            if (args.length >= 4 && "select".equals(args[1])) {
                var kind = Kind.valueOf(args[2].toUpperCase(Locale.ROOT));
                if (kind != Kind.ALL && args.length == (kind == Kind.PAIR ? 5 : 4)) {
                    int first = resolve(sender, args[3], kind == Kind.CONSTRAINT);
                    if (first < 0) return;
                    int second = kind == Kind.PAIR ? resolve(sender, args[4], false) : -1;
                    if (kind == Kind.PAIR && second < 0) return;
                    var next = new Selection(kind, first, second);
                    if (!selection.equals(next)) page = pages = 1;
                    selection = next;
                    return;
                }
            }
        } catch (IllegalArgumentException ignored) {}
        sender.addChatMessage(new ChatComponentTranslation("message.yes_steve_model.debug.ysmclient.help.physics"));
    }

    public static void renderWorld(Entity entity, RenderContext pass) {
        if (active == null || !(entity instanceof EntityPlayer player)
            || pass.inventory()
            || pass.paperDoll()
            || pass.irisShadow()
            || pass.firstPersonMod()
            || !selected(PlayerPhysicsSession.installed(player))) return;
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_CURRENT_BIT | GL11.GL_DEPTH_BUFFER_BIT);
        try {
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glDisable(GL11.GL_LIGHTING);
            GL11.glDepthMask(false);
            PhysicsDebugWireframe.render(view());
        } finally {
            GL11.glPopAttrib();
        }
    }

    static int publishPageCount(int count) {
        pages = count;
        page = Math.min(page, pages);
        return page;
    }
}
