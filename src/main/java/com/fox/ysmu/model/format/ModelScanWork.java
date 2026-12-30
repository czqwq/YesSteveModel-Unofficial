package com.fox.ysmu.model.format;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

import com.fox.ysmu.Config;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.ysmu;

/**
 * Discover first, then process with bounded workers. Upstream ReloadableModelCatalog.java:347-355,433-458.
 * Scanner completion tasks are barriers: modern registration must precede this port's legacy fallback.
 * Static scanners need a worker-local collector on 1.7.10; without one their public entry points still run directly.
 */
public final class ModelScanWork {

    public record Counts(int processed, int total, int reused) {}

    private record Task(Path source, Runnable action) {}

    private static final ThreadLocal<ModelScanWork> CURRENT = new ThreadLocal<>();
    // ReloadableModelCatalog.java:437-452. Workers belong to one scan. Reuse scratch only for
    // synchronous fingerprint / cache reads, never publish its contents with a model.
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final ThreadLocal<byte[]> READ_BUFFER = new ThreadLocal<>();

    static byte[] readBuffer() {
        byte[] buffer = READ_BUFFER.get();
        return buffer != null ? buffer : new byte[BUFFER_SIZE];
    }

    private static final LongAdder TREE_CAPTURES = new LongAdder();
    private static final LongAdder FALLBACK_WALKS = new LongAdder();
    /** 快照回答了多少次"是不是普通文件"（零系统调用）；见 {@link #isRegularFile(Path)}。 */
    private static final LongAdder SNAPSHOT_ANSWERS = new LongAdder();
    /** 快照回答不了、退回 {@link Files#isRegularFile} 的次数（符号链接节点或不在快照里的路径）。 */
    private static final LongAdder FILESYSTEM_PROBES = new LongAdder();
    private final List<Task> tasks = new ArrayList<>();
    private final Map<Path, Integer> remaining = new HashMap<>();
    private final Set<Path> reused;
    private Path currentSource;
    private boolean discovering = true;
    private ScanTree scanTree;

    private ModelScanWork() {
        this(ConcurrentHashMap.newKeySet());
    }

    private ModelScanWork(Set<Path> reused) {
        this.reused = reused;
    }

    /**
     * 评审 13：一个扫描根只遍历一次目录树，供 Pack/OpenYSM/ZIP/legacy 五个发现器共享。
     * 直接调用公开扫描器（没有 ModelScanWork 上下文）时仍回退到原来的 {@link Files#walkFileTree}。
     */
    public static void withScanTree(Path root, Runnable action) {
        withScanTree(root, null, action);
    }

    /**
     * CatalogReconciler.java:95-119 uses the same inventory for built-in coverage and discovery.
     * Other roots are discovered in between. Reuse only the current reload's matching, unchanged
     * tree. The independent pre-publication check in ModelIndexCache remains mandatory.
     */
    public static void withScanTree(Path root, ScanTree verified, Runnable action) {
        ModelScanWork work = CURRENT.get();
        if (work == null) {
            action.run();
            return;
        }
        ScanTree previous = work.scanTree;
        work.scanTree = verified != null && verified.root.equals(ScanTree.normalize(root)) && verified.stillCurrent()
            ? verified
            : ScanTree.capture(root);
        ModelIndexCache.observe(work.scanTree);
        try {
            action.run();
        } finally {
            work.scanTree = previous;
        }
    }

    /** 当前发现线程是否已经为本根捕获了目录树；没有时返回 {@code null}。 */
    public static ScanTree currentScanTree() {
        ModelScanWork work = CURRENT.get();
        return work == null ? null : work.scanTree;
    }

    /** 五个扫描器的统一入口：有捕获树就回放，没有就保持旧的 {@link Files#walkFileTree} 行为。 */
    public static void walkTree(Path root, SimpleFileVisitor<Path> visitor) throws IOException {
        ScanTree tree = scanTreeFor(root);
        if (tree == null) {
            FALLBACK_WALKS.increment();
            Files.walkFileTree(root, visitor);
            return;
        }
        tree.walk(visitor);
    }

