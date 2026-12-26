package com.fox.ysmu.network.message;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import net.minecraft.network.NetworkManager;

import com.fox.ysmu.client.preview.ClientPreviews;
import com.fox.ysmu.model.ServerPreviews;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.util.DeferredWork;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * ProtocolMessages.java:96-124,158-168, ServerAssetTransfers.java:385-445,613-655. The port multiplexes the
 * preview controls on one discriminator per direction. Client-to-server custom payloads must fit 32 KiB.
 */
public abstract class PreviewPacket implements IMessage {

    public static final int FRAGMENT_BYTES = 24 * 1024;
    public static final int MAX_MEMBERS = 16_384;
    private static final byte[] EMPTY = new byte[0];

    public enum Kind {

        QUERY(false, false),
        OFFER(false, true),
        UPLOAD(false, false),
        REQUEST(false, true),
        CANCEL(false, false),
        START(true, false),
        MISSING(true, true),
        END(true, false),
        ADMITTED(true, false),
        RESULT(true, false),
        AVAILABLE(true, true),
        IMAGE(true, false),
        ABSENT(true, false),
        MAIN_REQUEST(false, true),
        MAIN(true, false);

        final boolean clientbound;
        final boolean keyed;

        Kind(boolean clientbound, boolean keyed) {
            this.clientbound = clientbound;
            this.keyed = keyed;
        }
    }

    public enum Status {
        OK,
        COMMITTED,
        ALREADY_AVAILABLE,
        STALE,
        NOT_FOUND,
        UNAUTHORIZED,
        BUSY,
        UNAVAILABLE,
        INVALID_REQUEST
    }

    public record Frame(Kind kind, long id, PreviewKey key, Status status, int total, int offset, byte[] bytes) {

        public Frame {
            boolean notice = kind == Kind.START || kind == Kind.AVAILABLE;
            boolean fragment = kind == Kind.UPLOAD || kind == Kind.IMAGE || kind == Kind.MAIN;
            boolean sized = fragment || kind == Kind.OFFER;
            if ((notice ? id != 0 : id <= 0) || kind.keyed != (key != null)
                || (sized ? total <= 0 || total > PreviewStore.MAX_BYTES : total != 0)
                || (fragment
                    ? bytes.length == 0 || bytes.length > FRAGMENT_BYTES || offset < 0 || offset > total - bytes.length
                    : offset != 0 || bytes.length != 0)
                || (status != Status.OK && kind != Kind.RESULT
                    && kind != Kind.MISSING
                    && kind != Kind.END
                    && !(kind == Kind.ABSENT && status == Status.UNAUTHORIZED))) {
                throw new IllegalArgumentException("Invalid preview frame");
            }
        }

        public Frame(Kind kind, long id, PreviewKey key, Status status) {
            this(kind, id, key, status, 0, 0, EMPTY);
        }

        public Frame(Kind kind, long id) {
            this(kind, id, null, Status.OK);
        }

        public static Frame offer(long id, PreviewKey key, int length) {
            return new Frame(Kind.OFFER, id, key, Status.OK, length, 0, EMPTY);
        }
    }

    /** ServerAssetTransfers.java:626-652. The transport is ordered. Identical retransmissions are idempotent. */
    public static final class Assembly {

        private final byte[] bytes;
        private int received;
        private final Map<Integer, Integer> fragments = new HashMap<>();

        public Assembly(int total) {
            if (total <= 0 || total > PreviewStore.MAX_BYTES) throw new IllegalArgumentException("Preview size");
            bytes = new byte[total];
        }

        public boolean accept(Frame part) {
            if (part.total != bytes.length || part.offset > received || part.bytes.length == 0) return false;
            if (part.offset < received) {
                if (fragments.getOrDefault(part.offset, 0) != part.bytes.length) return false;
                for (int i = 0; i < part.bytes.length; i++) {
                    if (bytes[part.offset + i] != part.bytes[i]) return false;
                }
                return true;
            }
            if (fragments.size() >= MAX_MEMBERS) return false;
            fragments.put(part.offset, part.bytes.length);
            System.arraycopy(part.bytes, 0, bytes, received, part.bytes.length);
            received += part.bytes.length;
            return true;
        }

        public byte[] completed() {
            return received == bytes.length ? bytes : null;
        }
    }

    private static final Kind[] KINDS = Kind.values();
    private static final Status[] STATUSES = Status.values();
    private final boolean clientbound;
    private Frame frame;

    protected PreviewPacket(boolean clientbound, Frame frame) {
        this.clientbound = clientbound;
        if (frame != null && frame.kind.clientbound != clientbound)
            throw new IllegalArgumentException("Preview direction");
        this.frame = frame;
    }

    public final Frame frame() {
        return frame;
    }

    @Override
    public final void toBytes(ByteBuf out) {
        out.writeByte(frame.kind.ordinal())
            .writeLong(frame.id)
            .writeByte(frame.status.ordinal());
        if (frame.key != null) {
            putString(out, frame.key.model());
            putString(out, frame.key.signature());
        }
        out.writeInt(frame.total)
            .writeInt(frame.offset)
            .writeBytes(frame.bytes);
    }

    static void putString(ByteBuf out, String text) {
        byte[] value = text.getBytes(StandardCharsets.UTF_8);
        out.writeShort(value.length)
            .writeBytes(value);
    }

    static String string(ByteBuf in, int limit) {
        int length = in.readUnsignedShort();
        if (length == 0 || length > limit || length > in.readableBytes()) throw new IllegalArgumentException();
        byte[] value = new byte[length];
        in.readBytes(value);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .decode(ByteBuffer.wrap(value))
                .toString();
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("Invalid UTF-8 presentation identity", invalid);
        }
    }

    @Override
    public final void fromBytes(ByteBuf in) {
        frame = null;
        try {
            var kind = KINDS[in.readUnsignedByte()];
            if (kind.clientbound != clientbound) return;
            long id = in.readLong();
            var status = STATUSES[in.readUnsignedByte()];
            var key = kind.keyed ? new PreviewKey(string(in, PreviewKey.MAX_NAME_BYTES), string(in, 40)) : null;
            int total = in.readInt();
            int offset = in.readInt();
            int size = in.readableBytes();
            if (size > FRAGMENT_BYTES) return;
            byte[] data = size == 0 ? EMPTY : new byte[size];
            in.readBytes(data);
            frame = new Frame(kind, id, key, status, total, offset, data);
        } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
            // Invalid or truncated controls never enter the owner queue.
        }
    }

    public static final class Serverbound extends PreviewPacket {

        public Serverbound() {
            super(false, null);
        }

        public Serverbound(Frame frame) {
            super(false, frame);
        }
    }

    public static final class Clientbound extends PreviewPacket {

        public Clientbound() {
            super(true, null);
        }

        public Clientbound(Frame frame) {
            super(true, frame);
        }
    }

    public static final class ServerboundHandler implements IMessageHandler<Serverbound, IMessage> {

        @Override
        public IMessage onMessage(Serverbound message, MessageContext context) {
            var connection = context.getServerHandler();
            if (message.frame() != null) DeferredWork.server(() -> ServerPreviews.receive(connection, message.frame()));
            return null;
        }
    }

    public static final class ClientboundHandler implements IMessageHandler<Clientbound, IMessage> {

        @Override
        public IMessage onMessage(Clientbound message, MessageContext context) {
            NetworkManager connection = context.getClientHandler()
                .getNetworkManager();
            if (message.frame() != null)
                DeferredWork.client(() -> ClientPreviews.INSTANCE.receive(connection, message.frame()));
            return null;
        }
    }
}
