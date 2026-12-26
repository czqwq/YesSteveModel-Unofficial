package com.fox.ysmu.client.preview;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import net.minecraft.client.Minecraft;
import net.minecraft.network.NetworkManager;
import net.minecraft.util.ChatComponentTranslation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientPackRegistry;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.model.preview.PackCover;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewSource;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.PresentationPacket;
import com.fox.ysmu.network.message.PresentationPacket.Part;
import com.fox.ysmu.network.message.PreviewPacket.Frame;
import com.fox.ysmu.network.message.PreviewPacket.Kind;
import com.fox.ysmu.network.message.PreviewPacket.Serverbound;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.util.DeferredWork;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.common.network.FMLNetworkEvent;

/** ClientSessionScope.java:142-166 and ClientPreviewGenerator.java:196-214. Owned by the client thread. */
public final class ClientPreviews {

    public static final ClientPreviews INSTANCE = new ClientPreviews();

    private final Set<PreviewCard> cards = new LinkedHashSet<>();
    private final Map<PreviewKey, PreviewRevision> previews = new HashMap<>();
    private NetworkManager connection;
    final ClientPresentations presentations = new ClientPresentations(this::nextId, page -> {
        if (connection == null || connection != current()
            || !connection.isChannelOpen()
            || !ServerSwitchState.acceptsCatalog(connection))
            throw new IllegalStateException("Presentation outside the active model session");
        NetworkHandler.CHANNEL.sendToServer(new PresentationPacket.Serverbound(page));
    }, id -> send(new Frame(Kind.CANCEL, id)));
    private PreviewRepairBatch batch;
    private long sequence;
    private long generation;

    private ClientPreviews() {}

    /** ModelExportService.java:82-118. No I/O or waiting for the client is allowed on the server tick. */
    public static CompletableFuture<BufferedImage> renderExport(PreviewKey key, PreviewSource source,
        BooleanSupplier current) {
        return PreviewRenderHost.submit(
            key,
            () -> source,
            () -> Minecraft.getMinecraft()
                .isIntegratedServerRunning() && current.getAsBoolean());
    }

    static boolean expired(long touched) {
        return Config.PLAYER_SYNC_TIMEOUT > 0
            && System.nanoTime() - touched > TimeUnit.SECONDS.toNanos(Config.PLAYER_SYNC_TIMEOUT);
    }

    private NetworkManager current() {
        var handler = Minecraft.getMinecraft()
            .getNetHandler();
        return handler == null ? null : handler.getNetworkManager();
    }

    private void updateOwner() {
        var manager = current();
        long revision = ClientModelManager.currentGeneration();
        if (manager == connection && revision == generation) return;
        // ClientAssetTransfer.java:414-432,714-735. A 1.7 grant update can replace the catalog on
        // the same connection. Release active server requests before switching the sender's owner.
        retire(connection != null && manager == connection);
        connection = manager;
        generation = revision;
    }

    @SubscribeEvent
    public void disconnected(FMLNetworkEvent.ClientDisconnectionFromServerEvent event) {
        var ended = event.manager;
        DeferredWork.client(() -> {
            ClientPackRegistry.disconnected(ended);
            if (connection != ended) return;
            connection = null;
            retire();
        });
    }

    void retire() {
        retire(false);
    }

    private void retire(boolean notifyServer) {
        if (batch != null) {
            batch.abort("Connection or catalog ended", notifyServer);
            batch = null;
        }
        presentations.retire(notifyServer);
        previews.clear();
        for (var card : new ArrayList<>(cards)) card.close();
    }

    // ClientModelSession.java:347-389,407-411,426-444. Only remote cache misses need an observation
    // here. All replies and notices run on the client thread, so removal supersedes the old revision.
    static final class PreviewRevision {

        // 1.7 carries the server's tooltip permission on ABSENT (ServerPreviews.PageJob).
        private Status absence;

        Status absence() {
            return absence;
        }
    }

