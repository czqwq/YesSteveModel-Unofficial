package com.fox.ysmu.network;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.WeakHashMap;

import javax.annotation.Nullable;

import net.minecraft.network.NetworkManager;

import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

/**
 * DECLINE receives only permissions for server-assigned world entities. No addresses, assets or selection grants
 * cross this channel. See network/forge/RuntimePermissionPublication.java:15-145 and
 * model/session/client/ClientModelSession.java:138-177. A 1.7.10 SimpleMessage carries one bounded fragment.
 */
public final class RuntimePermissionPublication implements IMessage {

    static final int CHANGES_PER_FRAGMENT = 128;
    static final int MAX_MODELS = 16_384;

    private record Change(ModelId model, @Nullable Boolean allowed) {}

    private record Fragment(long id, int sequence, boolean full, boolean last, List<Change> changes) {}

    @Nullable
    private Fragment fragment;

    public RuntimePermissionPublication() {}

    private RuntimePermissionPublication(Fragment fragment) {
        this.fragment = fragment;
    }

    static List<RuntimePermissionPublication> fragments(@Nullable Map<ModelId, Boolean> previous,
        Map<ModelId, Boolean> current, long id) {
        if (id == 0L || current.size() > MAX_MODELS || previous != null && previous.size() > MAX_MODELS)
            throw new IllegalArgumentException("Invalid YSM runtime permission publication");
        boolean full = previous == null;
        var changes = new ArrayList<Change>();
        if (!full) {
            var removed = new TreeSet<>(previous.keySet());
            removed.removeAll(current.keySet());
            for (var model : removed) changes.add(new Change(model, null));
        }
        for (var entry : new TreeMap<>(current).entrySet()) {
            if (full || !entry.getValue()
                .equals(previous.get(entry.getKey()))) changes.add(new Change(entry.getKey(), entry.getValue()));
        }
        if (!full && changes.isEmpty()) return List.of();
        var result = new ArrayList<RuntimePermissionPublication>();
        int start = 0;
        do {
            int end = Math.min(changes.size(), start + CHANGES_PER_FRAGMENT);
            result.add(
                new RuntimePermissionPublication(
                    new Fragment(
                        id,
                        result.size(),
                        full,
                        end == changes.size(),
                        List.copyOf(changes.subList(start, end)))));
            start = end;
        } while (start < changes.size());
        return result;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        var part = fragment;
        if (part == null) throw new IllegalStateException("Missing YSM runtime permission fragment");
        buf.writeLong(part.id)
            .writeInt(part.sequence)
            .writeBoolean(part.full)
            .writeBoolean(part.last)
            .writeByte(part.changes.size());
        for (var change : part.changes) {
            byte[] id = change.model.bytes();
            buf.writeByte(id.length)
                .writeBytes(id);
            buf.writeByte(change.allowed == null ? 2 : change.allowed ? 1 : 0);
        }
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        fragment = null;
        try {
            long id = buf.readLong();
            int sequence = buf.readInt();
            int full = buf.readUnsignedByte();
            int last = buf.readUnsignedByte();
            int count = buf.readUnsignedByte();
            if (id == 0L || sequence < 0 || full > 1 || last > 1 || count > CHANGES_PER_FRAGMENT) return;
            var changes = new ArrayList<Change>(count);
            for (int i = 0; i < count; i++) {
                int length = buf.readUnsignedByte();
                if (length == 0 || length > ModelId.MAX_LENGTH || length >= buf.readableBytes()) return;
                var model = ModelId.parse(buf.toString(buf.readerIndex(), length, StandardCharsets.US_ASCII));
                buf.skipBytes(length);
                int kind = buf.readUnsignedByte();
                if (kind > 2) return;
                changes.add(new Change(model, kind == 2 ? null : kind == 1));
            }
            if (!buf.isReadable()) fragment = new Fragment(id, sequence, full == 1, last == 1, changes);
        } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
            // A malformed frame ends only the connection's server-assigned model uses, never the local catalog.
        }
    }

    public enum Permission {
        PENDING,
        ABSENT,
        ALLOWED,
        DENIED
    }

    /**
     * Owned by one assignment, not by a catalog entry. A removed member cannot be acquired again, but an installed
     * use survives removal alone. Explicit denial ends that use even when a later publication permits the same id.
     * Upstream ClientModelSession.java:179-245 and client/entity/WorldEntityUpdates.java:174-220.
     */
    public static final class WorldUse {

        private Receiver owner;
        private ModelId model;
        private boolean installed;
        private boolean revoked;

        public boolean permits(Receiver receiver, ModelId requested) {
            if (owner != receiver || !requested.equals(model)) {
                if (owner != null) owner.uses.remove(this);
                owner = receiver;
                model = requested;
                installed = false;
                revoked = false;
            }
            if (revoked) {
                owner.uses.remove(this);
                installed = false;
                revoked = false;
                return false;
            }
            var permission = receiver.permission(requested);
            return permission == Permission.ALLOWED || installed && permission == Permission.ABSENT;
        }

        public void installed() {
            if (owner != null && !installed && !revoked && owner.permission(model) == Permission.ALLOWED) {
                owner.uses.add(this);
                installed = true;
            }
        }
    }

    /** One receiver per connection. Only the complete view changes the permission seen by a world acquisition. */
    public static final class Receiver {

        private Map<ModelId, Boolean> view;
        private long completedId;
        private Transfer pending;
        private boolean retired;
        // The entity's snapshot owns its use. A disconnected world or unloaded entity must not be pinned here.
        private final Set<WorldUse> uses = Collections.newSetFromMap(new WeakHashMap<>());

        public Permission permission(@Nullable ModelId model) {
            if (retired) return Permission.DENIED;
            if (view == null) return Permission.PENDING;
            Boolean allowed = model == null ? null : view.get(model);
            return allowed == null ? Permission.ABSENT : allowed ? Permission.ALLOWED : Permission.DENIED;
        }

        public boolean accept(RuntimePermissionPublication message) {
            if (retired) return false;
            var part = message.fragment;
            if (part == null) return retire();
            if (pending == null) {
                boolean first = completedId == 0L;
                if (part.full != first || first && part.id != 1L || Long.compareUnsigned(part.id, completedId) <= 0)
                    return retire();
                pending = new Transfer(part.id, part.full);
            }
            if (!pending.append(part)) return retire();
            if (!part.last) return true;
            var next = view == null ? new HashMap<ModelId, Boolean>() : new HashMap<>(view);
            if (!next.keySet()
                .containsAll(pending.removals)) return retire();
            next.keySet()
                .removeAll(pending.removals);
            next.putAll(pending.entries);
            if (next.size() > MAX_MODELS) return retire();
            view = Map.copyOf(next);
            for (var use : uses) if (permission(use.model) == Permission.DENIED) use.revoked = true;
            completedId = part.id;
            pending = null;
            return true;
        }

        public boolean retire() {
            retired = true;
            view = null;
            pending = null;
            for (var use : uses) use.revoked = true;
            uses.clear();
            return false;
        }
    }

    private static final class Transfer {

        private final long id;
        private final boolean full;
        private final Map<ModelId, Boolean> entries = new HashMap<>();
        private final Set<ModelId> removals = new HashSet<>();
        private int sequence;

        private Transfer(long id, boolean full) {
            this.id = id;
            this.full = full;
        }

        private boolean append(Fragment part) {
            if (id != part.id || full != part.full
                || sequence != part.sequence
                || part.changes.size() > CHANGES_PER_FRAGMENT
                || part.changes.isEmpty() && !(full && sequence == 0 && part.last)) return false;
            for (var change : part.changes) {
                if (removals.contains(change.model) || entries.containsKey(change.model)) return false;
                if (change.allowed == null) {
                    if (full || removals.size() == MAX_MODELS) return false;
                    removals.add(change.model);
                } else {
                    if (entries.size() == MAX_MODELS) return false;
                    entries.put(change.model, change.allowed);
                }
            }
            sequence++;
            return true;
        }
    }

    public static final class Handler implements IMessageHandler<RuntimePermissionPublication, IMessage> {

        @Override
        public IMessage onMessage(RuntimePermissionPublication packet, MessageContext ctx) {
            if (ctx.side != Side.CLIENT) return null;
            try {
                NetworkManager connection = ctx.getClientHandler()
                    .getNetworkManager();
                DeferredWork.client(() -> ServerSwitchState.acceptRuntimePermissions(connection, packet));
            } catch (RuntimeException error) {
                ysmu.LOG.warn("Failed to handle YSM runtime permissions", error);
            }
            return null;
        }
    }

    /** model/service/ServerModelService.java:519-537 and src/main/proto/network/model_session.proto:35. */
    public static final class Closed implements IMessage {

        @Override
        public void fromBytes(ByteBuf buf) {}

        @Override
        public void toBytes(ByteBuf buf) {}

        public static final class Handler implements IMessageHandler<Closed, IMessage> {

            @Override
            public IMessage onMessage(Closed packet, MessageContext ctx) {
                if (ctx.side != Side.CLIENT) return null;
                try {
                    NetworkManager connection = ctx.getClientHandler()
                        .getNetworkManager();
                    DeferredWork.client(() -> ServerSwitchState.retireRuntimePermissions(connection));
                } catch (RuntimeException error) {
                    ysmu.LOG.warn("Failed to retire YSM runtime permissions", error);
                }
                return null;
            }
        }
    }
}
