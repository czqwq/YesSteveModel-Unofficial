package com.fox.ysmu.network.message;

import static com.fox.ysmu.model.ServerModelManager.*;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.ResourceLocation;

import org.apache.commons.io.FileUtils;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.ModelAuthorization;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.util.UuidUtils;
import com.fox.ysmu.ysmu;
import com.google.common.collect.Lists;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import io.netty.buffer.ByteBuf;

public class SyncModelFiles implements IMessage {

    private static final int LEGACY_DIRECT_SEND_LIMIT = 1900 * 1024;
    private String[] md5Info;

    public SyncModelFiles() {}

    public SyncModelFiles(String[] md5Info) {
        this.md5Info = md5Info;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        // N-06: the count comes from the client. Compare it with the readable bytes before allocating, and
        // soft-fail (drop the packet) instead of throwing: an exception here would be turned into a kick by
        // FMLProxyPacket.processPacket -> rejectHandshake.
        int count = buf.readInt();
        if (count < 0 || count > buf.readableBytes()) {
            ysmu.LOG
                .warn("Ignoring malformed YSM model file list: count={}, readableBytes={}", count, buf.readableBytes());
            this.md5Info = null;
            return;
        }
        String[] parsed = new String[count];
        for (int i = 0; i < count; i++) {
            try {
                parsed[i] = ByteBufUtils.readUTF8String(buf);
            } catch (RuntimeException e) {
                ysmu.LOG.warn("Ignoring truncated YSM model file list at index {}: {}", i, e.toString());
                this.md5Info = null;
                return;
            }
        }
        this.md5Info = parsed;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        String[] safeMd5Info = this.md5Info == null ? new String[0] : this.md5Info;
        buf.writeInt(safeMd5Info.length);
        for (String md5 : safeMd5Info) {
            ByteBufUtils.writeUTF8String(buf, md5);
        }
    }

    /**
     * Whether {@code player} may be handed {@code internalModelId}'s bytes: the one asset gate both sync channels
     * apply before a model leaves the server, i.e. the port of upstream's asset admission.
     *
     * <p>
     * <b>Upstream.</b> {@code network/dispatch/ServerAssetTransfers.accept(ModelChunkRequest):234-243} reads
     * {@code ServerConfig.RESTRICTED_AUTH} ({@code config/ServerConfig.java:13,56-57}) and refuses the chunk when
     * {@code model/session/server/ServerModelSession.canRequest(modelId, AssetRef.Kind.CHUNK, restrictedAuth):205-221}
     * says no, which is exactly: the switch is on, the model is neither {@code PUBLIC} nor granted, and it is not the
     * model an operator force-set on this player ({@code ignoresGrantsFor}, {@code :219-220}). With the switch off -
     * upstream's and this port's default - every request passes, and that is what lets every client render other
     * players' models. The presentation half of upstream's gate ({@code :299,447} still serves {@code PREVIEW} and
     * {@code ICON}) has no counterpart here: this port's presentation travels inside the model payload, so there is no
     * smaller unit to allow - recorded in {@code .agent/phase53-model-authorization.md}.
     * </p>
     *
     * <p>
     * <b>Callers.</b> {@code SyncModelFiles.Handler.createModelTransfer} (the legacy cache file and its
     * {@code RequestLoadModel} reply) and {@code network/sync/OpenYsmModelSyncServer} (the 17 index and its packet-05
     * payload). {@code internalModelId} is the identity both of them hold: a
     * {@link com.fox.ysmu.model.ServerModelManager#CACHE_NAME_INFO} key in the legacy channel and
     * {@code OpenYsmSyncInfo.getModelId()} in the 17 channel - the internal id
     * {@code ModelAuthorization.allRegisteredModelIds} wraps in {@code ysmu:}, so the id is rebuilt the same way here
     * and {@code ServerModelManager.accessOf} resolves the model's winning source root.
     * </p>
     */
    public static boolean mayTransferAssets(EntityPlayer player, String internalModelId) {
        ResourceLocation modelId = new ResourceLocation(ysmu.MODID, internalModelId);
        ExtendedModelInfo selection = ExtendedModelInfo.get(player);
        return mayTransferAssets(
            Config.RESTRICTED_AUTH,
            ModelAuthorization.grantsOf(player),
            internalModelId,
            selection != null && selection.ignoresGrantsFor(modelId));
    }

