package com.fox.ysmu.network.message;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import com.fox.ysmu.model.preview.PackCover;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.network.message.MxcAssetPacket.Page;
import com.fox.ysmu.network.message.MxcAssetPacket.Part;
import com.fox.ysmu.network.message.MxcAssetPacket.Prefix;
import com.fox.ysmu.network.message.MxcAssetPacket.Request;
import com.fox.ysmu.network.message.MxcAssetPacket.Response;
import com.fox.ysmu.network.message.PresentationPacket.Clientbound;
import com.fox.ysmu.network.message.PresentationPacket.Delivery;
import com.fox.ysmu.network.message.PresentationPacket.Icon;
import com.fox.ysmu.network.message.PresentationPacket.Kind;
import com.fox.ysmu.network.message.PresentationPacket.Member;
import com.fox.ysmu.network.message.PresentationPacket.Serverbound;
import com.fox.ysmu.network.sync.OpenYsmAssetChannel;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/** ClientAssetTransfer.java:779-805,917-979 and ServerAssetTransfers.java:1315-1349,1463-1467. */
public final class MxcAssetPacketCheck {

    private static final PreviewKey KEY = new PreviewKey("fixture", "o:5:123abc");
    private static final Identity IDENTITY = new Identity("Tester/Character@1.2.3", "a7".repeat(32), 2048);
    private static final OpenYsmAssetChannel CHANNEL = new OpenYsmAssetChannel(new byte[56]);
    private static final String HIGH_DIGITS = "0".repeat(56);
    private static int passed;

    private MxcAssetPacketCheck() {}

    public static void main(String[] args) throws Exception {
        metadata();
        metadataPages();
        metadataFrame();
        metadataBounds();
        descriptors();
        packedDimensions();
        icons();
        iconBounds();
        pages();
        fragments();
        bounds();
        System.out.println("MXC_ASSET_PACKET_RESULT pass=" + passed + " fail=0");
    }

    private static void metadata() {
        var out = Unpooled.buffer();
        try {
            var historical = new Identity("hash:" + "33".repeat(32), "7b".repeat(32), MxcAssetPacket.MAX_BYTES);
            MxcAssetPacket.writeIdentity(out, IDENTITY);
            MxcAssetPacket.writeIdentity(out, historical);
            check(IDENTITY.equals(MxcAssetPacket.readIdentity(out)), "packet 03 text identity");
            check(historical.equals(MxcAssetPacket.readIdentity(out)) && !out.isReadable(), "packet 03 historic identity");
        } finally {
            out.release();
        }

        var pages = MxcAssetPacket.pages(() -> 7, KEY, IDENTITY, List.of());
        check(pages.size() == 1, "empty selection requests metadata");
        var page = pages.get(0).withId(8);
        var request = new Request(page, CHANNEL);
        var decoded = roundTrip(request, new Request()).read(CHANNEL);
        check(page.equals(decoded.page()) && decoded.id() == 8, "one exact metadata request");
        check(page.prefixes().equals(List.of(new Prefix(KEY, IDENTITY)))
            && MxcAssetPacket.metadataPages(() -> 8, page.prefixes()).equals(List.of(page)),
            "single metadata page retains its address");
        check(Boolean.TRUE.equals(request.decode(CHANNEL, in -> in.readUnsignedByte() == 1 && in.readLong() == 8
            && MxcAssetPacket.readKey(in).equals(KEY) && MxcAssetPacket.readIdentity(in).equals(IDENTITY)
            && in.readUnsignedShort() == 0)), "single prefix uses the original zero-chunk format");
        check(request.read(null) == null, "missing channel cannot admit requests");
        var cancel = roundTrip(Request.cancel(8, CHANNEL), new Request()).read(CHANNEL);
        check(cancel.id() == 8 && cancel.page() == null, "cancel has no members");
        check(roundTrip(request, new Response()).read(CHANNEL) == null, "direction mismatch");
    }

    private static Prefix prefix(PreviewKey key, int index, int length) {
        String container = HIGH_DIGITS + HexFormat.of().toHexDigits(index);
        return new Prefix(key, new Identity("A/B", container, length));
    }

