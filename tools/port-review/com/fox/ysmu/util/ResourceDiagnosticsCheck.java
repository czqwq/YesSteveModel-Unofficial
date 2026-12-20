package com.fox.ysmu.util;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChunkCoordinates;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;

import com.fox.ysmu.client.animation.store.AnimationBinder;
import com.fox.ysmu.command.CommandYsmClient;
import com.fox.ysmu.command.ModelSelectorArgument;
import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.CatalogRoot;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelSelector;
import com.fox.ysmu.model.catalog.ModelSelector.Status;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.network.message.CatalogAddressCodec;
import com.fox.ysmu.network.message.RequestLoadModel;
import com.fox.ysmu.network.message.SendModelFile;
import com.fox.ysmu.network.message.SendModelFileChunk;
import com.fox.ysmu.util.ResourceDiagnostics.Kind;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import io.netty.buffer.Unpooled;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.molang.MolangParser;

/** ResourceDiagnosticsTest.java:18-61, ModelSelector.java:22-103 and the 1.7 command dispatcher. */
public final class ResourceDiagnosticsCheck {

    private static int checks;

    private ResourceDiagnosticsCheck() {}

    public static void main(String[] args) throws Exception {
        checkWeakRegistry();
        checkDump();
        checkSelectors();
        checkCatalogWire();
        System.out.println("RESOURCE_DIAGNOSTICS_RESULT checks=" + checks + " fail=0");
    }

    @SuppressWarnings("unchecked")
    private static void checkWeakRegistry() throws Exception {
        var registry = new ResourceDiagnostics.Registry();
        var first = new String("equal");
        var second = new String("equal");
        registry.track(Kind.GEO, first, "first");
        registry.track(Kind.GEO, second, "second");
        registry.track(Kind.GEO, first, "updated");
        registry.track(Kind.RENDERTARGET, second, "prepared");
        var entries = registry.snapshot(Kind.GEO);
        check(entries.size() == 2 && entries.get(0).startsWith("second @") && entries.get(1).startsWith("updated @"),
            "identity keys replace descriptions without merging equal owners");
        check(registry.untrack(Kind.GEO, first).equals("updated") && registry.untrack(Kind.GEO, first) == null,
            "release is idempotent");
        check(registry.snapshot(Kind.GEO).size() == 1 && registry.snapshot(Kind.RENDERTARGET).size() == 1,
            "kinds have independent lifetimes");
        check(registry.untrack(Kind.GEO, second).equals("second"), "equal owner retained");
        // Exercise both halves of weak collection deterministically, without relying on GC scheduling.
        var field = ResourceDiagnostics.Registry.class.getDeclaredField("entries");
        field.setAccessible(true);
        var all = (Map<Kind, Map<Reference<?>, String>>) field.get(registry);
        var tracked = all.get(Kind.RENDERTARGET);
        var reference = tracked.keySet().iterator().next();
        check(reference instanceof WeakReference<?> && reference.get() == second, "only a weak key points to owner");
        reference.clear();
        check(registry.snapshot(Kind.RENDERTARGET).isEmpty(), "cleared referents are not counted before enqueue");
        reference.enqueue();
        registry.snapshot(Kind.TEXTURE);
        check(tracked.isEmpty(), "any registry access prunes the collected key");
        Reference.reachabilityFence(first);
        Reference.reachabilityFence(second);
    }

    private static void checkDump() throws Exception {
        var trace = RuntimeTrace.client();
        boolean wasEnabled = trace.setting(TraceCategory.RESOURCE);
        var sender = new Sender();
        var command = new CommandYsmClient();
        var geometry = new Object();
        try {
            trace.set(TraceCategory.RESOURCE, false);
            var roots = command.addTabCompletionOptions(sender, new String[] { "" });
            check(roots.containsAll(List.of("resource", "roaming")), "client command roots");
            check(command.addTabCompletionOptions(sender, new String[] { "resource", "d" }).equals(List.of("dump")),
                "dump completion");
            check(command.addTabCompletionOptions(sender, new String[] { "roaming", "c" }).equals(List.of("clear")),
                "clear completion");
            var kinds = command.addTabCompletionOptions(sender, new String[] { "resource", "dump", "" });
            check(kinds.size() == 6 && kinds.containsAll(List.of("geo", "anim", "texture", "rendertarget",
                "gui_entity", "client_level")), "all six kind literals");
            ResourceDiagnostics.track(Kind.GEO, geometry, "known geometry");
            command.processCommand(sender, new String[] { "resource", "dump", "geo" });
            check(sender.lines.get(0).equals("YSM resource dump geo: 1 live resources; see log"),
                "manual count while resource trace is off");
            ResourceDiagnostics.untrack(Kind.GEO, geometry);
            check(ResourceDiagnostics.dump(Kind.GEO) == 0, "explicit release is immediately visible");
            var clip = new Animation();
            clip.animationLength = 12.0;
            clip.boneAnimations = new ArrayList<>();
            AnimationBinder binder = name -> "walk".equals(name) ? clip : null;
            var bound = binder.withSource(new ResourceLocation("ysmu", "probe"), "main", new MolangParser());
            check(bound.bind("absent") == null && ResourceDiagnostics.dump(Kind.ANIM) == 0, "no phantom animation");
            check(bound.bind("walk") == clip && ResourceDiagnostics.dump(Kind.ANIM) == 1, "real binder registration");
            check(ResourceDiagnostics.untrack(Kind.ANIM, clip).equals("main/walk bones=0 ticks=12.0"), "clip label");
            reject(command, sender, "resource", "dump");
            reject(command, sender, "resource", "dump", "unknown");
            reject(command, sender, "resource", "dump", "anim", "extra");
            reject(command, sender, "resource", "list", "anim");
            reject(command, sender, "roaming", "clear");
            reject(command, sender, "roaming", "clear", "plain", "extra");
            reject(command, sender, "roaming", "clear", "\"unclosed");
        } finally {
            ResourceDiagnostics.untrack(Kind.GEO, geometry);
            trace.set(TraceCategory.RESOURCE, wasEnabled);
        }
    }