    /**
     * The same decision with the player-owned inputs already resolved, so a unit JVM can pin it without a server
     * ({@code network/ModelAssetGateTest}): {@code grants} is {@link ModelAuthorization#grantsOf(EntityPlayer)}, and
     * {@code null} means the grant table was never attached rather than "no grants" - see
     * {@code api/ModelAuthorization.canSelect} for why that must not refuse.
     */
    public static boolean mayTransferAssets(boolean restrictedAuth, @Nullable Set<ResourceLocation> grants,
        String internalModelId, boolean ignoresGrants) {
        return ModelAuthorization.canRequest(
            restrictedAuth,
            grants,
            internalModelId == null ? null : new ResourceLocation(ysmu.MODID, internalModelId),
            ignoresGrants);
    }

    /**
     * Handles the client's answer to {@code RequestSyncModel}: it claims which cache files it already has.
     * <p>
     * phase78 评审 RB-2（{@code .agent/phase78-review.md}）：{@code /ysm reload} 会让客户端先清掉 roaming 副本与上报
     * 资格（客户端 {@code prepareModelSync} → {@code clearRuntimeModelCaches} 清
     * {@code ClientRoamingStore}/{@code ClientRoamingKeys}），而服务端 reload 只重发 {@code RequestSyncModel}，没有
     * 任何后续 FULL——本会话的客户端于是永远不满足权威门，roaming 设置被清成包默认且不再持久化，直到 relog。修复是
     * 把这条回复当作"重新同步的一次机会"：处理完文件清单后，按同一 EEP/声明把该玩家的权威 FULL 推回去（
     * {@link S2CRoamingState#broadcastFull} 幂等，登录同步时多这一包也无害）。玩家授权和模型目录快照在服务端线程
     * 读取，密码、磁盘读取和文件包发送随后由后台线程及共享 dispatcher 完成。
     */
    public static class Handler implements IMessageHandler<SyncModelFiles, IMessage> {

        @Override
        public IMessage onMessage(SyncModelFiles message, MessageContext ctx) {
            EntityPlayerMP sender = ctx.getServerHandler().playerEntity;
            if (sender == null || message.md5Info == null) {
                return null;
            }
            String[] claimed = Arrays.copyOf(message.md5Info, message.md5Info.length);
            // Player authorization grants and the model indexes are server-thread-owned. Snapshot the transfer job
            // there, then do password IO/encryption and all file/packet work on workers. The one server-tick hop is
            // only for reading owner-thread state; packet batches are sent continuously by the dispatcher.
            try {
                DeferredWork.server(() -> {
                    try {
                        LegacyTransfer transfer = createModelTransfer(claimed, sender);
                        ThreadTools.THREAD_POOL.submit(() -> syncToPlayer(transfer, sender));
                    } catch (Exception e) {
                        ysmu.LOG.warn("Failed to schedule YSM model sync for " + sender.getCommandSenderName(), e);
                    }
                    // RB-2: re-establish roaming authority after the player's current sync request.
                    try {
                        S2CRoamingState.broadcastFull(sender);
                    } catch (Exception e) {
                        ysmu.LOG.warn("Failed to resend the YSM roaming state after a model sync", e);
                    }
                });
            } catch (RuntimeException e) {
                ysmu.LOG.warn("Failed to schedule YSM model sync for " + sender.getCommandSenderName(), e);
            }
            return null;
        }

        private void syncToPlayer(LegacyTransfer transfer, EntityPlayerMP sender) {
            try {
                if (!sendPassword(sender)) {
                    // Without the password every RequestLoadModel would burn its full retry budget and then drop
                    // the model, so skip the whole round instead.
                    return;
                }
                ServerModelTransferExecutor.execute(sender, transfer);
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread()
                        .interrupt();
                }
                ysmu.LOG.warn("Failed to start YSM legacy model sync for " + sender.getCommandSenderName(), e);
            }
        }

