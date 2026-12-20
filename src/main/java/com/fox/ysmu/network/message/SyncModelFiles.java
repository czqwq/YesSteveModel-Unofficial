package com.fox.ysmu.network.message;

import static com.fox.ysmu.model.ServerModelManager.*;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.annotation.Nullable;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.ResourceLocation;

import org.apache.commons.io.FileUtils;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.ModelAuthorization;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.model.ServerPreviews;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.network.ModelSession;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.Fragment;
import com.fox.ysmu.util.DeferredWork;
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

    /** Both transports apply the same authorization when a transfer is admitted. */
    public static boolean mayTransferAssets(EntityPlayer player, String internalModelId) {
        return !Config.RESTRICTED_AUTH
            || ModelAuthorization.maySelect(player, new ResourceLocation(ysmu.MODID, internalModelId));
    }

    /** Retained for older callers. An administrative assignment cannot replace a grant. */
    @Deprecated
    public static boolean mayTransferAssets(boolean restrictedAuth, @Nullable Set<ResourceLocation> grants,
        String internalModelId, boolean ignored) {
        return ModelAuthorization.canRequest(
            restrictedAuth,
            grants,
            internalModelId == null ? null : new ResourceLocation(ysmu.MODID, internalModelId));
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
            var connection = ctx.getServerHandler();
            if (connection.playerEntity == null || message.md5Info == null) {
                return null;
            }
            String[] claimed = Arrays.copyOf(message.md5Info, message.md5Info.length);
            // Player authorization grants and the model indexes are server-thread-owned. Snapshot the transfer job
            // there, then do password IO/encryption and all file/packet work on workers. The one server-tick hop is
            // only for reading owner-thread state; packet batches are sent continuously by the dispatcher.
            try {
                DeferredWork.server(() -> {
                    EntityPlayerMP sender = currentPlayerFor(connection);
                    if (sender == null || !ModelSession.active(sender)) return;
                    try {
                        LegacyTransfer transfer = createModelTransfer(claimed, sender);
                        syncToPlayer(transfer, sender);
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
                ysmu.LOG.warn("Failed to schedule YSM model sync", e);
            }
            return null;
        }

        private void syncToPlayer(LegacyTransfer transfer, EntityPlayerMP sender) {
            // ResourceDispatchWorker.java:93-158. The password and its dependent cache stream
            // are an indivisible admission. Neither opens a file before responsibility transfers.
            if (!ServerModelTransferExecutor.enqueue(sender, List.of(new Password(transfer), transfer))) {
                ysmu.LOG.debug("Legacy model sync was not admitted for {}", sender.getCommandSenderName());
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
            var stillMissing = new LinkedHashMap<String, LegacyCatalogEntry>();
            for (var entry : CACHE_NAME_INFO.entrySet()) {
                var name = entry.getKey();
                if (!mayTransferAssets(sender, name) || openYsmOwnsModels && OPEN_YSM_SYNC_INFO.containsKey(name)) {
                    continue;
                }
                String md5 = entry.getValue()
                    .getMd5();
                if (ServerModelInfo.hasWellFormedCacheFileName(md5)) {
                    stillMissing.put(md5, new LegacyCatalogEntry(md5, registeredLocation(name)));
                }
            }
            List<LegacyCatalogEntry> loadFromClientCache = Lists.newArrayList();
            for (String md5 : md5Info) {
                var hit = stillMissing.remove(md5);
                if (hit != null) loadFromClientCache.add(hit);
            }
            return new LegacyTransfer(sender, loadFromClientCache, Lists.newArrayList(stillMissing.values()));
        }

        private static final class LegacyTransfer implements ServerModelTransferExecutor.TransferJob {

            private final EntityPlayerMP sender;
            private final List<LegacyCatalogEntry> loadFromClientCache;
            private final List<LegacyCatalogEntry> missingCacheFiles;
            private final Object catalog = catalogIdentity();
            private final ModelSession.ContentPolicy policy;
            private final Runnable published;
            private int loadIndex;
            private int fileIndex;
            private String currentMd5;
            private File currentFile;
            private RandomAccessFile input;
            private long fileLength;
            private int offset;

            private LegacyTransfer(EntityPlayerMP sender, List<LegacyCatalogEntry> loadFromClientCache,
                List<LegacyCatalogEntry> missingCacheFiles) {
                this.sender = sender;
                this.policy = ModelSession.contentPolicy(sender);
                this.loadFromClientCache = Lists.newArrayList(loadFromClientCache);
                this.missingCacheFiles = Lists.newArrayList(missingCacheFiles);
                this.published = ServerPreviews.publication(sender, false);
            }

            @Override
            public boolean isCancelled() {
                return catalog != catalogIdentity() || policy != ModelSession.contentPolicy(sender)
                    || !ModelSession.active(sender);
            }

            @Override
            public Fragment buildFragment(int maxFrameBytes) throws IOException {
                // Frame lengths include the FML discriminator. Validated MD5 names always fit a one-byte length.
                if (loadIndex < loadFromClientCache.size()) {
                    var entry = loadFromClientCache.get(loadIndex);
                    int size = 2 + entry.fileName()
                        .length() + addressBytes(entry);
                    return new Fragment(size, false, () -> {
                        NetworkHandler
                            .sendToClientPlayer(new RequestLoadModel(entry.fileName(), entry.location()), sender);
                        loadIndex++;
                        return true;
                    });
                }

                while (fileIndex < missingCacheFiles.size()) {
                    var entry = missingCacheFiles.get(fileIndex);
                    String md5 = entry.fileName();
                    try {
                        if (input == null && !openFile(md5)) {
                            fileIndex++;
                            continue;
                        }
                        int address = addressBytes(entry);
                        boolean direct = offset == 0 && fileLength <= LEGACY_DIRECT_SEND_LIMIT
                            && fileLength <= maxFrameBytes - 5 - address;
                        int header = (direct ? 5 : 14 + md5.length()) + address;
                        int length = direct ? (int) fileLength
                            : (int) Math.min(
                                Math.min(SendModelFileChunk.MAX_CHUNK_BYTES, maxFrameBytes - header),
                                fileLength - offset);
                        if (length <= 0) throw new IllegalStateException("Channel cannot fit a legacy cache fragment");
                        byte[] data = new byte[length];
                        input.seek(offset);
                        input.readFully(data);
                        if (offset + length == fileLength && input.read() != -1)
                            throw new IOException("YSM server cache file grew while being sent: " + currentFile);
                        IMessage message = direct ? new SendModelFile(data, entry.location())
                            : new SendModelFileChunk(currentMd5, (int) fileLength, offset, data, entry.location());
                        return new Fragment(length + header, false, () -> {
                            NetworkHandler.sendToClientPlayer(message, sender);
                            offset += length;
                            if (offset == fileLength) advanceFile();
                            return true;
                        });
                    } catch (IOException fileFailure) {
                        ysmu.LOG.warn("Failed to read YSM server model cache file " + md5, fileFailure);
                        abandonCurrentFile();
                    }
                }
                if (!isCancelled()) published.run();
                return null;
            }

            private static int addressBytes(LegacyCatalogEntry entry) {
                int length = entry.location() == null ? 0
                    : entry.location()
                        .value()
                        .getBytes(StandardCharsets.UTF_8).length;
                return ByteBufUtils.varIntByteCount(length) + length;
            }

            private boolean openFile(String md5) throws IOException {
                currentMd5 = md5;
                currentFile = CACHE_SERVER.resolve(md5)
                    .toFile();
                fileLength = currentFile.length();
                if (!currentFile.isFile() || fileLength <= 0 || fileLength > Integer.MAX_VALUE) {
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

        /** Disk IO and packet production happen only on the dispatcher, never on a server tick. */
        private record Password(LegacyTransfer transfer) implements ServerModelTransferExecutor.TransferJob {

            @Override
            public boolean isCancelled() {
                return transfer.isCancelled();
            }

            @Override
            public Fragment buildFragment(int maxFrameBytes) throws Exception {
                byte[] password = FileUtils.readFileToByteArray(PASSWORD_FILE.toFile());
                UUID playerId = transfer.sender.getUniqueID();
                byte[] output = EncryptTools.encryptPassword(UuidUtils.asBytes(playerId), password);
                return new Fragment(21 + output.length, true, () -> {
                    NetworkHandler.sendToClientPlayer(new SendModelPassword(playerId, output), transfer.sender);
                    return true;
                });
            }

            @Override
            public void failed(Throwable failure) {
                transfer.failed(failure);
            }

            @Override
            public void close() {}
        }
    }
}
