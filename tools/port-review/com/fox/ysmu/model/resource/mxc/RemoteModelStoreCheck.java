package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.model.storage.DerivedStorageWork;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;

/** Run standalone for the cache-off path or from GlobalCacheCheck's isolated shared SQLite worker. */
public final class RemoteModelStoreCheck {

    private static final String MODEL = "Alice/Remote@1.2.3";
    private static final byte[] PIXEL = { 12, 34, 56, -1 };

    private RemoteModelStoreCheck() {}

    public static void main(String[] args) throws IOException {
        check(!GlobalCache.enabled(), "clean cache-off process");
        exercise(false);
    }

    public static void runShared(Path cacheRoot) throws IOException {
        check(GlobalCache.enabled(), "shared cache has been initialized by isolated worker");
        exercise(true);
        exercisePages(cacheRoot.resolve("ysmu").resolve("remote"));
    }

    private static void exercise(boolean shared) throws IOException {
        var full = fixture(0);
        String revision = full.containerId();
        byte[] prefix = full.metadataPrefix();
        check(RemoteModelStore.probeMetadata(MODEL, revision).isEmpty(), "new metadata");
        reject(() -> RemoteModelStore.commitMetadataPrefix("Other/Model", revision, prefix));
        reject(() -> RemoteModelStore.commitMetadataPrefix(MODEL, revision, Arrays.copyOf(prefix, prefix.length - 1)));
        var metadata = RemoteModelStore.commitMetadataPrefix(MODEL, revision, prefix);
        prefix[0] ^= 1;
        check(Arrays.equals(metadata.metadataPrefix(), full.metadataPrefix()), "owned metadata");
        check(RemoteModelStore.probeMetadata(MODEL, revision).isPresent() == shared, "metadata persistence");
        check(RemoteModelStore.probeMetadata("Other/Model", revision).isEmpty(), "model identity isolation");
        check(RemoteModelStore.probeMetadata(MODEL, "42".repeat(32)).isEmpty(), "revision isolation");
        var first = metadata.chunkInfo("blob-1");
        var alias = metadata.chunkInfo("blob-2");
        check(RemoteModelStore.chunkKey(first).equals(RemoteModelStore.chunkKey(alias)), "name-independent key");
        var wrong = new Chunk(first.name(), "", first.offset(), first.size(), 0, 0, 0, first.hash());
        reject(() -> RemoteModelStore.probeChunks(metadata, List.of(wrong)));
        reject(() -> RemoteModelStore.probeChunks(metadata, List.of(metadata.chunkInfo("manifest"))));
        var aliases = RemoteModelStore.probeChunks(metadata, List.of(first, alias, first));
        check(aliases.missing().equals(List.of(first, alias)), "only repeated names collapse");
        reject(() -> aliases.finish(Map.of(first.name(), PIXEL)));
        reject(() -> aliases.finish(Map.of(first.name(), PIXEL, "unrequested", PIXEL)));
        reject(() -> aliases.finish(Map.of(first.name(), PIXEL, alias.name(), new byte[4])));
        check(RemoteModelStore.probeChunks(metadata, List.of(first)).missing().size() == 1,
            "a rejected page published no partial hit");

        var cancelled = new AtomicBoolean();
        var stopped = RemoteModelStore.probeChunks(metadata, List.of(first), cancelled::get);
        cancelled.set(true);
        try {
            stopped.finish(Map.of(first.name(), PIXEL));
            throw new AssertionError("cancelled publication");
        } catch (CancellationException expected) {
            check(RemoteModelStore.probeChunks(metadata, List.of(first)).missing().size() == 1,
                "withdrawn worker did not publish");
        }

        var selected = RenderTargetChunkPlan.chunks(metadata, "player", "first");
        var target = RemoteModelStore.probeChunks(metadata, selected);
        var replies = transfer(full, target.missing());
        MxcContainer prepared;
        try (var hold = shared ? new HoldWrites() : null) {
            prepared = target.finish(replies);
            replies.get(first.name())[0] ^= 1;
            if (shared) {
                check(readStored(first) == null, "finish returns without a synchronous index commit");
                var early = RemoteModelStore.probeChunks(metadata, List.of(alias)).prepared();
                check(Arrays.equals(PIXEL, early.blob(2)), "alias borrowed the verified pending write");
                early.blob(2)[0] ^= 1;
            }
        }
        check(Arrays.equals(PIXEL, prepared.blob(1)), "reply ownership");
        check(MxcModelReader.readTarget(prepared, "player", "first").mainEntity.textures.keySet().equals(Set.of("first")),
            "read target with selected chunks");
        reject(() -> prepared.blob(2));
        reject(() -> MxcModelReader.read(prepared));
        var all = RenderTargetChunkPlan.publicationChunks(metadata);
        var publication = RemoteModelStore.probeChunks(metadata, all);
        check(publication.missing().size() == (shared ? 1 : all.size()), "content alias and target reuse");
        var complete = publication.finish(transfer(full, publication.missing()));
        var raw = MxcModelReader.read(complete);
        check(raw.previewImage != null && raw.mainEntity.textures.keySet().equals(Set.of("first", "second")),
            "complete 1.7 publication");
        if (shared) exerciseShared(full, all);
        System.out.println("MXC_REMOTE_STORE_RESULT shared=" + shared + " transfer=pass aliases=pass cancellation=pass");
    }

