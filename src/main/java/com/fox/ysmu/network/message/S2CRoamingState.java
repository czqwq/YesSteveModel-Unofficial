package com.fox.ysmu.network.message;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.annotation.Nullable;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.client.roaming.ClientRoamingKeys;
import com.fox.ysmu.client.roaming.ClientRoamingStore;
import com.fox.ysmu.client.roaming.ClientRoamingSync;
import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.data.selection.PendingRemoteReplay;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.eep.ExtendedRoamingVariables;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.ServerSelectionService;
import com.fox.ysmu.model.roaming.ModelRoamingLimits;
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
 * Remote projection for one player's selection. ClientRoamingSession.java:193-242 applies only remote inputs.
 * The 1.7 packet carries a player UUID, selection intent, content key, mode and UTF-8 suffix/float32 pairs.
 */
public class S2CRoamingState implements IMessage {

    public static final byte MODE_DELTA = 0;
    public static final byte MODE_FULL = 1;

    private static final int HEADER_BYTES = 16 + 8 + 4 + 1 + 2;

    private record Baseline(int key, long intent) {}

    private static final Map<UUID, Baseline> FULL_BASELINES = new ConcurrentHashMap<>();
    private long intentId;
    private UUID playerId;
    private int modelKey;
    private byte mode = MODE_DELTA;
    /** 后缀 → 值。{@link #fromBytes} 失败时保持空表，{@link #parsed} 为 false，handler 因此丢弃整包。 */
    private Map<String, Double> values = Collections.emptyMap();
    /**
     * 解码是否完整成功。{@code count=0} 是合法的 FULL（清空命名空间），所以"空表"不能当作失败：handler 必须看这个
     * 标志，否则一条坏包会变成"FULL 空 = 清空"（audit RC-3/RC-4）。
     */
    private boolean parsed;

    public S2CRoamingState() {}

    private S2CRoamingState(UUID playerId, int modelKey, byte mode, Map<String, Double> values, boolean parsed) {
        this.playerId = playerId;
        this.modelKey = modelKey;
        this.mode = mode;
        this.values = values == null ? Collections.emptyMap() : new HashMap<>(values);
        this.parsed = parsed;
    }

    /** 构造一条状态报文；服务端生产路径用 {@link #broadcast}/{@link #broadcastFull}。 */
    public static S2CRoamingState of(UUID playerId, int modelKey, boolean full, @Nullable Map<String, Double> values) {
        return new S2CRoamingState(playerId, modelKey, full ? MODE_FULL : MODE_DELTA, values, true);
    }

    public S2CRoamingState forIntent(long intent) {
        this.intentId = intent;
        return this;
    }

    public long getIntentId() {
        return intentId;
    }

    public UUID getPlayerId() {
        return this.playerId;
    }

    public int getModelKey() {
        return this.modelKey;
    }

    /** {@code true} = FULL，{@code false} = DELTA。 */
    public boolean isFull() {
        return this.mode == MODE_FULL;
    }

    public Map<String, Double> getValues() {
        return this.values;
    }

    /** 解码是否完整成功；{@code false} 时 handler 必须丢弃整包。 */
    public boolean isParsed() {
        return this.parsed;
    }

    // ---------------------------------------------------------------------------------------------------------------
    // 服务端发送
    // ---------------------------------------------------------------------------------------------------------------

    /**
     * 把服务端持有的一个 modelKey 的状态按 {@code full} 广播给跟踪者 + 自己（{@code C2SRoamingChanges.Handler}
     * 接受一次上报后的回显；FULL 时内容就是刚写进存档的整命名空间，DELTA 时是本次增量）。
     * <p>
     * 只在服务端线程调用：发送路径读 {@code worldObj}/追踪关系。
     */
    public static void broadcast(EntityPlayerMP player, int modelKey, boolean full,
        @Nullable Map<String, Double> suffixValues) {
        if (player == null) {
            return;
        }
        S2CRoamingState message = new S2CRoamingState(
            player.getUniqueID(),
            modelKey,
            full ? MODE_FULL : MODE_DELTA,
            suffixValues,
            true);
        var info = ExtendedModelInfo.get(player);
        if (info != null) NetworkHandler.sendTrackedState(message.forIntent(info.getSelectionIntent()), player, true);
    }

