package com.fox.ysmu.client.gui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.PositionedSoundRecord;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.ResourceLocation;

import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ModelTargetRetention;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.entity.CustomGuiPlayerEntity;
import com.fox.ysmu.client.gui.button.FlatColorButton;
import com.fox.ysmu.client.gui.button.FlatIconButton;
import com.fox.ysmu.client.gui.button.TextureButton;
import com.fox.ysmu.client.model.CustomPlayerModel;
import com.fox.ysmu.client.renderer.PreviewRefreshPolicy;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.util.AnimatableCacheUtil;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.RenderUtil;

/** Texture and animation browser. See upstream PlayerTextureScreen.java:105-187,216-267,270-365. */
public class PlayerTextureScreen extends GuiScreen {

    private static final int ANIMATION_FIRST = 10;
    private static final int TEXTURE_FIRST = 30;
    private final PlayerModelScreen parent;
    private final ResourceLocation modelId;
    private final String identity;
    private final ModelTargetRetention.Binding binding = new ModelTargetRetention.Binding();
    private final ResourceLocation mainId;
    private final ModelSelectionTarget target;
    private final TexturePreviewState view = new TexturePreviewState();
    private CustomGuiPlayerEntity preview;
    private AnimationStore animationSource;
    private List<ResourceLocation> textureSource;
    private FlatColorButton stopAnimation;
    private int x;
    private int y;
    private int guiScale;
    private int lastX;
    private int lastY;

    public PlayerTextureScreen(PlayerModelScreen parent, ResourceLocation modelId, List<ResourceLocation> textures) {
        this.parent = parent;
        this.modelId = modelId;
        this.identity = ModelIdentities.identity(modelId);
        this.mainId = ModelIdUtil.getMainId(modelId);
        this.target = parent.getTarget();
        this.textureSource = textures == null ? Collections.emptyList() : textures;
        this.view.textures(textureSource, preferredTexture());
    }

    private ResourceLocation preferredTexture() {
        // Right-clicking another model previews its declared default without committing a selection.
        ResourceLocation current = modelId.equals(target.getModelId()) ? target.getTextureId() : null;
        return CustomPlayerModel
            .resolveTexture(modelId, textureSource, current, ClientModelManager.DECLARED_DEFAULT_TEXTURES.get(modelId));
    }

    @Override
    public void setWorldAndResolution(Minecraft mc, int width, int height) {
        disposePreviewButtons();
        super.setWorldAndResolution(mc, width, height);
    }

    @Override
    public void initGui() {
        binding.bind(modelId);
        ClientModelManager.setGuiOpen(true);
        guiScale = new ScaledResolution(mc, mc.displayWidth, mc.displayHeight).getScaleFactor();
        x = (width - 420) / 2;
        y = (height - 235) / 2;
        disposePreviewButtons();
        buttonList.clear();
        buttonList.add(new FlatColorButton(0, x + 5, y, 80, 18, I18n.format("gui.yes_steve_model.model.return")));
        stopAnimation = new FlatIconButton(1, x + 281, y + 2, 16, 16, 64, 16)
            .setTooltips("gui.yes_steve_model.model.stop");
        stopAnimation.enabled = animationSource != null;
        buttonList.add(stopAnimation);
        buttonList
            .add(new FlatIconButton(2, x + 263, y + 2, 16, 16, 48, 16).setTooltips("gui.yes_steve_model.model.reset"));
        buttonList
            .add(new FlatIconButton(3, x + 245, y + 2, 16, 16, 64, 0).setTooltips("gui.yes_steve_model.model.ground"));
        addPageButton(4, 321, 213, 18, "<", view.texturePage > 0);
        addPageButton(5, 383, 213, 18, ">", view.texturePage < view.maxTexturePage());
        addPageButton(6, 11, 214, 16, "<", view.animationPage > 0);
        addPageButton(7, 63, 214, 16, ">", view.animationPage < view.maxAnimationPage());
        if (animationSource != null) addAnimationButtons();
        for (int slot = 0; slot < TexturePreviewState.TEXTURES_PER_PAGE; slot++) {
            int index = slot + view.texturePage * TexturePreviewState.TEXTURES_PER_PAGE;
            if (index >= view.textures.size()) break;
            buttonList.add(
                new TextureButton(
                    TEXTURE_FIRST + slot,
                    x + 306 + 56 * (slot % 2),
                    y + 5 + 104 * (slot / 2),
                    modelId,
                    view.textures.get(index),
                    target));
        }
    }

    private void addPageButton(int id, int dx, int dy, int size, String label, boolean enabled) {
        var button = new FlatColorButton(id, x + dx, y + dy, size, size, label);
        button.enabled = enabled;
        buttonList.add(button);
    }

