package com.fox.ysmu.network.sync;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.format.ModelIndexCache.Source;
import com.fox.ysmu.model.format.MxcCatalogSource;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.resource.SoundMediaGenerationCheck;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcMetadataPrefixCheck;
import com.fox.ysmu.model.resource.mxc.PortReviewCheck;
import com.fox.ysmu.network.ModelSession.ContentPolicy;
import com.fox.ysmu.network.message.MxcAssetPacket;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.network.message.MxcAssetPacket.Page;
import com.fox.ysmu.network.message.MxcAssetPacket.Part;
import com.fox.ysmu.network.message.MxcAssetPacket.Prefix;
import com.fox.ysmu.network.message.MxcAssetPacket.Response;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Settings;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Transport;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Worker;
import com.fox.ysmu.network.sync.ServerMxcTransfers.PagePacket;

import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;

/**
 * ServerAssetTransfers.java:158-233,1292-1313 and MetadataPrefixPacket.java:31-78,105-132.
 * Exercise the actual page producer and packet codec with a local sink in place of Forge delivery.
 */
public final class ServerMxcPrefixCheck {

    private static final int HEADER = MxcAssetPacket.REPLY_OVERHEAD;
    private static final int LIMIT = HEADER + 8192;
    private static final ContentPolicy PUBLIC = new ContentPolicy(Set.of());
    private static final OpenYsmAssetChannel CHANNEL = new OpenYsmAssetChannel(new byte[56]);
    private static final String MANAGED = "ab".repeat(16);
    private static final String MANAGED_AUDIO = "cd".repeat(16);
    private static final String REVISION = "aBcd0123".repeat(4);

    private ServerMxcPrefixCheck() {}

    private record Entry(Prefix prefix, MxcCatalogSource source, MxcContainer container, Path path) {}

    public static void run() throws Exception {
        boolean enabled = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL;
        boolean sounds = Config.ACCEPT_SOUND_FX;
        // This headless check has no game server. Isolate real registrations from the caller's catalog.
        var catalog = ServerModelManager.class.getDeclaredField("publishedCatalog");
        catalog.setAccessible(true);
        var previous = catalog.get(null);
        var create = catalog.getType().getDeclaredConstructor();
        create.setAccessible(true);
        Path root = Files.createTempDirectory("ysmu-mxc-prefix-");
        try {
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = true;
            Config.ACCEPT_SOUND_FX = true;
            catalog.set(null, create.newInstance());
            var large = register(root, "large", MxcMetadataPrefixCheck.directFixture(), 1);
            var soundModel = PortReviewCheck.opusContainer(SoundMediaGenerationCheck.silenceFixture());
            var audio = register(root, "audio", soundModel, 2);
            transfers(large, audio);

            catalog.set(null, create.newInstance());
            var converted = managed(root, "folder", MANAGED, MxcMetadataPrefixCheck.unillustratedFixture(), 3);
            var convertedAudio = managed(root, "archive", MANAGED_AUDIO, soundModel, 4);
            check(!converted.source.hasThumbnail(), "converted source does not require an embedded preview");
            catalogRows(large, audio, converted, convertedAudio);
            transfers(converted, convertedAudio);
            // Exercise the server's published-chunk allowlist with a thumbnail-free, silent player target.
            Config.ACCEPT_SOUND_FX = false;
            ordinary(converted);
        } finally {
            catalog.set(null, previous);
            Config.ACCEPT_SOUND_FX = sounds;
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = enabled;
            Files.deleteIfExists(root.resolve("large.mxc"));
            Files.deleteIfExists(root.resolve("audio.mxc"));
            Files.deleteIfExists(root.resolve(MANAGED));
            Files.deleteIfExists(root.resolve(MANAGED_AUDIO));
            Files.delete(root);
        }
    }

    private static void transfers(Entry model, Entry audio) throws Exception {
        var page = MxcAssetPacket.metadataPages(() -> 7, List.of(model.prefix, audio.prefix)).get(0);
        var entries = page.key().equals(model.prefix.key()) ? List.of(model, audio) : List.of(audio, model);
        check(page.prefixes().size() == 2 && page.chunks().isEmpty(), "one ordered metadata page");
        var sources = ServerMxcTransfers.sourcesFor(null, PUBLIC, page);
        check(sources.equals(entries.stream().map(Entry::source).toList()), "ordered trusted catalog sources");
        admission(page);
        produce(page, sources,
            List.of(entries.get(0).container.metadataPrefix(), entries.get(1).container.metadataPrefix()));
        cancellation(page, sources);
        // The pressure test temporarily overwrites a direct input. Converted objects are immutable.
        if (model.source.production() == null) pressure(page, sources, entries.get(0));
        ordinary(model);
    }

    private static Entry register(Path root, String id, byte[] bytes, long hash) throws Exception {
        Path file = Files.write(root.resolve(id + ".mxc"), bytes);
        var container = new MxcContainer(bytes);
        var constructor = MxcCatalogSource.class.getDeclaredConstructor(Source.class, MxcContainer.class);
        constructor.setAccessible(true);
        var source = constructor.newInstance(Source.of(ModelIndexCache.Scanner.OPEN_YSM, root, file), container);
        return register(file, id, container, source, hash);
    }