    /** ClientAssetTransfer.java:75-81,148-160,764-779,917-963. Canonicalize before choosing reply slots. */
    private static void metadataPages() {
        var input = new ArrayList<Prefix>();
        for (int i = 257; i > 0; i--) input.add(prefix(KEY, i, 1));
        var ids = new AtomicLong(20);
        var pages = MxcAssetPacket.metadataPages(ids::getAndIncrement, input);
        check(pages.size() == 2 && pages.get(0).prefixes().size() == 256 && pages.get(1).prefixes().size() == 1,
            "metadata split at the last available slot");
        check(input.get(0).equals(prefix(KEY, 257, 1)), "metadata order is private to the action");
        input.clear();
        for (int i = 0; i < pages.size(); i++) {
            var page = pages.get(i);
            var first = prefix(KEY, i * 256 + 1, 1);
            check(page.id() == i + 20 && page.key().equals(first.key()) && page.identity().equals(first.identity())
                && page.chunks().isEmpty() && page.prefixes().get(0).equals(first), "canonical metadata address");
            var sent = page.withId(i + 100);
            var incoming = roundTrip(new Request(sent, CHANNEL), new Request()).read(CHANNEL);
            check(incoming.id() == i + 100 && incoming.page().equals(sent)
                && sent.prefixes().equals(page.prefixes()), "all metadata slots survive framing and id allocation");
        }
        for (int i = 1; i <= 16_384; i++) input.add(prefix(KEY, i, 1));
        var full = MxcAssetPacket.metadataPages(ids::getAndIncrement, input);
        check(full.size() == 64 && full.get(63).prefixes().get(255).equals(input.get(16_383)),
            "maximum metadata action has 64 full pages");
        input.add(prefix(KEY, 16_385, 1));
        reject(() -> MxcAssetPacket.metadataPages(ids::getAndIncrement, input), "oversized metadata action");
        input.subList(257, input.size()).clear();
        input.add(prefix(new PreviewKey("alias", KEY.signature()), 256, 2));
        long before = ids.get();
        reject(() -> MxcAssetPacket.metadataPages(ids::getAndIncrement, input), "duplicate across metadata pages");
        check(ids.get() == before, "invalid action allocates no child ids");
    }

    private static void metadataFrame() {
        int body = 32767 - 1 - OpenYsmAssetChannel.MAX_OVERHEAD;
        int address = 2 + 2 + KEY.signature().length() + 2 + "A/B".length() + 32 + 4;
        int remaining = body - (1 + 8 + 2) - 8 * address - 7 * PreviewKey.MAX_NAME_BYTES;
        String name = "模".repeat(remaining / 3) + "x".repeat(remaining % 3);
        var members = new ArrayList<Prefix>();
        var wide = new PreviewKey("x".repeat(PreviewKey.MAX_NAME_BYTES), KEY.signature());
        for (int i = 1; i <= 7; i++) members.add(prefix(wide, i, 1));
        members.add(prefix(new PreviewKey(name, KEY.signature()), 8, 1));
        var exact = MxcAssetPacket.metadataPages(() -> 5, members);
        check(exact.size() == 1, "full UTF-8 metadata frame");
        var request = roundTrip(new Request(exact.get(0), CHANNEL), new Request());
        check(request.framedBytes() <= 32767 && request.read(CHANNEL).page().equals(exact.get(0)),
            "maximal metadata request including Forge framing");
        members.set(7, prefix(new PreviewKey(name + "x", KEY.signature()), 8, 1));
        var split = MxcAssetPacket.metadataPages(() -> 5, members);
        check(split.size() == 2 && split.get(0).prefixes().size() == 7, "one extra UTF-8 byte splits the page");
        reject(() -> new Page(5, wide, members.get(0).identity(), List.of(), members), "oversized metadata frame");
    }

