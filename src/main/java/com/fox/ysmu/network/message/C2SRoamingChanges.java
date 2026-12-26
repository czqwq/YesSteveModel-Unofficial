package com.fox.ysmu.network.message;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import javax.annotation.Nullable;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.eep.ExtendedRoamingVariables;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.roaming.ModelRoamingLimits;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

/**
 * A report for one committed selection. SelectionCodec.java:76-84 permits only fields in its wire dictionary.
 * The 1.7 channel still uses named pairs and an explicit full mode for resets and server-assigned selections.
 */
public class C2SRoamingChanges implements IMessage {

    private static final int HEADER_BYTES = 8 + 4 + 1 + 2;
    private long intentId;

    private int modelKey;
    private byte mode = S2CRoamingState.MODE_DELTA;
    /** 后缀 → 值；{@link #fromBytes} 失败时保持空表，{@link #parsed} 为 false，handler 因此丢弃整包。 */
    private Map<String, Double> changes = Collections.emptyMap();
    /**
     * 解码是否完整成功。{@code count=0} 是合法的 FULL（清空），所以"空表"不能当作失败；handler 必须看这个标志，
     * 否则一条坏的 DELTA 会被当成"空过渡"写进服务端状态（audit RC-3/RC-4）。
     */
    private boolean parsed;

    public C2SRoamingChanges() {}

    private C2SRoamingChanges(int modelKey, byte mode, Map<String, Double> changes, boolean parsed) {
        this.modelKey = modelKey;
        this.mode = mode;
        this.changes = changes == null ? Collections.emptyMap() : new HashMap<>(changes);
        this.parsed = parsed;
    }

    /** 客户端 tick 构造：{@code full} 决定 mode；{@code changes} 为空且 {@code full} 时表示清空该命名空间。 */
    public static C2SRoamingChanges of(int modelKey, boolean full, @Nullable Map<String, Double> changes) {
        return new C2SRoamingChanges(
            modelKey,
            full ? S2CRoamingState.MODE_FULL : S2CRoamingState.MODE_DELTA,
            changes,
            true);
    }

    public C2SRoamingChanges forIntent(long intent) {
        intentId = intent;
        return this;
    }

    public int getModelKey() {
        return this.modelKey;
    }

    /** {@code true} = FULL，{@code false} = DELTA。 */
    public boolean isFull() {
        return this.mode == S2CRoamingState.MODE_FULL;
    }

    public Map<String, Double> getChanges() {
        return this.changes;
    }

