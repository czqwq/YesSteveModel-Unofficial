package com.fox.ysmu.network.message;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import net.minecraft.client.Minecraft;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.util.TickScheduler;
import com.fox.ysmu.util.UuidUtils;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import io.netty.buffer.ByteBuf;

public class RequestLoadModel implements IMessage {

    /**
     * N-12: waiting for the password is event driven now. It used to be 40 x 500 ms of {@code Thread.sleep}
     * inside the shared pool, which pinned a worker for up to 20 s per model (the pool is effectively single
     * threaded, see ThreadTools) and stalled the 17-protocol traffic that shares it. The retry semantics are kept
     * (wait for the password, bounded, then drop the model with a warning) but the waiting itself happens on the
     * client tick: 100 ticks ~ 5 s and it occupies no pool thread.
     */
    private static final int PASSWORD_WAIT_TICKS = 100;

    /** Cache file names queued while the password is still missing (LinkedHashSet: ordered, no duplicates). */
    private static final Set<LegacyCatalogEntry> PENDING_LOADS = new LinkedHashSet<>();
    private static volatile boolean waitingForPassword;
    private static TickScheduler.Handle passwordWaiter;

    private String fileName;
    private CatalogLocation location;

    public RequestLoadModel() {}

    public RequestLoadModel(String fileName) {
        this(fileName, null);
    }

