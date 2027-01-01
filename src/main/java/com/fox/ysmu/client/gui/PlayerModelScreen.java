package com.fox.ysmu.client.gui;

import java.awt.Desktop;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.PositionedSoundRecord;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.client.resources.I18n;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;

import org.apache.commons.lang3.tuple.Pair;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;

import com.fox.ysmu.Config;
import com.fox.ysmu.Tags;
import com.fox.ysmu.client.ClientFailedCatalogEntry;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.ClientPackInfo;
import com.fox.ysmu.client.ClientPackRegistry;
import com.fox.ysmu.client.ClientSelectionAccess;
import com.fox.ysmu.client.gui.button.ConfigCheckBox;
import com.fox.ysmu.client.gui.button.FailedCatalogModelButton;
import com.fox.ysmu.client.gui.button.FlatColorButton;
import com.fox.ysmu.client.gui.button.FlatIconButton;
import com.fox.ysmu.client.gui.button.FolderButton;
import com.fox.ysmu.client.gui.button.ModelButton;
import com.fox.ysmu.client.gui.button.StarButton;
import com.fox.ysmu.client.gui.button.TextureButton;
import com.fox.ysmu.client.gui.button.TextureCountButton;
import com.fox.ysmu.client.input.PlayerModelScreenKey;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.client.renderer.PreviewRefreshPolicy;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.network.NetworkHandler;
import com.fox.ysmu.network.message.RevokeModelGuiGrant;
import com.fox.ysmu.util.AnimatableCacheUtil;
import com.fox.ysmu.ysmu;

/**
 * Model selection GUI: a preview column on the left and a ten-slot grid on the right.
 * <p>
 * The grid is folder aware, ported from the upstream 1.20 catalog browser: models that live in a directory under
 * {@code config/ysmu/custom} are folded into one folder tile, clicking the tile lists the models inside it, the back
 * arrow (or a right-click) returns to the parent folder, and the current folder path is drawn above the grid. The
 * rules themselves live in {@link ModelBrowserState}.
 */
public class PlayerModelScreen extends GuiScreen {

    /**
     * Id of the selected model's settings icon. Deliberately far from the grid ids, which start at 11 and grow with the
     * page, so it can never collide with a tile.
     * <p>
     * 只在 {@link #canConfigureSelectedModel()} 成立时加入：编辑对象是本地玩家本人、所选模型 == 玩家当前穿戴模型、
     * 且该模型声明了设置表单。上游只配置当前模型（{@code ControlHandler.java:98-108}），owner 已决定删掉
     * "配置未穿戴模型"的移植自造入口。
     */
    private static final int MODEL_SETTINGS_BUTTON_ID = 50;
    private static final int SHOW_MODEL_ID_FIRST_BUTTON_ID = 51;
    /**
     * Id of the auth-category button. Upstream's category buttons carry no ids; this port's {@code actionPerformed}
     * switches on them, so it needs one that is free: 0-10 are the header and page buttons, 11-20 the grid tiles
     * (ten slots), 50/51 the two settings widgets.
     */
    private static final int AUTH_CATEGORY_BUTTON_ID = 52;

    private final ModelSelectionTarget target;
    private final WeakReference<World> world = new WeakReference<>(Minecraft.getMinecraft().theWorld);
    /** Which folder is open and which page each folder is on; static state inside, like upstream. */
    private final ModelBrowserState browser = new ModelBrowserState();
    // PlayerModelScreen.java:204-221,625-650 and PageImages.java:29-35. On 1.7 GuiScreen discards the widgets
    // before resize. The page owns its cover slots separately so surviving descriptors keep pending requests.
    private List<ClientPackInfo> pageCovers = List.of();
    private boolean switchingSelectionPage;
    /**
     * Decoded display path to model id for every model the client has, not only the visible category: the browser
     * returns paths, and a star-category listing must still resolve to the ids it filtered.
     */
    private Map<String, ResourceLocation> modelIdByPath = Map.of();
    private GuiTextField textField;
    private int x;
    private int y;
    private int lastClientModelCount = -1;
    private long catalogGeneration = -1;
    private List<ClientFailedCatalogEntry> failedCatalog = List.of();
    private int metadataVersion = -1;
    private Set<String> hiddenPaths = Set.of();
    private Object accessSnapshot;
    /** {@link ClientPackRegistry#version()} the tiles were built from, so late pack manifests refresh them. */
    private int lastPackVersion = -1;
    private boolean requestedModelSync;
    /** CU-16: 缩放因子在 initGui 时缓存，避免每帧重建 ScaledResolution。 */
    private int scaleFactor = 1;

    /**
     * CU-03: 该构造器可能在主菜单（{@code thePlayer == null}）被调用 —— 此时 target 持有 null 玩家并返回安全值
     * （预览实体为 null、型号/贴图为 null、apply 为 no-op），不会 NPE。新代码请优先使用
     * {@link #PlayerModelScreen(EntityPlayer)} 并显式传玩家，或在入口处就拒绝 null。
     */
    public PlayerModelScreen() {
        this(Minecraft.getMinecraft().thePlayer);
    }

    public PlayerModelScreen(EntityPlayer player) {
        this.target = ModelSelectionTarget.of(player);
    }