    private void addAnimationButtons() {
        for (int slot = 0; slot < TexturePreviewState.ANIMATIONS_PER_PAGE; slot++) {
            int index = slot + view.animationPage * TexturePreviewState.ANIMATIONS_PER_PAGE;
            if (index >= view.animations.size()) break;
            String name = view.animations.get(index);
            String key = "gui.yes_steve_model.texture.button." + name.replace(':', '.');
            String label = I18n.format(key);
            if (label.equals(key)) label = name;
            String description = I18n.format(key + ".desc");
            var button = new FlatColorButton(
                ANIMATION_FIRST + slot,
                x + 5,
                y + 27 + 17 * slot,
                80,
                16,
                fontRendererObj.trimStringToWidth(label, 76));
            if (!description.equals(key + ".desc") || !label.equals(button.displayString)) {
                var tips = new ArrayList<String>();
                if (!description.equals(key + ".desc")) tips.add(EnumChatFormatting.GOLD + description);
                tips.add(
                    EnumChatFormatting.GRAY + I18n.format("gui.yes_steve_model.texture.button.animation_name", name));
                button.setTooltips(tips);
            }
            buttonList.add(button);
        }
    }

    // PlayerTextureScreen.java:78,260-267,321-336 resolves the page by published identity on every catalog change.
    private boolean currentModel() {
        return Objects.equals(identity, ModelIdentities.identity(modelId)) && parent.permitsTextureModel(modelId);
    }