        /** Builds an immutable per-round transfer snapshot while called from the server thread. */
        private LegacyTransfer createModelTransfer(String[] md5Info, EntityPlayerMP sender) {
            // One channel per model, which is the shape upstream has. A model the OpenYSM channel carries must not
            // also be delivered here: for a folder pack the two channels adapt the same source differently - the
            // baked side re-emits the JSON pretty printed with the pack's floats widened to doubles, 3,021,214 bytes
            // of geometry against 9,010,817 for wine_fox/05_magical - so the content-signature dedupe in
            // ClientModelManager cannot see that they are the same model. It registered twice per session, and each
            // re-registration parked the geometry it had just published, leaving the built-in default up for about a
            // second: the flicker.
            //
            // Only models the OpenYSM index really carries are skipped, and only while that channel is enabled.
            // Built-in models and every model OpenYsmFormat cannot produce a payload for stay legacy-only, which is
            // what ServerModelManager's sync notes require; with the protocol off nothing changes at all.
            boolean openYsmOwnsModels = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL;
            // Authorization (RestrictedAuth): a restricted model this player may not receive is dropped here, before
            // the md5 list exists, so it is excluded from BOTH halves below - the RequestLoadModel reply ("you already
            // have it, load it": the client decrypts its own cached file and registers that model,
            // RequestLoadModel.java:202-221) and the file/chunk send. Upstream refuses the same moment
            // (ServerAssetTransfers.java:234-243 -> ServerModelSession.canRequest:205-221); with the switch off, the
            // default, the predicate is true for every model and this round is byte-identical to before.
            // D-01 (network侧): filter through the shared "well-formed cache file name" predicate and drop null
            // md5 entries. A null md5 would otherwise reach CACHE_SERVER.resolve(null) and NPE inside the send task.
            Collection<String> cache = CACHE_NAME_INFO.entrySet()
                .stream()
                .filter(entry -> mayTransferAssets(sender, entry.getKey()))
                .filter(entry -> !(openYsmOwnsModels && OPEN_YSM_SYNC_INFO.containsKey(entry.getKey())))
                .map(
                    entry -> entry.getValue()
                        .getMd5())
                .filter(ServerModelInfo::hasWellFormedCacheFileName)
                .collect(Collectors.toList());
            List<String> loadFromClientCache = Lists.newArrayList();
            // 评审 15：旧路径对每个客户端 md5 做 cache.contains（List 线性）再 output.remove（又一次线性）。
            Set<String> advertised = new HashSet<>(cache);
            Set<String> stillMissing = new LinkedHashSet<>(cache);
            for (String md5 : md5Info) {
                if (md5 != null && advertised.contains(md5)) {
                    stillMissing.remove(md5);
                    loadFromClientCache.add(md5);
                }
            }
            List<String> output = Lists.newArrayList(stillMissing);
            return new LegacyTransfer(sender, loadFromClientCache, output);
        }

        private static final class LegacyTransfer implements ServerModelTransferExecutor.TransferJob {

            private final EntityPlayerMP sender;
            private final List<String> loadFromClientCache;
            private final List<String> missingCacheFiles;
            private int loadIndex;
            private int fileIndex;
            private String currentMd5;
            private File currentFile;
            private RandomAccessFile input;
            private long fileLength;
            private int offset;

            private LegacyTransfer(EntityPlayerMP sender, List<String> loadFromClientCache,
                List<String> missingCacheFiles) {
                this.sender = sender;
                this.loadFromClientCache = Lists.newArrayList(loadFromClientCache);
                this.missingCacheFiles = Lists.newArrayList(missingCacheFiles);
            }

            @Override
            public boolean isCancelled() {
                return !NetworkHandler.isChannelOpen(sender);
            }