    /** Opens the same screen for a non-player entity, for example a companion handed over by another mod. */
    public PlayerModelScreen(ModelSelectionTarget target) {
        this.target = target;
    }

    public ModelSelectionTarget getTarget() {
        return target;
    }

    /**
     * Rebuilds the folder tree from the client's model list and applies the search box, the category and the open
     * folder. Folders are derived from the model ids themselves, so a pack that was added or removed while the screen
     * was open is picked up on the next call.
     */
    private void calculateModelList() {
        accessSnapshot = ClientModelAccess.snapshot();
        this.modelIdByPath = ModelBrowserState.catalogPaths(ClientModelManager.MODELS.keySet());
        // The server's pack manifests give folders their real name/description and cover; folders without one are
        // derived from the model paths alone.
        failedCatalog = OpenYsmModelSyncClient.activationFailures();
        this.browser.rebuild(
            this.modelIdByPath.keySet(),
            ClientPackRegistry.names(),
            ClientPackRegistry.descriptions(),
            failedCatalog.stream()
                .filter(entry -> !modelIdByPath.containsKey(entry.displayPath()))
                .toList());
        hiddenPaths = ServerSwitchState.hiddenModelPaths();
        String locale = ClientModelMetadataRegistry.currentLocale();
        this.browser.filter(
            this.textField == null ? "" : this.textField.getText(),
            this::needsAuth,
            this::isStarred,
            (path, query) -> {
                var id = modelIdByPath.get(path);
                if (!ClientModelAccess.permitsRuntimeContent(id)) return false;
                var metadata = ClientModelMetadataRegistry.get(id);
                return metadata != null && metadata.matchesSearch(locale, query);
            },
            hiddenPaths);
    }

    /** CatalogBrowserState.java:92-108 uses the same grants as the tile and texture navigation. */
    private boolean needsAuth(String displayPath) {
        ResourceLocation modelId = this.modelIdByPath.get(displayPath);
        return !ClientModelAccess.permitsRuntimeContent(modelId) || ClientSelectionAccess.needsAuth(modelId);
    }

    private boolean isStarred(String displayPath) {
        ResourceLocation modelId = this.modelIdByPath.get(displayPath);
        return modelId != null && this.target.isStarred(modelId);
    }

    /**
     * 模型设置图标/入口的显示与打开条件：当前选中的模型就是本地玩家正穿戴的那一个，且它声明了设置表单。
     * <p>
     * 三个条件缺一不可：
     * <ul>
     * <li>本屏编辑的必须是<b>本地玩家本人</b>（{@link ModelSelectionTarget#getPreviewEntity()} 与
     * {@code Minecraft.thePlayer} 是同一个对象）。同伴模组可以把另一个玩家/非玩家实体经 NPC 选择器交给本屏
     * （{@link com.fox.ysmu.data.NPCData}），那种 target 的设置没有上游状态能承载：设置值只存在于
     * <b>本地玩家自己</b>的实体表达式运行时里（上游 {@code client/input/AnimationRouletteKey.java:40-46} 把本地玩家的
     * {@code PlayerAnimatableCapability} 交给 {@code AnimationRouletteScreen.java:100-112}）。</li>
     * <li>所选模型等于本地玩家 {@link ExtendedModelInfo} 的当前模型 —— 上游只允许配置发送者自己的当前模型
     * （{@code ControlHandler.java:98-108,314-329}）；"配置未穿戴模型"是移植自造的入口，owner 已决定删除
     * （{@code .agent/model-config-bug-audit.md} RC-7 第 5 条）。</li>
     * <li>该模型声明了至少一个带表单的按钮（{@link ModelConfigRegistry#hasSettings}）。</li>
     * </ul>
     * 模型屏重建（{@code initGui}）与点击时（{@code actionPerformed}）都走这一条判定，避免图标在选中项变化后仍可打开
     * 旧模型的面板。
     */
    private boolean canConfigureSelectedModel() {
        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayer local = mc == null ? null : mc.thePlayer;
        if (local == null || this.target.getPreviewEntity() != local) {
            return false;
        }
        ResourceLocation selectedModel = this.target.getModelId();
        if (selectedModel == null || !ClientModelAccess.permitsRuntimeContent(selectedModel)
            || !ModelConfigRegistry.hasSettings(selectedModel)) {
            return false;
        }
        ExtendedModelInfo info = ExtendedModelInfo.get(local);
        return info != null && selectedModel.equals(info.getModelId());
    }

    @Override
    public void setWorldAndResolution(Minecraft mc, int width, int height) {
        // GuiScreen.java:285-295 discards the old buttons before invoking initGui during a resize.
        disposePreviewButtons();
        super.setWorldAndResolution(mc, width, height);
    }

