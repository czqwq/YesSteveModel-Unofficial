package com.fox.ysmu.model;

import java.io.File;
import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import javax.annotation.Nullable;

import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.WorldServer;

import org.apache.commons.io.FileUtils;

import com.fox.ysmu.Config;
import com.fox.ysmu.Tags;
import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.model.ReloadProgress.Mode;
import com.fox.ysmu.model.ReloadProgress.Phase;
import com.fox.ysmu.model.catalog.CatalogAccess;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.CatalogRootKind;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelScanReport;
import com.fox.ysmu.model.catalog.ServerModelSelectors;
import com.fox.ysmu.model.format.BuiltinModelIndex;
import com.fox.ysmu.model.format.FolderFormat;
import com.fox.ysmu.model.format.LoadingPerf;
import com.fox.ysmu.model.format.ModelCacheWriter;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.format.ModelScanWork;
import com.fox.ysmu.model.format.OpenYsmFormat;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.PackFormat;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.ServerPackData;
import com.fox.ysmu.model.format.YsmFormat;
import com.fox.ysmu.model.format.ZipModelFormat;
import com.fox.ysmu.model.storage.CacheMaintenance;
import com.fox.ysmu.model.storage.PlayerPreferences;
import com.fox.ysmu.nativebridge.AssetDirectoryProbe;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.RequestSyncModel;
import com.fox.ysmu.network.message.S2CReloadProgress;
import com.fox.ysmu.network.message.S2CVersionCheck17;
import com.fox.ysmu.network.message.SetModelAndTexture;
import com.fox.ysmu.network.message.SyncModelInfo;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.GetJarResources;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import cpw.mods.fml.common.network.simpleimpl.IMessage;

public final class ServerModelManager {

    /**
     * 配置相关文件夹
     */
    public static final Path FOLDER = Path.of("config", ysmu.MODID);

    /**
     * 自定义模型所放置的文件夹
     */
    public static final Path CUSTOM = FOLDER.resolve("custom");

    @Nullable
    private static volatile Path globalModels;

    /** ModelRuntime.java:65-85. Set before the first scan in CommonProxy.preInit, fixed for the process. */
    public static AssetDirectoryProbe.GlobalRoots initializeModelRoots(Path game, Map<String, String> environment) {
        var roots = AssetDirectoryProbe.globalRoots(game, environment);
        globalModels = roots.modelsRoot();
        // AssetPaths.preferencesRoot():103-107. Both model discovery and the SQLite preference database use the
        // same accepted global layout; unavailable global storage keeps the established per-instance fallback.
        PlayerPreferences.configureGlobalRoot(roots.preferencesGuard());
        return roots;
    }

    /** AssetPaths.java:95-97. Keep the 1.7 instance directory as the local fallback. */
    public static Path defaultModelsRoot() {
        Path global = globalModels;
        return global == null ? CUSTOM : global;
    }

    public static boolean isGlobalRoot(@Nullable Path root) {
        Path global = globalModels;
        return global != null && root != null
            && global.equals(
                root.toAbsolutePath()
                    .normalize());
    }

    /**
     * 内置模型的运行时落点：jar 内 {@code assets/ysmu/builtin/} 的整棵树在每次 reload 时先清空本目录、再解压到这里，
     * 随后作为与 {@link #CUSTOM} 并列的扫描根被扫描。名字与值和 SOURCE 的
     * {@code ServerModelManager.BUILT}（{@code config/ysmu/builtin}）一致。
     */
    public static final Path BUILT = FOLDER.resolve("builtin");

    /**
     * 受授权保护的模型扫描根：{@code config/ysmu/auth}。它的 {@link CatalogRootKind#accessPolicy()} 是
     * {@link com.fox.ysmu.model.catalog.AccessPolicy#SESSION_AUTHORIZED}，所以这里发现的每个模型都是
     * {@link CatalogAccess#AUTHORIZED}——只有被 {@code /ysm auth} 授权过的玩家才能选用它。
     *
     * <p>
     * <b>上游依据。</b>{@code model/catalog/source/CatalogRootKind.java:7} 的
     * {@code AUTH("auth", AccessPolicy.SESSION_AUTHORIZED)} 与
     * {@code model/catalog/source/ModelCatalogSources.reloadableSources():29-33} 把它作为与 {@code custom} 并列的
     * 可重扫来源；{@code AssetPaths.authModelsRoot():100-107} 的落点是 {@code <game-dir>/ysm/auth}。本仓所有模型根
     * 都在 {@code config/ysmu} 下（{@link #CUSTOM} 与 {@link #BUILT} 已经如此），所以这里用同一套前缀。
     * </p>
     *
     * <p>
     * <b>默认是空的，因此升级后的服务器什么都不受限。</b>这正是上游的形态：它没有"启用授权"的开关，受限集合
     * 就是 auth 根里的内容；空根 = 无限制。
     * </p>
     */
    public static final Path AUTH = FOLDER.resolve("auth");
    public static final Path EXPORT = FOLDER.resolve("export");

    /**
     * 生成缓存文件的文件夹
     */
    public static final Path CACHE = FOLDER.resolve("cache");
    public static final Path CACHE_SERVER_INDEX_FILE = CACHE.resolve("server_index");
    public static final Path CACHE_SERVER = CACHE.resolve("server");
    /**
     * 存储密码的文件
     */
    public static final Path PASSWORD_FILE = CACHE_SERVER.resolve("PASSWORD");
    public static final Path CACHE_CLIENT = CACHE.resolve("client");
    /**
     * 模型内部 ID -> 模型额外信息缓存
     * 非安全磁盘名称会先编码为内部 ID，再写入此缓存。
     * 可以方便的通过此缓存，来判断客户端发来的 MD5 在不在服务端
     * 从而将服务器文件发送给玩家
     * 还可以获取其他服务端模型信息
     *
     * 只读视图：后台扫描使用独立候选目录，主线程一次发布后才对消费者可见。
     * entrySet 的一次迭代持有原目录，重载不会把正在发送的索引变成半成品。
     */
    public static final Map<String, ServerModelInfo> CACHE_NAME_INFO = catalogView(catalog -> catalog.models);
    public static final Map<String, OpenYsmSyncInfo> OPEN_YSM_SYNC_INFO = catalogView(catalog -> catalog.syncModels);
    /**
     * 服务端保存的模型设置声明快照（phase78），键与 {@link #CACHE_NAME_INFO} 相同（内部 id）。
     * <p>
     * 上游服务端手里有每个模型的已验证 {@code Settings}，于是能在转发 config 动作前回答"这个 button/form/label 是否
     * 由该模型声明"（{@code network/forge/ControlHandler.java:216-226,277-293}），roaming 上报也能用
     * {@code roamingHash} 校验 modelKey（{@code network/forge/PlayerStateHandler.java:271-286}）。1.7.10 没有那层
     * upstream's validated model view，所以扫描器把模型自身声明的同一份内容（{@link ConfigDeclarations}
     * 快照）随 {@link #registerModel} 交进来。它由 {@link WheelDeclarations} 重建，不作为独立磁盘
     * 格式，只随 {@code ModelIndexCache} 持久化。
     * <p>
     * 声明与模型表属于同一个候选目录，一起发布；内容只在赢家登记时写入（同名冲突仍由 {@link #claim} 裁决）。
     */
    public static final Map<String, ConfigDeclarations> CONFIG_DECLARATIONS = catalogView(
        catalog -> catalog.declarations);
    /**
     * 包根（含 {@code ysm-pack.json} 的目录）的清单与封面，键是带尾斜杠的层级（例如 {@code wine_fox/}）。
     * 它让客户端的文件夹格子能显示包自己的名字、描述和封面，而不是目录名 + 通用图标；和
     * {@link #CACHE_NAME_INFO} 一样是候选目录的只读视图，随目录一起发布。
     */
    public static final Map<String, ServerPackData> PACKS = catalogView(catalog -> catalog.packs);

    /**
     * A reload builds its own candidate while all other threads retain the published catalog.
     * Upstream: ReloadableModelCatalog.java:66-68,180-199,255-278. The thread-local only carries the
     * scanner's candidate through the port's static scanner entry points; it is removed even on failure.
     */
    private static volatile Catalog publishedCatalog = new Catalog();
    private static final ThreadLocal<Catalog> BUILDING = new ThreadLocal<>();
    private static volatile ReloadSession reloadSession;
    private static ReloadProgress sentProgress;

    private static final class ReloadSession {

        final long started = System.nanoTime();
        final boolean allowIndexRestore;
        volatile ReloadProgress progress;

        ReloadDiagnostics diagnostics;

        ReloadSession(Mode mode, boolean allowIndexRestore) {
            this.allowIndexRestore = allowIndexRestore;
            progress = new ReloadProgress(mode, Phase.VALIDATING, 0, -1, 0, 0, 0);
        }

        synchronized void update(Phase phase, int processed, int total, int reused, int loaded) {
            if (!progress.active()) return;
            progress = new ReloadProgress(
                progress.mode(),
                phase,
                processed,
                total,
                reused,
                loaded,
                (System.nanoTime() - started) / 1_000_000L);
        }

        void finish(Phase phase, int loaded) {
            ReloadProgress previous = progress;
            update(phase, previous.processed(), previous.total(), previous.reused(), loaded);
        }
    }