    /** Publish the selected dictionary after commit, on join or when rebuilding tracking after a world change. */
    public static void broadcastFull(EntityPlayerMP player) {
        S2CRoamingState message = buildFull(player);
        if (message == null) {
            return;
        }
        NetworkHandler.sendTrackedState(message, player, true);
        acceptFullBaseline(player.getUniqueID(), message.getModelKey(), message.intentId);
    }

    /** ClientPlayerStateHandler.java:81-96 installs the complete selection for a new observer. */
    public static void sendFullTo(@Nullable EntityPlayerMP tracker, @Nullable EntityPlayerMP subject) {
        if (tracker == null || subject == null || tracker == subject || !ModelSession.active(tracker)) {
            return;
        }
        S2CRoamingState message = buildFull(subject);
        if (message == null) {
            return;
        }
        NetworkHandler.CHANNEL.sendTo(message, tracker);
    }

    /**
     * 按 subject 的当前模型构建一条 FULL；EEP/模型/声明缺失时返回 {@code null}（= 什么都不发）。
     * 只在服务端线程调用：读 {@code worldObj}/EEP。
     */
    @Nullable
    private static S2CRoamingState buildFull(@Nullable EntityPlayerMP subject) {
        if (subject == null || subject.isDead || subject.worldObj == null) {
            return null;
        }
        ExtendedModelInfo info = ExtendedModelInfo.get(subject);
        if (!ServerSelectionService.canPublish(info)) {
            return null;
        }
        ResourceLocation modelId = info.getModelId();
        ConfigDeclarations declarations = ServerModelManager.configDeclarationsFor(modelId);
        if (declarations == null) {
            // 服务端没有该模型的声明快照（未知模型 / 客户端本地注册模型）：roaming 服务端校验也无法通过，不发。
            return null;
        }
        ExtendedRoamingVariables store = ExtendedRoamingVariables.get(subject);
        if (store == null) {
            return null;
        }
        int modelKey = declarations.roamingKey(modelId.toString());
        return fullProjection(subject.getUniqueID(), modelKey, info.getSelectionIntent(), store);
    }

    /** CommittedSelection.java:20-35. An assignment has no producer or dictionary, even after a save reload. */
    static S2CRoamingState fullProjection(UUID subject, int modelKey, long intent, ExtendedRoamingVariables store) {
        Map<String, Float> stored = intent > 0L ? store.valuesIfPresent(modelKey) : null;
        // FULL 的 count=0 是合法状态（= 清空该命名空间），所以没有存档值时仍然要发这条空 FULL。
        Map<String, Double> snapshot = new HashMap<>();
        if (stored != null) {
            for (Map.Entry<String, Float> entry : stored.entrySet()) {
                snapshot.put(entry.getKey(), (double) entry.getValue());
            }
        }
        return new S2CRoamingState(subject, modelKey, MODE_FULL, snapshot, true).forIntent(intent);
    }

    // ---------------------------------------------------------------------------------------------------------------
    // baseline 表（DELTA 的准入条件）
    // ---------------------------------------------------------------------------------------------------------------

    /** 登记一条已接受的 FULL：本连接上该 modelKey 从此接受 DELTA。 */
    public static void acceptFullBaseline(UUID playerId, int modelKey) {
        acceptFullBaseline(playerId, modelKey, 0L);
    }

    public static void acceptFullBaseline(UUID playerId, int modelKey, long intent) {
        if (playerId != null) FULL_BASELINES.put(playerId, new Baseline(modelKey, intent));
    }

    /** 本连接上该服务端分配模型的命名空间是否已有全量状态。 */
    public static boolean hasFullBaseline(UUID playerId, int modelKey) {
        return hasFullBaseline(playerId, modelKey, 0L);
    }

    public static boolean hasFullBaseline(UUID playerId, int modelKey, long intent) {
        Baseline baseline = playerId == null ? null : FULL_BASELINES.get(playerId);
        return baseline != null && baseline.key == modelKey && baseline.intent == intent;
    }

