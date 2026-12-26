package com.fox.ysmu.client.gui;

import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.resources.I18n;

import org.lwjgl.input.Mouse;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.gui.button.ConfigCheckBox;
import com.fox.ysmu.client.gui.button.ConfigSlider;
import com.fox.ysmu.client.gui.button.FlatColorButton;

/**
 * 模组设置页。分页显示：第 1/2 页沿用参考分支的开关与循环按钮分组。
 * <p>
 * 本移植分支 {@code Config} 多出来的调试/调优字段（DEBUG_*、PARTICLE_Y_ADJUST、PARTICLE_ZERO_OFFSET、
 * GUI_POST_CLOSE_GRACE_SECONDS 等）**没有**对应的
 * {@code gui.yes_steve_model.config.*} 语言键，参考分支也没有为它们提供界面，因此它们只保留在
 * config/ysmu.cfg 里可改，不在此页暴露（不自行编造中英文文案）。
 */
public class ConfigScreen extends GuiScreen {

    private static final int PAGE_COUNT = 2;
    /**
     * Port-specific (owner-defined): id of the HUD paperdoll position entry. Opens {@link ExtraPlayerConfigScreen},
     * the existing drag/scale/yaw config screen, which now moves the real HUD live (see that class and
     * {@code .agent/phase77-hud-position-entry.md}). Upstream has no such button - its only entries are the
     * keybinding and the Android pause-screen wrench ({@code client/gui/AndroidCompat.java:41}) - so this follows the
     * owner's request and GT5 power-goggles' HUD-position UX.
     */
    private static final int HUD_POSITION_BUTTON_ID = 21;
    private static final int EAGER_LOADING_ID = 22;
    private static final int DISABLE_LOADING_ID = 23;
    private static final int LOADING_POSITION_ID = 24;

    private final PlayerModelScreen parent;
    private int page = 0;

    public ConfigScreen(PlayerModelScreen parent) {
        this.parent = parent;
    }

