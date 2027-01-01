package com.fox.ysmu.network.message;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.WorldServer;

import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime;
import com.fox.ysmu.data.EntityModelSnapshot;
import com.fox.ysmu.data.VehicleModelStates;
import com.fox.ysmu.data.VehicleModelStates.State;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.PublishedModelId;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import io.netty.buffer.ByteBuf;

/**
 * MinecraftStateHandler.java:56-78,89-150. Reuse 1.7 clientbound 35 for both non-player forms.
 * The vehicle prefix is followed by the role, stable identity and complete roaming snapshot.
 * An absent assignment revokes that role. A present assignment with zero entries is valid.
 */
public class S2CVehicleModelState implements IMessage {

    private static final int VEHICLE = 0;
    private static final int PROJECTILE = 1;

    private int entityId;
    private boolean projectile;
    private UUID ownerId;
    private EntityModelSnapshot snapshot;
    private boolean parsed;

    public S2CVehicleModelState() {}

    public S2CVehicleModelState(int entityId, ResourceLocation modelId, @Nullable UUID ownerId) {
        this(entityId, false, modelId == null ? null : new EntityModelSnapshot(modelId.toString(), Map.of()), ownerId);
    }

    private S2CVehicleModelState(int entityId, boolean projectile, @Nullable EntityModelSnapshot snapshot,
        @Nullable UUID ownerId) {
        this.entityId = entityId;
        this.projectile = projectile;
        this.snapshot = snapshot;
        this.ownerId = snapshot == null ? null : ownerId;
        this.parsed = entityId >= 0;
    }

    public static S2CVehicleModelState projectile(int id, @Nullable EntityModelSnapshot snapshot) {
        return new S2CVehicleModelState(id, true, snapshot, null);
    }