    @Override
    public void initGui() {
        // Suppress idle asset eviction while this preview is open (reference PlayerModelScreen.java:117).
        // Only the AssetManager subsystem reads this flag, and that subsystem no-ops while
        // Config.ENABLE_IDLE_ASSET_EVICTION is off.
        ClientModelManager.setGuiOpen(true);
        // 翻页 / 换分类 / 重新 initGui 都会丢掉旧按钮,而每个预览 tile 各自持有一个离屏 FBO(行 43):
        // 释放只能在这里做(参考的 disposePreviewButtons,其 PlayerModelScreen.java:449-459)。
        this.disposePreviewButtons();
        // clearWidgets() -> buttonList.clear()
        this.buttonList.clear();
        // Entering the screen replays every tile's preview animation from its first frame, like re-opening the
        // upstream catalog: the per-tile hover/focus state is dropped. The tiles' own animatables need no reset
        // because each tile owns one and disposePreviewButtons() closes it - which is also why
        // AnimatableCacheUtil.ANIMATABLE_CACHE is no longer cleared here: after the catalog moved to per-tile
        // CustomGuiPlayerEntity instances (upstream PlayerModelScreen.java:56) its only remaining reader is the
        // first-person arm (FirstPersonHandRenderer:593), and dropping that on every page flip would reset the arm's
        // animation clock and leave its FML ticker registered with nothing to unregister it.
        ModelPreviewAnimationState.resetAll();
        AnimatableCacheUtil.TEXTURE_GUI_CACHE.invalidateAll();
        // PlayerModelScreen.java:76-82 and ClientSessionScope.java:223-227. Attempt a reopen once per screen.
        // During negotiation the first real offer will populate it. Its generation change must not retry again.
        if (!ClientSelectionOwner.isLocal() && ClientModelManager.MODELS.isEmpty()
            && ClientModelAccess.previews()
                .isEmpty()
            && OpenYsmModelSyncClient.activationFailures()
                .isEmpty()
            && !this.requestedModelSync) {
            this.requestedModelSync = true;
            ClientModelManager.sendSyncModelMessage();
        }
        this.calculateModelList();
        this.lastClientModelCount = ClientModelManager.MODELS.size();
        catalogGeneration = ClientModelManager.currentGeneration();
        metadataVersion = ClientModelMetadataRegistry.version();
        this.lastPackVersion = ClientPackRegistry.version();

        this.x = (width - 420) / 2;
        this.y = (height - 235) / 2;
        // CU-16: 缓存缩放因子（initGui 在 setWorldAndResolution 之后调用，屏幕尺寸变化会重新 initGui）。
        this.scaleFactor = new ScaledResolution(mc, mc.displayWidth, mc.displayHeight).getScaleFactor();

        String perText = "";
        boolean focus = false;
        if (textField != null) {
            perText = textField.getText();
            focus = textField.isFocused();
        }
        // Upstream's search box is 140 wide (PlayerModelScreen.java:131), which is what leaves room for the category
        // row at x+288/x+308/x+328 (:186-188). This port had widened it to 158, ending at x+302 and therefore under the
        // star button once the auth button took its upstream slot; the width is back to upstream's so the three
        // category buttons keep upstream's positions without overlapping the box.
        textField = new GuiTextField(this.fontRendererObj, x + 144, y + 6, 140, 16);
        textField.setText(perText);
        textField.setTextColor(0xF3EFE0);
        textField.setFocused(focus);
        textField.setCursorPositionEnd();

        // 按钮创建和点击逻辑分离 使用唯一的 ID 来标识按钮
        // addRenderableWidget -> this.buttonList.add
        // CU-05: 贴图数量/收藏按钮与 ModelButton、STAR 过滤使用同一个 ModelSelectionTarget 主体。
        this.buttonList.add(new TextureCountButton(0, x + 5, y + 5, this.target));
        // Model information (authors with their avatars, tips, license). Upstream puts it in the header row; here the
        // header slot is taken by the texture counter, so it sits directly below it.
        this.buttonList
            .add(new FlatIconButton(7, x + 5, y + 27, 20, 20, 80, 16).setTooltips("gui.yes_steve_model.model.info"));
        this.buttonList
            .add(new FlatIconButton(1, x + 28, y + 5, 79, 20, 32, 16).setTooltips("gui.yes_steve_model.model.texture"));
        if (this.target.supportsStars()) {
            this.buttonList.add(new StarButton(2, x + 110, y + 5, this.target));
        }
        // Folder navigation: the back arrow only exists inside a folder, next to the breadcrumb. Upstream uses the
        // (0, 32) cell of the GUI atlas for it.
        if (!this.browser.currentPack()
            .isEmpty()) {
            this.buttonList.add(new FlatIconButton(4, x + 110, y + 27, 20, 20, 0, 32).setTooltips("gui.back"));
        }
        this.buttonList
            .add(new FlatIconButton(3, x + 328, y + 5, 18, 18, 32, 0).setTooltips("gui.yes_steve_model.all_models"));
        // The category row is upstream's order and atlas cells: all (u=32), auth (u=48), star (u=0)
        // (PlayerModelScreen.java:186-188 adds them at x+328/x+308/x+288). Authorization exists for every target, so
        // this button is not gated on supportsStars() the way the star button is.
        this.buttonList.add(
            new FlatIconButton(AUTH_CATEGORY_BUTTON_ID, x + 308, y + 5, 18, 18, 48, 0)
                .setTooltips("gui.yes_steve_model.auth_models"));
        if (this.target.supportsStars()) {
            this.buttonList.add(
                new FlatIconButton(5, x + 288, y + 5, 18, 18, 0, 0).setTooltips("gui.yes_steve_model.star_models"));
        }
        this.buttonList
            .add(new FlatIconButton(6, x + 397, y + 5, 18, 18, 16, 16).setTooltips("gui.yes_steve_model.config"));
        // 所选模型自己的设置面板（包的 模型设置）：只有"所选模型就是本地玩家当前穿戴的模型、且它声明了表单"时才提供。
        // 全局选项图标仍在 (397, 5)；这一个在它下面，复用同一个设置图标。
        // owner 决定：删掉"配置未穿戴模型"的入口。上游只配置本地玩家当前的模型——服务端只接受 entity == sender 且必须是
        // 发送者当前模型（ControlHandler.java:98-108,314-329），GUI 也只拿本地玩家的 PlayerAnimatableCapability
        // （AnimationRouletteKey.java:40-46, AnimationRouletteScreen.java:100-112）；上游没有任何状态能承载"未穿戴模型的设置"（见
        // .agent/model-config-upstream-research.md §7.9 与 .agent/model-config-bug-audit.md RC-7 第 5 条）。
        if (canConfigureSelectedModel()) {
            this.buttonList.add(
                new FlatIconButton(MODEL_SETTINGS_BUTTON_ID, x + 397, y + 27, 18, 18, 16, 16)
                    .setTooltips("gui.yes_steve_model.model.config.title"));
        }
        this.buttonList.add(
            new FlatIconButton(8, x + 377, y + 5, 18, 18, 80, 0)
                .setTooltips("gui.yes_steve_model.open_model_folder.open"));
        // Upstream PlayerModelScreen.java:175-184 puts the switch at (x + 5, y - 22); it only changes the card
        // title, so the widget reads the config value and writes it back on press.
        this.buttonList.add(
            ConfigCheckBox.forLabel(
                SHOW_MODEL_ID_FIRST_BUTTON_ID,
                x + 5,
                y - 22,
                110,
                I18n.format("gui.yes_steve_model.show_model_id_first"),
                Config.SHOW_MODEL_ID_FIRST));
        this.buttonList
            .add(new FlatColorButton(9, x + 198, y + 215, 52, 14, I18n.format("gui.yes_steve_model.pre_page")));
        this.buttonList
            .add(new FlatColorButton(10, x + 308, y + 215, 52, 14, I18n.format("gui.yes_steve_model.next_page")));

        this.addGridButtons();
    }