    @Override
    public void initGui() {
        this.buttonList.clear();
        int x = (width - 420) / 2;
        int y = (height - 235) / 2;

        // Return + page indicator (same row, top)
        this.buttonList.add(new FlatColorButton(0, x + 5, y, 80, 18, I18n.format("gui.yes_steve_model.model.return")));
        this.buttonList.add(
            new FlatColorButton(99, x + 300, y, 100, 18, I18n.format("gui.yes_steve_model.config.page", page + 1)));

        if (page == 0) {
            int i = 0;
            // ClientConfig.java:73-74 and ClientDemandCoordinator.java:418-427. Keep the existing HUD control
            // and page layout by using the free space in the header.
            this.buttonList.add(
                ConfigCheckBox.forLabel(
                    EAGER_LOADING_ID,
                    x + 89,
                    y,
                    207,
                    I18n.format("gui.yes_steve_model.config.model_screen_eager_loading"),
                    Config.MODEL_SCREEN_EAGER_LOADING));
            // 模型音效音量（上游 ClientConfig.SoundVolume，其设置页第一项）：0-100%，步进 5。
            // 拖拽由 ConfigSlider 自己跟踪鼠标并在 onChange 里实时写回，落盘仍走 onGuiClosed 的 Config.save()；
            // 因为 actionPerformed 的 switch 没有 id 20，点击滑条本身不做动作（值由拖动改变）。
            this.buttonList.add(
                new ConfigSlider(
                    20,
                    x + 5,
                    y + 25 + i++ * 22,
                    400,
                    "gui.yes_steve_model.config.sound_volume",
                    0.0,
                    100.0,
                    5.0,
                    Config.SOUND_VOLUME,
                    v -> Config.SOUND_VOLUME = v));
            addCheckbox(1, x + 5, y + 25 + i++ * 22, "disable_self_model", Config.DISABLE_SELF_MODEL);
            addCheckbox(2, x + 5, y + 25 + i++ * 22, "disable_other_model", Config.DISABLE_OTHER_MODEL);
            addCheckbox(4, x + 5, y + 25 + i++ * 22, "disable_self_hands", Config.DISABLE_SELF_HANDS);
            // 子实体开关：upstream 的设置页就在这一组里(`ClientConfig.java:48-52` 定义，其 `ConfigScreen.java:44-45`
            // 放复选框),所以本仓照做;文案用 upstream 的原文。
            addCheckbox(16, x + 5, y + 25 + i++ * 22, "disable_projectile_model", Config.DISABLE_PROJECTILE_MODEL);
            addCheckbox(17, x + 5, y + 25 + i++ * 22, "disable_vehicle_model", Config.DISABLE_VEHICLE_MODEL);
            addCheckbox(5, x + 5, y + 25 + i++ * 22, "disable_player_render", Config.DISABLE_PLAYER_RENDER);
            // HUD 纸娃娃位置设置（移植特有入口，owner 定义；GT5 能源护目镜式的拖拽定位）。
            // 打开 ExtraPlayerConfigScreen：复用现有拖拽/缩放/偏航界面，但显示并实时拖动真实 HUD。
            this.buttonList.add(
                new FlatColorButton(
                    HUD_POSITION_BUTTON_ID,
                    x + 5,
                    y + 25 + i++ * 22,
                    400,
                    20,
                    I18n.format("gui.yes_steve_model.config.hud_position")));
            addCheckbox(8, x + 5, y + 25 + i++ * 22, "gui_enhancements", Config.GUI_ENHANCEMENTS);
            // 预览刷新：点击循环离散值（0-4），文本置中与其他点击项一致
            this.buttonList.add(
                new FlatColorButton(
                    9,
                    x + 5,
                    y + 25 + i++ * 22,
                    400,
                    20,
                    I18n.format(
                        "gui.yes_steve_model.config.gui_model_preview_refresh." + Config.GUI_MODEL_PREVIEW_REFRESH)));
            // 具名并行槽位（NamedParallelExtraSlots）**不在游戏内调整**：池在实体初始化时
            // 注册，运行中改不了容量，改配置文件后重启才生效。这里曾经放一个 disabled 的
            // 只读按钮，点了没反应容易被当成 bug，已移除（值仍写在 config/ysmu.cfg 的
            // animation 组，README 有说明）。
        } else if (page == 1) {
            int i = 0;
            addCheckbox(
                3,
                x + 5,
                y + 25 + i++ * 22,
                "print_animation_roulette_msg",
                Config.PRINT_ANIMATION_ROULETTE_MSG);
            this.buttonList.add(
                ConfigCheckBox.forLabel(
                    13,
                    x + 89,
                    y,
                    207,
                    I18n.format("gui.yes_steve_model.config.hide_offhand_defoliage_axe"),
                    Config.HIDE_OFFHAND_DEFOLIAGE_AXE));
            int loadingY = y + 25 + i++ * 22;
            this.buttonList.add(
                ConfigCheckBox.forLabel(
                    DISABLE_LOADING_ID,
                    x + 5,
                    loadingY,
                    178,
                    I18n.format("gui.yes_steve_model.config.disable_loading_state_screen"),
                    !Config.SHOW_LOADING_PROGRESS));
            this.buttonList
                .add(new FlatColorButton(LOADING_POSITION_ID, x + 187, loadingY, 218, 20, loadingPositionLabel()));
            // 渲染其他模组背部模型：开关紧邻其下的缩放滑条，便于对照调整
            addCheckbox(7, x + 5, y + 25 + i++ * 22, "render_wearable", Config.RENDER_WEARABLE);
            // 可穿戴模型缩放：连续值用滑条（比多次点击方便）；范围与 Config 一致（0.1-5.0）
            this.buttonList.add(
                new ConfigSlider(
                    10,
                    x + 5,
                    y + 25 + i++ * 22,
                    400,
                    "gui.yes_steve_model.config.wearable_render_scale",
                    0.1,
                    5.0,
                    0.05,
                    Config.WEARABLE_RENDER_SCALE,
                    v -> Config.WEARABLE_RENDER_SCALE = v));
            this.buttonList.add(
                new FlatColorButton(
                    11,
                    x + 5,
                    y + 25 + i++ * 22,
                    400,
                    20,
                    I18n.format("gui.yes_steve_model.config.texture_target_size." + Config.TEXTURE_TARGET_SIZE)));
            this.buttonList.add(
                new FlatColorButton(
                    12,
                    x + 5,
                    y + 25 + i++ * 22,
                    400,
                    20,
                    I18n.format("gui.yes_steve_model.config.texture_vram_budget." + Config.TEXTURE_VRAM_BUDGET_MB)));
            // 防滑步（stride matching）设置：开关 + 基础倍率滑条
            // （平滑响应 AnimationSpeedMatchResponse 只留在 config 文件，不提供滑条）
            addCheckbox(14, x + 5, y + 25 + i++ * 22, "animation_speed_match", Config.ANIMATION_SPEED_MATCH);
            this.buttonList.add(
                new ConfigSlider(
                    15,
                    x + 5,
                    y + 25 + i++ * 22,
                    400,
                    "gui.yes_steve_model.config.animation_speed_match_base",
                    0.25,
                    4.0,
                    0.05,
                    Config.ANIMATION_SPEED_MATCH_BASE,
                    v -> Config.ANIMATION_SPEED_MATCH_BASE = v));
            // 磁盘几何烘焙缓存：移植特有，默认关（实测比重新烘焙慢，见 Config#ENABLE_BAKED_GEOMETRY_CACHE）。
            addCheckbox(18, x + 5, y + 25 + i++ * 22, "baked_geometry_cache", Config.ENABLE_BAKED_GEOMETRY_CACHE);
            addCheckbox(19, x + 5, y + 25 + i++ * 22, "baked_animation_cache", Config.ENABLE_BAKED_ANIMATION_CACHE);
        }
    }