    private static Entry managed(Path root, String id, String fileId, byte[] bytes, long hash) throws Exception {
        Path file = Files.write(root.resolve(fileId), bytes).toRealPath();
        var container = new MxcContainer(bytes);
        var index = new MxcContainer.IndexedPrefix(container);
        var production = new MxcCatalogSource.Production(fileId, index.modelId, index.containerId, index.prefixLength,
            index.fileSize, index.prefixDigest, REVISION, container.fileDigest());
        return register(file, id, container, MxcCatalogSource.restore(file, production), hash);
    }

    private static Entry register(Path file, String id, MxcContainer container, MxcCatalogSource source, long hash)
        throws Exception {
        var info = new ServerModelInfo(Set.of("skin"), Type.YSM);
        var attach = ServerModelInfo.class.getDeclaredMethod("setMxcSource", MxcCatalogSource.class);
        attach.setAccessible(true);
        attach.invoke(info, source);
        var sync = new OpenYsmSyncInfo(id, "", hash, 2, 32, false);
        ServerModelManager.registerModel(id, info, sync, file, file.getParent());
        var identity = new Identity(source.modelId(), source.containerId(), source.metadataPrefixLength());
        return new Entry(new Prefix(PreviewKey.of(id, info, sync), identity), source, container, file);
    }

    // SessionCollectionPublication.java:560-573. Converted rows keep the 1.7 source revision
    // after the standard identity. Read adjacent rows to catch any extra field or missing marker.
    private static void catalogRows(Entry direct, Entry audio, Entry converted, Entry convertedAudio) {
        try (var out = new YSMByteBuf(Unpooled.buffer())) {
            OpenYsmModelSyncServer.writeCatalogSource(out, null);
            OpenYsmModelSyncServer.writeCatalogSource(out, direct.source);
            OpenYsmModelSyncServer.writeCatalogSource(out, converted.source);
            Config.ACCEPT_SOUND_FX = false;
            OpenYsmModelSyncServer.writeCatalogSource(out, audio.source);
            OpenYsmModelSyncServer.writeCatalogSource(out, convertedAudio.source);
            out.writeVarInt(321);
            check(out.readVarInt() == 0, "legacy row");
            check(out.readVarInt() == 1 && direct.prefix.identity().equals(MxcAssetPacket.readIdentity(out.getRawBuf())),
                "direct row");
            check(out.readVarInt() == 2 && converted.prefix.identity().equals(MxcAssetPacket.readIdentity(out.getRawBuf()))
                && REVISION.equals(out.readString()), "converted row preserves the source revision exactly");
            check(out.readVarInt() == 0 && out.readVarInt() == 0, "withdrawn audio omits both source identities");
            check(out.readVarInt() == 321 && !out.getRawBuf().isReadable(), "catalog row boundary");
        } finally {
            Config.ACCEPT_SOUND_FX = true;
        }
    }

    private static void admission(Page page) {
        var first = page.prefixes().get(0);
        var second = page.prefixes().get(1);
        var id = second.identity();
        var denied = new ContentPolicy(Set.of(second.key().model()));
        check(ServerMxcTransfers.sourcesFor(null, denied, page).isEmpty(), "denied tail rejects the whole page");
        check(ServerMxcTransfers.sourcesFor(null, null, page).isEmpty(), "unpublished policy");
        for (var bad : List.of(
            new Prefix(new PreviewKey("absent", second.key().signature()), id),
            new Prefix(new PreviewKey(second.key().model(), "o:ff:ff"), id),
            new Prefix(second.key(), new Identity(id.modelId(), id.containerId(), id.prefixLength() + 1)),
            new Prefix(second.key(), new Identity("Other/Model@1.2.3", id.containerId(), id.prefixLength())),
            new Prefix(first.key(), id))) {
            var stale = new Page(8, first.key(), first.identity(), List.of(), List.of(first, bad));
            check(ServerMxcTransfers.sourcesFor(null, PUBLIC, stale).isEmpty(), "invalid tail cannot expose first prefix");
        }
        Config.ACCEPT_SOUND_FX = false;
        check(ServerMxcTransfers.sourcesFor(null, PUBLIC, page).isEmpty(), "sound policy applies to every source");
        Config.ACCEPT_SOUND_FX = true;
        int last = id.prefixLength() - 1;
        check(ServerMxcTransfers.estimateFrameBytes(page, 1, last, LIMIT) == HEADER + 1, "second prefix final byte");
        check(ServerMxcTransfers.estimateFrameBytes(page, 0, 0, HEADER) == 0, "no room for data");
    }

