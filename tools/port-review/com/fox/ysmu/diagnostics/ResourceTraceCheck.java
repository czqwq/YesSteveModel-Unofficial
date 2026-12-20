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
        System.out.println("RESOURCE_TRACE_RESULT pass=" + passed + " fail=0");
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