    private static String loadingPositionLabel() {
        return I18n.format("gui.yes_steve_model.config.loading_state_position") + " "
            + Config.LOADING_STATE_POSITION.name();
    }

    private void addCheckbox(int id, int x, int y, String langKey, boolean value) {
        this.buttonList.add(new ConfigCheckBox(id, x, y, langKey, value));
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        switch (button.id) {
            case 0:
                showSelectionPage(parent);
                break;
            case 99:
                page = (page + 1) % PAGE_COUNT;
                this.initGui();
                break;
            case DISABLE_LOADING_ID:
                Config.SHOW_LOADING_PROGRESS = !Config.SHOW_LOADING_PROGRESS;
                ((ConfigCheckBox) button).setChecked(!Config.SHOW_LOADING_PROGRESS);
                break;
            case LOADING_POSITION_ID:
                Config.LOADING_STATE_POSITION = Config.LOADING_STATE_POSITION.next();
                button.displayString = loadingPositionLabel();
                break;
            case EAGER_LOADING_ID:
                Config.MODEL_SCREEN_EAGER_LOADING = !Config.MODEL_SCREEN_EAGER_LOADING;
                ((ConfigCheckBox) button).setChecked(Config.MODEL_SCREEN_EAGER_LOADING);
                break;
            case HUD_POSITION_BUTTON_ID:
                showSelectionPage(new ExtraPlayerConfigScreen(this));
                break;
            case 1:
            case 2:
            case 3:
            case 4:
            case 5:
            case 8:
            case 16:
            case 17:
                actionPage0(button);
                break;
            case 7:
            case 9:
            case 11:
            case 12:
            case 13:
            case 14:
            case 18:
            case 19:
                actionPage1(button);
                break;
        }
    }

    private void actionPage0(GuiButton button) {
        switch (button.id) {
            case 1:
                Config.DISABLE_SELF_MODEL = !Config.DISABLE_SELF_MODEL;
                ((ConfigCheckBox) button).doPress();
                break;
            case 2:
                Config.DISABLE_OTHER_MODEL = !Config.DISABLE_OTHER_MODEL;
                ((ConfigCheckBox) button).doPress();
                break;
            case 3:
                Config.PRINT_ANIMATION_ROULETTE_MSG = !Config.PRINT_ANIMATION_ROULETTE_MSG;
                ((ConfigCheckBox) button).doPress();
                break;
            case 4:
                Config.DISABLE_SELF_HANDS = !Config.DISABLE_SELF_HANDS;
                ((ConfigCheckBox) button).doPress();
                break;
            case 5:
                Config.DISABLE_PLAYER_RENDER = !Config.DISABLE_PLAYER_RENDER;
                ((ConfigCheckBox) button).doPress();
                break;
            case 8:
                Config.GUI_ENHANCEMENTS = !Config.GUI_ENHANCEMENTS;
                ((ConfigCheckBox) button).doPress();
                break;
            case 16:
                Config.DISABLE_PROJECTILE_MODEL = !Config.DISABLE_PROJECTILE_MODEL;
                ((ConfigCheckBox) button).doPress();
                break;
            case 17:
                Config.DISABLE_VEHICLE_MODEL = !Config.DISABLE_VEHICLE_MODEL;
                ((ConfigCheckBox) button).doPress();
                break;
        }
    }

