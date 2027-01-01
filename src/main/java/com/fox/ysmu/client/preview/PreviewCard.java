package com.fox.ysmu.client.preview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.ResourceLocation;

import org.lwjgl.opengl.GL11;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ModelTargetRetention;
import com.fox.ysmu.client.preview.ClientPreviews.PreviewRevision;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.network.message.S2CPreviewCatalog.Entry;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;

/** CatalogModelCardState.java:76-99 and ClientDemandCoordinator.java:418-427. One card owns its texture. */
public final class PreviewCard implements AutoCloseable {

    private static final long HOVER_MILLIS = 300; // ContinuousDemand.java:8

    private enum State {
        NEW,
        CACHE,
        FETCH,
        RENDER,
        DECODE,
        IMAGE,
        ABSENT,
        FAILED
    }

    private final ModelTargetRetention.Binding binding = new ModelTargetRetention.Binding();
    private final Entry presentation;
    private State state = State.NEW;
    private volatile PreviewKey key;
    private PreviewStore store;
    private boolean displayed;
    private PreviewRevision revision;
    private CompletableFuture<ClientPresentations.Result> transfer;
    private long hover = -1;
    private long touched;
    private DynamicTexture texture;
    private CompletableFuture<BufferedImage> result;

    public PreviewCard() {
        this(null);
    }

    public PreviewCard(Entry presentation) {
        this.presentation = presentation;
    }

    public boolean previewOnly(ResourceLocation model) {
        return presentation != null || !ClientModelAccess.permitsRuntimeContent(model);
    }

    // ServerModelSession.java:191-199 and CatalogModelCardState.java:76-99. A preview-only card cannot
    // acquire a live target. The screen replaces its cards on publication, even if the model id is unchanged.
    private boolean current(ResourceLocation model) {
        return presentation == null ? ClientModelAccess.permitsRuntimeContent(model)
            : presentation.equals(ClientModelAccess.preview(model));
    }

    private boolean current() {
        return key != null && current(new ResourceLocation(ysmu.MODID, key.model()));
    }

    public boolean usePreview(ResourceLocation model, boolean hovered) {
        if (!current(model)) {
            close();
            return true;
        }
        if (presentation != null) {
            if (key == null) {
                key = presentation.key();
                store = PreviewStore.client();
                ClientPreviews.INSTANCE.register(this);
            }
            return true;
        }
        if (Config.MODEL_SCREEN_EAGER_LOADING) {
            if (key != null) close();
            binding.bind(model);
            return false;
        }
        String identity = ClientModelManager.previewContentKey(model);
        // ClientPreviewGenerator.java:286-296,347-350,393-396. Bind both reads and writes to the
        // registered source. An unchanged container may move between catalogs during reload.
        var storage = PreviewStore
            .client(ClientModelManager.isModelRegisteredByConnection(model), ModelIdentities.location(model));
        if (key == null || store != storage
            || !key.model()
                .equals(model.getResourcePath())
            || !key.signature()
                .equals(identity)) {
            close();
            if (identity == null) {
                binding.bind(model);
                return false;
            }
            try {
                key = new PreviewKey(model.getResourcePath(), identity);
            } catch (IllegalArgumentException noBakedIdentity) {
                binding.bind(model);
                return false;
            }
            store = storage;
            ClientPreviews.INSTANCE.register(this);
        }
        long now = Minecraft.getSystemTime();
        if (!hovered) hover = -1;
        else if (hover < 0) hover = now;
        if (hover < 0 || now - hover < HOVER_MILLIS) {
            if (state != State.RENDER) binding.close();
            return true;
        }
        binding.bind(model);
        ClientModelManager.ensureBoundGeometry(model);
        return !ClientModelManager.isModelPublished(model);
    }

    boolean pending() {
        return key != null && state != State.IMAGE && state != State.ABSENT && state != State.FAILED;
    }

    boolean waiting() {
        return state == State.FETCH;
    }

    boolean probing() {
        return state == State.CACHE;
    }

    boolean rendering() {
        return state == State.RENDER;
    }

    void repaired(PreviewKey available) {
        if (available.equals(key) && (state == State.ABSENT || state == State.FAILED)) state = State.NEW;
    }

    // ClientAssetRepository.java:471-485,580-606. Probe storage before consulting the session's absence.
    void request() {
        var client = ClientPreviews.INSTANCE;
        revision = client.observePreview(key);
        if (revision.absence() != null) {
            state = State.ABSENT;
            return;
        }
        state = State.FETCH;
        transfer = client.presentations.preview(key);
        var target = key;
        transfer.whenComplete((outcome, failure) -> {
            if (key != target || !waiting() || !current()) return;
            if (failure != null) state = State.FAILED;
            else receive(outcome);
        });
    }

    private void receive(ClientPresentations.Result outcome) {
        transfer = null;
        touched = System.nanoTime();
        if (outcome.data() == null) {
            // ClientAssetRepository.java:608-639. AVAILABLE can precede the old ABSENT. Retry only
            // that superseded miss; an in-flight image still belongs to this same catalog member.
            state = ClientPreviews.INSTANCE.completePreviewAbsent(key, revision, outcome.status()) ? State.ABSENT
                : State.NEW;
        } else {
            try {
                decode(key, outcome.data(), null);
            } catch (RuntimeException rejected) {
                state = State.FAILED;
            }
        }
    }

