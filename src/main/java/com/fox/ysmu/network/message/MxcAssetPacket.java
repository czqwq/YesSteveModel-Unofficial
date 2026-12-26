package com.fox.ysmu.network.message;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import com.fox.ysmu.client.sync.ClientMxcTransfers;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelPath;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.sync.OpenYsmAssetChannel;
import com.fox.ysmu.network.sync.ServerMxcTransfers;
import com.fox.ysmu.util.DeferredWork;
import com.google.common.base.Utf8;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * ClientAssetTransfer.java:75-88,148-185,917-979. The 1.7 OpenYSM index names each model by its catalog
 * key as well as its MXC identity. A single prefix uses the original zero-chunk request. Larger metadata
 * pages carry one exact identity per reply slot. The C2S payload includes FML and OpenYSM framing.
 */
public abstract class MxcAssetPacket implements IMessage {

    public static final int MAX_MEMBERS = 256;
    public static final int MAX_METADATA_MEMBERS = 16_384;
    public static final int MAX_RECORDS = 16_384;
    public static final int MAX_BYTES = 128 * 1024 * 1024;
    public static final int MAX_DECODE_BYTES = 512 * 1024 * 1024;
    public static final int FRAGMENT_BYTES = 64 * 1024;
    private static final int REQUEST = 1;
    private static final int CANCEL = 2;
    private static final int RESPONSE = 3;
    private static final int METADATA = 4;
    private static final int REQUEST_LIMIT = 32767 - 1;
    private static final int REQUEST_BODY = REQUEST_LIMIT - OpenYsmAssetChannel.MAX_OVERHEAD;
    private static final int PART_HEADER = 1 + 8 + 2 + 4 + 1;
    public static final int REPLY_OVERHEAD = 1 + OpenYsmAssetChannel.MAX_OVERHEAD + PART_HEADER;
    private static final int RESPONSE_LIMIT = REPLY_OVERHEAD - 1 + FRAGMENT_BYTES;
    private static final Pattern DIGEST = Pattern.compile("[0-9a-f]{64}");
    // Java 9+ unsigned comparison and immutable list snapshots are supplied by JVM Downgrader on JRE 8.
    private static final Comparator<String> UTF8_ORDER = (left, right) -> Arrays
        .compareUnsigned(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));

    public record Identity(String modelId, String containerId, int prefixLength) {

        public Identity {
            ModelId.parse(modelId);
            if (containerId == null || !DIGEST.matcher(containerId)
                .matches() || prefixLength <= 0 || prefixLength > MAX_BYTES)
                throw new IllegalArgumentException("Invalid MXC identity");
        }
    }

    /** ServerAssetTransfers.java:177-198. The 1.7 catalog binds each container to an OpenYSM key. */
    public record Prefix(PreviewKey key, Identity identity) {

        public Prefix {
            requireModel(key, identity);
        }
    }

    /** RemoteModelStore.java:177-226. Packet 03 and later requests share one exact, bounded identity. */
    public static void writeIdentity(ByteBuf out, Identity identity) {
        PreviewPacket.putString(out, identity.modelId);
        out.writeBytes(
            HexFormat.of()
                .parseHex(identity.containerId))
            .writeInt(identity.prefixLength);
    }

    public static Identity readIdentity(ByteBuf in) {
        String model = readString(in, ModelId.MAX_LENGTH);
        byte[] hash = new byte[32];
        in.readBytes(hash);
        return new Identity(
            model,
            HexFormat.of()
                .formatHex(hash),
            in.readInt());
    }

    private static String readString(ByteBuf in, int limit) {
        int length = in.readUnsignedShort();
        if (length > limit || length > in.readableBytes()) throw new IllegalArgumentException("Invalid MXC string");
        try {
            // Empty encodings represent direct chunks. Never normalize malformed UTF-8 to a replacement character.
            String value = StandardCharsets.UTF_8.newDecoder()
                .decode(in.nioBuffer(in.readerIndex(), length))
                .toString();
            in.skipBytes(length);
            return value;
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("Invalid MXC text", invalid);
        }
    }

    private static int size(String text) {
        // StorageWire.java:218-223. Count UTF-8 directly during page selection without allocating encoded copies.
        return 2 + Utf8.encodedLength(text);
    }

    private static void requireModel(PreviewKey key, Identity identity) {
        if (key == null || !key.signature()
            .startsWith("o:") || identity == null)
            throw new IllegalArgumentException("Missing OpenYSM catalog identity");
    }

    static int modelSize(PreviewKey key, Identity identity) {
        requireModel(key, identity);
        return size(key.model()) + size(key.signature()) + size(identity.modelId) + 32 + 4;
    }

    static void writeModel(ByteBuf out, PreviewKey key, Identity identity) {
        PreviewPacket.putString(out, key.model());
        PreviewPacket.putString(out, key.signature());
        writeIdentity(out, identity);
    }

    static PreviewKey readKey(ByteBuf in) {
        return new PreviewKey(readString(in, PreviewKey.MAX_NAME_BYTES), readString(in, 40));
    }

    /** ServerAssetTransfers.java:1328-1339,1403-1415,1437-1446. Icon and ordinary requests share five fields. */
    static int descriptorSize(Chunk chunk) {
        if (chunk == null || chunk.name() == null
            || chunk.name()
                .isBlank()
            || !chunk.name()
                .equals(
                    chunk.name()
                        .trim())
            || chunk.encoding() == null
            || chunk.size() <= 0
            || MxcContainer.logicalSize(chunk) < 0) throw new IllegalArgumentException("Invalid MXC descriptor");
        new ModelPath(chunk.name());
        return size(chunk.name()) + 32 + 4 + 4 + size(chunk.encoding());
    }

    static void writeChunk(ByteBuf out, Chunk chunk) {
        PreviewPacket.putString(out, chunk.name());
        out.writeBytes(chunk.hash())
            .writeInt(chunk.size())
            .writeInt(chunk.decoded());
        PreviewPacket.putString(out, chunk.encoding());
    }

    static Chunk readChunk(ByteBuf in) {
        String name = readString(in, REQUEST_LIMIT);
        byte[] hash = new byte[32];
        in.readBytes(hash);
        int size = in.readInt();
        int decoded = in.readInt();
        String encoding = readString(in, REQUEST_LIMIT);
        // ClientAssetTransfer.java:972-979 deliberately carries no physical layout.
        return new Chunk(name, encoding, 0, size, decoded, 0, 0, hash);
    }

    /** ServerAssetTransfers.java:158-233,1292-1349,1353-1401. Validate aggregate bounds on both peers. */
    private static final class Budget {

        private int frame = REQUEST_BODY - (1 + 8 + 2);
        private int stored = MAX_BYTES;
        private int decoded = MAX_DECODE_BYTES;
        private int remaining = MAX_MEMBERS;

        Budget() {}

        Budget(PreviewKey key, Identity identity) {
            frame -= modelSize(key, identity);
            if (frame < 0) throw new IllegalArgumentException("Oversized MXC identity");
        }

        boolean add(Prefix prefix) {
            return add(modelSize(prefix.key, prefix.identity), prefix.identity.prefixLength, 0);
        }

        boolean add(Chunk chunk) {
            int length = descriptorSize(chunk);
            // AssetFileWriter.java:87-93,122-140 and ChunkImageSource.java:163-172 pack image dimensions
            // in decodeSize. Keep that field intact on the wire. The 1.7 whole-model reader budgets the
            // bytes it actually materializes, expanding only zstd before publishing the stored images.
            return add(length, chunk.size(), MxcContainer.logicalSize(chunk));
        }

        private boolean add(int length, int bytes, int logicalSize) {
            if (remaining == 0 || length > frame || bytes > stored || logicalSize > decoded) return false;
            frame -= length;
            stored -= bytes;
            decoded -= logicalSize;
            remaining--;
            return true;
        }
    }

    /**
     * ClientAssetTransfer.java:325-378 and ServerAssetTransfers.java:1223-1247,1292-1314. One nonzero id
     * names one request type. The 1.7 slot order is the strictly ordered list of container ids or chunk names.
     */
    public record Page(long id, PreviewKey key, Identity identity, List<Chunk> chunks, List<Prefix> prefixes) {

        public Page(long id, PreviewKey key, Identity identity, List<Chunk> chunks) {
            this(
                id,
                key,
                identity,
                chunks,
                chunks != null && chunks.isEmpty() ? List.of(new Prefix(key, identity)) : List.of());
        }

        public Page {
            if (id == 0 || chunks == null
                || prefixes == null
                || chunks.isEmpty() == prefixes.isEmpty()
                || chunks.size() > MAX_MEMBERS
                || prefixes.size() > MAX_MEMBERS) throw new IllegalArgumentException("Invalid MXC page");
            chunks = List.copyOf(chunks);
            prefixes = List.copyOf(prefixes);
            if (prefixes.isEmpty()) {
                var budget = new Budget(key, identity);
                String previous = null;
                for (var chunk : chunks) {
                    if (!budget.add(chunk) || previous != null && UTF8_ORDER.compare(previous, chunk.name()) >= 0)
                        throw new IllegalArgumentException("Oversized or noncanonical MXC page");
                    previous = chunk.name();
                }
            } else {
                var first = prefixes.get(0);
                if (!first.key.equals(key) || !first.identity.equals(identity))
                    throw new IllegalArgumentException("Mismatched MXC metadata address");
                var budget = new Budget();
                String previous = null;
                for (var prefix : prefixes) {
                    String container = prefix.identity.containerId;
                    if (!budget.add(prefix) || previous != null && previous.compareTo(container) >= 0)
                        throw new IllegalArgumentException("Oversized or noncanonical MXC metadata page");
                    previous = container;
                }
            }
        }

        /** ClientAssetTransfer.java:931-944 allocates the real transfer id immediately before each send. */
        public Page withId(long next) {
            return new Page(next, key, identity, chunks, prefixes);
        }
    }

    private static Page metadataPage(long id, List<Prefix> members) {
        var first = members.get(0);
        return new Page(id, first.key, first.identity, List.of(), members);
    }

    /**
     * ClientAssetTransfer.java:75-81,148-160,764-779,917-969. Sort and reject duplicates across the action.
     * The fixed 1.7 widths give the largest fitting slice in one pass, also bounded by its 256 reply slots.
     */
    public static List<Page> metadataPages(LongSupplier ids, List<Prefix> prefixes) {
        if (ids == null || prefixes == null || prefixes.isEmpty() || prefixes.size() > MAX_METADATA_MEMBERS)
            throw new IllegalArgumentException("Invalid MXC metadata action");
        var ordered = new ArrayList<>(prefixes);
        if (ordered.contains(null)) throw new IllegalArgumentException("Missing MXC prefix");
        // Hash256.java:61-73,95-104. Lowercase, fixed-width hexadecimal order matches unsigned container bytes.
        ordered.sort(Comparator.comparing(prefix -> prefix.identity.containerId));
        for (int i = 1; i < ordered.size(); i++) {
            if (ordered.get(i - 1).identity.containerId.equals(ordered.get(i).identity.containerId))
                throw new IllegalArgumentException("Duplicate MXC container");
        }
        var result = new ArrayList<Page>();
        int start = 0;
        while (start < ordered.size()) {
            var budget = new Budget();
            int end = start;
            while (end < ordered.size() && budget.add(ordered.get(end))) end++;
            if (end == start) throw new IllegalArgumentException("MXC prefix cannot fit one request");
            result.add(metadataPage(ids.getAsLong(), ordered.subList(start, end)));
            start = end;
        }
        return List.copyOf(result);
    }

    /**
     * ClientAssetTransfer.java:779-805,917-964. Form bounded actions and take their largest fitting
     * request prefixes. Fixed widths let 1.7 compute the encrypted worst case without trial encryption.
     */
    public static List<Page> pages(LongSupplier ids, PreviewKey key, Identity identity, List<Chunk> chunks) {
        var ordered = new ArrayList<>(chunks);
        ordered.sort(Comparator.comparing(Chunk::name, UTF8_ORDER));
        var result = new ArrayList<Page>();
        var budget = new Budget(key, identity);
        int start = 0;
        for (int i = 0; i < ordered.size(); i++) {
            var chunk = ordered.get(i);
            if (i > 0 && ordered.get(i - 1)
                .name()
                .equals(chunk.name())) throw new IllegalArgumentException("Duplicate MXC chunk");
            if (budget.add(chunk)) continue;
            if (i == start) throw new IllegalArgumentException("MXC chunk cannot fit one request");
            result.add(new Page(ids.getAsLong(), key, identity, ordered.subList(start, i)));
            budget = new Budget(key, identity);
            if (!budget.add(chunk)) throw new IllegalArgumentException("MXC chunk cannot fit one request");
            start = i;
        }
        result.add(new Page(ids.getAsLong(), key, identity, ordered.subList(start, ordered.size())));
        return List.copyOf(result);
    }

    /** ServerAssetTransfers.java:1463-1467. Offsets, flags and alignment stay in the server's own table. */
    public static boolean matches(Chunk request, Chunk actual) {
        return actual != null && request.name()
            .equals(actual.name())
            && request.size() == actual.size()
            && request.decoded() == actual.decoded()
            && request.encoding()
                .equals(actual.encoding())
            && Arrays.equals(request.hash(), actual.hash());
    }

    /** ClientAssetTransfer.java:327-390. Slots address the page's ordered metadata prefixes or chunks. */
    public record Part(long id, int slot, int offset, boolean last, byte[] bytes) {

        public Part {
            if (id == 0 || bytes == null
                || slot < -1
                || slot >= MAX_MEMBERS
                || (slot == -1 ? !last || offset != 0 || bytes.length != 0
                    : bytes.length == 0 || bytes.length > FRAGMENT_BYTES
                        || offset < 0
                        || offset > MAX_BYTES - bytes.length))
                throw new IllegalArgumentException("Invalid MXC fragment");
        }

        public boolean failed() {
            return slot == -1;
        }

        public static Part failure(long id) {
            return new Part(id, -1, 0, true, new byte[0]);
        }
    }

    private final int limit;
    private byte[] encrypted;

    private MxcAssetPacket(int limit) {
        this.limit = limit;
    }

    private MxcAssetPacket(int limit, OpenYsmAssetChannel channel, Consumer<ByteBuf> writer) {
        this(limit);
        var out = Unpooled.buffer();
        try {
            writer.accept(out);
            if (out.readableBytes() > limit - OpenYsmAssetChannel.MAX_OVERHEAD)
                throw new IllegalArgumentException("Oversized MXC payload");
            byte[] data = new byte[out.readableBytes()];
            out.readBytes(data);
            encrypted = channel.encrypt(data);
            if (encrypted.length == 0 || encrypted.length > limit)
                throw new IllegalArgumentException("Oversized MXC packet");
        } catch (Exception failure) {
            throw new IllegalArgumentException("Cannot encode MXC packet", failure);
        } finally {
            out.release();
        }
    }

    /** Count the actual envelope and Forge discriminator when charging the shared dispatcher. */
    public final int framedBytes() {
        return 1 + encrypted.length;
    }

    @Override
    public final void toBytes(ByteBuf out) {
        out.writeBytes(encrypted);
    }

    @Override
    public final void fromBytes(ByteBuf in) {
        encrypted = null;
        if (!in.isReadable() || in.readableBytes() > limit) return;
        encrypted = new byte[in.readableBytes()];
        in.readBytes(encrypted);
    }

    final <T> T decode(OpenYsmAssetChannel channel, Function<ByteBuf, T> reader) {
        if (channel == null || encrypted == null) return null;
        try {
            byte[] payload = channel.decrypt(encrypted);
            if (payload.length > limit - OpenYsmAssetChannel.MAX_OVERHEAD) return null;
            var in = Unpooled.wrappedBuffer(payload);
            try {
                T value = reader.apply(in);
                return in.isReadable() ? null : value;
            } finally {
                in.release();
            }
        } catch (Exception invalid) {
            // Invalid, stale or truncated input never enters the game-thread queue.
            return null;
        }
    }

    record Control(long id, Page page) {}

    public static final class Request extends MxcAssetPacket {

        public Request() {
            super(REQUEST_LIMIT);
        }

        public Request(Page page, OpenYsmAssetChannel channel) {
            super(REQUEST_LIMIT, channel, out -> write(out, page));
        }

        private Request(long id, OpenYsmAssetChannel channel) {
            super(
                REQUEST_LIMIT,
                channel,
                out -> out.writeByte(CANCEL)
                    .writeLong(id));
        }

        /** ClientAssetTransfer.java:722-736. A cancelled action releases its currently admitted child. */
        public static Request cancel(long id, OpenYsmAssetChannel channel) {
            if (id == 0) throw new IllegalArgumentException("Invalid MXC cancellation");
            return new Request(id, channel);
        }

        private static void write(ByteBuf out, Page page) {
            if (page.prefixes.size() > 1) {
                out.writeByte(METADATA)
                    .writeLong(page.id)
                    .writeShort(page.prefixes.size());
                for (var prefix : page.prefixes) writeModel(out, prefix.key, prefix.identity);
                return;
            }
            out.writeByte(REQUEST)
                .writeLong(page.id);
            writeModel(out, page.key, page.identity);
            out.writeShort(page.chunks.size());
            for (var chunk : page.chunks) writeChunk(out, chunk);
        }

        Control read(OpenYsmAssetChannel channel) {
            return decode(channel, in -> {
                int type = in.readUnsignedByte();
                long id = in.readLong();
                if (id == 0) return null;
                if (type == CANCEL) return new Control(id, null);
                if (type == METADATA) {
                    int count = in.readUnsignedShort();
                    if (count < 2 || count > MAX_MEMBERS) return null;
                    var prefixes = new ArrayList<Prefix>(count);
                    for (int i = 0; i < count; i++) prefixes.add(new Prefix(readKey(in), readIdentity(in)));
                    return new Control(id, metadataPage(id, prefixes));
                }
                if (type != REQUEST) return null;
                var key = readKey(in);
                var identity = readIdentity(in);
                int count = in.readUnsignedShort();
                if (count > MAX_MEMBERS) return null;
                var chunks = new ArrayList<Chunk>(count);
                for (int i = 0; i < count; i++) chunks.add(readChunk(in));
                return new Control(id, new Page(id, key, identity, chunks));
            });
        }

        public static final class Handler implements IMessageHandler<Request, IMessage> {

            @Override
            public IMessage onMessage(Request message, MessageContext context) {
                var handler = context.getServerHandler();
                var channel = ModelSession.assetChannel(handler.playerEntity);
                var control = message.read(channel);
                if (control != null) DeferredWork.server(() -> {
                    if (control.page == null) ServerMxcTransfers.cancel(handler, channel, control.id);
                    else ServerMxcTransfers.receive(handler, channel, control.page);
                });
                return null;
            }
        }
    }

    public static final class Response extends MxcAssetPacket {

        public Response() {
            super(RESPONSE_LIMIT);
        }

        public Response(Part part, OpenYsmAssetChannel channel) {
            super(
                RESPONSE_LIMIT,
                channel,
                out -> out.writeByte(RESPONSE)
                    .writeLong(part.id)
                    .writeShort(part.slot)
                    .writeInt(part.offset)
                    .writeBoolean(part.last)
                    .writeBytes(part.bytes));
        }

        Part read(OpenYsmAssetChannel channel) {
            return decode(channel, in -> {
                if (in.readUnsignedByte() != RESPONSE) return null;
                long id = in.readLong();
                int slot = in.readShort();
                int offset = in.readInt();
                int flags = in.readUnsignedByte();
                if (flags > 1 || in.readableBytes() > FRAGMENT_BYTES) return null;
                byte[] bytes = new byte[in.readableBytes()];
                in.readBytes(bytes);
                return new Part(id, slot, offset, flags == 1, bytes);
            });
        }

        public static final class Handler implements IMessageHandler<Response, IMessage> {

            @Override
            public IMessage onMessage(Response message, MessageContext context) {
                var connection = context.getClientHandler()
                    .getNetworkManager();
                var channel = ClientMxcTransfers.channel(connection);
                var part = message.read(channel);
                if (part != null) ClientMxcTransfers.receive(connection, channel, part);
                return null;
            }
        }
    }
}
