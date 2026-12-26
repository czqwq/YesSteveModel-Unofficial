package com.fox.ysmu.client.preview;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.imageio.ImageIO;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientPackInfo;
import com.fox.ysmu.client.sync.AssetRange;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.format.PackFormat;
import com.fox.ysmu.model.preview.PackCover;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.network.message.PresentationPacket;
import com.fox.ysmu.network.message.PresentationPacket.Clientbound;
import com.fox.ysmu.network.message.PresentationPacket.Delivery;
import com.fox.ysmu.network.message.PresentationPacket.Icon;
import com.fox.ysmu.network.message.PresentationPacket.Key;
import com.fox.ysmu.network.message.PresentationPacket.Kind;
import com.fox.ysmu.network.message.PresentationPacket.Member;
import com.fox.ysmu.network.message.PresentationPacket.Page;
import com.fox.ysmu.network.message.PresentationPacket.Part;
import com.fox.ysmu.network.message.PresentationPacket.Serverbound;
import com.fox.ysmu.network.message.PreviewPacket;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.network.sync.OpenYsmModelSyncServer;

import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;

/** Exercises the 1.7 catalog, page codecs and client receiver without a game, server or GL context. */
public final class PresentationPageCheck {

    private static final String SIGNATURE = "o:1:2";
    private static final PreviewKey MODEL = new PreviewKey("模型", SIGNATURE);
    private static final byte[] EMPTY = new byte[0];
    private static final PackCover COVER = new PackCover("酒狐/", "01".repeat(32), 4, "png");

    private PresentationPageCheck() {}

    public static void main(String[] args) throws Exception {
        catalog();
        requests();
        replies();
        ranges();
        mixedPage();
        icons();
        workerRetirement();
        publicationBudget();
        pagination();
        idleAfterFirstReply();
        cancellation();
        conflicts();
        limits();
        System.out.println("PresentationPageCheck PASS");
    }