    public RequestLoadModel(String fileName, CatalogLocation location) {
        this.fileName = fileName;
        this.location = location;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        try {
            this.fileName = ByteBufUtils.readUTF8String(buf);
            this.location = CatalogAddressCodec.read(buf);
        } catch (RuntimeException invalid) {
            this.fileName = null;
            ysmu.LOG.warn("Ignoring malformed YSM cache load request: {}", invalid.toString());
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        ByteBufUtils.writeUTF8String(buf, this.fileName);
        CatalogAddressCodec.write(buf, this.location);
    }

    public static class Handler implements IMessageHandler<RequestLoadModel, IMessage> {

        @Override
        public IMessage onMessage(RequestLoadModel message, MessageContext ctx) {
            if (ctx.side != Side.CLIENT) return null;
            long generation = ClientModelManager.currentGeneration();
            if (ServerSwitchState.acceptsCatalog(
                ctx.getClientHandler()
                    .getNetworkManager())) {
                try {
                    loadModel(message.fileName, message.location, generation);
                } catch (Exception e) {
                    ysmu.LOG.warn("Failed to handle YSM cache load request", e);
                }
            }
            return null;
        }
    }

    /**
     * Client-side entry point: queue a cached file for decryption and registration. The actual read/decrypt/parse
     * runs on the background pool, never on the packet handler thread (N-04).
     */
    @SideOnly(Side.CLIENT)
    public static synchronized void loadModel(String fileName, CatalogLocation location, long generation) {
        if (generation != ClientModelManager.currentGeneration()
            || !ServerModelInfo.hasWellFormedCacheFileName(fileName)) return;
        ClientModelManager.rememberCachedModel(fileName);
        synchronized (PENDING_LOADS) {
            PENDING_LOADS.add(new LegacyCatalogEntry(fileName, location));
        }
        if (passwordAvailable()) {
            drainPendingLoads();
        } else {
            schedulePasswordWait();
        }
    }

    /**
     * ResourceDispatchWorker.java:93-102,137-159. The 1.7 password belongs to the same session as the
     * dependent files. SyncModelFiles queues it first, so an empty load queue still needs the password.
     */
    @SideOnly(Side.CLIENT)
    static synchronized void acceptPassword(UUID playerId, byte[] password, long generation) {
        if (generation != ClientModelManager.currentGeneration()) return;
        ClientModelManager.PASSWORD_UUID = playerId;
        ClientModelManager.PASSWORD = password;
        onPasswordAvailable();
    }

    /** N-12: wake queued loads as soon as the password arrives. */
    @SideOnly(Side.CLIENT)
    public static synchronized void onPasswordAvailable() {
        cancelPasswordWait();
        drainPendingLoads();
    }

    /** Drops queued loads, for example when the client leaves the world or starts a new sync round. */
    @SideOnly(Side.CLIENT)
    public static synchronized void clearPendingLoads() {
        cancelPasswordWait();
        SendModelFileChunk.clearPendingChunks();
        synchronized (PENDING_LOADS) {
            PENDING_LOADS.clear();
        }
    }

    private static boolean passwordAvailable() {
        return ClientModelManager.PASSWORD != null && ClientModelManager.PASSWORD_UUID != null;
    }

    private static void drainPendingLoads() {
        List<LegacyCatalogEntry> batch;
        synchronized (PENDING_LOADS) {
            if (PENDING_LOADS.isEmpty()) {
                return;
            }
            batch = new ArrayList<>(PENDING_LOADS);
            PENDING_LOADS.clear();
        }
        // Capture before queueing, not after decrypting: a pool job can outlive this sync round.
        long generation = ClientModelManager.currentGeneration();
        byte[] password = ClientModelManager.PASSWORD;
        UUID passwordUuid = ClientModelManager.PASSWORD_UUID;
        for (var entry : batch) {
            ThreadTools.THREAD_POOL.submit(() -> loadModelNow(entry, generation, password, passwordUuid));
        }
    }

    private static synchronized void schedulePasswordWait() {
        if (waitingForPassword) {
            return;
        }
        waitingForPassword = true;
        // Reference RequestLoadModel.java:70-86 uses a tick-driven timer, not recursive client callbacks.
        // 1.7.10 Minecraft.java:2993-2997 executes a callback inline on the client thread: recursion does not wait.
        final long generation = ClientModelManager.currentGeneration();
        final long deadline = System.currentTimeMillis() + PASSWORD_WAIT_TICKS * 50L;
        passwordWaiter = TickScheduler.client()
            .scheduleEvery(50L, () -> {
                synchronized (RequestLoadModel.class) {
                    if (!waitingForPassword) {
                        return;
                    }
                    if (generation != ClientModelManager.currentGeneration()) {
                        cancelPasswordWait();
                        dropPendingLoads("a new model sync round started");
                    } else if (passwordAvailable()) {
                        cancelPasswordWait();
                        drainPendingLoads();
                    } else if (Minecraft.getMinecraft().thePlayer == null) {
                        cancelPasswordWait();
                        dropPendingLoads("the client left the world");
                    } else if (System.currentTimeMillis() >= deadline) {
                        cancelPasswordWait();
                        dropPendingLoads("timed out waiting for the YSM model password");
                    }
                }
            });
    }

    private static void cancelPasswordWait() {
        waitingForPassword = false;
        if (passwordWaiter != null) {
            passwordWaiter.cancel();
            passwordWaiter = null;
        }
    }

    private static void dropPendingLoads(String reason) {
        List<LegacyCatalogEntry> dropped;
        synchronized (PENDING_LOADS) {
            dropped = new ArrayList<>(PENDING_LOADS);
            PENDING_LOADS.clear();
        }
        if (!dropped.isEmpty()) {
            ysmu.LOG.warn("Dropping {} queued YSM cache load(s) because {}", dropped.size(), reason);
        }
    }

    /** Pool worker: read the cache file, decrypt it and hand the ModelData back to the client thread. */
    @SideOnly(Side.CLIENT)
    private static void loadModelNow(LegacyCatalogEntry entry, long generation, byte[] password, UUID passwordUuid) {
        var fileName = entry.fileName();
        try {
            if (generation != ClientModelManager.currentGeneration()) {
                return;
            }
            if (password == null || passwordUuid == null) {
                ysmu.LOG.warn("Cannot load YSM model cache file {} without the model password", fileName);
                return;
            }
            if (Minecraft.getMinecraft().thePlayer == null) {
                return;
            }
            ModelData data = readAndPublish(
                ServerModelManager.CACHE_CLIENT,
                fileName,
                generation,
                password,
                passwordUuid);
            if (data != null) {
                if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SYNC) {
                    ysmu.LOG
                        .info("[YSMU-MODEL] Decrypted model {} (id={}), registering...", fileName, data.getModelId());
                }
                // Resource registration always returns to the client thread. The generation this work started on
                // travels with it: reading and decrypting a cache file takes long enough to outlive a disconnect and
                // the join that follows, and registering after that would put the previous server's model into the
                // new server's catalogue, where a build requested from it carries the new generation and therefore
                // passes every guard.
                Minecraft.getMinecraft()
                    .func_152344_a(() -> {
                        if (generation != ClientModelManager.currentGeneration()) {
                            return;
                        }
                        // The cache file's own MD5 name IS this payload's content identity: it is content-addressed,
                        // so it can replace the whole-payload hash this funnel would otherwise compute, and it keys
                        // the client's baked-geometry cache.
                        var modelId = new ResourceLocation(ysmu.MODID, data.getModelId());
                        if (!ClientModelAccess.permitsRuntimeContent(modelId)) return;
                        ClientModelManager.registerAll(data, "l:" + fileName, false, true, entry.location());
                        ClientModelManager.rememberLegacyModelCache(modelId, fileName);
                        ClientModelManager.markCatalogContentReloadable(data);
                    });
            }
        } catch (Exception e) {
            ysmu.LOG.warn("Failed to load YSM model cache file " + fileName, e);
        }
    }