    /** ServerAssetTransfers.java:158-233,1292-1314. Feed malformed controls through the real envelope. */
    private static void metadataBounds() throws Exception {
        var a = prefix(KEY, 1, MxcAssetPacket.MAX_BYTES - 1);
        var b = prefix(new PreviewKey("other", KEY.signature()), 2, 1);
        var tooBig = prefix(KEY, 2, 2);
        var exact = MxcAssetPacket.metadataPages(() -> 1, List.of(b, a));
        check(exact.size() == 1 && exact.get(0).prefixes().equals(List.of(a, b)), "exact 128 MiB metadata budget");
        var wire = roundTrip(new Request(exact.get(0), CHANNEL), new Request());
        check(Boolean.TRUE.equals(wire.decode(CHANNEL, in -> {
            if (in.readUnsignedByte() != 4 || in.readLong() != 1 || in.readUnsignedShort() != 2) return false;
            for (var member : List.of(a, b)) {
                if (!member.key().equals(MxcAssetPacket.readKey(in))
                    || !member.identity().equals(MxcAssetPacket.readIdentity(in))) return false;
            }
            return true;
        })), "multi-prefix control carries each exact catalog address once");
        check(MxcAssetPacket.metadataPages(() -> 1, List.of(a, tooBig)).size() == 2, "metadata byte split");
        reject(() -> MxcAssetPacket.metadataPages(() -> 1, List.of()), "empty metadata action");
        reject(() -> MxcAssetPacket.metadataPages(() -> 0, List.of(a)), "zero metadata id");
        reject(() -> new Prefix(null, IDENTITY), "missing metadata address");
        reject(() -> new Prefix(KEY, null), "missing metadata identity");
        reject(() -> new Page(1, KEY, a.identity(), List.of(), List.of()), "empty typed page");
        reject(() -> new Page(1, KEY, a.identity(), List.of(chunk("a", 1, 0)), List.of(a)), "mixed page");
        reject(() -> new Page(1, b.key(), a.identity(), List.of(), List.of(a, b)), "wrong leading key");
        reject(() -> new Page(1, KEY, b.identity(), List.of(), List.of(a, b)), "wrong leading identity");
        reject(() -> new Page(1, KEY, a.identity(), List.of(), List.of(a, tooBig)), "aggregate metadata bound");
        reject(() -> new Page(1, b.key(), b.identity(), List.of(), List.of(b, a)), "unordered metadata page");
        var legacy = new PreviewKey("legacy", "l:" + "ab".repeat(16));
        reject(() -> new Prefix(legacy, b.identity()), "legacy metadata address");
        for (var invalid : List.of(List.of(b, a), List.of(b, b), List.of(a, tooBig))) {
            invalidMetadata(out -> {
                out.writeShort(2);
                for (var member : invalid) MxcAssetPacket.writeModel(out, member.key(), member.identity());
            }, "noncanonical metadata control");
        }
        invalidMetadata(out -> {
            out.writeShort(1);
            MxcAssetPacket.writeModel(out, KEY, a.identity());
        }, "single member under multi-prefix type");
        invalidMetadata(out -> {
            out.writeShort(2);
            MxcAssetPacket.writeModel(out, KEY, a.identity());
            MxcAssetPacket.writeModel(out, legacy, b.identity());
        }, "legacy address in a later slot");
        invalidMetadata(out -> {
            out.writeShort(2);
            MxcAssetPacket.writeModel(out, KEY, a.identity());
            MxcAssetPacket.writeModel(out, b.key(), b.identity());
            out.setInt(out.writerIndex() - 4, 0);
        }, "empty second prefix");
        invalidMetadata(out -> {
            out.writeShort(2);
            MxcAssetPacket.writeModel(out, KEY, a.identity());
            MxcAssetPacket.writeModel(out, b.key(), b.identity());
            out.writeShort(0);
        }, "trailing chunk count on a metadata control");
        invalidMetadata(out -> {
            out.writeShort(2);
            MxcAssetPacket.writeModel(out, KEY, a.identity());
            MxcAssetPacket.writeModel(out, b.key(), b.identity());
            out.setLong(1, 0);
        }, "zero metadata id on the wire");
        invalidMetadata(out -> out.writeShort(0), "empty multi-prefix request");
        invalidMetadata(out -> out.writeShort(257), "oversized member count");
    }

    private static void invalidMetadata(Consumer<ByteBuf> body, String label) throws Exception {
        var clear = Unpooled.buffer();
        try {
            clear.writeByte(4).writeLong(9);
            body.accept(clear);
            byte[] data = new byte[clear.readableBytes()];
            clear.readBytes(data);
            var wire = Unpooled.wrappedBuffer(CHANNEL.encrypt(data));
            try {
                var request = new Request();
                request.fromBytes(wire);
                check(request.read(CHANNEL) == null, label);
            } finally {
                wire.release();
            }
        } finally {
            clear.release();
        }
    }

    private static Chunk chunk(String name, int size, int decoded) {
        byte[] hash = new byte[32];
        hash[2] = 18;
        return new Chunk(name, decoded == 0 ? "" : "zstd", 1234, size, decoded, 10, 3, hash);
    }

