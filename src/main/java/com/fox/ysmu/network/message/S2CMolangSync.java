package com.fox.ysmu.network.message;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.molang.EntityQueryScope;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.animation.molang.YsmSyncFunction;
import com.fox.ysmu.client.audio.MolangSoundContext;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.data.selection.PendingRemoteReplay;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;
import software.bernie.geckolib3.resource.GeckoLibCache;

/**
 * A-16: the server's echo of a {@code ysm.sync(...)} call, delivered to every client that can see the entity. Running
 * the model's {@code @sync} script with these values is what makes a pack's custom event reach all viewers
 * (upstream: {@code network/forge/ControlHandler.java:160-172} → {@code CustomPlayerEntity#molangSync}).
 */
public class S2CMolangSync implements IMessage {

    private int entityId;
    private double[] values = new double[0];
    private long intentId;
    private ResourceLocation modelId;
    private boolean parsed;

    public S2CMolangSync() {}

    public S2CMolangSync(int entityId, long intentId, ResourceLocation modelId, double[] values) {
        this.entityId = entityId;
        this.intentId = intentId;
        this.modelId = modelId;
        this.values = values.clone();
        parsed = true;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        parsed = false;
        try {
            entityId = buf.readInt();
            intentId = buf.readLong();
            String model = ByteBufUtils.readUTF8String(buf);
            int count = buf.readInt();
            if (entityId < 0 || intentId <= 0
                || model.isEmpty()
                || model.length() > 1024
                || count < 0
                || count > C2SMolangSync.MAX_VALUES
                || buf.readableBytes() != count * 8) {
                return;
            }
            double[] decoded = new double[count];
            for (int i = 0; i < count; i++) {
                decoded[i] = (float) buf.readDouble();
                if (!Double.isFinite(decoded[i])) {
                    return;
                }
            }
            modelId = new ResourceLocation(model);
            values = decoded;
            parsed = true;
        } catch (RuntimeException invalid) {
            ysmu.LOG.warn("Ignoring malformed YSM molang-sync broadcast", invalid);
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeInt(this.entityId);
        buf.writeLong(intentId);
        ByteBufUtils.writeUTF8String(buf, modelId.toString());
        int count = Math.min(values.length, C2SMolangSync.MAX_VALUES);
        buf.writeInt(count);
        for (int i = 0; i < count; i++) {
            buf.writeDouble(values[i]);
        }
    }

    public static class Handler implements IMessageHandler<S2CMolangSync, IMessage> {

        @Override
        public IMessage onMessage(final S2CMolangSync message, MessageContext ctx) {
            // N-10: guard the handler body; an exception here would be turned into a disconnect by FML.
            try {
                if (!message.parsed) {
                    return null;
                }
                var connection = ctx.getClientHandler()
                    .getNetworkManager();
                // ClientPlayerStateHandler.java:61-68. PendingRemoteReplay still requires the selected
                // intent and matching installed model before the script can run.
                ServerSwitchState.submitPlayerState(connection, () -> {
                    var mc = Minecraft.getMinecraft();
                    if (mc.theWorld == null || mc.thePlayer != null && message.entityId == mc.thePlayer.getEntityId())
                        return;
                    PendingRemoteReplay.enqueue(
                        message.entityId,
                        message.intentId,
                        message.modelId,
                        (subject, trace) -> deliver(subject, trace, message));
                });
            } catch (Exception e) {
                ysmu.LOG.warn("Ignoring malformed YSM molang-sync broadcast", e);
            }
            return null;
        }

        private static void deliver(EntityPlayer subject, TraceContext trace, S2CMolangSync message) {
            // ClientRoamingSession.java:235-306 dispatches each event with the selected player's own installation.
            // Tick delivery has no renderer scope. Bind actor, functions and variables for the callback.
            var main = ModelIdUtil.getMainId(message.modelId);
            try (var functions = new PackUserFunctions.Scope(main);
                var producer = YsmSyncFunction.withoutPlayer();
                var scope = MolangPhysicsRuntime.pushScope(subject, main);
                var sound = MolangSoundContext.push(subject, subject, main, null, false, true);
                var queries = EntityQueryScope.publishForRead(GeckoLibCache.getInstance().parser, subject)) {
                PackUserFunctions.dispatchSync(
                    main,
                    message.values,
                    trace,
                    subject.getUniqueID()
                        .toString());
            } catch (RuntimeException | LinkageError failure) {
                ysmu.LOG.warn("YSM molang-sync script failed", failure);
            }
        }
    }
}