    /** Fills the ten grid slots; folder tiles take the slots before model tiles, exactly like upstream's catalog. */
    private void addGridButtons() {
        int buttonId = 11;
        List<String> packs = this.browser.packs();
        List<String> models = this.browser.models();
        List<ClientPackInfo> covers = new ArrayList<>(10);
        for (int i = 0; i < 10; i++) {
            int slotIndex = i + this.browser.page() * 10;
            int xStart = x + 143 + 55 * (i % 5);
            int yStart = y + 28 + 93 * (i / 5);
            if (slotIndex < packs.size()) {
                String hierarchy = packs.get(slotIndex);
                ClientPackInfo pack = ClientPackRegistry.get(hierarchy);
                if (pack == null) pack = ClientPackRegistry.get(ModelBrowserState.manifestKey(hierarchy));
                // PlayerModelScreen.java:309-324. Only this page's pack buttons hold cover demand.
                if (pack != null) covers.add(pack);
                this.buttonList.add(
                    new FolderButton(buttonId++, xStart, yStart, hierarchy, this.browser.packName(hierarchy), pack));
                continue;
            }
            int modelIndex = slotIndex - packs.size();
            if (modelIndex >= 0 && modelIndex < models.size()) {
                ResourceLocation id = this.modelIdByPath.get(models.get(modelIndex));
                if (id != null) {
                    this.buttonList.add(
                        new ModelButton(
                            buttonId++,
                            xStart,
                            yStart,
                            Pair.of(
                                id,
                                ClientModelAccess.permitsRuntimeContent(id) ? ClientModelManager.MODELS.get(id)
                                    : List.of()),
                            target));
                }
                continue;
            }
            int failureIndex = modelIndex - models.size();
            if (failureIndex >= 0 && failureIndex < browser.failed()
                .size()) {
                buttonList.add(
                    new FailedCatalogModelButton(
                        buttonId++,
                        xStart,
                        yStart,
                        browser.failed()
                            .get(failureIndex)));
            }
        }
        replacePageCovers(covers);
    }

    // PlayerModelScreen.java:573-600 and PageImages.java:123-151. Release only descriptors leaving this page.
    private void replacePageCovers(List<ClientPackInfo> covers) {
        for (ClientPackInfo previous : pageCovers) {
            if (!covers.contains(previous)) ClientPackRegistry.release(previous);
        }
        pageCovers = covers;
    }

    // Minecraft.displayGuiScreen calls the old onGuiClosed before assigning the next screen (1.7.10:843-857).
    // Only transfers within this picker retain a companion mod's existing entity selection grant.
    void showSelectionPage(GuiScreen next) {
        if (!hasCurrentWorld()) return;
        boolean previous = switchingSelectionPage;
        switchingSelectionPage = true;
        try {
            mc.displayGuiScreen(next);
        } finally {
            switchingSelectionPage = previous;
        }
    }

    private boolean editingSelf() {
        return mc.thePlayer != null && target.getPreviewEntity() == mc.thePlayer;
    }

    // ModelScreen.java:34-54,87-98. An old local player must not become a non-player selection target on respawn.
    boolean hasCurrentWorld() {
        return mc.theWorld != null && world.get() == mc.theWorld
            && mc.thePlayer != null
            && (!(target instanceof PlayerModelTarget) || target.getGrantId() != -1 || editingSelf());
    }