    private static final CatalogReload<Catalog> RELOAD = new CatalogReload<>(Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "YSMU catalog reload");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    }), DeferredWork::server);

    static final class Catalog {

        final Map<String, ServerModelInfo> models = new ConcurrentHashMap<>();
        final Map<String, OpenYsmSyncInfo> syncModels = new ConcurrentHashMap<>();
        final Map<String, ConfigDeclarations> declarations = new ConcurrentHashMap<>();
        final Map<String, ServerPackData> packs = new ConcurrentHashMap<>();
        final Map<String, RegisteredSource> modelSources = new ConcurrentHashMap<>();
        final Map<String, RegisteredSource> packSources = new ConcurrentHashMap<>();
        final AtomicInteger modelConflicts = new AtomicInteger();
        final AtomicInteger packConflicts = new AtomicInteger();
        @Nullable
        Config.ModelAccess access;
        boolean indexPublished;
        @Nullable
        ModelIndexCache.GlobalPublication globalPublication;
        boolean confirmsAbsence;
        @Nullable
        volatile ServerModelSelectors publishedSelectors;
        ModelScanReport.Builder scan;
        ModelScanReport report = ModelScanReport.empty();
        long loadTimeMillis;
        ReloadSession session;
    }

    /** Opaque lifetime of the published catalog. A new publication retires queued resource transfers. */
    public static Object catalogIdentity() {
        return publishedCatalog;
    }

    /** CatalogSnapshot.java:89-102. An empty complete scan differs from an unobserved catalog. */
    public static boolean confirmsAbsence() {
        return publishedCatalog.confirmsAbsence;
    }

    private static volatile Runnable localCatalogListener;

    /** 1.7.10 shares the catalog between the client and the integrated server. The client owns its refresh. */
    public static void setLocalCatalogListener(Runnable listener) {
        localCatalogListener = listener;
    }

    static Catalog previewCatalog() {
        return publishedCatalog;
    }

    private static Catalog catalog() {
        Catalog candidate = BUILDING.get();
        return candidate == null ? publishedCatalog : candidate;
    }

    /** The published local disk catalog is not replaced when a remote server sends its model list. */
    public static ModelScanReport lastReport() {
        return publishedCatalog.report;
    }

    public static void scanFailure(Path root, Path source, Throwable failure) {
        Catalog candidate = BUILDING.get();
        if (candidate == null) return;
        candidate.scan.failure(rootKindOf(root), relativePathOf(root, source), failure);
    }

    /** Unhandled worker failures still identify the actual scan root without revealing arbitrary absolute paths. */
    public static void scanFailure(Path source, Throwable failure) {
        if (source == null || BUILDING.get() == null) return;
        var normalized = source.toAbsolutePath()
            .normalize();
        Path global = globalModels;
        if (global != null && normalized.startsWith(global)) {
            scanFailure(global, source, failure);
            return;
        }
        for (Path root : List.of(CUSTOM, AUTH, BUILT)) {
            if (normalized.startsWith(
                root.toAbsolutePath()
                    .normalize())) {
                scanFailure(root, source, failure);
                return;
            }
        }
        scanFailure(source, source, failure);
    }

    public static void scanWarning(Path root, Path source, ModelScanReport.Diagnostic diagnostic) {
        Catalog candidate = BUILDING.get();
        if (candidate == null) return;
        candidate.scan.warning(rootKindOf(root), relativePathOf(root, source), diagnostic);
    }

    /** Propagate the candidate into bounded catalog workers; never publish a partial worker result. */
    public static Runnable modelScanWorker(Runnable action) {
        Catalog candidate = BUILDING.get();
        return () -> {
            if (BUILDING.get() != null) throw new IllegalStateException("Nested model catalog worker");
            if (candidate != null) BUILDING.set(candidate);
            long started = System.nanoTime();
            ScanPhases.TaskScope task = null;
            try {
                task = SCAN_PHASES.beginTask();
                action.run();
            } finally {
                // Drop the candidate view first, exactly as before instrumentation; the measurement must not be able
                // to keep a worker in a half-set BUILDING state if it fails.
                BUILDING.remove();
                SCAN_PHASES.endTask(task, System.nanoTime() - started);
            }
        };
    }

    /** Stable public field identities, with an entire iteration pinned to one catalog generation. */
    private static <V> Map<String, V> catalogView(Function<Catalog, Map<String, V>> select) {
        return new AbstractMap<>() {

            @Override
            public Set<Entry<String, V>> entrySet() {
                return Collections.unmodifiableMap(select.apply(catalog()))
                    .entrySet();
            }

            @Override
            public V get(Object key) {
                return select.apply(catalog())
                    .get(key);
            }

            @Override
            public boolean containsKey(Object key) {
                return select.apply(catalog())
                    .containsKey(key);
            }

            @Override
            public int size() {
                return select.apply(catalog())
                    .size();
            }
        };
    }

    public static volatile byte[] OPEN_YSM_SERVER_KEY;

    /**
     * Diagnostics-only phase timing for the last completed catalog reload.
     * <p>
     * The reload path records a few {@link System#nanoTime()} pairs per phase; each source task adds one
     * {@link ThreadLocal} scope, two {@link LongAdder} values and a slowest-task compare-and-set. Nothing here feeds
     * the catalog, the published maps, the progress reporting or any cache decision, so the measurements change no
     * ordering, concurrency or persistence behavior. {@link #scanPhaseReport(boolean)} exposes the last snapshot to
     * {@code ScanBenchmark}; a real server gets the timing line in its reload log.
     */
    private static final class ScanPhases {

        private static final String[] ROOT_LABELS = { "custom", "auth", "builtin" };
        private static final String[] DISCOVERY_STEPS = { "packs", "openysm", "zip", "legacy" };
        private static final String[] TIMED_KEYS = { "createDirs", "password", "openYsmIndex", "prepareCatalog", "scan",
            "publish", "prune", "validate", "clearCaches", "scanCreateDirs", "builtinExtract", "builtinVerify",
            "notice", "rebuild", "indexBegin", "scanWork", "discovery", "processing", "indexCommit" };

        private final Map<String, LongAdder> timers = new ConcurrentHashMap<>();
        private final LongAdder taskCount = new LongAdder();
        private final LongAdder taskNanos = new LongAdder();
        private final LongAdder taskRegistrations = new LongAdder();
        private final AtomicReference<TaskTail> slowestTask = new AtomicReference<>();
        private final ThreadLocal<TaskScope> currentTask = new ThreadLocal<>();
        private volatile boolean active;
        private volatile long startedNanos;
        private volatile long sourcesTotal = -1L;
        private volatile long sourcesReused;
        private volatile int pruneRemoved;
        private volatile LoadingPerf.Snapshot loadingPerf;
        private volatile ScanSnapshot last;

        void begin() {
            timers.clear();
            taskCount.reset();
            taskNanos.reset();
            taskRegistrations.reset();
            slowestTask.set(null);
            currentTask.remove();
            sourcesTotal = -1L;
            sourcesReused = 0L;
            pruneRemoved = 0;
            loadingPerf = null;
            // Per-run counters: the index saver resets them at the end of a successful reload already; resetting at
            // the start keeps a run after a failed one from including the failed run's reads.
            LoadingPerf.snapshotAndReset();
            ModelScanWork.resetTreeStats();
            startedNanos = System.nanoTime();
            active = true;
        }

        void add(String key, long elapsedNanos) {
            if (!active) {
                return;
            }
            try {
                timers.computeIfAbsent(key, ignored -> new LongAdder())
                    .add(elapsedNanos);
            } catch (Throwable ignored) {
                // Profiling must never change the reload result.
            }
        }

        /** One tracked source task; {@code null} when no reload is being profiled or the scope cannot be created. */
        @Nullable
        TaskScope beginTask() {
            if (!active) {
                return null;
            }
            try {
                TaskScope scope = new TaskScope();
                currentTask.set(scope);
                return scope;
            } catch (Throwable ignored) {
                return null;
            }
        }

        void endTask(@Nullable TaskScope scope, long elapsedNanos) {
            if (scope == null) {
                return;
            }
            try {
                currentTask.remove();
                taskCount.increment();
                taskNanos.add(elapsedNanos);
                taskRegistrations.add(scope.registrations);
                TaskTail candidate = new TaskTail(elapsedNanos, scope.modelId);
                while (true) {
                    TaskTail previous = slowestTask.get();
                    if (previous != null && previous.nanos >= elapsedNanos) {
                        return;
                    }
                    if (slowestTask.compareAndSet(previous, candidate)) {
                        return;
                    }
                }
            } catch (Throwable ignored) {
                // Profiling must never change the reload result.
            }
        }

        /** Attributes the last model id seen in the current task; used only to name the slowest source task. */
        void noteModel(@Nullable String modelId) {
            if (!active) {
                return;
            }
            try {
                TaskScope scope = currentTask.get();
                if (scope != null) {
                    scope.registrations++;
                    scope.modelId = modelId;
                }
            } catch (Throwable ignored) {
                // Profiling must never change model registration.
            }
        }

        void sources(long total, long reused) {
            sourcesTotal = total;
            sourcesReused = reused;
        }

        void pruneRemoved(int removed) {
            pruneRemoved = removed;
        }

        void loadingPerf(LoadingPerf.Snapshot snapshot) {
            loadingPerf = snapshot;
        }

        ScanSnapshot finish() {
            if (!active) {
                // A rejected/failed admission can reach this without a matching begin; never overwrite the last
                // completed run with a zero snapshot.
                return last;
            }
            Map<String, Long> phases = new LinkedHashMap<>();
            for (String key : TIMED_KEYS) {
                phases.put(key, millisOf(key));
            }
            for (String label : ROOT_LABELS) {
                phases.put("root." + label, millisOf("root." + label));
                long steps = 0L;
                for (String step : DISCOVERY_STEPS) {
                    steps += millisOf("discover." + label + "." + step);
                }
                // Derived, not a separate timer: the one tree capture plus per-root overhead left after the four
                // scanner discovery steps.
                phases.put("capture." + label, Math.max(0L, millisOf("root." + label) - steps));
                for (String step : DISCOVERY_STEPS) {
                    phases.put("discover." + label + "." + step, millisOf("discover." + label + "." + step));
                }
            }
            TaskTail slowest = slowestTask.get();
            LoadingPerf.Snapshot perf = loadingPerf == null ? LoadingPerf.snapshot() : loadingPerf;
            ScanSnapshot snapshot = new ScanSnapshot(
                (System.nanoTime() - startedNanos) / 1_000_000L,
                phases,
                taskCount.sum(),
                taskNanos.sum() / 1_000_000L,
                taskRegistrations.sum(),
                slowest == null ? 0L : slowest.nanos / 1_000_000L,
                slowest == null || slowest.modelId == null ? "-" : slowest.modelId,
                sourcesTotal,
                sourcesReused,
                CACHE_NAME_INFO.size(),
                OPEN_YSM_SYNC_INFO.size(),
                PACKS.size(),
                ModelCacheWriter.legacyWrites(),
                ModelCacheWriter.legacyReuses(),
                ModelCacheWriter.openYsmWrites(),
                ModelCacheWriter.openYsmReuses(),
                perf.indexHits,
                perf.indexMisses,
                perf.sourceFullReads,
                perf.sourceFullReadBytes,
                perf.sourceHeaderReads,
                perf.indexSourceReadBytes,
                ModelScanWork.treeCaptureCount(),
                ModelScanWork.fallbackWalkCount(),
                ModelScanWork.snapshotAnswerCount(),
                ModelScanWork.filesystemProbeCount(),
                pruneRemoved);
            last = snapshot;
            active = false;
            currentTask.remove();
            ysmu.LOG.info("[YSMU-PERF] scan phases {}", snapshot.timingLine());
            return snapshot;
        }

        private long millisOf(String key) {
            LongAdder timer = timers.get(key);
            return timer == null ? 0L : timer.sum() / 1_000_000L;
        }

        String report(boolean detailed) {
            ScanSnapshot snapshot = last;
            if (snapshot == null) {
                return "";
            }
            StringBuilder report = new StringBuilder(768);
            report.append(snapshot.timingLine())
                .append('\n')
                .append(snapshot.countsLine());
            if (detailed) {
                for (Map.Entry<String, Long> phase : snapshot.phases.entrySet()) {
                    report.append('\n')
                        .append("phase ")
                        .append(phase.getKey())
                        .append(' ')
                        .append(phase.getValue());
                }
            }
            return report.toString();
        }

        private static final class TaskScope {

            int registrations;
            @Nullable
            String modelId;
        }

        private static final class TaskTail {

            final long nanos;
            @Nullable
            final String modelId;

            TaskTail(long nanos, @Nullable String modelId) {
                this.nanos = nanos;
                this.modelId = modelId;
            }
        }
    }

    private static final class ScanSnapshot {

        final long totalMs;
        final Map<String, Long> phases;
        final long taskCount;
        final long taskTotalMs;
        final long taskRegistrations;
        final long taskMaxMs;
        final String taskMaxModel;
        final long sources;
        final long sourcesReused;
        final int models;
        final int modern;
        final int packs;
        final long legacyWrites;
        final long legacyReuses;
        final long openYsmWrites;
        final long openYsmReuses;
        final long indexHits;
        final long indexMisses;
        final long fullReads;
        final long fullReadBytes;
        final long headerReads;
        final long indexReadBytes;
        final long treeCaptures;
        final long fallbackWalks;
        final long snapshotAnswers;
        final long filesystemProbes;
        final int pruneRemoved;

        ScanSnapshot(long totalMs, Map<String, Long> phases, long taskCount, long taskTotalMs, long taskRegistrations,
            long taskMaxMs, String taskMaxModel, long sources, long sourcesReused, int models, int modern, int packs,
            long legacyWrites, long legacyReuses, long openYsmWrites, long openYsmReuses, long indexHits,
            long indexMisses, long fullReads, long fullReadBytes, long headerReads, long indexReadBytes,
            long treeCaptures, long fallbackWalks, long snapshotAnswers, long filesystemProbes, int pruneRemoved) {
            this.totalMs = totalMs;
            this.phases = phases;
            this.taskCount = taskCount;
            this.taskTotalMs = taskTotalMs;
            this.taskRegistrations = taskRegistrations;
            this.taskMaxMs = taskMaxMs;
            this.taskMaxModel = taskMaxModel;
            this.sources = sources;
            this.sourcesReused = sourcesReused;
            this.models = models;
            this.modern = modern;
            this.packs = packs;
            this.legacyWrites = legacyWrites;
            this.legacyReuses = legacyReuses;
            this.openYsmWrites = openYsmWrites;
            this.openYsmReuses = openYsmReuses;
            this.indexHits = indexHits;
            this.indexMisses = indexMisses;
            this.fullReads = fullReads;
            this.fullReadBytes = fullReadBytes;
            this.headerReads = headerReads;
            this.indexReadBytes = indexReadBytes;
            this.treeCaptures = treeCaptures;
            this.fallbackWalks = fallbackWalks;
            this.snapshotAnswers = snapshotAnswers;
            this.filesystemProbes = filesystemProbes;
            this.pruneRemoved = pruneRemoved;
        }

        long ms(String key) {
            Long value = phases.get(key);
            return value == null ? 0L : value;
        }

        String timingLine() {
            long outerInitMs = ms("createDirs") + ms("password") + ms("openYsmIndex");
            long captureMs = 0L;
            for (String label : ScanPhases.ROOT_LABELS) {
                captureMs += ms("capture." + label);
            }
            return "totalMs=" + totalMs
                + " outerInitMs="
                + outerInitMs
                + " prepareCatalogMs="
                + ms("prepareCatalog")
                + " scanMs="
                + ms("scan")
                + " publishMs="
                + ms("publish")
                + " pruneMs="
                + ms("prune")
                + " validateMs="
                + ms("validate")
                + " clearCachesMs="
                + ms("clearCaches")
                + " scanCreateDirsMs="
                + ms("scanCreateDirs")
                + " builtinExtractMs="
                + ms("builtinExtract")
                + " builtinVerifyMs="
                + ms("builtinVerify")
                + " noticeMs="
                + ms("notice")
                + " rebuildMs="
                + ms("rebuild")
                + " indexBeginMs="
                + ms("indexBegin")
                + " scanWorkMs="
                + ms("scanWork")
                + " discoveryMs="
                + ms("discovery")
                + " captureMs="
                + captureMs
                + " processingMs="
                + ms("processing")
                + " indexCommitMs="
                + ms("indexCommit");
        }

        String countsLine() {
            return "sources=" + sources
                + " tasks="
                + taskCount
                + " reused="
                + sourcesReused
                + " models="
                + models
                + " modern="
                + modern
                + " packs="
                + packs
                + " taskTotalMs="
                + taskTotalMs
                + " taskMaxMs="
                + taskMaxMs
                + " taskMaxModel="
                + taskMaxModel
                + " taskRegistrations="
                + taskRegistrations
                + " pruneRemoved="
                + pruneRemoved
                + " legacyWrites="
                + legacyWrites
                + " legacyReuses="
                + legacyReuses
                + " openYsmWrites="
                + openYsmWrites
                + " openYsmReuses="
                + openYsmReuses
                + " indexHits="
                + indexHits
                + " indexMisses="
                + indexMisses
                + " fullReads="
                + fullReads
                + " fullReadBytes="
                + fullReadBytes
                + " headerReads="
                + headerReads
                + " indexReadBytes="
                + indexReadBytes
                + " treeCaptures="
                + treeCaptures
                + " fallbackWalks="
                + fallbackWalks
                + " snapshotAnswers="
                + snapshotAnswers
                + " filesystemProbes="
                + filesystemProbes;
        }
    }

    private static final ScanPhases SCAN_PHASES = new ScanPhases();

    private static long phaseStart() {
        return System.nanoTime();
    }

    private static void phaseEnd(String key, long startNanos) {
        SCAN_PHASES.add(key, System.nanoTime() - startNanos);
    }

    /** Opens a profile run; a diagnostics failure must not prevent the reload from starting. */
    private static void beginScanPhases() {
        try {
            SCAN_PHASES.begin();
        } catch (Throwable ignored) {
            // Profiling must never change the reload result.
        }
    }

    /** Settles the profile without letting a diagnostics failure mask the reload result or its exception. */
    private static void finishScanPhases() {
        try {
            SCAN_PHASES.finish();
        } catch (Throwable ignored) {
            // Profiling must never change the reload result.
        }
    }

    /**
     * Fixed-format diagnostics for the last completed catalog reload.
     * <p>
     * The first line is {@code timing ...}, the second {@code counts ...}; with {@code detailed} every phase (including
     * the per-root discovery steps) follows as {@code phase <key> <ms>}. Returns an empty string before the first
     * reload. {@code ScanBenchmark} is the only production caller; this exists so the cold/hot runs can be attributed
     * without reading server logs.
     */
    public static String scanPhaseReport(boolean detailed) {
        return SCAN_PHASES.report(detailed);
    }

    /**
     * 上一次 {@link #reloadPacks()} 的耗时（毫秒），0 表示还没跑过。
     *
     * <p>
     * {@code Config.SHOW_MODEL_LOAD_CHAT} 的登录提示读它（{@code event/CommonEventHandler} 的
     * {@code onPlayerLoggedIn}）。上游/reference 的同一个字段是
     * {@code ServerModelManager.LAST_LOAD_TIME_MS}（参考分支 `model/ServerModelManager.java:95` 声明、
     * `:170` 在 {@code reloadPacks()} 末尾由 StopWatch 赋值），所以这是照抄的接缝，不是新机制。
     */
    public static volatile long LAST_LOAD_TIME_MS;

    /**
     * Whether the server has a renderable model under this id, used to reject model overrides that no client
     * could draw.
     *
     * D-02：调用方拿到的可能是**磁盘名**（例如 {@code ysmu:example model}），而登记键是
     * {@link ModelIdUtil#getInternalModelId} 编码后的内部 ID；先规范化再查，避免合法模型被拒。
     */
    public static boolean hasModel(ResourceLocation modelId) {
        if (modelId == null) {
            return false;
        }
        String path = modelId.getResourcePath();
        if (CACHE_NAME_INFO.containsKey(path) || CACHE_NAME_INFO.containsKey(modelId.toString())) {
            return true;
        }
        String internalId = ModelIdUtil.getInternalModelId(path);
        if (CACHE_NAME_INFO.containsKey(internalId)) {
            return true;
        }
        String internalFullId = ModelIdUtil.getInternalModelId(modelId.toString());
        return CACHE_NAME_INFO.containsKey(internalFullId);
    }

    /**
     * 该模型的服务端设置声明快照；服务端没有该模型（未知 id / 只在客户端本地注册的模型）时返回 {@code null}。
     * <p>
     * 拼写规范化与 {@link #hasModel(ResourceLocation)} / {@link #isBuiltinModel(ResourceLocation)} 完全同一套：
     * 调用方拿到的可能是裸磁盘名、{@code ysmu:} 全名或 {@code _name_<hex>} 内部 id，所以四种拼法都试一遍再回答
     * "没有"。这也是 contract §6.1 的要求：同一个 id 的三种拼写不能得到三种答案。
     * <p>
     * 返回登记表里那份声明快照；调用方按只读约定使用（{@code accepts}/{@code identity}/{@code roamingKey} 都是只读
     * 查询）。
     */
    @Nullable
    public static ConfigDeclarations configDeclarationsFor(@Nullable ResourceLocation modelId) {
        if (modelId == null) {
            return null;
        }
        String path = modelId.getResourcePath();
        ConfigDeclarations declarations = CONFIG_DECLARATIONS.get(path);
        if (declarations != null) {
            return declarations;
        }
        declarations = CONFIG_DECLARATIONS.get(modelId.toString());
        if (declarations != null) {
            return declarations;
        }
        declarations = CONFIG_DECLARATIONS.get(ModelIdUtil.getInternalModelId(path));
        if (declarations != null) {
            return declarations;
        }
        return CONFIG_DECLARATIONS.get(ModelIdUtil.getInternalModelId(modelId.toString()));
    }

    /**
     * 特定文件名
     */
    public static final String MAIN_MODEL_FILE_NAME = "main.json";
    public static final String ARM_MODEL_FILE_NAME = "arm.json";
    public static final String MAIN_ANIMATION_FILE_NAME = "main.animation.json";
    public static final String ARM_ANIMATION_FILE_NAME = "arm.animation.json";
    public static final String EXTRA_ANIMATION_FILE_NAME = "extra.animation.json";
    /**
     * A flat (pre-{@code ysm.json}) model's arrow texture. It is the <b>projectile sub-entity's</b> texture, not one of
     * the player's skins: upstream's legacy manifest builder collects every root {@code .png} as a player texture and
     * takes this one name out to build the {@code arrow} replacement target instead
     * ({@code tmp/YesSteveModel-dev-1.20/.../format/parser/LegacyManifestBuilder.java:22,49-66}), so a flat model's
     * player texture list never contains it.
     */
    public static final String ARROW_TEXTURE_FILE_NAME = "arrow.png";
    /**
     * OpenYSM 模型包（pack）清单。带有它的目录是一个**包根目录**，里面放的是若干模型目录，
     * 它自己不是模型 —— 否则 {@code wine_fox/} 这种"包根 + 残留 main.json/arm.json"的目录会被
     * 注册成一个和包同名的模型，并把包封面 {@link #PACK_ICON_FILE_NAME} 当成模型贴图。
     */
    public static final String PACK_INFO_FILE_NAME = "ysm-pack.json";
    /** 包封面图，和清单同级；它永远不是模型贴图。 */
    public static final String PACK_ICON_FILE_NAME = "ysm-pack.png";
    /**
     * jar 内"包根格式"内置资源的目录名：{@code assets/ysmu/builtin/}。按决策 D8 它是内置资源的**唯一**
     * 来源根——旧位置 {@code assets/ysmu/custom/} 的逐名复制已退役，jar 里那份拷贝不再被读取。
     * 注意它和运行时目录 {@link #BUILT}（{@code config/ysmu/builtin}）不是一回事。
     */
    private static final String BUILTIN_PACK_RESOURCE_ROOT = "builtin";

    /**
     * @deprecated Retained for callers locating files in old installations. The path may not exist. Never bake
     *             this mutable file into a model. ModelRenderTargetLoader.java:498-541 borrows the current
     *             built-in animation source at runtime.
     */
    @Deprecated
    public static Path defaultAnimationFile(String fileName) {
        Path legacy = CUSTOM.resolve("default")
            .resolve(fileName);
        if (Files.isRegularFile(legacy)) {
            return legacy;
        }
        Path builtin = BUILT.resolve("default")
            .resolve("animations")
            .resolve(fileName);
        return Files.isRegularFile(builtin) ? builtin : legacy;
    }

    /** 该目录是否是 OpenYSM 包根（含 {@code ysm-pack.json}），即"装模型的文件夹"而不是模型本身。 */
    public static boolean isPackRoot(Path dir) {
        // 评审 17：判定点只有一份，扫描期间由捕获快照回答（文件夹扫描器每个目录都问它）。
        return ModelScanWork.isPackRoot(dir);
    }

    public static void sendRequestSyncModelMessage(List<EntityPlayer> playerList) {
        for (EntityPlayer player : playerList) {
            sendRequestSyncModelMessage(player);
        }
    }

    /**
     * 请求一次模型同步。
     *
     * 两条通道各自负责一部分模型，合起来覆盖全部：17 索引（{@link #OPEN_YSM_SYNC_INFO}）只登记
     * {@code OpenYsmFormat} 能产出二进制负载的模型，这些模型由 17 通道投递，{@code SyncModelFiles} 不再重复投递
     * （按模型、且仅在 17 协议启用时抑制，见该处注释）；内置模型与 {@code OpenYsmFormat} 产不出负载的传统模型
     * 永远不在 17 索引里，只能走 legacy，因此这里仍然**无条件**发送 legacy 请求：
     *
     * <ul>
     * <li>抑制条件是"该模型确实在 17 索引里且 17 协议已启用"，不是"17 索引非空就抑制"，所以不会有模型两条通道
     * 都收不到；</li>
     * <li>legacy 这一轮的固定代价只有一次握手，加上客户端缺失清单里真正缺的文件
     * （服务端提供授权候选，{@code SyncModelFiles} 回传校验命中的摘要，按差集补发）；</li>
     * <li>两条通道都登记同一模型时，{@code ClientModelManager.registerAll} 的内容签名去重仍然兜底——但它对
     * OpenYSM folder 模型失效（两条通道把同一模型序列化成不同字节），这正是改成按模型抑制投递的原因。</li>
     * </ul>
     */
    public static void sendRequestSyncModelMessage(EntityPlayer player) {
        if (player == null) {
            return;
        }
        if (STARTUP_RELOADING.get()) {
            // The catalog is unpublished, so a sync now would advertise an empty/old set. Record it per connection;
            // the publication flush sends it once to whatever instance still owns that connection.
            if (player instanceof EntityPlayerMP serverPlayer) {
                deferStartupSyncRequest(serverPlayer);
            }
            return;
        }
        // ModelSessionDelivery.java:94-103. A local client receives runtime permissions only.
        if (!ModelSession.active(player)) return;
        sendCatalogOffers(
            player.getUniqueID(),
            RequestSyncModel.forPlayer(player),
            message -> NetworkHandler.sendToClientPlayer(message, player));
        if (SyncModelInfo.perfTraceEnabled()) {
            PERF_SYNC_REQUESTED_AT.put(player.getEntityId(), System.nanoTime());
        }
    }

    // ModelSessionDelivery.java:94-108, SessionCollectionPublication.java:58-87. Both 1.7 transports
    // belong to one publication. The version offer resets the client's OpenYSM round before its reply.
    // RequestSyncModel is also the generation boundary when there are zero legacy entries.
    static void sendCatalogOffers(UUID playerId, RequestSyncModel legacy, Consumer<IMessage> send) {
        OpenYsmModelSyncServer.retireCatalogRound(playerId);
        if (Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL) send.accept(new S2CVersionCheck17(NetworkHandler.PROTOCOL_VERSION));
        send.accept(legacy);
    }

    /** Diagnostics only: the nanoTime of the last enqueued sync request for this entity, or {@code -1}. */
    public static long perfSyncRequestedAt(int entityId) {
        Long at = PERF_SYNC_REQUESTED_AT.get(entityId);
        return at == null ? -1L : at;
    }

    public static void reloadPacks() {
        // Startup has no connected consumers. Session keys stay stable during later background reloads.
        var diagnostics = new ReloadDiagnostics(Mode.FULL, true, "startup-sync");
        boolean published = false;
        beginScanPhases();
        try (var binding = StorageTrace.batch(ResourceTrace.server())) {
            long start = phaseStart();
            createConfigDirectories();
            phaseEnd("createDirs", start);
            start = phaseStart();
            initPassword();
            phaseEnd("password", start);
            start = phaseStart();
            initOpenYsmServerIndex();
            phaseEnd("openYsmIndex", start);
            Catalog candidate = prepareCatalog(ServerModelManager::scanPacks);
            publishCatalog(candidate);
            published = true;
        } finally {
            finishScanPhases();
            diagnostics.finish(published ? "complete" : "failed", 0);
        }
    }

    /**
     * Diagnostics only: the {@code nanoTime} at which a model-sync request was actually enqueued for a player,
     * keyed by entity id. {@link SyncModelInfo} reads it while the opt-in selection boundary trace is on, so its
     * enqueue line can report the server-side half ("how long after we asked did the selection packet go out").
     * A negative difference means the selection was enqueued before the request, which is the normal login order.
     * Empty while tracing is off.
     */
    private static final Map<Integer, Long> PERF_SYNC_REQUESTED_AT = new ConcurrentHashMap<>();

    private static final AtomicBoolean STARTUP_RELOADING = new AtomicBoolean();
    /**
     * Connection-scoped work recorded while the dedicated startup scan is still running. The key is the
     * {@code EntityPlayerMP#playerNetServerHandler} instance, never the player entity: a death respawn builds a new
     * {@code EntityPlayerMP} that keeps the same handler, while a reconnect builds a new handler. See
     * {@link #deferStartupLogin(EntityPlayerMP)}.
     */
    private static final StartupPendingWork STARTUP_PENDING = new StartupPendingWork();
    private static final Queue<Runnable> STARTUP_PENDING_TASKS = new ConcurrentLinkedQueue<>();
    private static volatile StartupReplayHook startupReplayHook;
    private static volatile CyclicBarrier startupBeforeScanBarrier;
    private static volatile CyclicBarrier startupBeforePublishBarrier;

    /**
     * Applies one connection's queued state after the startup catalog is published, in global phases. Registered by
     * the event layer because the login/join/tracking messages live there; {@link ServerModelManager} owns the queue,
     * the connection identity and the phase order.
     */
    public interface StartupReplayHook {

        /**
         * @param phase  the global phase; all connections finish this phase before the next one begins
         * @param player the online instance that currently owns {@code work.connection}; never the instance captured
         *               when the work was queued
         * @param work   the pending flags and targets for that connection
         */
        void replay(ReplayPhase phase, EntityPlayerMP player, StartupWork work);
    }

    /** Registered once by the event layer; a plain setter keeps the model package independent of the events. */
    public static void setStartupReplayHook(@Nullable StartupReplayHook hook) {
        startupReplayHook = hook;
    }

    /** Test-only publication fences; production leaves both null. */
    static void setStartupBarriersForTest(CyclicBarrier beforeScan, CyclicBarrier beforePublish) {
        startupBeforeScanBarrier = beforeScan;
        startupBeforePublishBarrier = beforePublish;
    }

    private static void awaitBarrier(CyclicBarrier barrier) {
        if (barrier == null) {
            return;
        }
        try {
            barrier.await();
        } catch (InterruptedException interruptedFailure) {
            Thread.currentThread()
                .interrupt();
        } catch (java.util.concurrent.BrokenBarrierException broken) {
            ysmu.LOG.warn("Startup test barrier was broken", broken);
        }
    }

    /**
     * 评审 13：专服启动时先把目录/密钥准备好，再把整轮扫描交给已有后台 reload。登录发生在扫描期间时，等待项按连接
     * 记在 {@link #STARTUP_PENDING}，目录发布后由 {@link #flushStartupSync()} 补发。集成服/客户端仍走同步 reload，
     * 因为 LocalModelLoader 在客户端 init 就要读本机目录。
     */
    public static void startDedicatedReload() {
        createConfigDirectories();
        initPassword();
        initOpenYsmServerIndex();
        STARTUP_RELOADING.set(true);
        boolean started = reloadPacksAsync(Mode.FULL, () -> awaitBarrier(startupBeforeScanBarrier), elapsed -> {
            STARTUP_RELOADING.set(false);
            flushStartupSync();
        }, failure -> {
            ysmu.LOG.warn("Dedicated startup async reload failed; falling back to synchronous reload", failure);
            STARTUP_RELOADING.set(false);
            if (fallbackSynchronousReload()) {
                flushStartupSync();
            } else {
                abandonStartupReload();
            }
        }, true, "startup-dedicated");
        if (!started) {
            STARTUP_RELOADING.set(false);
            if (fallbackSynchronousReload()) {
                flushStartupSync();
            } else {
                abandonStartupReload();
            }
        }
    }

    private static boolean fallbackSynchronousReload() {
        try {
            reloadPacks();
            return true;
        } catch (Throwable fallbackFailure) {
            ysmu.LOG.error("Synchronous fallback reload failed", fallbackFailure);
            return false;
        }
    }

    /** Both startup attempts failed: do not run deferred logins against an empty/old catalog. */
    private static void abandonStartupReload() {
        STARTUP_PENDING_TASKS.clear();
        STARTUP_PENDING.clear();
    }

    /** Whether the dedicated startup catalog is still being scanned. Login handling must wait for publication. */
    public static boolean isStartupReloading() {
        return STARTUP_RELOADING.get();
    }

    /**
     * Queues a server-thread action until the startup catalog is published. This is the generic escape hatch for
     * work that is not tied to a player connection; per-player work must use the {@code deferStartup*} methods
     * instead, because those resolve the live player instance for their connection at replay time. The task runs
     * exactly once, after publication.
     */
    public static void afterStartupReload(Runnable task) {
        if (task == null) {
            return;
        }
        if (!STARTUP_RELOADING.get()) {
            DeferredWork.server(task);
            return;
        }
        STARTUP_PENDING_TASKS.add(task);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Startup waiting, keyed by connection identity (review 13 P2)
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * Records that this connection's {@code EntityJoinWorldEvent} handling must wait for the catalog. Returns
     * {@code false} when publication already happened, in which case the caller must run its normal path now.
     * <p>
     * <b>Why the handler is the key.</b> 1.7.10's {@code Entity.equals} compares only {@code entityId}
     * ({@code Entity.java:239-242}), so {@code playerEntityList.contains(capturedPlayer)} is still true after a death
     * respawn replaced the object with a new instance that reused the id. The net handler is moved onto the new
     * instance ({@code ServerConfigurationManager.respawnPlayer}, {@code :482-484}) and a new connection gets a new
     * handler, so it answers "is this the same connection?" exactly. The queue never stores a player entity; the
     * flush resolves the instance that currently owns the handler, which also means a pending login survives a
     * respawn and lands on the new instance instead of being dropped.
     */
    public static boolean deferStartupJoinWorld(@Nullable EntityPlayerMP player) {
        return deferOnConnection(player, STARTUP_PENDING::queueJoinedWorld);
    }

    /** The login half of {@link #deferStartupJoinWorld(EntityPlayerMP)}. */
    public static boolean deferStartupLogin(@Nullable EntityPlayerMP player) {
        return deferOnConnection(player, STARTUP_PENDING::queueLogin);
    }

    /** A model sync request that arrived while the catalog was unpublished. */
    public static boolean deferStartupSyncRequest(@Nullable EntityPlayerMP player) {
        return deferOnConnection(player, STARTUP_PENDING::queueSyncRequest);
    }

    /**
     * Defers the catalog-dependent half of a player tracking start (model info and the roaming FULL for the
     * observer). The motion-state packet is not deferred - it has no catalog dependency - so the caller sends it
     * before calling this.
     */
    public static boolean deferStartupPlayerTracking(@Nullable EntityPlayerMP tracker,
        @Nullable EntityPlayerMP target) {
        if (!STARTUP_RELOADING.get() || tracker == null || target == null) {
            return false;
        }
        Object connection = connectionOf(tracker);
        if (connection == null) {
            return false;
        }
        STARTUP_PENDING.queueTrackedPlayer(connection, target.getUniqueID());
        return true;
    }

    /**
     * Defers the NPC-data and/or vehicle-state resend of a tracking start. Both are catalog-independent server
     * state, but the review puts them behind the same fence so a client cannot observe a half-published world.
     */
    public static boolean deferStartupEntityTracking(@Nullable EntityPlayerMP viewer, @Nullable Entity target,
        boolean npc, boolean vehicle) {
        if (!STARTUP_RELOADING.get() || viewer == null || target == null) {
            return false;
        }
        Object connection = connectionOf(viewer);
        if (connection == null) {
            return false;
        }
        STARTUP_PENDING.queueTrackedEntity(connection, target.getEntityId(), npc, vehicle);
        return true;
    }

    /**
     * Defers one client selection until the catalog is published, so {@link #accessOf(ResourceLocation)} can answer
     * for models that this scan is about to move into the auth root. Only the newest intent per connection is kept;
     * the live token gate is applied again at replay time by
     * {@link SetModelAndTexture#applyFromClient(EntityPlayerMP, String, String, long)}.
     */
    public static boolean deferStartupSelection(@Nullable EntityPlayerMP player, String modelId, String textureId,
        long intentId) {
        return deferStartupSelection(player, modelId, textureId, intentId, Map.of());
    }

    public static boolean deferStartupSelection(@Nullable EntityPlayerMP player, String modelId, String textureId,
        long intentId, Map<String, Double> initialRoaming) {
        return deferStartupSelection(player, modelId, textureId, intentId, initialRoaming, null);
    }

    public static boolean deferStartupSelection(@Nullable EntityPlayerMP player, String modelId, String textureId,
        long intentId, Map<String, Double> initialRoaming, @Nullable SetModelAndTexture.Request request) {
        if (!STARTUP_RELOADING.get() || player == null || modelId == null || textureId == null) {
            return false;
        }
        Object connection = connectionOf(player);
        if (connection == null) {
            return false;
        }
        STARTUP_PENDING.queueSelection(connection, intentId, modelId, textureId, initialRoaming, request);
        return true;
    }

    /** Drops a connection's pending startup work; a logout must not leave work that a later connection could run. */
    public static void forgetStartupWork(@Nullable EntityPlayerMP player) {
        Object connection = connectionOf(player);
        if (connection != null) {
            STARTUP_PENDING.remove(connection);
        }
        if (player != null) {
            // The entity id is only meaningful for this connection; a respawned player gets a fresh anchor.
            PERF_SYNC_REQUESTED_AT.remove(player.getEntityId());
        }
    }

    private static boolean deferOnConnection(@Nullable EntityPlayerMP player, Consumer<Object> queue) {
        if (!STARTUP_RELOADING.get()) {
            return false;
        }
        Object connection = connectionOf(player);
        if (connection == null) {
            return false;
        }
        queue.accept(connection);
        return true;
    }

    @Nullable
    private static Object connectionOf(@Nullable EntityPlayerMP player) {
        return player == null ? null : player.playerNetServerHandler;
    }

    /**
     * The online instance that currently owns {@code connection}. This is the only way the startup replay asks "who
     * should receive this": a respawned player resolves to the new entity (same handler), a logged-out player or one
     * replaced by a reconnect resolves to {@code null} and the queued work is dropped.
     */
    @Nullable
    public static EntityPlayerMP currentPlayerFor(@Nullable Object connection) {
        MinecraftServer server = MinecraftServer.getServer();
        if (connection == null || server == null || server.getConfigurationManager() == null) {
            return null;
        }
        return resolveByConnection(server.getConfigurationManager().playerEntityList, connection, CONNECTION_OF);
    }

    /** Whether {@code player} is still the exact instance the server holds for its connection. */
    public static boolean isCurrentConnection(@Nullable EntityPlayerMP player) {
        return player != null && connectionOf(player) != null && currentPlayerFor(connectionOf(player)) == player;
    }

    /** The online instance for a player UUID, used to revalidate a tracked target after the catalog publishes. */
    @Nullable
    public static EntityPlayerMP currentPlayerByUniqueId(@Nullable UUID playerId) {
        MinecraftServer server = MinecraftServer.getServer();
        if (playerId == null || server == null || server.getConfigurationManager() == null) {
            return null;
        }
        for (EntityPlayerMP player : server.getConfigurationManager().playerEntityList) {
            if (player != null && playerId.equals(player.getUniqueID())) {
                return player;
            }
        }
        return null;
    }

    /** Any loaded entity by id, for revalidating a deferred NPC/vehicle resend. */
    @Nullable
    public static Entity serverEntityById(int entityId) {
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.worldServers == null) {
            return null;
        }
        for (WorldServer world : server.worldServers) {
            if (world == null) {
                continue;
            }
            Entity entity = world.getEntityByID(entityId);
            if (entity != null) {
                return entity;
            }
        }
        return null;
    }

    /**
     * Picks the member of {@code online} whose connection handler <b>is</b> {@code connection}. Kept generic and
     * free of Minecraft types so the startup fixture can drive it with fakes; the production callers pass the live
     * {@code playerEntityList} and {@code player -> playerNetServerHandler}. Comparison is reference equality
     * because the handler is the connection, not a value.
     */
    @Nullable
    static <P> P resolveByConnection(@Nullable Iterable<P> online, @Nullable Object connection,
        Function<P, Object> connectionOf) {
        if (online == null || connection == null) {
            return null;
        }
        for (P candidate : online) {
            if (candidate != null && connectionOf.apply(candidate) == connection) {
                return candidate;
            }
        }
        return null;
    }

    private static final Function<EntityPlayerMP, Object> CONNECTION_OF = player -> player.playerNetServerHandler;

    private static void flushStartupSync() {
        flushStartupConnections();
        Runnable task;
        while ((task = STARTUP_PENDING_TASKS.poll()) != null) {
            try {
                task.run();
            } catch (Throwable failure) {
                ysmu.LOG.warn("Deferred startup login task failed", failure);
            }
        }
    }

    private static void flushStartupConnections() {
        List<StartupWork> works = STARTUP_PENDING.drain();
        if (works.isEmpty()) {
            return;
        }
        int replayed = replayStartupWorkStaged(works, ServerModelManager::currentPlayerFor, (player, work) -> {
            StartupWork.Selection selection = work.selection;
            // The same call the immediate packet path uses, so the token/authorization gate is not duplicated. It is
            // quiet: the NPC/vehicle/roaming propagation runs in the global world-state phase instead, after every
            // connection's selection has been decided.
            if (SetModelAndTexture.applyFromClient(
                player,
                selection.modelId,
                selection.textureId,
                selection.intentId,
                true,
                selection.initialRoaming,
                selection.request)) {
                work.selectionApplied = true;
            }
        }, (phase, player, work) -> {
            StartupReplayHook hook = startupReplayHook;
            if (hook != null) {
                hook.replay(phase, player, work);
            } else if (phase == ReplayPhase.PREPARE) {
                ysmu.LOG.warn(
                    "Startup replay hook is not registered; {} only gets the queued selection and a bare sync request",
                    player.getCommandSenderName());
            } else if (phase == ReplayPhase.AUTHORITY && (work.loggedIn || work.syncRequested)) {
                sendRequestSyncModelMessage(player);
            }
        });
        ysmu.LOG.info("[YSMU-PERF] startup replay connections={} queued={}", replayed, works.size());
    }

    /**
     * The global replay used by the dedicated-startup flush. Every phase completes for every still-resolved
     * connection before the next phase starts, so a connection's model info never carries a state that a peer has not
     * settled yet (review follow-up P1-06):
     * <ol>
     * <li>resolve every connection to its current online instance (dropped when it no longer resolves);</li>
     * <li>apply every queued selection quietly, then run {@link ReplayPhase#PREPARE} for every connection (settle
     * selection/authorization/join state, no catalog-dependent publish);</li>
     * <li>publish every connection's own model info ({@link ReplayPhase#SELF_STATE}), then the tracked players' model
     * info ({@link ReplayPhase#TRACKED_STATE});</li>
     * <li>publish tracked NPC/vehicle resends and roaming FULLs ({@link ReplayPhase#WORLD_STATE});</li>
     * <li>publish authorization facts and the sync request ({@link ReplayPhase#AUTHORITY});</li>
     * <li>clear dirty only for connections whose own state was published ({@link ReplayPhase#CLEANUP}).</li>
     * </ol>
     * A failing connection is marked and skipped for the remaining phases; the others continue. A failing queued
     * selection is isolated and does not skip that connection's replay.
     *
     * @return the number of resolved connections that completed every applicable phase
     */
    static <P> int replayStartupWorkStaged(List<StartupWork> works, Function<Object, P> resolveCurrent,
        BiConsumer<P, StartupWork> applySelection, ReplayPhaseRunner<P> runner) {
        List<Resolved<P>> resolved = resolveAll(works, resolveCurrent);
        // Phase 2a: all selections first. Quiet in production, so this writes only the EEP/authorization result.
        for (Resolved<P> connection : resolved) {
            if (connection.work.selection == null) {
                continue;
            }
            try {
                applySelection.accept(connection.player, connection.work);
            } catch (Throwable failure) {
                // A malformed queued selection must not skip the login/join replay: the live packet path catches it
                // the same way and keeps the connection's other state flowing.
                ysmu.LOG.warn("Startup replay could not apply a queued selection", failure);
            }
        }
        // Phase 2b: authorization re-evaluation / join-state preparation for every connection, still send-free.
        runPhase(resolved, ReplayPhase.PREPARE, runner);
        for (ReplayPhase phase : ReplayPhase.values()) {
            if (phase != ReplayPhase.PREPARE) {
                runPhase(resolved, phase, runner);
            }
        }
        int completed = 0;
        for (Resolved<P> connection : resolved) {
            if (!connection.failed) {
                completed++;
            }
        }
        return completed;
    }

    /**
     * Legacy callback shape kept for the external replay probe and the earlier regression fixture: every queued
     * selection is applied before any connection callback, then the callback runs exactly once per still-resolved
     * connection. Production uses {@link #replayStartupWorkStaged} so each {@link ReplayStep} also runs globally; this
     * overload preserves the four-argument entry point those probes compile against.
     */
    static <P> int replayStartupWork(List<StartupWork> works, Function<Object, P> resolveCurrent,
        BiConsumer<P, StartupWork> applySelection, BiConsumer<P, StartupWork> replayConnection) {
        List<Resolved<P>> resolved = resolveAll(works, resolveCurrent);
        for (Resolved<P> connection : resolved) {
            if (connection.work.selection == null) {
                continue;
            }
            try {
                applySelection.accept(connection.player, connection.work);
            } catch (Throwable failure) {
                ysmu.LOG.warn("Startup replay could not apply a queued selection", failure);
            }
        }
        int replayed = 0;
        for (Resolved<P> connection : resolved) {
            try {
                replayConnection.accept(connection.player, connection.work);
                replayed++;
            } catch (Throwable failure) {
                // One broken connection must not stop the others from being told the catalog is published.
                ysmu.LOG.warn("Startup replay failed for one connection", failure);
            }
        }
        return replayed;
    }

    private static <P> List<Resolved<P>> resolveAll(List<StartupWork> works, Function<Object, P> resolveCurrent) {
        List<Resolved<P>> resolved = new ArrayList<>(works.size());
        for (StartupWork work : works) {
            P player = resolveCurrent.apply(work.connection);
            if (player != null) {
                resolved.add(new Resolved<>(player, work));
            }
        }
        return resolved;
    }

    private static <P> void runPhase(List<Resolved<P>> resolved, ReplayPhase phase, ReplayPhaseRunner<P> runner) {
        for (Resolved<P> connection : resolved) {
            if (connection.failed || !phaseApplies(phase, connection.work)) {
                continue;
            }
            try {
                runner.run(phase, connection.player, connection.work);
            } catch (Throwable failure) {
                connection.failed = true;
                ysmu.LOG.warn("Startup replay phase {} failed for one connection", phase, failure);
            }
        }
    }

    /**
     * Whether this connection's replay must publish the NPC/vehicle consequences of a selection. Only a real applied
     * selection or an authorization reset sets {@link StartupWork#selectionApplied}; an ordinary login/join keeps the
     * existing NPC override and only refreshes roaming state.
     */
    public static boolean selectionPropagationApplies(@Nullable StartupWork work) {
        return work != null && work.selectionApplied;
    }

    /** Whether {@code phase} has at least one step in this connection's plan (PREPARE always applies). */
    private static boolean phaseApplies(ReplayPhase phase, StartupWork work) {
        if (phase == ReplayPhase.PREPARE) {
            return true;
        }
        for (ReplayStep step : work.replayPlan()) {
            if (phaseOf(step) == phase) {
                return true;
            }
        }
        // A quiet selection or authorization reset has no plan entry of its own; its NPC/vehicle/roaming
        // propagation belongs to the world-state phase.
        return phase == ReplayPhase.WORLD_STATE && (work.selection != null || work.selectionApplied);
    }

    /** Maps one per-connection step to the global phase that executes it. */
    @Nullable
    static ReplayPhase phaseOf(ReplayStep step) {
        switch (step) {
            case JOIN_WORLD:
                return ReplayPhase.SELF_STATE;
            case TRACKED_MODEL_INFO:
                return ReplayPhase.TRACKED_STATE;
            case TRACKED_ENTITIES:
            case ROAMING_FULL:
                return ReplayPhase.WORLD_STATE;
            case GRANTS:
            case NPC_DATA:
            case SYNC_REQUEST:
                return ReplayPhase.AUTHORITY;
            case CLEAR_DIRTY:
                return ReplayPhase.CLEANUP;
            default:
                return null;
        }
    }

    /** One resolved connection for the global replay; {@code failed} stops its later phases but not other peers. */
    private static final class Resolved<P> {

        final P player;
        final StartupWork work;
        boolean failed;

        Resolved(P player, StartupWork work) {
            this.player = player;
            this.work = work;
        }
    }

    /** One global replay phase, invoked once per still-resolved and still-applicable connection. */
    interface ReplayPhaseRunner<P> {

        void run(ReplayPhase phase, P player, StartupWork work);
    }

    /**
     * The global replay order. Every connection finishes a phase before the next phase starts, so a tracked peer's
     * selection/authorization is settled before any connection publishes model info.
     */
    public enum ReplayPhase {
        /** Settle selections/authorization/join state; no catalog-dependent model info or FULL may be sent here. */
        PREPARE,
        /** player-state.md:40,84. Grant and catalog publication precede the initial owner directive. */
        AUTHORITY,
        /** Publish every connection's own model info and star models. */
        SELF_STATE,
        /** Publish the model info of the players each connection tracks; every self state is already out. */
        TRACKED_STATE,
        /** Publish tracked NPC/vehicle resends and every roaming FULL. */
        WORLD_STATE,
        /** Clear dirty only for connections whose own state was published. */
        CLEANUP
    }

    /**
     * The canonical order of the per-connection replay actions, selection excluded (it is applied first). The global
     * replay runs one {@link ReplayPhase} at a time across all connections; {@link #phaseOf(ReplayStep)} maps each
     * step to its phase, so this order is also the within-phase order.
     */
    public enum ReplayStep {
        /** Send the authorization facts. */
        GRANTS,
        /** Send the server-side NPC overrides to a freshly logged-in player. */
        NPC_DATA,
        /** Ask the client to start a model sync. */
        SYNC_REQUEST,
        /** Re-send the joined player's own model info and star models. */
        JOIN_WORLD,
        /** Re-send the observed players' model info and roaming FULL to this tracker. */
        TRACKED_MODEL_INFO,
        /** Re-send NPC data and vehicle state for the entities this tracker started tracking. */
        TRACKED_ENTITIES,
        /** Publish one roaming FULL after the model info, so the report baseline matches the settled model. */
        ROAMING_FULL,
        /** Clear the EEP dirty flag now that its state was published by the replay. */
        CLEAR_DIRTY
    }

    /**
     * One connection's waiting work, snapshotted at publication. It stores no player entity on purpose: the entity
     * changes on respawn and the stale one must never be used (review 13 P2). The snapshot is consumed exactly once.
     */
    public static final class StartupWork {

        public final Object connection;
        public final boolean joinedWorld;
        public final boolean loggedIn;
        public final boolean syncRequested;
        /** Newest client selection seen while waiting, or {@code null}. */
        @Nullable
        public final Selection selection;
        /**
         * Whether the replay actually applied a queued selection or reset an unauthorized persisted one. Ordinary
         * login/join must not trigger the NPC/vehicle side effects of {@code applySelection}; only a real
         * selection-side effect sets this flag.
         */
        public boolean selectionApplied;
        public final List<TrackedPlayer> trackedPlayers;
        public final List<TrackedEntity> trackedEntities;

        private StartupWork(Object connection, boolean joinedWorld, boolean loggedIn, boolean syncRequested,
            @Nullable Selection selection, List<TrackedPlayer> trackedPlayers, List<TrackedEntity> trackedEntities) {
            this.connection = connection;
            this.joinedWorld = joinedWorld;
            this.loggedIn = loggedIn;
            this.syncRequested = syncRequested;
            this.selection = selection;
            this.trackedPlayers = trackedPlayers;
            this.trackedEntities = trackedEntities;
        }

        /**
         * The replay order. Selection is not listed because {@link #replayStartupWork} applies it before this plan;
         * grants and the directory must reach the client before the owner can resume a persisted selection.
         */
        public List<ReplayStep> replayPlan() {
            List<ReplayStep> steps = new ArrayList<>();
            if (loggedIn) {
                steps.add(ReplayStep.GRANTS);
                steps.add(ReplayStep.NPC_DATA);
                steps.add(ReplayStep.SYNC_REQUEST);
            } else if (syncRequested) {
                steps.add(ReplayStep.SYNC_REQUEST);
            }
            if (joinedWorld || loggedIn) {
                steps.add(ReplayStep.JOIN_WORLD);
            }
            if (!trackedPlayers.isEmpty()) {
                steps.add(ReplayStep.TRACKED_MODEL_INFO);
            }
            if (!trackedEntities.isEmpty()) {
                steps.add(ReplayStep.TRACKED_ENTITIES);
            }
            if (joinedWorld || loggedIn || !trackedPlayers.isEmpty()) {
                steps.add(ReplayStep.ROAMING_FULL);
            }
            // Both a first admission and a joined replacement receive their own settled state.
            if (joinedWorld || loggedIn) {
                steps.add(ReplayStep.CLEAR_DIRTY);
            }
            return steps;
        }

        /** One client selection (model + texture + the producer token that arrived with it). */
        public static final class Selection {

            public final long intentId;
            public final String modelId;
            public final String textureId;

            public final Map<String, Double> initialRoaming;
            @Nullable
            public final SetModelAndTexture.Request request;

            private Selection(long intentId, String modelId, String textureId, Map<String, Double> initialRoaming,
                @Nullable SetModelAndTexture.Request request) {
                this.request = request;
                this.initialRoaming = Map.copyOf(initialRoaming);
                this.intentId = intentId;
                this.modelId = modelId;
                this.textureId = textureId;
            }
        }

        /** A player this connection started tracking while the catalog was unpublished. */
        public static final class TrackedPlayer {

            public final UUID playerId;

            private TrackedPlayer(UUID playerId) {
                this.playerId = playerId;
            }
        }

        /** An NPC/vehicle target this connection started tracking while the catalog was unpublished. */
        public static final class TrackedEntity {

            public final int entityId;
            public final boolean npc;
            public final boolean vehicle;

            private TrackedEntity(int entityId, boolean npc, boolean vehicle) {
                this.entityId = entityId;
                this.npc = npc;
                this.vehicle = vehicle;
            }
        }
    }

    /**
     * Connection-keyed (identity) records of what still has to be sent once the catalog is published. No player
     * entity is retained: {@link #drain()} produces {@link StartupWork} snapshots, and the caller resolves the live
     * instance for each connection. A respawn therefore updates nothing here (same handler, same entry), a reconnect
     * creates a separate entry, and a logout removes this one.
     */
    static final class StartupPendingWork {

        private static final class Entry {

            boolean joinedWorld;
            boolean loggedIn;
            boolean syncRequested;
            @Nullable
            StartupWork.Selection selection;
            final Map<UUID, StartupWork.TrackedPlayer> trackedPlayers = new HashMap<>();
            final Map<Integer, StartupWork.TrackedEntity> trackedEntities = new HashMap<>();
        }

        private final IdentityHashMap<Object, Entry> entries = new IdentityHashMap<>();

        private Entry touch(Object connection) {
            Entry entry = entries.get(connection);
            if (entry == null) {
                entry = new Entry();
                entries.put(connection, entry);
            }
            return entry;
        }

        synchronized void queueJoinedWorld(Object connection) {
            touch(connection).joinedWorld = true;
        }

        synchronized void queueLogin(Object connection) {
            touch(connection).loggedIn = true;
        }

        synchronized void queueSyncRequest(Object connection) {
            touch(connection).syncRequested = true;
        }

        /**
         * Keeps the newest client selection for one connection. Ordering mirrors the live token gate: a higher intent
         * replaces, a lower one is stale, and an equal intent is only a texture-only change when the model matches.
         * Intent 0 is the tokenless legacy path, where the last packet wins - unless a token was already seen on this
         * connection.
         */
        synchronized void queueSelection(Object connection, long intentId, String modelId, String textureId) {
            queueSelection(connection, intentId, modelId, textureId, Map.of());
        }

        synchronized void queueSelection(Object connection, long intentId, String modelId, String textureId,
            Map<String, Double> initialRoaming) {
            queueSelection(connection, intentId, modelId, textureId, initialRoaming, null);
        }

        synchronized void queueSelection(Object connection, long intentId, String modelId, String textureId,
            Map<String, Double> initialRoaming, @Nullable SetModelAndTexture.Request request) {
            Entry entry = touch(connection);
            StartupWork.Selection existing = entry.selection;
            if (existing != null && (!supersedes(existing, intentId, modelId, textureId)
                || intentId > 0 && intentId == existing.intentId && !sameRequest(existing.request, request))) {
                return;
            }
            entry.selection = new StartupWork.Selection(intentId, modelId, textureId, initialRoaming, request);
        }

        private static boolean sameRequest(@Nullable SetModelAndTexture.Request previous,
            @Nullable SetModelAndTexture.Request next) {
            return previous == null ? next == null : previous.equals(next);
        }

        private static boolean supersedes(StartupWork.Selection existing, long intentId, String modelId,
            String textureId) {
            if (intentId > existing.intentId) {
                return true;
            }
            if (intentId < existing.intentId) {
                return false;
            }
            if (existing.intentId == 0L) {
                return true;
            }
            return existing.modelId.equals(modelId) && !existing.textureId.equals(textureId);
        }

        synchronized void queueTrackedPlayer(Object connection, UUID playerId) {
            touch(connection).trackedPlayers.put(playerId, new StartupWork.TrackedPlayer(playerId));
        }

        synchronized void queueTrackedEntity(Object connection, int entityId, boolean npc, boolean vehicle) {
            Entry entry = touch(connection);
            StartupWork.TrackedEntity existing = entry.trackedEntities.get(entityId);
            boolean alreadyNpc = existing != null && existing.npc;
            boolean alreadyVehicle = existing != null && existing.vehicle;
            entry.trackedEntities
                .put(entityId, new StartupWork.TrackedEntity(entityId, alreadyNpc || npc, alreadyVehicle || vehicle));
        }

        synchronized List<StartupWork> drain() {
            List<StartupWork> works = new ArrayList<>(entries.size());
            for (Map.Entry<Object, Entry> queued : entries.entrySet()) {
                works.add(snapshot(queued.getKey(), queued.getValue()));
            }
            entries.clear();
            return works;
        }

        synchronized void remove(Object connection) {
            entries.remove(connection);
        }

        synchronized void clear() {
            entries.clear();
        }

        synchronized int size() {
            return entries.size();
        }

        /** Test hook: one connection's snapshot without consuming it. */
        @Nullable
        synchronized StartupWork peek(Object connection) {
            Entry entry = entries.get(connection);
            return entry == null ? null : snapshot(connection, entry);
        }

        private static StartupWork snapshot(Object connection, Entry entry) {
            return new StartupWork(
                connection,
                entry.joinedWorld,
                entry.loggedIn,
                entry.syncRequested,
                entry.selection,
                new ArrayList<>(entry.trackedPlayers.values()),
                new ArrayList<>(entry.trackedEntities.values()));
        }
    }

    static boolean isStartupReloadingForTest() {
        return STARTUP_RELOADING.get();
    }

    static int pendingStartupWorkForTest() {
        return STARTUP_PENDING.size();
    }

    /** The validation callback performs disk work only; success/failure callbacks run on the server thread. */
    public static boolean reloadPacksAsync(Runnable validate, Consumer<Long> completed, Consumer<Throwable> failed) {
        return reloadPacksAsync(Mode.FULL, validate, completed, failed);
    }

    public static boolean reloadPacksAsync(Mode mode, Runnable validate, Consumer<Long> completed,
        Consumer<Throwable> failed) {
        return reloadPacksAsync(mode, validate, completed, failed, mode == Mode.FAST, "api");
    }

    public static boolean reloadCommandAsync(Mode mode, String source, Runnable validate, Consumer<Long> completed,
        Consumer<Throwable> failed) {
        return reloadPacksAsync(mode, validate, completed, failed, mode == Mode.FAST, source);
    }

    private static boolean reloadPacksAsync(Mode mode, Runnable validate, Consumer<Long> completed,
        Consumer<Throwable> failed, boolean allowIndexRestore, String source) {
        return reloadPacksAsync(
            mode,
            validate,
            completed,
            failed,
            allowIndexRestore,
            source,
            DeferredWork::server,
            ResourceTrace.server());
    }

    /** ClientModelCommand.java:25-43. A remote client has no server tick to consume its completion. */
    public static boolean reloadLocalPacksAsync(Consumer<Long> completed, Consumer<Throwable> failed) {
        return reloadPacksAsync(
            Mode.FULL,
            () -> {},
            completed,
            failed,
            false,
            "client-local",
            DeferredWork::client,
            ResourceTrace.client());
    }

    private static boolean reloadPacksAsync(Mode mode, Runnable validate, Consumer<Long> completed,
        Consumer<Throwable> failed, boolean allowIndexRestore, String source, Consumer<Runnable> owner,
        TraceContext trace) {
        ReloadSession session = new ReloadSession(mode, allowIndexRestore);
        boolean started = RELOAD.start(() -> {
            session.diagnostics = new ReloadDiagnostics(mode, allowIndexRestore, source);
            reloadSession = session;
        }, () -> {
            beginScanPhases();
            try (var binding = StorageTrace.batch(trace)) {
                return prepareCatalog(() -> {
                    long start = phaseStart();
                    validate.run();
                    phaseEnd("validate", start);
                    scanPacks();
                }, session);
            }
        }, candidate -> {
            long callbackStarted = 0;
            boolean complete = false;
            try {
                try (var binding = StorageTrace.batch(trace)) {
                    publishCatalog(candidate);
                    // In-flight transfers may still need old files until the next idle startup.
                    session.finish(Phase.COMPLETE, candidate.models.size());
                } finally {
                    finishScanPhases();
                }
                callbackStarted = System.nanoTime();
                completed.accept(candidate.loadTimeMillis);
                complete = true;
            } finally {
                session.diagnostics.finish(complete ? "complete" : "publication-or-callback-failed", callbackStarted);
            }
        }, failure -> {
            session.finish(Phase.FAILED, session.progress.loaded());
            finishScanPhases();
            session.diagnostics.finish("failed", 0);
            failed.accept(failure);
        }, owner);
        if (!started) ysmu.LOG.info("[YSMU-RELOAD] busy mode={} source={}", mode, source);
        return started;
    }

    public static ReloadProgress reloadProgress() {
        ReloadSession session = reloadSession;
        if (session == null)
            return new ReloadProgress(Mode.FULL, Phase.IDLE, 0, -1, 0, publishedCatalog.models.size(), 0);
        ReloadProgress progress = session.progress;
        return new ReloadProgress(
            progress.mode(),
            progress.phase(),
            progress.processed(),
            progress.total(),
            progress.reused(),
            progress.loaded(),
            progress.active() ? (System.nanoTime() - session.started) / 1_000_000L : progress.elapsedMillis());
    }

    /** Tick-owned publication. Upstream ReloadableModelCatalog.java:437-449 publishes each completed input. */
    public static void tickReloadProgress() {
        ReloadProgress progress = reloadProgress();
        if (progress.phase() == Phase.IDLE) return;
        if (progress.active() || !progress.equals(sentProgress)) {
            NetworkHandler.CHANNEL.sendToAll(new S2CReloadProgress(progress));
            sentProgress = progress;
        }
    }

    public static void cancelPendingReload() {
        RELOAD.cancel();
        STARTUP_RELOADING.set(false);
        STARTUP_PENDING_TASKS.clear();
        STARTUP_PENDING.clear();
        ReloadSession session = reloadSession;
        if (session != null && session.progress.active()) {
            session.finish(Phase.CANCELLED, publishedCatalog.models.size());
            session.diagnostics.finish("cancelled", 0);
        }
        reloadSession = null;
        sentProgress = null;
    }

    static Catalog prepareCatalog(Runnable scan) {
        return prepareCatalog(scan, null);
    }

    private static Catalog prepareCatalog(Runnable scan, ReloadSession session) {
        if (BUILDING.get() != null) {
            throw new IllegalStateException("Nested model catalog scan");
        }
        long prepareStart = phaseStart();
        Catalog candidate = new Catalog();
        candidate.session = session;
        candidate.scan = new ModelScanReport.Builder();
        ModelCacheWriter.resetBakeStats();
        long started = System.nanoTime();
        BUILDING.set(candidate);
        try {
            long scanStart = phaseStart();
            try {
                scan.run();
            } finally {
                phaseEnd("scan", scanStart);
            }
            selectModelIdentities(candidate);
            classify(candidate, Config.reloadModelAccess());
            // ReloadableModelCatalog.java:725-741 attaches the completed report to the same candidate.
            candidate.report = candidate.scan.finish();
            candidate.scan = null;
            candidate.loadTimeMillis = (System.nanoTime() - started) / 1_000_000L;
            awaitBarrier(startupBeforePublishBarrier);
            // ReloadableModelCatalog.java:468-511. Only the complete startup observation can retire cache entries.
            if (session == null || STARTUP_RELOADING.get()) pruneCaches(candidate);
            return candidate;
        } finally {
            BUILDING.remove();
            phaseEnd("prepareCatalog", prepareStart);
        }
    }

    // CatalogReconciler.java:113-116 and ReloadableModelCatalog.java:657-677,823-837. A worker finishing
    // first does not win a stable identity. Replay the published address order after all source jobs join.
    // The source index still records each input so a later scan can promote a previously shadowed file.
    private static void selectModelIdentities(Catalog candidate) {
        var ordered = new TreeMap<CatalogLocation, String>();
        for (String name : candidate.modelSources.keySet()) {
            var location = registeredLocation(candidate, name);
            if (location != null) ordered.put(location, name);
        }
        // CatalogReconciler.java:71-74,213-217 reserves even an unavailable built-in's identity.
        var reserved = BuiltinModelIndex.shipped()
            .reservedIdentities();
        var accepted = new HashMap<ModelId, CatalogLocation>();
        for (var entry : ordered.entrySet()) {
            String name = entry.getValue();
            var identity = ServerModelSelectors.identity(candidate.declarations.get(name));
            if (identity == null) continue;
            var location = entry.getKey();
            var builtin = reserved.get(identity);
            var winner = builtin != null && effectiveRoot(candidate.modelSources.get(name)) != CatalogRootKind.BUILTIN
                ? ServerModelSelectors.location(CatalogRootKind.BUILTIN, builtin)
                : accepted.putIfAbsent(identity, location);
            if (winner == null) continue;
            var source = candidate.modelSources.remove(name);
            candidate.models.remove(name);
            candidate.syncModels.remove(name);
            candidate.declarations.remove(name);
            candidate.modelConflicts.incrementAndGet();
            candidate.scan.conflict(source.rootKind, source.relativePath);
            ysmu.LOG.warn("Duplicate model identity {} at {} conflicts with {}", identity, location, winner);
        }
    }

    /**
     * RestrictedModelPolicy.java:57-76 and ServerModelService.java:121-135. The full scan and the index-hit
     * path share this step. Only the winning source's address and stable identity can classify a registration.
     * The old auth directory remains a restricted source for installed 1.7 packs.
     */
    private static void classify(Catalog candidate, @Nullable Config.ModelAccess access) {
        candidate.access = access;
        if (access == null) {
            // A failed access configuration excludes every user entry, without proving any was deleted.
            candidate.confirmsAbsence = false;
            candidate.modelSources.values()
                .removeIf(source -> effectiveRoot(source) != CatalogRootKind.BUILTIN);
            candidate.models.keySet()
                .retainAll(candidate.modelSources.keySet());
            candidate.syncModels.keySet()
                .retainAll(candidate.modelSources.keySet());
            candidate.declarations.keySet()
                .retainAll(candidate.modelSources.keySet());
            candidate.packSources.values()
                .removeIf(source -> effectiveRoot(source) != CatalogRootKind.BUILTIN);
            candidate.packs.keySet()
                .retainAll(candidate.packSources.keySet());
            return;
        }
        var policy = access.policy();
        if (policy.isEmpty()) return;
        candidate.modelSources.forEach((name, source) -> {
            CatalogRootKind kind = effectiveRoot(source);
            if (kind != CatalogRootKind.CUSTOM && kind != CatalogRootKind.GLOBAL) return;
            var location = registeredLocation(candidate, name);
            var identity = ServerModelSelectors.identity(candidate.declarations.get(name));
            if (policy.restricted(location == null ? null : location.value(), identity))
                source.access = CatalogAccess.AUTHORIZED;
        });
    }

    static void publishCatalog(Catalog candidate) {
        long start = phaseStart();
        try {
            // CatalogSnapshot.java:19-49,118-156. Only a completed catalog owns a fixed lookup index.
            candidate.publishedSelectors = candidate.confirmsAbsence ? indexSelectors(candidate) : null;
            if (candidate.access != null) Config.RESTRICTED_AUTH = candidate.access.restrictedAuth();
            publishedCatalog = candidate;
            LAST_LOAD_TIME_MS = candidate.loadTimeMillis;
            ysmu.LOG.info(
                "[YSMU-PERF] cold bake legacyWrites={} legacyReuses={} openYsmWrites={} openYsmReuses={} models={} elapsedMs={}",
                ModelCacheWriter.legacyWrites(),
                ModelCacheWriter.legacyReuses(),
                ModelCacheWriter.openYsmWrites(),
                ModelCacheWriter.openYsmReuses(),
                candidate.models.size(),
                candidate.loadTimeMillis);
        } finally {
            phaseEnd("publish", start);
        }
        var listener = localCatalogListener;
        if (listener != null) {
            try {
                listener.run();
            } catch (RuntimeException failure) {
                ysmu.LOG.warn("Cannot schedule client refresh for the published model catalog", failure);
            }
        }
    }

    private static void scanPacks() {
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SCAN) {
            ysmu.LOG.info("[YSMU-MODEL] ===== Starting model reload =====");
            ysmu.LOG.info("[YSMU-MODEL] CUSTOM dir: {} (exists={})", CUSTOM, Files.isDirectory(CUSTOM));
            ysmu.LOG.info("[YSMU-MODEL] BUILT dir: {} (exists={})", BUILT, Files.isDirectory(BUILT));
        }
        long scanPacksStart = System.nanoTime();
        long start = phaseStart();
        clearModelCaches();
        phaseEnd("clearCaches", start);
        start = phaseStart();
        createConfigDirectories();
        phaseEnd("scanCreateDirs", start);
        // M1：内置模型只有 assets/ysmu/builtin/ 一个来源根；契约指纹未变且契约路径齐全时跳过"清空 + 整树解压"
        // （决策 D7/D8，见 extractBuiltinModels 的 javadoc）。
        start = phaseStart();
        extractBuiltinModels();
        phaseEnd("builtinExtract", start);
        long extracted = System.nanoTime();
        // CatalogReconciler.java:95-119 uses one inventory for coverage and discovery. Finish writing
        // the 1.7-only notice before capture, including on first extraction or after a notice change.
        start = phaseStart();
        initBuiltNoticeFile(BUILT);
        phaseEnd("notice", start);
        long noticed = System.nanoTime();
        // 契约校验刻意放在解压**之后**、且不塞进 extractBuiltinModels 内部：将来"内容未变则跳过整树解压"的优化
        // 落进那个方法时，被跳过的那一轮照样有人报多余/缺失文件（见 verifyBuiltinModelIndex 的 javadoc）。
        start = phaseStart();
        var verifiedBuiltin = verifyBuiltinModelIndex();
        phaseEnd("builtinVerify", start);
        long verified = System.nanoTime();
        start = phaseStart();
        rebuildModelCaches(verifiedBuiltin);
        phaseEnd("rebuild", start);
        long rebuilt = System.nanoTime();
        ysmu.LOG.info(
            "[YSMU-PERF] reload phases builtinExtractMs={} verifyMs={} scanMs={} totalMs={}",
            (extracted - scanPacksStart) / 1_000_000L,
            (verified - noticed) / 1_000_000L,
            // Preserve the aggregate scanMs bucket, which has always included the notice.
            ((rebuilt - verified) + (noticed - extracted)) / 1_000_000L,
            (rebuilt - scanPacksStart) / 1_000_000L);
        // Live reloads retain old content-addressed files: existing transfers may still hold the old catalog.
        // Startup prunes them before any player can start a transfer. Never do disk pruning on the owner tick.
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SCAN) {
            ysmu.LOG.info("[YSMU-MODEL] ===== Model reload complete =====");
            ysmu.LOG.info("[YSMU-MODEL] CACHE_NAME_INFO size: {}", CACHE_NAME_INFO.size());
            ysmu.LOG.info("[YSMU-MODEL] OPEN_YSM_SYNC_INFO size: {}", OPEN_YSM_SYNC_INFO.size());
            ysmu.LOG.info("[YSMU-MODEL] PACKS size: {}", PACKS.size());
            if (!CACHE_NAME_INFO.isEmpty()) {
                ysmu.LOG.info("[YSMU-MODEL] Cached model IDs: {}", CACHE_NAME_INFO.keySet());
            }
        }
    }

    private static void pruneCaches(Catalog candidate) {
        long start = phaseStart();
        try {
            // ManagedContainer.java:198-213,245-265 and ReloadableModelCatalog.java:468-511.
            // This port prunes before publishing. A replaced model can have the same location
            // in both catalogs while the live session still needs its previous container.
            var live = publishedCatalog;
            var models = new ArrayList<>(candidate.models.values());
            models.addAll(live.models.values());
            var syncModels = new ArrayList<>(candidate.syncModels.values());
            syncModels.addAll(live.syncModels.values());
            int removed = CacheMaintenance.finishStartupScan(
                candidate.access != null && candidate.indexPublished,
                candidate.access != null ? candidate.globalPublication : null,
                candidate.report,
                models,
                syncModels);
            SCAN_PHASES.pruneRemoved(removed);
        } catch (Exception | LinkageError e) {
            ysmu.LOG.warn("Failed to prune stale model caches, retaining retired ownership for a future startup", e);
        } finally {
            phaseEnd("prune", start);
        }
    }

    /**
     * 把三张登记表与来源表恢复成"还没扫描"的状态。{@code reloadPacks()} 每次开局调用它；包内同样可见，因为
     * 同包的回归用例需要一个能和 reload 起点一样的复位点（用例之间共享静态表，不复位就会互相污染）。
     */
    static void clearModelCaches() {
        Catalog current = catalog();
        current.publishedSelectors = null;
        current.confirmsAbsence = false;
        current.models.clear();
        current.syncModels.clear();
        current.packs.clear();
        // phase78: 声明快照与服务端登记同生共死。reload 会重建整张表；索引命中路径会重新交进同一份声明
        // （ModelIndexCache 持久化了它），所以清空不会让命中与完整路径分叉。
        current.declarations.clear();
        // 第 6 项：来源表与冲突计数与登记表同生共死，每轮 reload 从零开始（上游每次选记录都重建一份 Selection）。
        current.modelSources.clear();
        current.packSources.clear();
        current.modelConflicts.set(0);
        current.packConflicts.set(0);
    }

    private static void createConfigDirectories() {
        createFolder(FOLDER);
        createFolder(BUILT);
        createFolder(CUSTOM);
        createFolder(AUTH);
        createFolder(EXPORT);

        createFolder(CACHE);
        createFolder(CACHE_SERVER);
        createFolder(CACHE_CLIENT);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // 来源优先级：同名模型/同名包的唯一裁决点（第 6 项）
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * 扫描根的显式优先级，数值越小越优先。
     *
     * <p>
     * 上游对应物是 {@code ReloadableModelCatalog.rootPriority}
     * （{@code model/catalog/ReloadableModelCatalog.java:636-642}）：{@code BUILTIN 0 / AUTH 1 / CUSTOM 2}。
     * 全部三档现在都有扫描根了：{@link CatalogRootKind#BUILTIN} 是 {@link #BUILT}、
     * {@link CatalogRootKind#AUTH} 是 {@link #AUTH}、{@link CatalogRootKind#CUSTOM} 是 {@link #CUSTOM} 加内置根里
     * 未被契约声明的目录。编号保持上游那张表，不重新编号。
     * </p>
     *
     * <p>
     * 内置身份 = 扫描根是 {@link #BUILT} <b>且</b>该模型被随 jar 发布的契约
     * {@code assets/ysmu/builtin-index.json} 声明过（{@link BuiltinModelIndex#declaredInternalIds()}）。契约不可读
     * 时退回"只看扫描根"并 warn 一次：宁可把内置当内置，也不能因为契约缺失让内置输给用户域——那正是本项要固定
     * 的结果。用户手放在 {@code config/ysmu/builtin} 里、契约没声明的目录因此<b>不是</b>内置模型（第 10 项的
     * 要求），它们按 {@link #PRIORITY_CUSTOM} 参与裁决。
     * </p>
     */
    private static final int PRIORITY_BUILTIN = 0;
    /**
     * auth 根排在 custom 之前，于是同相对路径的 auth 候选胜过 custom（上游"同一路径的 auth 候选优先于 custom"，
     * {@code docs/architecture/model-management/catalog-and-sources.md:25}）。权限只影响能否选用，不影响谁能赢这个
     * id：把模型从 custom 移进 auth 不会因为"多了一层限制"而输给留在 custom 里的同名模型。
     */
    private static final int PRIORITY_AUTH = 1;
    private static final int PRIORITY_CUSTOM = 2;

    /** 一个已登记来源：磁盘路径 + 优先级 + 扫描根内相对路径（上游 {@code CatalogRecord} 的 location 半边）。 */
    private static final class RegisteredSource {

        final Path source;
        final int priority;
        /** 排序键的一半：上游 {@code CatalogModelLocation.path()}，相对扫描根、{@code /} 分隔。 */
        final String relativePath;
        /** The physical scan root is also used for the 1.7 legacy auth directory. */
        final CatalogRootKind rootKind;
        /** Finalized on the isolated candidate before its volatile publication. */
        CatalogAccess access;

        RegisteredSource(Path source, int priority, String relativePath, CatalogRootKind rootKind) {
            this.source = source;
            this.priority = priority;
            this.relativePath = relativePath;
            this.rootKind = rootKind;
            this.access = rootKind == CatalogRootKind.AUTH ? CatalogAccess.AUTHORIZED : CatalogAccess.PUBLIC;
        }
    }

    /** 契约不可读只提示一次（契约本身在进程内不会变）。 */
    private static volatile boolean builtinContractWarningLogged;

    /**
     * 登记一个模型。四个扫描器（{@code OpenYsmFormat} / {@code YsmFormat} / {@code FolderFormat} /
     * {@code ZipModelFormat}）与索引命中路径（{@code ModelIndexCache.restoreIfHit}）都必须走这里，取代原先各自的裸
     * {@code CACHE_NAME_INFO.put}。
     *
     * <h2>裁决规则</h2>
     * <ol>
     * <li>同名冲突按来源优先级裁决：{@code BUILTIN(0)} 胜 {@code CUSTOM(2)}。最终结果与今天一致（内置排在扫描
     * 顺序最后，本来是"后扫的赢"），但从"顺序碰巧"变成"与顺序无关的显式判定"。最典型的是 {@code default}：
     * {@code config/ysmu/custom/default} 是旧安装残留的扁平模型，{@code config/ysmu/builtin/default} 才是新的
     * {@code ysm.json} 包，内置必须赢。</li>
     * <li>同优先级按<b>扫描根内相对路径升序取先者</b>：上游 {@code ReloadableModelCatalog.selectRecords:602-642}
     * 的排序键就是 {@code comparingInt(rootPriority).thenComparing(location.path())}（{@code :607-610}），记录在
     * 前先占位、后面的记冲突丢弃。于是 {@code custom/example/} 排 {@code custom/example.ysm} 之前、目录赢，
     * 与登记顺序无关。</li>
     * <li>同名但来源不同时一律 {@code ysmu.LOG.warn} 一条带两个来源路径与两个优先级的冲突日志（上游记
     * {@code ModelScanError}，消息原文是 {@code "Catalog source conflicts with a selected model"}
     * ，{@code :624-628}）；{@link #modelConflictCount()} 给诊断读本轮条数。</li>
     * <li>同一磁盘来源的第二次登记是"补齐"，不是冲突：{@code OpenYsmFormat} 先登记 legacy 半边、拿到 17 载荷后
     * 再登记一次。上游一个 location 只有一条记录，所以这里也不产生第二条冲突。</li>
     * <li>赢家<b>同时</b>写 {@link #CACHE_NAME_INFO} 与 {@link #OPEN_YSM_SYNC_INFO}：赢了但没有 17 载荷时清掉旧
     * 的，避免两张表指向两个不同的模型（AGENTS.md 记录过这个隐患）。</li>
     * </ol>
     *
     * <p>
     * 排序键完全相等（同优先级 + 同相对路径）时保留先登记者：上游一个 rootKind 下不会有两条同路径记录，
     * 本仓的 {@link #PRIORITY_CUSTOM} 同时覆盖 {@code custom} 与内置根里未被契约声明的目录，所以这种情况只在本仓
     * 存在；按上游"先者胜、后者丢弃"的形态处理。
     * </p>
     *
     * @param modelId      登记键（{@code ModelIdUtil.getInternalModelId} 的内部 id）
     * @param info         传统缓存登记；{@code null} 表示这次没产出模型（写缓存失败），整条不登记——与改前一致
     * @param syncInfo     17 通道载荷，可为 {@code null}
     * @param source       磁盘来源（模型目录或 {@code .ysm} 文件）
     * @param scanRoot     来源所属扫描根（{@link #CUSTOM}、{@link #AUTH} 或 {@link #BUILT}）
     * @param declarations 模型自带的设置声明快照；可为 {@code null}（"这次调用没有声明可存"，等价于该赢家没有声明）
     */
    public static synchronized void registerModel(String modelId, ServerModelInfo info, OpenYsmSyncInfo syncInfo,
        Path source, Path scanRoot, @Nullable ConfigDeclarations declarations) {
        SCAN_PHASES.noteModel(modelId);
        if (modelId == null || info == null || source == null) {
            return;
        }
        CatalogRootKind rootKind = rootKindOf(scanRoot);
        int priority = priorityOf(rootKind, scanRoot, modelId);
        Catalog current = catalog();
        if (!claim(
            "model",
            modelId,
            priority,
            rootKind,
            source,
            scanRoot,
            current.modelSources,
            current.modelConflicts)) {
            return;
        }
        // Direct 1.7 registrations outside a scan must not retain an earlier snapshot.
        current.publishedSelectors = null;
        current.models.put(modelId, info);
        if (syncInfo != null) {
            current.syncModels.put(modelId, syncInfo);
        } else {
            current.syncModels.remove(modelId);
        }
        // 声明与登记同生共死、且只存赢家的那份：赢家没有声明时清掉（reload 开始时整表已清空，这里是同一轮内
        // "OpenYSM 先 legacy 半边、再补 17 载荷"两次调用都带同一份声明的防御）。
        if (declarations != null) {
            current.declarations.put(modelId, declarations);
        } else {
            current.declarations.remove(modelId);
        }
    }

    /**
     * 旧签名（不含声明快照）：等价于 {@code registerModel(..., (ConfigDeclarations) null)}，保留给尚未接上声明的
     * 调用方与既有用例；生产扫描器与索引命中路径都走带声明的新重载。
     */
    public static void registerModel(String modelId, ServerModelInfo info, OpenYsmSyncInfo syncInfo, Path source,
        Path scanRoot) {
        registerModel(modelId, info, syncInfo, source, scanRoot, null);
    }

    /**
     * 登记一个包根清单（{@code ysm-pack.json} 的名字/描述/封面）。规则与 {@link #registerModel} 同一套，只是包根
     * 不参与内置契约：{@code builtin-index.json} 只列<b>模型</b>路径（上游 {@code BuiltinModelIndex} 的
     * {@code models} 数组同理），所以包根只看扫描根。
     */
    public static void registerPack(String hierarchy, ServerPackData pack, Path source, Path scanRoot) {
        if (hierarchy == null || pack == null || source == null) {
            return;
        }
        CatalogRootKind rootKind = rootKindOf(scanRoot);
        int priority = rootKind == CatalogRootKind.AUTH ? PRIORITY_AUTH
            : rootKind == CatalogRootKind.BUILTIN ? PRIORITY_BUILTIN : PRIORITY_CUSTOM;
        Catalog current = catalog();
        if (claim(
            "model pack",
            hierarchy,
            priority,
            rootKind,
            source,
            scanRoot,
            current.packSources,
            current.packConflicts)) {
            current.packs.put(hierarchy, pack);
        }
    }

    /** 本轮 reload 里被覆盖或丢弃的同名模型条数（上游把每一条记成一个 {@code ModelScanError}）。 */
    public static int modelConflictCount() {
        return catalog().modelConflicts.get();
    }

    /** 包清单那半边的计数，口径同 {@link #modelConflictCount()}。 */
    public static int packConflictCount() {
        return catalog().packConflicts.get();
    }

    /**
     * 该 id 是否由内置那份提供服务：登记表里生效来源的优先级是 {@link #PRIORITY_BUILTIN}。拼写规范化与
     * {@link #hasModel(ResourceLocation)} 同一套（裸磁盘名、{@code ysmu:} 全名、{@code _name_<hex>} 内部 id），
     * 因为调用方（{@code api/ModelAuthorization}）拿到的可能是其中任一种。
     */
    public static boolean isBuiltinModel(ResourceLocation modelId) {
        if (modelId == null) {
            return false;
        }
        String path = modelId.getResourcePath();
        if (isBuiltinRegistration(path) || isBuiltinRegistration(modelId.toString())) {
            return true;
        }
        return isBuiltinRegistration(ModelIdUtil.getInternalModelId(path))
            || isBuiltinRegistration(ModelIdUtil.getInternalModelId(modelId.toString()));
    }

    private static boolean isBuiltinRegistration(String modelId) {
        RegisteredSource registered = catalog().modelSources.get(modelId);
        return registered != null && registered.priority == PRIORITY_BUILTIN;
    }

    /** 该扫描根是不是内置运行时落点 {@link #BUILT}（两边都按绝对规范化路径比）。 */
    public static boolean isBuiltinRoot(Path scanRoot) {
        return scanRoot != null && BUILT.toAbsolutePath()
            .normalize()
            .equals(
                scanRoot.toAbsolutePath()
                    .normalize());
    }

    /**
     * 该 (扫描根, 模型 id) 是否算内置。契约不可读（{@link BuiltinModelIndex#declaredInternalIds()} 为空）时只看
     * 扫描根并 warn 一次；否则必须被契约声明过——这正是"用户手放在 {@code config/ysmu/builtin} 里的多余文件不算
     * 内置"的判定。
     */
    public static boolean isBuiltinOrigin(Path scanRoot, String modelId) {
        if (!isBuiltinRoot(scanRoot)) {
            return false;
        }
        Set<String> declared = BuiltinModelIndex.declaredInternalIds();
        if (declared.isEmpty()) {
            if (!builtinContractWarningLogged && BuiltinModelIndex.fingerprintHex() == null) {
                builtinContractWarningLogged = true;
                ysmu.LOG.warn(
                    "Built-in model contract {} is unreadable, so every model under {} is treated as built-in by "
                        + "scan root (the built-in copy keeps winning same-id conflicts)",
                    BuiltinModelIndex.RESOURCE_PATH,
                    BUILT);
            }
            return true;
        }
        return declared.contains(modelId);
    }

    /**
     * 同名来源的裁决点，也是唯一写候选目录来源表的地方。
     *
     * @return 这次登记是否生效（{@code false} = 保留已登记的那份）
     */
    private static boolean claim(String kind, String key, int priority, CatalogRootKind rootKind, Path source,
        Path scanRoot, Map<String, RegisteredSource> sources, AtomicInteger conflicts) {
        Path normalized = source.toAbsolutePath()
            .normalize();
        String relativePath = relativePathOf(scanRoot, source);
        RegisteredSource existing = sources.get(key);
        if (existing == null || existing.source.equals(normalized)) {
            // 首次登记，或同一磁盘来源的第二次登记（OpenYsmFormat 先 legacy 半边、再补 17 载荷）＝补齐。
            sources.put(key, new RegisteredSource(normalized, priority, relativePath, rootKind));
            return true;
        }
        conflicts.incrementAndGet();
        boolean wins = compareRank(priority, relativePath, existing) < 0;
        Catalog candidate = BUILDING.get();
        if (candidate != null) {
            candidate.scan.conflict(wins ? existing.rootKind : rootKind, wins ? existing.relativePath : relativePath);
        }
        // 上游同一句话："Catalog source conflicts with a selected model"（ReloadableModelCatalog:626-627）；
        // 这里连两个来源路径与两个优先级一起打，才能不看代码就定位是哪一个目录赢了。
        ysmu.LOG.warn(
            "Catalog source conflicts with a selected {}: '{}' already comes from {} (priority {}); {} {} (priority {})",
            kind,
            key,
            existing.source,
            existing.priority,
            wins ? "replacing it with" : "discarding",
            normalized,
            priority);
        if (wins) {
            sources.put(key, new RegisteredSource(normalized, priority, relativePath, rootKind));
        }
        return wins;
    }

    /**
     * 来源所属的扫描根，即上游 {@code ModelSourceResolver} 从目录名得出的 {@code CatalogRootKind}：三个已知根按
     * 绝对规范化路径比较，其余（不认识的根、{@code null}）一律当 {@link CatalogRootKind#CUSTOM}——那是最宽松的
     * 一档（PUBLIC），不会因为一个路径没被认出来就意外把模型变成受限。
     */
    static CatalogRootKind rootKindOf(Path scanRoot) {
        if (isGlobalRoot(scanRoot)) return CatalogRootKind.GLOBAL;
        if (isBuiltinRoot(scanRoot)) {
            return CatalogRootKind.BUILTIN;
        }
        if (isAuthRoot(scanRoot)) {
            return CatalogRootKind.AUTH;
        }
        return CatalogRootKind.CUSTOM;
    }

    /**
     * 该扫描根的优先级。{@link CatalogRootKind#BUILTIN} 里那些契约没声明的目录退回 {@link #PRIORITY_CUSTOM}
     * （第 10 项："用户手放进内置目录的目录不算内置"），那与权限无关——{@code BUILTIN} 与 {@code CUSTOM} 的
     * {@code accessPolicy} 都是 PUBLIC。
     */
    private static int priorityOf(CatalogRootKind rootKind, Path scanRoot, String modelId) {
        if (rootKind == CatalogRootKind.AUTH) {
            return PRIORITY_AUTH;
        }
        if (rootKind == CatalogRootKind.BUILTIN) {
            return isBuiltinOrigin(scanRoot, modelId) ? PRIORITY_BUILTIN : PRIORITY_CUSTOM;
        }
        return PRIORITY_CUSTOM;
    }

    /** 该扫描根是不是受限根 {@link #AUTH}（两边都按绝对规范化路径比）。 */
    public static boolean isAuthRoot(Path scanRoot) {
        return scanRoot != null && AUTH.toAbsolutePath()
            .normalize()
            .equals(
                scanRoot.toAbsolutePath()
                    .normalize());
    }

    /**
     * Reads the published classification for the winning source, including RestrictedModelList.
     *
     * <p>
     * 拼写规范化与 {@link #isBuiltinModel(ResourceLocation)} 同一套（裸磁盘名、{@code ysmu:} 全名、
     * {@code _name_<hex>} 内部 id），因为调用方拿到的可能是其中任一种。未知模型返回
     * {@link CatalogAccess#PUBLIC}：服务端没有它的来源，也就无从说它受限；这一条同时保证客户端本地
     * {@code /ysmclient load} 注册的模型不会被授权判定挡住（见 {@code api/ModelAuthorization} 的说明）。
     * </p>
     */
    public static CatalogAccess accessOf(ResourceLocation modelId) {
        var source = registeredSource(modelId);
        return source == null ? CatalogAccess.PUBLIC : source.access;
    }

    /** Whether the current publication requires a grant for this model. */
    public static boolean isAuthModel(ResourceLocation modelId) {
        return accessOf(modelId) == CatalogAccess.AUTHORIZED;
    }

    /** CatalogCardActions.java:18-22 takes the registered source, never a path reconstructed from a display name. */
    @Nullable
    public static Path registeredModelSource(ResourceLocation modelId) {
        var entry = registeredSource(modelId);
        return entry != null && (entry.rootKind == CatalogRootKind.CUSTOM || entry.rootKind == CatalogRootKind.GLOBAL)
            ? entry.source
            : null;
    }

    @Nullable
    private static RegisteredSource registeredSource(ResourceLocation modelId) {
        if (modelId == null) return null;
        var sources = catalog().modelSources;
        var entry = sources.get(modelId.getResourcePath());
        if (entry == null) entry = sources.get(modelId.toString());
        if (entry == null) entry = sources.get(ModelIdUtil.getInternalModelId(modelId.getResourcePath()));
        if (entry == null) entry = sources.get(ModelIdUtil.getInternalModelId(modelId.toString()));
        return entry;
    }

    @Nullable
    public static CatalogRootKind registeredRootKind(String modelId) {
        RegisteredSource registered = catalog().modelSources.get(modelId);
        return registered == null ? null : effectiveRoot(registered);
    }

    private static CatalogRootKind effectiveRoot(RegisteredSource registered) {
        return registered.rootKind == CatalogRootKind.BUILTIN && registered.priority != PRIORITY_BUILTIN
            ? CatalogRootKind.CUSTOM
            : registered.rootKind;
    }

    /** ModelSourceDiscovery.java:58-65. The public address includes the original case and file extension. */
    @Nullable
    public static CatalogLocation registeredLocation(String modelId) {
        return registeredLocation(catalog(), modelId);
    }

    @Nullable
    static CatalogLocation registeredLocation(Catalog current, String modelId) {
        var registered = current.modelSources.get(modelId);
        if (registered == null) return null;
        try {
            return ServerModelSelectors.location(effectiveRoot(registered), registered.relativePath);
        } catch (IllegalArgumentException invalid) {
            // A legacy registration outside the scan root is not a public catalog address.
            return null;
        }
    }

    /** Resolve suggestions and commands against a single published catalog, even during reload. */
    public static ServerModelSelectors selectors() {
        return selectors(catalog());
    }

    static ServerModelSelectors selectors(Catalog current) {
        var index = current.publishedSelectors;
        return index == null ? indexSelectors(current) : index;
    }

    private static ServerModelSelectors indexSelectors(Catalog current) {
        return new ServerModelSelectors(
            current.models.keySet(),
            current.declarations,
            id -> registeredLocation(current, id));
    }

    @Nullable
    static Path exportSource(Catalog current, String modelId) {
        var registered = current.modelSources.get(modelId);
        return registered == null || effectiveRoot(registered) == CatalogRootKind.BUILTIN ? null : registered.source;
    }

    /**
     * 读取完整已发布目录中所有受限模型的登记键，包括配置规则与旧版授权目录（上游
     * {@code CatalogSnapshot.byModelId} 里 {@code access == AUTHORIZED} 那些条目）。菜单与诊断用；
     * 集合按登记表实时算，所以 reload 之后立刻正确。
     */
    public static Set<String> authModelIds() {
        Set<String> ids = new TreeSet<>();
        for (Map.Entry<String, RegisteredSource> entry : catalog().modelSources.entrySet()) {
            if (entry.getValue().access == CatalogAccess.AUTHORIZED) {
                ids.add(entry.getKey());
            }
        }
        return ids;
    }

    /**
     * 上游的排序键：先优先级，再相对路径升序（{@code ReloadableModelCatalog.selectRecords:607-610}）。返回负值表示
     * 新来源排在已登记者前面、应当接替它；相等（同优先级 + 同相对路径）返回 0，由调用方保留先登记者——上游"先者
     * 占位、后者记冲突丢弃"的同一形态。
     */
    private static int compareRank(int priority, String relativePath, RegisteredSource existing) {
        int byPriority = Integer.compare(priority, existing.priority);
        return byPriority != 0 ? byPriority : relativePath.compareTo(existing.relativePath);
    }

    /**
     * 来源在扫描根内的相对路径（{@code /} 分隔）——上游 {@code CatalogModelLocation.path()} 的对应物，同名冲突的
     * 次级排序键。来源不在根下时退回整条绝对路径，保证排序仍然确定（不返回 null）。
     */
    private static String relativePathOf(Path scanRoot, Path source) {
        Path normalized = source.toAbsolutePath()
            .normalize();
        if (scanRoot != null) {
            try {
                return scanRoot.toAbsolutePath()
                    .normalize()
                    .relativize(normalized)
                    .toString()
                    .replace('\\', '/');
            } catch (IllegalArgumentException notRelative) {
                // 不同盘符等情形：落到下面的整条路径。
            }
        }
        return normalized.toString();
    }

    private static void rebuildModelCaches(@Nullable ModelScanWork.ScanTree verifiedBuiltin) {
        // M-18:单个模型/单个扫描器失败不得让整次 reload 中断；每一步单独兜底。
        // 包清单先扫：它只读 ysm-pack.json/png，既不影响下面的模型登记，也让 GUI 的文件夹格子在模型到达前
        // 就已有名字与封面。
        //
        // M1/D9:扫描顺序只是<b>执行顺序</b>，不再是重复 modelId 的胜负规则——四个扫描器都从
        // {@link #registerModel} 走，胜负由 {@link #PRIORITY_BUILTIN}/{@link #PRIORITY_AUTH}/{@link #PRIORITY_CUSTOM}
        // 显式裁决（内置赢，auth 胜过同路径的 custom，与顺序无关；同优先级保持"后扫的赢"，见 registerModel 的
        // javadoc 第 2 条）。builtin 仍排在 custom 之后，因为 registerModel 的"同一磁盘来源补齐"与各扫描器的去重
        // （FolderFormat 的 hasOpenYsmRegistration）都建立在"OpenYSM 先于 legacy、custom 先于 builtin"这个既有顺序上。
        // auth 插在 custom 与 builtin 之间，与上游 reloadableSources() 的 [CUSTOM, AUTH] 顺序一致（ReloadableModelCatalog
        // 的优先级表与扫描顺序无关，所以这个位置只影响日志与执行耗时）。
        //
        // 索引侧车（ModelIndexCache）把 cache step 包起来：它为真时各扫描器会跳过已经烘过的源。它任何时候都
        // 只是加速 —— 未命中、索引文件缺失/损坏/版本不符、缓存文件不在，都照旧走下面的完整路径，
        // 所以没有索引时的行为与加它之前逐字节一致。侧车按 (扫描器, 根目录名) 记条目，所以多出来的 auth 根
        // 自动拥有自己的一格，不需要提升 INDEX_VERSION。
        ReloadSession session = catalog().session;
        if (session != null) session.update(Phase.DISCOVERING, 0, -1, 0, 0);
        long start = phaseStart();
        ModelIndexCache.beginReload(session == null || session.allowIndexRestore);
        phaseEnd("indexBegin", start);
        long scanWorkStart = System.nanoTime();
        // The first observer call is the post-discovery barrier (ModelScanWork.execute:148), so it marks the
        // discovery/processing split without adding a hook to the worker pool.
        long[] discoveryEnd = { 0L };
        Path global = globalModels;
        try {
            ModelScanWork.execute(() -> {
                // ModelCatalogSources.java:36-42. The optional region precedes local user models.
                if (global != null) cacheRoot("global", global);
                cacheRoot("custom", CUSTOM);
                cacheRoot("auth", AUTH);
                cacheRoot("builtin", BUILT, verifiedBuiltin);
            }, counts -> {
                if (discoveryEnd[0] == 0L) {
                    discoveryEnd[0] = System.nanoTime();
                }
                SCAN_PHASES.sources(counts.total(), counts.reused());
                if (session != null) session.update(
                    Phase.PROCESSING,
                    counts.processed(),
                    counts.total(),
                    counts.reused(),
                    catalog().models.size());
            });
            if (session != null) session.finish(Phase.FINALIZING, catalog().models.size());
        } finally {
            long scanWorkEnd = System.nanoTime();
            SCAN_PHASES.add("scanWork", scanWorkEnd - scanWorkStart);
            if (discoveryEnd[0] != 0L) {
                SCAN_PHASES.add("discovery", discoveryEnd[0] - scanWorkStart);
                SCAN_PHASES.add("processing", scanWorkEnd - discoveryEnd[0]);
            }
            // Capture LoadingPerf before commitReload: ModelIndexCache.save resets the same counters for its own log.
            SCAN_PHASES.loadingPerf(LoadingPerf.snapshot());
            // 与 beginReload 成对：合并本轮记录并原子落盘，失败只 warn。
            long commitStart = phaseStart();
            var candidate = catalog();
            var report = candidate.scan == null ? ModelScanReport.empty() : candidate.scan.finish();
            var result = global == null ? ModelIndexCache.finalizeObservedCatalog(report, BUILT, CUSTOM, AUTH)
                : ModelIndexCache.finalizeObservedCatalog(report, BUILT, global, CUSTOM, AUTH);
            candidate.indexPublished = result.indexPublished();
            candidate.globalPublication = result.global();
            candidate.confirmsAbsence = result.confirmsAbsence();
            phaseEnd("indexCommit", commitStart);
        }
    }

    /**
     * 一个扫描根的四个扫描器步骤。顺序仍是"OpenYSM 先于 legacy"——这是同一磁盘来源去重与"补齐"登记的前提
     * （{@code FolderFormat} 的 {@code hasOpenYsmRegistration}），与根的权限分类无关。ZIP 步骤排在 OpenYSM 之后：
     * 它是 raw archive，与 raw directory 同一层（上游 {@code ModelSourceResolver} 对目录和 archive 只跑一个
     * resolver），只影响日志顺序，不影响同名裁决（见 {@link #registerModel}）。
     */
    private static void cacheRoot(String label, Path root) {
        cacheRoot(label, root, null);
    }

    private static void cacheRoot(String label, Path root, @Nullable ModelScanWork.ScanTree verified) {
        // 评审 13：一个根只 capture 一次目录树，五个发现器共享；每个发现器仍按原 visitor 语义回放。
        long start = phaseStart();
        try {
            ModelScanWork.withScanTree(root, verified, () -> {
                runCacheStep(root, label, "packs", "packs (" + label + ")", () -> PackFormat.cacheAllPacks(root));
                runCacheStep(root, label, "openysm", "OpenYSM (" + label + ")", () -> {
                    OpenYsmFormat.cacheAllModels(root);
                    ModelScanWork
                        .submit(null, () -> ModelIndexCache.scanCompleted(ModelIndexCache.Scanner.OPEN_YSM, root));
                });
                runCacheStep(root, label, "zip", "zip (" + label + ")", () -> {
                    ZipModelFormat.cacheAllModels(root);
                    ModelScanWork.submit(null, () -> ModelIndexCache.scanCompleted(ModelIndexCache.Scanner.ZIP, root));
                });
                runCacheStep(root, label, "legacy", "legacy (" + label + ")", () -> cacheAllModels(root));
            });
        } finally {
            phaseEnd("root." + label, start);
        }
    }

    private static void runCacheStep(Path root, String label, String step, String displayName, Runnable action) {
        long start = phaseStart();
        try {
            action.run();
        } catch (Exception | LinkageError e) {
            // LinkageError 覆盖类加载/引擎版本不匹配（例如旧 jar 缺方法），此时跳过本步而不是让
            // 整个 preInit 失败。
            scanFailure(root, root, e);
            ysmu.LOG.warn("Model cache step '{}' failed; continuing with the remaining steps", displayName, e);
        } finally {
            phaseEnd("discover." + label + "." + step, start);
        }
    }

    /**
     * 把 jar 内 {@code assets/ysmu/builtin/} 的整棵树**按需**镜像到运行时目录 {@link #BUILT}
     * （{@code config/ysmu/builtin}）：随包契约 {@code builtin-index.json} 的指纹
     * （{@link BuiltinModelIndex#fingerprintHex()}）加模组版本与落点里的 stamp 一致、且契约声明的每个模型路径都还在
     * 时，跳过清空与解压；否则保持 SOURCE 的形状——{@code FileUtils.cleanDirectory(target)} 后整树解压（决策 D7）
     * ——再写 stamp。
     *
     * <p>
     * <b>为什么是"按需"（移植特有能力，上游没有对应物）。</b>上游的内置模型在 jar 内、由原生层在内存里
     * materialize（{@code model/catalog/builtin/BuiltinModelMaterializer}，没有落盘副本），所以不存在"要不要重写"
     * 这个问题；本仓必须把 {@code ysm.json} 与现代包两种格式摊到磁盘上给扫描器读，每轮 reload 把那 585 个文件、
     * 约 57 MB 重抄一遍纯属浪费。判定与 {@link ModelIndexCache} 同族——用内容指纹决定要不要重建：
     * </p>
     * <ul>
     * <li>指纹 = 契约文件字节的 sha256 + {@link Tags#VERSION}：内置集合或任一模型内容变了、模组换版本了就重写；</li>
     * <li>契约不可读（{@link BuiltinModelIndex#fingerprintHex()} 为 {@code null}）时<b>不跳过</b>：这时连"该有哪些
     * 文件"都不知道，保持整树重写最稳；</li>
     * <li>契约路径有缺失（用户删了/改坏了某个内置模型目录）时<b>不跳过</b>：整树重写顺带修好它。</li>
     * </ul>
     *
     * <p>
     * <b>这是一处有意的语义变化。</b>指纹一致时运行时副本不再被每轮覆盖：用户对 {@code config/ysmu/builtin/**}
     * 的改动与添加的文件会保留到下一次契约变化。{@link #BUILT} 仍然不是用户数据（它是模组的落点，
     * {@code notice.txt} 也这么写），但这确实不同于本仓旧行为（每轮清空重写），所以 AGENTS.md 与 notice 文案一起
     * 记着它。契约路径集合同时是"内置身份"（{@link #isBuiltinOrigin}）：契约没声明的目录既不算内置、也不会被清掉。
     * </p>
     *
     * <p>
     * 清空（只有真的重写时）仍然安全：{@link #BUILT} 是模组的解压落点，{@link #CUSTOM} 是用户目录、绝不清理。
     * </p>
     *
     * @param target 解压落点（生产是 {@link #BUILT}；参数化是为了用 {@code @TempDir} 验证"跳过 / 用户文件保留 /
     *               缺件自愈"）
     * @param stamp  契约指纹 + 模组版本；{@code null}（契约不可读）时永不跳过
     */
    static void extractBuiltinModels(Path target, String stamp) {
        if (builtinTreeMatches(target, stamp)) {
            if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SCAN) {
                ysmu.LOG.info(
                    "[YSMU-MODEL] Built-in model tree under {} matches the shipped contract; skipping extraction",
                    target);
            }
            return;
        }
        // 只清 target：custom 是用户数据，另一个 built（旧的孤儿 notice 目录）也刻意不动。
        if (Files.isDirectory(target)) {
            try {
                FileUtils.cleanDirectory(target.toFile());
            } catch (IOException e) {
                ysmu.LOG.warn("Failed to clean built-in model directory {}", target, e);
            }
        }
        createFolder(target);
        // 尾斜杠与 SOURCE 一致：jar 里以目录条目（"assets/ysmu/builtin/"）存在，带斜杠才能解析成目录 URL。
        String prefix = getCustomFiles(BUILTIN_PACK_RESOURCE_ROOT) + "/";
        URL url = ysmu.class.getResource(prefix);
        if (url == null) {
            // 裁剪过的资源：没有内置树可解压，不是错误。
            return;
        }
        try {
            if ("jar".equals(url.getProtocol())) {
                // 条目归属的 jar 从 JarURLConnection 取：SOURCE 切 url.getPath() 的 "file:" 前缀，
                // 在 Windows 上会得到 "/E:/..." 这种非法盘符路径。
                JarURLConnection connection = (JarURLConnection) url.openConnection();
                connection.setUseCaches(false);
                try (JarFile jar = connection.getJarFile()) {
                    String entryPrefix = prefix.substring(1);
                    Enumeration<JarEntry> entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        JarEntry entry = entries.nextElement();
                        String name = entry.getName();
                        if (entry.isDirectory() || !name.startsWith(entryPrefix)) {
                            continue;
                        }
                        copyBuiltinPackResource(target, name.substring(entryPrefix.length()));
                    }
                }
            } else if ("file".equals(url.getProtocol())) {
                // 开发环境：资源就在文件系统上。
                Path sourceRoot = new File(url.toURI()).toPath();
                if (Files.isDirectory(sourceRoot)) {
                    try (Stream<Path> stream = Files.walk(sourceRoot)) {
                        stream.filter(Files::isRegularFile)
                            .forEach(
                                source -> copyBuiltinPackResource(
                                    target,
                                    sourceRoot.relativize(source)
                                        .toString()
                                        .replace('\\', '/')));
                    }
                }
            }
            ysmu.LOG.info("Extracted built-in model resources from {} into {}", prefix, target);
            // stamp 只在整棵树真的落地之后写：中途失败就没有 stamp，下次 reload 照旧重写一遍。
            writeBuiltinStamp(target, stamp);
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to extract built-in model resources from {}", prefix, e);
        }
    }

    /** 生产入口：落点是 {@link #BUILT}，stamp 由契约指纹与模组版本算出来（见 {@link #builtinStampValue()}）。 */
    private static void extractBuiltinModels() {
        extractBuiltinModels(BUILT, builtinStampValue());
    }

    /** 运行时副本的状态标记文件名；内容 = 契约指纹 + {@link Tags#VERSION}。 */
    static final String BUILTIN_STAMP_FILE_NAME = ".ysmu-builtin-stamp";

    /**
     * stamp 的内容：契约文件字节的 sha256 + 模组版本。契约不可读时返回 {@code null}，调用方据此<b>不</b>跳过解压。
     */
    static String builtinStampValue() {
        String fingerprint = BuiltinModelIndex.fingerprintHex();
        if (fingerprint == null) {
            return null;
        }
        return fingerprint + '\n' + Tags.VERSION + '\n';
    }

    /**
     * {@code target} 是否就是这份 stamp 对应的解压结果：stamp 文件内容一致，<b>且</b>契约声明的每个模型路径都还在。
     * 少了任何一个路径就回答"不匹配"，让整树重写顺带修好它；读不到 stamp 也回答不匹配（重写一次没有代价）。
     */
    static boolean builtinTreeMatches(Path target, String stamp) {
        if (stamp == null || target == null || !Files.isDirectory(target)) {
            return false;
        }
        for (String modelPath : BuiltinModelIndex.declaredModelPaths()) {
            if (!Files.exists(target.resolve(modelPath))) {
                return false;
            }
        }
        Path stampFile = target.resolve(BUILTIN_STAMP_FILE_NAME);
        try {
            return Files.isRegularFile(stampFile)
                && stamp.equals(new String(Files.readAllBytes(stampFile), StandardCharsets.UTF_8));
        } catch (Exception | LinkageError unreadable) {
            return false;
        }
    }

    private static void writeBuiltinStamp(Path target, String stamp) {
        if (stamp == null) {
            return;
        }
        try {
            FileUtils.writeStringToFile(
                target.resolve(BUILTIN_STAMP_FILE_NAME)
                    .toFile(),
                stamp,
                StandardCharsets.UTF_8);
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to write the built-in extraction stamp under {}", target, e);
        }
    }

    /**
     * 把随 jar 发布的内置契约 {@code assets/ysmu/builtin-index.json} 与 {@link #BUILT} 里**实际**解压出来的内容对照：
     * 路径集合双向覆盖 + 每个模型目录的内容摘要比对，有问题就明确报出来。
     *
     * <h2>上游依据</h2>
     * <ul>
     * <li>{@code model/catalog/source/ModelCatalogSources.builtinIndex():24-27}：上游从模组文件里取同名契约
     * （{@code assets/ysm/builtin-index.json}）。</li>
     * <li>{@code model/catalog/builtin/BuiltinModelIndex.java:283-291} 的 {@code validateCoverage}：双向覆盖
     * ——契约有而实际没有（missing）、实际有而契约没有（unexpected）都算不符。</li>
     * <li>{@code model/catalog/CatalogReconciler.java:101-110}：运行时对内置根照做。</li>
     * </ul>
     *
     * <h2>与上游刻意不同的地方</h2>
     * <p>
     * <b>不符时只报，绝不丢根。</b>上游 {@code validateCoverage} 抛错后 {@code CatalogReconciler:105-109}
     * 直接 {@code continue}，整个内置根被跳过——对上游是可接受的（它的内置集合只是"目录的一部分"），对本仓不是：
     * 内置 {@code default} 是客户端启动与兜底渲染的硬依赖，丢根等于所有内置模型消失。所以这里只打
     * {@code LOG.error}/{@code LOG.warn}，**一个模型都不从扫描链里摘掉**。
     * </p>
     * <p>
     * 字段用 {@code path}+{@code sha256}（JDK 的 SHA-256，模型目录整棵树的摘要），不是上游那个由
     * {@code ModelHashing.blake3} 算的 {@code modelHash}，也不算上游的 {@code dedupProfileHash}、不含 protobuf。
     * 详见 {@link BuiltinModelIndex} 的类注释。
     * </p>
     * <p>
     * 多一个 {@code intentionallyAbsent} 段：上游有、本仓**有意不收录**的模型（当前是三个
     * {@code metadata.license = All Rights Reserved} 的 wine_fox 模型，见 {@code NOTICE.md}）。它们不算缺失；
     * 反过来出现在树里就报 {@code LOG.error}——这条同时是"不要把 ARR 资产拷进来"的守卫。
     * </p>
     */
    @Nullable
    private static ModelScanWork.ScanTree verifyBuiltinModelIndex() {
        try {
            // CatalogReconciler.java:95-119. Pass this reload's verified tree directly to discovery.
            // ModelScanWork rechecks it after the other roots, before any scanner uses it.
            var tree = ModelScanWork.ScanTree.capture(BUILT);
            BuiltinModelIndex.Report report = BuiltinModelIndex.shipped()
                .verifyActual(BUILT, tree);
            if (!report.contractAvailable()) {
                if (report.actualPaths()
                    .isEmpty()) {
                    // 裁剪过的资源包：连内置树都没有，缺契约不是问题（与 extractBuiltinModels 的提前 return 同一情形）。
                    return null;
                }
                ysmu.LOG.error(
                    "Built-in model contract {} is unavailable ({}), so the {} built-in models under {} cannot be "
                        + "verified against it",
                    BuiltinModelIndex.RESOURCE_PATH,
                    report.failure(),
                    report.actualPaths()
                        .size(),
                    BUILT);
                return null;
            }
            if (report.ok()) {
                ysmu.LOG.info(
                    "Built-in model contract OK: {} models verified against {} (contract fingerprint {})",
                    report.actualPaths()
                        .size(),
                    BuiltinModelIndex.RESOURCE_PATH,
                    BuiltinModelIndex.fingerprintHex());
                return tree;
            }
            // 以下四项只报不改：扫描链不受影响，模型照常登记。
            if (!report.missing()
                .isEmpty()) {
                ysmu.LOG.error(
                    "Built-in model contract declares {} model(s) that are missing from {}: {} — the jar was built from "
                        + "different built-in assets than the contract; regenerate the contract from the tree",
                    report.missing()
                        .size(),
                    BUILT,
                    report.missing());
            }
            if (!report.hashMismatch()
                .isEmpty()) {
                ysmu.LOG.error(
                    "Built-in model contract hash mismatch for {} model(s) under {}: {} — the model content changed "
                        + "without regenerating the contract",
                    report.hashMismatch()
                        .size(),
                    BUILT,
                    report.hashMismatch());
            }
            if (!report.unexpected()
                .isEmpty()) {
                ysmu.LOG.warn(
                    "{} model(s) under {} are not declared in the built-in contract: {} — either the built-in set grew "
                        + "without regenerating the contract, or a user dropped files into the built-in directory "
                        + "(it is rewritten from the jar every reload)",
                    report.unexpected()
                        .size(),
                    BUILT,
                    report.unexpected());
            }
            if (!report.forbiddenPresent()
                .isEmpty()) {
                Map<String, String> absent = BuiltinModelIndex.intentionallyAbsent();
                for (String path : report.forbiddenPresent()) {
                    ysmu.LOG.error(
                        "Built-in model {} is declared intentionally absent from this repository ({}) but is present "
                            + "under {}; do not ship it",
                        path,
                        absent.get(path),
                        BUILT);
                }
            }
        } catch (Exception | LinkageError e) {
            // 校验失败仍继续扫描，让发现阶段重新捕获目录。
            ysmu.LOG.warn("Failed to verify the built-in model contract {}", BuiltinModelIndex.RESOURCE_PATH, e);
        }
        return null;
    }

    /**
     * 复制 {@code assets/ysmu/builtin/} 下的一个文件，{@code relativePath} 相对该目录；落点是
     * {@code <target>/<relativePath>}，即整棵树的镜像。
     */
    private static void copyBuiltinPackResource(Path target, String relativePath) {
        Path destination = target.resolve(relativePath);
        createFolder(destination.getParent());
        GetJarResources.copyYesSteveModelFile(
            getCustomFiles(BUILTIN_PACK_RESOURCE_ROOT + "/" + relativePath),
            destination.getParent(),
            destination.getFileName()
                .toString());
    }

    private static void cacheAllModels(Path rootPath) {
        YsmFormat.cacheAllModels(rootPath);
        // 这一步里两个扫描器各自有独立的索引命名空间：某个扫描器整棵跑完，才允许 commit 丢掉它在这个根上的
        // 旧条目（上游 ConvertedSourceIndexStore.replaceScopes:102-125 的同一形状）。
        ModelScanWork.submit(null, () -> ModelIndexCache.scanCompleted(ModelIndexCache.Scanner.LEGACY_YSM, rootPath));
        FolderFormat.cacheAllModels(rootPath);
        ModelScanWork
            .submit(null, () -> ModelIndexCache.scanCompleted(ModelIndexCache.Scanner.LEGACY_FOLDER, rootPath));
    }

    private static void initPassword() {
        try {
            EncryptTools.createRandomPassword();
            File passwordFile = PASSWORD_FILE.toFile();
            if (passwordFile.isFile()) {
                boolean validPassword = EncryptTools.readPassword(FileUtils.readFileToByteArray(passwordFile));
                if (!validPassword) {
                    FileUtils.writeByteArrayToFile(passwordFile, EncryptTools.writePassword());
                }
            } else {
                FileUtils.writeByteArrayToFile(passwordFile, EncryptTools.writePassword());
            }
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to initialize legacy model password", e);
        }
    }

    private static void initOpenYsmServerIndex() {
        try {
            byte[] serverKey = readOpenYsmServerKey();
            if (serverKey == null) {
                serverKey = new byte[56];
                new SecureRandom().nextBytes(serverKey);
                JsonObject root = new JsonObject();
                root.addProperty(
                    "server_key",
                    Base64.getEncoder()
                        .encodeToString(serverKey));
                FileUtils.writeStringToFile(
                    CACHE_SERVER_INDEX_FILE.toFile(),
                    ysmu.GSON.toJson(root),
                    StandardCharsets.UTF_8);
            }
            OPEN_YSM_SERVER_KEY = serverKey;
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to initialize OpenYSM server_index", e);
            byte[] fallbackKey = new byte[56];
            new SecureRandom().nextBytes(fallbackKey);
            OPEN_YSM_SERVER_KEY = fallbackKey;
        }
    }

    private static byte[] readOpenYsmServerKey() {
        try {
            File serverIndexFile = CACHE_SERVER_INDEX_FILE.toFile();
            if (!serverIndexFile.isFile()) {
                return null;
            }
            String json = FileUtils.readFileToString(serverIndexFile, StandardCharsets.UTF_8);
            JsonObject root = new JsonParser().parse(json)
                .getAsJsonObject();
            JsonElement serverKeyElement = root.get("server_key");
            if (serverKeyElement == null || !serverKeyElement.isJsonPrimitive()) {
                return null;
            }
            byte[] decoded = Base64.getDecoder()
                .decode(serverKeyElement.getAsString());
            return decoded.length == 56 ? decoded : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 在 {@code builtDir} 里放一份 {@code notice.txt}，说明该目录是模组的落点、用户模型该放 {@link #CUSTOM}。
     *
     * <p>
     * 第 ⑩ 项：只在**内容变化**时才写盘。旧版每轮 reload 都重写一遍，而 {@code extractBuiltinModels} 现在在契约
     * 未变时会跳过整树解压，所以这个文件通常已经在那里、内容也一样——重写只会改一次 mtime 并让"运行时副本没被
     * 动过"这件事变得不可观察。文案同步改成实际规则：指纹未变时副本保留（不再声称"每轮被覆盖"）。
     * </p>
     *
     * <p>
     * 参数化是为了用 {@code @TempDir} 验证"同内容不写盘"。
     * </p>
     */
    static void initBuiltNoticeFile(Path builtDir) {
        Path noticeFile = builtDir.resolve("notice.txt");
        try {
            String content = "OpenYSM built-in model directory.\n"
                + "It is materialized from assets/ysmu/builtin when the shipped builtin-index.json contract changes;\n"
                + "put your own models in config/ysmu/custom instead.\n";
            if (Files.isRegularFile(noticeFile)
                && content.equals(new String(Files.readAllBytes(noticeFile), StandardCharsets.UTF_8))) {
                return;
            }
            FileUtils.writeStringToFile(noticeFile.toFile(), content, StandardCharsets.UTF_8);
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to write OpenYSM builtin directory notice", e);
        }
    }

    private static String getCustomFiles(String path) {
        return String.format("/assets/%s/%s", ysmu.MODID, path);
    }

    private static void createFolder(Path path) {
        File folder = path.toFile();
        if (!folder.isDirectory()) {
            try {
                Files.createDirectories(folder.toPath());
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to create directory {}", path, e);
            }
        }
    }

    public static String removeExtension(String fileName) {
        int lastIndex = fileName.lastIndexOf('.');
        if (lastIndex != -1) {
            fileName = fileName.substring(0, lastIndex);
        }
        return fileName;
    }
}
