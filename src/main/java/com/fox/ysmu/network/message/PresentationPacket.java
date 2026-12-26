package com.fox.ysmu.network.message;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

import com.fox.ysmu.client.preview.ClientPreviews;
import com.fox.ysmu.model.ServerPreviews;
import com.fox.ysmu.model.preview.PackCover;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.util.DeferredWork;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * RemotePresentationFetcher.java:14-47 and ClientAssetTransfer.java:807-837,917-961.
 * One ordered page per request. The 1.7 channel adds a one-byte discriminator to each message.
 */
public final class PresentationPacket {

    public static final int MAX_MEMBERS = 256;
    public static final int MAX_BYTES = 128 * 1024 * 1024;
    public static final int MAX_DECODE_BYTES = 256 * 1024 * 1024;
    public static final int MAX_RECORDS = 16_384;
    public static final int REPLY_OVERHEAD = 1 + 8 + 1 + 4 + 4 + 1 + 1;
    private static final int REQUEST_LIMIT = 32767 - 1;
    private static final int HEADER = 8 + 2;
    private static final int MEMBER_HEADER = 1 + 4;

    private PresentationPacket() {}

    public enum Kind {
        PREVIEW,
        ICON,
        PACK_COVER
    }

    public enum Delivery {
        DATA,
        ABSENT,
        UNAVAILABLE
    }

    public record Key(Kind kind, int slot) {

        public Key {
            if (kind == null || slot < 0) throw new IllegalArgumentException("Invalid presentation slot");
        }
    }

    /**
     * ServerAssetTransfers.java:887-933,1403-1415,1469-1478. The 1.7 catalog key selects a published model.
     * Its MXC identity and exact descriptor identify the image. Only the server knows its physical layout.
     */
    public record Icon(PreviewKey model, Identity identity, Chunk chunk) {

        public Icon {
            int length = MxcAssetPacket.modelSize(model, identity) + MxcAssetPacket.descriptorSize(chunk);
            if (length > REQUEST_LIMIT - HEADER - MEMBER_HEADER || chunk.size() > MAX_BYTES
                || MxcContainer.logicalSize(chunk) > MAX_DECODE_BYTES
                || chunk.encoding()
                    .isBlank()
                || !chunk.encoding()
                    .equals(
                        chunk.encoding()
                            .trim()))
                throw new IllegalArgumentException("Invalid presentation icon");
        }
    }

    public record Member(Key key, PreviewKey preview, Icon icon, PackCover cover) {

        private static final Comparator<Key> ORDER = Comparator.comparing(Key::kind)
            .thenComparingInt(Key::slot);

        public Member {
            if (key == null || (key.kind == Kind.PREVIEW) != (preview != null)
                || (key.kind == Kind.ICON) != (icon != null)
                || (key.kind == Kind.PACK_COVER) != (cover != null))
                throw new IllegalArgumentException("Invalid presentation member");
        }

        public Member(Key key, PreviewKey preview, PackCover cover) {
            this(key, preview, null, cover);
        }

        public Member(int slot, PreviewKey preview) {
            this(new Key(Kind.PREVIEW, slot), preview, null, null);
        }

        public Member(int slot, Icon icon) {
            this(new Key(Kind.ICON, slot), null, icon, null);
        }

        public Member(int slot, PackCover cover) {
            this(new Key(Kind.PACK_COVER, slot), null, null, cover);
        }

        public int limit() {
            if (icon != null) return icon.chunk.size();
            return preview == null ? cover.size() : PreviewStore.MAX_BYTES;
        }

        // ClientAssetTransfer.java:849-862. AssetFileWriter.java:135-140 packs image dimensions into
        // decodeSize. As in the 1.7 model reader, only zstd expands before publication to the image decoder.
        private int decodedSize() {
            if (icon != null) return MxcContainer.logicalSize(icon.chunk);
            return cover == null ? 0 : cover.size();
        }