    private static void descriptors() {
        var compressed = chunk("blob-2", 73, 100);
        var raw = chunk("blob-1", 71, 0);
        var requested = new ArrayList<>(List.of(compressed, raw));
        var page = MxcAssetPacket.pages(() -> 1, KEY, IDENTITY, requested).get(0);
        requested.clear();
        check(page.chunks().equals(List.of(raw, compressed)) && page.prefixes().isEmpty(),
            "client retains full immutable descriptors without metadata slots");
        var control = roundTrip(new Request(page, CHANNEL), new Request()).read(CHANNEL);
        var decoded = control.page().chunks();
        check(control.page().identity().equals(IDENTITY) && control.page().key().equals(KEY), "bound identity");
        check(decoded.size() == 2 && MxcAssetPacket.matches(decoded.get(0), raw)
            && MxcAssetPacket.matches(decoded.get(1), compressed), "direct and compressed descriptors");
        check(decoded.get(0).offset() == 0 && decoded.get(0).flags() == 0 && decoded.get(0).alignmentShift() == 0,
            "no client file offset, flags or alignment on wire");
        check(!MxcAssetPacket.matches(decoded.get(0), null), "missing descriptor");
        check(!MxcAssetPacket.matches(decoded.get(0), chunk("blob-3", 71, 0)), "name mismatch");
        check(!MxcAssetPacket.matches(decoded.get(0), chunk("blob-1", 70, 0)), "stored size mismatch");
        check(!MxcAssetPacket.matches(decoded.get(1), chunk("blob-2", 73, 99)), "decoded size mismatch");
        check(!MxcAssetPacket.matches(decoded.get(0), new Chunk("blob-1", "", 0, 71, 0, 0, 0, new byte[32])),
            "digest mismatch");
        check(!MxcAssetPacket.matches(decoded.get(0), new Chunk("blob-1", "other", 0, 71, 0, 0, 0, raw.hash())),
            "encoding mismatch");
        var first = chunk("\uE000", 1, 0);
        var second = chunk("\uD83C\uDF00", 1, 0);
        check(MxcAssetPacket.pages(() -> 3, KEY, IDENTITY, List.of(second, first)).get(0).chunks()
            .equals(List.of(first, second)), "unsigned UTF-8 order");
    }

    /** AssetFileWriter.java:135-140 stores both dimensions in the original signed 32-bit field. */
    private static void packedDimensions() {
        var image = new Chunk("blob-image", "PNG", 1234, 100, (8192 << 16) | 1024, 0, 0, new byte[32]);
        var wide = new Chunk("blob-wide", "PNG", 4567, 100, (32768 << 16) | 1, 0, 0, new byte[32]);
        var pages = MxcAssetPacket.pages(() -> 7, KEY, IDENTITY, List.of(image, wide));
        check(pages.size() == 1, "packed dimensions do not count as expanded byte lengths");
        var decoded = roundTrip(new Request(pages.get(0), CHANNEL), new Request()).read(CHANNEL).page().chunks();
        check(decoded.size() == 2 && MxcAssetPacket.matches(decoded.get(0), image)
            && MxcAssetPacket.matches(decoded.get(1), wide), "packed dimensions retain both unsigned halves");
        var full = chunk("a", 1, MxcAssetPacket.MAX_DECODE_BYTES - image.size());
        var mixed = MxcAssetPacket.pages(() -> 8, KEY, IDENTITY, List.of(full, image, wide));
        check(mixed.size() == 2 && mixed.get(0).chunks().equals(List.of(full, image)),
            "stored image bytes share the expansion budget with zstd output");
    }

