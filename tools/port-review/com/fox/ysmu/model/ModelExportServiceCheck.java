package com.fox.ysmu.model;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.model.ModelExportService.Environment;
import com.fox.ysmu.model.ModelExportService.Source;
import com.fox.ysmu.model.ServerModelManager.Catalog;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;

/** ModelExportService.java:82-151,185-345,431-486. Real model sources, a controllable client preview future. */
public final class ModelExportServiceCheck {

    private static final Path INPUT = Path.of("src/main/resources/assets/ysmu/builtin/misc/3_default_boy");
    private static final String ACTOR = "local:Pack/Actor Blue";
    private static final String SECOND = "local:Pack/Second";
    private static final String ID = "Artist/Actor@1.2.3";
    private static final String MANIFEST = """
        {"spec":2,"owner":"Artist","name":"%s","version":"1.2.3",
         "properties":{"default_texture":"blue"},
         "files":{"player":{"model":{"main":"main.json","arm":"arm.json"},"texture":["blue.png"]}}}
        """;
    private static int checks;
    private static int skipped;
    private final Path base;
    private final Path input;
    private final Path output;
    private final Catalog catalog;
    private final PreviewStore cache;
    private final Thread server = Thread.currentThread();

    private ModelExportServiceCheck() throws IOException {
        base = Files.createTempDirectory(Files.createDirectories(Path.of("tmp")), "review-export-service-")
            .toAbsolutePath().normalize();
        input = Files.createDirectories(base.resolve("sources"));
        output = base.resolve("export");
        cache = new PreviewStore(base.resolve("previews"));
        catalog = new Catalog();
        ServerModelManager.publishCatalog(catalog);
    }

    public static void main(String[] args) throws Exception {
        var old = ServerModelManager.previewCatalog();
        try {
            var check = new ModelExportServiceCheck();
            check.addresses();
            check.previewAndRepack();
            check.batches();
            check.superseded();
            check.closeWhileRendering();
            check.invalidDestinations();
            check.declaredResources();
        } finally {
            ServerModelManager.publishCatalog(old);
        }
        System.out.println("MODEL_EXPORT_SERVICE_RESULT checks=" + checks + " skipped=" + skipped + " fail=0");
    }

    private RawYsmModel fixture(String entry, String name) throws IOException {
        var dir = Files.createDirectories(input.resolve(entry));
        Files.copy(INPUT.resolve("models/main.json"), dir.resolve("main.json"));
        Files.copy(INPUT.resolve("models/arm.json"), dir.resolve("arm.json"));
        Files.copy(INPUT.resolve("textures/blue.png"), dir.resolve("blue.png"));
        Files.writeString(dir.resolve("ysm.json"), MANIFEST.formatted(name));
        try (var parser = new YSMFolderDeserializer(dir)) {
            return parser.deserialize();
        }
    }

    private static void register(Path root, String entry, String name, RawYsmModel raw, String signature) {
        var info = new ServerModelInfo(Set.of("blue"), Type.FOLDER, "blue");
        info.setMd5(signature.repeat(32));
        var declarations = new ConfigDeclarations();
        declarations.stableModelId = raw.properties.stableModelId;
        declarations.sha256 = raw.properties.sha256;
        ServerModelManager.registerModel(name, info, null, root.resolve(entry), root, declarations);
    }