    /** 解码是否完整成功；{@code false} 时 handler 必须丢弃整包。 */
    public boolean isParsed() {
        return this.parsed;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        parsed = false;
        changes = Collections.emptyMap();
        if (buf.readableBytes() < HEADER_BYTES) return;
        try {
            long intent = buf.readLong();
            int key = buf.readInt();
            byte type = buf.readByte();
            if (intent <= 0 || type != S2CRoamingState.MODE_DELTA && type != S2CRoamingState.MODE_FULL) return;
            var entries = RoamingPacket.read(buf);
            if (entries == null || buf.isReadable()) return;
            intentId = intent;
            modelKey = key;
            mode = type;
            changes = entries;
            parsed = true;
        } catch (RuntimeException invalid) {
            ysmu.LOG.warn("Ignoring malformed YSM roaming-change packet", invalid);
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeLong(intentId);
        buf.writeInt(modelKey);
        buf.writeByte(mode);
        RoamingPacket.write(buf, changes);
    }

    /**
     * Positive intents own a dense selection dictionary. A zero-token authority assignment has no client dictionary.
     */
    static boolean matchesDictionary(long intent, @Nullable Map<String, Float> dictionary, Map<String, Double> changes,
        boolean full) {
        if (intent <= 0L) return false;
        if (dictionary == null) return changes.isEmpty();
        return (!full || changes.size() == dictionary.size()) && dictionary.keySet()
            .containsAll(changes.keySet());
    }

    public static class Handler implements IMessageHandler<C2SRoamingChanges, IMessage> {

        @Override
        public IMessage onMessage(C2SRoamingChanges message, MessageContext ctx) {
            try {
                EntityPlayerMP sender = ctx.getServerHandler().playerEntity;
                if (sender == null || message == null || !message.parsed) {
                    return null;
                }
                final int modelKey = message.modelKey;
                final long intent = message.intentId;
                final boolean full = message.isFull();
                final Map<String, Double> changes = new HashMap<>(message.changes);
                // 存档数据是普通 map、handler 跑在 Netty 线程：写操作交给服务端线程，与相邻 EEP 写入口同一约定
                // （SetModelAndTexture / C2SConfigAction）。
                DeferredWork.server(() -> {
                    if (!ModelSession.syncRoaming(sender) || !ServerModelManager.isCurrentConnection(sender)) return;
                    ExtendedModelInfo selection = ExtendedModelInfo.get(sender);
                    // PlayerStateHandler.java:133-156 and CommittedSelection.java:70-71 require a live producer.
                    if (intent <= 0L || selection == null || selection.getSelectionIntent() != intent) {
                        return;
                    }
                    apply(sender, modelKey, full, changes);
                });
            } catch (Exception e) {
                ysmu.LOG.warn("Ignoring malformed YSM roaming-change packet", e);
            }
            return null;
        }

        /** 服务端线程：校验主体/模型/modelKey/条目，然后写存档并广播同 mode 的权威状态。 */
        private static void apply(EntityPlayerMP sender, int modelKey, boolean full, Map<String, Double> changes) {
            try {
                if (sender.isDead || sender.worldObj == null) {
                    return;
                }
                ExtendedModelInfo info = ExtendedModelInfo.get(sender);
                if (info == null || info.getModelId() == null) {
                    return;
                }
                ResourceLocation modelId = info.getModelId();
                ConfigDeclarations declarations = ServerModelManager.configDeclarationsFor(modelId);
                if (declarations == null) {
                    // 服务端没有该模型的声明快照：未知模型，或只在客户端本地注册的模型（移植特有 LocalModelLoader /
                    // /ysmclient 场景）。没有快照就无法回答"modelKey 是不是发送者当前模型的"，按上游"服务端只接受
                    // 自己 catalog 里的模型"的形态丢弃；这是契约 §8 第 3/4 条登记的移植边界。
                    return;
                }
                if (modelKey != declarations.roamingKey(modelId.toString())) {
                    // The 1.7 channel keys the projection by the selected model content as well as by intent.
                    return;
                }
                if (!validChanges(changes)) {
                    return;
                }
                ExtendedRoamingVariables store = ExtendedRoamingVariables.get(sender);
                if (store == null) {
                    return;
                }
                long intent = info.getSelectionIntent();
                if (!matchesDictionary(intent, store.valuesIfPresent(modelKey), changes, full)) return;
                if (full) {
                    store.replace(modelKey, changes);
                    S2CRoamingState.acceptFullBaseline(sender.getUniqueID(), modelKey, intent);
                } else {
                    // The complete selection establishes this intent and its dictionary before any patch.
                    if (!S2CRoamingState.hasFullBaseline(sender.getUniqueID(), modelKey, intent)) {
                        return;
                    }
                    store.apply(modelKey, changes);
                }
                // 把同一 mode 的权威状态广播给跟踪者 + 自己；FULL 时收件端整命名空间替换，DELTA 时合并。
                S2CRoamingState.broadcast(sender, modelKey, full, changes);
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to apply a YSM roaming change", e);
            }
        }

        /**
         * 服务端对消息内容的第二次校验（decoder 已经做过一次，这里按契约 §6.3 明文再确认）：条数 ≤128、后缀合规、
         * 值有限。任何一项失败都整包丢弃，不做部分写入。
         */
        private static boolean validChanges(Map<String, Double> changes) {
            if (changes == null || changes.size() > ModelRoamingLimits.MAX_VARIABLES_PER_MODEL) {
                return false;
            }
            for (Map.Entry<String, Double> entry : changes.entrySet()) {
                if (!ModelRoamingLimits.isAcceptableSuffix(entry.getKey()) || entry.getValue() == null
                    || !ModelRoamingLimits.isAcceptableValue(entry.getValue())) {
                    return false;
                }
            }
            return true;
        }
    }
}
