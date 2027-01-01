package com.fox.ysmu.model;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.ChunkCoordinates;
import net.minecraft.util.IChatComponent;
import net.minecraft.world.World;

import com.fox.ysmu.command.CommandYsmClient;
import com.fox.ysmu.command.ModelScanFeedback;
import com.fox.ysmu.command.YsmCommand;
import com.fox.ysmu.model.catalog.CatalogRootKind;
import com.fox.ysmu.model.catalog.ModelScanReport;
import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.catalog.ModelScanReport.Kind;
import com.fox.ysmu.model.catalog.ModelScanReport.RawSourceFailure;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.util.DeferredWork;

/** Run only in the isolated Gradle working directory. Exercise real cold, warm and owner-thread publications. */
public final class ScanReportCheck {
    private static int passed;
    private static final String CLIP = "motion/poses.json#animation/parallel0";
    private static final List<Diagnostic> SYNTAX = List.of(
        new Diagnostic(Kind.MOLANG_SYNTAX_DEGRADED, CLIP + "/blend-weight", "expected ';' or end of source", 0, 14),
        new Diagnostic(Kind.MOLANG_SYNTAX_DEGRADED, CLIP + "/bone/Head%2F%2520/rotation/0/pre/1",
            "expected ';' or end of source", 0, 14));

