package com.fox.ysmu.network.message;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import io.netty.buffer.ByteBuf;

/**
 * SessionCollectionPublication.java:560-573,825-831 publishes an identity even when runtime content
 * is denied. Both 1.7 runtime catalogs double as cache offers. Deliver only the missing display keys
 * separately after each catalog is admitted, using the existing preview transport's frame budget.
 */
public final class S2CPreviewCatalog implements IMessage {

    public record Entry(PreviewKey key, CatalogLocation location) {

        public Entry {
            if (key == null || location == null
                || location.entry()
                    .isEmpty()
                || location.value()
                    .getBytes(StandardCharsets.UTF_8).length > PreviewKey.MAX_NAME_BYTES)
                throw new IllegalArgumentException("Invalid display-only catalog entry");
        }
    }

    private List<Entry> entries;

    public S2CPreviewCatalog() {}

    private S2CPreviewCatalog(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    public static List<S2CPreviewCatalog> pages(Iterable<Entry> entries) {
        var result = new ArrayList<S2CPreviewCatalog>();
        var members = new ArrayList<Entry>();
        int used = 2;
        for (var entry : entries) {
            // Signature is bounded ASCII by PreviewKey. Include all three short lengths.
            int bytes = 6 + entry.key.model()
                .getBytes(StandardCharsets.UTF_8).length
                + entry.key.signature()
                    .length()
                + entry.location.value()
                    .getBytes(StandardCharsets.UTF_8).length;
            if (used + bytes > PreviewPacket.FRAGMENT_BYTES || members.size() == PresentationPacket.MAX_MEMBERS) {
                result.add(new S2CPreviewCatalog(members));
                members.clear();
                used = 2;
            }
            members.add(entry);
            used += bytes;
        }
        if (!members.isEmpty()) result.add(new S2CPreviewCatalog(members));
        return result;
    }

    public List<Entry> entries() {
        return entries;
    }

    @Override
    public void toBytes(ByteBuf out) {
        out.writeShort(entries.size());
        for (var entry : entries) {
            PreviewPacket.putString(out, entry.key.model());
            PreviewPacket.putString(out, entry.key.signature());
            PreviewPacket.putString(out, entry.location.value());
        }
    }

    @Override
    public void fromBytes(ByteBuf in) {
        entries = null;
        if (in.readableBytes() < 2 || in.readableBytes() > PreviewPacket.FRAGMENT_BYTES) return;
        try {
            int count = in.readUnsignedShort();
            if (count < 1 || count > PresentationPacket.MAX_MEMBERS) return;
            var parsed = new ArrayList<Entry>(count);
            var ids = new HashSet<String>();
            for (int i = 0; i < count; i++) {
                var key = new PreviewKey(
                    PreviewPacket.string(in, PreviewKey.MAX_NAME_BYTES),
                    PreviewPacket.string(in, 40));
                if (!ids.add(key.model())) return;
                var location = CatalogLocation.parse(PreviewPacket.string(in, PreviewKey.MAX_NAME_BYTES));
                parsed.add(new Entry(key, location));
            }
            if (!in.isReadable()) entries = List.copyOf(parsed);
        } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
            // A partial page must never reach the model browser.
        }
    }

    public static final class Handler implements IMessageHandler<S2CPreviewCatalog, IMessage> {

        @Override
        public IMessage onMessage(S2CPreviewCatalog message, MessageContext ctx) {
            if (ctx.side != Side.CLIENT || message.entries == null) return null;
            try {
                deliver(message.entries, ctx);
            } catch (RuntimeException unavailable) {
                ysmu.LOG.warn("Could not queue YSM preview catalog", unavailable);
            }
            return null;
        }

        @SideOnly(Side.CLIENT)
        private static void deliver(List<Entry> page, MessageContext ctx) {
            var connection = ctx.getClientHandler()
                .getNetworkManager();
            DeferredWork.client(
                () -> { if (ServerSwitchState.acceptsCatalog(connection)) ClientModelAccess.acceptPreviews(page); });
        }
    }
}