    private void actionPage1(GuiButton button) {
        switch (button.id) {
            case 7:
                Config.RENDER_WEARABLE = !Config.RENDER_WEARABLE;
                ((ConfigCheckBox) button).doPress();
                break;
            case 9:
                // 循环 -1(自动) → 0(静态) → 1..4(每 N 帧)。取值域是 [-1, 4]，
                // 先 +2 抬到 [1, 6] 再取模，避免负数取模（Java 里 -1 % 6 == -1）。
                Config.GUI_MODEL_PREVIEW_REFRESH = ((Config.GUI_MODEL_PREVIEW_REFRESH + 2) % 6) - 1;
                button.displayString = I18n
                    .format("gui.yes_steve_model.config.gui_model_preview_refresh." + Config.GUI_MODEL_PREVIEW_REFRESH);
                break;
            case 13:
                Config.HIDE_OFFHAND_DEFOLIAGE_AXE = !Config.HIDE_OFFHAND_DEFOLIAGE_AXE;
                ((ConfigCheckBox) button).doPress();
                break;
            case 14:
                Config.ANIMATION_SPEED_MATCH = !Config.ANIMATION_SPEED_MATCH;
                ((ConfigCheckBox) button).doPress();
                break;
            case 18:
                Config.ENABLE_BAKED_GEOMETRY_CACHE = !Config.ENABLE_BAKED_GEOMETRY_CACHE;
                ((ConfigCheckBox) button).doPress();
                break;
            case 19:
                Config.ENABLE_BAKED_ANIMATION_CACHE = !Config.ENABLE_BAKED_ANIMATION_CACHE;
                ((ConfigCheckBox) button).doPress();
                break;
            case 11:
                Config.TEXTURE_TARGET_SIZE = nextTextureTargetSize(Config.TEXTURE_TARGET_SIZE);
                button.displayString = I18n
                    .format("gui.yes_steve_model.config.texture_target_size." + Config.TEXTURE_TARGET_SIZE);
                break;
            case 12:
                Config.TEXTURE_VRAM_BUDGET_MB = nextVramBudget(Config.TEXTURE_VRAM_BUDGET_MB);
                button.displayString = I18n
                    .format("gui.yes_steve_model.config.texture_vram_budget." + Config.TEXTURE_VRAM_BUDGET_MB);
                break;
        }
    }

    /** Cycles the VRAM texture-size target: 0 (off) -> 2048 -> 1024 -> 512 -> 256 -> 0. */
    private static int nextTextureTargetSize(int current) {
        switch (current) {
            case 0:
                return 2048;
            case 2048:
                return 1024;
            case 1024:
                return 512;
            case 512:
                return 256;
            default:
                return 0;
        }
    }

    /** Cycles the texture VRAM budget (MB): 0 (off) -> 128 -> 256 -> 512 -> 1024 -> 2048 -> 0. */
    private static int nextVramBudget(int current) {
        switch (current) {
            case 0:
                return 128;
            case 128:
                return 256;
            case 256:
                return 512;
            case 512:
                return 1024;
            case 1024:
                return 2048;
            default:
                return 0;
        }
    }

    @Override
    public void drawScreen(int pMouseX, int pMouseY, float pPartialTick) {
        this.drawDefaultBackground();
        super.drawScreen(pMouseX, pMouseY, pPartialTick);
    }

    /** 鼠标滚轮翻页（等同点击右上角页码按钮）；右键返回（等同左上角返回按钮）。 */
    @Override
    public void handleMouseInput() {
        int dWheel = Mouse.getDWheel();
        if (dWheel != 0) {
            page = (page + 1) % PAGE_COUNT;
            this.initGui();
            return;
        }
        super.handleMouseInput();
    }

    @Override
    protected void mouseClicked(int pMouseX, int pMouseY, int pButton) {
        // 右键：返回模型预览页（等同左上角返回按钮 id 0）
        if (pButton == 1) {
            showSelectionPage(parent);
            return;
        }
        super.mouseClicked(pMouseX, pMouseY, pButton);
    }

    void showSelectionPage(GuiScreen next) {
        if (parent == null) mc.displayGuiScreen(next);
        else parent.showSelectionPage(next);
    }

    void releaseSelectionGrant() {
        if (parent != null) parent.releaseSelectionGrant();
    }

    @Override
    public void onGuiClosed() {
        releaseSelectionGrant();
        Config.save();
    }
}