    public static void main(String[] args) throws Exception {
        check(Path.of("").toAbsolutePath().getFileName().toString().equals("scan-report-check"),
            "standalone catalog directory");
        checkPathsAndFeedback();
        Path root = Files.createTempDirectory(Files.createDirectories(ServerModelManager.CUSTOM), "scan-test-");
        try {
            String prefix = root.getFileName().toString() + "/";
            Path valid = Files.createDirectory(root.resolve("sound"));
            copyResource("models/arm.json", valid.resolve("model.json"));
            copyResource("textures/default.png", valid.resolve("texture.png"));
            Files.writeString(valid.resolve("ysm.json"), """
                {"files":{"player":{"model":{"main":"model.json","arm":"model.json"},"texture":["texture.png"],
                  "animation":{"fp_arm":"motion/poses.json"}}}}
                """);
            Files.writeString(Files.createDirectory(valid.resolve("motion")).resolve("poses.json"), """
                {"animations":{"parallel0":{"blend_weight":"4; math.sin(1)); 1",
                  "bones":{"Head/%20":{"rotation":[0,"4; math.sin(1)); 1",0]}}}}}
                """);
            Files.write(Files.createDirectory(valid.resolve("sounds")).resolve("unsupported.bin"), new byte[] { 1, 2 });
            try (var parser = new YSMFolderDeserializer(valid)) {
                check(parser.deserialize().soundFiles.isEmpty(), "unknown audio skipped before bake");
                check(parser.diagnostics().size() == 1 && parser.diagnostics().get(0).kind() == Kind.UNKNOWN_AUDIO,
                    "unknown audio classified");
                parser.filterDefaultAnimations(prefix + "sound");
                var diagnostics = parser.diagnostics();
                check(diagnostics.subList(1, diagnostics.size()).equals(SYNTAX),
                    "default comparison keeps each recovered location on the owning parser");
            }
            Path broken = Files.createDirectory(root.resolve("bad"));
            copyResource("models/arm.json", broken.resolve("model.json"));
            Files.writeString(broken.resolve("ysm.json"), """
                {"files":{"player":{"model":{"main":"model.json","arm":"model.json"},
                  "animation_controllers":["missing.json"]}}}
                """);
            Files.write(root.resolve("bad.mxc"), new byte[] { 1, 2, 3 });
            Files.write(root.resolve("bad.zip"), new byte[] { 1, 2, 3 });
            ServerModelManager.reloadPacks();
            checkPublished(prefix);
            var index = Files.readString(ServerModelManager.CACHE_SERVER.resolve(ModelIndexCache.INDEX_FILE_NAME));
            check(index.contains(prefix + "sound") && SYNTAX.stream().allMatch(item -> index.contains(item.field())),
                "conversion index persists both recovered locations");
            var first = ServerModelManager.lastReport();
            try {
                ServerModelManager.prepareCatalog(() -> {
                    ServerModelManager.scanFailure(root, broken, new IOException("incomplete candidate"));
                    throw new IllegalStateException("fixture");
                });
                throw new AssertionError("failed scan published");
            } catch (IllegalStateException expected) {
                check(ServerModelManager.lastReport() == first, "failed candidate preserves last report");
            }
            checkCommands();
            ServerModelManager.reloadPacks();
            check(ServerModelManager.lastReport() != first, "replaced immutable snapshot");
            checkPublished(prefix);
            checkLocalReload(prefix);
        } finally {
            try (var paths = Files.walk(root)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
        System.out.println("SCAN_REPORT_RESULT pass=" + passed + " fail=0");
    }

    private static void copyResource(String name, Path file) throws IOException {
        try (var resource = ScanReportCheck.class.getResourceAsStream("/assets/ysmu/builtin/default/" + name)) {
            if (resource == null) throw new IOException("missing fixture " + name);
            Files.copy(resource, file);
        }
    }

    private static void checkPublished(String prefix) {
        ModelScanReport report = ServerModelManager.lastReport();
        for (String name : List.of("bad", "bad.mxc", "bad.zip")) {
            check(report.errors().stream().filter(issue -> issue.entry().equals(prefix + name)).count() == 1,
                "one isolated failure for " + name);
        }
        check(report.errors().stream().anyMatch(issue -> issue.entry().equals(prefix + "bad")
            && issue.diagnostic().field().equals("missing.json")), "inner manifest member retained");
        check(report.warnings().stream().filter(issue -> issue.entry().equals(prefix + "sound")
            && issue.diagnostic().kind() == Kind.UNKNOWN_AUDIO
            && issue.diagnostic().field().equals("sounds/unsupported.bin")).count() == 1,
            "cold and reused entries carry one audio warning");
        check(report.warnings().stream().filter(issue -> issue.entry().equals(prefix + "sound"))
            .map(ModelScanReport.Issue::diagnostic).filter(item -> item.kind() == Kind.MOLANG_SYNTAX_DEGRADED)
            .toList().equals(SYNTAX), "cold and reused entries retain exact Molang locations and offsets once");
    }

    private static void checkLocalReload(String prefix) throws InterruptedException {
        var completed = new AtomicBoolean();
        var error = new AtomicReference<Throwable>();
        var owner = Thread.currentThread();
        check(ServerModelManager.reloadLocalPacksAsync(elapsed -> {
            check(Thread.currentThread() == owner, "client owns completion");
            completed.set(true);
        }, error::set), "client reload accepted");
        check(!ServerModelManager.reloadPacksAsync(() -> {}, ignored -> {}, error::set),
            "client and server share the busy gate");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (!completed.get() && error.get() == null && System.nanoTime() < deadline) {
            DeferredWork.drainClient();
            Thread.sleep(5);
        }
        if (error.get() != null) throw new AssertionError("client scan failed", error.get());
        check(completed.get(), "local reload needs no server ticks");
        checkPublished(prefix);
    }

    private static void checkPathsAndFeedback() {
        check(ModelScanReport.publicMember("nested\\motion.json").equals("nested/motion.json"), "relative path");
        for (String path : List.of("../secret", "a/../secret", "C:\\secret", "/secret", "\\\\host\\secret",
            "x//secret", "a/.", "a\nb", "a" + (char) 0xD800, "a" + (char) 0xDC00)) {
            check(ModelScanReport.publicMember(path).isEmpty(), "blocked malformed member");
        }
        var scan = new ModelScanReport.Builder();
        scan.warning(CatalogRootKind.CUSTOM, "player", new Diagnostic(Kind.MOLANG_SYNTAX_DEGRADED, "expr", "bad", 0, 4));
        var lines = new ArrayList<IChatComponent>();
        ModelScanFeedback.reload(false, 2, scan.finish(), lines::add);
        check(lines.get(0).getSiblings().isEmpty(), "Molang degradation alone does not suggest errors");
        lines.clear();
        scan.warning(CatalogRootKind.CUSTOM, "player", new Diagnostic(Kind.MODE2, "C:\\secret", "sensitive"));
        scan.failure(CatalogRootKind.AUTH, "asset", new RawSourceFailure("../secret", "sensitive", null));
        scan.failure(CatalogRootKind.AUTH, "D:\\secret", new AccessDeniedException("D:\\secret"));
        scan.conflict(CatalogRootKind.CUSTOM, "duplicate");
        var report = scan.finish();
        check(report.errorCount() == 3 && report.visibleWarnings() == 1, "visible counts");
        ModelScanFeedback.errors(false, report, lines::add);
        check(lines.size() == 5, "one line for each visible occurrence");
        for (IChatComponent line : lines) {
            var json = IChatComponent.Serializer.func_150696_a(line);
            check(!json.contains("secret") && !json.contains("sensitive"), "no host diagnostics in chat");
        }
        lines.clear();
        ModelScanFeedback.reload(true, 2, report, lines::add);
        ModelScanFeedback.reload(false, 2, report, lines::add);
        check(lines.get(0).getSiblings().get(0).getUnformattedText().contains("/ysmclient model errors"),
            "local reload links to local report");
        check(lines.get(1).getSiblings().get(0).getUnformattedText().contains("/ysm model errors"),
            "server reload links to server report");
    }

    private static void checkCommands() {
        var sender = new Sender();
        var client = new CommandYsmClient();
        var server = new YsmCommand();
        String[] errors = { "model", "errors" };
        check(server.addTabCompletionOptions(sender, new String[] { "model", "e" }).contains("errors"),
            "server completion");
        check(client.addTabCompletionOptions(sender, new String[] { "model", "r" }).contains("reload"),
            "client completion");
        client.processCommand(sender, errors);
        check(sender.firstKey().endsWith(".scan.local"), "local report");
        sender.lines.clear();
        server.processCommand(sender, errors);
        check(sender.firstKey().endsWith(".scan.server"), "server report");
        sender.lines.clear();
        for (var command : List.of(client, server)) {
            try {
                command.processCommand(sender, new String[] { "model", "errors", "unexpected" });
                throw new AssertionError("excess arguments accepted");
            } catch (WrongUsageException expected) {
                check(sender.lines.isEmpty(), "excess arguments refused");
            }
        }
        sender.allowed = false;
        try {
            server.processCommand(sender, errors);
            throw new AssertionError("operator gate bypass");
        } catch (CommandException expected) {
            check(sender.lines.isEmpty(), "operator gate enforced");
        }
    }

    private static final class Sender implements ICommandSender {
        final List<IChatComponent> lines = new ArrayList<>();
        boolean allowed = true;
        String firstKey() { return ((ChatComponentTranslation) lines.get(0)).getKey(); }
        public String getCommandSenderName() { return "ScanReportCheck"; }
        public IChatComponent func_145748_c_() { return new ChatComponentText(getCommandSenderName()); }
        public void addChatMessage(IChatComponent message) { lines.add(message); }
        public boolean canCommandSenderUseCommand(int level, String name) { return allowed; }
        public ChunkCoordinates getPlayerCoordinates() { return null; }
        public World getEntityWorld() { return null; }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
    }
}