    private static ScanTree scanTreeFor(Path root) {
        ScanTree tree = currentScanTree();
        if (tree == null || root == null) {
            return null;
        }
        Path normalized = root.toAbsolutePath()
            .normalize();
        return tree.root()
            .equals(normalized) ? tree : null;
    }

    /**
     * 扫描器用的"这是不是普通文件"：当前扫描根的快照能回答就直接用（零系统调用）；快照没有这个节点、或该节点是
     * 符号链接时回退到 {@link Files#isRegularFile}。
     * <p>
     * 符号链接这一支是<b>语义</b>，不是保守做法：快照按 {@code NOFOLLOW_LINKS} 捕获，而旧扫描器的每一次判定都走
     * {@code Files.isRegularFile} / {@code File.isFile()}——它们跟随链接。所以链接节点必须交回文件系统，否则
     * 一个链接成 {@code ysm.json} 的目录会从模型列表里消失。
     * </p>
     */
    public static boolean isRegularFile(Path path) {
        ScanTree tree = currentScanTree();
        if (tree != null) {
            Boolean answer = tree.isRegularFile(path);
            if (answer != null) {
                SNAPSHOT_ANSWERS.increment();
                return answer;
            }
        }
        FILESYSTEM_PROBES.increment();
        return Files.isRegularFile(path);
    }

    /**
     * 回放 {@link SimpleFileVisitor} 时的同一判定：{@code attributes} 是本次遍历已经读到的属性（同样是 NOFOLLOW）。
     * 链接节点仍然回退到跟随链接的旧判定。
     */
    public static boolean isRegularFile(Path path, BasicFileAttributes attributes) {
        if (attributes == null) {
            return Files.isRegularFile(path);
        }
        if (attributes.isSymbolicLink()) {
            return Files.isRegularFile(path);
        }
        return attributes.isRegularFile();
    }

    /**
     * 包根的判定点（文件名仍由 {@link ServerModelManager#PACK_INFO_FILE_NAME} 定义）。放在这里是为了让三个扫描器
     * 共用<b>一份</b>实现，并且有快照时由快照回答；{@link ServerModelManager#isPackRoot(Path)} 委托到它，
     * 所以扫描路径与非扫描路径不会分叉。
     */
    public static boolean isPackRoot(Path dir) {
        return dir != null && isRegularFile(dir.resolve(ServerModelManager.PACK_INFO_FILE_NAME));
    }

    public static long treeCaptureCount() {
        return TREE_CAPTURES.sum();
    }

    public static long fallbackWalkCount() {
        return FALLBACK_WALKS.sum();
    }

    /** 快照直接回答的目录探测次数（评审 17 的可观测指标）。 */
    public static long snapshotAnswerCount() {
        return SNAPSHOT_ANSWERS.sum();
    }

    /** 快照回答不了、退回文件系统的探测次数；正常扫描只应包含符号链接节点。 */
    public static long filesystemProbeCount() {
        return FILESYSTEM_PROBES.sum();
    }

    public static void resetTreeStats() {
        TREE_CAPTURES.reset();
        FALLBACK_WALKS.reset();
        SNAPSHOT_ANSWERS.reset();
        FILESYSTEM_PROBES.reset();
    }

    public static void submit(Path source, Runnable action) {
        ModelScanWork work = CURRENT.get();
        if (work == null || !work.discovering) {
            action.run();
            return;
        }
        Path key = source == null ? null
            : source.toAbsolutePath()
                .normalize();
        work.tasks.add(new Task(key, action));
        if (key != null) work.remaining.merge(key, 1, Integer::sum);
    }

    public static void reused() {
        ModelScanWork work = CURRENT.get();
        if (work != null && work.currentSource != null) work.reused.add(work.currentSource);
    }

