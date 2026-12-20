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
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewSource;
import com.fox.ysmu.network.NetworkHandler;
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
    private PreviewCard loading;
    private NetworkManager connection;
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
        connection = manager;
        generation = revision;
        retire();
    }

    @SubscribeEvent
    public void disconnected(FMLNetworkEvent.ClientDisconnectionFromServerEvent event) {
        var ended = event.manager;
        DeferredWork.client(() -> {
            if (connection != ended) return;
            connection = null;
            retire();
        });
    }

    void retire() {
        if (batch != null) {
            batch.abort("Connection or catalog ended");
            batch = null;
        }
        loading = null;
        previews.clear();
        for (var card : new ArrayList<>(cards)) card.close();
    }

    // ClientModelSession.java:347-389,407-411,426-444. Only remote cache misses need an observation
    // here. All replies and notices run on the client thread, so removal supersedes the old revision.
    static final class PreviewRevision {

        // 1.7 carries the server's tooltip permission on ABSENT (ServerPreviews.Job.probe).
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
        if (loading == card) {
            loading = null;
            if (card.waiting()) send(new Frame(Kind.CANCEL, card.id()));
        }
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
        if (loading != null && loading.id() == frame.id()) loading.receive(frame);
    }

    @SubscribeEvent
    public void frame(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        if (!cards.isEmpty() || batch != null) updateOwner();
        if (batch != null && !ServerSwitchState.acceptsCatalog(connection)) {
            batch.abort("Model session ended");
            batch = null;
        }
        // Retire stale batches before their draw. Integrated export also runs with no open cards.
        PreviewRenderHost.tick();
        if (cards.isEmpty() && batch == null) return;
        if (batch != null) {
            try {
                batch.tick();
            } catch (RuntimeException failure) {
                batch.abort(String.valueOf(failure.getMessage()));
                ysmu.LOG.warn("Preview repair stopped", failure);
            }
            if (batch.finished()) batch = null;
        }
        if (loading == null) {
            for (var card : cards) {
                if (card.pending()) {
                    loading = card;
                    break;
                }
            }
        }
        if (loading != null) {
            loading.tick();
            if (!loading.pending()) loading = null;
        }
    }

    static ChatComponentTranslation message(String suffix, Object... args) {
        return new ChatComponentTranslation("message.yes_steve_model.gen_preview." + suffix, args);
    }

    static void report(String suffix, Object... args) {
        var player = Minecraft.getMinecraft().thePlayer;
        if (player != null) player.addChatMessage(message(suffix, args));
    }
}