    PreviewRevision observePreview(PreviewKey key) {
        return previews.computeIfAbsent(key, ignored -> new PreviewRevision());
    }

    boolean completePreviewAbsent(PreviewKey key, PreviewRevision revision, Status status) {
        if (revision == null || previews.get(key) != revision) return false;
        revision.absence = status;
        return true;
    }

    void invalidatePreview(PreviewKey key) {
        previews.remove(key);
        for (var card : cards) card.repaired(key);
    }

    boolean repairing() {
        return batch != null && !batch.finished();
    }

    void register(PreviewCard card) {
        updateOwner();
        cards.add(card);
    }

    void remove(PreviewCard card) {
        cards.remove(card);
    }

    public CompletableFuture<byte[]> cover(PackCover cover) {
        updateOwner();
        return presentations.cover(cover);
    }

    /**
     * ClientAssetRepository.java:687-718. The client thread batches a visible icon with the other misses.
     * The owner receives the stored bytes and verifies the exact MXC descriptor on its image worker.
     */
    public CompletableFuture<byte[]> icon(PresentationPacket.Icon icon) {
        updateOwner();
        return presentations.icon(icon);
    }

    public void receive(NetworkManager sender, Part part) {
        if (sender != current() || !sender.isChannelOpen() || !ServerSwitchState.acceptsCatalog(sender)) return;
        updateOwner();
        presentations.receive(part);
    }

    long nextId() {
        return ++sequence;
    }

    void send(Frame message) {
        if (connection != null && connection == current()
            && connection.isChannelOpen()
            && ServerSwitchState.acceptsCatalog(connection))
            NetworkHandler.CHANNEL.sendToServer(new Serverbound(message));
    }

    public void receive(NetworkManager sender, Frame frame) {
        if (sender != current() || !sender.isChannelOpen() || !ServerSwitchState.acceptsCatalog(sender)) return;
        updateOwner();
        if (frame.kind() == Kind.START) {
            if (batch != null && !batch.finished()) report("busy");
            else batch = new PreviewRepairBatch(this::nextId, this::send);
            return;
        }
        if (frame.kind() == Kind.AVAILABLE) invalidatePreview(frame.key());
        if (batch != null) batch.receive(frame);
        if (frame.kind() == Kind.RESULT) presentations.failed(frame.id(), frame.status());
    }

    @SubscribeEvent
    public void frame(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        if (!cards.isEmpty() || batch != null || presentations.pending()) updateOwner();
        if ((batch != null || presentations.pending()) && !ServerSwitchState.acceptsCatalog(connection)) {
            if (batch != null) batch.abort("Model session ended", false);
            batch = null;
            presentations.retire();
        }
        // Retire stale batches before their draw. Integrated export also runs with no open cards.
        PreviewRenderHost.tick();
        if (cards.isEmpty() && batch == null && !presentations.pending()) return;
        if (batch != null) {
            try {
                batch.tick();
            } catch (RuntimeException failure) {
                batch.abort(String.valueOf(failure.getMessage()), true);
                ysmu.LOG.warn("Preview repair stopped", failure);
            }
            if (batch.finished()) batch = null;
        }
        // Page cache probes run concurrently. Only the single 1.7 render host is serialized.
        boolean probesDone = true;
        boolean rendering = false;
        for (var card : cards) {
            if (!card.pending()) continue;
            if (card.rendering()) {
                if (rendering) continue;
                rendering = true;
            }
            card.tick();
            if (card.probing()) probesDone = false;
        }
        presentations.tick(probesDone);
    }

    static ChatComponentTranslation message(String suffix, Object... args) {
        return new ChatComponentTranslation("message.yes_steve_model.gen_preview." + suffix, args);
    }

    static void report(String suffix, Object... args) {
        var client = Minecraft.getMinecraft();
        if (client != null && client.thePlayer != null) client.thePlayer.addChatMessage(message(suffix, args));
    }
}