    public static void execute(Runnable discover, Consumer<Counts> observer) {
        if (CURRENT.get() != null) throw new IllegalStateException("Nested model discovery");
        ModelScanWork work = new ModelScanWork();
        CURRENT.set(work);
        try {
            discover.run();
            work.discovering = false;
            int total = work.remaining.size();
            int processed = 0;
            observer.accept(new Counts(0, total, 0));
            int cpuWorkers = Math.max(
                2,
                Math.min(
                    8,
                    Runtime.getRuntime()
                        .availableProcessors() * 3
                        / 4));
            // Legacy JSON export is specific to this port. Limit concurrent decoded graphs on small heaps.
            int memoryWorkers = (int) Math.max(
                1,
                Runtime.getRuntime()
                    .maxMemory() / (512L * 1024 * 1024));
            int workerCount = Math.min(Config.MODEL_SCAN_WORKERS, Math.min(cpuWorkers, memoryWorkers));
            ExecutorService executor = Executors.newFixedThreadPool(workerCount, action -> {
                Thread thread = new Thread(() -> {
                    READ_BUFFER.set(new byte[BUFFER_SIZE]);
                    try {
                        action.run();
                    } finally {
                        READ_BUFFER.remove();
                    }
                }, "YSMU catalog scan");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            });
            long started = System.nanoTime();
            CompletionService<Task> completion = new ExecutorCompletionService<>(executor);
            var origin = StorageTrace.capture();
            try {
                for (int begin = 0; begin < work.tasks.size();) {
                    Task first = work.tasks.get(begin);
                    if (first.source() == null) {
                        run(first);
                        begin++;
                        continue;
                    }
                    int end = begin;
                    int count = 0;
                    while (end < work.tasks.size() && work.tasks.get(end)
                        .source() != null) {
                        Task task = work.tasks.get(end++);
                        Runnable wrapped = ServerModelManager.modelScanWorker(() -> {
                            ModelScanWork child = new ModelScanWork(work.reused);
                            child.discovering = false;
                            child.currentSource = task.source();
                            CURRENT.set(child);
                            try (var binding = StorageTrace.bind(origin)) {
                                run(task);
                            } finally {
                                CURRENT.remove();
                            }
                        });
                        completion.submit(wrapped, task);
                        count++;
                    }
                    // 评审 13：按完成顺序报告进度。任务仍先全部提交，组屏障仍等整组结束；只是慢包不再挡住
                    // 已完成的快包进度反馈。
                    for (int i = 0; i < count; i++) {
                        Task task = awaitNext(completion);
                        if (work.remaining.merge(task.source(), -1, Integer::sum) == 0) processed++;
                        observer.accept(new Counts(processed, total, work.reused.size()));
                    }
                    begin = end;
                }
            } finally {
                executor.shutdown();
                boolean interrupted = false;
                while (!executor.isTerminated()) {
                    try {
                        executor.awaitTermination(1, TimeUnit.SECONDS);
                    } catch (InterruptedException failure) {
                        interrupted = true;
                    }
                }
                if (interrupted) Thread.currentThread()
                    .interrupt();
            }
            ysmu.LOG.info(
                "[YSMU-SCAN] sources={} workers={} reused={} elapsedMs={}",
                total,
                workerCount,
                work.reused.size(),
                (System.nanoTime() - started) / 1_000_000L);
        } finally {
            CURRENT.remove();
        }
    }

    /**
     * 一次目录遍历的不可变快照。节点按文件系统目录项排序，回放时仍走
     * {@link SimpleFileVisitor#preVisitDirectory} / {@link SimpleFileVisitor#visitFile} / {@code postVisitDirectory}，
     * 因此每个扫描器原来的 SKIP_SUBTREE 与包根/嵌套目录裁决逻辑保持不变。
     *
     * <p>
     * 捕获时同时建一张按<b>规范化绝对路径</b>索引的节点表：扫描器问"这个目录里有没有 {@code ysm.json}"这类问题时
     * 不再每次 {@code stat}，也不用从根递归 {@code find}。属性仍然是捕获那一刻的
     * {@link BasicFileAttributes}（{@code NOFOLLOW_LINKS}）——{@link #isRegularFile(Path)} 对符号链接节点返回
     * {@code null}，调用方据此回退到跟随链接的文件系统判定，见 {@link ModelScanWork#isRegularFile(Path)}。
     * </p>
     */
    public static final class ScanTree {