    private static void exerciseShared(MxcContainer full, List<Chunk> all) throws IOException {
        awaitWrites();
        String id = full.containerId();
        var metadata = RemoteModelStore.probeMetadata(MODEL, id).orElseThrow();
        var hot = RemoteModelStore.probeChunks(metadata, all);
        check(hot.missing().isEmpty() && MxcModelReader.read(hot.prepared()).previewImage != null, "warm complete hit");
        var first = full.chunkInfo("blob-1");
        check(Arrays.equals(PIXEL, readStored(first)), "verified bytes reached the index after handoff");
        check(GlobalCache.publishBytes(Role.REMOTE, RemoteModelStore.CHUNK, RemoteModelStore.chunkKey(first),
            GlobalCache.FORMAT, new byte[4]), "install internally consistent but incorrect bytes");
        var repair = RemoteModelStore.probeChunks(metadata, all);
        check(repair.missing().equals(List.of(first, full.chunkInfo("blob-2"))), "corruption isolated to aliases");
        repair.finish(transfer(full, repair.missing()));
        awaitWrites();
        check(RemoteModelStore.probeChunks(metadata, all).missing().isEmpty(), "independent chunk recovery");
        check(GlobalCache.publishBytes(Role.REMOTE, RemoteModelStore.METADATA, RemoteModelStore.metadataKey(MODEL, id),
            GlobalCache.FORMAT, new byte[4], id), "stage damaged metadata");
        check(RemoteModelStore.probeMetadata(MODEL, id).isEmpty(), "incorrect prefix treated as miss");
        RemoteModelStore.commitMetadataPrefix(MODEL, id, full.metadataPrefix());
        check(RemoteModelStore.probeMetadata(MODEL, id).isPresent(), "metadata recovery");
    }

    private static byte[] readStored(Chunk chunk) {
        return GlobalCache.read(Role.REMOTE, RemoteModelStore.CHUNK, RemoteModelStore.chunkKey(chunk),
            GlobalCache.FORMAT, chunk.size());
    }

    private static void exercisePages(Path remote) throws IOException {
        int count = 2 * NativeCacheIndex.MAXIMUM_ROWS + 2;
        var full = fixture(count);
        var prefix = RemoteModelStore.commitMetadataPrefix(MODEL, full.containerId(), full.metadataPrefix());
        var chunks = new ArrayList<Chunk>();
        for (int i = 0; i < count; ++i) chunks.add(prefix.chunkInfo(MxcContainer.blobName(4 + i)));
        var cold = RemoteModelStore.probeChunks(prefix, chunks);
        check(cold.missing().equals(chunks), "three cold pages keep exact order");
        var bad = transfer(full, chunks);
        bad.get(chunks.get(count - 1).name())[0] ^= 1;
        var queue = GlobalCache.derivedWork();
        var before = queue.snapshot();
        reject(() -> cold.consume(bad));
        check(bad.isEmpty() && queue.snapshot().equals(before), "bad final member queues no earlier pages");
        var replies = transfer(full, chunks);
        long start;
        long submitted;
        try (var hold = new HoldWrites()) {
            start = System.nanoTime();
            var ready = cold.consume(replies);
            submitted = System.nanoTime();
            check(replies.isEmpty() && Arrays.equals(ready.blob(4), full.blob(4)), "all members ready before commit");
            check(queue.snapshot().jobs() == 4, "one barrier plus three independent pages");
            var early = RemoteModelStore.probeChunks(prefix, chunks);
            check(early.missing().equals(chunks.subList(0, 2)), "only the latest 128 handoffs retained");
            check(readStored(chunks.get(count - 1)) == null, "no early disk hit from the final page");
        }
        awaitWrites();
        long persisted = System.nanoTime();
        check(queue.snapshot().succeeded() == before.succeeded() + 4, "three pages and barrier committed");
        var hot = RemoteModelStore.probeChunks(prefix, chunks).prepared();
        long probed = System.nanoTime();
        for (int i = 0; i < count; ++i) check(Arrays.equals(hot.blob(4 + i), full.blob(4 + i)), "persisted blob " + i);
        var cancelled = new AtomicBoolean();
        try {
            GlobalCache.readChunkPage(Map.of(RemoteModelStore.chunkKey(chunks.get(0)), 4), () -> {
                cancelled.set(true);
                return true;
            });
            throw new AssertionError("page cancellation swallowed");
        } catch (CancellationException expected) {
            check(cancelled.get(), "cancelled before reading a cached file");
        }
        var files = names(remote);
        var staged = new LinkedHashMap<String, byte[]>();
        staged.put("gate-rejected-1", PIXEL);
        staged.put("gate-rejected-2", PIXEL);
        var entered = new AtomicBoolean();
        reject(() -> GlobalCache.publishChunkPage(staged, commit -> {
            entered.set(true);
            throw new IOException("test rejected commit");
        }));
        check(entered.get() && names(remote).equals(files), "gate rejection released all staged files");
        var lost = new AtomicBoolean();
        reject(() -> GlobalCache.publishChunkPage(staged, commit -> {
            var candidates = names(remote);
            candidates.removeAll(files);
            check(candidates.size() == staged.size(), "isolated worker has only the two new staged files");
            var member = candidates.iterator().next();
            check(Arrays.equals(PIXEL, Files.readAllBytes(member)), "our staged member");
            Files.delete(member);
            lost.set(true);
            commit.run();
        }));
        check(lost.get() && names(remote).equals(files), "member lost at commit rejected the entire page");
        check(GlobalCache.readChunkPage(Map.of("gate-rejected-1", 4, "gate-rejected-2", 4), () -> false)
            .isEmpty(), "lost member did not partially update the index");
        staged.put("invalid", new byte[0]);
        reject(() -> GlobalCache.publishChunkPage(staged, DerivedStorageWork.Replacement::run));
        check(names(remote).equals(files), "bad final input released earlier staged files");
        System.out.println("MXC_CHUNK_PAGES_RESULT members=" + count + " pages=3 handoffs=128 submitNanos="
            + (submitted - start) + " releaseAndPersistNanos=" + (persisted - submitted)
            + " probeNanos=" + (probed - persisted));
    }

