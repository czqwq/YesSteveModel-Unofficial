package com.fox.ysmu.network.message;

import static com.fox.ysmu.model.ServerModelManager.*;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

import javax.annotation.Nullable;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.util.ResourceLocation;

import org.apache.commons.io.FileUtils;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.ModelAuthorization;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.eep.ExtendedModelInfo;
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
    private List<String> md5Info = List.of();

    public SyncModelFiles() {}

    public SyncModelFiles(String[] md5Info) {
        this.md5Info = md5Info == null ? List.of() : List.of(md5Info);
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        md5Info = LegacyCatalogEntry.readNames(buf);
        if (md5Info == null) ysmu.LOG.warn("Ignoring malformed YSM legacy cache reply");
    }

    @Override
    public void toBytes(ByteBuf buf) {
        LegacyCatalogEntry.writeNames(buf, md5Info);
    }

    /**
     * ServerAssetTransfers.java:234-243 and ServerModelSession.java:205-221. Build the offer and re-evaluate
     * it when admitting a reply. A previous grant or a cached file never authorizes a model on its own.
     * The channel selection matters even for hits. The legacy and OpenYSM serializers emit different JSON
     * for the same folder and publishing both would repeatedly displace the already installed geometry.
     */
    static Map<String, LegacyCatalogEntry> authorizedCatalog(EntityPlayer sender) {
        return authorizedCatalog(
            CACHE_NAME_INFO,
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL ? OPEN_YSM_SYNC_INFO.keySet() : Set.of(),
            name -> mayTransferAssets(sender, name));
    }

    static Map<String, LegacyCatalogEntry> authorizedCatalog(Map<String, ServerModelInfo> registered,
        Set<String> openYsm, Predicate<String> permitted) {
        var catalog = new LinkedHashMap<String, LegacyCatalogEntry>();
        // BuiltinModelCatalog.java:57-70. The resident default belongs to the local animation contract.
        String intrinsic = ExtendedModelInfo.intrinsicDefaultModelId()
            .getResourcePath();
        for (var entry : registered.entrySet()) {
            var name = entry.getKey();
            if (name.equals(intrinsic) || openYsm.contains(name) || !permitted.test(name)) continue;
            // AssetContainerConstant.java:12 and ClientAssetTransfer.java:779-803. A 1.7 legacy cache
            // is one resource. Only use the scan's known length here. The worker also checks the actual file.
            var info = entry.getValue();
            if (info.getCacheFileSize() > ServerModelInfo.MAX_CACHE_FILE_BYTES) continue;
            String md5 = info.getMd5();
            if (ServerModelInfo.hasWellFormedCacheFileName(md5))
                catalog.put(md5.toUpperCase(Locale.ROOT), new LegacyCatalogEntry(md5, registeredLocation(name)));
        }
        return catalog;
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
            List<String> claimed = message.md5Info;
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
        private LegacyTransfer createModelTransfer(List<String> md5Info, EntityPlayerMP sender) {
            var stillMissing = authorizedCatalog(sender);
            List<LegacyCatalogEntry> loadFromClientCache = Lists.newArrayList();
            for (String md5 : md5Info) {
                var hit = stillMissing.remove(md5);
                if (hit != null) loadFromClientCache.add(new LegacyCatalogEntry(md5, hit.location()));
            }
            return new LegacyTransfer(sender, loadFromClientCache, Lists.newArrayList(stillMissing.values()));
        }

        private static final class LegacyTransfer implements ServerModelTransferExecutor.TransferJob {

            private final EntityPlayerMP sender;
            private final LegacyFrames frames;
            private final Object catalog = catalogIdentity();
            private final ModelSession.ContentPolicy policy;
            private final Runnable published;

            private LegacyTransfer(EntityPlayerMP sender, List<LegacyCatalogEntry> loadFromClientCache,
                List<LegacyCatalogEntry> missingCacheFiles) {
                this.sender = sender;
                this.policy = ModelSession.contentPolicy(sender);
                this.frames = new LegacyFrames(
                    CACHE_SERVER,
                    message -> NetworkHandler.sendToClientPlayer(message, sender),
                    loadFromClientCache,
                    missingCacheFiles);
                this.published = ServerPreviews.publication(sender, false);
            }

            @Override
            public boolean isCancelled() {
                return catalog != catalogIdentity() || policy != ModelSession.contentPolicy(sender)
                    || !ModelSession.active(sender);
            }

            @Override
            public Fragment buildFragment(int maxFrameBytes) {
                var frame = frames.buildFragment(maxFrameBytes);
                if (frame == null && !isCancelled()) published.run();
                return frame;
            }

            @Override
            public void failed(Throwable failure) {
                ysmu.LOG.warn("Failed to send YSM legacy model cache to " + sender.getCommandSenderName(), failure);
            }

            @Override
            public void close() throws IOException {
                frames.close();
            }
        }

        /**
         * ResourceDispatchWorker.java:269-351. The 1.7 dispatcher batches independent files into one job.
         * A frame that cannot fit retires only its own file. Backpressure can rebuild the pending frame,
         * so only a submitted frame consumes bytes or a fragment record.
         */
        static final class LegacyFrames implements AutoCloseable {

            private final Path cache;
            private final Consumer<IMessage> send;
            private final List<LegacyCatalogEntry> loadFromClientCache;
            private final List<LegacyCatalogEntry> missingCacheFiles;
            private int loadIndex;
            private int fileIndex;
            private String currentMd5;
            private File currentFile;
            private RandomAccessFile input;
            private long fileLength;
            private int offset;
            private int submittedChunks;

            LegacyFrames(Path cache, Consumer<IMessage> send, List<LegacyCatalogEntry> loadFromClientCache,
                List<LegacyCatalogEntry> missingCacheFiles) {
                this.cache = cache;
                this.send = send;
                this.loadFromClientCache = List.copyOf(loadFromClientCache);
                this.missingCacheFiles = List.copyOf(missingCacheFiles);
            }

            Fragment buildFragment(int maxFrameBytes) {
                // Frame lengths include the FML discriminator. Validated MD5 names always fit a one-byte length.
                while (loadIndex < loadFromClientCache.size()) {
                    var entry = loadFromClientCache.get(loadIndex);
                    int address = addressBytes(entry);
                    int size = 2 + entry.fileName()
                        .length() + address;
                    if (address < 0 || size > maxFrameBytes) {
                        ysmu.LOG.warn("Skipping YSM legacy cache hit {} beyond the channel limit", entry.fileName());
                        loadIndex++;
                        continue;
                    }
                    return new Fragment(size, false, () -> {
                        send.accept(new RequestLoadModel(entry.fileName(), entry.location()));
                        loadIndex++;
                        return true;
                    });
                }

                while (fileIndex < missingCacheFiles.size()) {
                    var entry = missingCacheFiles.get(fileIndex);
                    String md5 = entry.fileName();
                    try {
                        int address = addressBytes(entry);
                        if (address < 0) {
                            ysmu.LOG.warn("Skipping YSM legacy file {} with an unencodable address", md5);
                            advanceFile();
                            continue;
                        }
                        if (input == null && !openFile(md5)) {
                            advanceFile();
                            continue;
                        }
                        boolean direct = offset == 0 && fileLength <= LEGACY_DIRECT_SEND_LIMIT
                            && fileLength <= maxFrameBytes - 5 - address;
                        int header = (direct ? 5 : 14 + md5.length()) + address;
                        // RangePacket.java:83-113 and ClientAssetTransfer.java:78,365-390. The 1.7 frame
                        // size varies with the channel watermark and address. Recheck the remaining
                        // record budget before reading or sending a prefix the client cannot finish.
                        int capacity = Math.min(SendModelFileChunk.MAX_CHUNK_BYTES, maxFrameBytes - header);
                        int records = SendModelFileChunk.MAX_FRAGMENT_RECORDS - submittedChunks;
                        long remaining = fileLength - offset;
                        if (!direct && (capacity <= 0 || remaining > (long) capacity * records)) {
                            ysmu.LOG.warn(
                                "Skipping YSM legacy file {} with {} bytes left for {} records at {} bytes per frame",
                                md5,
                                remaining,
                                records,
                                maxFrameBytes);
                            advanceFile();
                            continue;
                        }
                        int length = direct ? (int) fileLength : (int) Math.min(capacity, remaining);
                        byte[] data = new byte[length];
                        input.seek(offset);
                        input.readFully(data);
                        if (offset + length == fileLength && input.read() != -1)
                            throw new IOException("YSM server cache file grew while being sent: " + currentFile);
                        IMessage message = direct ? new SendModelFile(data, entry.location())
                            : new SendModelFileChunk(currentMd5, (int) fileLength, offset, data, entry.location());
                        return new Fragment(length + header, false, () -> {
                            send.accept(message);
                            if (!direct) submittedChunks++;
                            offset += length;
                            if (offset == fileLength) advanceFile();
                            return true;
                        });
                    } catch (IOException fileFailure) {
                        ysmu.LOG.warn("Failed to read YSM server model cache file " + md5, fileFailure);
                        advanceFile();
                    }
                }
                return null;
            }

            private static int addressBytes(LegacyCatalogEntry entry) {
                int length = entry.location() == null ? 0
                    : entry.location()
                        .value()
                        .getBytes(StandardCharsets.UTF_8).length;
                // Forge 1.7.10 ByteBufUtils.java:116-135 uses a two-byte VarInt for the UTF-8 length.
                int prefix = ByteBufUtils.varIntByteCount(length);
                return prefix <= 2 ? prefix + length : -1;
            }

            private boolean openFile(String md5) throws IOException {
                currentMd5 = md5;
                currentFile = cache.resolve(md5)
                    .toFile();
                fileLength = currentFile.length();
                if (!currentFile.isFile() || fileLength <= 0 || fileLength > ServerModelInfo.MAX_CACHE_FILE_BYTES) {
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

            private void advanceFile() {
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
                submittedChunks = 0;
                fileIndex++;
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
