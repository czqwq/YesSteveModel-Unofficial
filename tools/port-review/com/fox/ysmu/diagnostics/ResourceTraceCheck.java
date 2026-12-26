package com.fox.ysmu.diagnostics;

import java.awt.image.BufferedImage;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;

import com.fox.ysmu.client.audio.AudioResourceTrace;
import com.fox.ysmu.client.audio.AudioResourceTraceCheck;
import com.fox.ysmu.format.AssetLoadException;
import com.fox.ysmu.model.format.ModelScanWork;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.storage.PlayerPreferences;
import com.fox.ysmu.model.storage.StorageFile;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Location;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.util.DirectoryAccess;

/** Standalone checks for the RESOURCE owner, direct outcomes and bounded one-second summary. */
public final class ResourceTraceCheck {
    private static int passed;

    private ResourceTraceCheck() {}

    public static void main(String[] args) throws Exception {
        var now = new AtomicLong();
        var runtime = new TraceRuntime(LogManager.getLogger("ResourceTraceCheck"), now::get, Map.of());
        var client = runtime.client(Map.of());
        var trace = client.context();
        var lines = new ArrayList<String>();
        client.setDisplay((time, level, category, line) -> lines.add(level + " " + category + " " + line));
        Object lazy = new Object() {
            @Override
            public String toString() {
                throw new AssertionError("Disabled trace inspected the resource");
            }
        };
        TextureTrace.COLD_DECODE.report(trace, lazy);
        TextureTrace.Failure.UPLOAD.report(trace, lazy, new IOException());
        AudioResourceTrace.LOCAL_CHUNK.count(trace, lazy);
        check(lines.isEmpty(), "disabled");
        client.set(TraceCategory.RESOURCE, true);
        try (var binding = StorageTrace.use(trace)) {
            check(ResourceTrace.current() == trace && ResourceTrace.client() == trace, "borrowed client scope");
            try (var nested = StorageTrace.batch(runtime.startup.context())) {
                check(ResourceTrace.current() == runtime.startup.context(), "nested batch");
            }
            check(ResourceTrace.current() == trace, "scope restored");
            TextureTrace.COLD_DECODE.report(trace, "base");
            TextureTrace.decodeFailed(trace, "normal", AssetLoadException.access("read"));
            TextureTrace.decodeFailed(trace, "base", new IOException("bad pixels"));
            AudioResourceTrace.Failure.PREPARE.report(trace, "ogg", AssetLoadException.content("bad packet"));
            AudioResourceTrace.Failure.INPUT.report(trace, "ogg", new IOException("gone"));
            has(lines, "INFO RESOURCE origin=client tex-cold resource=base result=success");
            has(lines, "ERROR RESOURCE origin=client t-decode-access resource=normal result=failed");
            has(lines, "t-decode-content resource=base result=failed");
            has(lines, "a-prep-content resource=ogg result=failed");
            has(lines, "a-read-access resource=ogg result=failed");
            int prior = lines.size();
            TextureTrace.Failure.REGISTER.report(trace, "base", new CancellationException());
            AudioResourceTrace.Failure.INPUT.report(trace, "ogg", new CancellationException());
            check(lines.size() == prior, "cancellations are not errors");
            failures(trace, lines);
        }
        check(StorageTrace.current() == null, "storage scope released");
        client.set(TraceCategory.STORAGE, true);
        preview(trace, lines);
        has(lines, "INFO STORAGE origin=client file_open operation=staging target=PREVIEW");
        has(lines, "file_close operation=cache target=PREVIEW");
        storage(trace, lines);
        lines.clear();
        AudioResourceTraceCheck.verify(trace);
        has(lines, "aud-pcm-miss resource=");
        has(lines, "aud-no-retain resource=");
        has(lines, "result=rejected");
        has(lines, "aud-retain resource=");
        AudioResourceTrace.DECODER_CREATED.count(trace, "a");
        AudioResourceTrace.DECODER_CREATED.count(trace, "b");
        now.set(TraceRuntime.WINDOW_NANOS - 1);
        runtime.flushDue();
        check(lines.stream().noneMatch(line -> line.contains("window-ms=")), "no early flush");
        now.incrementAndGet();
        runtime.flushDue();
        has(lines, "window-ms=1000");
        has(lines, "aud-local-chunk=1");
        has(lines, "aud-evict=1");
        has(lines, "aud-expire=1");
        has(lines, "aud-cache-close=1");
        has(lines, "aud-decode-cold=2");
        has(lines, "f-read=1");
        has(lines, "f-read-fail=1");
        check(lines.stream().noneMatch(line -> line.contains("private-storage-")), "storage paths not sampled");
        has(lines, "samples-omitted=2");
        lines.clear();
        AudioResourceTrace.LOCAL_CHUNK.count(trace, "stale");
        client.set(TraceCategory.RESOURCE, false);
        client.set(TraceCategory.RESOURCE, true);
        now.addAndGet(TraceRuntime.WINDOW_NANOS);
        runtime.flushDue();
        check(lines.isEmpty(), "disabled scope dropped pending counts");
        cacheIndexes();
        System.out.println("RESOURCE_TRACE_RESULT pass=" + passed + " fail=0");
    }