    // PlayerModelScreen.java:114-124,138-163. Companion targets have their own server-granted selection route.
    boolean permitsTextureModel(ResourceLocation model) {
        return model != null && hasCurrentWorld()
            && ClientModelAccess.permitsRuntimeContent(model)
            && !ClientSelectionAccess.needsAuth(model)
            && ClientModelManager.MODELS.containsKey(model)
            && (!editingSelf() || ClientSelectionOwner.isLocal() || ServerSwitchState.canSwitchModel());
    }

    boolean selectTexture(ResourceLocation model, ResourceLocation texture) {
        if (!permitsTextureModel(model)) return false;
        var textures = ClientModelManager.MODELS.get(model);
        if (textures == null || !textures.contains(texture)) return false;
        // PlayerModelScreen.java:93-107 uses select for an explicit texture, even on a different model.
        // selectCard would let a remembered skin override the one just clicked.
        if (target instanceof PlayerModelTarget && editingSelf()) return ClientSelectionOwner.get()
            .select(model, texture);
        target.apply(model, texture);
        return true;
    }

    private boolean openTextures(ResourceLocation model) {
        if (!permitsTextureModel(model) || editingSelf() && ClientSelectionOwner.get()
            .isWaitingForSelectionOrInstall()) return false;
        // CatalogModelButton.java:101-105 handles the click even while the FULL resource is pending.
        // PreviewCard.usePreview requests it on hover. PlayerModelScreen.java:143-160 opens only on Ready.
        if (!ClientModelManager.isModelPublished(model)) return true;
        var textures = ClientModelManager.MODELS.get(model);
        if (textures != null) showSelectionPage(new PlayerTextureScreen(this, model, textures));
        return true;
    }