    /**
     * RemoteModelStore.java:148-173. The direct, fragmented and cache-hit routes converge here. Only publish
     * validated bytes from the current session. A failed optional cache write leaves the instance usable.
     */
    @SideOnly(Side.CLIENT)
    static ModelData readAndPublish(Path cache, String fileName, long generation, byte[] password, UUID passwordUuid)
        throws IOException {
        byte[] fileBytes = readVerified(cache, fileName, generation);
        if (fileBytes == null) return null;
        var data = EncryptTools.decryptModel(UuidUtils.asBytes(passwordUuid), password, fileBytes);
        if (data == null) throw new IOException("Invalid legacy cache container");
        var model = new ResourceLocation(ysmu.MODID, data.getModelId());
        if (generation != ClientModelManager.currentGeneration() || ClientModelManager.isDefaultModelId(model)
            || !ClientModelAccess.permitsRuntimeContent(model)) return null;
        try (var binding = StorageTrace.use(ResourceTrace.client())) {
            GlobalCache.publishBytes(
                Role.REMOTE,
                GlobalCache.LEGACY_MODEL,
                fileName,
                GlobalCache.FORMAT,
                fileBytes,
                "l:" + fileName);
        }
        return data;
    }

    /** RemoteModelStore.java:563-566,695-718. Recheck the exact file on every read, including lazy reloads. */
    @SideOnly(Side.CLIENT)
    public static byte[] readVerified(Path cache, String fileName, long generation) throws IOException {
        if (generation != ClientModelManager.currentGeneration() || Thread.currentThread()
            .isInterrupted() || !ServerModelInfo.hasWellFormedCacheFileName(fileName)) return null;
        var path = cache.resolve(fileName);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing legacy cache");
        final byte[] fileBytes;
        try (var input = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = input.size();
            if (size <= 0 || size > ServerModelInfo.MAX_CACHE_FILE_BYTES) throw new IOException("Invalid cache size");
            fileBytes = new byte[(int) size];
            var target = ByteBuffer.wrap(fileBytes);
            while (target.hasRemaining()) {
                if (generation != ClientModelManager.currentGeneration() || Thread.currentThread()
                    .isInterrupted()) return null;
                if (input.read(target) <= 0) throw new IOException("Truncated legacy cache file");
            }
            if (input.size() != size) throw new IOException("Legacy cache size changed during read");
        }
        if (!ServerModelInfo.matchesCacheContent(fileName, fileBytes))
            throw new IOException("Legacy cache content changed");
        return fileBytes;
    }
}
