package com.fox.ysmu.network.message;

import net.minecraft.client.Minecraft;

import com.fox.ysmu.client.ClientReloadProgress;
import com.fox.ysmu.model.ReloadProgress;
import com.fox.ysmu.model.ReloadProgress.Mode;
import com.fox.ysmu.model.ReloadProgress.Phase;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import io.netty.buffer.ByteBuf;

/** Owner-requested reload presentation; the observation follows upstream CatalogScanProgress.java:3-11. */
public final class S2CReloadProgress implements IMessage {

    private ReloadProgress progress;

    public S2CReloadProgress() {}

    public S2CReloadProgress(ReloadProgress progress) {
        this.progress = progress;
    }

    public ReloadProgress progress() {
        return progress;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        progress = null;
        try {
            if (buf.readableBytes() != 26) return;
            int mode = buf.readUnsignedByte();
            int phase = buf.readUnsignedByte();
            int processed = buf.readInt(), total = buf.readInt(), reused = buf.readInt(), loaded = buf.readInt();
            long elapsed = buf.readLong();
            if (mode >= Mode.values().length || phase >= Phase.values().length
                || processed < 0
                || total < -1
                || reused < 0
                || loaded < 0
                || elapsed < 0
                || total >= 0 && (processed > total || reused > total)) return;
            progress = new ReloadProgress(
                Mode.values()[mode],
                Phase.values()[phase],
                processed,
                total,
                reused,
                loaded,
                elapsed);
        } catch (Exception failure) {
            ysmu.LOG.warn("Ignoring malformed model reload progress", failure);
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeByte(
            progress.mode()
                .ordinal());
        buf.writeByte(
            progress.phase()
                .ordinal());
        buf.writeInt(progress.processed());
        buf.writeInt(progress.total());
        buf.writeInt(progress.reused());
        buf.writeInt(progress.loaded());
        buf.writeLong(progress.elapsedMillis());
    }

    public static final class Handler implements IMessageHandler<S2CReloadProgress, IMessage> {

        @Override
        @SideOnly(Side.CLIENT)
        public IMessage onMessage(S2CReloadProgress message, MessageContext ctx) {
            if (message.progress == null) return null;
            try {
                var connection = ctx.getClientHandler();
                DeferredWork.client(() -> {
                    if (Minecraft.getMinecraft()
                        .getNetHandler() == connection) {
                        ClientReloadProgress.accept(message.progress);
                    }
                });
            } catch (Exception failure) {
                ysmu.LOG.warn("Failed to receive model reload progress", failure);
            }
            return null;
        }
    }
}