    public static S2CVehicleModelState vehicle(int id, @Nullable EntityModelSnapshot snapshot, @Nullable UUID owner) {
        return new S2CVehicleModelState(id, false, snapshot, owner);
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        parsed = false;
        snapshot = null;
        ownerId = null;
        try {
            int id = buf.readInt();
            if (id < 0) return;
            String model = readFlag(buf) ? readUtf8(buf, EntityModelSnapshot.MAX_MODEL_BYTES) : null;
            UUID owner = readFlag(buf) ? new UUID(buf.readLong(), buf.readLong()) : null;
            int role = buf.readUnsignedByte();
            if (role != VEHICLE && role != PROJECTILE || owner != null && model == null) return;
            var identity = readFlag(buf) ? PublishedModelId.parse(readUtf8(buf, ModelId.MAX_LENGTH)) : null;
            var values = RoamingPacket.read(buf);
            if (values == null || buf.isReadable() || model == null && (identity != null || !values.isEmpty())) return;
            var assignment = model == null ? null : new EntityModelSnapshot(model, identity, null, values);
            entityId = id;
            projectile = role == PROJECTILE;
            ownerId = owner;
            snapshot = assignment;
            parsed = true;
        } catch (CharacterCodingException | RuntimeException invalid) {
            // A malformed or truncated assignment must never be treated as a revocation.
            ysmu.LOG.debug("Discarding malformed YSM entity model state", invalid);
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        if (!parsed) throw new IllegalStateException("Invalid entity model message");
        buf.writeInt(entityId);
        buf.writeBoolean(snapshot != null);
        if (snapshot != null) writeUtf8(buf, snapshot.model());
        buf.writeBoolean(ownerId != null);
        if (ownerId != null) {
            buf.writeLong(ownerId.getMostSignificantBits());
            buf.writeLong(ownerId.getLeastSignificantBits());
        }
        buf.writeByte(projectile ? PROJECTILE : VEHICLE);
        String identity = snapshot == null ? null : snapshot.stableId();
        buf.writeBoolean(identity != null);
        if (identity != null) writeUtf8(buf, identity);
        RoamingPacket.write(buf, snapshot == null ? Map.of() : snapshot.values());
    }

    private static boolean readFlag(ByteBuf buf) {
        int flag = buf.readUnsignedByte();
        if (flag > 1) throw new IllegalArgumentException("Invalid entity model flag");
        return flag != 0;
    }

    private static String readUtf8(ByteBuf buf, int limit) throws CharacterCodingException {
        int length = buf.readInt();
        if (length <= 0 || length > limit || length > buf.readableBytes())
            throw new IllegalArgumentException("Invalid entity model length");
        byte[] bytes = new byte[length];
        buf.readBytes(bytes);
        return StandardCharsets.UTF_8.newDecoder()
            .decode(ByteBuffer.wrap(bytes))
            .toString();
    }

    private static void writeUtf8(ByteBuf buf, String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        buf.writeInt(bytes.length);
        buf.writeBytes(bytes);
    }

    public boolean isParsed() {
        return parsed;
    }

    public boolean isProjectile() {
        return projectile;
    }

    @Nullable
    public EntityModelSnapshot getProjectile() {
        return projectile ? snapshot : null;
    }

    @Nullable
    public EntityModelSnapshot getAssignment() {
        return snapshot;
    }

    public int getEntityId() {
        return entityId;
    }

    public String getModelId() {
        return snapshot == null ? "" : snapshot.model();
    }

    @Nullable
    public UUID getOwnerId() {
        return ownerId;
    }

    /** ProjectileEntityMixin.java:15-27. The original owner is known only at launch, or after a deflection. */
    public static void onProjectileOwner(Entity projectile, Entity owner) {
        if (owner instanceof EntityPlayerMP player && projectile.worldObj != null && !projectile.worldObj.isRemote)
            assign(projectile, player);
    }

    /** CapabilityEvent.java:221-240. Only the current first passenger may replace a vehicle assignment. */
    public static void onOwnerMounted(Entity vehicle, EntityPlayerMP owner) {
        if (vehicle == null || owner == null
            || vehicle.worldObj == null
            || vehicle.worldObj.isRemote
            || vehicle instanceof EntityPlayer
            || VehicleModelStates.isProjectile(vehicle)
            || vehicle.riddenByEntity != owner
            || owner.ridingEntity != vehicle) return;
        assign(vehicle, owner);
    }

    // CapabilityEvent.java:226-240. Both roles take the same immutable assignment. Untracked
    // constructors have no recipients yet (EntityTracker.java:354-360), so StartTracking sends the first FULL.
    private static void assign(Entity entity, EntityPlayerMP owner) {
        EntityModelSnapshot snapshot;
        try {
            snapshot = EntityModelSnapshot.capture(owner);
        } catch (IllegalArgumentException invalid) {
            ysmu.LOG.warn("Rejected invalid entity model assignment: {}", invalid.getMessage());
            return;
        }
        if (snapshot == null) return;
        var previous = VehicleModelStates.get(entity);
        UUID id = owner.getUniqueID();
        VehicleModelStates.assign(entity, snapshot, id);
        if (previous == null || !snapshot.samePublication(previous.snapshot())
            || !snapshot.values()
                .equals(
                    previous.snapshot()
                        .values())
            || !Objects.equals(id, previous.getOwnerId())) broadcast(entity, snapshot, id);
    }

    /** PlayerStateHandler.java:54-58. The mount follows its first passenger's committed producer. */
    public static void onOwnerModelChanged(EntityPlayerMP owner) {
        if (owner != null) onOwnerMounted(owner.ridingEntity, owner);
    }

    /** CapabilityEvent.java:164-177. A move keeps the values. A replacement has a new namespace. */
    public static void recover(Entity entity, State previous) {
        var snapshot = previous.snapshot()
            .recover();
        if (snapshot != previous.snapshot()) {
            VehicleModelStates.assign(entity, snapshot, previous.getOwnerId());
            broadcast(entity, snapshot, previous.getOwnerId());
        }
    }

    private static void broadcast(Entity entity, @Nullable EntityModelSnapshot assignment, @Nullable UUID owner) {
        if (!(entity.worldObj instanceof WorldServer world)) return;
        var message = new S2CVehicleModelState(
            entity.getEntityId(),
            VehicleModelStates.isProjectile(entity),
            assignment,
            owner);
        for (EntityPlayer observer : world.getEntityTracker()
            .getTrackingPlayers(entity)) {
            if (observer instanceof EntityPlayerMP player && accepts(player))
                NetworkHandler.sendToClientPlayer(message, player);
        }
    }

    private static boolean accepts(EntityPlayerMP player) {
        return ModelSession.active(player) || ModelSession.declined(player);
    }

    /** EntityTrackerEntry.java:375-381,456 sends spawn and watcher metadata before StartTracking. */
    public static void resendTo(EntityPlayerMP player, Entity entity) {
        if (player == null || entity == null || !accepts(player)) return;
        State state = VehicleModelStates.get(entity);
        if (state == null) return;
        var assignment = state.snapshot()
            .recover();
        if (assignment != state.snapshot()) {
            VehicleModelStates.assign(entity, assignment, state.getOwnerId());
            broadcast(entity, assignment, state.getOwnerId());
            return;
        }
        NetworkHandler.sendToClientPlayer(
            new S2CVehicleModelState(
                entity.getEntityId(),
                VehicleModelStates.isProjectile(entity),
                assignment,
                state.getOwnerId()),
            player);
    }

    /** An FML handshake can finish after vanilla has sent existing entities to a joining client. */
    public static void replayTo(EntityPlayerMP player) {
        if (player == null || !(player.worldObj instanceof WorldServer world)
            || !accepts(player)
            || ServerModelManager.isStartupReloading()) return;
        for (Object value : world.loadedEntityList) {
            if (!(value instanceof Entity entity) || entity.isDead || VehicleModelStates.get(entity) == null) continue;
            for (EntityPlayer observer : world.getEntityTracker()
                .getTrackingPlayers(entity)) {
                if (observer == player) {
                    resendTo(player, entity);
                    break;
                }
            }
        }
    }

    public static class Handler implements IMessageHandler<S2CVehicleModelState, IMessage> {

        @Override
        public IMessage onMessage(S2CVehicleModelState message, MessageContext ctx) {
            if (ctx.side == Side.CLIENT && message.parsed) receive(ctx, message);
            return null;
        }

        @SideOnly(Side.CLIENT)
        private static void receive(MessageContext ctx, S2CVehicleModelState message) {
            var connection = ctx.getClientHandler();
            var mc = Minecraft.getMinecraft();
            var world = mc.theWorld;
            if (world == null) return;
            mc.func_152344_a(() -> {
                if (connection != mc.getNetHandler() || world != mc.theWorld) return;
                Entity subject = world.getEntityByID(message.entityId);
                if (subject == null || subject.isDead
                    || subject instanceof EntityPlayer
                    || message.projectile != VehicleModelStates.isProjectile(subject)) return;
                State previous = VehicleModelStates.get(subject);
                if (previous != null
                    && (message.snapshot == null || !message.snapshot.samePublication(previous.snapshot())))
                    ProjectileControllerRuntime.cleanupEntity(message.entityId);
                // Watcher 18 can be delivered later on a catalog change. Store the complete assignment
                // now and leave vanilla rendering active until the two identities agree.
                VehicleModelStates.assign(subject, message.snapshot, message.ownerId);
            });
        }
    }
}