    // PlayerModelScreen.java:236-247 and ModelInfoScreen.java:76-104 use existing metadata and request
    // only the page's avatars. A verified MXC prefix or its hot sidecar already supplies these fields.
    // On 1.7 a language table alone can create a registry entry without any metadata declaration.
    static boolean hasCatalogModelInfo(ResourceLocation model, boolean mxcReady) {
        if (!mxcReady) return false;
        if (!ModelConfigRegistry.linksFor(model)
            .isEmpty()) return true;
        var info = ClientModelMetadataRegistry.get(model);
        return info != null
            && (!info.name.isBlank() || !info.tips.isBlank() || !info.license.isBlank() || !info.authors.isEmpty());
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (!hasCurrentWorld()) return;
        switch (button.id) {
            case 0:
                break;
            case 1:
                openTextures(this.target.getModelId());
                break;
            case 2:
                if (button instanceof StarButton) {
                    ((StarButton) button).doPress();
                    if (browser.category() == ModelBrowserState.Category.STAR) initGui();
                }
                break;
            case 3:
                if (this.browser.category() != ModelBrowserState.Category.ALL) {
                    this.browser.category(ModelBrowserState.Category.ALL);
                    this.initGui();
                }
                break;
            case 4:
                // Back arrow: leave the open folder.
                this.browser.backToParent();
                this.initGui();
                break;
            case 5:
                if (this.browser.category() != ModelBrowserState.Category.STAR) {
                    this.browser.category(ModelBrowserState.Category.STAR);
                    this.initGui();
                }
                break;
            case AUTH_CATEGORY_BUTTON_ID:
                // Upstream's addCategoryButton (:200-208) ignores a press on the category that is already selected.
                if (this.browser.category() != ModelBrowserState.Category.AUTH) {
                    this.browser.category(ModelBrowserState.Category.AUTH);
                    this.initGui();
                }
                break;
            case 6:
                showSelectionPage(new ConfigScreen(this));
                break;
            case 7:
                var model = target.getModelId();
                if (model != null && ClientModelAccess.permitsRuntimeContent(model)) {
                    boolean mxcReady = ClientModelManager.isModelRegisteredByConnection(model)
                        && OpenYsmModelSyncClient.presentationIdentity(model) != null;
                    // Legacy folders and missing catalog information still rely on geometry's extra_info.
                    if (!hasCatalogModelInfo(model, mxcReady)) ClientModelManager.ensureGeometry(model);
                    showSelectionPage(new ModelInfoScreen(this, model));
                }
                break;
            case 8:
                showSelectionPage(new OpenModelFolderScreen(this));
                break;
            case 9:
                if (this.browser.page() > 0) {
                    this.browser.page(this.browser.page() - 1);
                    this.initGui();
                }
                break;
            case 10:
                if (this.browser.page() < this.browser.maxPage()) {
                    this.browser.page(this.browser.page() + 1);
                    this.initGui();
                }
                break;
            case SHOW_MODEL_ID_FIRST_BUTTON_ID:
                Config.SHOW_MODEL_ID_FIRST = !Config.SHOW_MODEL_ID_FIRST;
                if (button instanceof ConfigCheckBox checkbox) {
                    checkbox.setChecked(Config.SHOW_MODEL_ID_FIRST);
                }
                Config.save();
                this.initGui();
                break;
            case MODEL_SETTINGS_BUTTON_ID:
                // 与 initGui 的显示条件同一条判定：面板只服务本地玩家当前穿戴的模型（见 canConfigureSelectedModel）。
                if (canConfigureSelectedModel()) {
                    this.mc.displayGuiScreen(new ModelConfigScreen(this, this.target.getModelId()));
                }
                break;
            default:
                if (button instanceof FolderButton folder) {
                    this.browser.enterPack(folder.getHierarchy());
                    this.initGui();
                } else if (button instanceof ModelButton card) {
                    // CatalogModelButton.java:87-90 and PlayerModelScreen.java:93-107 keep card selection
                    // (including repeated clicks on this model) distinct from choosing a specific texture.
                    if (target instanceof PlayerModelTarget && editingSelf()) {
                        card.doPress(ClientSelectionOwner.get()::selectCard);
                    } else {
                        card.doPress();
                    }
                }
                break;
        }
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        // 行 43:预览刷新预算每个渲染帧推进一次。参考把它挂在 ClientEventHandler.onRenderTick
        // (参考 :118),本任务不能改 ClientEventHandler;而这一页的两个平铺页屏幕就是该策略唯一的消费者,
        // 所以按渲染帧在这里推进一次,语义相同:先发布上一帧统计到的可见数量,再让按钮在这一帧里累加。
        PreviewRefreshPolicy.beginFrame();
        // renderBackground(graphics) -> drawDefaultBackground()
        this.drawDefaultBackground();

        this.drawGradientRect(x, y, x + 135, y + 235, 0xff_222222, 0xff_222222);
        this.drawGradientRect(x + 138, y, x + 420, y + 235, 0xff_222222, 0xff_222222);
        this.drawGradientRect(x + 351, y + 7, x + 352, y + 21, 0xFF_F3EFE0, 0xFF_F3EFE0);
        // textField.render -> textField.drawTextBox
        textField.drawTextBox();

        // CU-16: 使用 initGui 缓存的缩放因子。
        int scale = this.scaleFactor;
        int scissorX = (this.x + 5) * scale;
        int scissorY = mc.displayHeight - ((this.y + 200) * scale);
        int scissorW = 125 * scale;
        int scissorH = 171 * scale;
        // CU-13: scissor 必须在 finally 里恢复，否则纸娃娃渲染一旦抛异常，整个界面都会被裁剪。
        GL11.glEnable(GL11.GL_SCISSOR_TEST);
        try {
            GL11.glScissor(scissorX, scissorY, scissorW, scissorH);
            // func_147046_a(x,y,scale,toMouseX,toMouseY,entity)
            // CU-03: 预览实体为 null（主菜单打开的界面 / target 持有 null 玩家）时跳过纸娃娃，
            // 否则 GuiInventory.func_147046_a 会在 GuiInventory.java:96 解引用 null 而 NPE。
            EntityLivingBase preview = this.target.getPreviewEntity();
            if (preview != null) {
                GuiInventory.func_147046_a(x + 67, y + 190, 70, x + 67 - mouseX, y + 180 - 95 - mouseY, preview);
            }
        } finally {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        }

        ResourceLocation selectedModel = this.target.getModelId();
        if (selectedModel != null) {
            // PlayerModelScreen.java:448-460 resolves the preview label independently of the card.
            String leaf = ModelBrowserState.modelTitle(ModelBrowserState.displayPath(selectedModel));
            String modelName = Config.SHOW_MODEL_ID_FIRST || !ClientModelAccess.permitsRuntimeContent(selectedModel)
                ? leaf
                : ClientModelMetadataRegistry
                    .displayName(selectedModel, ClientModelMetadataRegistry.currentLocale(), leaf);
            if (editingSelf() && ClientSelectionOwner.get()
                .isWaitingForSelectionOrInstall()) {
                modelName = ".".repeat(1 + (int) (Minecraft.getSystemTime() / 250L % 3L));
            }
            // font -> fontRendererObj
            List<String> modelNameSplit = fontRendererObj.listFormattedStringToWidth(modelName, 125);
            int lineY = y + 205;
            for (String line : modelNameSplit) {
                int nameWidth = fontRendererObj.getStringWidth(line);
                this.drawString(fontRendererObj, line, x + (135 - nameWidth) / 2, lineY, 0xF3EFE0);
                lineY += 10;
            }
        }

        // Breadcrumb of the open folder, drawn above the grid like upstream's "currentPack" line.
        if (!this.browser.currentPack()
            .isEmpty()) {
            this.drawString(
                fontRendererObj,
                ModelBrowserState.entry(this.browser.currentPack()),
                x + 142,
                y - 12,
                0xAAAAAA);
        }

        if (textField.getText()
            .isEmpty() && !textField.isFocused()) {
            this.drawString(
                fontRendererObj,
                EnumChatFormatting.ITALIC + I18n.format("gui.yes_steve_model.search"),
                x + 148,
                y + 10,
                0x777777);
        }

        // CU-18: 空模型列表时给出空态提示（此前只显示"1/1"，属误导性 UI）。
        if (this.browser.models()
            .isEmpty()
            && this.browser.failed()
                .isEmpty()
            && this.browser.packs()
                .isEmpty()) {
            String emptyText = I18n.format("gui.yes_steve_model.empty_models");
            this.drawString(
                fontRendererObj,
                emptyText,
                x + 138 + (282 - fontRendererObj.getStringWidth(emptyText)) / 2,
                y + 120,
                0x777777);
        }

        String pageInfo = "%d/%d".formatted(this.browser.page() + 1, this.browser.maxPage() + 1);
        this.drawString(
            fontRendererObj,
            pageInfo,
            x + 138 + (282 - fontRendererObj.getStringWidth(pageInfo)) / 2,
            y + 223 - fontRendererObj.FONT_HEIGHT / 2,
            0xF3EFE0);

        // 行 43:自动模式的实时读数(参考 PlayerModelScreen.java:337-341 把它单独放一行,因为和版本号拼在
        // 一起会被"前一页/后一页"按钮挡住)。文本与参考逐字一致、没有语言键,理由见 PreviewRefreshPolicy#describeMode。
        this.drawString(fontRendererObj, PreviewRefreshPolicy.describeMode(), x + 2, y + 216, 0x777777);
        String debugInfo = String.format("%s-%s", "1.7.10", Tags.VERSION);
        this.drawString(fontRendererObj, debugInfo, x + 2, y + 226, 0x555555);
        // super.render -> super.drawScreen, 这会绘制所有按钮
        super.drawScreen(mouseX, mouseY, partialTicks);
        // Render tooltips
        for (Object button : this.buttonList) {
            if (button instanceof FlatIconButton f) {
                if (f.func_146115_a() && f.tooltips != null && !f.tooltips.isEmpty()) {
                    this.func_146283_a(f.tooltips, mouseX, mouseY);
                }
            }
            if (button instanceof FailedCatalogModelButton failed && failed.containsPoint(mouseX, mouseY)) {
                this.func_146283_a(failed.tooltips(), mouseX, mouseY);
            }
            if (button instanceof ModelButton m && m.func_146115_a()) {
                // Read at the moment it is shown: the extra info comes from the model's geometry, which is parsed on
                // demand, so at construction time - when the screen has drawn nothing yet - it is usually not there.
                List<IChatComponent> tooltips = m.tooltips();
                if (!tooltips.isEmpty()) {
                    List<String> tooltipStrings = tooltips.stream()
                        .map(IChatComponent::getFormattedText)
                        .collect(Collectors.toList());
                    this.func_146283_a(tooltipStrings, mouseX, mouseY);
                }
            }
            if (button instanceof FolderButton folder) {
                if (folder.func_146115_a() && !folder.tooltips.isEmpty()) {
                    this.func_146283_a(folder.tooltips, mouseX, mouseY);
                }
            }
        }
    }

