package com.fox.ysmu.model.format;

import static com.fox.ysmu.model.ServerModelManager.CACHE_SERVER;
import static com.fox.ysmu.model.ServerModelManager.OPEN_YSM_SERVER_KEY;
import static com.fox.ysmu.model.ServerModelManager.PASSWORD_FILE;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

import com.fox.ysmu.Config;
import com.fox.ysmu.Tags;
import com.fox.ysmu.compatibility.AbiVersion;
import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.diagnostics.MolangTrace;
import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogRootKind;
import com.fox.ysmu.model.catalog.ModelScanReport;
import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.catalog.ModelScanReport.Kind;
import com.fox.ysmu.model.format.MxcCatalogSource.Production;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcManagedCompiler;
import com.fox.ysmu.model.storage.CacheReadFailure;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.model.storage.GlobalCache.CatalogSource;
import com.fox.ysmu.model.storage.StorageFile;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Location;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.Md5Utils;
import com.fox.ysmu.ysmu;

import rip.ysm.security.YsmCrypt;

/**
 * 服务端模型索引侧车：把「源 → 已经烘好的缓存登记」持久化到 {@code cache/server/model_index.json}，
 * 让下一次 reload 在<b>解密/解析/烘焙/加密之前</b>就判定某个源是否已经烘过，命中则直接重放当时的
 * {@link ServerModelInfo}/{@link OpenYsmSyncInfo}。
 *
 * <p>
 * 形状照抄上游的 {@code model/storage/ConvertedSourceIndex.java} 与
 * {@code ConvertedSourceIndexStore.java}（上游是权威，参考分支只作形状参考）：
 * <ul>
 * <li>键是源在<b>扫描根内的相对路径</b>加命名空间前缀，即上游 {@code ModelSourceResolver:63-64} 的
 * {@code <rootKind>/<relativePath>}。本仓有四个扫描步骤而上游只有一个 resolver，所以键里再带一层扫描器
 * 标识：一次命中只允许重放<b>同一个扫描器</b>当初记下的东西。</li>
 * <li>失效靠<b>源内容指纹</b>，不是 mtime/大小。上游同样只比内容：{@code ModelSourceResolver:66-76} 拿
 * {@code ModelParser.capture} 对源算出的 {@code modelId()} 与索引里的 modelId 比，不相等就重新 convert。</li>
 * <li>整份索引是<b>一个文件</b>：先写临时文件、回读校验、再原子替换（上游
 * {@code ConvertedSourceIndexStore:88-99} 加 {@code AtomicSharedCache.moveCommitted:165-168}）。</li>
 * <li>文件坏了 → 丢掉索引、全部按未命中重建、<b>不抛异常</b>（上游 {@code ConvertedSourceIndexStore:65-68}
 * 连文件都删掉）；版本或密钥对不上 → 保留文件、全部未命中（上游 {@code :59-64}）。</li>
 * </ul>
 *
 * <p>
 * <b>索引是加速，不是唯一路径。</b>本类任何一步失败（源读不到、指纹算不出、索引文件坏了、缓存文件
 * 没了或内容不符、JSON 字段缺失）都只是"这一次未命中"：调用方照旧走原来的完整路径，服务端不会因为一个
 * 缓存文件起不来，也不会产出不同的载荷。命中时用的也是 {@link ModelCacheWriter} 自己那套"磁盘缓存还能不能
 * 用"的判定（{@code ModelCacheWriter:133-162}，本类调用的是同一份方法而不是抄一遍），所以"命中"等价于
 * "完整路径在同一份源上也会复用这个缓存文件"，而不是另一套推理。
 *
 * <p>
 * 线程模型：beginReload/commitReload 由协调线程成对调用，扫描阶段的独立源由有界工作线程处理。
 * hit/record 同步保护普通有序容器；阶段完成和索引落盘仅在全部工作线程交回后执行。
 * 网络仍只读取已发布的目录，不读取本轮构建中的索引。
 */
public final class ModelIndexCache {

    /** The instance index owns the exact cache locations its entries reference or have retired. */
    public static final String INDEX_FILE_NAME = "model_index.json";

    /**
     * 文件布局版本：改 JSON 结构、键的形状或指纹配方时 +1，整份索引作废。
     * 对应上游的 {@code "YSMCIDX1"} 幻数（{@code ConvertedSourceIndexStore:30}）。
     * <p>
     * 1 → 2（phase78）：条目多了 {@code configDeclarations}（服务端 config 动作/roaming 校验用的模型设置声明
     * JSON）。旧版本索引没有这个字段，命中重放会让服务端拿不到声明、与完整路径行为分叉，所以一次版本升级把旧索引
     * 整份作废、全部重烘（可接受：索引只是加速，且这次重烘顺带补上声明）。{@link #fingerprint} 里也带了这个版本，
     * 双保险。
     */
    // v3 keeps the declared player texture for /ysm model set ... - across cache hits.
    // 4 also retains the canonical ModelId for selectors, authorization and local runtime permissions.
    // 5 removes the mutable disk defaults from the conversion inputs (LegacyManifestBuilder.java:41-46).
    // Legacy containers get a fresh MD5 from ModelCacheWriter.write. OpenYSM binary payloads are unchanged.
    private static final int INDEX_VERSION = 5;

    /** schema 名，挡住"把别的 JSON 当索引"。 */
    private static final String SCHEMA = "ysmu-model-index";

    /** An uncommitted temp file is never a cache ownership record. */
    private static final String TEMP_FILE_SUFFIX = ".tmp";

    /** 条目数上限，对标上游的 {@code MAX_ENTRIES}（{@code ConvertedSourceIndexStore:31}）。 */
    private static final int MAX_ENTRIES = 100_000;

    /** reload 期间装上的索引；{@link #commitReload()} 摘掉。只在 reload 线程上读写，见类注释的线程模型。 */
    private static ModelIndexCache active;

    private final Path cacheServerDir;
    private final Path indexFile;
    private final String modVersion;
    private final String serverKeyFingerprint;
    private final String passwordFingerprint;

    /** 上次落盘的条目，{@link #load()} 读入、{@link #save()} 作为基线做命名空间级替换。 */
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    // ConvertedSourceIndexStore.java:53-67. Shared lookups are candidates, never instance ownership.
    // Only a verified hit can join recorded. Otherwise save() could retire another installation's files.
    private Map<String, Entry> globalCandidates = Map.of();
    private Location previousSnapshot;
    /** 本轮重新记下的条目。 */
    private final Map<String, Entry> recorded = new LinkedHashMap<>();
    /** 本轮完整跑完的 (扫描器, 命名空间) 对：只有它们的旧条目才允许在 {@link #save()} 时被丢弃。 */
    private final Set<String> completedScans = new TreeSet<>();
    private final Map<Path, ModelScanWork.ScanTree> observations = new LinkedHashMap<>();
    private final Set<String> retiredCacheFiles = new TreeSet<>();
    // ConvertedObjectStore.java:19-38. The immutable MXC and the 1.7 channel's signed working file
    // have independent ownership even when their 32-hex names coincide.
    private final Set<String> retiredManaged = new TreeSet<>();
    private volatile boolean localPublicationFailed;
    private volatile boolean globalPublicationFailed;
    /** 本轮算过的指纹，避免 lookup 与 remember 各算一遍。并发 worker 可同时读写。 */
    private final Map<String, SourceFingerprint> fingerprints = new ConcurrentHashMap<>();
    private final MxcManagedCompiler managedCompiler = new MxcManagedCompiler();

    private record SourceFingerprint(String digest, MxcCatalogSource directMxc, String builtinKey) {

        SourceFingerprint(String digest, MxcCatalogSource directMxc) {
            this(digest, directMxc, null);
        }
    }

    private int restored;
    private boolean allowRestore = true;
    private String indexState = "missing";
    private final Map<String, LongAdder> missReasons = new ConcurrentHashMap<>();
    /** 本实例 load() 读到的原始索引文本；save() 用它判断内容/作用域未变时跳过重写。 */
    private String loadedText;

    /**
     * @param cacheServerDir       缓存目录（生产是 {@link ServerModelManager#CACHE_SERVER}，测试用临时目录）
     * @param modVersion           模组版本：任何一个序列化器/解析器改了都会变（上游 {@code fullModVersion} 的围栏）
     * @param serverKeyFingerprint OpenYSM server key 的指纹；OpenYSM 缓存文件名由它派生
     * @param passwordFingerprint  传统缓存密码文件的指纹；传统缓存的 MD5 由这把 AES 钥匙决定
     */
    public ModelIndexCache(Path cacheServerDir, String modVersion, String serverKeyFingerprint,
        String passwordFingerprint) {
        if (cacheServerDir == null) {
            throw new IllegalArgumentException("Model index cache directory is required");
        }
        this.cacheServerDir = cacheServerDir;
        this.indexFile = cacheServerDir.resolve(INDEX_FILE_NAME);
        this.modVersion = modVersion == null ? "" : modVersion;
        this.serverKeyFingerprint = serverKeyFingerprint;
        this.passwordFingerprint = passwordFingerprint;
    }

    // ---------------------------------------------------------------- reload 生命周期

    /**
     * 开始一次 reload：读侧车、清空本轮状态。索引不可用（server key 或 PASSWORD 拿不到）时直接不装索引，
     * 于是这一轮所有源都走完整路径 —— 与没有这个类时一致。
     */
    public static void beginReload() {
        beginReload(true);
    }

    public static void beginReload(boolean allowRestore) {
        String serverKey = sha256OfBytes(OPEN_YSM_SERVER_KEY);
        String password = sha256OfFile(PASSWORD_FILE);
        if (serverKey == null || password == null) {
            ysmu.LOG.warn("[YSMU-RELOAD] index unavailable reason=missing-key-or-password");
            uninstall();
            return;
        }
        ModelIndexCache cache = new ModelIndexCache(CACHE_SERVER, Tags.VERSION, serverKey, password);
        cache.load();
        if (GlobalCache.enabled() && ServerModelManager.isGlobalRoot(ServerModelManager.defaultModelsRoot()))
            cache.loadGlobal(allowRestore);
        cache.allowRestore = allowRestore;
        install(cache);
    }

    /** 结束一次 reload：清理已消失的条目并原子落盘。任何异常都只 warn，不影响这次 reload 的结果。 */
    public static void commitReload() {
        ModelIndexCache cache = active;
        uninstall();
        if (cache != null) {
            cache.save();
        }
    }

    static void observe(ModelScanWork.ScanTree tree) {
        if (active != null && tree != null) active.observations.put(tree.root(), tree);
    }

    /** ReloadableModelCatalog.java:485-511. Only complete roots whose reference index committed allow pruning. */
    public static boolean commitForMaintenance(Path... roots) {
        return finalizeCatalog(null, roots).indexPublished();
    }

    // The global reference index can be replaced by a peer between finalization and the cleanup window.
    // Bind this scan to the bytes it actually committed, independently of the 1.7 instance sidecar.
    public record GlobalPublication(String scope, String digest) {}

    public record Finalization(boolean confirmsAbsence, boolean indexPublished, @Nullable GlobalPublication global) {

        public boolean globalPublished() {
            return global != null;
        }
    }

    /**
     * ReloadableModelCatalog.java:485-511,737-741. Only the optional roots participate in absence.
     * The 1.7 sidecar also stores the builtin tree. A stale builtin tree or failed per-file publication
     * can therefore block replacing that sidecar and pruning it, even with a complete user inventory.
     */
    public static Finalization finalizeCatalog(Path builtin, Path... roots) {
        return finalizeObservedCatalog(ModelScanReport.empty(), builtin, roots);
    }