    /** ServerAssetTransfers.java:907-933,1403-1415,1469-1478. Only the server supplies the image layout. */
    private static void icons() {
        var image = new Chunk("blob-9", "PNG", 4321, 200, (32768 << 16) | 1024, 3, 5, new byte[32]);
        var icon = new Member(4, new Icon(KEY, IDENTITY, image));
        var preview = new Member(4, KEY);
        var cover = new Member(4, new PackCover("pack/", "f8".repeat(32), 12, "png"));
        var page = new PresentationPacket.Page(12, PresentationPacket.firstPage(List.of(cover, icon, preview)));
        check(page.members().equals(List.of(preview, icon, cover)), "distinct kinds share one numeric slot");
        check(icon.key().kind() == Kind.ICON && icon.limit() == image.size(), "icon exact size");
        reject(() -> new PresentationPacket.Page(12, List.of(icon, icon)), "duplicate icon slot");
        reject(() -> new PresentationPacket.Page(12, List.of(cover, icon)), "noncanonical icon order");
        reject(() -> new Member(preview.key(), KEY, icon.icon(), null), "mixed member identities");
        var wire = Unpooled.buffer();
        try {
            var incoming = new Serverbound();
            new Serverbound(page).toBytes(wire);
            incoming.fromBytes(wire);
            var members = incoming.page().members();
            check(!wire.isReadable() && members.get(0).equals(preview) && members.get(2).equals(cover),
                "mixed page keeps preview and cover");
            var decoded = members.get(1).icon();
            check(decoded.model().equals(KEY) && decoded.identity().equals(IDENTITY)
                && MxcAssetPacket.matches(decoded.chunk(), image), "icon identity and packed dimensions");
            check(decoded.chunk().offset() == 0 && decoded.chunk().flags() == 0 && decoded.chunk().alignmentShift() == 0,
                "icon omits physical file layout");

            wire.clear();
            int offset = PresentationPacket.MAX_BYTES - 1;
            var part = new PresentationPacket.Part(12, icon.key(), offset, true, Delivery.DATA, false, new byte[] { 9 });
            new Clientbound(part).toBytes(wire);
            var reply = new Clientbound();
            reply.fromBytes(wire);
            check(reply.part().key().equals(icon.key()) && reply.part().offset() == offset && reply.part().last()
                && reply.part().bytes()[0] == 9, "icon fragments can exceed the preview bound");
            reject(() -> new PresentationPacket.Part(12, icon.key(), offset, true, Delivery.DATA, false, new byte[2]),
                "icon fragment beyond stored bound");
            reject(() -> new PresentationPacket.Part(12, preview.key(), PreviewStore.MAX_BYTES, true, Delivery.DATA,
                false, new byte[1]), "preview retains its own bound");
            reject(() -> new PresentationPacket.Part(12, icon.key(), 0, true, Delivery.ABSENT, true, new byte[0]),
                "icon cannot request preview repair");
        } finally {
            wire.release();
        }
    }

    /** ClientAssetTransfer.java:807-862. Count only known sizes and charge the actual UTF-8 bytes. */
    private static void iconBounds() {
        int stored = PresentationPacket.MAX_BYTES;
        int decoded = PresentationPacket.MAX_DECODE_BYTES;
        var cover = new Member(0, new PackCover("pack/", "fa".repeat(32), 1, "png"));
        var fit = new Member(0, new Icon(KEY, IDENTITY, chunk("a", stored - 1, decoded - 1)));
        check(new PresentationPacket.Page(1, List.of(fit, cover)).members().size() == 2, "exact mixed icon budgets");
        for (var chunk : List.of(chunk("a", stored, 1), chunk("b", 1, decoded))) {
            var icon = new Member(0, new Icon(KEY, IDENTITY, chunk));
            check(PresentationPacket.firstPage(List.of(cover, icon)).equals(List.of(icon)), "mixed icon split");
            reject(() -> new PresentationPacket.Page(1, List.of(icon, cover)), "mixed icon page exceeds bounds");
        }
        for (var invalid : List.of(chunk("a", 0, 1), chunk("a", 1, 0), chunk("a", 1, -1), chunk("../x", 1, 1),
            chunk("a", stored + 1, 1), chunk("a", 1, decoded + 1),
            new Chunk("a", " PNG", 0, 1, 1, 0, 0, new byte[32]))) {
            reject(() -> new Icon(KEY, IDENTITY, invalid), "invalid icon descriptor");
        }
        reject(() -> new Icon(new PreviewKey("legacy", "l:" + "aa".repeat(16)), IDENTITY, fit.icon().chunk()),
            "legacy key cannot select an MXC icon");

        int fixed = 8 + 2 + 1 + 4 + 2 + KEY.model().length() + 2 + KEY.signature().length() + 2
            + IDENTITY.modelId().length() + 32 + 4 + 2 + 32 + 4 + 4 + 2 + 3;
        int room = 32767 - 1 - fixed;
        String name = "模".repeat(room / 3) + "x".repeat(room % 3);
        var exact = new Chunk(name, "PNG", 0, 1, 0, 0, 0, new byte[32]);
        var member = new Member(0, new Icon(KEY, IDENTITY, exact));
        var page = new PresentationPacket.Page(2, PresentationPacket.firstPage(List.of(member, cover)));
        var wire = Unpooled.buffer();
        try {
            new Serverbound(page).toBytes(wire);
            check(wire.readableBytes() + 1 == 32767, "full icon frame with Forge discriminator");
            var incoming = new Serverbound();
            incoming.fromBytes(wire.duplicate());
            check(page.equals(incoming.page()), "maximal icon request round trip");
            wire.setByte(wire.writerIndex() - 3, 0xff);
            incoming.fromBytes(wire.duplicate());
            check(incoming.page() == null, "malformed icon encoding rejected");
        } finally {
            wire.release();
        }
        reject(() -> new Icon(KEY, IDENTITY, new Chunk(name + "x", "PNG", 0, 1, 0, 0, 0, new byte[32])),
            "icon exceeds Forge payload by one byte");
    }