    // tick -> updateScreen
    @Override
    public void updateScreen() {
        if (!hasCurrentWorld()) {
            if (mc.currentScreen == this) mc.displayGuiScreen(null);
            return;
        }
        this.textField.updateCursorCounter();
        int currentModelCount = ClientModelManager.MODELS.size();
        // Pack manifests arrive in the same sync round as the models; when they land after the last model was
        // registered there is no count change to notice, so the pack version is watched as well.
        int currentPackVersion = ClientPackRegistry.version();
        if (currentModelCount != this.lastClientModelCount || currentPackVersion != this.lastPackVersion
            || catalogGeneration != ClientModelManager.currentGeneration()
            || !failedCatalog.equals(OpenYsmModelSyncClient.activationFailures())
            || accessSnapshot != ClientModelAccess.snapshot()
            || !hiddenPaths.equals(ServerSwitchState.hiddenModelPaths())
            || !textField.getText()
                .isBlank() && metadataVersion != ClientModelMetadataRegistry.version()) {
            this.initGui();
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int button) {
        if (!hasCurrentWorld()) return;
        this.textField.mouseClicked(mouseX, mouseY, button);
        // CatalogModelButton.java:94-106 and PlayerModelScreen.java:480-497. Right-clicking a card
        // opens its textures without first selecting it. Only an unhandled click goes up a folder.
        if (button == 1 || button == 0 && isCtrlKeyDown()) {
            for (Object widget : buttonList) {
                if (isCtrlKeyDown() && widget instanceof FailedCatalogModelButton failed
                    && failed.containsPoint(mouseX, mouseY)) {
                    if (button == 1) setClipboardString(failed.displayPath());
                    return;
                }
                if (!(widget instanceof ModelButton card) || !card.containsPoint(mouseX, mouseY)) continue;
                if (isCtrlKeyDown()) {
                    if (button == 1) setClipboardString(ModelBrowserState.displayPath(card.modelId()));
                    else if (mc.isSingleplayer()) openSourceDirectory(card.modelId());
                    return;
                }
                if (!card.needAuth() && openTextures(card.modelId())) return;
                break;
            }
        }
        super.mouseClicked(mouseX, mouseY, button);
        if (button == 1 && !this.browser.currentPack()
            .isEmpty()) {
            this.mc.getSoundHandler()
                .playSound(PositionedSoundRecord.func_147674_a(new ResourceLocation("gui.button.press"), 1.0F));
            this.browser.backToParent();
            this.initGui();
        }
    }

    // CatalogCardActions.java:12-24 and CatalogModelButton.java:109-121. Local sources only.
    private void openSourceDirectory(ResourceLocation model) {
        var path = ServerModelManager.registeredModelSource(model);
        if (path == null) return;
        try {
            var directory = Files.isDirectory(path) ? path : path.getParent();
            if (directory == null || !Files.isDirectory(directory)) throw new IOException("Missing model directory");
            Desktop.getDesktop()
                .open(directory.toFile());
        } catch (IOException | RuntimeException error) {
            ysmu.LOG.error("Failed to open the model directory for {}", model, error);
            if (mc.thePlayer != null) {
                mc.thePlayer.addChatMessage(new ChatComponentTranslation("gui.yes_steve_model.model.open_failed"));
            }
        }
    }

    // charTyped and keyPressed -> keyTyped
    @Override
    protected void keyTyped(char typedChar, int keyCode) {
        // PlayerModelScreen.java:513-530 checks the binding itself when closing. Alt is only needed to open it.
        if (!textField.isFocused() && keyCode > Keyboard.KEY_NONE
            && keyCode == PlayerModelScreenKey.PLAYER_MODEL_KEY.getKeyCode()) {
            mc.displayGuiScreen(null);
            return;
        }
        String perText = this.textField.getText();
        if (this.textField.textboxKeyTyped(typedChar, keyCode)) {
            if (!Objects.equals(perText, this.textField.getText())) {
                searchChanged();
            }
        } else {
            if (this.textField.isFocused() && keyCode != Keyboard.KEY_ESCAPE) {
                return; // 阻止其他按键（如E键）关闭GUI
            }
            super.keyTyped(typedChar, keyCode);
        }
    }

    void searchChanged() {
        this.browser.resetPage();
        this.initGui();
    }

    // mouseScrolled -> handleMouseInput
    @Override
    public void handleMouseInput() {
        super.handleMouseInput();
        int dWheel = Mouse.getEventDWheel();
        if (dWheel != 0 && mc.currentScreen == this) {
            int mouseX = Mouse.getEventX() * this.width / this.mc.displayWidth;
            int mouseY = this.height - Mouse.getEventY() * this.height / this.mc.displayHeight - 1;
            if (inRange(mouseX, mouseY)) {
                scrollPage(dWheel);
            }
        }
    }

    private boolean inRange(int mouseX, int mouseY) {
        boolean isInWidthRange = (x + 143) < mouseX && mouseX < (x + 430);
        boolean isInHeightRange = (y + 25) < mouseY && mouseY < (y + 235);
        return isInWidthRange && isInHeightRange;
    }

    private void scrollPage(int delta) {
        if (delta > 0 && this.browser.page() > 0) {
            this.browser.page(this.browser.page() - 1);
            this.mc.getSoundHandler()
                .playSound(PositionedSoundRecord.func_147674_a(new ResourceLocation("gui.button.press"), 1.0F));
            this.initGui();
        }
        if (delta < 0 && this.browser.page() < this.browser.maxPage()) {
            this.browser.page(this.browser.page() + 1);
            this.mc.getSoundHandler()
                .playSound(PositionedSoundRecord.func_147674_a(new ResourceLocation("gui.button.press"), 1.0F));
            this.initGui();
        }
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    /**
     * NF-01: 关闭界面时撤销 {@code api/ModelGuiApi} 发放的实体选择授权。
     * <p>
     * 包由 fix-network 交付（{@code network/message/RevokeModelGuiGrant}，packet id 98；
     * {@code NETWORK_PROTOCOL} 已随之 bump 到 2）。服务端 handler 只回收**发送者自己**的授权：
     * {@code RevokeModelGuiGrant.Handler}（{@code network/message/RevokeModelGuiGrant.java:51-68}）调用
     * {@code ModelGuiApi.revokeSelectionGrant(sender, entityId)}，而 ModelGuiApi 的授权表按发送者 UUID 归档，
     * 因此客户端即使伪造别人的 entity id 也撤不掉别人的授权。
     * <p>
     * {@code getGrantId() == -1} 表示"该 target 不需要授权"（本地玩家改自己，见
     * {@link ModelSelectionTarget#getGrantId()}），此时不发送。
     */
    @Override
    public void onGuiClosed() {
        // Start the post-close grace window during which idle asset eviction stays suppressed
        // (reference PlayerModelScreen.java:464).
        ClientModelManager.setGuiOpen(false);
        this.disposePreviewButtons();
        replacePageCovers(List.of());
        releaseSelectionGrant();
    }

    void releaseSelectionGrant() {
        if (switchingSelectionPage || !hasCurrentWorld()) return;
        int grantId = this.target.getGrantId();
        if (grantId != -1) {
            ysmu.LOG.debug("Model selection GUI closed, revoking grant for entity {}", grantId);
            NetworkHandler.CHANNEL.sendToServer(new RevokeModelGuiGrant(grantId));
        }
    }

    /**
     * Releases the off-screen FBO of every preview tile on this screen.
     * <p>
     * Called before {@code buttonList.clear()} in {@link #initGui()} (page flips, category switches, the model count
     * changing under an open screen) and from {@link #onGuiClosed()}. Without it each flip leaks one GL texture per
     * tile, because nothing else frees a {@code FboCache}. Reference {@code PlayerModelScreen.java:449-459}.
     */
    private void disposePreviewButtons() {
        for (Object button : this.buttonList) {
            if (button instanceof ModelButton modelButton) {
                modelButton.dispose();
            } else if (button instanceof TextureButton textureButton) {
                textureButton.dispose();
            }
        }
    }
}