    // ReloadableModelCatalog.java:471-511 and ModelStorageInfra.java:181-198. Commit each physical region
    // independently. ACCESS diagnostics from the 1.7 workers count only against their own source region.
    public static Finalization finalizeObservedCatalog(ModelScanReport report, Path builtin, Path... roots) {
        ModelIndexCache cache = active;
        uninstall();
        if (cache == null || roots.length == 0) return new Finalization(false, false, null);
        ysmu.LOG.info(
            "[YSMU-RELOAD] index state={} restore={} localEntries={} sharedEntries={} missReasons={}",
            cache.indexState,
            cache.allowRestore,
            cache.entries.size(),
            cache.globalCandidates.size(),
            new TreeMap<>(cache.missReasons));
        boolean localObserved = true;
        boolean globalExpected = ServerModelManager.isGlobalRoot(ServerModelManager.defaultModelsRoot());
        boolean globalIncluded = false;
        boolean globalObserved = false;
        for (Path root : roots) {
            if (ServerModelManager.isGlobalRoot(root)) {
                globalIncluded = true;
                globalObserved = cache.completeInventory(root);
            } else {
                localObserved &= cache.completeInventory(root);
            }
        }
        if (globalExpected && !globalIncluded) return new Finalization(false, false, null);
        boolean builtinObserved = builtin == null || cache.completeInventory(builtin);
        for (var issue : report.errors()) {
            if (issue.diagnostic()
                .kind() != Kind.ACCESS) continue;
            if (issue.root() == CatalogRootKind.GLOBAL) globalObserved = false;
            else if (issue.root() == CatalogRootKind.BUILTIN) builtinObserved = false;
            else localObserved = false;
        }
        boolean confirmsAbsence = localObserved && (!globalExpected || globalObserved);
        boolean globalComplete = globalObserved && !cache.globalPublicationFailed;
        GlobalPublication global = globalComplete && GlobalCache.enabled() ? cache.publishGlobal() : null;
        if (!localObserved || !builtinObserved || cache.localPublicationFailed)
            return new Finalization(confirmsAbsence, false, global);
        // Instance working copies include global conversions. Preserve the last complete namespace when
        // the global scan failed, so a partial scan cannot retire any of its working files.
        if (globalExpected && !globalComplete) {
            if (!cache.canRetainGlobalEntries()) return new Finalization(confirmsAbsence, false, global);
            for (Scanner scanner : Scanner.values()) cache.completedScans.remove(scanKey(scanner, "global"));
            cache.recorded.values()
                .removeIf(entry -> "global".equals(entry.namespace));
        }
        boolean finalized = cache.save();
        return new Finalization(confirmsAbsence && finalized, finalized, global);
    }

    // The v4/key-change migration folds old files into a single retirement list. Without a complete global
    // scan, keep the old sidecar if migrating it would lose the scope of any unobserved working copy.
    private boolean canRetainGlobalEntries() {
        if (loadedText == null || !entries.isEmpty() || retiredCacheFiles.isEmpty() && retiredManaged.isEmpty())
            return true;
        var old = ysmu.GSON.fromJson(loadedText, StoredIndex.class);
        return currentIndex(old) || old.entries.stream()
            .noneMatch(entry -> "global".equals(entry.namespace));
    }

    // ConvertedScope.java:15-18, ConvertedSourceIndexStore.java:24-30. YSMU conversions depend on two
    // per-installation secrets. Only global sources can enter this snapshot, never auth/custom.
    private String globalScope() {
        Path root = ServerModelManager.defaultModelsRoot();
        String identity = root.getFileSystem()
            .provider()
            .getScheme() + "\0"
            + root.toAbsolutePath()
                .normalize()
            + "\0"
            + modVersion
            + "\0"
            + serverKeyFingerprint
            + "\0"
            + passwordFingerprint;
        return sha256Hex(identity.getBytes(StandardCharsets.UTF_8));
    }

    public static final String GLOBAL_SCHEMA = SCHEMA + "-" + INDEX_VERSION;
    private static final int GLOBAL_INDEX_LIMIT = 64 << 20;
    private static final Pattern SOURCE_HASH = Pattern.compile("[0-9a-fA-F]{64}");
    private static final Pattern MANAGED_ID = Pattern.compile("[0-9a-f]{32}");

    private boolean currentIndex(StoredIndex stored) {
        return stored != null && SCHEMA.equals(stored.schema)
            && stored.version == INDEX_VERSION
            && modVersion.equals(stored.modVersion)
            && serverKeyFingerprint.equals(stored.serverKeyFp)
            && passwordFingerprint.equals(stored.passwordFp);
    }

