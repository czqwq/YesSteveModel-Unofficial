package com.fox.ysmu.network.message;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.zip.DataFormatException;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.LegacyCacheProbeCheck;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.CatalogRoot;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.network.message.SyncModelFiles.Handler.LegacyFrames;
import com.fox.ysmu.util.DeflateUtil;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.Md5Utils;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.util.UuidUtils;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import io.netty.buffer.Unpooled;

/** Protocol 19. Only the server's allowed legacy identities may be tested in either client cache. */
public final class LegacyGlobalCacheCheck {

    private static int passed;
    private static final UUID PLAYER = new UUID(0L, 123L);
    private static final String NAME = "legacy_global_fixture";

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory(Path.of("."), "legacy-global-");
        try {
            GlobalCache.initialize(DirectoryAccess.ensureDirectory(base.resolve("shared")));
            checkGlobal(base);
        } finally {
            ThreadTools.THREAD_POOL.shutdownNow();
        }
    }

    public static void checkGlobal(Path base) throws Exception {
        check(GlobalCache.enabled(), "shared SQLite index enabled");
        wire();
        LegacyFrameBudgetCheck.check(base);
        frameEstimates(base);
        authorization();
        long generation = ClientModelManager.currentGeneration();
        Path first = Files.createDirectories(base.resolve("legacy-first"));
        Path second = Files.createDirectories(base.resolve("legacy-second"));
        EncryptTools.createRandomPassword();
        byte[] password = EncryptTools.encryptPassword(UuidUtils.asBytes(PLAYER), EncryptTools.writePassword());
        byte[] file = fixture(NAME);
        String key = key(file);
        Files.write(first.resolve(key), file);
        var candidates = List.of(key);
        check(probe(first, candidates).equals(candidates), "existing local cache hit");
        check(probe(second, candidates).isEmpty(), "unpublished file is private");
        corruptPreservingTime(first.resolve(key));
        check(probe(first, candidates).isEmpty(), "same-size rewrite with original timestamp is a miss without backup");
        Files.write(first.resolve(key), file);
        check(RequestLoadModel.readAndPublish(first, key, generation + 1, password, PLAYER) == null
            && !published(key), "stale generation cannot publish");
        ClientModelAccess.update(Set.of(NAME), Set.of(), true);
        try {
            check(RequestLoadModel.readAndPublish(first, key, generation, password, PLAYER) == null
                && !published(key), "revoked content cannot be published");
        } finally {
            ClientModelAccess.clear();
        }
        byte[] intrinsic = fixture("default");
        String intrinsicKey = key(intrinsic);
        Files.write(first.resolve(intrinsicKey), intrinsic);
        check(RequestLoadModel.readAndPublish(first, intrinsicKey, generation, password, PLAYER) == null
            && !published(intrinsicKey), "remote data cannot replace the intrinsic default");
        var accepted = RequestLoadModel.readAndPublish(first, key, generation, password, PLAYER);
        check(accepted != null && NAME.equals(accepted.getModelId()) && published(key), "decoded legacy cache published");
        check(!GlobalCache.contains(Role.REMOTE, GlobalCache.REMOTE_MODEL, key, GlobalCache.FORMAT),
            "legacy hit isolated from OpenYSM");
        check(!GlobalCache.contains(Role.CATALOG, GlobalCache.LEGACY_MODEL, key, GlobalCache.FORMAT),
            "legacy hit isolated from converted catalog");
        check(probe(second, List.of()).isEmpty() && !Files.exists(second.resolve(key)), "empty offer has no claims");
        check(LegacyCacheProbeCheck.probe(second, candidates, generation + 1) == null
            && !Files.exists(second.resolve(key)), "stale generation cannot restore");
        check(probe(second, List.of("../invalid", key + ".part")).isEmpty(), "invalid names are never cache hits");
        Thread.currentThread().interrupt();
        try {
            check(LegacyCacheProbeCheck.probe(second, candidates, generation) == null
                && !Files.exists(second.resolve(key)), "interrupted verification cannot restore");
        } finally {
            Thread.interrupted();
        }
        check(probe(second, candidates).equals(candidates) && Arrays.equals(Files.readAllBytes(second.resolve(key)), file),
            "same offer restored to a second instance");
        check(probe(second, List.of(key(intrinsic))).isEmpty(), "unoffered local hit omitted from reply");
        check(NAME.equals(RequestLoadModel.readAndPublish(second, key, generation, password, PLAYER).getModelId()),
            "restored bytes pass normal decoding again");
        corruptPreservingTime(second.resolve(key));
        try {
            RequestLoadModel.readAndPublish(second, key, generation, password, PLAYER);
            throw new AssertionError("Corrupt file accepted");
        } catch (IOException expected) {
            check(Arrays.equals(GlobalCache.read(Role.REMOTE, GlobalCache.LEGACY_MODEL, key, GlobalCache.FORMAT,
                file.length), file), "bad working copy cannot corrupt the shared copy");
        }
        check(probe(second, candidates).equals(candidates) && Arrays.equals(Files.readAllBytes(second.resolve(key)), file),
            "same-size rewrite with original timestamp heals before reporting a hit");
        Files.write(second.resolve(key), new byte[] { 1 });
        check(probe(second, candidates).equals(candidates) && Arrays.equals(Files.readAllBytes(second.resolve(key)), file),
            "truncated instance file heals from the verified shared copy");
        Files.delete(second.resolve(key));
        Files.createDirectory(second.resolve(key));
        check(probe(second, candidates).isEmpty() && Files.isDirectory(second.resolve(key)),
            "a shared restore cannot replace a non-file target");
        Files.delete(second.resolve(key));
        check(probe(second, candidates).equals(candidates), "missing instance file recovers on another offer");
        byte[] other = fixture("another_legacy_entry");
        String otherKey = key(other);
        check(GlobalCache.publishBytes(Role.REMOTE, GlobalCache.LEGACY_MODEL, otherKey, GlobalCache.FORMAT, file),
            "construct a mismatched shared key");
        var otherCandidates = List.of(otherKey);
        Path target = second.resolve(otherKey);
        check(probe(second, otherCandidates).isEmpty() && Files.notExists(target),
            "wrong MD5 in SQLite leaves a missing instance file absent");
        Files.write(target, other);
        check(probe(second, otherCandidates).equals(otherCandidates), "good local copy wins over mismatched backup");
        byte[] damaged = corruptPreservingTime(target);
        check(probe(second, otherCandidates).isEmpty() && Arrays.equals(Files.readAllBytes(target), damaged),
            "a mismatched backup cannot overwrite a damaged instance file or produce a hit");
        try (var files = Files.list(second)) {
            check(files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")),
                "rejected legacy restores leave no staging files");
        }
        Files.write(first.resolve(otherKey), other);
        check(RequestLoadModel.readAndPublish(first, otherKey, generation, password, PLAYER) != null
            && Arrays.equals(GlobalCache.read(Role.REMOTE, GlobalCache.LEGACY_MODEL, otherKey, GlobalCache.FORMAT,
                other.length), other), "a valid transfer heals the bad object");
        check(probe(second, otherCandidates).equals(otherCandidates) && Arrays.equals(Files.readAllBytes(target), other),
            "repaired shared object heals the damaged working copy");
        boundReload(file, other, password);
        transferIsolation(Files.createTempDirectory(base, "legacy-chunks-"), file, password);
        System.out.println("LEGACY_GLOBAL_CACHE_RESULT pass=" + passed + " fail=0");
    }

    private static void boundReload(byte[] file, byte[] unrelated, byte[] password) throws Exception {
        String identity = key(file);
        var id = new ResourceLocation("ysmu", NAME);
        var main = new ResourceLocation("ysmu", NAME + "/main");
        var cache = Files.createDirectories(ServerModelManager.CACHE_CLIENT);
        var target = cache.resolve(identity);
        ClientModelManager.rememberLegacyModelCache(id, identity);
        RequestLoadModel.acceptPassword(PLAYER, password, ClientModelManager.currentGeneration());
        Files.write(target, unrelated);
        ClientModelAccess.update(Set.of(NAME), Set.of(), true);
        try {
            check(ClientModelManager.loadLegacyModelData(main) == null
                && Arrays.equals(Files.readAllBytes(target), unrelated), "revoked lazy reload leaves the file alone");
        } finally {
            ClientModelAccess.clear();
        }
        var data = ClientModelManager.loadLegacyModelData(main);
        check(data != null && NAME.equals(data.getModelId()) && ("l:" + identity).equals(data.getBakeIdentity())
            && Arrays.equals(Files.readAllBytes(target), file), "lazy reload repairs a misplaced valid legacy model");
        Files.delete(target);
        check(ClientModelManager.loadLegacyModelData(main) != null && Arrays.equals(Files.readAllBytes(target), file),
            "lazy reload recovers an evicted legacy model without a catalog round trip");
        String missing = key(fixture("missing_legacy_entry"));
        ClientModelManager.rememberLegacyModelCache(id, missing);
        Files.write(cache.resolve(missing), unrelated);
        check(ClientModelManager.loadLegacyModelData(main) == null,
            "without a valid shared source another valid model must not be rebound");
        var packed = DeflateUtil.compressBytes(file);
        check(Arrays.equals(DeflateUtil.decompressBytes(packed, file.length), file), "exact legacy decode budget");
        try {
            DeflateUtil.decompressBytes(packed, file.length - 1);
            throw new AssertionError("inflated legacy bytes exceeded the bound");
        } catch (DataFormatException expected) {
            check(expected.getMessage().contains("limit"), "legacy decode stops before appending excess bytes");
        }
        ClientModelManager.clearConnectionState();
    }

    private static void transferIsolation(Path cache, byte[] file, byte[] password) throws Exception {
        String key = key(file);
        Path target = cache.resolve(key);
        int split = file.length / 2;
        var first = new SendModelFileChunk(key, file.length, 0, Arrays.copyOf(file, split));
        var last = new SendModelFileChunk(key, file.length, split, Arrays.copyOfRange(file, split, file.length));
        long idleGeneration = ClientModelManager.currentGeneration();
        RequestLoadModel.acceptPassword(PLAYER, password, idleGeneration);
        check(PLAYER.equals(ClientModelManager.PASSWORD_UUID) && Arrays.equals(password, ClientModelManager.PASSWORD),
            "the first password is retained before any file or cache hit arrives");
        var idle = SendModelFileChunk.accept(first, idleGeneration);
        check(!idle.write(cache, 0) && parts(cache).size() == 1, "an incomplete transfer owns one private part");
        ClientModelManager.clearConnectionState();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!parts(cache).isEmpty() && System.nanoTime() < deadline) Thread.sleep(5L);
        check(parts(cache).isEmpty() && Files.notExists(target),
            "disconnect retires idle parts without another packet");
        check(ClientModelManager.PASSWORD == null && ClientModelManager.PASSWORD_UUID == null,
            "disconnect retires the legacy password");

        long outgoing = ClientModelManager.currentGeneration();
        var old = SendModelFileChunk.accept(first, outgoing);
        check(SendModelFileChunk.accept(last, outgoing) == old && !old.write(cache, 0),
            "accepted chunks share the outgoing owner");
        Object lock = ClientModelManager.cacheFileLockFor(target);
        FutureTask<Boolean> chunked;
        FutureTask<Boolean> direct;
        byte[] previous = { 7, 9 };
        SendModelFileChunk.ChunkAccumulator current;
        long generation;
        synchronized (lock) {
            chunked = beforeRename(lock, () -> old.write(cache, split));
            direct = beforeRename(lock, () -> SendModelFile.Handler.storeFile(cache, file, outgoing) != null);
            check(parts(cache).size() == 2 && Files.notExists(target),
                "direct and chunked commits stage independently");
            ClientModelManager.clearConnectionState();
            generation = ClientModelManager.currentGeneration();
            current = SendModelFileChunk.accept(first, generation);
            check(SendModelFileChunk.accept(last, generation) == current && !current.write(cache, split),
                "a replacement can write its tail while both stale publications wait");
            check(parts(cache).size() == 3 && SendModelFileChunk.accept(first, outgoing) == null,
                "a stale packet cannot replace the active owner");
            Files.write(target, previous);
        }
        check(!chunked.get(10, TimeUnit.SECONDS) && !direct.get(10, TimeUnit.SECONDS)
            && Arrays.equals(previous, Files.readAllBytes(target)) && parts(cache).size() == 1,
            "disconnect between validation and rename preserves the new owner's file and part");
        check(!idle.write(cache, 0) && current.write(cache, 0)
            && Arrays.equals(file, Files.readAllBytes(target)) && parts(cache).isEmpty(),
            "late old work cannot damage an out-of-order replacement");
        RequestLoadModel.acceptPassword(PLAYER, password, generation);
        RequestLoadModel.acceptPassword(new UUID(0, 999), new byte[] { 1 }, outgoing);
        check(PLAYER.equals(ClientModelManager.PASSWORD_UUID) && Arrays.equals(password, ClientModelManager.PASSWORD),
            "a stale password cannot replace the next connection's credentials");
        check(SendModelFile.Handler.storeFile(cache, file, outgoing) == null
            && key.equals(SendModelFile.Handler.storeFile(cache, file, generation)) && parts(cache).isEmpty(),
            "only a current direct transfer can publish");

        var full = new SendModelFileChunk(key, file.length, 0, file);
        var replaced = SendModelFileChunk.accept(full, generation);
        var otherLength = new SendModelFileChunk(key, file.length + 1, 0, Arrays.copyOf(file, split));
        SendModelFileChunk.ChunkAccumulator interrupted;
        synchronized (lock) {
            chunked = beforeRename(lock, () -> replaced.write(cache, 0));
            interrupted = SendModelFileChunk.accept(otherLength, generation);
            check(interrupted != replaced && !interrupted.write(cache, 0),
                "an incompatible length starts a new owner within the same connection");
        }
        check(!chunked.get(10, TimeUnit.SECONDS) && parts(cache).size() == 1,
            "same-generation replacement cancels an already verified publication");
        SendModelFileChunk.sweepStaleAccumulatorsIfDue(System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(11));
        check(parts(cache).isEmpty() && !interrupted.write(cache, 0)
            && Arrays.equals(file, Files.readAllBytes(target)),
            "expired work cannot recreate a part or delete an earlier valid file");
        var corrupt = new SendModelFileChunk(key, file.length, 0, new byte[file.length]);
        var rejected = SendModelFileChunk.accept(corrupt, generation);
        var conflict = new SendModelFileChunk(key, file.length, 0, file, CatalogLocation.BUILTIN_DEFAULT);
        check(SendModelFileChunk.accept(conflict, generation) == null && !rejected.write(cache, 0)
            && Arrays.equals(file, Files.readAllBytes(target)) && parts(cache).isEmpty(),
            "a conflicting address and a corrupt transfer both preserve the existing cache file");
        fragmentRanges(Files.createDirectory(cache.resolve("ranges")), file, generation);
        ClientModelManager.clearConnectionState();
    }

    // ClientAssetTransfer.java:365-390,512-545. Count only distinct, disjoint ranges. Repeating an
    // identical fragment must neither fill a hole nor replace a range that has already been written.
    private static void fragmentRanges(Path cache, byte[] file, long generation) throws Exception {
        String key = key(file);
        int split = file.length / 2;
        var first = new SendModelFileChunk(key, file.length, 0, Arrays.copyOf(file, split));
        var last = new SendModelFileChunk(key, file.length, split, Arrays.copyOfRange(file, split, file.length));
        var overlap = new SendModelFileChunk(key, file.length, split - 1, new byte[2]);
        var invalid = List.of(new SendModelFileChunk(key, file.length, 0, new byte[0]),
            new SendModelFileChunk(key, file.length, Integer.MAX_VALUE, new byte[1]),
            new SendModelFileChunk(key, ServerModelInfo.MAX_CACHE_FILE_BYTES + 1, 0, new byte[1]));
        for (var message : invalid) {
            check(SendModelFileChunk.accept(message, generation) == null, "reject empty or unbounded extent");
            var buf = Unpooled.buffer();
            try {
                message.toBytes(buf);
                throw new AssertionError("sender accepted invalid file or extent");
            } catch (IllegalArgumentException expected) {
                check(!buf.isReadable(), "invalid extent emits no partial header");
            } finally {
                buf.release();
            }
        }
        for (var part : List.of(first, last)) {
            var owner = SendModelFileChunk.accept(part, generation);
            check(owner != null && SendModelFileChunk.accept(overlap, generation) == null
                && !owner.write(cache, part == first ? 0 : split) && parts(cache).isEmpty(),
                "overlap with either neighbour retires only that transfer");
        }
        var duplicate = SendModelFileChunk.accept(first, generation);
        var repeat = new SendModelFileChunk(key, file.length, 0, Arrays.copyOf(file, split));
        check(SendModelFileChunk.accept(repeat, generation) == null && !duplicate.write(cache, 0)
            && Files.notExists(cache.resolve(key)), "pending duplicate needs no second worker");
        check(SendModelFileChunk.accept(repeat, generation) == duplicate
            && SendModelFileChunk.accept(first, generation) == null && !duplicate.write(cache, 0)
            && Files.notExists(cache.resolve(key)), "a disk comparison also absorbs identical pending duplicates");
        check(SendModelFileChunk.accept(last, generation) == duplicate && duplicate.write(cache, split)
            && Arrays.equals(file, Files.readAllBytes(cache.resolve(key))), "identical duplicate is idempotent");

        byte[] bytes = Arrays.copyOf(file, split);
        bytes[0] ^= 1;
        var different = new SendModelFileChunk(key, file.length, 0, bytes);
        var retry = SendModelFileChunk.accept(first, generation);
        check(SendModelFileChunk.accept(last, generation) == retry
            && SendModelFileChunk.accept(different, generation) == null && !retry.write(cache, split)
            && !retry.write(cache, 0) && parts(cache).isEmpty(),
            "conflicting pending bytes retire both queued writes without touching disk");
        var written = SendModelFileChunk.accept(first, generation);
        check(!written.write(cache, 0) && SendModelFileChunk.accept(different, generation) == written
            && SendModelFileChunk.accept(last, generation) == written && !written.write(cache, split)
            && !written.write(cache, 0) && parts(cache).isEmpty(),
            "a conflicting repeat of an already written range cancels before publication");
        var previous = SendModelFileChunk.accept(first, generation);
        check(SendModelFileChunk.accept(new SendModelFileChunk(key, file.length, 0, new byte[1]), generation) == null
            && !previous.write(cache, 0), "same offset with a different end is invalid");
        var flood = SendModelFileChunk.accept(first, generation);
        for (int i = 1; i < 16_384; i++)
            if (SendModelFileChunk.accept(repeat, generation) != null)
                throw new AssertionError("repeated fragments must not retain an additional worker payload");
        check(SendModelFileChunk.accept(last, generation) == null && !flood.write(cache, 0)
            && parts(cache).isEmpty() && Arrays.equals(file, Files.readAllBytes(cache.resolve(key))),
            "record bound includes identical retransmissions and preserves the published file");
        var atLimit = SendModelFileChunk.accept(first, generation);
        for (int i = 1; i < 16_383; i++)
            if (SendModelFileChunk.accept(repeat, generation) != null) throw new AssertionError("early limit");
        check(SendModelFileChunk.accept(last, generation) == atLimit && !atLimit.write(cache, 0)
            && atLimit.write(cache, split) && parts(cache).isEmpty(), "final distinct range at the exact limit");
    }

    // Stop a real writer at the per-path commit lock, after its IO and verification. No timing assumptions
    // about when a worker starts, and no test hooks on the production publication path.
    private static FutureTask<Boolean> beforeRename(Object lock, Callable<Boolean> action) throws Exception {
        var result = new FutureTask<>(action);
        var thread = new Thread(result, "legacy-cache-publication");
        thread.setDaemon(true);
        thread.start();
        var threads = ManagementFactory.getThreadMXBean();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!result.isDone() && System.nanoTime() < deadline) {
            var info = threads.getThreadInfo(thread.getId());
            if (info != null && info.getLockInfo() != null
                && info.getLockOwnerId() == Thread.currentThread().getId()
                && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(lock)) return result;
            Thread.sleep(5L);
        }
        if (result.isDone()) throw new AssertionError("Commit skipped cache lock, result " + result.get());
        throw new AssertionError("Writer did not reach cache commit");
    }

    private static List<Path> parts(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.filter(path -> path.getFileName().toString().endsWith(".part")).toList();
        }
    }

    private static byte[] corruptPreservingTime(Path file) throws IOException {
        var time = Files.getLastModifiedTime(file);
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length / 2] ^= 1;
        Files.write(file, bytes);
        Files.setLastModifiedTime(file, time);
        check(Files.size(file) == bytes.length && Files.getLastModifiedTime(file).equals(time),
            "corruption fixture preserves both file size and timestamp");
        return bytes;
    }

    private static List<String> probe(Path root, List<String> offered) {
        return Arrays.asList(LegacyCacheProbeCheck.probe(root, offered, ClientModelManager.currentGeneration()));
    }

    private static boolean published(String key) {
        return GlobalCache.contains(Role.REMOTE, GlobalCache.LEGACY_MODEL, key, GlobalCache.FORMAT);
    }

    private static byte[] fixture(String name) throws IOException {
        var data = new ModelData(name, Type.FOLDER, Map.of("main", new byte[] { 1 }), Map.of("skin.png", new byte[] { 2 }),
            Map.of(), Map.of(), WheelDeclarations.empty(), Map.of(), Map.of());
        return EncryptTools.assembleEncryptModels(data);
    }

    private static String key(byte[] bytes) {
        return Md5Utils.md5Hex(bytes).toUpperCase(Locale.ROOT);
    }

    private static ServerModelInfo member(String md5) {
        var info = new ServerModelInfo(Set.of("skin"), Type.FOLDER);
        info.setMd5(md5);
        return info;
    }

    private static void authorization() {
        var registered = new LinkedHashMap<String, ServerModelInfo>();
        registered.put("default", member("1".repeat(32)));
        registered.put("granted", member("a".repeat(32)));
        registered.put("denied", member("b".repeat(32)));
        registered.put("other_channel", member("c".repeat(32)));
        registered.put("broken", member(null));
        registered.put("invalid", member("../file"));
        var expected = Set.of("A".repeat(32));
        var offer = SyncModelFiles.authorizedCatalog(registered, Set.of("other_channel"), n -> !n.equals("denied"));
        check(offer.keySet().equals(expected), "only permitted legacy entries offered");
        var revoked = SyncModelFiles.authorizedCatalog(registered, Set.of("other_channel"), n -> false);
        check(revoked.isEmpty(), "server rechecks a changed grant");
        var single = SyncModelFiles.authorizedCatalog(registered, Set.of(), n -> !n.equals("denied"));
        check(single.keySet().equals(Set.of("A".repeat(32), "C".repeat(32))),
            "legacy carries all ordinary models when OpenYSM is disabled");
        var bounded = member(null);
        bounded.setMd5("d".repeat(32), ServerModelInfo.MAX_CACHE_FILE_BYTES);
        var oversized = member(null);
        oversized.setMd5("e".repeat(32), ServerModelInfo.MAX_CACHE_FILE_BYTES + 1L);
        var limits = SyncModelFiles.authorizedCatalog(Map.of("fits", bounded, "too_big", oversized), Set.of(), n -> true);
        check(limits.keySet().equals(Set.of("D".repeat(32))), "offer only transferable legacy cache lengths");
    }

    // ResourceDispatchWorker.java:279-324. The first estimate cannot require the file to exist.
    // Once opened, both direct and chunk retries must use the exact remaining wire size.
    private static void frameEstimates(Path base) throws Exception {
        var root = Files.createTempDirectory(base, "legacy-preflight-");
        var entry = new LegacyCatalogEntry("A".repeat(32), new CatalogLocation(CatalogRoot.GLOBAL, "模型".repeat(24)));
        var file = root.resolve(entry.fileName());
        var sent = new ArrayList<IMessage>();
        var wire = Unpooled.buffer();
        int high = 65536;
        try (var frames = new LegacyFrames(root, sent::add, List.of(entry), List.of(entry))) {
            new RequestLoadModel(entry.fileName(), entry.location()).toBytes(wire);
            int hit = wire.readableBytes() + 1;
            check(frames.estimateFrameBytes(high) == hit && frames.estimateFrameBytes(high) == hit && sent.isEmpty(),
                "cache hit estimate includes the two-byte UTF-8 length without consuming the hit");
            check(frames.buildFragment(high).submission().submit() && sent.size() == 1, "cache hit submission");
            check(frames.estimateFrameBytes(high) == high && frames.estimateFrameBytes(high * 2) == high * 2
                && !Files.exists(file) && sent.size() == 1, "unopened file preflight follows the channel budget");
            Files.write(file, new byte[128]);
            var direct = frames.buildFragment(high);
            check(frames.estimateFrameBytes(high) == direct.bytes() && sent.size() == 1,
                "opened direct frame exact on retry");
            int smaller = direct.bytes() - 1;
            var first = frames.buildFragment(smaller);
            check(frames.estimateFrameBytes(smaller) == first.bytes() && first.bytes() == smaller
                && first.submission().submit(), "a smaller watermark switches to the actual chunk header");
            sent.get(1).toBytes(wire.clear());
            check(first.bytes() == wire.readableBytes() + 1, "actual first legacy chunk length");
            int tail = frames.estimateFrameBytes(high);
            var last = frames.buildFragment(high);
            check(last.bytes() == tail && tail < high && last.submission().submit(), "opened file short tail");
            sent.get(2).toBytes(wire.clear());
            check(tail == wire.readableBytes() + 1 && frames.estimateFrameBytes(high) == 0
                && frames.buildFragment(high) == null, "charged tail ends the batch without a phantom record");
        } finally {
            wire.release();
            Files.deleteIfExists(file);
            Files.delete(root);
        }
    }

    private static void wire() {
        var names = new ArrayList<String>();
        for (int i = 0; i < LegacyCatalogEntry.MAX_CANDIDATES; i++)
            names.add(String.format(Locale.ROOT, "%032X", i));
        var bytes = Unpooled.buffer();
        try {
            new SyncModelFiles(names.toArray(new String[0])).toBytes(bytes);
            check(bytes.readableBytes() + 1 < 32767, "full reply fits the client payload including discriminator");
            var request = new RequestSyncModel();
            request.fromBytes(bytes.duplicate());
            check(names.equals(request.candidates()), "offer round trip");
            var received = new SyncModelFiles();
            received.fromBytes(bytes);
            bytes.clear();
            received.toBytes(bytes);
            check(names.equals(LegacyCatalogEntry.readNames(bytes)), "reply round trip");
            check(LegacyCatalogEntry.readNames(bytes.clear().writeInt(0)).isEmpty(), "empty list is valid");
            check(LegacyCatalogEntry.readNames(bytes.clear().writeByte(0)) == null, "truncated count rejected");
            check(LegacyCatalogEntry.readNames(bytes.clear().writeInt(-1)) == null, "negative count rejected");
            check(LegacyCatalogEntry.readNames(bytes.clear().writeInt(Integer.MAX_VALUE)) == null,
                "oversized count rejected");
            check(LegacyCatalogEntry.readNames(bytes.clear().writeInt(2).writeZero(32)) == null,
                "duplicate names reject the entire list");
            check(LegacyCatalogEntry.readNames(bytes.clear().writeInt(1).writeZero(15)) == null,
                "truncated digest rejected");
            check(LegacyCatalogEntry.readNames(bytes.clear().writeInt(1).writeZero(17)) == null,
                "trailing bytes rejected");
        } finally {
            bytes.release();
        }
    }

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