        private int encodedSize() {
            if (icon != null) return MEMBER_HEADER + MxcAssetPacket.modelSize(icon.model, icon.identity)
                + MxcAssetPacket.descriptorSize(icon.chunk);
            return MEMBER_HEADER + (preview != null ? size(preview.model()) + size(preview.signature())
                : size(cover.hierarchy()) + 32 + 4 + size(cover.format()));
        }

        private void write(ByteBuf out) {
            out.writeByte(key.kind.ordinal())
                .writeInt(key.slot);
            if (preview != null) {
                PreviewPacket.putString(out, preview.model());
                PreviewPacket.putString(out, preview.signature());
            } else if (icon != null) {
                MxcAssetPacket.writeModel(out, icon.model, icon.identity);
                MxcAssetPacket.writeChunk(out, icon.chunk);
            } else {
                PreviewPacket.putString(out, cover.hierarchy());
                out.writeBytes(
                    HexFormat.of()
                        .parseHex(cover.hash()))
                    .writeInt(cover.size());
                PreviewPacket.putString(out, cover.format());
            }
        }

        private static int size(String text) {
            return 2 + text.getBytes(StandardCharsets.UTF_8).length;
        }

        private static Member read(ByteBuf in) {
            Kind kind = KINDS[in.readUnsignedByte()];
            int slot = in.readInt();
            if (kind == Kind.ICON) return new Member(
                slot,
                new Icon(MxcAssetPacket.readKey(in), MxcAssetPacket.readIdentity(in), MxcAssetPacket.readChunk(in)));
            String name = PreviewPacket.string(in, PreviewKey.MAX_NAME_BYTES);
            if (kind == Kind.PREVIEW) return new Member(slot, new PreviewKey(name, PreviewPacket.string(in, 40)));
            byte[] digest = new byte[32];
            in.readBytes(digest);
            return new Member(
                slot,
                new PackCover(
                    name,
                    HexFormat.of()
                        .formatHex(digest),
                    in.readInt(),
                    PreviewPacket.string(in, 3)));
        }
    }

    /** ClientAssetTransfer.java:807-838 and ServerAssetTransfers.java:1353-1388 apply the same three bounds. */
    private static final class Budget {

        private int frame = REQUEST_LIMIT - HEADER;
        private int stored = MAX_BYTES;
        private int decoded = MAX_DECODE_BYTES;

        boolean add(Member member) {
            int size = member.encodedSize();
            // Preview size is known only when its reply arrives.
            int bytes = member.preview == null ? member.limit() : 0;
            int expanded = member.decodedSize();
            if (size > frame || bytes > stored || expanded > decoded) return false;
            frame -= size;
            stored -= bytes;
            decoded -= expanded;
            return true;
        }
    }