    private static Set<Path> names(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.collect(Collectors.toSet());
        }
    }

    private static void awaitWrites() throws IOException {
        try {
            GlobalCache.derivedWork().awaitIdle();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException(stopped);
        }
    }

    private static final class HoldWrites implements AutoCloseable {

        private final CountDownLatch release = new CountDownLatch(1);

        HoldWrites() throws IOException {
            var started = new CountDownLatch(1);
            var job = GlobalCache.derivedWork().submit(gate -> {
                started.countDown();
                await(release);
                gate.commit(() -> {});
            });
            check(job != null, "queue accepted barrier");
            try {
                await(started);
            } catch (IOException failure) {
                close();
                throw failure;
            }
        }

        private static void await(CountDownLatch latch) throws IOException {
            try {
                if (!latch.await(30, TimeUnit.SECONDS)) throw new IOException("timed out waiting for chunk storage");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IOException(stopped);
            }
        }

        @Override
        public void close() {
            release.countDown();
        }
    }

    private static Map<String, byte[]> transfer(MxcContainer source, List<Chunk> chunks) throws IOException {
        var result = new LinkedHashMap<String, byte[]>();
        for (Chunk chunk : chunks) result.put(chunk.name(), source.storedVerified(chunk));
        return result;
    }

    private static MxcContainer fixture(int additional) throws IOException {
        var writer = new MxcContainerWriter(MODEL, "remote");
        int first = writer.addImage("RGBA", 65537, PIXEL);
        int alias = writer.addImage("RGBA", 65537, PIXEL);
        var geometry = new MxcProto().message(1, new MxcProto().text(1, "root"))
            .message(2, new MxcProto().scalar(1, 1).scalar(2, 1)).encode();
        int definition = writer.addProtoBlob(new MxcProto().entry(1, "main", geometry).entry(1, "arm", geometry).encode());
        writer.addDirect("thumb-button", "RGBA", 65537, new byte[4]);
        var target = new MxcProto().text(1, "player").number(2, 1).number(4, definition)
            .message(5, texture("first", first)).message(5, texture("second", alias));
        for (int i = 0; i < additional; i++) {
            int blob = writer.addImage("RGBA", 65537, new byte[] { (byte) i, 73, 91, -1 });
            check(blob == 4 + i, "fixture blob order");
            target.message(5, texture("variant-" + i, blob));
        }
        var info = new MxcProto().message(2, new MxcProto().text(1, MODEL)).number(6, 1);
        byte[] manifest = new MxcProto().message(1, target).message(3, info).encode();
        Path folder = Files.createTempDirectory("ysmu-mxc-store-");
        Path file = folder.resolve("test.mxc");
        try {
            writer.write(file, manifest);
            return new MxcContainer(Files.readAllBytes(file));
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(folder);
        }
    }

    private static MxcProto texture(String name, int blob) {
        var image = new MxcProto().number(1, blob).text(2, "RGBA").number(3, 1).number(4, 1).number(5, 1);
        return new MxcProto().text(1, name).message(2, new MxcProto().message(1, image));
    }

    @FunctionalInterface
    private interface Read {
        void run() throws IOException;
    }

    private static void reject(Read action) {
        try {
            action.run();
            throw new AssertionError("Accepted invalid MXC input");
        } catch (IOException expected) {
            // Expected rejection.
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