        private final Path root;
        private final Node rootNode;
        private final Map<Path, Node> index;

        private ScanTree(Path root, Node rootNode, Map<Path, Node> index) {
            this.root = root;
            this.rootNode = rootNode;
            this.index = index;
        }

        public static ScanTree capture(Path root) {
            // ModelSourceDiscovery.java:43-51. An optional root removed after startup is a
            // complete empty inventory. Inaccessible roots still cannot authorize a prune.
            if (ServerModelManager.isGlobalRoot(root) && Files.notExists(root, LinkOption.NOFOLLOW_LINKS))
                return new ScanTree(
                    root.toAbsolutePath()
                        .normalize(),
                    null,
                    Map.of());
            if (root == null || !Files.isDirectory(root)) {
                return null;
            }
            long started = System.nanoTime();
            Path normalized = root.toAbsolutePath()
                .normalize();
            Node node = captureNode(root);
            if (node == null) {
                return null;
            }
            // SourceStamp.java:28-52 collects the observation and its counts together. Keep the
            // 1.7 shared tree's log totals in its index pass, excluding skipped subtrees.
            ScanIndex index = new ScanIndex();
            index.add(node);
            TREE_CAPTURES.increment();
            ysmu.LOG.info(
                "[YSMU-SCAN] tree root={} dirs={} files={} elapsedMs={}",
                normalized,
                index.directories,
                index.files,
                (System.nanoTime() - started) / 1_000_000L);
            return new ScanTree(normalized, node, index.nodes);
        }

        public Path root() {
            return root;
        }

        /**
         * CatalogReconciler.java:188-201 and SourceStamp.java:18-84,110-120. Recheck the discovery snapshot
         * before replacing an index scope. The 1.7 scanners also discover flat packs, so verify their shared
         * tree, including additions, and ignore directory mtimes as on Windows upstream.
         */
        boolean stillCurrent() {
            try {
                if (rootNode == null) return Files.notExists(root, LinkOption.NOFOLLOW_LINKS);
                var visitor = new SimpleFileVisitor<Path>() {

                    int count;

                    @Override
                    public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                        throws IOException {
                        return check(directory, attributes);
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                        return check(file, attributes);
                    }

                    private FileVisitResult check(Path path, BasicFileAttributes current) throws IOException {
                        Node original = nodeOf(path);
                        var old = original == null ? null : original.attributes;
                        // Windows directory enumeration can omit an otherwise available file key.
                        if (old != null && old.fileKey() != null && current.fileKey() == null)
                            current = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (Thread.currentThread()
                            .isInterrupted() || old == null
                            || !original.path.getFileName()
                                .toString()
                                .equals(
                                    path.getFileName()
                                        .toString())
                            || current.isSymbolicLink()
                            || current.isOther()
                            || old.isDirectory() != current.isDirectory()
                            || old.isRegularFile() != current.isRegularFile()
                            || !Objects.equals(old.fileKey(), current.fileKey())
                            || current.isRegularFile() && (old.size() != current.size() || old.lastModifiedTime()
                                .toMillis()
                                != current.lastModifiedTime()
                                    .toMillis())) {
                            count = -1;
                            return FileVisitResult.TERMINATE;
                        }
                        count++;
                        return FileVisitResult.CONTINUE;
                    }
                };
                Files.walkFileTree(root, visitor);
                return visitor.count == index.size();
            } catch (IOException | SecurityException inaccessible) {
                ysmu.LOG.warn("Cannot confirm model inventory for {}", root, inaccessible);
                return false;
            }
        }