    // NativeBusinessObject.java:131-187 and CacheMaintenance.java:81-90. Exercise real SQLite outcomes
    // with an isolated trace window so other resource checks cannot satisfy the database assertions.
    private static void cacheIndexes() throws IOException {
        var now = new AtomicLong();
        var runtime = new TraceRuntime(LogManager.getLogger("CacheTraceCheck"), now::get, Map.of());
        var client = runtime.client(Map.of());
        var lines = new ArrayList<String>();
        client.setDisplay((time, level, category, line) -> lines.add(line));
        client.set(TraceCategory.STORAGE, true);
        String key = "private-cache-key";
        String container = "private-cache-container";
        var object = new Location("a".repeat(32), 42, "b".repeat(64));
        var folder = Files.createTempDirectory("private-cache-trace-");
        try (var binding = StorageTrace.use(client.context())) {
            var root = DirectoryAccess.ensureDirectory(folder);
            NativeCacheIndex catalog;
            try {
                catalog = new NativeCacheIndex(root, Role.CATALOG);
            } catch (NativeCacheIndex.UnavailableException legacy) {
                System.out.println("SKIP cache trace checks without the optional ABI 3 cache module");
                return;
            }
            try (catalog; var remote = new NativeCacheIndex(root, Role.REMOTE);
                var bake = new NativeCacheIndex(root, Role.BAKE)) {
                check(catalog.lookup("models", key, "1") == null, "catalog miss");
                catalog.publish("models", key, "1", object, container);
                check(object.equals(catalog.lookup("models", key, "1")), "catalog hit");
                check(catalog.maintenance(-2, -1, false).equals("0:-1:0"), "new maintenance state");
                catalog.maintenance(-1, -1, true);
                check(catalog.maintenance(0, 100, false).equals("0"), "stale completion declined");
                check(catalog.maintenance(1, 100, false).equals("1"), "current completion accepted");
                check(bake.pageBakes("").isEmpty(), "empty page from a present bake index");
                try {
                    catalog.readUsage(container);
                    throw new AssertionError("Usage lookup accepted a catalog index");
                } catch (IOException expected) {
                    has(lines, "db_failed database=catalog operation=readUsage");
                }
                check(remote.readUsage(container) == -1, "remote usage miss");
                try {
                    remote.maxUsage(Map.of(container, -1L));
                    throw new AssertionError("Negative usage committed");
                } catch (IOException expected) {
                    has(lines, "db_failed database=remote operation=maxUsage");
                    has(lines, "db_unknown database=remote operation=maxUsage");
                }
                try (var batch = StorageTrace.batch(client.context())) {
                    remote.maxUsage(Map.of(container, 5L));
                    check(remote.readUsage(container) == 5, "usage trace observes the committed value");
                }
            }
            now.set(TraceRuntime.WINDOW_NANOS);
            runtime.flushDue();
            has(lines, "db_open database=catalog path=global");
            has(lines, "db_handle_close database=bake path=global");
            has(lines, "db_missing database=catalog operation=lookup");
            has(lines, "db_found database=catalog operation=lookup");
            has(lines, "db_commit database=catalog operation=publish");
            has(lines, "db_found database=catalog operation=readMaintenance");
            has(lines, "db_commit database=catalog operation=resetMaintenance");
            has(lines, "db_rejected database=catalog operation=completeMaintenance");
            check(lines.stream().filter(line -> line.contains("db_commit database=catalog operation=completeMaintenance"))
                .count() == 1, "only the accepted maintenance completion counts");
            has(lines, "db_found database=bake operation=pageObjects");
            has(lines, "db_missing database=remote operation=readUsage");
            has(lines, "db-commit=1");
            has(lines, "db-found=1");
            check(lines.stream().noneMatch(line -> line.contains("db_create") || line.contains("db_rollback")
                || line.contains("db_commit database=remote operation=maxUsage")),
                "unknown transaction phases never claim a commit or rollback");
            check(lines.stream().noneMatch(line -> line.contains("private-cache-") || line.contains(object.instance())
                || line.contains(object.digest()) || line.contains("Not a remote index")
                || line.contains("Negative remote usage time")), "no cache paths, keys, digests or SQLite errors");
        } finally {
            try (var children = Files.list(folder)) {
                for (var file : children.toList()) Files.deleteIfExists(file);
            }
            Files.delete(folder);
        }
    }