    private static void checkSelectors() {
        var first = ModelId.parse("author/model@1.2.3+pc");
        var second = ModelId.fromHash("a".repeat(64));
        var positions = Map.of(new CatalogLocation(CatalogRoot.LOCAL, "A Shared.ysm"), first,
            new CatalogLocation(CatalogRoot.GLOBAL, "A Shared.ysm"), second,
            new CatalogLocation(CatalogRoot.BUILTIN, "folder/test"), first);
        check(ModelSelector.resolve("default", positions).modelId() == PublishedModelId.INTRINSIC_DEFAULT,
            "published default is a distinct role");
        check(ModelSelector.resolve("A Shared.ysm", positions).status() == Status.AMBIGUOUS, "relative ambiguity");
        check(ModelSelector.resolve("local:A Shared.ysm", positions).modelId().equals(PublishedModelId.model(first)),
            "absolute address");
        check(ModelSelector.resolveHistorical("folder/test", positions).modelId().equals(PublishedModelId.model(first)),
            "unique relative address");
        check(ModelSelector.resolve("id:" + second, positions).modelId().equals(PublishedModelId.model(second)),
            "exact hash address");
        check(ModelSelector.resolve("id:other/model", positions).status() == Status.NOT_FOUND,
            "selection requires publication");
        check(ModelSelector.resolveHistorical("id:other/model", positions).status() == Status.FOUND,
            "historical clear permits a canonical unpublished identity");
        check(ModelSelector.resolveHistorical("other/model", positions).status() == Status.NOT_FOUND,
            "unpublished paths have no historical meaning");
        for (String invalid : List.of("id:unknown", "bad:path", "local:", "a/../b", "/a", "path\\a", "\uD800")) {
            check(ModelSelector.resolveHistorical(invalid, positions).status() == Status.INVALID,
                "rejected invalid selector");
        }
        check(ModelSelector.resolve("local:a shared.ysm", positions).status() == Status.NOT_FOUND,
            "path case is preserved");
        var suggestions = ModelSelector.suggestions(positions);
        check(suggestions.equals(suggestions.stream().distinct().sorted().toList()) && suggestions.size() == 6,
            "completion is unique and ordered");
        String spaced = "local:One  Folder/a \"quoted\" file.mxc";
        var args = ("clear " + ModelSelectorArgument.quote(spaced) + " next").split(" ");
        var parsed = ModelSelectorArgument.parse(args, 1);
        check(spaced.equals(parsed.value()) && "next".equals(args[parsed.next()]), "quoted selector boundary");
        var id = ModelSelectorArgument.parse(new String[] { "id:author/model@1.2.3+pc" }, 0);
        check(id.value().equals("id:" + first) && id.next() == 1, "unquoted punctuation");
    }

    private static void checkCatalogWire() throws Exception {
        var source = CatalogLocation.parse("global:组/Mixed Case.MxC");
        var file = "a".repeat(32);
        var bytes = new byte[] { 1, 2, 3 };
        var buf = Unpooled.buffer();
        try {
            for (IMessage packet : List.of(new RequestLoadModel(file, source), new SendModelFile(bytes, source),
                new SendModelFileChunk(file, bytes.length, 0, bytes, source))) {
                packet.toBytes(buf);
                var read = packet.getClass().getDeclaredConstructor().newInstance();
                read.fromBytes(buf);
                var location = packet.getClass().getDeclaredField("location");
                location.setAccessible(true);
                check(!buf.isReadable() && source.equals(location.get(read)),
                    "legacy catalog address in " + packet.getClass().getSimpleName());
            }
            CatalogAddressCodec.write(buf, null);
            check(CatalogAddressCodec.read(buf) == null, "unaddressed registrations remain unaddressed");
            ByteBufUtils.writeUTF8String(buf, "local:../bad");
            try {
                CatalogAddressCodec.read(buf);
                throw new AssertionError("invalid catalog position accepted");
            } catch (IllegalArgumentException expected) {
                check(true, "invalid catalog position rejected");
            }
        } finally {
            buf.release();
        }
    }

    private static void reject(CommandYsmClient command, Sender sender, String... args) {
        try {
            command.processCommand(sender, args);
            throw new AssertionError("incorrect usage accepted");
        } catch (WrongUsageException expected) {
            check(true, "incorrect usage refused");
        }
    }

    private static final class Sender implements ICommandSender {
        final List<String> lines = new ArrayList<>();
        public String getCommandSenderName() { return "ResourceDiagnosticsCheck"; }
        public IChatComponent func_145748_c_() { return new ChatComponentText(getCommandSenderName()); }
        public void addChatMessage(IChatComponent message) { lines.add(message.getUnformattedText()); }
        public boolean canCommandSenderUseCommand(int level, String name) { return false; }
        public ChunkCoordinates getPlayerCoordinates() { return null; }
        public World getEntityWorld() { return null; }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
    }
}