    /** Fixed widths in the 1.7 codec let us compute the same maximal prefix in a single pass. */
    public static List<Member> firstPage(List<Member> candidates) {
        var ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator.comparing(Member::key, Member.ORDER));
        int end = 0;
        var budget = new Budget();
        for (var member : ordered) {
            if (end == MAX_MEMBERS || !budget.add(member)) break;
            end++;
        }
        if (end == 0) throw new IllegalArgumentException("Presentation member cannot fit a frame");
        return List.copyOf(ordered.subList(0, end));
    }

    public record Page(long id, List<Member> members) {

        public Page {
            if (id <= 0 || members.isEmpty() || members.size() > MAX_MEMBERS)
                throw new IllegalArgumentException("Invalid presentation request");
            members = List.copyOf(members);
            Key previous = null;
            var budget = new Budget();
            for (var member : members) {
                if (previous != null && Member.ORDER.compare(previous, member.key) >= 0)
                    throw new IllegalArgumentException("Presentation slots must be unique and ordered");
                previous = member.key;
                if (!budget.add(member)) throw new IllegalArgumentException("Presentation page exceeds its budget");
            }
        }
    }

    // The last bit carries the server's repair permission on ABSENT for 1.7's client-side tooltip.
    public record Part(long id, Key key, int offset, boolean last, Delivery delivery, boolean repair, byte[] bytes) {

        public Part {
            int limit = key != null && key.kind == Kind.ICON ? MAX_BYTES : PreviewStore.MAX_BYTES;
            if (id <= 0 || key == null
                || offset < 0
                || delivery == null
                || bytes == null
                || bytes.length > PreviewPacket.FRAGMENT_BYTES
                || repair && delivery != Delivery.ABSENT
                || (delivery == Delivery.DATA ? bytes.length == 0 || offset > limit - bytes.length
                    : bytes.length != 0 || !last
                        || offset != 0
                        || (key.kind == Kind.PREVIEW) != (delivery == Delivery.ABSENT)))
                throw new IllegalArgumentException("Invalid presentation fragment");
        }
    }

    private static final Kind[] KINDS = Kind.values();
    private static final Delivery[] DELIVERIES = Delivery.values();

    public static final class Serverbound implements IMessage {

        private Page page;

        public Serverbound() {}

        public Serverbound(Page page) {
            this.page = page;
        }

        public Page page() {
            return page;
        }

        @Override
        public void toBytes(ByteBuf out) {
            out.writeLong(page.id)
                .writeShort(page.members.size());
            for (var member : page.members) member.write(out);
        }

        @Override
        public void fromBytes(ByteBuf in) {
            page = null;
            if (in.readableBytes() > REQUEST_LIMIT) return;
            try {
                long id = in.readLong();
                int count = in.readUnsignedShort();
                if (count == 0 || count > MAX_MEMBERS) return;
                List<Member> members = new ArrayList<>(count);
                for (int i = 0; i < count; i++) members.add(Member.read(in));
                if (!in.isReadable()) page = new Page(id, members);
            } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
                // Invalid requests are never scheduled on the server thread.
            }
        }
    }

    public static final class Clientbound implements IMessage {

        private Part part;

        public Clientbound() {}

        public Clientbound(Part part) {
            this.part = part;
        }

        public Part part() {
            return part;
        }

        @Override
        public void toBytes(ByteBuf out) {
            out.writeLong(part.id)
                .writeByte(part.key.kind.ordinal())
                .writeInt(part.key.slot)
                .writeInt(part.offset)
                .writeByte(part.delivery.ordinal())
                .writeByte((part.last ? 1 : 0) | (part.repair ? 2 : 0))
                .writeBytes(part.bytes);
        }

        @Override
        public void fromBytes(ByteBuf in) {
            part = null;
            try {
                long id = in.readLong();
                var key = new Key(KINDS[in.readUnsignedByte()], in.readInt());
                int offset = in.readInt();
                Delivery delivery = DELIVERIES[in.readUnsignedByte()];
                int flags = in.readUnsignedByte();
                if (flags > 3 || in.readableBytes() > PreviewPacket.FRAGMENT_BYTES) return;
                byte[] bytes = new byte[in.readableBytes()];
                in.readBytes(bytes);
                part = new Part(id, key, offset, (flags & 1) != 0, delivery, (flags & 2) != 0, bytes);
            } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
                // Ignore invalid deliveries before scheduling client work.
            }
        }
    }

    public static final class ServerboundHandler implements IMessageHandler<Serverbound, IMessage> {

        @Override
        public IMessage onMessage(Serverbound message, MessageContext context) {
            var handler = context.getServerHandler();
            if (message.page != null) DeferredWork.server(() -> ServerPreviews.receive(handler, message.page));
            return null;
        }
    }

    public static final class ClientboundHandler implements IMessageHandler<Clientbound, IMessage> {

        @Override
        public IMessage onMessage(Clientbound message, MessageContext context) {
            var connection = context.getClientHandler()
                .getNetworkManager();
            if (message.part != null)
                DeferredWork.client(() -> ClientPreviews.INSTANCE.receive(connection, message.part));
            return null;
        }
    }
}
