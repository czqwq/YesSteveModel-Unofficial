package com.fox.ysmu.model;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.IChatComponent;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.preview.ClientPreviews;
import com.fox.ysmu.model.ServerModelManager.Catalog;
import com.fox.ysmu.model.catalog.CatalogGlob;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelSelector;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.model.format.ZipModelFormat;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewSource;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcModelExporter;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.ysmu;

/**
 * Integrated-server export. ModelExportService.java:48-55,82-151,185-345,431-486 and
 * ExportCommand.java:23-99. The server tick owns admission, retirement, and feedback. File and image work
 * stays on one worker so a batch of large raw models cannot accumulate behind the 1.7 render thread.
 */
public final class ModelExportService {

    private static Environment environment;
    private static volatile MinecraftServer owner;

    private ModelExportService() {}

    public static void open(MinecraftServer server) {
        close();
        if (server == null || server.isDedicatedServer()) return;
        owner = server;
        environment = new Environment(
            ServerModelManager.EXPORT,
            () -> owner == server && MinecraftServer.getServer() == server,
            ServerModelManager::previewCatalog,
            PreviewStore.server(),
            Client::render);
    }

    private static Environment require(ICommandSender sender) {
        if (environment == null || MinecraftServer.getServer() != owner || !sender.canCommandSenderUseCommand(2, "ysm"))
            throw new IllegalStateException("Export requires integrated server permission level 2");
        return environment;
    }

    public static void export(ICommandSender sender, String input, String extra) {
        try {
            require(sender).submit(input, extra, (path, failure) -> {
                if (failure != null) failure(sender, failure);
                else tell(
                    sender,
                    new ChatComponentTranslation("commands.yes_steve_model.export.success", path.toString()));
            });
        } catch (IOException | RuntimeException error) {
            failure(sender, error);
        }
    }

    public static void exportAll(ICommandSender sender, String pattern) {
        try {
            if (!require(sender).exportAll(pattern, line -> tell(sender, new ChatComponentText(line))))
                tell(sender, new ChatComponentText("Export-all is BUSY"));
        } catch (RuntimeException error) {
            failure(sender, error);
        }
    }

    public static void tick(MinecraftServer server) {
        if (environment != null && owner == server) environment.tick();
    }

    public static void close() {
        var current = environment;
        environment = null;
        owner = null;
        if (current != null) current.close();
    }

    private static void tell(ICommandSender sender, IChatComponent message) {
        if (!(sender instanceof EntityPlayerMP player) || ServerModelManager.isCurrentConnection(player))
            sender.addChatMessage(message);
    }

    private static void failure(ICommandSender sender, Throwable error) {
        tell(sender, new ChatComponentTranslation("commands.yes_steve_model.export.failure", summary(error)));
    }

