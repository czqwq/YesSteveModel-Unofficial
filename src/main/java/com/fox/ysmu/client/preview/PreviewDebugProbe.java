package com.fox.ysmu.client.preview;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.ScreenShotHelper;
import net.minecraftforge.common.MinecraftForge;

import org.apache.commons.lang3.tuple.Pair;
import org.joml.Matrix4f;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.rendering.event.RenderLayerEvent;
import com.fox.ysmu.api.rendering.event.RenderModelEvent;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.gui.ModelSelectionTarget;
import com.fox.ysmu.client.gui.button.ModelButton;
import com.fox.ysmu.client.renderer.CustomPlayerRenderer;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** Only the dedicated integrated-server runtime fixture may request the server-side repair command. */
public final class PreviewDebugProbe extends GuiScreen implements AutoCloseable {

    private static final ResourceLocation LOCKED = new ResourceLocation(ysmu.MODID, "review_locked");
    private static final ResourceLocation LOCKED_MAIN = ModelIdUtil.getMainId(LOCKED);
    private final Minecraft client;
    private final File output;
    private final ResourceLocation model;
    private final PreviewKey key;
    private final boolean eager;
    private ModelButton card;
    private int ticks;
    private int step;
    private boolean closed;
    private EntityLivingBase previewPlayer;
    private Object previewModel;
    private Matrix4f previewRoot;
    private int pairedDraws;
    private PreviewKey lockedKey;
    private LockedState before;
    private int lockedDraws;

    private record LockedState(boolean registered, boolean listed, boolean published, boolean animations,
        boolean scripts, boolean granted, String signature, String identity, Object geometry) {

        static LockedState snapshot() {
            return new LockedState(
                ClientModelManager.isModelRegisteredByConnection(LOCKED),
                ClientModelManager.MODELS.containsKey(LOCKED),
                ClientModelManager.isModelPublished(LOCKED),
                ClientModelManager.isAnimationStoreInstalled(LOCKED_MAIN),
                MolangScriptRegistry.hasScripts(LOCKED_MAIN),
                ClientModelAccess.isGranted(LOCKED),
                ClientModelManager.previewContentKey(LOCKED),
                ModelIdentities.identity(LOCKED),
                GeckoLibCache.getInstance()
                    .getGeoModels()
                    .get(LOCKED_MAIN));
        }
    }

    public PreviewDebugProbe(Minecraft client, File output, ResourceLocation model) {
        this.client = client;
        this.output = output;
        this.model = model;
        this.key = new PreviewKey(model.getResourcePath(), ClientModelManager.previewContentKey(model));
        this.eager = Config.MODEL_SCREEN_EAGER_LOADING;
        MinecraftForge.EVENT_BUS.register(this);
    }

    // RenderUtil.java:277-283 and GeoReplacedEntityRenderer.java:147-170. A capture runs the
    // normal body and layer hooks on the screen-owned player, independently of world rendering.
    @SubscribeEvent
    public void body(RenderModelEvent event) {
        if (closed || step > 2 || event.target() == client.thePlayer || !CustomPlayerRenderer.isPreviewRendering())
            return;
        var detached = DetachedPreviewTarget.current(LOCKED_MAIN);
        if (lockedKey != null && detached != null) {
            if (event.modelKey() != detached.model() || !"ysmu/review_locked".equals(detached.identity())
                || ClientModelManager.animationStoreFor(LOCKED_MAIN) != detached.animationStores()
                    .get(LOCKED_MAIN))
                throw new AssertionError("Wrong detached preview target or animation store");
            lockedDraws++;
        }
        var marker = event.bones()
            .get("ReviewMarker");
        if (marker == null) return;
        if (previewRoot != null || event.target() == null || event.color() != 0xFFFFFFFF)
            throw new AssertionError("Unexpected preview body or color");
        previewPlayer = event.target();
        previewModel = event.modelKey();
        previewRoot = event.pose();
        marker.setHidden(false, true);
    }

    @SubscribeEvent
    public void layer(RenderLayerEvent event) {
        if (closed || step > 2 || event.target() == client.thePlayer || !CustomPlayerRenderer.isPreviewRendering())
            return;
        var marker = event.bones()
            .get("ReviewMarker");
        if (marker == null) return;
        if (previewPlayer != event.target() || previewModel != event.modelKey()
            || previewRoot == null
            || !previewRoot.isFinite()
            || !previewRoot.equals(event.poseStack(), 1E-5F)
            || !marker.visible()
            || marker.childrenVisible()) {
            throw new AssertionError("Preview layer missed the body target, root or temporary bone edit");
        }
        previewPlayer = null;
        previewModel = null;
        previewRoot = null;
        pairedDraws++;
    }