    private static void storage(TraceContext trace, List<String> lines) throws IOException {
        var source = Files.createTempFile("private-storage-", ".dat");
        var unavailable = new IOException(source.toString());
        try (var binding = StorageTrace.use(trace)) {
            try (var ignored = StorageFile.<Closeable>open("cache", StorageFile.Target.INDEX, () -> {
                throw unavailable;
            })) {
                throw new AssertionError("Open failure was swallowed");
            } catch (IOException failure) {
                check(failure == unavailable, "open failure preserved");
            }
            has(lines, "file_open_failed operation=cache target=INDEX");
            var file = StorageFile.<Closeable>open("cache", StorageFile.Target.CACHE, () -> () -> {
                throw unavailable;
            });
            try (file) {
                check(file.stream() != null, "opened delegate");
            } catch (IOException failure) {
                check(failure == unavailable, "close failure preserved");
            }
            file.close();
            has(lines, "file_close_failed operation=cache target=CACHE");
            check(lines.stream().noneMatch(line -> line.contains(source.toString())), "no path in failures");
            try (var batch = StorageTrace.batch(trace)) {
                var owner = StorageTrace.capture();
                ModelScanWork.execute(() -> ModelScanWork.submit(source, () -> {
                    if (StorageTrace.capture() != owner) throw new AssertionError("Lost worker trace");
                    try {
                        StorageFile.readAllBytes(source, StorageFile.Target.MODEL);
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                }), counts -> {});
                Files.delete(source);
                try {
                    StorageFile.readAllBytes(source, StorageFile.Target.MODEL);
                    throw new AssertionError("Missing source accepted");
                } catch (IOException expected) {
                    check(StorageTrace.capture() == owner, "catalog owner restored");
                }
            }
        } finally {
            Files.deleteIfExists(source);
        }
        check(StorageTrace.capture() == null, "storage scope restored after failure");
    }

    /** Called with an actual native store from the roaming suite. */
    public static void preferences(PlayerPreferences store, UUID id) {
        var now = new AtomicLong();
        var runtime = new TraceRuntime(LogManager.getLogger("PreferenceTraceCheck"), now::get, Map.of());
        var client = runtime.client(Map.of());
        var lines = new ArrayList<String>();
        client.setDisplay((time, level, category, line) -> lines.add(line));
        client.set(TraceCategory.STORAGE, true);
        String identity = "author/storage_trace";
        try (var binding = StorageTrace.use(client.context())) {
            store.readFavourite(id, identity).join();
            store.writeFavourite(id, identity, true).join();
            store.readFavourite(id, identity).join();
        }
        now.set(TraceRuntime.WINDOW_NANOS);
        runtime.flushDue();
        has(lines, "db_open database=preferences path=local");
        has(lines, "db-missing=1");
        has(lines, "db-commit=1");
        has(lines, "db-found=1");
        check(lines.stream().noneMatch(line -> line.contains(identity) || line.contains(id.toString())),
            "preferences omit model and user identity");
    }

    private static void failures(TraceContext trace, List<String> lines) throws IOException {
        var unavailable = new IOException("offline");
        ResourceTrace.cacheReadFailure(trace, "geometry_cache_load", "part", unavailable);
        has(lines, "INFO RESOURCE origin=client geometry_cache_load resource=part result=failed");
        has(lines, "ERROR RESOURCE origin=client geometry_cache_load resource=part result=failed");
        var interrupted = new IOException("cache read");
        interrupted.addSuppressed(new InterruptedIOException());
        try {
            ResourceTrace.cacheReadFailure(trace, "geometry_cache_load", "interrupted", interrupted);
            throw new AssertionError("Interrupted cache read was swallowed");
        } catch (IOException failure) {
            check(failure == interrupted, "preserved the original exception");
        }
        try {
            ResourceTrace.cacheReadFailure(trace, "geometry_cache_load", "gone",
                new IOException(new CancellationException()));
            throw new AssertionError("Nested cancellation was swallowed");
        } catch (CancellationException expected) {
            has(lines, "geometry_cache_load resource=gone result=cancelled");
            check(lines.stream().noneMatch(line -> line.contains("resource=gone result=failed")), "cancelled once");
        }
    }

    /** Interleave a peer command at a real database open, without a test hook in the cache owner. */
    public static StorageTrace.Binding whenBakeOpens(Runnable action) {
        var runtime = new TraceRuntime(LogManager.getLogger("StartupStorageCheck"), System::nanoTime, Map.of());
        var client = runtime.client(Map.of());
        client.setDisplay((time, level, category, line) -> {
            if (line.contains("db_open database=bake path=global")) action.run();
        });
        client.set(TraceCategory.STORAGE, true);
        return StorageTrace.use(client.context());
    }

    /** Run only in GlobalPreviewCheck's worker with isolated, live SQLite indexes. */
    public static void sharedPreview() throws IOException {
        int before = passed;
        var runtime = new TraceRuntime(LogManager.getLogger("SharedPreviewTraceCheck"), System::nanoTime, Map.of());
        var client = runtime.client(Map.of());
        var lines = new ArrayList<String>();
        client.setDisplay((time, level, category, line) -> lines.add(level + " " + category + " " + line));
        client.set(TraceCategory.STORAGE, true);
        var key = new PreviewKey("private-preview-model", "o:face:93");
        var image = new BufferedImage(2, 3, BufferedImage.TYPE_INT_ARGB);
        var store = PreviewStore.client();
        PreviewStore.Staged proposal;
        try (var binding = StorageTrace.use(client.context())) {
            store.accept(key, PreviewStore.encode(image), () -> true);
            has(lines, "db_commit database=remote operation=publish");
            has(lines, "INFO STORAGE origin=client file_open operation=staging target=CACHE");
            has(lines, "file_close operation=cache target=CACHE");
            check(lines.stream().noneMatch(line -> line.contains(key.model()) || line.contains(key.signature())
                || line.contains(".preview")), "display storage trace excludes model and file identities");
            image.setRGB(1, 2, 0xffc05442);
            lines.clear();
            store.acceptImage(key, image, () -> {
                has(lines, "file_close operation=staging target=CACHE");
                return false;
            });
            check(lines.stream().noneMatch(line -> line.contains("db_commit")),
                "an owner retired during staging cannot replace the shared image");
            lines.clear();
            proposal = store.stage(key, PreviewStore.encode(image));
        }
        try (proposal) {
            check(lines.stream().noneMatch(line -> line.contains("db_commit")), "staging does not commit");
            check(proposal.commit(() -> true), "shared preview commit on a separate request");
            has(lines, "db_commit database=remote operation=publish");
        }
        check(StorageTrace.capture() == null, "preview commit releases its borrowed request");
        try (var binding = StorageTrace.use(client.context())) {
            check(store.readEncodedForTransfer(key) != null, "read shared image for transfer");
            has(lines, "db_found database=remote operation=lookup");
            has(lines, "file_open operation=cache target=CACHE");
        }
        check(lines.stream().noneMatch(line -> line.contains(key.model()) || line.contains(key.signature())
            || line.contains(".preview")), "storage trace excludes model and file identities");
        System.out.println("SHARED_PREVIEW_TRACE_RESULT pass=" + (passed - before) + " fail=0");
    }

    private static void preview(TraceContext trace, List<String> lines) throws Exception {
        var root = Files.createTempDirectory("ysmu-resource-trace-");
        Path target = null;
        try {
            var store = new PreviewStore(root);
            var key = new PreviewKey("example", "o:1:2");
            var png = PreviewStore.encode(new BufferedImage(2, 3, BufferedImage.TYPE_INT_ARGB));
            PreviewStore.Staged stage;
            try (var binding = StorageTrace.use(trace)) {
                stage = store.stage(key, png);
            }
            try (stage) {
                target = stage.destination();
                check(!stage.commit(() -> false), "stale preview skipped");
                check(lines.stream().noneMatch(line -> line.contains("tex-cache-write ")), "no stale publication");
                check(stage.commit(() -> true), "current preview committed");
                has(lines, "tex-cache-write resource=");
            }
            try (var binding = StorageTrace.use(trace)) {
                check(store.read(key) != null, "preview cache hit");
                has(lines, "tex-cache resource=");
                Files.write(target, new byte[33]);
                check(store.read(key) == null, "corrupt preview remains a cache miss");
                has(lines, "preview_cache_read resource=");
                try (var ignored = new PreviewStore(target).stage(key, png)) {
                    throw new AssertionError("Preview staging accepted a file as a directory");
                } catch (IOException expected) {
                    has(lines, "tex-cache-fail resource=");
                }
            }
        } finally {
            if (target != null) Files.deleteIfExists(target);
            Files.deleteIfExists(root);
        }
    }

    private static void has(List<String> lines, String expected) {
        check(lines.stream().anyMatch(line -> line.contains(expected)), expected + " missing from " + lines);
    }

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
        passed++;
    }
}