        /** 回放一次遍历；语义与 {@link Files#walkFileTree} 的 CONTINUE/SKIP_SUBTREE 相同。 */
        public void walk(SimpleFileVisitor<Path> visitor) throws IOException {
            if (rootNode != null) walkNode(rootNode, visitor);
        }

        /** 该路径在快照里的属性；不在快照里返回 {@code null}。链接节点返回的是链接<b>自身</b>的属性。 */
        public BasicFileAttributes attributesOf(Path path) {
            Node node = nodeOf(path);
            return node == null ? null : node.attributes;
        }

        /**
         * 该目录在快照里是否有名为 {@code name} 的直接子项：{@code TRUE/FALSE} 来自快照，{@code null} 表示快照
         * 回答不了（目录不在快照里，或目录本身是符号链接）。子项按文件名排序，所以这里是一次二分查找。
         */
        public Boolean hasChild(Path directory, String name) {
            Node node = nodeOf(directory);
            if (node == null || name == null) {
                return null;
            }
            if (node.attributes.isSymbolicLink()) {
                return null;
            }
            if (!node.attributes.isDirectory()) {
                return Boolean.FALSE;
            }
            return node.child(name) != null;
        }

        /**
         * 快照回答"这个路径是不是普通文件"：{@code TRUE/FALSE} 来自捕获的属性，{@code null} 表示必须回退——
         * 路径不在快照里（ZIP 暂存目录等），或节点是符号链接（旧调用方跟随链接）。
         * <p>
         * 父目录在快照里而子项不在时，答案是确定的 {@link Boolean#FALSE}：捕获只在条目不可读时才丢节点，而那种条目
         * 的 {@code Files.isRegularFile} 也只会返回 {@code false}。
         * </p>
         */
        public Boolean isRegularFile(Path path) {
            if (path == null) {
                return null;
            }
            Path normalized = normalize(path);
            Node node = index.get(normalized);
            if (node != null) {
                if (node.attributes.isSymbolicLink()) {
                    return null;
                }
                return node.attributes.isRegularFile();
            }
            Node parent = index.get(normalized.getParent());
            if (parent != null && parent.attributes.isDirectory()) {
                return Boolean.FALSE;
            }
            return null;
        }

        /**
         * 当前树里某个目录下的直接普通文件；目录不在树里时返回 {@code null}。
         * 与 {@code FileUtils.listFiles(dir, ..., null)} 的非递归语义一致，不能在这里递归，
         * 否则包根/父目录会被误判成模型。链接到普通文件的节点也算（{@code File.isFile()} 跟随链接）。
         */
        public List<Path> regularFilesUnder(Path directory) {
            Node node = nodeOf(directory);
            if (node == null || !node.attributes.isDirectory()) {
                return null;
            }
            List<Path> files = new ArrayList<>();
            for (Node child : node.children) {
                if (isRegularFileNode(child)) {
                    files.add(child.path);
                }
            }
            return files;
        }

        /**
         * 该目录子树里的所有普通文件（递归，不跟随链接目录）；目录不在树里时返回 {@code null}。
         * 单次遍历，取代"每个模型目录再 {@code Files.walk} 一次"。
         */
        public List<Path> regularFilesRecursively(Path directory) {
            Node node = nodeOf(directory);
            if (node == null || !node.attributes.isDirectory()) {
                return null;
            }
            List<Path> files = new ArrayList<>();
            collectRegularFiles(node, files);
            return files;
        }

        private Node nodeOf(Path path) {
            return path == null ? null : index.get(normalize(path));
        }

        private static Path normalize(Path path) {
            return path.toAbsolutePath()
                .normalize();
        }

        private static final class ScanIndex {

            private final Map<Path, Node> nodes = new HashMap<>();
            private long directories;
            private long files;

            private void add(Node node) {
                nodes.put(normalize(node.path), node);
                if (node.attributes.isDirectory()) directories++;
                if (node.attributes.isRegularFile()) files++;
                for (Node child : node.children) add(child);
            }
        }