    private void addresses() throws Exception {
        var actor = fixture("Pack/Actor Blue", "Actor");
        var second = fixture("Pack/Second", "Second");
        register(input, "Pack/Actor Blue", "first", actor, "1");
        register(input, "Pack/Second", "second", second, "2");
        register(ServerModelManager.BUILT, "default", "default", second, "3");
        var selection = Source.resolve(catalog, ACTOR);
        check(selection.id().toString().equals(ID) && selection.equals(Source.resolve(catalog, "id:" + ID)),
            "stable identity resolves to the same registered source");
        check(selection.equals(Source.resolve(catalog, "Pack/Actor Blue")), "unqualified unique address");
        check(Source.selection(catalog, "local:Pack/A?tor *").equals(List.of(selection)), "glob by address");
        check(Source.selection(catalog, "Pack/*").isEmpty(), "glob does not match an unqualified address");
        check(Source.selection(catalog, null).size() == 2, "builtin sources excluded");
        rejected(() -> Source.resolve(catalog, "default"), "intrinsic is not exportable");
        rejected(() -> Source.resolve(catalog, "builtin:default"), "builtin is not exportable");
        rejected(() -> Source.resolve(catalog, "local:Pack/actor Blue"), "case-sensitive source");
        rejected(() -> CatalogLocation.parse("local:../outside"), "path traversal");
        rejected(() -> ModelExportService.outputPath(output, CatalogLocation.BUILTIN_DEFAULT), "builtin output");
        check(ModelExportService.outputPath(output, CatalogLocation.parse("global:Pack/Actor.MXC"))
            .equals(output.resolve("global/Pack/Actor.MXC")), "global suffix and case");
        check(ModelExportService.outputPath(output, CatalogLocation.parse("local:Pack/Actor.zip"))
            .equals(output.resolve("local/Pack/Actor.zip.mxc")), "source extension retained");
        check(selection.read().raw().properties.stableModelId.equals(ID), "exact raw source");
        var manifest = input.resolve("Pack/Actor Blue/ysm.json");
        var original = Files.readString(manifest);
        try {
            Files.writeString(manifest, original + "\n");
            rejected(selection::read, "same identity with changed revision");
        } finally {
            Files.writeString(manifest, original);
        }
        var zip = input.resolve("Zipped.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (var entry : new String[] { "main.json", "arm.json", "blue.png", "ysm.json" }) {
                out.putNextEntry(new ZipEntry(entry));
                Files.copy(manifest.getParent().resolve(entry), out);
                out.closeEntry();
            }
        }
        register(input, "Zipped.zip", "archive", actor, "4");
        check(Source.resolve(catalog, "local:Zipped.zip").read().raw().properties.stableModelId.equals(ID),
            "reopen exact archive");
    }

    private void declaredResources() throws Exception {
        fixture("Declared", "Declared");
        var dir = input.resolve("Declared");
        var manifest = dir.resolve("ysm.json");
        var original = Files.readString(manifest);
        String player = "\"player\":";
        String skipped = "\"projectiles\":[{\"match\":[],\"model\":\"missing.json\"}],";
        Files.writeString(manifest, original.replace(player, skipped + player));
        check(YSMFolderDeserializer.readForExport(dir).projectiles.isEmpty(), "empty match needs no assets");

        for (String field : List.of("animation", "controller", "texture", "model")) {
            String target = """
                "vehicles":{"boat":{"model":"main.json","texture":"blue.png","animation":"","controller":""}},
                """;
            String broken = target.replaceFirst("\"" + field + "\":\"[^\"]*\"", "\"" + field + "\":\"missing.json\"");
            Files.writeString(manifest, original.replace(player, broken + player));
            rejected(() -> YSMFolderDeserializer.readForExport(dir), "vehicle " + field);
        }
        for (String field : List.of("gui_background", "gui_foreground")) {
            var image = "\"" + field + "\":\"missing.png\",";
            Files.writeString(manifest, original.replace("\"default_texture\"", image + "\"default_texture\""));
            rejected(() -> YSMFolderDeserializer.readForExport(dir), field);
        }
        String author = "\"metadata\":{\"authors\":[{\"avatar\":\"missing.png\"}]},";
        Files.writeString(manifest, original.replace("\"files\"", author + "\"files\""));
        rejected(() -> YSMFolderDeserializer.readForExport(dir), "author avatar");

        var projectile = "\"projectiles\":[{\"match\":[\"arrow\"],\"model\":\"missing.json\"}],";
        Files.writeString(manifest, original.replace(player, projectile + player));
        try (var parser = new YSMFolderDeserializer(dir)) {
            var admitted = parser.deserialize();
            check(admitted.projectiles.isEmpty(), "catalog still admits player with a broken replacement");
            register(input, "Declared", "declared", admitted, "6");
        }
        var destination = output.resolve("local/Declared.mxc");
        var previous = Files.readAllBytes(output.resolve("local/Pack/Actor Blue.mxc"));
        Files.write(destination, previous);
        try (var service = new Environment(output, () -> true, () -> catalog, cache, (key, source, active) -> {
            throw new AssertionError("Invalid declarations must fail before rendering");
        })) {
            var reply = new Feedback();
            service.submit("local:Declared", null, reply);
            drive(service, reply::done);
            check(reply.error instanceof IOException && reply.error.getMessage().contains("missing.json"),
                "failed export names the missing resource");
            check(Arrays.equals(previous, Files.readAllBytes(destination)), "failed export keeps the previous MXC");
        }
    }

    private void previewAndRepack() throws Exception {
        var key = Source.resolve(catalog, ACTOR).key();
        var red = Files.readAllBytes(INPUT.resolve("textures/red.png"));
        cache.embedded(key, red);
        var renders = new AtomicInteger();
        var generated = new CompletableFuture<BufferedImage>();
        var ready = new CountDownLatch(1);
        try (var service = new Environment(output, () -> true, () -> catalog, cache, (requested, source, active) -> {
            check(requested.model().equals("second") && source != null && active.getAsBoolean(), "live preview request");
            renders.incrementAndGet();
            ready.countDown();
            return generated;
        })) {
            var single = new Feedback();
            service.submit(ACTOR, "text with spaces", single);
            drive(service, single::done);
            var result = single.success();
            check(result.equals(output.resolve("local/Pack/Actor Blue.mxc")), "export path");
            var bytes = Files.readAllBytes(result);
            var raw = MxcModelReader.read(bytes);
            check(renders.get() == 0 && Arrays.equals(raw.previewImage, cache.read(key)), "cache precedes rendering");
            check(ID.equals(raw.properties.stableModelId), "read back original identity");
            var direct = input.resolve("Repacked.MXC");
            Files.write(direct, bytes);
            register(input, "Repacked.MXC", "binary", raw, "5");
            var repack = new Feedback();
            service.submit("local:Repacked.MXC", "new extra", repack);
            drive(service, repack::done);
            var next = repack.success();
            check(next.equals(output.resolve("local/Repacked.MXC")), "direct suffix not duplicated");
            var again = MxcModelReader.read(Files.readAllBytes(next));
            check(Arrays.equals(again.previewImage, raw.previewImage) && renders.get() == 0, "embedded preview wins");
            check(Arrays.equals(bytes, Files.readAllBytes(direct)) && !again.properties.sha256.equals(raw.properties.sha256),
                "repack preserves input and changes representation");
            var capture = new Feedback();
            service.submit(SECOND, null, capture);
            check(ready.await(20, TimeUnit.SECONDS) && !capture.done(), "worker waits for independent preview");
            var image = new BufferedImage(PreviewStore.WIDTH, PreviewStore.HEIGHT, BufferedImage.TYPE_INT_ARGB);
            image.setRGB(1, 2, 0xff00ff80);
            generated.complete(image);
            drive(service, capture::done);
            var rendered = MxcModelReader.read(Files.readAllBytes(capture.success()));
            check(PreviewStore.decode(rendered.previewImage).getRGB(1, 2) == 0xff00ff80 && renders.get() == 1,
                "generated preview committed once");
            var repeat = new Feedback();
            service.submit(SECOND, null, repeat);
            drive(service, repeat::done);
            check(repeat.success().equals(capture.success()) && renders.get() == 1
                && PreviewStore.decode(cache.read(Source.resolve(catalog, SECOND).key())).getRGB(1, 2) == 0xff00ff80,
                "successful export persists its generated preview for the next export");
        }
    }

    private void batches() throws Exception {
        var selected = new ArrayList<String>();
        var active = new AtomicBoolean(true);
        var gate = new CompletableFuture<BufferedImage>();
        var ready = new CountDownLatch(1);
        try (var service = new Environment(base.resolve("batch"), () -> true,
            () -> active.get() ? catalog : new Catalog(), new PreviewStore(base.resolve("empty")), (key, source, current) -> {
                ready.countDown();
                return gate;
            })) {
            check(service.exportAll("local:Pack/*", selected::add), "batch admitted");
            check(!service.exportAll(null, selected::add), "second batch is busy");
            service.tick();
            check(ready.await(20, TimeUnit.SECONDS), "one batch item began");
            service.tick();
            check(selected.isEmpty(), "next item waits for the current one");
            active.set(false);
            gate.complete(new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB));
            drive(service, () -> selected.size() == 3);
            check(selected.get(0).startsWith(ACTOR + ": SUCCESS") && selected.get(1).startsWith(SECOND + ": SKIPPED"),
                "retired second item skipped, first item completes from its exact source");
            check(selected.get(2).contains("success=1, failed=0, skipped=1, unprocessed=0"), "batch count");
            check(service.exportAll(null, selected::add), "a completed batch releases its slot");
            service.tick();
            check(selected.size() == 4 && selected.get(3).contains("total=0"), "empty batch reports once");
        }
    }

    private void superseded() throws Exception {
        var gate = new CompletableFuture<BufferedImage>();
        var ready = new CountDownLatch(1);
        var current = new AtomicBoolean(true);
        var dir = base.resolve("retired");
        var empty = new PreviewStore(base.resolve("superseded-previews"));
        try (var service = new Environment(dir, current::get, () -> catalog, empty, (key, source, valid) -> {
            ready.countDown();
            return gate;
        })) {
            var reply = new Feedback();
            service.submit(SECOND, null, reply);
            check(ready.await(20, TimeUnit.SECONDS), "preview began under the old integrated server");
            current.set(false);
            gate.complete(new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB));
            drive(service, reply::done);
            check(reply.error != null && !Files.exists(dir), "no publication after the owner changed");
            rejected(() -> service.submit(ACTOR, null, reply), "no admission into retired server");
        }
    }

    private void closeWhileRendering() throws Exception {
        var gate = new CompletableFuture<BufferedImage>();
        var ready = new CountDownLatch(1);
        var dir = base.resolve("cancel");
        var results = new ArrayList<Throwable>();
        var notices = new ArrayList<String>();
        var empty = new PreviewStore(base.resolve("closing-previews"));
        var service = new Environment(dir, () -> true, () -> catalog, empty, (key, source, valid) -> {
            ready.countDown();
            return gate;
        });
        try (service) {
            check(service.exportAll(SECOND, notices::add), "batch started before shutdown");
            service.tick();
            check(ready.await(20, TimeUnit.SECONDS), "batch is rendering");
            for (int i = 1; i < 48; i++) service.submit(SECOND, null, (path, failure) -> results.add(failure));
            rejected(() -> service.submit(SECOND, null, (path, failure) -> {}), "49th request is busy");
        }
        gate.complete(new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB));
        service.close();
        check(results.size() == 47 && !results.contains(null) && !Files.exists(dir), "queue cancelled exactly once");
        check(notices.size() == 2 && notices.get(1).endsWith("(stopped)"), "interrupted batch reports once");
        rejected(() -> service.exportAll(null, notices::add), "shutdown seals batch admission");
    }

    private void invalidDestinations() throws Exception {
        var redirected = Files.createDirectories(base.resolve("outside"));
        var linked = base.resolve("linked");
        try {
            Files.createSymbolicLink(linked, redirected);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            // Some Windows accounts cannot create links.
            skipped++;
            return;
        }
        rejectDestination(linked);
        var nested = Files.createDirectories(base.resolve("nested"));
        Files.createSymbolicLink(nested.resolve("local"), redirected);
        rejectDestination(nested);
        try (var entries = Files.list(redirected)) {
            check(entries.findAny().isEmpty(), "no file or directory created in the redirected root");
        }
    }

    private void rejectDestination(Path dir) throws Exception {
        try (var service = new Environment(dir, () -> true, () -> catalog, cache, (key, source, active) -> {
            throw new AssertionError("Cache should serve the preview");
        })) {
            var reply = new Feedback();
            service.submit(ACTOR, null, reply);
            drive(service, reply::done);
            check(reply.error instanceof IOException, "refuse redirected export directory");
        }
    }

    private static void drive(Environment service, BooleanSupplier done) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            service.tick();
            Thread.sleep(5);
        }
        check(done.getAsBoolean(), "server tick feedback timeout");
    }

    private final class Feedback implements BiConsumer<Path, Throwable> {
        private Path path;
        private Throwable error;
        private int replies;

        @Override
        public void accept(Path value, Throwable failure) {
            check(Thread.currentThread() == server && replies++ == 0, "one callback on the server thread");
            path = value;
            error = failure;
        }

        boolean done() {
            return replies == 1;
        }

        Path success() {
            if (error != null || path == null) throw new AssertionError("Unexpected export failure", error);
            return path;
        }
    }

    private interface Operation {
        void run() throws Exception;
    }

    private static void rejected(Operation action, String label) throws Exception {
        try {
            action.run();
            throw new AssertionError("Accepted " + label);
        } catch (IOException | IllegalArgumentException | IllegalStateException expected) {
            checks++;
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
    }
}