    private void loadGlobal(boolean allowRestore) {
        try {
            String scope = globalScope();
            var snapshot = GlobalCache.readSnapshot(scope, GLOBAL_SCHEMA, allowRestore ? GLOBAL_INDEX_LIMIT : 0);
            previousSnapshot = snapshot.location();
            byte[] bytes = snapshot.bytes();
            if (bytes == null) return;
            var stored = ysmu.GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), StoredIndex.class);
            if (!currentIndex(stored) || !scope.equals(stored.scope)
                || stored.retired != null
                || stored.retiredManaged != null) return;
            var candidates = parse(stored);
            validateGlobalInventory(candidates);
            globalCandidates = candidates;
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.warn("Global source index unavailable, retaining local candidates", failure);
        }
    }

    // ConvertedSourceIndex.java:42-54 and ConvertedSourceIndexStore.java:70-80. The 1.7 adapter's
    // legacy archive is the only YSM payload. ZIP and modern sources both use the folder adapter.
    private static void validateGlobal(Entry entry) {
        if (!"global".equals(entry.namespace) || !SOURCE_HASH.matcher(entry.fingerprint)
            .matches()
            || entry.relativePath.indexOf('\\') >= 0
            || entry.relativePath.indexOf('\0') >= 0
            || entry.type != (entry.scanner == Scanner.LEGACY_YSM ? Type.YSM : Type.FOLDER))
            throw new MalformedIndexException("invalid global source");
        for (String segment : entry.relativePath.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment))
                throw new MalformedIndexException("invalid global source path");
        }
        if (entry.md5 != null && !ServerModelInfo.hasWellFormedCacheFileName(entry.md5))
            throw new MalformedIndexException("invalid global legacy cache name");
        OpenYsm sync = entry.openYsm;
        if (sync != null
            && (entry.scanner != Scanner.OPEN_YSM && entry.scanner != Scanner.ZIP || !entry.modelId.equals(sync.modelId)
                || !sync.cacheFileName.equals(String.format(Locale.US, "%016x%016x", sync.hash1, sync.hash2))))
            throw new MalformedIndexException("invalid global OpenYSM cache identity");
    }

    private static Map<String, Entry> globalEntries(Map<String, Entry> all) {
        var global = new LinkedHashMap<String, Entry>();
        all.forEach((key, entry) -> { if ("global".equals(entry.namespace)) global.put(key, entry); });
        return global;
    }

    // Unlike the instance directories, a shared catalog has a single key space for both objects.
    // A collision must reject the entire snapshot before any reference can be published or restored.
    private static Map<String, Entry> validateGlobalInventory(Map<String, Entry> global) {
        global.values()
            .forEach(ModelIndexCache::validateGlobal);
        var managed = managedFiles(global);
        if (!managed.isEmpty()) {
            for (String name : ownedFiles(global)) {
                if (managed.containsKey(name.toLowerCase(Locale.ROOT)))
                    throw new MalformedIndexException("ambiguous global conversion key");
            }
        }
        return managed;
    }

    private byte[] encodeGlobal(String scope, Map<String, Entry> global) {
        StoredIndex snapshot = toStored(global);
        snapshot.scope = scope;
        snapshot.retired = null;
        snapshot.retiredManaged = null;
        return ysmu.GSON.toJson(snapshot)
            .getBytes(StandardCharsets.UTF_8);
    }

    // ConvertedSourceIndexStore.java:107-125. Never publish source facts until every referenced file
    // is complete. A surviving database row alone does not establish that its object still exists.
    @Nullable
    private GlobalPublication publishGlobal() {
        try {
            String scope = globalScope();
            // Every global scanner has completed. Both cache hits and conversions are in recorded.
            var global = globalEntries(recorded);
            if (global.size() > MAX_ENTRIES) return null;
            var managed = validateGlobalInventory(global);
            byte[] bytes = encodeGlobal(scope, global);
            if (bytes.length > GLOBAL_INDEX_LIMIT) return null;
            var conversions = new LinkedHashMap<String, CatalogSource>();
            for (Entry entry : global.values()) {
                if (entry.md5 != null && !addConversion(entry.md5, null, conversions)) return null;
                OpenYsm sync = entry.openYsm;
                if (sync != null && !addConversion(sync.cacheFileName, sync, conversions)) return null;
            }
            if (!managed.isEmpty()) {
                var pool = MxcCatalogSource.convertedDirectory(cacheServerDir);
                for (Entry entry : managed.values()) {
                    var production = entry.production;
                    production.validate();
                    String name = production.fileId();
                    conversions
                        .put(name, CatalogSource.managed(pool.resolve(name), syncContainer(entry.openYsm), production));
                }
            }
            // CatalogReconciler.java:188-206. A large conversion batch can outlive the first
            // discovery check. Verify the same inventory again immediately before replacement.
            if (!GlobalCache.publishSnapshot(
                scope,
                GLOBAL_SCHEMA,
                previousSnapshot,
                bytes,
                conversions,
                () -> completeInventory(ServerModelManager.defaultModelsRoot()))) return null;
            return new GlobalPublication(scope, sha256Hex(bytes));
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.warn("Cannot publish global source index", failure);
            return null;
        }
    }

    private static String syncContainer(OpenYsm sync) {
        return "o:" + Long.toHexString(sync.hash1) + ":" + Long.toHexString(sync.hash2);
    }

    private boolean addConversion(String name, @Nullable OpenYsm sync, Map<String, CatalogSource> conversions) {
        // ConvertedSourceIndexStore.java:99-125. Associate the exact same content identity used by the
        // registered 1.7 model with its production so maintenance can resolve a bake's owner.
        String container = sync == null ? "l:" + name : syncContainer(sync);
        // ModelCacheWriter.java:223-252. Check the actual staged bytes, not a path that another
        // writer can replace between validation and copying.
        var source = new CatalogSource(
            cacheServerDir.resolve(name),
            container,
            bytes -> sync == null ? ServerModelInfo.matchesCacheContent(name, bytes)
                : YsmCrypt.verifyServerCache(bytes, sync.hash1, sync.hash2));
        var previous = conversions.putIfAbsent(name, source);
        return previous == null || previous.container()
            .equals(container);
    }

    public record GlobalInventory(String scope, Set<String> names) {}

    public static GlobalInventory globalInventory(@Nullable GlobalPublication publication) throws IOException {
        String serverKey = sha256OfBytes(OPEN_YSM_SERVER_KEY);
        String password = sha256OfFile(PASSWORD_FILE);
        if (publication == null || serverKey == null
            || password == null
            || !ServerModelManager.isGlobalRoot(ServerModelManager.defaultModelsRoot()))
            throw new IOException("No current source inventory for global maintenance");
        var cache = new ModelIndexCache(CACHE_SERVER, Tags.VERSION, serverKey, password);
        try {
            String scope = cache.globalScope();
            if (!scope.equals(publication.scope())) throw new IOException("Changed global source scope");
            byte[] snapshot = GlobalCache.read(Role.CATALOG, "sources", scope, GLOBAL_SCHEMA, GLOBAL_INDEX_LIMIT);
            if (snapshot == null || !publication.digest()
                .equals(sha256Hex(snapshot))) throw new IOException("Incomplete global source publication");
            var stored = ysmu.GSON.fromJson(new String(snapshot, StandardCharsets.UTF_8), StoredIndex.class);
            if (!cache.currentIndex(stored) || !scope.equals(stored.scope)
                || stored.retired != null
                || stored.retiredManaged != null) throw new IOException("Stale global source index");
            var global = parse(stored);
            var managed = validateGlobalInventory(global);
            var names = ownedFiles(global);
            for (String name : names) {
                if (!GlobalCache.verifiedCopy(Role.CATALOG, scope, name, GLOBAL_SCHEMA, CACHE_SERVER.resolve(name)))
                    throw new IOException("Incomplete global converted object");
            }
            if (!managed.isEmpty()) {
                var pool = MxcCatalogSource.convertedDirectory(CACHE_SERVER);
                for (Entry entry : managed.values()) {
                    var production = entry.production;
                    production.validate();
                    String name = production.fileId();
                    if (!GlobalCache.verifiedManagedCopy(scope, GLOBAL_SCHEMA, pool.resolve(name), production))
                        throw new IOException("Incomplete global managed production");
                    names.add(name);
                }
            }
            return new GlobalInventory(scope, Collections.unmodifiableSet(names));
        } catch (RuntimeException | LinkageError failure) {
            throw new IOException("Invalid global source inventory", failure);
        }
    }

    private static boolean validConverted(Path file, String name, @Nullable OpenYsm sync) {
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
            && (sync == null ? ModelCacheWriter.isStoredLegacyCacheValid(file.toFile(), name)
                : ModelCacheWriter.isStoredOpenYsmCacheValid(file.toFile(), sync.hash1, sync.hash2));
    }

    // ManagedContainer.java:198-213 and ModelSourceResolver.java:116-164. A stale named version
    // always misses. A shared copy may fill an absent version but cannot overwrite a live one.
    @Nullable
    private MxcCatalogSource restoreManaged(Production production, boolean shared) throws IOException {
        production.validate();
        Path pool = MxcCatalogSource.convertedDirectory(cacheServerDir);
        Path target = pool.resolve(production.fileId());
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) return MxcCatalogSource.restore(target, production);
        if (!shared) return null;
        Path stage = Files.createTempDirectory(pool, "ysmu-managed-");
        Path candidate = stage.resolve(production.fileId());
        try {
            if (!GlobalCache.restoreManaged(globalScope(), GLOBAL_SCHEMA, candidate, production)) return null;
            MxcCatalogSource.restore(candidate, production);
            try {
                Files.move(candidate, target);
            } catch (FileAlreadyExistsException raced) {
                // The concurrent winner must pass exactly the same admission as our staged copy.
            }
            return MxcCatalogSource.restore(target, production);
        } finally {
            Files.deleteIfExists(candidate);
            Files.deleteIfExists(stage);
        }
    }

    private boolean convertedAvailable(String name, @Nullable OpenYsm sync, boolean shared) throws IOException {
        if (!ServerModelInfo.hasWellFormedCacheFileName(name)) return false;
        Path target = cacheServerDir.resolve(name);
        if (!shared || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return validConverted(target, name, sync);
        // AtomicSharedCache.java:206-241. Keep the final filename during validation because the
        // 1.7 legacy verifier checks it against the bytes. A rejected candidate never becomes visible.
        Files.createDirectories(cacheServerDir);
        Path stage = Files.createTempDirectory(cacheServerDir, "ysmu-converted-");
        Path candidate = stage.resolve(name);
        try {
            if (!GlobalCache.restore(Role.CATALOG, globalScope(), name, GLOBAL_SCHEMA, candidate, Integer.MAX_VALUE)
                || !validConverted(candidate, name, sync)) return false;
            try {
                Files.move(candidate, target);
                return true;
            } catch (FileAlreadyExistsException raced) {
                return validConverted(target, name, sync);
            }
        } finally {
            Files.deleteIfExists(candidate);
            Files.deleteIfExists(stage);
        }
    }

    private boolean completeInventory(Path root) {
        var snapshot = observations.get(
            root.toAbsolutePath()
                .normalize());
        if (snapshot == null || !snapshot.stillCurrent()) {
            ysmu.LOG.warn("Incomplete or changed model inventory in {}, retaining the previous index", root);
            return false;
        }
        for (Scanner scanner : Scanner.values()) {
            if (!completedScans.contains(scanKey(scanner, Source.namespaceOf(root)))) return false;
        }
        return true;
    }

    /** 装上本轮的索引。{@link #beginReload()} 的生产路径就是"{@code new} + {@link #load()} + 这里"。 */
    static void install(ModelIndexCache cache) {
        active = cache;
    }

    @Nullable
    static MxcManagedCompiler managedCompiler() {
        ModelIndexCache cache = active;
        return cache == null ? null : cache.managedCompiler;
    }

    /** 摘掉本轮的索引：之后的 {@link #restoreIfHit} 一律未命中、{@link #remember} 一律不记。 */
    static void uninstall() {
        active = null;
    }

    /**
     * 某个扫描器在某个扫描根上完整跑完了。只有跑完的 (扫描器, 命名空间) 的旧条目才允许被替换掉，
     * 这样一次失败的扫描只会让它自己那些条目下次重建，而不会把别的命名空间一起清掉
     * （上游 {@code ConvertedSourceIndexStore.replaceScopes:102-125} 的同一形状）。
     */
    public static void scanCompleted(Scanner scanner, Path root) {
        ModelIndexCache cache = active;
        if (cache != null && scanner != null) {
            cache.complete(scanner, Source.namespaceOf(root));
        }
    }

    /**
     * 命中则把当时登记的两份信息重新放进 {@code CACHE_NAME_INFO}/{@code OPEN_YSM_SYNC_INFO} 并返回 true，
     * 调用方直接跳过该模型的解密/解析/烘焙/加密。未命中或索引不可用返回 false，调用方走原路。
     *
     * <p>
     * 第 6 项：重放也走 {@code ServerModelManager#registerModel} 这个唯一入口，否则"索引命中"与"完整路径"
     * 会有两套同名裁决规则。来源就是索引条目记下的 (扫描器, 扫描根, 相对路径)，与当初完整路径登记时同一份，
     * 所以优先级一致（{@link Source#getRoot()} 就是为此保留的扫描根）。
     * </p>
     */
    public static boolean restoreIfHit(Source source, String modelId) {
        ModelIndexCache cache = active;
        if (cache == null || source == null || modelId == null) {
            return false;
        }
        Optional<Hit> hit = cache.findHit(source, modelId);
        if (!hit.isPresent()) {
            LoadingPerf.indexMiss();
            return false;
        }
        Entry entry = hit.get()
            .entry();
        var info = entry.toServerModelInfo();
        if (ServerModelInfo.hasWellFormedCacheFileName(info.getMd5())) {
            long size = cache.cacheServerDir.resolve(info.getMd5())
                .toFile()
                .length();
            info.setMd5(info.getMd5(), size);
        }
        info.setThumbnail(entry.convertedThumbnail(source));
        if (hit.get()
            .mxc() != null)
            info.setMxcSource(
                hit.get()
                    .mxc());
        ServerModelManager.registerModel(
            modelId,
            info,
            entry.toOpenYsmSyncInfo(),
            source.getAbsolute(),
            source.getRoot(),
            entry.toConfigDeclarations());
        replayWarnings(source, entry.diagnostics);
        // ModelSourceResolver.java:193-199,222 and CatalogReconciler.java:312-320 replay syntax locations on hits.
        // On a miss, the parser has already reported them through the same global trace gate.
        for (var item : entry.diagnostics) {
            if (item.kind() == Kind.MOLANG_SYNTAX_DEGRADED) MolangTrace.parseFailure(
                RuntimeTrace.clientIfStarted(),
                source.getRelativePath(),
                item.field(),
                item.segmentIndex(),
                item.sourceOffset(),
                item.reason());
        }
        ModelScanWork.reused();
        return true;
    }

    /**
     * 记录一次完整路径的结果。{@code legacy == null}（这次什么都没登记）时不记，下一次照旧重建；
     * {@code syncInfo == null} 表示这次没有登记 OpenYSM 同步缓存，命中时就照原样不登记。
     * <p>
     * phase78：{@code declarations} 是模型自带的设置声明快照。它也随条目持久化，命中重放时按原样交回
     * {@link ServerModelManager#registerModel}，否则"索引命中"的服务端会缺少 config 动作/roaming 校验所需的声明。
     */
    public static void remember(Source source, String modelId, ServerModelInfo legacy, OpenYsmSyncInfo syncInfo,
        @Nullable ConfigDeclarations declarations) {
        remember(source, modelId, legacy, syncInfo, declarations, List.of());
    }

    /** RawModelDiagnostic.java:9-19 and CatalogReconciler.java:295-324 retain warnings across cache reuse. */
    static void remember(Source source, String modelId, ServerModelInfo legacy, OpenYsmSyncInfo syncInfo,
        @Nullable ConfigDeclarations declarations, List<Diagnostic> diagnostics) {
        if (source == null || legacy == null) return;
        replayWarnings(source, diagnostics);
        ModelIndexCache cache = active;
        if (cache != null) cache.record(source, modelId, legacy, syncInfo, declarations, diagnostics);
    }

    private static void replayWarnings(Source source, List<Diagnostic> diagnostics) {
        for (Diagnostic item : diagnostics) {
            ServerModelManager.scanWarning(source.getRoot(), source.getAbsolute(), item);
        }
    }

    /**
     * 旧签名（不含声明快照）：等价于带 {@code null} 声明的新重载，保留给尚未接上声明的调用方；生产扫描器都走新
     * 重载，所以它们记下的条目在命中时能重放声明。
     */
    public static void remember(Source source, String modelId, ServerModelInfo legacy, OpenYsmSyncInfo syncInfo) {
        remember(source, modelId, legacy, syncInfo, null);
    }

    // ---------------------------------------------------------------- 实例核心（测试直接用它）

    /** 读侧车。文件缺失/不可读/损坏/版本不符都只是"没有可用条目"，不抛异常。 */
    public void load() {
        indexState = "missing";
        missReasons.clear();
        entries.clear();
        globalCandidates = Map.of();
        recorded.clear();
        previousSnapshot = null;
        completedScans.clear();
        observations.clear();
        retiredCacheFiles.clear();
        retiredManaged.clear();
        localPublicationFailed = false;
        globalPublicationFailed = false;
        fingerprints.clear();
        restored = 0;
        loadedText = null;
        if (serverKeyFingerprint == null || passwordFingerprint == null
            || !Files.isRegularFile(indexFile, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        final String text;
        try {
            text = new String(StorageFile.readAllBytes(indexFile, StorageFile.Target.INDEX), StandardCharsets.UTF_8);
        } catch (Exception | LinkageError unreadable) {
            indexState = "unreadable";
            ysmu.LOG
                .warn("Model index cache {} is unreadable; rebuilding every model this reload", indexFile, unreadable);
            return;
        }
        loadedText = text;
        try {
            StoredIndex stored = ysmu.GSON.fromJson(text, StoredIndex.class);
            // v4 has the same ownership layout. Retire its files through the usual qualified startup
            // scan, but never replay a legacy container that may have copied default clips into local slots.
            if (stored == null || stored.scope != null
                || !SCHEMA.equals(stored.schema)
                || (stored.version != 4 && stored.version != INDEX_VERSION)) {
                indexState = "incompatible-schema";
                return;
            }
            var parsed = parse(stored);
            // Validate every named version before accepting retirement authority from the sidecar.
            var managed = managedFiles(parsed);
            if (stored.retired != null) retiredCacheFiles.addAll(stored.retired);
            if (stored.retiredManaged != null) retiredManaged.addAll(stored.retiredManaged);
            if (stored.version != INDEX_VERSION || !modVersion.equals(stored.modVersion)
                || !serverKeyFingerprint.equals(stored.serverKeyFp)
                || !passwordFingerprint.equals(stored.passwordFp)) {
                // 不是损坏，只是这一代（版本/密钥）的索引不适用：保留文件，全部按未命中处理。
                indexState = stored.version != INDEX_VERSION ? "index-version"
                    : !modVersion.equals(stored.modVersion) ? "mod-version"
                        : !serverKeyFingerprint.equals(stored.serverKeyFp) ? "server-key" : "password";
                retiredCacheFiles.addAll(ownedFiles(parsed));
                retiredManaged.addAll(managed.keySet());
                return;
            }
            entries.putAll(parsed);
            indexState = "loaded";
        } catch (Exception | LinkageError malformed) {
            indexState = "malformed";
            entries.clear();
            retiredCacheFiles.clear();
            retiredManaged.clear();
            ysmu.LOG.warn(
                "Model index cache {} is malformed ({}); discarding it and rebuilding every model",
                indexFile,
                malformed.getMessage());
            discard();
        }
    }

    /**
     * 查一次命中：指纹一致，且磁盘上的缓存文件仍然通过了 {@link ModelCacheWriter} 那套判定。
     *
     * <p>
     * 指纹在<b>看条目之前</b>就算：同一次 reload 里 {@link #record} 会复用它，于是索引里记的永远是
     * "解析之前那一刻读到的源"。万一源在解析/烘焙期间被改写，这一轮烘出的载荷与记下的指纹就不再对应，
     * 下一次 reload 会正确地未命中并重烘，而不是把旧载荷当命中发出去。
     *
     * @return 命中的条目；任何不确定的因素（源读不到、缓存文件没了、内容不符）都返回
     *         {@link Optional#empty()}，调用方走完整路径
     */
    public Optional<Entry> hit(Source source, String modelId) {
        return findHit(source, modelId).map(Hit::entry);
    }

    // ModelSourceResolver.java:116-164,189-222. The admitted descriptor used for registration
    // comes from the same observation that accepted this hit, without a second prefix read.
    private record Hit(Entry entry, @Nullable MxcCatalogSource mxc) {}

    private Optional<Hit> miss(String reason) {
        missReasons.computeIfAbsent(reason, ignored -> new LongAdder())
            .increment();
        return Optional.empty();
    }

    private Optional<Hit> findHit(Source source, String modelId) {
        if (source == null || modelId == null) {
            return Optional.empty();
        }
        try {
            // 评审 05：源指纹要整读文件，缓存校验要整读缓存文件，两者都不能放在索引的对象锁里。
            // 先冻结本轮策略与条目身份，再做 I/O，最后回到锁内只合并命中计数和复用表。
            if (!allowRestore) return miss("bypassed");
            var observed = observeSource(source, modelId);
            if (observed == null) return miss("source-unavailable");
            Entry entry;
            Entry shared;
            synchronized (this) {
                entry = entries.get(source.key());
                shared = globalCandidates.get(source.key());
            }
            Hit hit = reusable(entry, source, modelId, observed, false);
            if (hit == null) {
                if (shared != null && ServerModelManager.isGlobalRoot(source.root)) {
                    hit = reusable(shared, source, modelId, observed, true);
                    if (hit == null) return miss("shared-rejected");
                } else if (entry == null) {
                    return miss("no-entry");
                } else if (!entry.modelId.equals(modelId)) {
                    return miss("model-id");
                } else {
                    return miss(entry.fingerprint.equals(observed.digest()) ? "cache-or-policy" : "source-changed");
                }
            }
            synchronized (this) {
                if (!allowRestore) return miss("bypassed");
                restored++;
                // A hit must survive scope replacement too, otherwise every second fast reload misses it.
                recorded.put(source.key(), hit.entry());
            }
            LoadingPerf.indexHit();
            return Optional.of(hit);
        } catch (Exception | LinkageError failure) {
            ysmu.LOG.warn("Model index lookup failed for {}; rebuilding it", source.getAbsolute(), failure);
            return miss("lookup-error");
        }
    }

    @Nullable
    private Hit reusable(@Nullable Entry entry, Source source, String modelId, SourceFingerprint observed,
        boolean shared) throws IOException {
        if (entry == null || !entry.modelId.equals(modelId)
            || !entry.fingerprint.equals(observed.digest())
            || entry.scanner != source.scanner
            || !entry.namespace.equals(source.namespace)
            || !entry.relativePath.equals(source.relativePath)) return null;
        if (!shared && ServerModelManager.isGlobalRoot(source.root)) {
            try {
                validateGlobal(entry);
            } catch (MalformedIndexException invalid) {
                return null;
            }
        }
        // Older sidecars recorded both channels. A current OpenYSM-only conversion supersedes that pair.
        OpenYsm sync = entry.openYsm;
        if (Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL && sync != null && entry.md5 != null) return null;
        if (entry.md5 == null && (!Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL || sync == null)) return null;
        MxcCatalogSource mxc = observed.directMxc();
        if (entry.production != null) {
            if (mxc != null
                || source.scanner == Scanner.OPEN_YSM && !Files.isDirectory(source.absolute, LinkOption.NOFOLLOW_LINKS))
                return null;
            // The 1.7 channel still owns a separate signed file. Reject even an otherwise valid
            // pair if a stale index combines productions from different source revisions.
            if (OPEN_YSM_SERVER_KEY == null || OPEN_YSM_SERVER_KEY.length != 56) return null;
            var input = ModelCacheWriter.hashSourceForProduction(entry.production);
            long[] expected = YsmCrypt.calculateModelHashes(input, OPEN_YSM_SERVER_KEY);
            if (expected[0] != sync.hash1 || expected[1] != sync.hash2) return null;
        }
        // RawModelAssembler.java:420-430 and legacy/v3/conversion/projector.cc:1024-1033. Earlier
        // folder, archive and historical entries cannot distinguish no thumbnail from a lost one.
        // Direct MXC owns its own answer even when its thumb-button is absent.
        boolean raw = source.scanner == Scanner.ZIP
            || source.scanner == Scanner.OPEN_YSM && observed.directMxc() == null;
        if (raw && entry.thumbnailDigest == null && entry.production == null) return null;
        if (entry.thumbnailDigest != null && !entry.thumbnailDigest.isEmpty()) {
            if (!raw) return null;
            try {
                entry.convertedThumbnail(source)
                    .read();
            } catch (IOException failure) {
                // A failed conversion is a miss. The source itself has not failed admission.
                CacheReadFailure.miss(modelId, failure);
                return null;
            }
        }
        if (entry.md5 != null && !convertedAvailable(entry.md5, null, shared)
            || sync != null && !convertedAvailable(sync.cacheFileName, sync, shared)) return null;
        // Do not install a new immutable working copy from the shared pool until its companion
        // signed cache and any separate thumbnail have also passed their checks.
        if (entry.production != null) {
            mxc = restoreManaged(entry.production, shared);
            if (mxc == null || entry.thumbnailDigest == null && !mxc.hasThumbnail()) return null;
        }
        return new Hit(entry, mxc);
    }

    /** 记下一次完整路径的结果。任何失败都只是"这条不入索引"，绝不打扰已经完成的登记。 */
    public void record(Source source, String modelId, ServerModelInfo legacy, OpenYsmSyncInfo syncInfo,
        @Nullable ConfigDeclarations declarations) {
        record(source, modelId, legacy, syncInfo, declarations, List.of());
    }

    private void record(Source source, String modelId, ServerModelInfo legacy, OpenYsmSyncInfo syncInfo,
        @Nullable ConfigDeclarations declarations, List<Diagnostic> diagnostics) {
        if (source == null || modelId == null || legacy == null) {
            return;
        }
        try {
            // 评审 05：与 hit 一样，指纹的整读在锁外完成；锁内只合并本轮记录。
            String fingerprint = fingerprint(source, modelId);
            if (fingerprint == null) {
                publicationFailed(source);
                return;
            }
            Entry entry = new Entry(
                source.getScanner(),
                source.getNamespace(),
                source.getRelativePath(),
                fingerprint,
                modelId,
                legacy.getType(),
                new ArrayList<>(legacy.getTextures()),
                legacy.getMd5(),
                syncInfo == null ? null : new OpenYsm(syncInfo),
                declarations == null ? null : declarations.encode(),
                legacy.getDeclaredDefaultTexture(),
                legacy.getThumbnail() == null ? ""
                    : legacy.getThumbnail()
                        .convertedDigest(),
                diagnostics,
                legacy.getMxcSource() == null ? null
                    : legacy.getMxcSource()
                        .production());
            synchronized (this) {
                recorded.put(source.key(), entry);
            }
        } catch (Exception | LinkageError failure) {
            publicationFailed(source);
            ysmu.LOG
                .warn("Cannot index model cache for {}; the next reload rebuilds it", source.getAbsolute(), failure);
        }
    }

    private void publicationFailed(Source source) {
        if (ServerModelManager.isGlobalRoot(source.root)) globalPublicationFailed = true;
        else localPublicationFailed = true;
    }

    /** 旧签名（不含声明快照）；见 {@link #remember(Source, String, ServerModelInfo, OpenYsmSyncInfo)}。 */
    public void record(Source source, String modelId, ServerModelInfo legacy, OpenYsmSyncInfo syncInfo) {
        record(source, modelId, legacy, syncInfo, null);
    }

    /** 标记某个 (扫描器, 命名空间) 本轮完整扫过。 */
    public synchronized void complete(Scanner scanner, String namespace) {
        if (scanner != null && namespace != null && !namespace.isEmpty()) {
            completedScans.add(scanKey(scanner, namespace));
        }
    }

    /**
     * 合并本轮的记录并原子落盘：以磁盘上的条目为基线，丢掉"本轮完整扫过"的 (扫描器, 命名空间) 的旧条目，
     * 再放上本轮记下的条目（上游 {@code ConvertedSourceIndexStore.replace/replaceScopes:71-125}）。
     *
     * @return 是否成功落盘；失败只 warn，磁盘上原来那份索引保持不变
     */
    public boolean save() {
        try {
            if (serverKeyFingerprint == null || passwordFingerprint == null) {
                return false;
            }
            Map<String, Entry> merged = new LinkedHashMap<>(entries);
            Iterator<Map.Entry<String, Entry>> iterator = merged.entrySet()
                .iterator();
            while (iterator.hasNext()) {
                Entry entry = iterator.next()
                    .getValue();
                if (completedScans.contains(scanKey(entry.getScanner(), entry.getNamespace()))) {
                    iterator.remove();
                }
            }
            merged.putAll(recorded);
            // Catalog changes revoke reuse now. Physical removal waits for one qualified startup, even when
            // several live reloads or a failed prune intervene (CachePruner.java:119-196).
            retiredCacheFiles.addAll(ownedFiles(entries));
            retiredCacheFiles.removeAll(ownedFiles(merged));
            retiredManaged.addAll(managedFiles(entries).keySet());
            retiredManaged.removeAll(managedFiles(merged).keySet());
            String text = ysmu.GSON.toJson(toStored(merged));
            if (text.equals(loadedText)) {
                // 评审 13：本轮内容/作用域未变，侧车不需要再写一遍。旧路径每轮都临时文件+回读+原子替换。
                ysmu.LOG.info("[YSMU-PERF] reload index unchanged; skipped rewrite of {}", indexFile);
            } else {
                writeAtomically(text);
                loadedText = text;
            }
            entries.clear();
            entries.putAll(merged);
            if (restored > 0) {
                ysmu.LOG
                    .info("Model index cache: restored {} model cache registration(s) from {}", restored, indexFile);
            }
            LoadingPerf.Snapshot perf = LoadingPerf.snapshotAndReset();
            ysmu.LOG.info("[YSMU-PERF] reload {} indexEntries={} restored={}", perf, merged.size(), restored);
            return true;
        } catch (Exception | LinkageError failure) {
            ysmu.LOG
                .warn("Failed to save model index cache {}; the next reload rebuilds every model", indexFile, failure);
            return false;
        }
    }

    /** 当前知道的条目数 = 磁盘基线 ∪ 本轮记录，供诊断与测试（不是两个集合的算术和）。 */
    public int entryCount() {
        Map<String, Entry> known = new LinkedHashMap<>(entries);
        known.putAll(recorded);
        return known.size();
    }

    /** 本轮命中的次数。 */
    public int restoredCount() {
        return restored;
    }

    // ---------------------------------------------------------------- 指纹

    /**
     * 源指纹：只要源的字节变了，指纹就变；只要所有输入都一模一样，指纹就一样。
     *
     * <p>
     * 输入清单（每项都能改变最终载荷，逐项说明理由）：
     * <ol>
     * <li>源自己的全部文件内容（目录递归，单文件是整个文件），每段带长度前缀、按相对路径排序。
     * <b>只比 mtime/大小是不安全的</b> —— 解压、{@code git checkout}、复制粘贴、图片重压缩都能在不改
     * mtime（或只改 mtime 不改内容）的情况下改变载荷，而这里要回答的是"载荷会一样吗"，所以取内容。</li>
     * <li>{@link Tags#VERSION}：任何一个序列化器/解析器/适配器的代码改了都会变，是上游
     * {@code ConvertedSourceIndex.fullModVersion} 的同一个围栏（{@code ConvertedSourceIndexStore:59-64}）。
     * 传统容器没有自己的烘焙版本常量，这一项是它的兜底。</li>
     * <li>{@code ModelCacheWriter.hashSourceFor}：里面已经带了 {@code OPEN_YSM_BAKE_VERSION} 与
     * {@code OPEN_YSM_SYNC_FORMAT}，直接复用而不是在这里再抄一份常量。</li>
     * <li>{@link EncryptTools#PREVIEW_MODEL_VERSION}：传统缓存容器<b>当前</b>写出的载荷版本（头部第二个字，
     * {@code EncryptTools.assembleEncryptModels} 写它；v7 加了 GUI 预览声明与 {@code lang/*.json} 语言表段，
     * v6 加了 {@code metadata.links} 段，v5 及更早仍可读）。
     * 布局一改，同一份源烘出来的 MD5 也会变。取"当前那一版"而不是某一个历史常量，是为了让这个围栏跟着
     * 容器版本走；v6 加链接段时是 {@code LINKS_MODEL_VERSION}，v7 加预览/语言段时换成
     * {@code PREVIEW_MODEL_VERSION}（{@code Tags.VERSION} 是兜底的那张网）。</li>
     * <li>{@link Config#ACCEPT_SOUND_FX}：会让 {@code ModelCacheWriter} 剥掉音效（{@code :186-194}），
     * 载荷内容随之改变。</li>
     * <li>源键本身（扫描器 + 命名空间 + 相对路径）：路径决定 modelId，也决定 {@code hashSourceFor} 的兜底内容。</li>
     * </ol>
     * server key 与 PASSWORD 的指纹不在这里逐条混入，而是放在索引文件头部做整份围栏（见 {@link #load()}）。
     *
     * @return 十六进制指纹；源读不到时返回 {@code null}（= 这条不入索引 / 不算命中）
     */
    String fingerprint(Source source, String modelId) {
        var observed = observeSource(source, modelId);
        return observed == null ? null : observed.digest();
    }

    private static String observationKey(Source source, String modelId) {
        return source.key() + '\0' + modelId + '\0' + source.getAbsolute();
    }

    private MessageDigest beginFingerprint(Source source, String modelId) {
        MessageDigest digest = newDigest();
        updateText(digest, SCHEMA);
        updateInt(digest, INDEX_VERSION);
        updateText(digest, modVersion);
        updateText(digest, serverKeyFingerprint);
        updateText(digest, passwordFingerprint);
        updateText(digest, ModelCacheWriter.hashSourceFor(null, modelId));
        updateInt(digest, EncryptTools.PREVIEW_MODEL_VERSION);
        updateText(digest, Boolean.toString(Config.ACCEPT_SOUND_FX));
        updateText(digest, source.key());
        // ConvertedScope.java:15-18. Switching the configured global root must also fence the instance copy.
        if (ServerModelManager.isGlobalRoot(source.root)) updateText(digest, globalScope());
        return digest;
    }

    /** A scanner-local result. Only the small descriptor may survive this source's conversion. */
    record DirectMxc(MxcContainer container, MxcCatalogSource source) {}

    // ModelSourceResolver.java:235-245,283-286. A candidate only selects the read strategy. The
    // existing hit() still checks the entire v5 fingerprint, conversion policy and cache contents.
    static boolean restoreDirectMxcIfHit(Source source, String modelId, BasicFileAttributes before) throws IOException {
        ModelIndexCache cache = active;
        if (cache == null || source == null || modelId == null) return false;
        if (!cache.hasCandidate(source, modelId)) {
            cache.miss(cache.allowRestore ? "no-candidate" : "bypassed");
            LoadingPerf.indexMiss();
            return false;
        }
        var observed = fingerprintSingleFile(cache.beginFingerprint(source, modelId), source, before);
        if (observed.directMxc() == null) throw new IOException("Direct MXC signature changed during scan");
        cache.observeDirectFingerprint(source, modelId, observed);
        return restoreIfHit(source, modelId);
    }

    private synchronized boolean hasCandidate(Source source, String modelId) {
        if (!allowRestore) return false;
        var local = entries.get(source.key());
        var shared = globalCandidates.get(source.key());
        return local != null && local.modelId.equals(modelId)
            || shared != null && shared.modelId.equals(modelId) && ServerModelManager.isGlobalRoot(source.root);
    }

    // A stale candidate needs a complete snapshot for conversion. Never pair that snapshot with
    // the earlier stream's fingerprint if even one byte changed between the two observations.
    private void observeDirectFingerprint(Source source, String modelId, SourceFingerprint observed)
        throws IOException {
        var previous = fingerprints.putIfAbsent(observationKey(source, modelId), observed);
        if (previous != null && (previous.directMxc() == null || !previous.digest()
            .equals(observed.digest()))) throw new IOException("Direct MXC changed during scan");
    }

    /**
     * ModelSourceResolver.java:106-140,153-161. Share one snapshot across lookup and conversion.
     * The old v5 digest is still computed over the full file, including payloads outside the prefix.
     */
    static DirectMxc observeDirectMxc(Source source, String modelId, byte[] bytes) throws IOException {
        var container = new MxcContainer(bytes);
        var descriptor = new MxcCatalogSource(source, container);
        ModelIndexCache cache = active;
        if (cache != null) {
            MessageDigest digest = cache.beginFingerprint(source, modelId);
            updateBytes(digest, bytes);
            LoadingPerf.indexSourceRead(bytes.length);
            var observed = new SourceFingerprint(Md5Utils.toHexString(digest.digest()), descriptor);
            cache.observeDirectFingerprint(source, modelId, observed);
        }
        return new DirectMxc(container, descriptor);
    }

    private SourceFingerprint observeSource(Source source, String modelId) {
        String cacheKey = observationKey(source, modelId);
        var cached = fingerprints.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        try {
            // ModelSourceResolver.java:129-136,189-199. Only a cold builtin can use the build's
            // converted candidate. Its content observation must cover exactly the bytes entering v5.
            boolean packaged = allowRestore && source.scanner == Scanner.OPEN_YSM
                && Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL
                && ServerModelManager.isBuiltinRoot(source.root)
                && !hasCandidate(source, modelId)
                && ServerModelManager.isBuiltinOrigin(source.root, modelId)
                && BuiltinModelIndex.declaredModelPaths()
                    .contains(source.relativePath);
            var fingerprint = fingerprintSourceTree(beginFingerprint(source, modelId), source, packaged);
            var previous = fingerprints.putIfAbsent(cacheKey, fingerprint);
            return previous == null ? fingerprint : previous;
        } catch (Exception | LinkageError failure) {
            ysmu.LOG.warn("Cannot fingerprint model source {}; it is rebuilt instead", source.getAbsolute(), failure);
            return null;
        }
    }

    private record FingerprintFile(Path path, String name) {}

    @Nullable
    static String observedBuiltinKey(Source source, String modelId) {
        var cache = active;
        if (cache == null || !cache.allowRestore || source == null) return null;
        var observed = cache.fingerprints.get(observationKey(source, modelId));
        return observed == null ? null : observed.builtinKey();
    }

    // BuiltinModelIndex.java:415-427. Historical clip acceptance, the writer version and the
    // diagnostic location all affect the result. Session keys only affect the later sync file.
    private static MessageDigest beginBuiltin(String location) {
        var digest = newDigest();
        updateText(digest, Tags.VERSION);
        updateText(digest, AbiVersion.CONTAINER);
        updateText(digest, AbiVersion.MODEL_SCHEMA);
        updateInt(digest, ModelCacheWriter.OPEN_YSM_BAKE_VERSION);
        updateText(digest, DefaultAnimationProfile.importProfileHash());
        updateText(digest, location);
        return digest;
    }

    static String builtinKey(Path directory, String location) throws IOException {
        var digest = beginBuiltin(location);
        if (!fingerprintDirectory(directory, digest, null))
            throw new IOException("Non-portable builtin source " + location);
        return Md5Utils.toHexString(digest.digest());
    }

    private static SourceFingerprint fingerprintSourceTree(MessageDigest digest, Source candidate, boolean packaged)
        throws IOException {
        Path source = candidate.getAbsolute();
        boolean directory = Files.isDirectory(source);
        // ModelSourceResolver.java:189-199,222 replays the converted source's diagnostics.
        // Older 1.7 folder and archive entries omitted recovered default-clip syntax. Refresh
        // those observations once without changing compiled-file fingerprints or payloads.
        if (candidate.scanner == Scanner.ZIP || (directory && candidate.scanner == Scanner.OPEN_YSM))
            updateText(digest, "raw-animation-diagnostics-v1");
        if (directory) {
            MessageDigest builtin = packaged ? beginBuiltin(candidate.relativePath) : null;
            boolean regular = fingerprintDirectory(source, digest, builtin);
            return new SourceFingerprint(
                Md5Utils.toHexString(digest.digest()),
                null,
                builtin == null || !regular
                    || !source.toAbsolutePath()
                        .normalize()
                        .equals(source.toRealPath()) ? null : Md5Utils.toHexString(builtin.digest()));
        }
        var before = candidate.scanner == Scanner.OPEN_YSM
            ? Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
            : null;
        return fingerprintSingleFile(digest, candidate, before);
    }

    private static boolean fingerprintDirectory(Path source, MessageDigest digest, @Nullable MessageDigest builtin)
        throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(ModelScanWork.readBuffer());
        // SourceStamp.java:28-74. Collect the relative name once and use the walk's attributes.
        // The 1.7 scanners follow file links and v5 still requires every byte, including same-stat edits.
        // Re-enumerate on the worker: ScanTree skips unreadable entries, and files can be added
        // after discovery without changing directory timestamps (SourceStamp.java:117-120).
        // The final inventory check gates publication, which is too late to prevent a stale hit here.
        List<FingerprintFile> files = new ArrayList<>();
        // SourceStamp.java:28-60,76-84. A link or an ambiguous separator can never identify
        // the shipped tree. Keep the existing v5 observation for ordinary folder imports.
        class DirectoryVisitor extends SimpleFileVisitor<Path> {

            boolean regular = true;

            void inspect(Path path, BasicFileAttributes attributes) {
                if (attributes.isSymbolicLink() || attributes.isOther()
                    || path.getFileName()
                        .toString()
                        .indexOf('\\') >= 0)
                    regular = false;
            }

            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
                throws IOException {
                checkFingerprintCancelled();
                inspect(directory, attributes);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                checkFingerprintCancelled();
                inspect(file, attributes);
                if (ModelScanWork.isRegularFile(file, attributes))
                    files.add(new FingerprintFile(file, relativeName(source, file)));
                return FileVisitResult.CONTINUE;
            }
        }
        var visitor = new DirectoryVisitor();
        Files.walkFileTree(source, visitor);
        files.sort(Comparator.comparing(FingerprintFile::name));
        for (FingerprintFile file : files) {
            updateText(digest, file.name());
            if (builtin != null) updateText(builtin, file.name());
            fingerprintFile(digest, file.path(), buffer, null, builtin);
        }
        return visitor.regular;
    }

    // ServerAssetTransfers.java:549-561,896-905 and DirectContainerAdmission.java:22-35.
    // Recreate the direct descriptor on explicit replay too, never from persisted path/range data.
    private static SourceFingerprint fingerprintSingleFile(MessageDigest digest, Source candidate,
        @Nullable BasicFileAttributes before) throws IOException {
        var mxc = fingerprintFile(
            digest,
            candidate.getAbsolute(),
            ByteBuffer.wrap(ModelScanWork.readBuffer()),
            before,
            null);
        return new SourceFingerprint(
            Md5Utils.toHexString(digest.digest()),
            mxc == null ? null : new MxcCatalogSource(candidate, mxc));
    }

    /**
     * PreviewStore.java:181-201 reads a fixed-size snapshot through one handle and verifies EOF.
     * Stream the v5 length-prefixed contents through a buffer shared by the directory. Standalone
     * OpenYSM files may be direct MXCs, whose metadata comes from that same stream.
     */
    @Nullable
    private static MxcContainer fingerprintFile(MessageDigest digest, Path file, ByteBuffer buffer,
        @Nullable BasicFileAttributes before, @Nullable MessageDigest builtin) throws IOException {
        checkFingerprintCancelled();
        MxcContainer mxc = null;
        int size;
        // A regular standalone source must not turn into a link between observation and open.
        // Directory scans and historical file links keep the v5 scanner's existing link behavior.
        try (var input = StorageFile.open(
            "file",
            StorageFile.Target.MODEL,
            () -> before != null && before.isRegularFile() ? Files.newByteChannel(file, LinkOption.NOFOLLOW_LINKS)
                : Files.newByteChannel(file))) {
            var channel = input.stream();
            long length = channel.size();
            if (length < 0 || length > Integer.MAX_VALUE) throw new IOException("Model index file size out of range");
            size = (int) length;
            updateInt(digest, size);
            if (builtin != null) updateInt(builtin, size);
            for (int offset = 0; offset < size;) {
                checkFingerprintCancelled();
                int count = Math.min(buffer.capacity(), size - offset);
                buffer.clear();
                buffer.limit(count);
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) <= 0) throw new IOException("Model source truncated during fingerprint");
                }
                if (offset == 0 && before != null && MxcContainer.matchesPrefix(buffer.array(), count)) {
                    mxc = MxcContainer
                        .readInlineMetadata(channel, OpenYsmFormat.checkedBinarySize(length), buffer, digest);
                    break;
                }
                digest.update(buffer.array(), 0, count);
                if (builtin != null) builtin.update(buffer.array(), 0, count);
                offset += count;
            }
            if (mxc == null) {
                buffer.clear();
                buffer.limit(1);
                if (channel.size() != length || channel.read(buffer) != -1)
                    throw new IOException("Model source changed during fingerprint");
            }
        }
        if (mxc != null) MxcCatalogSource.requireUnchanged(file, before, size);
        LoadingPerf.sourceFullRead(size);
        LoadingPerf.indexSourceRead(size);
        return mxc;
    }

    private static void checkFingerprintCancelled() throws InterruptedIOException {
        if (Thread.currentThread()
            .isInterrupted()) throw new InterruptedIOException("Model source observation cancelled");
    }

    private static String relativeName(Path root, Path file) {
        return root.relativize(file)
            .toString()
            .replace('\\', '/');
    }

    private static void updateText(MessageDigest digest, String value) {
        updateBytes(digest, (value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
    }

    /** 长度前缀让拼接无歧义（"a"+"bc" 与 "ab"+"c" 不能得到同一个指纹）。 */
    private static void updateBytes(MessageDigest digest, byte[] bytes) {
        updateInt(digest, bytes.length);
        digest.update(bytes);
    }

    private static void updateInt(MessageDigest digest, int value) {
        digest.update(new byte[] { (byte) (value >>> 24), (byte) (value >>> 16), (byte) (value >>> 8), (byte) value });
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 digest is not available", impossible);
        }
    }

    /** @return SHA-256 十六进制；{@code null}/空输入返回 {@code null}（= 这份状态拿不到，索引整体不可用） */
    private static String sha256OfBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        return sha256Hex(bytes);
    }

    /** 不定长输入的 SHA-256 十六进制（空串也有确定的摘要，用于缺省动画的内容指纹）。 */
    private static String sha256Hex(byte[] bytes) {
        return Md5Utils.toHexString(newDigest().digest(bytes));
    }

    private static String sha256OfFile(Path file) {
        try {
            if (file == null || !Files.isRegularFile(file)) {
                return null;
            }
            return sha256OfBytes(StorageFile.readAllBytes(file, StorageFile.Target.CACHE));
        } catch (Exception | LinkageError unreadable) {
            return null;
        }
    }

    // ---------------------------------------------------------------- 落盘

    /**
     * 原子写：临时文件 → 回读校验（写出来的字节必须能解析回同一份内容）→ 原子替换。
     * 因此下次启动绝不会把半截 JSON 当成有效索引；校验或替换失败时磁盘上原来那份索引保持不变。
     */
    private void writeAtomically(String text) throws IOException {
        writeAtomically(indexFile, text);
    }

    private static void writeAtomically(Path indexFile, String text) throws IOException {
        Path parent = indexFile.getParent();
        if (parent == null) {
            throw new IOException("Model index " + indexFile + " has no parent directory");
        }
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(
            parent,
            indexFile.getFileName()
                .toString(),
            TEMP_FILE_SUFFIX);
        try {
            Files.write(temporary, text.getBytes(StandardCharsets.UTF_8));
            String readBack = new String(
                StorageFile.readAllBytes(temporary, StorageFile.Target.INDEX),
                StandardCharsets.UTF_8);
            if (!text.equals(ysmu.GSON.toJson(ysmu.GSON.fromJson(readBack, StoredIndex.class)))) {
                throw new IOException("Model index verification failed after writing " + temporary);
            }
            try {
                Files.move(temporary, indexFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicMoveUnsupported) {
                Files.move(temporary, indexFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void discard() {
        try {
            Files.deleteIfExists(indexFile);
        } catch (Exception | LinkageError failure) {
            ysmu.LOG.warn("Failed to delete malformed model index cache {}", indexFile, failure);
        }
    }

    private static Map<String, Entry> parse(StoredIndex stored) {
        if (stored.version < INDEX_VERSION && stored.retiredManaged != null)
            throw new MalformedIndexException("unexpected managed retirement in old index");
        if (stored.retiredManaged != null) {
            for (String file : stored.retiredManaged) {
                if (file == null || !MANAGED_ID.matcher(file)
                    .matches()) throw new MalformedIndexException("invalid retired production location");
            }
        }
        if (stored.retired != null) {
            for (String file : stored.retired) {
                if (!ServerModelInfo.hasWellFormedCacheFileName(file))
                    throw new MalformedIndexException("invalid retired cache location");
            }
        }
        if (stored.entries == null) {
            throw new MalformedIndexException("no entries array");
        }
        if (stored.entries.size() > MAX_ENTRIES) {
            throw new MalformedIndexException("too many entries: " + stored.entries.size());
        }
        Map<String, Entry> parsed = new LinkedHashMap<>();
        for (StoredEntry entry : stored.entries) {
            if (entry == null) {
                throw new MalformedIndexException("null entry");
            }
            Entry converted = entry.toEntry();
            if (stored.version < INDEX_VERSION && converted.production != null)
                throw new MalformedIndexException("unexpected managed production in old index");
            if (parsed.put(converted.key(), converted) != null) {
                throw new MalformedIndexException("duplicate entry " + converted.key());
            }
        }
        return parsed;
    }

    private StoredIndex toStored(Map<String, Entry> merged) {
        StoredIndex stored = new StoredIndex();
        stored.schema = SCHEMA;
        stored.version = INDEX_VERSION;
        stored.modVersion = modVersion;
        stored.serverKeyFp = serverKeyFingerprint;
        stored.passwordFp = passwordFingerprint;
        List<StoredEntry> list = new ArrayList<>(merged.size());
        for (Entry entry : new TreeMap<>(merged).values()) {
            list.add(StoredEntry.of(entry));
        }
        stored.entries = list;
        if (!retiredCacheFiles.isEmpty()) stored.retired = new ArrayList<>(retiredCacheFiles);
        if (!retiredManaged.isEmpty()) stored.retiredManaged = new ArrayList<>(retiredManaged);
        return stored;
    }

    private static Set<String> ownedFiles(Map<String, Entry> sources) {
        Set<String> files = new TreeSet<>();
        for (Entry entry : sources.values()) {
            if (ServerModelInfo.hasWellFormedCacheFileName(entry.md5)) files.add(entry.md5);
            if (entry.openYsm != null && ServerModelInfo.hasWellFormedCacheFileName(entry.openYsm.cacheFileName))
                files.add(entry.openYsm.cacheFileName);
        }
        return files;
    }

    private static Map<String, Entry> managedFiles(Map<String, Entry> sources) {
        var files = new LinkedHashMap<String, Entry>();
        for (Entry entry : sources.values()) {
            var production = entry.production;
            if (production == null) continue;
            var previous = files.putIfAbsent(production.fileId(), entry);
            if (previous != null && (!production.equals(previous.production)
                || !entry.openYsm.cacheFileName.equals(previous.openYsm.cacheFileName)))
                throw new MalformedIndexException("inconsistent managed production reference");
        }
        return files;
    }

    /**
     * CachePruner.java:64-79,119-196. Called inside the startup owner's exclusive process window. Unknown
     * files stay unowned, including other 32-hex names. Partial deletion preserves every retired location for
     * the next eligible scan. The sidecar also protects indexed sources hidden by a registration conflict.
     */
    public static int pruneRetiredCaches(Path directory, Map<String, ServerModelInfo> models,
        Map<String, OpenYsmSyncInfo> syncModels) throws IOException {
        return pruneRetiredCaches(directory, models.values(), syncModels.values());
    }

    // At startup a previous publication can remain readable while a candidate with the same model
    // names is prepared. Protect both sets without merging away one of the versions by model name.
    public static int pruneRetiredCaches(Path directory, Collection<ServerModelInfo> models,
        Collection<OpenYsmSyncInfo> syncModels) throws IOException {
        Path index = directory.resolve(INDEX_FILE_NAME);
        if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing model index");
        var stored = ysmu.GSON.fromJson(Files.readString(index, StandardCharsets.UTF_8), StoredIndex.class);
        if (stored == null || stored.scope != null || !SCHEMA.equals(stored.schema) || stored.version != INDEX_VERSION)
            throw new IOException("Unrecognized model index");
        var entries = parse(stored);
        if ((stored.retired == null || stored.retired.isEmpty())
            && (stored.retiredManaged == null || stored.retiredManaged.isEmpty())) return 0;
        var activeNames = ModelCacheWriter.registeredCacheFileNames(models, syncModels);
        for (String name : ownedFiles(entries)) activeNames.add(name.toLowerCase(Locale.ROOT));
        var activeManaged = new TreeSet<>(managedFiles(entries).keySet());
        for (var model : models) {
            if (model == null || model.getMxcSource() == null) continue;
            var production = model.getMxcSource()
                .production();
            if (production != null) activeManaged.add(production.fileId());
        }
        var working = prunePool(directory, stored.retired, activeNames);
        var managed = stored.retiredManaged == null || stored.retiredManaged.isEmpty()
            ? new Pruned(0, stored.retiredManaged)
            : prunePool(MxcCatalogSource.convertedDirectory(directory), stored.retiredManaged, activeManaged);
        if (!Objects.equals(working.retained(), stored.retired)
            || !Objects.equals(managed.retained(), stored.retiredManaged)) {
            stored.retired = working.retained();
            stored.retiredManaged = managed.retained();
            writeAtomically(index, ysmu.GSON.toJson(stored));
        }
        return working.removed() + managed.removed();
    }

    private record Pruned(int removed, @Nullable List<String> retained) {}

    private static Pruned prunePool(Path directory, @Nullable List<String> retired, Set<String> activeNames)
        throws IOException {
        if (retired == null || retired.isEmpty()) return new Pruned(0, retired);
        var pool = DirectoryAccess.ensureDirectory(directory);
        int removed = 0;
        var retained = new ArrayList<String>();
        for (String file : retired) {
            if (Thread.currentThread()
                .isInterrupted()) throw new InterruptedIOException("Cache cleanup cancelled");
            if (activeNames.contains(file.toLowerCase(Locale.ROOT))) {
                retained.add(file);
                continue;
            }
            try {
                pool.delete(file, pool.fileIdentity(file));
                removed++;
            } catch (NoSuchFileException absent) {
                // A failed previous deletion batch may already have removed this object.
            }
        }
        return new Pruned(removed, retained.isEmpty() ? null : retained);
    }

    private static String scanKey(Scanner scanner, String namespace) {
        return scanner.id() + '/' + namespace;
    }

    // ---------------------------------------------------------------- 类型

    /**
     * 记录这条条目的是哪一个扫描器。上游只有一个 resolver（raw directory 与 archive 都从
     * {@code ModelSourceResolver} 走），本仓有四个缓存步骤，所以键里必须区分。{@link #ZIP} 与
     * {@link #OPEN_YSM}/{@link #LEGACY_FOLDER} 是不同步骤：ZIP 源是文件、走 {@link ZipModelFormat} 的暂存目录，
     * 指纹覆盖的是 zip 文件本身的字节；同相对路径的目录与 zip 不会互相命中。
     */
    public enum Scanner {

        OPEN_YSM("openysm"),
        LEGACY_FOLDER("folder"),
        LEGACY_YSM("ysm"),
        /** {@code <name>.zip} 模型包：见 {@link ZipModelFormat}。 */
        ZIP("zip");

        private final String id;

        Scanner(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }

        static Scanner byId(String id) {
            for (Scanner scanner : values()) {
                if (scanner.id.equals(id)) {
                    return scanner;
                }
            }
            return null;
        }
    }

    /**
     * 一个源：哪个扫描器、哪个扫描根（命名空间）、根内相对路径。形状取上游的
     * {@code <rootKind>/<relativePath>}（{@code ModelSourceResolver:63-64}）再加一层扫描器。
     */
    public static final class Source {

        private final Scanner scanner;
        private final String namespace;
        private final String relativePath;
        private final Path absolute;
        /**
         * 扫描根（绝对规范化）。{@link #key()} 只带命名空间，所以它不进索引键；但"命中重放"要按来源优先级登记
         * （第 6 项：{@code ServerModelManager.registerModel} 只有同时拿到来源与扫描根才能判定内置），
         * {@code config/ysmu/custom} 与 {@code config/ysmu/builtin} 的命名空间恰好不同名时也不能靠名字猜。
         */
        private final Path root;

        private Source(Scanner scanner, String namespace, String relativePath, Path absolute, Path root) {
            this.scanner = scanner;
            this.namespace = namespace;
            this.relativePath = relativePath;
            this.absolute = absolute;
            this.root = root;
        }

        /**
         * @return 这个源；参数缺失或源不在根下时返回 {@code null}，索引整条链于是都当未命中，
         *         不会把异常抛回扫描器
         */
        public static Source of(Scanner scanner, Path root, Path source) {
            if (scanner == null || root == null || source == null) {
                return null;
            }
            String namespace = namespaceOf(root);
            if (namespace.isEmpty()) {
                return null;
            }
            final Path relative;
            try {
                relative = root.relativize(source);
            } catch (IllegalArgumentException notARelativePath) {
                return null;
            }
            String relativePath = relative.toString()
                .replace('\\', '/');
            if (relativePath.isEmpty() || relativePath.startsWith("../")) {
                return null;
            }
            return new Source(
                scanner,
                namespace,
                relativePath,
                source.toAbsolutePath()
                    .normalize(),
                root.toAbsolutePath()
                    .normalize());
        }

        /** 扫描根的名字就是命名空间（{@code config/ysmu/custom} → {@code custom}）。 */
        public static String namespaceOf(Path root) {
            if (ServerModelManager.isGlobalRoot(root)) return "global";
            if (root == null || root.getFileName() == null) {
                return "";
            }
            return root.getFileName()
                .toString();
        }

        public String key() {
            return scanner.id() + '/' + namespace + '/' + relativePath;
        }

        public Scanner getScanner() {
            return scanner;
        }

        public String getNamespace() {
            return namespace;
        }

        public String getRelativePath() {
            return relativePath;
        }

        public Path getAbsolute() {
            return absolute;
        }

        /** 这个源所属扫描根的绝对规范化路径；判内置身份用（见 {@code root} 字段的注释）。 */
        public Path getRoot() {
            return root;
        }

        @Override
        public String toString() {
            return key();
        }
    }

    /** {@link OpenYsmSyncInfo} 的持久化形态（本来就全是不可变标量）。 */
    public static final class OpenYsm {

        private final String modelId;
        private final String cacheFileName;
        private final long hash1;
        private final long hash2;
        private final int format;
        private final boolean customSkinModel;

        public OpenYsm(OpenYsmSyncInfo info) {
            this(
                modelIdOf(info),
                cacheFileNameOf(info),
                info.getHash1(),
                info.getHash2(),
                info.getFormat(),
                info.isCustomSkinModel());
        }

        public OpenYsm(String modelId, String cacheFileName, long hash1, long hash2, int format,
            boolean customSkinModel) {
            this.modelId = requireText(modelId, "openYsm.modelId");
            this.cacheFileName = requireText(cacheFileName, "openYsm.cacheFileName");
            this.hash1 = hash1;
            this.hash2 = hash2;
            this.format = format;
            this.customSkinModel = customSkinModel;
        }

        private static String modelIdOf(OpenYsmSyncInfo info) {
            if (info == null) {
                throw new MalformedIndexException("missing openYsm");
            }
            return info.getModelId();
        }

        private static String cacheFileNameOf(OpenYsmSyncInfo info) {
            return info == null ? null : info.getCacheFileName();
        }

        public String getModelId() {
            return modelId;
        }

        public String getCacheFileName() {
            return cacheFileName;
        }

        public long getHash1() {
            return hash1;
        }

        public long getHash2() {
            return hash2;
        }

        public int getFormat() {
            return format;
        }

        public boolean isCustomSkinModel() {
            return customSkinModel;
        }
    }

    /**
     * 一条索引条目：{@link ServerModelInfo}、可选的 {@link OpenYsmSyncInfo} 与可选的
     * {@link ConfigDeclarations} 的全部可观察字段。与上游的 {@code ConvertedSourceIndex} 一样，必备字段缺失/为空
     * 一律当作损坏（构造时抛）。
     * <p>
     * phase78：{@code configDeclarations} 是服务端 config 动作/roaming 校验所需的模型设置声明快照，也随条目持久化；
     * 命中重放时按原样交回 {@link ServerModelManager#registerModel}，否则命中路径的服务端行为会和完整路径分叉。
     */
    public static final class Entry {

        private final Scanner scanner;
        private final String namespace;
        private final String relativePath;
        private final String fingerprint;
        private final String modelId;
        private final Type type;
        private final List<String> textures;
        private final String declaredDefaultTexture;
        @Nullable
        private final String thumbnailDigest;
        private final List<Diagnostic> diagnostics;
        @Nullable
        private final String md5;
        private final OpenYsm openYsm;
        @Nullable
        private final Production production;
        @Nullable
        private final ConfigDeclarations configDeclarations;

        /** 旧构造器（不含声明快照），等价于声明为 {@code null} 的新构造器。 */
        public Entry(Scanner scanner, String namespace, String relativePath, String fingerprint, String modelId,
            Type type, List<String> textures, String md5, OpenYsm openYsm) {
            this(scanner, namespace, relativePath, fingerprint, modelId, type, textures, md5, openYsm, null);
        }

        public Entry(Scanner scanner, String namespace, String relativePath, String fingerprint, String modelId,
            Type type, List<String> textures, String md5, OpenYsm openYsm, @Nullable String configDeclarationsJson) {
            this(
                scanner,
                namespace,
                relativePath,
                fingerprint,
                modelId,
                type,
                textures,
                md5,
                openYsm,
                configDeclarationsJson,
                "",
                "",
                List.of(),
                null);
        }

        private Entry(Scanner scanner, String namespace, String relativePath, String fingerprint, String modelId,
            Type type, List<String> textures, String md5, OpenYsm openYsm, @Nullable String configDeclarationsJson,
            String declaredDefaultTexture, @Nullable String thumbnailDigest, List<Diagnostic> diagnostics,
            @Nullable Production production) {
            this.scanner = require(scanner, "scanner");
            this.namespace = requireText(namespace, "namespace");
            this.relativePath = requireText(relativePath, "source");
            this.fingerprint = requireText(fingerprint, "fingerprint");
            this.modelId = requireText(modelId, "modelId");
            this.type = require(type, "type");
            if (md5 == null && openYsm == null) {
                throw new MalformedIndexException("entry has no reusable cache");
            }
            this.md5 = md5 == null ? null : requireText(md5, "md5");
            List<String> copy = new ArrayList<>();
            for (String texture : require(textures, "textures")) {
                copy.add(requireText(texture, "texture"));
            }
            this.textures = Collections.unmodifiableList(copy);
            this.declaredDefaultTexture = require(declaredDefaultTexture, "declaredDefaultTexture");
            if (thumbnailDigest != null && !thumbnailDigest.isEmpty()
                && !SOURCE_HASH.matcher(thumbnailDigest)
                    .matches())
                throw new MalformedIndexException("bad thumbnail digest");
            this.thumbnailDigest = thumbnailDigest;
            this.diagnostics = List.copyOf(diagnostics);
            this.openYsm = openYsm;
            this.configDeclarations = decodeConfigDeclarations(configDeclarationsJson);
            if (production != null) {
                production.validate();
                if (scanner != Scanner.OPEN_YSM && scanner != Scanner.ZIP || type != Type.FOLDER
                    || openYsm == null
                    || !modelId.equals(openYsm.modelId)
                    || !openYsm.cacheFileName
                        .equals(String.format(Locale.US, "%016x%016x", openYsm.hash1, openYsm.hash2))
                    || configDeclarations == null
                    || !production.modelId()
                        .equals(configDeclarations.stableModelId)
                    || !production.sourceRevision()
                        .equals(configDeclarations.sha256))
                    throw new MalformedIndexException("inconsistent managed production identity");
            }
            this.production = production;
        }

        /** 索引里的声明快照；{@code null} 表示这条条目没有记录声明（旧签名写入的条目）。 */
        @Nullable
        public ConfigDeclarations toConfigDeclarations() {
            return configDeclarations;
        }

        /** 声明快照的持久化形态；{@code null} 时 JSON 里写 {@code null}（下次照旧不登记声明）。 */
        @Nullable
        String getConfigDeclarationsJson() {
            return configDeclarations == null ? null : configDeclarations.encode();
        }

        /** 损坏的声明 JSON 等同条目损坏（索引整份作废并重建），绝不重放半份声明。 */
        @Nullable
        private static ConfigDeclarations decodeConfigDeclarations(@Nullable String json) {
            if (json == null) {
                return null;
            }
            try {
                return ConfigDeclarations.decode(json);
            } catch (IllegalArgumentException malformed) {
                throw new MalformedIndexException("bad config declarations: " + malformed.getMessage());
            }
        }

        public String key() {
            return scanner.id() + '/' + namespace + '/' + relativePath;
        }

        /**
         * 重建完整路径当初放进 {@code CACHE_NAME_INFO} 的那个对象。贴图集合的顺序照旧，
         * 因为 {@code ServerModelInfo.getTexture()} 取的是第一个元素。
         */
        public ServerModelInfo toServerModelInfo() {
            ServerModelInfo info = new ServerModelInfo(new LinkedHashSet<>(textures), type, declaredDefaultTexture);
            info.setMd5(md5);
            return info;
        }

        @Nullable
        private PreviewStore.Embedded convertedThumbnail(Source source) {
            if (thumbnailDigest == null || thumbnailDigest.isEmpty()) return null;
            var key = PreviewKey
                .of(modelId, toServerModelInfo(), Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL ? toOpenYsmSyncInfo() : null);
            return PreviewStore.server(source.getRoot())
                .converted(key, thumbnailDigest);
        }

        /** @return 完整路径当初放进 {@code OPEN_YSM_SYNC_INFO} 的对象；{@code null} 表示当初没登记。 */
        public OpenYsmSyncInfo toOpenYsmSyncInfo() {
            if (openYsm == null) {
                return null;
            }
            return new OpenYsmSyncInfo(
                openYsm.getModelId(),
                openYsm.getCacheFileName(),
                openYsm.getHash1(),
                openYsm.getHash2(),
                openYsm.getFormat(),
                openYsm.isCustomSkinModel());
        }

        public Scanner getScanner() {
            return scanner;
        }

        public String getNamespace() {
            return namespace;
        }

        public String getRelativePath() {
            return relativePath;
        }

        public String getFingerprint() {
            return fingerprint;
        }

        public String getModelId() {
            return modelId;
        }

        public Type getType() {
            return type;
        }

        public List<String> getTextures() {
            return textures;
        }

        @Nullable
        public String getMd5() {
            return md5;
        }

        public OpenYsm getOpenYsm() {
            return openYsm;
        }
    }

    // ---------------------------------------------------------------- 文件里的 JSON 形状

    /**
     * 磁盘形状的 DTO。刻意不用 record：1.7.10 这边运行时带的 Gson 早于支持 record 的版本，
     * 反序列化走字段反射而不是规范构造器；字段用可空类型，缺失就是 {@code null}，能被判成损坏。
     */
    private static final class StoredIndex {

        String schema;
        int version;
        /** Only shared catalogs have a scope. They can never authorize retirement in an instance directory. */
        String scope;
        String modVersion;
        String serverKeyFp;
        String passwordFp;
        List<StoredEntry> entries;
        List<String> retired;
        List<String> retiredManaged;
    }

    private static final class StoredEntry {

        String scanner;
        String namespace;
        String source;
        String fingerprint;
        String modelId;
        String type;
        List<String> textures;
        String declaredDefaultTexture;
        String thumbnailDigest;
        List<StoredDiagnostic> diagnostics;
        @Nullable
        String md5;
        StoredOpenYsm openYsm;
        StoredProduction production;
        /** phase78：{@link ConfigDeclarations#encode()} 的 JSON；旧签名写入的条目为 {@code null}。 */
        String configDeclarations;

        static StoredEntry of(Entry entry) {
            StoredEntry stored = new StoredEntry();
            stored.scanner = entry.getScanner()
                .id();
            stored.namespace = entry.getNamespace();
            stored.source = entry.getRelativePath();
            stored.fingerprint = entry.getFingerprint();
            stored.modelId = entry.getModelId();
            stored.type = entry.getType()
                .name();
            stored.textures = entry.getTextures();
            stored.declaredDefaultTexture = entry.declaredDefaultTexture;
            stored.thumbnailDigest = entry.thumbnailDigest;
            if (!entry.diagnostics.isEmpty()) {
                stored.diagnostics = new ArrayList<>();
                for (var item : entry.diagnostics) stored.diagnostics.add(new StoredDiagnostic(item));
            }
            stored.md5 = entry.getMd5();
            stored.openYsm = entry.getOpenYsm() == null ? null : StoredOpenYsm.of(entry.getOpenYsm());
            stored.production = entry.production == null ? null : new StoredProduction(entry.production);
            stored.configDeclarations = entry.getConfigDeclarationsJson();
            return stored;
        }

        Entry toEntry() {
            Scanner byId = Scanner.byId(scanner);
            if (byId == null) {
                throw new MalformedIndexException("unknown scanner " + scanner);
            }
            if (type == null) {
                throw new MalformedIndexException("missing type");
            }
            return new Entry(
                byId,
                namespace,
                source,
                fingerprint,
                modelId,
                Type.valueOf(type),
                textures,
                md5,
                openYsm == null ? null : openYsm.toOpenYsm(),
                configDeclarations,
                declaredDefaultTexture,
                thumbnailDigest,
                readDiagnostics(),
                production == null ? null : production.toProduction());
        }

        private List<Diagnostic> readDiagnostics() {
            if (diagnostics == null) return List.of();
            var items = new ArrayList<Diagnostic>();
            for (var item : diagnostics) {
                var kind = require(item.kind, "diagnostic kind");
                if (kind == Kind.INVALID || kind == Kind.ACCESS || kind == Kind.DUPLICATE)
                    throw new MalformedIndexException("invalid warning kind");
                items.add(
                    new Diagnostic(
                        kind,
                        requireText(item.field, "diagnostic field"),
                        require(item.reason, "diagnostic detail"),
                        item.segmentIndex,
                        item.sourceOffset));
            }
            return items;
        }
    }

    /** Gson in 1.7.10 cannot instantiate records directly. */
    private static final class StoredDiagnostic {

        Kind kind;
        String field;
        String reason;
        int segmentIndex;
        int sourceOffset;

        StoredDiagnostic(Diagnostic item) {
            kind = item.kind();
            field = item.field();
            reason = item.reason();
            segmentIndex = item.segmentIndex();
            sourceOffset = item.sourceOffset();
        }
    }

    // ConvertedSourceIndexStore.java:155-193. Never deserialize a record directly with 1.7's Gson.
    // Preserve all facts needed for prefix admission and the original source revision used by 1.7.
    private static final class StoredProduction {

        String fileId;
        String modelId;
        String containerId;
        Integer prefixLength;
        Integer fileSize;
        String prefixDigest;
        String sourceRevision;
        String fileDigest;

        StoredProduction(Production production) {
            fileId = production.fileId();
            modelId = production.modelId();
            containerId = production.containerId();
            prefixLength = production.prefixLength();
            fileSize = production.fileSize();
            prefixDigest = production.prefixDigest();
            sourceRevision = production.sourceRevision();
            fileDigest = production.fileDigest();
        }

        Production toProduction() {
            return new Production(
                requireText(fileId, "production.fileId"),
                requireText(modelId, "production.modelId"),
                requireText(containerId, "production.containerId"),
                require(prefixLength, "production.prefixLength"),
                require(fileSize, "production.fileSize"),
                requireText(prefixDigest, "production.prefixDigest"),
                requireText(sourceRevision, "production.sourceRevision"),
                requireText(fileDigest, "production.fileDigest"));
        }
    }

    private static final class StoredOpenYsm {

        String modelId;
        String cacheFileName;
        Long hash1;
        Long hash2;
        Integer format;
        Boolean customSkinModel;

        static StoredOpenYsm of(OpenYsm openYsm) {
            StoredOpenYsm stored = new StoredOpenYsm();
            stored.modelId = openYsm.getModelId();
            stored.cacheFileName = openYsm.getCacheFileName();
            stored.hash1 = openYsm.getHash1();
            stored.hash2 = openYsm.getHash2();
            stored.format = openYsm.getFormat();
            stored.customSkinModel = openYsm.isCustomSkinModel();
            return stored;
        }

        OpenYsm toOpenYsm() {
            return new OpenYsm(
                requireText(modelId, "openYsm.modelId"),
                requireText(cacheFileName, "openYsm.cacheFileName"),
                require(hash1, "openYsm.hash1"),
                require(hash2, "openYsm.hash2"),
                require(format, "openYsm.format"),
                customSkinModel != null && customSkinModel);
        }
    }

    /**
     * 索引数据不合法：文件级损坏（不是"这一代索引"）或某条条目的字段缺失/不认识。
     * 与上游 {@code ConvertedSourceIndexStore.MalformedIndexException} 同一形状，一律按"整份不可用"处理。
     */
    private static final class MalformedIndexException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private MalformedIndexException(String message) {
            super(message);
        }
    }

    private static <T> T require(T value, String name) {
        if (value == null) {
            throw new MalformedIndexException("missing " + name);
        }
        return value;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isEmpty()) {
            throw new MalformedIndexException("missing " + name);
        }
        return value;
    }
}