    /** 换连接/登录/登出/克隆时清掉该玩家的 baseline，下一次 FULL 重新建立。 */
    public static void forgetBaseline(UUID playerId) {
        if (playerId != null) {
            FULL_BASELINES.remove(playerId);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // 报文编解码（N-10）
    // ---------------------------------------------------------------------------------------------------------------

    @Override
    public void fromBytes(ByteBuf buf) {
        parsed = false;
        values = Collections.emptyMap();
        if (buf.readableBytes() < HEADER_BYTES) return;
        try {
            UUID id = new UUID(buf.readLong(), buf.readLong());
            long intent = buf.readLong();
            int key = buf.readInt();
            byte type = buf.readByte();
            if (intent < 0 || type != MODE_DELTA && type != MODE_FULL) return;
            var entries = RoamingPacket.read(buf);
            if (entries == null || buf.isReadable()) return;
            playerId = id;
            intentId = intent;
            modelKey = key;
            mode = type;
            values = entries;
            parsed = true;
        } catch (RuntimeException invalid) {
            ysmu.LOG.warn("Ignoring malformed YSM roaming-state packet", invalid);
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        UUID id = this.playerId == null ? new UUID(0L, 0L) : this.playerId;
        buf.writeLong(id.getMostSignificantBits());
        buf.writeLong(id.getLeastSignificantBits());
        buf.writeLong(intentId);
        buf.writeInt(modelKey);
        buf.writeByte(mode);
        RoamingPacket.write(buf, values);
    }

    public static class Handler implements IMessageHandler<S2CRoamingState, IMessage> {

        @Override
        public IMessage onMessage(S2CRoamingState message, MessageContext ctx) {
            try {
                if (message == null || !message.parsed || message.playerId == null) {
                    return null;
                }
                final UUID playerId = message.playerId;
                final long intent = message.intentId;
                final int modelKey = message.modelKey;
                final boolean full = message.isFull();
                final Map<String, Double> values = new HashMap<>(message.values);
                // 客户端状态与引擎 Molang 作用域都只能在客户端线程读写。
                // Match the selection and @sync ingress queue. A deferred tick queue could reorder these packets.
                var connection = ctx.getClientHandler();
                Minecraft mc = Minecraft.getMinecraft();
                mc.func_152344_a(() -> {
                    if (connection == mc.getNetHandler()
                        && ServerSwitchState.acceptsCatalog(connection.getNetworkManager()))
                        apply(playerId, intent, modelKey, full, values);
                });
            } catch (Exception e) {
                ysmu.LOG.warn("Ignoring malformed YSM roaming-state packet", e);
            }
            return null;
        }

        /** Wire fields are suffixes. The interpreter retains full names in the selected entity scope. */
        @SideOnly(Side.CLIENT)
        private static void apply(UUID playerId, long intent, int modelKey, boolean full,
            Map<String, Double> suffixValues) {
            EntityPlayer player = findLocalPlayer(playerId);
            // ClientRoamingSession.java:193-242 ignores the local producer even during the restore window.
            EntityPlayer local = Minecraft.getMinecraft().thePlayer;
            if (local != null && playerId.equals(local.getUniqueID())) return;
            Map<String, Double> values = new LinkedHashMap<>();
            suffixValues.forEach((name, value) -> values.put(ModelRoamingLimits.fullName(name), value));
            if (player != null && PendingRemoteReplay.deferState(
                player,
                modelKey,
                intent,
                values,
                full,
                (batch, replace) -> install(playerId, intent, modelKey, replace, batch))) return;
            install(playerId, intent, modelKey, full, values);
        }

        @SideOnly(Side.CLIENT)
        private static void install(UUID id, long intent, int key, boolean full, Map<String, Double> values) {
            EntityPlayer player = findLocalPlayer(id);
            ExtendedModelInfo info = player == null ? null : ExtendedModelInfo.get(player);
            // The complete state can precede SyncModelInfo. Retain the newer state without applying it to the old
            // model.
            if (info != null && intent > 0L && intent < info.getSelectionIntent()) return;
            if (!ClientRoamingStore.acceptState(id, key, intent, values, full)) return;
            if (info == null || info.getSelectionIntent() != intent) return;
            ResourceLocation modelId = info.getModelId();
            if (ClientRoamingKeys.isKnown(modelId) && ClientRoamingKeys.keyFor(modelId) == key)
                ClientRoamingSync.applyRemote(player, modelId, values, full);
        }

        @SideOnly(Side.CLIENT)
        @Nullable
        private static EntityPlayer findLocalPlayer(UUID playerId) {
            Minecraft mc = Minecraft.getMinecraft();
            WorldClient world = mc.theWorld;
            if (world == null) {
                return null;
            }
            List<?> players = world.playerEntities;
            for (Object candidate : players) {
                if (candidate instanceof EntityPlayer entity && playerId.equals(entity.getUniqueID())) {
                    return entity;
                }
            }
            return null;
        }
    }
}
