package com.fox.ysmu.network.message;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.function.BooleanSupplier;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.util.Md5Utils;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.network.simpleimpl.IMessage;
import cpw.mods.fml.common.network.simpleimpl.IMessageHandler;
import cpw.mods.fml.common.network.simpleimpl.MessageContext;
import cpw.mods.fml.relauncher.Side;
import io.netty.buffer.ByteBuf;

public class SendModelFile implements IMessage {

    private byte[] data;
    private CatalogLocation location;

    public SendModelFile() {}

    public SendModelFile(byte[] data) {
        this(data, null);
    }

    public SendModelFile(byte[] data, CatalogLocation location) {
        this.data = data;
        this.location = location;
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        // N-06: the length prefix comes from the peer. Validate it against the readable bytes before allocating
        // and soft-fail (null data => the handler ignores the packet) instead of throwing, because a decode-time
        // exception is turned into a disconnect by FMLProxyPacket.processPacket -> rejectHandshake.
        if (buf.readableBytes() < Integer.BYTES) {
            this.data = null;
            return;
        }
        int length = buf.readInt();
        if (length < 0 || length > buf.readableBytes()) {
            ysmu.LOG.warn(
                "Ignoring malformed YSM model file packet: length={}, readableBytes={}",
                length,
                buf.readableBytes());
            this.data = null;
            return;
        }
        this.data = new byte[length];
        buf.readBytes(this.data);
        try {
            this.location = CatalogAddressCodec.read(buf);
        } catch (RuntimeException invalid) {
            this.data = null;
            ysmu.LOG.warn("Ignoring malformed YSM model address: {}", invalid.toString());
        }
    }

    @Override
    public void toBytes(ByteBuf buf) {
        byte[] safeData = this.data == null ? new byte[0] : this.data;
        buf.writeInt(safeData.length);
        buf.writeBytes(safeData);
        CatalogAddressCodec.write(buf, this.location);
    }

    public static class Handler implements IMessageHandler<SendModelFile, IMessage> {

        @Override
        public IMessage onMessage(SendModelFile message, MessageContext ctx) {
            if (message.data == null || ctx.side != Side.CLIENT) return null;
            // Capture before the connection check so a departing peer cannot acquire its successor's generation.
            long generation = ClientModelManager.currentGeneration();
            if (!ServerSwitchState.acceptsCatalog(
                ctx.getClientHandler()
                    .getNetworkManager())) {
                return null;
            }
            byte[] data = message.data;
            // N-04: the write itself (up to 1.9 MB) must not happen on the packet handler thread, which is the
            // client main thread; the handler only schedules it.
            //
            // The old "48 bytes means password" branch was removed here (N-10): the encrypted model blob is always
            // 24 + AES/PKCS5 ciphertext (a multiple of 16), i.e. 40/56/72/..., so 48 is unreachable, and even when
            // hit it set PASSWORD without PASSWORD_UUID, which made every RequestLoadModel wait out its full retry
            // budget. The legacy password now travels as SendModelPassword (that blob is exactly 48 bytes).
            try {
                ThreadTools.THREAD_POOL.submit(() -> receiveFile(data, message.location, generation));
            } catch (RuntimeException e) {
                ysmu.LOG.warn("Failed to schedule YSM model cache save", e);
            }
            return null;
        }

        private void receiveFile(byte[] data, CatalogLocation location, long generation) {
            try {
                String fileName = storeFile(ServerModelManager.CACHE_CLIENT, data, generation);
                if (fileName != null) RequestLoadModel.loadModel(fileName, location, generation);
            } catch (Exception e) {
                ysmu.LOG.warn("Failed to save YSM model cache file", e);
            }
        }

        static String storeFile(Path directory, byte[] data, long generation) throws IOException {
            if (generation != ClientModelManager.currentGeneration()) return null;
            // The direct 1.7 packet carries no name. Its cache key is the uppercase MD5 of the payload.
            String fileName = Md5Utils.md5Hex(data)
                .toUpperCase(Locale.US);
            try (var staging = new Staging(directory)) {
                Files.write(staging.path, data);
                return staging.publish(fileName, generation, () -> true) ? fileName : null;
            }
        }
    }

    /**
     * AtomicSharedCache.java:208-233,328-355 and RemoteModelStore.java:156-173. The 1.7 direct and chunked
     * transports share a digest-named working copy. Give each writer its own file and check ownership again
     * at publication. The per-path lock also serializes shared-cache restores and invalidation.
     */
    static final class Staging implements AutoCloseable {

        final Path path;
        private boolean published;

        Staging(Path directory) throws IOException {
            Files.createDirectories(directory);
            path = Files.createTempFile(directory, "ysmu-", ".part");
        }

        boolean publish(String fileName, long generation, BooleanSupplier active) throws IOException {
            Path target = path.resolveSibling(fileName);
            synchronized (ClientModelManager.cacheFileLockFor(target)) {
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Cannot replace non-file YSM cache entry " + target);
                }
                // beginCatalogGeneration also owns this monitor. Only the rename is inside the generation gate.
                synchronized (RequestLoadModel.class) {
                    if (generation != ClientModelManager.currentGeneration() || !active.getAsBoolean()) return false;
                    try {
                        Files.move(path, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException unsupported) {
                        Files.move(path, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                    published = true;
                    return true;
                }
            }
        }

        @Override
        public void close() {
            if (published) return;
            try {
                Files.deleteIfExists(path);
            } catch (IOException failure) {
                ysmu.LOG.warn("Failed to discard incomplete YSM model cache file {}", path, failure);
            }
        }
    }
}
