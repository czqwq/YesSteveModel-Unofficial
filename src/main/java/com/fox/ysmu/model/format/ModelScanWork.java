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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

import com.fox.ysmu.Config;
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
    private static final LongAdder TREE_CAPTURES = new LongAdder();
    private static final LongAdder FALLBACK_WALKS = new LongAdder();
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
        ModelScanWork work = CURRENT.get();
        if (work == null) {
            action.run();
            return;
        }
        ScanTree previous = work.scanTree;
        work.scanTree = ScanTree.capture(root);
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

    public static long treeCaptureCount() {
        return TREE_CAPTURES.sum();
    }

    public static long fallbackWalkCount() {
        return FALLBACK_WALKS.sum();
    }

    public static void resetTreeStats() {
        TREE_CAPTURES.reset();
        FALLBACK_WALKS.reset();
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
                Thread thread = new Thread(action, "YSMU catalog scan");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            });
            long started = System.nanoTime();
            CompletionService<Task> completion = new ExecutorCompletionService<>(executor);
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
                            try {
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
     */
    public static final class ScanTree {

        private final Path root;
        private final Node rootNode;

        private ScanTree(Path root, Node rootNode) {
            this.root = root;
            this.rootNode = rootNode;
        }

        public static ScanTree capture(Path root) {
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
            TREE_CAPTURES.increment();
            ysmu.LOG.info(
                "[YSMU-SCAN] tree root={} dirs={} files={} elapsedMs={}",
                normalized,
                node.directoryCount(),
                node.fileCount(),
                (System.nanoTime() - started) / 1_000_000L);
            return new ScanTree(normalized, node);
        }

        public Path root() {
            return root;
        }

        /** 回放一次遍历；语义与 {@link Files#walkFileTree} 的 CONTINUE/SKIP_SUBTREE 相同。 */
        public void walk(SimpleFileVisitor<Path> visitor) throws IOException {
            walkNode(rootNode, visitor);
        }

        /** 当前树里某个目录下的所有普通文件；目录不在树里时返回 {@code null}。 */
        public List<Path> regularFilesUnder(Path directory) {
            if (directory == null) {
                return null;
            }
            Path normalized = directory.toAbsolutePath()
                .normalize();
            Node node = find(rootNode, normalized);
            if (node == null) {
                node = find(rootNode, directory);
            }
            if (node == null || !node.attributes.isDirectory()) {
                return null;
            }
            List<Path> files = new ArrayList<>();
            collectFiles(node, files);
            return files;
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
                BasicFileAttributes attributes = Files.readAttributes(
                    path,
                    BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
                List<Node> children = new ArrayList<>();
                if (attributes.isDirectory()) {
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
                }
                return new Node(path, attributes, children);
            } catch (IOException | RuntimeException unreadable) {
                ysmu.LOG.warn("Failed to snapshot scan entry {}; skipping it", path, unreadable);
                return null;
            }
        }

        private static Node find(Node node, Path target) {
            if (node.path.equals(target)) {
                return node;
            }
            for (Node child : node.children) {
                Node found = find(child, target);
                if (found != null) return found;
            }
            return null;
        }

        private static void collectFiles(Node node, List<Path> files) {
            if (node.attributes.isRegularFile()) {
                files.add(node.path);
            }
            for (Node child : node.children) {
                collectFiles(child, files);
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

            private long directoryCount() {
                long count = attributes.isDirectory() ? 1 : 0;
                for (Node child : children) count += child.directoryCount();
                return count;
            }

            private long fileCount() {
                long count = attributes.isRegularFile() ? 1 : 0;
                for (Node child : children) count += child.fileCount();
                return count;
            }
        }
    }

    private static void run(Task task) {
        long started = System.nanoTime();
        try {
            task.action()
                .run();
        } catch (Exception | LinkageError failure) {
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