    public boolean tick() {
        if (!client.isIntegratedServerRunning() || !model.getResourcePath()
            .equals("review_runtime"))
            throw new IllegalStateException("Preview acceptance requires the dedicated integrated fixture");
        if (++ticks > 20 * 180) throw new IllegalStateException("Preview acceptance timed out, step " + step);
        try {
            switch (step) {
                case 0 -> {
                    if (OpenYsmModelSyncClient.isSyncInProgress()) return false;
                    if (PreviewStore.server()
                        .read(key) != null
                        || PreviewStore.client()
                            .read(key) != null)
                        throw new AssertionError("Preview acceptance needs a fresh game directory");
                    if (Config.RESTRICTED_AUTH && "1".equals(System.getenv("YSMU_DEBUG_COMMANDS"))
                        && Files.isRegularFile(
                            client.mcDataDir.toPath()
                                .resolve(".ysmu-command-review"))) {
                        if (!ClientModelAccess.requiresAuth(LOCKED)) return false;
                        String path = LOCKED.getResourcePath();
                        lockedKey = PreviewKey.of(
                            path,
                            ServerModelManager.CACHE_NAME_INFO.get(path),
                            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL ? ServerModelManager.OPEN_YSM_SYNC_INFO.get(path)
                                : null);
                        before = LockedState.snapshot();
                        if (lockedKey == null || before.granted()
                            || before.published()
                            || before.animations()
                            || before.geometry() != null
                            || PreviewStore.server()
                                .read(lockedKey) != null
                            || PreviewStore.client()
                                .read(lockedKey) != null)
                            throw new AssertionError("Expected ungranted model without a preview");
                    }
                    ysmu.LOG.info("[YSMU-DEBUG][PREVIEW] START");
                    client.thePlayer.sendChatMessage("/ysm model gen-preview");
                    step++;
                }
                case 1 -> {
                    if (ClientPreviews.INSTANCE.repairing()) step++;
                }
                case 2 -> {
                    if (ClientPreviews.INSTANCE.repairing()) return false;
                    verify(PreviewStore.server(), key);
                    if (lockedKey != null) {
                        verify(PreviewStore.server(), lockedKey);
                        if (DetachedPreviewTarget.current(LOCKED_MAIN) != null || !before.equals(LockedState.snapshot())
                            || lockedDraws == 0)
                            throw new AssertionError("Administrator preview did not preserve the locked model state");
                        ysmu.LOG.info(
                            "[YSMU-DEBUG][PREVIEW] admin isolated model=review_locked detachedDraws={} "
                                + "registered={} granted={}",
                            lockedDraws,
                            before.registered(),
                            before.granted());
                    }
                    if (pairedDraws == 0 || previewRoot != null)
                        throw new AssertionError("Missing or incomplete preview draw hooks");
                    ysmu.LOG.info("[YSMU-DEBUG][PREVIEW] paired fake-player body and layer draws={}", pairedDraws);
                    Config.MODEL_SCREEN_EAGER_LOADING = false;
                    client.displayGuiScreen(this);
                    step++;
                    ticks = 0;
                }
                case 3 -> {
                    if (ticks % 5 != 0 || PreviewStore.client()
                        .read(key) == null) return false;
                    verify(PreviewStore.client(), key);
                    step++;
                    ticks = 0;
                }
                case 4 -> {
                    if (ticks < 5) return false;
                    ScreenShotHelper.saveScreenshot(
                        output,
                        "runtime_preview.png",
                        client.displayWidth,
                        client.displayHeight,
                        client.getFramebuffer());
                    close();
                    ysmu.LOG.info("[YSMU-DEBUG][PREVIEW] PASS generated and received 156x270 model card");
                    return true;
                }
                default -> throw new IllegalStateException();
            }
            return false;
        } catch (IOException failure) {
            throw new IllegalStateException("Preview acceptance failed", failure);
        }
    }

    private static void verify(PreviewStore store, PreviewKey key) throws IOException {
        var data = store.read(key);
        if (data == null) throw new AssertionError("No generated preview for " + key.model());
        var image = PreviewStore.decode(data);
        if (image.getWidth() != 156 || image.getHeight() != 270) throw new AssertionError("Preview resolution");
        int opaque = 0;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if ((image.getRGB(x, y) >>> 24) > 0) opaque++;
            }
        }
        if (opaque == 0 || opaque == image.getWidth() * image.getHeight())
            throw new AssertionError("Expected visible geometry against a transparent backdrop");
        image.flush();
        ysmu.LOG.info("[YSMU-DEBUG][PREVIEW] opaquePixels={} model={}", opaque, key.model());
    }

    @Override
    public void initGui() {
        if (card != null) card.dispose();
        card = new ModelButton(
            1,
            width / 2 - 26,
            height / 2 - 45,
            Pair.of(model, ClientModelManager.MODELS.get(model)),
            ModelSelectionTarget.of(client.thePlayer));
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTick) {
        drawDefaultBackground();
        card.drawButton(client, -1, -1);
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        MinecraftForge.EVENT_BUS.unregister(this);
        Config.MODEL_SCREEN_EAGER_LOADING = eager;
        if (card != null) card.dispose();
        if (client.currentScreen == this) client.displayGuiScreen(null);
    }
}