        private static boolean isRegularFileNode(Node node) {
            if (node.attributes.isRegularFile()) {
                return true;
            }
            return node.attributes.isSymbolicLink() && Files.isRegularFile(node.path);
        }

        private static void collectRegularFiles(Node node, List<Path> files) {
            for (Node child : node.children) {
                if (isRegularFileNode(child)) {
                    files.add(child.path);
                } else if (child.attributes.isDirectory()) {
                    collectRegularFiles(child, files);
                }
            }
        }

        private static FileVisitResult walkNode(Node node, SimpleFileVisitor<Path> visitor) throws IOException {
            if (node.attributes.isDirectory()) {
                FileVisitResult result = visitor.preVisitDirectory(node.path, node.attributes);
                if (result == FileVisitResult.SKIP_SUBTREE || result == FileVisitResult.TERMINATE) {
                    return result;
                }
                for (Node child : node.children) {
                    if (walkNode(child, visitor) == FileVisitResult.TERMINATE) {
                        return FileVisitResult.TERMINATE;
                    }
                }
                return visitor.postVisitDirectory(node.path, null);
            }
            return visitor.visitFile(node.path, node.attributes);
        }

        private static Node captureNode(Path path) {
            try {
                BasicFileAttributes attributes = Files
                    .readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                List<Node> children;
                if (attributes.isDirectory()) {
                    children = new ArrayList<>();
                    try (DirectoryStream<Path> stream = Files.newDirectoryStream(path)) {
                        for (Path child : stream) {
                            Node node = captureNode(child);
                            if (node != null) children.add(node);
                        }
                    }
                    children.sort(
                        Comparator.comparing(
                            node -> node.path.getFileName()
                                .toString()));
                } else {
                    children = List.of();
                }
                return new Node(path, attributes, children);
            } catch (IOException | RuntimeException unreadable) {
                ServerModelManager.scanFailure(path, unreadable);
                ysmu.LOG.warn("Failed to snapshot scan entry {}; skipping it", path, unreadable);
                return null;
            }
        }

        private static final class Node {

            private final Path path;
            private final BasicFileAttributes attributes;
            private final List<Node> children;

            private Node(Path path, BasicFileAttributes attributes, List<Node> children) {
                this.path = path;
                this.attributes = attributes;
                this.children = children;
            }

            /** 直接子项按文件名排序（见 {@code captureNode}），所以按名字查是一次二分。 */
            private Node child(String name) {
                int low = 0;
                int high = children.size() - 1;
                while (low <= high) {
                    int middle = (low + high) >>> 1;
                    int comparison = children.get(middle).path.getFileName()
                        .toString()
                        .compareTo(name);
                    if (comparison < 0) {
                        low = middle + 1;
                    } else if (comparison > 0) {
                        high = middle - 1;
                    } else {
                        return children.get(middle);
                    }
                }
                return null;
            }
        }
    }

    private static void run(Task task) {
        long started = System.nanoTime();
        try {
            task.action()
                .run();
        } catch (Exception | LinkageError failure) {
            ServerModelManager.scanFailure(task.source(), failure);
            ysmu.LOG.warn("Failed to process model source {}; continuing scan", task.source(), failure);
        } finally {
            long millis = (System.nanoTime() - started) / 1_000_000L;
            if (task.source() != null && millis >= 1000)
                ysmu.LOG.info("[YSMU-SCAN] source={} elapsedMs={}", task.source(), millis);
        }
    }

    private static Task awaitNext(CompletionService<Task> completion) {
        try {
            Future<Task> task = completion.take();
            return task.get();
        } catch (InterruptedException failure) {
            Thread.currentThread()
                .interrupt();
            throw new IllegalStateException("Interrupted model scan", failure);
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Error error) throw error;
            throw new IllegalStateException("Model scan worker failed", failure.getCause());
        }
    }
}