    private static void pages() {
        var chunks = new ArrayList<Chunk>();
        for (int i = 0; i < 257; i++) chunks.add(chunk("blob-" + i, 1024, 0));
        var ids = new AtomicLong(20);
        var pages = MxcAssetPacket.pages(ids::getAndIncrement, KEY, IDENTITY, chunks);
        check(pages.size() == 2 && pages.get(0).chunks().size() == 256 && pages.get(1).chunks().size() == 1,
            "member bound");
        for (int i = 0; i < pages.size(); i++) {
            var page = pages.get(i);
            check(page.id() == i + 20, "different id per page");
            var inbound = roundTrip(new Request(page, CHANNEL), new Request()).read(CHANNEL);
            check(inbound.page().chunks().size() == page.chunks().size(), "all members arrive");
        }

        int stored = MxcAssetPacket.MAX_BYTES;
        int decoded = MxcAssetPacket.MAX_DECODE_BYTES;
        var a = chunk("a", stored / 2, decoded / 2);
        var b = chunk("b", stored / 2, decoded / 2);
        check(MxcAssetPacket.pages(ids::getAndIncrement, KEY, IDENTITY, List.of(a, b)).size() == 1,
            "inclusive cumulative budgets");
        check(MxcAssetPacket.pages(ids::getAndIncrement, KEY, IDENTITY, List.of(a, chunk("b", stored / 2 + 1, 0)))
            .size() == 2, "cumulative stored bytes split");
        check(MxcAssetPacket.pages(ids::getAndIncrement, KEY, IDENTITY, List.of(a, chunk("b", 1, decoded / 2 + 1)))
            .size() == 2, "cumulative decoded bytes split");

        int header = 1 + 8 + 2 + KEY.model().length() + 2 + KEY.signature().length() + 2
            + IDENTITY.modelId().length() + 32 + 4 + 2;
        int descriptor = 2 + 32 + 4 + 4 + 2;
        int nameLimit = 32767 - 1 - OpenYsmAssetChannel.MAX_OVERHEAD - header - descriptor;
        var exact = chunk("a".repeat(nameLimit), 1, 0);
        var wide = MxcAssetPacket.pages(ids::getAndIncrement, KEY, IDENTITY, List.of(exact, b));
        check(wide.size() == 2, "encrypted frame bound");
        var wire = roundTrip(new Request(wide.get(0), CHANNEL), new Request());
        check(wire.framedBytes() <= 32767 && wire.read(CHANNEL).page().chunks().get(0).name().equals(exact.name()),
            "maximal custom payload including discriminator");
        reject(() -> MxcAssetPacket.pages(ids::getAndIncrement, KEY, IDENTITY, List.of(chunk(exact.name() + "z", 1, 0))),
            "single member cannot fit");
        reject(() -> MxcAssetPacket.pages(ids::getAndIncrement, KEY, IDENTITY, List.of(exact, exact)),
            "duplicates cannot cross pages");
    }