    // ModelPackScanner.java:69-85 and ServerAssetTransfers.java:935-947,969-985. Use the actual packet 03 methods.
    private static void catalog() throws Exception {
        var root = Files.createTempDirectory(Path.of("."), "packs-");
        var folder = Files.createDirectory(root.resolve("fox"));
        var image = new BufferedImage(96, 96, BufferedImage.TYPE_INT_ARGB);
        var random = new Random(940);
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) image.setRGB(x, y, random.nextInt());
        }
        var encoded = new ByteArrayOutputStream();
        check(ImageIO.write(image, "png", encoded), "PNG encoder");
        byte[] bytes = encoded.toByteArray();
        check(bytes.length > 8192, "exercises the former inline icon limit");
        var file = Files.write(folder.resolve("ysm-pack.png"), bytes);
        Files.writeString(folder.resolve("ysm-pack.json"),
            "{\"name\":\"Fox\",\"lang\":{\"zh_cn\":{\"name\":\"酒狐\"}}}");
        var plain = Files.createDirectory(root.resolve("plain"));
        Files.writeString(plain.resolve("ysm-pack.json"), "{}");

        PackFormat.cacheAllPacks(root);
        var pack = ServerModelManager.PACKS.get("fox/");
        check(pack != null && pack.icon == null && pack.cover.equals(PackCover.of("fox/", bytes))
            && Arrays.equals(pack.readCover(), bytes), "scan retains only the descriptor and a verified source");
        var write = OpenYsmModelSyncServer.class.getDeclaredMethod("writePackData", YSMByteBuf.class);
        var read = OpenYsmModelSyncClient.class.getDeclaredMethod("readPackData", YSMByteBuf.class);
        write.setAccessible(true);
        read.setAccessible(true);
        try (var wire = new YSMByteBuf(Unpooled.buffer())) {
            write.invoke(null, wire);
            wire.writeVarInt(0);
            check(wire.getRawBuf().readableBytes() < 512, "catalog has no inline PNG");
            @SuppressWarnings("unchecked")
            var packs = (List<ClientPackInfo>) read.invoke(null, wire);
            check(packs.size() == 2 && !wire.getRawBuf().isReadable(), "both catalog rows and trailer consumed");
            var remote = packs.stream().filter(p -> p.hierarchy.equals("fox/")).findFirst().orElseThrow();
            check(pack.cover.equals(remote.cover) && remote.iconData == null && pack.lang.equals(remote.lang)
                && remote.name.equals("Fox"), "remote descriptor and translations survived the catalog");
            check(packs.stream().anyMatch(p -> p.hierarchy.equals("plain/") && p.cover == null && p.iconData == null),
                "plain pack has no image");
        }
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
        failsRead(pack::readCover, "changed file with same length");
        Files.write(file, new byte[PackCover.MAX_BYTES + 1]);
        failsRead(pack::readCover, "replacement above 1 MiB");
        Files.delete(file);
        failsRead(pack::readCover, "missing cover");
        rejects(() -> new PackCover("fox/", COVER.hash(), 0, "png"), "empty descriptor");
        rejects(() -> new PackCover("fox/", COVER.hash(), PackCover.MAX_BYTES + 1, "png"), "oversized descriptor");
        rejects(() -> new PackCover("fox/", COVER.hash(), 1, "jpg"), "non-PNG encoding");
        rejects(() -> new PackCover("fox/", "abc", 1, "png"), "short digest");
        for (String hierarchy : List.of("global:/", "../dir/", "dir//nested/", "dir/./", "dir\\nested/",
            "global:../dir/", "local:dir/", "/dir/")) {
            rejects(() -> new PackCover(hierarchy, COVER.hash(), 1, "png"), "noncanonical pack directory");
        }
        check(new PackCover("global:酒狐/套装/", COVER.hash(), 1, "png").hierarchy().equals("global:酒狐/套装/"),
            "global pack path and UTF-8 nested folders");
    }

    // ClientAssetTransfer.java:807-837,917-961. ServerAssetTransfers.java:1353-1401.
    private static void requests() {
        var preview = new Member(4, MODEL);
        var cover = new Member(4, COVER);
        var ordered = List.of(preview, cover);
        check(PresentationPacket.firstPage(List.of(cover, preview)).equals(ordered), "slot is local to each kind");
        rejects(() -> new Page(0, ordered), "transfer id zero");
        rejects(() -> new Page(1, List.of()), "empty page");
        rejects(() -> new Page(1, List.of(cover, preview)), "wrong member order");
        rejects(() -> new Page(1, List.of(preview, preview)), "repeated slot");
        rejects(() -> new Member(-1, MODEL), "negative slot");
        var page = new Page(1, ordered);
        var wire = Unpooled.buffer();
        try {
            var decoder = new Serverbound();
            new Serverbound(page).toBytes(wire);
            decoder.fromBytes(wire.duplicate());
            check(page.equals(decoder.page()), "UTF-8 request and cover descriptor round trip");
            var wrongWay = new Clientbound();
            wrongWay.fromBytes(wire.duplicate());
            check(wrongWay.part() == null, "request bytes in the response codec");
            for (int n = 0; n < wire.readableBytes(); n++) {
                decoder.fromBytes(wire.slice(0, n));
                check(decoder.page() == null, "truncated request at " + n);
            }
            wire.writeByte(0);
            decoder.fromBytes(wire.duplicate());
            check(decoder.page() == null, "trailing bytes");
            wire.writerIndex(wire.writerIndex() - 1);
            // 8-byte id, 2-byte count, 1-byte kind, 4-byte slot, 2-byte length, then the name.
            wire.setByte(17, 0xff);
            decoder.fromBytes(wire.duplicate());
            check(decoder.page() == null, "malformed UTF-8 cannot become a replacement character in the identity");
            wire.clear();
            new Serverbound(page).toBytes(wire);
            wire.setByte(10, 0xff);
            decoder.fromBytes(wire.duplicate());
            check(decoder.page() == null, "unknown presentation kind");

            // 10 + 8 * (1 + 4 + 2 + 2 + 5) + 7 * 4096 + 3972 = 32766 before the Forge discriminator.
            var members = new ArrayList<Member>();
            var name = "模".repeat(1365) + "x";
            for (int i = 0; i < 7; i++) members.add(new Member(i, new PreviewKey(name, SIGNATURE)));
            members.add(new Member(7, new PreviewKey("型".repeat(1324), SIGNATURE)));
            var full = new Page(2, PresentationPacket.firstPage(members));
            wire.clear();
            new Serverbound(full).toBytes(wire);
            check(wire.readableBytes() + 1 == 32767, "full 1.7 custom payload including discriminator");
            decoder.fromBytes(wire.duplicate());
            check(full.equals(decoder.page()), "exact-size frame accepted");
            members.set(7, new Member(7, new PreviewKey("型".repeat(1324) + "x", SIGNATURE)));
            rejects(() -> new Page(3, members), "one byte over the transport bound");
            check(PresentationPacket.firstPage(members).equals(members.subList(0, 7)), "largest UTF-8 prefix");
        } finally {
            wire.release();
        }

        var large = new PackCover("large/", COVER.hash(), PackCover.MAX_BYTES, "png");
        var covers = new ArrayList<Member>();
        for (int i = 0; i <= 128; i++) covers.add(new Member(i, large));
        rejects(() -> new Page(4, covers), "aggregate stored bytes");
        check(PresentationPacket.firstPage(covers).size() == 128, "exact aggregate bound");
        var previews = new ArrayList<Member>();
        for (int i = 0; i < 257; i++) previews.add(new Member(i, MODEL));
        rejects(() -> new Page(5, previews), "257 members cannot fit one request");
    }

    private static void replies() {
        var key = new Key(Kind.PREVIEW, 1);
        var pack = new Key(Kind.PACK_COVER, 1);
        var bytes = new byte[PreviewPacket.FRAGMENT_BYTES];
        bytes[bytes.length - 1] = 77;
        var samples = List.of(new Part(7, key, 100, true, Delivery.DATA, false, bytes),
            new Part(8, key, 0, true, Delivery.ABSENT, true, EMPTY),
            new Part(9, pack, 0, true, Delivery.UNAVAILABLE, false, EMPTY));
        var wire = Unpooled.buffer();
        try {
            var decoder = new Clientbound();
            for (var sample : samples) {
                wire.clear();
                new Clientbound(sample).toBytes(wire);
                check(wire.readableBytes() + 1 == PresentationPacket.REPLY_OVERHEAD + sample.bytes().length,
                    "dispatcher accounting includes exactly one discriminator");
                decoder.fromBytes(wire.duplicate());
                var reply = decoder.part();
                check(reply != null && reply.id() == sample.id() && reply.key().equals(sample.key())
                    && reply.offset() == sample.offset() && reply.last() == sample.last() && reply.repair() == sample.repair()
                    && reply.delivery() == sample.delivery() && Arrays.equals(reply.bytes(), sample.bytes()),
                    "response round trip " + sample.delivery());
                var wrongWay = new Serverbound();
                wrongWay.fromBytes(wire.duplicate());
                check(wrongWay.page() == null, "response bytes in the request codec");
                wire.setByte(18, 4);
                decoder.fromBytes(wire.duplicate());
                check(decoder.part() == null, "unknown flags");
                wire.setByte(18, 1).setByte(17, 255);
                decoder.fromBytes(wire.duplicate());
                check(decoder.part() == null, "unknown delivery");
            }
        } finally {
            wire.release();
        }
        rejects(() -> new Part(1, key, 0, true, Delivery.UNAVAILABLE, false, EMPTY), "preview unavailable");
        rejects(() -> new Part(1, pack, 0, true, Delivery.ABSENT, false, EMPTY), "cover absent");
        rejects(() -> new Part(1, key, 1, true, Delivery.ABSENT, false, EMPTY), "nonzero empty offset");
        rejects(() -> new Part(1, key, 0, false, Delivery.ABSENT, false, EMPTY), "nonterminal absence");
        rejects(() -> new Part(1, key, 0, true, Delivery.DATA, false, EMPTY), "empty data");
        rejects(() -> new Part(1, key, 0, true, Delivery.DATA, true, bytes), "repair flag on image");
        rejects(() -> new Part(1, key, Integer.MAX_VALUE, true, Delivery.DATA, false, bytes), "wrapping offset");
        rejects(() -> new Part(1, key, 0, false, Delivery.DATA, false, new byte[bytes.length + 1]), "oversized record");
    }

    // ClientAssetTransfer.java:512-546,1132-1166. Exact sizes for blobs, upper bounds for generated previews.
    private static void ranges() throws IOException {
        var data = new AssetRange(7, true);
        check(data.accept(5, true, new byte[] { 6, 7 }) == 2, "terminal may arrive first");
        check(data.accept(5, true, new byte[] { 6, 7 }) == 0, "identical retransmission");
        data.accept(0, false, new byte[] { 1, 2 });
        check(!data.complete(), "terminal with a hole");
        failsRead(data::assemble, "hole cannot be published");
        failsRead(() -> data.accept(1, false, new byte[2]), "overlap on the left");
        failsRead(() -> data.accept(4, false, new byte[2]), "overlap on the right");
        failsRead(() -> data.accept(5, false, new byte[] { 6, 7 }), "conflicting final bit");
        failsRead(() -> data.accept(0, false, new byte[] { 1, 3 }), "conflicting bytes");
        failsRead(() -> data.accept(2, true, new byte[3]), "short terminal for exact range");
        failsRead(() -> data.accept(Integer.MAX_VALUE, false, new byte[3]), "offset overflow");
        data.accept(2, false, new byte[] { 3, 4, 5 });
        check(Arrays.equals(data.assemble(), new byte[] { 1, 2, 3, 4, 5, 6, 7 }), "assembly by offset");
        var bounded = new AssetRange(15, false);
        bounded.accept(5, false, new byte[2]);
        failsRead(() -> bounded.accept(0, true, new byte[4]), "terminal cannot strand a higher range");
        bounded.accept(7, true, new byte[2]);
        failsRead(() -> bounded.accept(9, false, new byte[1]), "bytes after terminal");
        bounded.accept(0, false, new byte[5]);
        check(bounded.complete() && bounded.assemble().length == 9, "generated previews use the actual terminal");
    }

    private static final class Transport {

        final List<Page> pages = new ArrayList<>();
        final List<Long> cancelled = new ArrayList<>();
        final ArrayDeque<Runnable> workers = new ArrayDeque<>();
        final ClientPresentations client = new ClientPresentations(new AtomicLong()::incrementAndGet,
            pages::add, cancelled::add, workers::addLast);

        Page submit() {
            int before = pages.size();
            client.tick(true);
            check(pages.size() == before + 1, "one child page admitted");
            return pages.get(before);
        }
    }

    // ClientAssetTransfer.java:435-493. Delivery, progress and errors belong to one page and one typed member.
    private static void mixedPage() {
        var transport = new Transport();
        var client = transport.client;
        var cover = client.cover(COVER);
        var preview = client.preview(MODEL);
        var unavailable = client.cover(COVER);
        var missing = client.preview(MODEL);
        client.tick(false);
        check(transport.pages.isEmpty(), "wait for all cache probes");
        var page = transport.submit();
        check(page.members().equals(List.of(new Member(1, MODEL), new Member(3, MODEL),
            new Member(0, COVER), new Member(2, COVER))), "sorting keeps original slots");
        long id = page.id();
        client.failed(id + 1, Status.BUSY);
        var absent = new Part(id, new Key(Kind.PREVIEW, 3), 0, true, Delivery.ABSENT, true, EMPTY);
        client.receive(absent);
        client.receive(absent);
        client.receive(new Part(id, new Key(Kind.PACK_COVER, 2), 0, true, Delivery.UNAVAILABLE, false, EMPTY));
        check(missing.getNow(null).status() == Status.OK && missing.getNow(null).data() == null
            && unavailable.getNow(EMPTY) == null, "absence with repair and unavailable cover");
        var key = new Key(Kind.PACK_COVER, 0);
        var tail = new Part(id, key, 2, true, Delivery.DATA, false, new byte[] { 3, 4 });
        client.receive(tail);
        client.receive(tail);
        var image = new byte[] { 7, 9 };
        client.receive(new Part(id, new Key(Kind.PREVIEW, 1), 0, true, Delivery.DATA, false, image));
        check(Arrays.equals(preview.getNow(null).data(), image) && client.pending() && !cover.isDone(),
            "a complete image publishes independently and duplicates do not finish the page");
        client.receive(new Part(id, key, 0, false, Delivery.DATA, false, new byte[] { 1, 2 }));
        check(Arrays.equals(cover.getNow(null), new byte[] { 1, 2, 3, 4 }) && !client.pending()
            && transport.cancelled.isEmpty(), "complete page retired without cancellation");
    }

    private static Icon icon(int size) {
        return new Icon(MODEL, new Identity("Owner/Model", "f7".repeat(32), 128),
            new Chunk("blob-" + size, "PNG", 0, size, (64 << 16) | 64, 0, 0, new byte[32]));
    }

    private static void largeImage(ClientPresentations client, long id, Key key) {
        var first = new byte[PreviewPacket.FRAGMENT_BYTES];
        first[0] = 9;
        var tail = new Part(id, key, first.length, true, Delivery.DATA, false, new byte[] { 10 });
        client.receive(tail);
        client.receive(tail);
        client.receive(new Part(id, key, 0, false, Delivery.DATA, false, first));
    }

    // ClientAssetTransfer.java:435-493,841-863. ICON uses the exact stored size, independent of decoded dimensions.
    private static void icons() {
        var transport = new Transport();
        var client = transport.client;
        var large = icon(PreviewPacket.FRAGMENT_BYTES + 1);
        var small = icon(2);
        var cover = client.cover(COVER);
        var big = client.icon(large);
        var preview = client.preview(MODEL);
        var unavailable = client.icon(small);
        var tiny = client.icon(small);
        var page = transport.submit();
        check(page.members().equals(List.of(new Member(2, MODEL), new Member(1, large),
            new Member(3, small), new Member(4, small), new Member(0, COVER))), "three kinds sorted with original slots");
        long id = page.id();
        largeImage(client, id, new Key(Kind.ICON, 1));
        check(!big.isDone() && transport.workers.size() == 1, "one worker owns the out-of-order image");
        client.receive(new Part(id, new Key(Kind.ICON, 3), 0, true, Delivery.UNAVAILABLE, false, EMPTY));
        client.receive(new Part(id, new Key(Kind.PACK_COVER, 0), 0, true, Delivery.UNAVAILABLE, false, EMPTY));
        client.receive(new Part(id, new Key(Kind.PREVIEW, 2), 0, true, Delivery.ABSENT, true, EMPTY));
        var bytes = new byte[] { 5, 6 };
        client.receive(new Part(id, new Key(Kind.ICON, 4), 0, true, Delivery.DATA, false, bytes));
        client.tick(true);
        check(cover.getNow(EMPTY) == null && unavailable.isCompletedExceptionally()
            && preview.getNow(null).status() == Status.OK && Arrays.equals(tiny.getNow(null), bytes)
            && !big.isDone(), "small peers and unavailable outcomes publish before slow assembly");
        transport.workers.remove().run();
        client.failed(id, Status.STALE);
        check(!big.isDone() && client.pending(), "a finished worker cannot publish on its own or take a late error");
        client.tick(false);
        var assembled = big.getNow(null);
        check(assembled.length == large.chunk().size() && assembled[0] == 9 && assembled[assembled.length - 1] == 10
            && !client.pending() && transport.cancelled.isEmpty(), "owner publishes even during the next cache probe");

        var shortReply = client.icon(small);
        var rejected = transport.submit();
        client.receive(new Part(rejected.id(), new Key(Kind.ICON, 0), 0, true, Delivery.DATA, false, new byte[1]));
        check(shortReply.isCompletedExceptionally() && transport.cancelled.equals(List.of(rejected.id())),
            "icon must fill the exact descriptor size");
    }

    // ClientAssetRepository.java:723-745. Exercise both sides of the worker to client-thread handoff.
    private static void workerRetirement() {
        var transport = new Transport();
        var client = transport.client;
        var large = icon(PreviewPacket.FRAGMENT_BYTES + 1);
        var key = new Key(Kind.ICON, 0);
        var first = client.icon(large);
        var sent = transport.submit();
        first.cancel(false);
        client.tick(true);
        check(transport.cancelled.equals(List.of(sent.id())) && !client.pending(), "downstream cancellation reaches page");
        var queued = client.icon(large);
        var partial = client.preview(MODEL);
        var previous = transport.submit();
        largeImage(client, previous.id(), key);
        client.retire(true);
        check(queued.isCompletedExceptionally() && partial.isCompletedExceptionally()
            && transport.cancelled.equals(List.of(sent.id(), previous.id())), "retire in-flight page with queued work");
        var replacement = client.icon(large);
        var current = transport.submit();
        transport.workers.remove().run();
        client.tick(true);
        check(!replacement.isDone(), "old worker cannot reach a new request with the same slot");
        largeImage(client, current.id(), key);
        transport.workers.remove().run();
        client.retire(true);
        check(replacement.isCompletedExceptionally() && transport.cancelled.size() == 2 && !client.pending(),
            "retire after assembly before publication, no cancel for fully received page");

        var busy = new ClientPresentations(() -> 8L, ignored -> {}, ignored -> {}, ignored -> {
            throw new RejectedExecutionException("closed worker");
        });
        var failed = busy.icon(large);
        var peer = busy.preview(MODEL);
        busy.tick(true);
        largeImage(busy, 8L, key);
        busy.receive(new Part(8L, new Key(Kind.PREVIEW, 1), 0, true, Delivery.ABSENT, false, EMPTY));
        check(failed.isCompletedExceptionally() && peer.getNow(null).status() == Status.UNAUTHORIZED && !busy.pending(),
            "worker rejection affects only that member");
    }

    private static void publicationBudget() {
        var transport = new Transport();
        var client = transport.client;
        var jobs = new ArrayList<CompletableFuture<byte[]>>();
        for (int i = 0; i < 33; i++) jobs.add(client.icon(icon(PreviewPacket.FRAGMENT_BYTES + 1)));
        var page = transport.submit();
        for (var member : page.members()) largeImage(client, page.id(), member.key());
        while (!transport.workers.isEmpty()) transport.workers.remove().run();
        client.tick(true);
        check(jobs.stream().filter(CompletableFuture::isDone).count() == 32 && client.pending(),
            "ClientAssetTransfer.java:88,674-683 limits ready worker callbacks");
        client.tick(true);
        check(jobs.stream().allMatch(task -> task.getNow(null) != null) && !client.pending(),
            "ready worker callbacks resume next tick");
    }

    private static void pagination() {
        var transport = new Transport();
        var client = transport.client;
        var replies = new ArrayList<CompletableFuture<ClientPresentations.Result>>();
        for (int i = 0; i < 257; i++) replies.add(client.preview(new PreviewKey("m" + i, SIGNATURE)));
        var page = transport.submit();
        check(page.members().size() == 256, "maximum action size");
        client.tick(true);
        check(transport.pages.size() == 1, "only one active child");
        for (var member : page.members()) {
            client.receive(new Part(page.id(), member.key(), 0, true, Delivery.ABSENT, false, EMPTY));
            check(replies.get(member.key().slot()).getNow(null).status() == Status.UNAUTHORIZED,
                "missing preview without repair permission");
        }
        var last = transport.submit();
        check(last.id() > page.id() && last.members().equals(List.of(new Member(0, new PreviewKey("m256", SIGNATURE)))),
            "remaining page receives a fresh id");
        var key = last.members().get(0).key();
        client.receive(new Part(page.id(), key, 0, true, Delivery.ABSENT, true, EMPTY));
        client.failed(page.id(), Status.STALE);
        check(!replies.get(256).isDone(), "late data and error cannot complete a reused slot");
        client.failed(last.id(), Status.NOT_FOUND);
        check(replies.get(256).isCompletedExceptionally() && !client.pending() && transport.cancelled.isEmpty(),
            "server failure retires only that page without echoing cancel");
    }

    // ClientAssetTransfer.java:408-432,459-482. A large model can occupy the dispatch FIFO
    // longer than the 1.7 idle timeout. Only a new range or a first empty outcome is progress.
    private static void idleAfterFirstReply() throws Exception {
        int timeout = Config.PLAYER_SYNC_TIMEOUT;
        var touched = ClientPresentations.class.getDeclaredField("touched");
        touched.setAccessible(true);
        try {
            Config.PLAYER_SYNC_TIMEOUT = 60;
            var transport = new Transport();
            var client = transport.client;
            var preview = client.preview(MODEL);
            var first = transport.submit();
            long old = System.nanoTime() - TimeUnit.SECONDS.toNanos(67);
            touched.setLong(client, old);
            client.tick(true);
            check(!preview.isDone() && transport.cancelled.isEmpty(), "queued page survives a slow model");
            var part = new Part(first.id(), first.members().get(0).key(), 0, false, Delivery.DATA, false,
                new byte[] { 1 });
            client.receive(part);
            client.tick(true);
            check(!preview.isDone() && touched.getLong(client) != old, "first bytes start idle timer");
            touched.setLong(client, old);
            client.receive(part);
            client.tick(true);
            check(preview.isCompletedExceptionally() && transport.cancelled.equals(List.of(first.id())),
                "replay cannot keep a stalled page alive");

            var absent = client.preview(MODEL);
            var cover = client.cover(COVER);
            var second = transport.submit();
            touched.setLong(client, old);
            client.tick(true);
            check(!cover.isDone(), "new page does not inherit the previous page's timer");
            var empty = new Part(second.id(), second.members().get(0).key(), 0, true, Delivery.ABSENT, false, EMPTY);
            client.receive(empty);
            client.tick(true);
            check(absent.isDone() && !cover.isDone() && touched.getLong(client) != old,
                "empty first outcome starts idle timer");
            touched.setLong(client, old);
            client.receive(empty);
            client.tick(true);
            check(cover.isCompletedExceptionally() && transport.cancelled.equals(List.of(first.id(), second.id())),
                "repeated absence cannot hide a stalled cover");
            var rejected = client.preview(MODEL);
            var third = transport.submit();
            client.failed(third.id(), Status.BUSY);
            check(rejected.isCompletedExceptionally() && !client.pending(), "rejection before first byte is terminal");
        } finally {
            Config.PLAYER_SYNC_TIMEOUT = timeout;
        }
    }

    private static void cancellation() {
        var transport = new Transport();
        var client = transport.client;
        client.preview(MODEL).cancel(false);
        var waiting = client.cover(COVER);
        var keep = client.preview(MODEL);
        var page = transport.submit();
        check(page.members().size() == 2, "cancel before send");
        waiting.cancel(false);
        client.tick(true);
        check(transport.cancelled.isEmpty(), "one closed card cannot cancel a visible peer");
        client.receive(new Part(page.id(), page.members().get(0).key(), 0, true, Delivery.ABSENT, true, EMPTY));
        client.tick(true);
        check(keep.isDone() && !client.pending() && transport.cancelled.equals(List.of(page.id())),
            "last live consumer finishes, abandoned cover releases the page");
        var active = client.preview(MODEL);
        var current = transport.submit();
        var queued = client.preview(MODEL);
        client.retire();
        client.receive(new Part(current.id(), current.members().get(0).key(), 0, true, Delivery.ABSENT, false, EMPTY));
        check(active.isCompletedExceptionally() && queued.isCancelled() && !client.pending()
            && transport.cancelled.size() == 1, "retiring a session also drains waiting work without sending");
        var superseded = client.cover(COVER);
        var previous = transport.submit();
        var next = client.preview(MODEL);
        client.retire(true);
        client.retire(true);
        check(superseded.isCompletedExceptionally() && next.isCancelled() && !client.pending()
            && transport.cancelled.equals(List.of(page.id(), previous.id())),
            "same-connection catalog replacement cancels just the transmitted page once");
        var closing = new ClientPresentations(() -> 7L, ignored -> {}, ignored -> {
            throw new IllegalStateException("closing transport");
        });
        var stranded = closing.preview(MODEL);
        closing.tick(true);
        closing.retire(true);
        check(stranded.isCompletedExceptionally() && !closing.pending(), "failed cancel still completes local work");
        var failed = client.preview(MODEL);
        client.tick(true, ignored -> { throw new IllegalStateException("closed channel"); });
        check(failed.isCompletedExceptionally() && !client.pending(), "failed submission frees active page");
    }

    private static void conflicts() {
        var preview = new Key(Kind.PREVIEW, 0);
        var cover = new Key(Kind.PACK_COVER, 1);
        var first = new Part(1, preview, 0, false, Delivery.DATA, false, new byte[] { 1 });
        var absent = new Part(1, preview, 0, true, Delivery.ABSENT, false, EMPTY);
        for (var sequence : List.of(
            List.of(first, absent),
            List.of(absent, first),
            List.of(absent, new Part(1, preview, 0, true, Delivery.ABSENT, true, EMPTY)),
            List.of(first, new Part(1, preview, 0, false, Delivery.DATA, false, new byte[] { 2 })),
            List.of(new Part(1, cover, 0, true, Delivery.DATA, false, new byte[3])),
            List.of(new Part(1, new Key(Kind.PACK_COVER, 0), 0, true, Delivery.UNAVAILABLE, false, EMPTY)))) {
            var transport = new Transport();
            var client = transport.client;
            var image = client.preview(MODEL);
            var pending = client.cover(COVER);
            var page = transport.submit();
            sequence.forEach(client::receive);
            check(image.isDone() && pending.isCompletedExceptionally() && !client.pending()
                && transport.cancelled.equals(List.of(page.id())), "conflicting delivery cancels outstanding members");
        }
    }

    private static void limits() {
        var transport = new Transport();
        var client = transport.client;
        var result = client.preview(MODEL);
        var page = transport.submit();
        var duplicate = new Part(page.id(), page.members().get(0).key(), 0, false, Delivery.DATA, false, new byte[1]);
        for (int i = 0; i < PresentationPacket.MAX_RECORDS; i++) client.receive(duplicate);
        check(!result.isDone(), "allowed record count even with duplicates");
        client.receive(duplicate);
        check(result.isCompletedExceptionally() && transport.cancelled.equals(List.of(page.id())),
            "duplicates spend the record budget");

        // Reuse a single immutable fragment to exercise 128 MiB of independently addressed ranges cheaply.
        int count = PresentationPacket.MAX_BYTES / PreviewStore.MAX_BYTES;
        for (int i = 0; i < count; i++) client.preview(MODEL);
        var overflow = client.preview(MODEL);
        var next = transport.submit();
        var block = new byte[PreviewPacket.FRAGMENT_BYTES];
        for (int i = 0; i < count; i++) {
            var key = next.members().get(i).key();
            for (int start = 0; start < PreviewStore.MAX_BYTES; start += block.length) {
                int remaining = PreviewStore.MAX_BYTES - start;
                client.receive(new Part(next.id(), key, start, false, Delivery.DATA, false,
                    remaining < block.length ? new byte[remaining] : block));
            }
        }
        check(!overflow.isDone(), "exact page byte budget");
        client.receive(new Part(next.id(), next.members().get(count).key(), 0, true, Delivery.DATA, false, new byte[1]));
        check(overflow.isCompletedExceptionally() && !client.pending()
            && transport.cancelled.equals(List.of(page.id(), next.id())), "first excess byte retires the page");
    }

    private static void rejects(Runnable attempt, String label) {
        try {
            attempt.run();
            throw new AssertionError(label);
        } catch (IllegalArgumentException expected) {}
    }

    @FunctionalInterface
    private interface Read {
        void run() throws IOException;
    }

    private static void failsRead(Read attempt, String label) {
        try {
            attempt.run();
            throw new AssertionError(label);
        } catch (IOException expected) {}
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
    }
}