    // PublicFailure.java:10-23. Do not send exceptions or local source paths over chat.
    private static String summary(Throwable error) {
        ysmu.LOG.error("Model export failed", error);
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ModelSelector.Failure address) return address.getMessage();
            if (cause instanceof FileSystemException || cause instanceof SecurityException)
                return "Source is inaccessible";
            if (cause == cause.getCause()) break;
        }
        return "Content validation failed";
    }

    /** 1.7 dedicated servers do not load client renderer classes. */
    private static final class Client {

        static CompletableFuture<BufferedImage> render(PreviewKey key, PreviewSource source, BooleanSupplier current) {
            return ClientPreviews.renderExport(key, source, current);
        }
    }

    @FunctionalInterface
    interface Renderer {

        CompletableFuture<BufferedImage> render(PreviewKey key, PreviewSource source, BooleanSupplier current);
    }

    static Path outputPath(Path root, CatalogLocation location) throws IOException {
        var directory = switch (location.root()) {
            case BUILTIN -> throw new IOException("Builtin models cannot be exported");
            case LOCAL -> "local";
            case GLOBAL -> "global";
        };
        var name = location.path()
            .value();
        if (!name.toLowerCase(Locale.ROOT)
            .endsWith(".mxc")) name += ".mxc";
        var base = root.toAbsolutePath()
            .normalize();
        var output = base.resolve(directory)
            .resolve(name)
            .normalize();
        if (!output.startsWith(base.resolve(directory))) throw new IOException("Export path escapes its root");
        return output;
    }

    /** A pre-existing link or Windows junction below export must not redirect an atomic replacement. */
    private static void checkDestination(Path root, Path output, Path source) throws IOException {
        var base = root.toAbsolutePath()
            .normalize();
        if (!output.startsWith(base)) throw new IOException("Invalid export location");
        Files.createDirectories(base);
        var parent = base;
        var real = base.toRealPath();
        if (base.getParent() == null || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)
            || !real.equals(
                base.getParent()
                    .toRealPath()
                    .resolve(base.getFileName())))
            throw new IOException("Invalid export root");
        for (Path component : base.relativize(output.getParent())) {
            parent = parent.resolve(component);
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(parent);
            real = real.resolve(component);
            if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) || !parent.toRealPath()
                .equals(real)) throw new IOException("Export directory outside its root");
        }
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)
            && (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS) || Files.isSameFile(output, source)))
            throw new IOException("Cannot export over the original model source");
    }

    /** The stable id identifies the model, while the cache key and content revision identify the representation. */
    record Source(String name, CatalogLocation location, ModelId id, String revision, Path file, PreviewKey key) {

        static Source find(Catalog catalog, String name) {
            var location = ServerModelManager.registeredLocation(catalog, name);
            var file = ServerModelManager.exportSource(catalog, name);
            var declarations = catalog.declarations.get(name);
            var id = ServerModelSelectors.identity(declarations);
            if (file == null || location == null || id == null) return null;
            var open = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL ? catalog.syncModels.get(name) : null;
            var key = PreviewKey.of(name, catalog.models.get(name), open);
            return key == null ? null : new Source(name, location, id, declarations.sha256, file, key);
        }

        static Source resolve(Catalog catalog, String input) throws IOException {
            var selectors = ServerModelManager.selectors(catalog);
            var result = selectors.resolve(input);
            if (result.status() != ModelSelector.Status.FOUND) throw new ModelSelector.Failure(result.status());
            if (result.modelId()
                .isIntrinsicDefault()) throw new IOException("Builtin models cannot be exported");
            var model = selectors.resolveModel(input);
            if (model == null) throw new ModelSelector.Failure(ModelSelector.Status.NOT_FOUND);
            var source = find(catalog, model.getResourcePath());
            if (source == null) throw new IOException("Builtin or unavailable source");
            return source;
        }

        static List<Source> selection(Catalog catalog, String pattern) {
            var sorted = new TreeMap<CatalogLocation, Source>();
            for (String name : catalog.models.keySet()) {
                var source = find(catalog, name);
                if (source != null) sorted.put(source.location, source);
            }
            // The upstream snapshot is keyed by model id. The legacy registry may also contain aliases.
            Set<ModelId> seen = new HashSet<>();
            return sorted.values()
                .stream()
                .filter(source -> seen.add(source.id))
                .filter(source -> pattern == null || CatalogGlob.matches(pattern, source.location.value()))
                .toList();
        }

        Opened read() throws IOException {
            final RawYsmModel raw;
            byte[] direct = null;
            if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                raw = YSMFolderDeserializer.readForExport(file);
            } else if (ZipModelFormat.isZipFile(file)) {
                try (var extracted = ZipModelFormat.materialize(file)) {
                    raw = YSMFolderDeserializer.readForExport(extracted.root());
                }
            } else if (file.getFileName()
                .toString()
                .toLowerCase(Locale.ROOT)
                .endsWith(".mxc")) {
                    int limit = 128 * 1024 * 1024;
                    if (Files.size(file) > limit) throw new IOException("MXC source exceeds 128 MiB");
                    try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                        direct = stream.readNBytes(limit + 1);
                    }
                    raw = MxcModelReader.read(direct);
                } else {
                    throw new IOException("A raw directory, archive or current MXC representation is required");
                }
            // Legacy flat directories have no separate authored id. Their canonical id covers every source.
            if (!id.toString()
                .equals(raw.properties.stableModelId)
                || revision != null && !revision.isEmpty() && !revision.equals(raw.properties.sha256))
                throw new IOException("Export source representation changed");
            raw.modelId = name;
            return new Opened(raw, direct);
        }
    }

    record Opened(RawYsmModel raw, byte[] direct) {}

    static final class Environment implements AutoCloseable {

        private final Path root;
        private final BooleanSupplier available;
        private final Supplier<Catalog> catalog;
        private final PreviewStore previews;
        private final Renderer renderer;
        private final List<Request> requests = new ArrayList<>();
        private final ExecutorService worker = Executors.newSingleThreadExecutor(action -> {
            Thread thread = new Thread(action, "YSMU model export");
            thread.setDaemon(true);
            return thread;
        });
        private volatile boolean closed;
        private Batch batch;

        Environment(Path root, BooleanSupplier available, Supplier<Catalog> catalog, PreviewStore previews,
            Renderer renderer) {
            this.root = root;
            this.available = available;
            this.catalog = catalog;
            this.previews = previews;
            this.renderer = renderer;
        }

        // ModelExportService.java:203-206,431-436,464-469. Admission is not a permit to commit in another world.
        private void requireAvailable() {
            if (closed || !available.getAsBoolean()) throw new IllegalStateException("Export environment ended");
        }

        void submit(String input, String extra, BiConsumer<Path, Throwable> feedback) throws IOException {
            requireAvailable();
            start(Source.resolve(catalog.get(), input), extra, feedback);
        }

        private void start(Source source, String extra, BiConsumer<Path, Throwable> feedback) throws IOException {
            requireAvailable();
            if (requests.size() >= 48 && requests.stream()
                .filter(r -> !r.result.isDone())
                .count() >= 48) throw new IOException("Export is BUSY");
            var request = new Request(source, extra, feedback);
            worker.execute(request);
            requests.add(request);
        }

        boolean exportAll(String pattern, Consumer<String> notice) {
            requireAvailable();
            if (batch != null) return false;
            batch = new Batch(Source.selection(catalog.get(), pattern), notice);
            return true;
        }

        void tick() {
            if (closed) return;
            retire();
            if (batch == null || batch.current != null) return;
            if (batch.next == batch.selected.size()) {
                var completed = batch;
                batch = null;
                completed.summary(false);
                return;
            }
            var item = batch.current = batch.selected.get(batch.next++);
            if (!item.equals(Source.find(catalog.get(), item.name))) {
                batch.finish("SKIPPED", "Catalog identity retired");
                return;
            }
            var running = batch;
            try {
                start(item, null, running::completed);
            } catch (IOException | RuntimeException problem) {
                running.completed(null, problem);
            }
        }

        private void retire() {
            for (var request : List.copyOf(requests)) {
                if (!request.result.isDone()) continue;
                requests.remove(request);
                request.result.whenComplete((path, problem) -> {
                    try {
                        request.feedback.accept(path, problem);
                    } catch (RuntimeException error) {
                        ysmu.LOG.warn("Export feedback failed", error);
                    }
                });
            }
        }

        @Override
        public void close() {
            synchronized (this) {
                if (closed) return;
                closed = true;
            }
            // Interrupt an outstanding preview wait before draining file workers. The integrated client's render
            // thread may itself be waiting for this server to stop.
            worker.shutdownNow();
            boolean interrupted = false;
            while (!worker.isTerminated()) {
                try {
                    worker.awaitTermination(1, TimeUnit.SECONDS);
                } catch (InterruptedException stopped) {
                    interrupted = true;
                }
            }
            for (var request : requests)
                request.result.completeExceptionally(new CancellationException("Integrated environment ended"));
            retire();
            if (batch != null) {
                batch.summary(true);
                batch = null;
            }
            if (interrupted) Thread.currentThread()
                .interrupt();
        }

        private final class Request implements Runnable {

            final Source source;
            final String extra;
            final BiConsumer<Path, Throwable> feedback;
            final CompletableFuture<Path> result = new CompletableFuture<>();

            Request(Source source, String extra, BiConsumer<Path, Throwable> feedback) {
                this.source = source;
                this.extra = extra;
                this.feedback = feedback;
            }

            private boolean active() {
                return !closed && available.getAsBoolean() && !result.isDone();
            }

            private void requireActive() {
                if (!active()) throw new CancellationException("Integrated environment ended");
            }

            private byte[] renderPreview(RawYsmModel raw) throws IOException, InterruptedException, ExecutionException {
                requireActive();
                var rendering = renderer.render(source.key, PreviewSource.project(raw), this::active);
                BufferedImage image;
                try {
                    image = rendering.get();
                } catch (InterruptedException stopped) {
                    rendering.thenAccept(BufferedImage::flush);
                    throw stopped;
                }
                try {
                    requireActive();
                    return PreviewStore.encode(image);
                } finally {
                    image.flush();
                }
            }

            @Override
            public void run() {
                try {
                    requireActive();
                    Path destination = outputPath(root, source.location);
                    var opened = source.read();
                    // ModelExportService.java:82-100. The captured source owns the preview binding.
                    var store = previews.forCatalog(source.location);
                    byte[] image = opened.raw.previewImage;
                    if (image == null) image = store.read(source.key);
                    boolean generated = image == null;
                    if (generated) image = renderPreview(opened.raw);
                    requireActive();
                    checkDestination(root, destination, source.file);
                    MxcModelExporter.CommitGate gate = replacement -> {
                        synchronized (Environment.this) {
                            requireActive();
                            checkDestination(root, destination, source.file);
                            replacement.run();
                            result.complete(destination);
                        }
                    };
                    if (opened.direct == null) MxcModelExporter.export(opened.raw, image, destination, extra, gate);
                    else MxcModelExporter.exportContainer(opened.direct, image, destination, extra, gate);
                    // ClientPreviewGenerator.java:514-521. Only cache a generated image after successful export.
                    if (generated) store.accept(source.key, image, () -> true);
                } catch (Throwable problem) {
                    if (problem instanceof InterruptedException) Thread.currentThread()
                        .interrupt();
                    result.completeExceptionally(problem);
                }
            }
        }
    }

    private static final class Batch {

        final List<Source> selected;
        final Consumer<String> notice;
        int next;
        int success;
        int failed;
        int skipped;
        Source current;

        Batch(List<Source> selected, Consumer<String> notice) {
            this.selected = selected;
            this.notice = Objects.requireNonNull(notice);
        }

        void completed(Path path, Throwable problem) {
            if (problem == null) finish("SUCCESS", path.toString());
            else finish(
                "FAILED",
                problem instanceof CancellationException ? "Integrated environment ended"
                    : ModelExportService.summary(problem));
        }

        void finish(String outcome, String reason) {
            switch (outcome) {
                case "SUCCESS" -> success++;
                case "FAILED" -> failed++;
                case "SKIPPED" -> skipped++;
                default -> throw new IllegalArgumentException(outcome);
            }
            String address = current.location.value();
            current = null;
            emit(address + ": " + outcome + " — " + reason);
        }

        void summary(boolean stopped) {
            emit(
                "Export-all: total=" + selected.size()
                    + ", success="
                    + success
                    + ", failed="
                    + failed
                    + ", skipped="
                    + skipped
                    + ", unprocessed="
                    + (selected.size() - success - failed - skipped)
                    + (stopped ? " (stopped)" : ""));
        }

        private void emit(String line) {
            try {
                notice.accept(line);
            } catch (RuntimeException error) {
                ysmu.LOG.warn("Export feedback failed", error);
            }
        }
    }
}