    private static void fragments() {
        var response = new Response(new Part(3, 255, 17, false, new byte[MxcAssetPacket.FRAGMENT_BYTES]), CHANNEL);
        check(response.framedBytes() <= MxcAssetPacket.FRAGMENT_BYTES + MxcAssetPacket.REPLY_OVERHEAD,
            "maximum reply envelope");
        var full = roundTrip(response, new Response()).read(CHANNEL);
        check(full.id() == 3 && full.slot() == 255 && !full.last() && full.offset() == 17
            && full.bytes().length == MxcAssetPacket.FRAGMENT_BYTES, "nonterminal member fragment");
        byte[] bytes = { 0, 1, 2, 3 };
        var end = new Response(new Part(4, 0, 1, true, bytes), CHANNEL);
        var terminal = roundTrip(end, new Response()).read(CHANNEL);
        check(terminal.last() && !terminal.failed() && Arrays.equals(bytes, terminal.bytes()), "terminal member");
        var failed = roundTrip(new Response(Part.failure(5), CHANNEL), new Response()).read(CHANNEL);
        check(failed.failed() && failed.last() && failed.id() == 5 && failed.bytes().length == 0, "page failure");
        check(roundTrip(end, new Request()).read(CHANNEL) == null, "reply cannot become a request");
        check(end.read(null) == null, "missing channel cannot admit a response");
    }

    private static void bounds() {
        reject(() -> new Identity("Tester", IDENTITY.containerId(), 1), "model id");
        reject(() -> new Identity(IDENTITY.modelId(), "f", 1), "container id");
        reject(() -> new Identity(IDENTITY.modelId(), IDENTITY.containerId(), 0), "empty prefix");
        reject(() -> new Identity(IDENTITY.modelId(), IDENTITY.containerId(), MxcAssetPacket.MAX_BYTES + 1),
            "large prefix");
        reject(() -> new Page(0, KEY, IDENTITY, List.of()), "zero transfer id");
        reject(() -> Request.cancel(0, CHANNEL), "zero cancellation id");
        reject(() -> new Page(1, new PreviewKey("other", "l:" + "a".repeat(32)), IDENTITY, List.of()),
            "legacy key cannot request a direct MXC asset");
        reject(() -> new Page(1, KEY, IDENTITY, List.of(chunk("b", 1, 0), chunk("a", 1, 0))), "unordered page");
        for (var invalid : List.of(chunk("../x", 1, 0), chunk("a ", 1, 0), chunk("a", 0, 1),
            chunk("a", 1, -1), chunk("a", MxcAssetPacket.MAX_BYTES + 1, 0),
            chunk("a", 1, MxcAssetPacket.MAX_DECODE_BYTES + 1))) {
            reject(() -> new Page(1, KEY, IDENTITY, List.of(invalid)), "invalid descriptor");
        }
        reject(() -> new Part(1, -1, 0, true, new byte[1]), "failure contains data");
        reject(() -> new Part(1, 256, 0, true, new byte[1]), "invalid slot");
        reject(() -> new Part(1, 0, 0, true, new byte[0]), "empty fragment");
        reject(() -> new Part(1, 0, Integer.MAX_VALUE, true, new byte[1]), "offset overflow");
        reject(() -> new Part(1, 0, 0, true, new byte[MxcAssetPacket.FRAGMENT_BYTES + 1]), "oversized fragment");
        var in = Unpooled.buffer();
        try {
            var request = new Request();
            request.fromBytes(in);
            check(request.read(CHANNEL) == null, "empty envelope");
            in.writeZero(32767);
            request.fromBytes(in);
            check(request.read(CHANNEL) == null, "oversized envelope");
            in.clear();
            new Request(new Page(1, KEY, IDENTITY, List.of()), CHANNEL).toBytes(in);
            in.writerIndex(in.writerIndex() - 1);
            request.fromBytes(in);
            check(request.read(CHANNEL) == null, "truncated envelope");
        } finally {
            in.release();
        }
    }

    private static <T extends MxcAssetPacket> T roundTrip(MxcAssetPacket outgoing, T incoming) {
        var buffer = Unpooled.buffer();
        try {
            outgoing.toBytes(buffer);
            check(buffer.readableBytes() + 1 == outgoing.framedBytes(), "exact dispatcher byte count");
            incoming.fromBytes(buffer);
            check(!buffer.isReadable(), "complete envelope consumed");
            return incoming;
        } finally {
            buffer.release();
        }
    }

    private static void reject(Runnable test, String label) {
        try {
            test.run();
            throw new AssertionError("Expected rejection of " + label);
        } catch (IllegalArgumentException expected) {
            passed++;
        }
    }

    private static void check(boolean passedCheck, String label) {
        if (!passedCheck) throw new AssertionError(label);
        passed++;
    }
}