    @Override
    public void updateScreen() {
        if (mc.currentScreen != this) return;
        if (!parent.hasCurrentWorld()) {
            mc.displayGuiScreen(null);
            return;
        }
        List<ResourceLocation> textures = ClientModelManager.MODELS.get(modelId);
        if (textures == null || !currentModel()) {
            parent.showSelectionPage(parent);
            return;
        }
        // ClientModelManager replaces the model's texture list and AnimationStore on republish.
        // Query names only after publication so the fallback model never supplies a temporary animation list.
        binding.bind(modelId);
        ClientModelManager.ensureBoundGeometry(modelId);
        AnimationStore ready = ClientModelManager.isModelPublished(mainId)
            ? ClientModelManager.animationStoreFor(mainId)
            : null;
        boolean changed = false;
        if (textures != textureSource) {
            textureSource = textures;
            view.textures(textures, preferredTexture());
            changed = true;
        }
        if (ready != animationSource) {
            releasePreview();
            animationSource = ready;
            if (ready != null) {
                preview = new CustomGuiPlayerEntity();
                view.animations(ready.names());
            }
            changed = true;
        }
        if (changed) initGui();
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (mc.currentScreen != this || !currentModel()) return;
        switch (button.id) {
            case 0 -> parent.showSelectionPage(parent);
            case 1 -> view.selectedAnimation = null;
            case 2 -> view.resetView();
            case 3 -> view.showGround = !view.showGround;
            case 4, 5 -> changePage(false, button.id == 4 ? -1 : 1, false);
            case 6, 7 -> changePage(true, button.id == 6 ? -1 : 1, false);
            default -> {
                if (button instanceof TextureButton texture) {
                    var requested = texture.textureId();
                    if (parent.selectTexture(modelId, requested)) view.texture = requested;
                } else if (button.id >= ANIMATION_FIRST && animationSource != null && !animationSource.isClosed()) {
                    int index = view.animationPage * TexturePreviewState.ANIMATIONS_PER_PAGE + button.id
                        - ANIMATION_FIRST;
                    if (index < view.animations.size()) view.selectedAnimation = view.animations.get(index);
                }
            }
        }
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTick) {
        if (!currentModel()) {
            if (preview != null) preview.setSoundInteraction(false);
            return;
        }
        PreviewRefreshPolicy.beginFrame();
        drawDefaultBackground();
        drawRect(x, y + 22, x + 90, y + 235, 0xff222222);
        drawRect(x + 93, y, x + 299, y + 235, 0xff222222);
        drawRect(x + 302, y, x + 420, y + 235, 0xff222222);
        if (preview != null && !animationSource.isClosed()
            && view.texture != null
            && ClientModelManager.isModelPublished(mainId)) {
            preview.setSoundInteraction(
                view.soundInteraction(inView(mouseX, mouseY) && !stopAnimation.mousePressed(mc, mouseX, mouseY)));
            preview.setPreviewAnimation(view.previewAnimation());
            GL11.glPushAttrib(GL11.GL_SCISSOR_BIT);
            try {
                GL11.glEnable(GL11.GL_SCISSOR_TEST);
                GL11.glScissor(
                    (x + 93) * guiScale,
                    mc.displayHeight - (y + 235) * guiScale,
                    206 * guiScale,
                    235 * guiScale);
                RenderUtil.renderTextureScreenEntity(
                    x + 189.5f + view.posX,
                    y + 197.5f + view.posY,
                    view.scale,
                    view.pitch,
                    view.yaw,
                    mc.thePlayer,
                    modelId,
                    view.texture,
                    view.showGround,
                    preview,
                    partialTick);
            } finally {
                GL11.glPopAttrib();
            }
        } else {
            if (preview != null) preview.setSoundInteraction(false);
            boolean failed = ClientModelManager.isGeometryFailed(modelId);
            String label = I18n.format("gui.yes_steve_model.texture.animation_" + (failed ? "failed" : "loading"));
            drawCenteredString(fontRendererObj, label, x + 45, y + 110, failed ? 0xffff5555 : 0xfff3efe0);
        }
        drawCenteredString(
            fontRendererObj,
            (view.texturePage + 1) + "/" + (view.maxTexturePage() + 1),
            x + 361,
            y + 223 - fontRendererObj.FONT_HEIGHT / 2,
            0xfff3efe0);
        drawCenteredString(
            fontRendererObj,
            (view.animationPage + 1) + "/" + (view.maxAnimationPage() + 1),
            x + 45,
            y + 218,
            0xfff3efe0);
        // The large, zoomable 3D preview can extend under the controls in this fixed-function pipeline.
        GL11.glPushAttrib(GL11.GL_DEPTH_BUFFER_BIT);
        try {
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            super.drawScreen(mouseX, mouseY, partialTick);
        } finally {
            GL11.glPopAttrib();
        }
        for (Object widget : buttonList) {
            if (widget instanceof FlatColorButton button && button.tooltips != null && button.func_146115_a()) {
                drawHoveringText(button.tooltips, mouseX, mouseY, fontRendererObj);
                break;
            }
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int button) {
        lastX = mouseX;
        lastY = mouseY;
        super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    protected void mouseClickMove(int mouseX, int mouseY, int button, long elapsed) {
        if (inView(mouseX, mouseY)) view.drag(button, mouseX - lastX, mouseY - lastY);
        lastX = mouseX;
        lastY = mouseY;
    }

    @Override
    public void handleMouseInput() {
        super.handleMouseInput();
        int raw = Mouse.getEventDWheel();
        if (raw == 0 || mc.currentScreen != this) return;
        int mx = Mouse.getEventX() * width / mc.displayWidth;
        int my = height - Mouse.getEventY() * height / mc.displayHeight - 1;
        if (inView(mx, my)) {
            // LWJGL 2 returns wheel units, 120 per notch on the desktop.
            view.zoom(raw / 120f);
        } else if (mx > x && mx < x + 90 && my > y + 22 && my < y + 235) {
            changePage(true, raw > 0 ? -1 : 1, true);
        } else if (mx > x + 302 && mx < x + 420 && my > y && my < y + 235) {
            changePage(false, raw > 0 ? -1 : 1, true);
        }
    }

    private void changePage(boolean animations, int delta, boolean playSound) {
        int current = animations ? view.animationPage : view.texturePage;
        int max = animations ? view.maxAnimationPage() : view.maxTexturePage();
        int next = Math.max(0, Math.min(max, current + delta));
        if (next == current) return;
        if (animations) view.animationPage = next;
        else view.texturePage = next;
        if (playSound) mc.getSoundHandler()
            .playSound(PositionedSoundRecord.func_147674_a(new ResourceLocation("gui.button.press"), 1.0F));
        if (animations) {
            // Animation pagination does not replace the texture grid or discard its framebuffer previews.
            buttonList.removeIf(widget -> widget instanceof FlatColorButton button && button.id >= ANIMATION_FIRST);
            for (Object widget : buttonList) {
                if (widget instanceof FlatColorButton button) {
                    if (button.id == 6) button.enabled = next > 0;
                    if (button.id == 7) button.enabled = next < max;
                }
            }
            if (animationSource != null) addAnimationButtons();
        } else {
            initGui();
        }
    }

    private boolean inView(int mx, int my) {
        return mx > x + 93 && mx < x + 299 && my > y && my < y + 235;
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    @Override
    public void onGuiClosed() {
        binding.close();
        ClientModelManager.setGuiOpen(false);
        disposePreviewButtons();
        releasePreview();
        AnimatableCacheUtil.ENTITIES_CACHE.invalidateAll();
        parent.releaseSelectionGrant();
    }

    private void releasePreview() {
        if (preview != null) preview.close();
        preview = null;
        animationSource = null;
    }

    private void disposePreviewButtons() {
        for (Object button : buttonList) {
            if (button instanceof TextureButton textureButton) textureButton.dispose();
        }
    }
}