            @Override
            public ServerModelTransferExecutor.StepResult sendNextFragment(int writablePayloadBytes)
                throws IOException {
                while (loadIndex < loadFromClientCache.size()) {
                    String md5 = loadFromClientCache.get(loadIndex++);
                    NetworkHandler.sendToClientPlayer(new RequestLoadModel(md5), sender);
                    return ServerModelTransferExecutor.StepResult.sent(64);
                }

                while (fileIndex < missingCacheFiles.size()) {
                    String md5 = missingCacheFiles.get(fileIndex);
                    try {
                        if (input == null && !openFile(md5)) {
                            fileIndex++;
                            continue;
                        }

                        if (fileLength <= LEGACY_DIRECT_SEND_LIMIT && fileLength <= writablePayloadBytes) {
                            byte[] data = new byte[(int) fileLength];
                            input.seek(0);
                            input.readFully(data);
                            NetworkHandler.sendToClientPlayer(new SendModelFile(data), sender);
                            advanceFile();
                            return ServerModelTransferExecutor.StepResult.sent(data.length + 4);
                        }

                        int chunkLength = (int) Math.min(
                            Math.min(SendModelFileChunk.MAX_CHUNK_BYTES, writablePayloadBytes),
                            fileLength - offset);
                        if (chunkLength <= 0) {
                            return ServerModelTransferExecutor.StepResult.yield();
                        }
                        byte[] chunk = new byte[chunkLength];
                        input.seek(offset);
                        input.readFully(chunk);
                        NetworkHandler.sendToClientPlayer(
                            new SendModelFileChunk(currentMd5, (int) fileLength, offset, chunk),
                            sender);
                        offset += chunkLength;
                        if (offset >= fileLength) {
                            if (input.read() != -1) {
                                throw new IOException("YSM server cache file grew while being sent: " + currentFile);
                            }
                            advanceFile();
                        }
                        return ServerModelTransferExecutor.StepResult.sent(chunkLength + 64);
                    } catch (IOException fileFailure) {
                        ysmu.LOG.warn("Failed to read YSM server model cache file " + md5, fileFailure);
                        abandonCurrentFile();
                        return ServerModelTransferExecutor.StepResult.yield();
                    }
                }
                return ServerModelTransferExecutor.StepResult.complete();
            }

            private boolean openFile(String md5) throws IOException {
                currentMd5 = md5;
                currentFile = CACHE_SERVER.resolve(md5)
                    .toFile();
                fileLength = currentFile.length();
                if (!currentFile.isFile() || fileLength > Integer.MAX_VALUE) {
                    ysmu.LOG.warn(
                        "Skipping unavailable or oversized YSM legacy model cache file {} ({} bytes)",
                        md5,
                        fileLength);
                    return false;
                }
                input = new RandomAccessFile(currentFile, "r");
                offset = 0;
                if (fileLength > LEGACY_DIRECT_SEND_LIMIT && Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SYNC) {
                    ysmu.LOG.info(
                        "Sending large YSM legacy model cache {} in fair chunks: size={} bytes, maxChunk={} bytes",
                        md5,
                        fileLength,
                        SendModelFileChunk.MAX_CHUNK_BYTES);
                }
                return true;
            }

            private void advanceFile() throws IOException {
                if (input != null) {
                    input.close();
                    input = null;
                }
                currentMd5 = null;
                currentFile = null;
                fileLength = 0;
                offset = 0;
                fileIndex++;
            }

            private void abandonCurrentFile() {
                if (input != null) {
                    try {
                        input.close();
                    } catch (IOException closeFailure) {
                        ysmu.LOG.warn("Failed to close YSM server model cache file " + currentMd5, closeFailure);
                    }
                }
                input = null;
                currentMd5 = null;
                currentFile = null;
                fileLength = 0;
                offset = 0;
                fileIndex++;
            }

            @Override
            public void failed(Throwable failure) {
                ysmu.LOG.warn("Failed to send YSM legacy model cache to " + sender.getCommandSenderName(), failure);
            }

            @Override
            public void close() throws IOException {
                if (input != null) {
                    input.close();
                    input = null;
                }
            }
        }

        /**
         * N-01: sends the password synchronously on the legacy sync worker before it enqueues any RequestLoadModel
         * work. This happens-before edge plus the single per-connection dispatcher keeps the password ahead of those
         * cache-load requests without scheduling either operation on the Minecraft server thread.
         */
        private boolean sendPassword(EntityPlayerMP sender) {
            try {
                byte[] password = FileUtils.readFileToByteArray(PASSWORD_FILE.toFile());
                UUID playerId = sender.getUniqueID();
                byte[] uuid = UuidUtils.asBytes(playerId);
                byte[] output = EncryptTools.encryptPassword(uuid, password);
                // The client must receive the password blob before RequestLoadModel can decrypt cached files.
                NetworkHandler.sendToClientPlayer(new SendModelPassword(playerId, output), sender);
                return true;
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to send YSM model sync password to " + sender.getCommandSenderName(), e);
                return false;
            }
        }
    }
}