    // ClientPreviewGenerator.java:259-306,321-353,393-402. Keep the decoded image when only caching fails.
    private void decode(PreviewKey target, byte[] data, BufferedImage generated) {
        state = State.DECODE;
        var storage = store;
        result = CompletableFuture.supplyAsync(() -> {
            BufferedImage pixels;
            try {
                pixels = generated == null ? PreviewStore.decode(data) : generated;
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
            storage.acceptImage(target, pixels, () -> target == key);
            return pixels;
        }, ThreadTools.THREAD_POOL);
    }

    // ClientPreviewGenerator.java:249-306. A selected local MXC's declared thumbnail takes priority
    // over generated images. A read or decode error must fail the probe, never request a remote page.
    static BufferedImage probe(PreviewStore storage, PreviewKey target, PreviewStore.Embedded thumbnail)
        throws IOException {
        if (thumbnail != null) {
            // PreviewStore.readPublished validates a non-transfer image by decoding then discarding it.
            // Take the encoded image here and retain the single decode for the card instead.
            return PreviewStore.decode(storage.readPublished(target, thumbnail, true));
        }
        try {
            return storage.readImage(target);
        } catch (IOException | RuntimeException invalidCache) {
            return null;
        }
    }

    void tick() {
        if (waiting()) return; // Progress and timeout belong to the page, including earlier members.
        // ClientPreviews iterates the visible cards here. Removal belongs to usePreview or screen disposal.
        if (!current()) return;
        try {
            if (state == State.NEW) {
                var target = key;
                var storage = store;
                // ActivationSnapshot.java:56-68. Wait for the chosen content before starting a worker.
                // Only a runtime grant can consult its local model. A display-only card uses the page.
                boolean remoteModel = presentation == null && storage.remote();
                if (remoteModel && OpenYsmModelSyncClient.pendingLocalThumbnail(target)) return;
                touched = System.nanoTime();
                result = CompletableFuture.supplyAsync(() -> {
                    try {
                        var thumbnail = remoteModel ? OpenYsmModelSyncClient.localThumbnail(target) : null;
                        return probe(storage, target, thumbnail);
                    } catch (IOException failure) {
                        throw new CompletionException(failure);
                    }
                }, ThreadTools.THREAD_POOL);
                state = State.CACHE;
                return;
            }
            if (ClientPreviews.expired(touched)) throw new IOException("Preview timed out");
            if (state == State.RENDER) {
                binding.bind(new ResourceLocation(ysmu.MODID, key.model()));
                var pixels = PreviewRenderHost.poll(key);
                if (pixels != null) decode(key, null, pixels);
                return;
            }
            if (result == null || !result.isDone()) return;
            BufferedImage image = result.join();
            result = null;
            if (image != null) {
                texture = new DynamicTexture(image);
                image.flush();
                state = State.IMAGE;
            } else if (presentation != null || store.remote()) {
                request();
            } else {
                touched = System.nanoTime();
                state = State.RENDER;
            }
        } catch (IOException | RuntimeException | LinkageError failure) {
            ysmu.LOG.warn("Could not display preview for {}", key.model(), failure);
            result = null;
            state = State.FAILED;
        }
    }

    public void draw(Minecraft mc, int x, int y, int width, int height) {
        if (texture == null) {
            String text = state == State.FAILED ? "!"
                : state == State.ABSENT ? "?" : ".".repeat((int) (Minecraft.getSystemTime() / 250L % 4));
            mc.fontRenderer.drawStringWithShadow(
                text,
                x + (width - mc.fontRenderer.getStringWidth(text)) / 2,
                y + (height - 20) / 2,
                state == State.FAILED ? 0xFFFF5555 : 0xFFAAAAAA);
            return;
        }
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_CURRENT_BIT | GL11.GL_TEXTURE_BIT);
        try {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColor4f(1, 1, 1, 1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture.getGlTextureId());
            var tess = Tessellator.instance;
            tess.startDrawingQuads();
            tess.addVertexWithUV(x, y + height, 0, 0, 1);
            tess.addVertexWithUV(x + width, y + height, 0, 1, 1);
            tess.addVertexWithUV(x + width, y, 0, 1, 0);
            tess.addVertexWithUV(x, y, 0, 0, 0);
            tess.draw();
            // ClientAssetRepository.java:319-321 and PageImages.java:234-243. Readiness alone does
            // not count as a delivery. Count the first successful display of this remote card.
            if (!displayed && key != null && store.remote()) {
                displayed = true;
                GlobalCache.recordUsage(key.signature());
            }
        } finally {
            GL11.glPopAttrib();
        }
    }

    public void tooltip(List<IChatComponent> lines) {
        if (state != State.ABSENT) return;
        // CatalogModelTooltipFormatter.java:111-118
        hint(lines, "preview_absent", EnumChatFormatting.GRAY);
        if (revision.absence() == Status.OK) {
            hint(lines, "preview_repair_command", EnumChatFormatting.YELLOW);
            hint(lines, "preview_repair_export", EnumChatFormatting.YELLOW);
        } else {
            hint(lines, "preview_contact_admin", EnumChatFormatting.YELLOW);
        }
    }

    private static void hint(List<IChatComponent> lines, String key, EnumChatFormatting color) {
        var component = new ChatComponentTranslation("gui.yes_steve_model.catalog.tooltip." + key);
        component.getChatStyle()
            .setColor(color);
        lines.add(component);
    }

    @Override
    public void close() {
        binding.close();
        if (key != null) ClientPreviews.INSTANCE.remove(this);
        if (texture != null) texture.deleteGlTexture();
        if (result != null) result.cancel(false);
        texture = null;
        result = null;
        key = null;
        store = null;
        revision = null;
        displayed = false;
        if (transfer != null) transfer.cancel(false);
        transfer = null;
        hover = -1;
        state = State.NEW;
    }
}