    private static void produce(Page page, List<MxcCatalogSource> sources, List<byte[]> expected) throws Exception {
        try (var packet = new Packet(page, sources)) {
            var read = Response.class.getDeclaredMethod("read", OpenYsmAssetChannel.class);
            read.setAccessible(true);
            var failed = packet.buildFragment(LIMIT);
            packet.reject = true;
            try {
                failed.submission().submit();
                throw new AssertionError("Rejected submission counted as sent");
            } catch (IllegalStateException rejected) {
                check(packet.sent.isEmpty(), "failed submission does not send");
            }
            packet.reject = false;
            for (int slot = 0; slot < expected.size(); slot++) {
                byte[] member = expected.get(slot);
                for (int offset = 0; offset < member.length; ) {
                    int next = Math.min(offset + LIMIT - HEADER, member.length);
                    boolean last = next == member.length;
                    long estimate = packet.estimateFrameBytes(LIMIT);
                    check(estimate == HEADER + next - offset, "current slot and offset bound the estimate");
                    var deferred = packet.buildFragment(LIMIT);
                    var frame = packet.buildFragment(LIMIT);
                    check(frame.bytes() <= estimate && deferred.last() == frame.last()
                        && frame.last() == (last && slot + 1 == expected.size()), "only the page tail ends the job");
                    check(packet.sent.isEmpty() && frame.submission().submit(), "build retries preserve the cursor");
                    var part = (Part) read.invoke(packet.sent.remove(), CHANNEL);
                    check(part != null && part.id() == page.id() && part.slot() == slot && part.offset() == offset
                        && part.last() == last && Arrays.equals(part.bytes(), Arrays.copyOfRange(member, offset, next)),
                        "verified bytes and independent per-member final flag");
                    offset = next;
                }
            }
            check(packet.completed && packet.estimateFrameBytes(LIMIT) == 0 && packet.buildFragment(LIMIT) == null
                && packet.sent.isEmpty(), "completed page cannot send again");
        }
    }

    private static void cancellation(Page page, List<MxcCatalogSource> sources) throws Exception {
        for (boolean revoke : new boolean[] { false, true }) {
            try (var packet = new Packet(page, sources)) {
                var built = packet.buildFragment(LIMIT);
                if (revoke) Config.ACCEPT_SOUND_FX = false;
                else packet.cancelled = true;
                check(!built.submission().submit() && packet.sent.isEmpty() && packet.buildFragment(LIMIT) == null,
                    "cancelled or withdrawn page cannot submit a prepared fragment");
            } finally {
                Config.ACCEPT_SOUND_FX = true;
            }
        }
        var closed = new Packet(page, sources);
        var pending = closed.buildFragment(LIMIT);
        closed.close();
        check(!pending.submission().submit() && closed.sent.isEmpty(), "a prepared fragment cannot outlive close");
    }

    private static void pressure(Page page, List<MxcCatalogSource> sources, Entry first) throws Exception {
        var clock = new AtomicLong(100);
        var packet = new Packet(page, sources);
        var port = new Transport() {
            long pending = LIMIT;
            @Override public Object identity() { return this; }
            @Override public boolean open() { return true; }
            @Override public boolean writable() { return true; }
            @Override public int highWatermark() { return LIMIT; }
            @Override public long pendingBytes() { return pending; }
        };
        try (var worker = new Worker(() -> new Settings(1, 2, 0), clock::get, Runnable::run)) {
            check(worker.enqueue(port, List.of(packet)) && worker.queued(port) == 1, "one job for the entire page");
            byte[] original = Files.readAllBytes(first.path);
            try {
                Files.write(first.path, new byte[0]);
                check(worker.dispatchOnce() && worker.queued(port) == 1 && packet.sent.isEmpty()
                    && !worker.dispatchOnce(), "pressure defers the first read and avoids a busy loop");
            } finally {
                Files.write(first.path, original);
            }
            port.pending = 0;
            clock.addAndGet(ServerModelTransferExecutor.RETRY_NANOS);
            check(worker.dispatchOnce() && packet.sent.size() == 1 && worker.queued(port) == 1,
                "recovery sends one slice with the original lease");
            packet.cancelled = true;
            check(worker.dispatchOnce() && worker.queued(port) == 0 && packet.sent.size() == 1,
                "cancellation releases all remaining slots");
        }
    }

    private static void ordinary(Entry entry) throws Exception {
        var first = entry.container.chunkInfo("blob-1");
        var second = entry.container.chunkInfo("blob-2");
        var page = new Page(9, entry.prefix.key(), entry.prefix.identity(), List.of(first, second));
        var denied = new ContentPolicy(Set.of(entry.prefix.key().model()));
        check(ServerMxcTransfers.sourcesFor(null, denied, page).isEmpty(), "denied ordinary chunks");
        var sources = ServerMxcTransfers.sourcesFor(null, PUBLIC, page);
        check(sources.equals(List.of(entry.source)), "ordinary chunks share one file");
        produce(page, sources,
            List.of(entry.container.storedForTransfer(first), entry.container.storedForTransfer(second)));
    }

    private static final class Packet extends PagePacket implements AutoCloseable {

        final ArrayDeque<Response> sent = new ArrayDeque<>();
        boolean reject;

        Packet(Page page, List<MxcCatalogSource> sources) {
            super(page, sources, CHANNEL);
        }

        @Override
        void send(Response packet) {
            if (reject) throw new IllegalStateException("Submission rejected");
            sent.add(packet);
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
