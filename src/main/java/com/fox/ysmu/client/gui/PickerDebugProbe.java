package com.fox.ysmu.client.gui;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.ScreenShotHelper;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.common.MinecraftForge;

import org.lwjgl.input.Keyboard;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.entity.CustomGuiPlayerEntity;
import com.fox.ysmu.client.gui.button.ModelButton;
import com.fox.ysmu.client.gui.button.TextureButton;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.client.render.PlayerPhysicsSession;
import com.fox.ysmu.data.selection.ClientSelectionOwner;
import com.fox.ysmu.util.AnimatableCacheUtil;
import com.fox.ysmu.util.ControllerUtils;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import software.bernie.geckolib3.core.controller.AnimationController;

/**
 * Integrated fixture only. Exercises production screens with virtual pointer coordinates, without moving the OS cursor.
 */
public final class PickerDebugProbe implements AutoCloseable {

    private static final String POSE = "picker_pose";
    private static final String AUTHOR = "@PrismSmith";
    private static final int TIMEOUT = 20 * 90;

    private enum Step {
        OPEN,
        BROWSE,
        SEARCH,
        HOVER,
        IDLE,
        INTERACTIVE,
        STOP_HOVER,
        PAGES,
        SKIN,
        POSE,
        DRAGGED,
        RESET,
        STOPPED,
        SLEEP,
        HORSE,
        PIG,
        BOAT,
        RESTORE,
        RETURN
    }

    private final Minecraft mc;
    private final File output;
    private final ResourceLocation model;
    private final PlayerPhysicsSession session;
    private final boolean originalEager;
    private PlayerModelScreen picker;
    private PlayerTextureScreen textures;
    private TexturePreviewState view;
    private CustomGuiPlayerEntity preview;
    private ResourceLocation original;
    private ResourceLocation violet;
    private Step step = Step.OPEN;
    private int frames;
    private int ticks;
    private int settled;
    private int pointerX = -1;
    private int pointerY = -1;
    private int x;
    private int y;
    private int shots;
    private boolean closed;
    private Throwable renderFailure;

    public PickerDebugProbe(Minecraft mc, File output, ResourceLocation model, PlayerPhysicsSession session) {
        this.mc = mc;
        this.output = output;
        this.model = model;
        this.session = session;
        this.originalEager = Config.MODEL_SCREEN_EAGER_LOADING;
        check(
            mc.isIntegratedServerRunning() && "review_runtime".equals(model.getResourcePath()),
            "expected the isolated runtime world");
        MinecraftForge.EVENT_BUS.register(this);
    }

    public boolean ownsScreen() {
        return !closed && mc.currentScreen != null && (mc.currentScreen == picker || mc.currentScreen == textures);
    }

    // EntityRenderer.java:1136-1138. The event has final coordinates. Replace exactly this one draw so the
    // normal GuiScreen draws at the requested pointer without issuing a second animation update or GL pass.
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void draw(GuiScreenEvent.DrawScreenEvent.Pre event) {
        if (!ownsScreen() || event.gui != mc.currentScreen) return;
        event.setCanceled(true);
        if (renderFailure != null) return;
        try {
            event.gui.drawScreen(pointerX, pointerY, event.renderPartialTicks);
            frames++;
        } catch (RuntimeException | AssertionError | LinkageError failure) {
            renderFailure = failure;
        }
    }

    /** ModelDebugCapture advances this only after a new client frame. */
    public boolean tick() {
        if (renderFailure != null)
            throw new IllegalStateException("[YSMU-DEBUG][PICKER] FAIL draw " + step, renderFailure);
        if (++ticks >= TIMEOUT) check(false, "timeout, frames=" + frames + " animation=" + playing());
        if (step != Step.OPEN) {
            check(ownsScreen(), "screen unexpectedly closed");
            if (frames < 5 || ++settled < 6) return false;
        }
        switch (step) {
            case OPEN -> {
                if (ClientSelectionOwner.get()
                    .isWaitingForSelectionOrInstall()) return false;
                check(
                    ClientModelManager.MODELS.getOrDefault(model, List.of())
                        .size() == 5,
                    "prepare the fixture with --picker");
                Config.MODEL_SCREEN_EAGER_LOADING = true;
                picker = new PlayerModelScreen(mc.thePlayer);
                mc.displayGuiScreen(picker);
                x = (picker.width - 420) / 2;
                y = (picker.height - 235) / 2;
                int scale = new ScaledResolution(mc, mc.displayWidth, mc.displayHeight).getScaleFactor();
                ysmu.LOG.info(
                    "[YSMU-DEBUG][PICKER] START screen={}x{} origin={},{} scale={}",
                    picker.width,
                    picker.height,
                    x,
                    y,
                    scale);
                next(Step.BROWSE);
            }
            case BROWSE -> {
                shot("browser");
                var browser = field(picker, PlayerModelScreen.class, "browser", ModelBrowserState.class);
                search("#misc");
                check(
                    browser.models()
                        .isEmpty()
                        && browser.packs()
                            .stream()
                            .anyMatch(folder -> "misc/".equals(ModelBrowserState.entry(folder))),
                    "folder query");
                search("@review_runtime");
                check(
                    browser.models()
                        .isEmpty(),
                    "author query must not match the path");
                for (String query : List.of("review_runtime", "moonlit", "Picker Violet", AUTHOR)) {
                    search(query);
                    check(
                        browser.models()
                            .equals(List.of(ModelBrowserState.displayPath(model))),
                        "query " + query + " " + browser.models());
                }
                ysmu.LOG.info("[YSMU-DEBUG][PICKER] search path=true author=true tips=true localized=true folder=true");
                next(Step.SEARCH);
            }
            case SEARCH -> {
                shot("search");
                ModelButton card = modelCard();
                pointerX = card.xPosition + 24;
                pointerY = card.yPosition + 35;
                next(Step.HOVER);
            }
            case HOVER -> {
                ModelButton card = modelCard();
                var cardPreview = field(card, ModelButton.class, "preview", CustomGuiPlayerEntity.class);
                if (cardPreview == null || !cardPreview.canPlayModelSound()) return false;
                check(card.func_146115_a(), "card hover");
                shot("hover");
                picker.mouseClicked(pointerX, pointerY, 1);
                release(picker, pointerX, pointerY, 1);
                check(mc.currentScreen instanceof PlayerTextureScreen, "right-click texture navigation");
                check(!cardPreview.canPlayModelSound() && cardPreview.getQueryPlayer() == null, "card cleanup");
                textures = (PlayerTextureScreen) mc.currentScreen;
                view = field(textures, PlayerTextureScreen.class, "view", TexturePreviewState.class);
                pointerX = pointerY = -1;
                next(Step.IDLE);
            }
            case IDLE -> {
                preview = field(textures, PlayerTextureScreen.class, "preview", CustomGuiPlayerEntity.class);
                if (preview == null || !"idle".equals(playing())) return false;
                check(preview.getQueryPlayer() != null && preview.getQueryPlayer() != mc.thePlayer, "detached preview");
                check(!preview.canPlayModelSound() && view.selectedAnimation == null, "initial idle is muted");
                check(
                    view.animations.size() > 11 && view.animations.contains(POSE)
                        && view.animations.stream()
                            .noneMatch(n -> n.startsWith("——")),
                    "animation list");
                check(view.textures.size() == 5 && view.texturePage == 0 && view.animationPage == 0, "initial pages");
                original = view.texture;
                check(
                    "texture".equals(ClientModelMetadataRegistry.textureName(original)),
                    "initial texture " + original);
                shot("idle");
                pointerX = x + 170;
                pointerY = y + 100;
                next(Step.INTERACTIVE);
            }
            case INTERACTIVE -> {
                check(preview.canPlayModelSound(), "hover sound interaction");
                pointerX = button(1).xPosition + 5;
                pointerY = button(1).yPosition + 5;
                next(Step.STOP_HOVER);
            }
            case STOP_HOVER -> {
                check(!preview.canPlayModelSound(), "stop button excludes hover sound");
                pointerX = pointerY = -1;
                GuiButton card = button(30);
                click(7);
                check(
                    view.animationPage == 1 && view.texturePage == 0 && button(30) == card,
                    "animation paging preserves texture cards");
                click(5);
                check(view.texturePage == 1 && view.animationPage == 1, "independent texture page");
                next(Step.PAGES);
            }
            case PAGES -> {
                check(
                    buttons(textures).stream()
                        .filter(TextureButton.class::isInstance)
                        .count() == 1,
                    "last texture page");
                violet = ((TextureButton) button(30)).textureId();
                check("zz_violet".equals(ClientModelMetadataRegistry.textureName(violet)), "sorted final skin");
                shot("pages");
                click(30);
                check(violet.equals(view.texture), "texture click updates central preview");
                next(Step.SKIN);
            }
            case SKIN -> {
                if (!applied(violet)) return false;
                shot("skin");
                click(6);
                click(4);
                check(
                    view.texturePage == 0 && view.animationPage == 0 && violet.equals(view.texture),
                    "return pages retain selection");
                select(POSE);
                next(Step.POSE);
            }
            case POSE -> {
                if (!clip(POSE)) return false;
                shot("pose");
                drag(0, 20, -15);
                drag(1, 13, -9);
                // LWJGL 2 exposes only native wheel events. Exercise the same zoom mapping without OS input.
                view.zoom(2);
                click(3);
                check(
                    view.posX == 13 && view.posY == -69
                        && view.pitch == 10
                        && view.yaw == 195
                        && Math.abs(view.scale - 91.2f) < 0.001f
                        && !view.showGround,
                    "drag, zoom and ground");
                next(Step.DRAGGED);
            }
            case DRAGGED -> {
                shot("dragged");
                click(2);
                check(
                    view.posX == 0 && view.posY == -60
                        && view.scale == 80
                        && view.yaw == 165
                        && view.pitch == -5
                        && !view.showGround
                        && POSE.equals(view.selectedAnimation),
                    "reset view only");
                next(Step.RESET);
            }
            case RESET -> {
                shot("reset");
                click(3);
                click(1);
                next(Step.STOPPED);
            }
            case STOPPED -> {
                if (!"idle".equals(playing())) return false;
                check(
                    view.showGround && view.selectedAnimation == null && !preview.canPlayModelSound(),
                    "stop to idle");
                shot("stopped");
                select("sleep");
                next(Step.SLEEP);
            }
            case SLEEP -> {
                if (!clip("sleep")) return false;
                check(
                    preview.getQueryPlayer()
                        .isPlayerSleeping(),
                    "sleep pose reaches the preview subject");
                shot("sleep");
                select("ride");
                next(Step.HORSE);
            }
            case HORSE -> {
                if (!clip("ride")) return false;
                mount("horse");
                select("ride_pig");
                next(Step.PIG);
            }
            case PIG -> {
                if (!clip("ride_pig")) return false;
                mount("pig");
                select("boat");
                next(Step.BOAT);
            }
            case BOAT -> {
                if (!clip("boat")) return false;
                mount("boat");
                click(1);
                click(30);
                check(original.equals(view.texture), "restore original texture");
                next(Step.RESTORE);
            }
            case RESTORE -> {
                if (!applied(original) || !"idle".equals(playing())) return false;
                check(PlayerPhysicsSession.installed(mc.thePlayer) == session, "skin-only changes preserve physics");
                click(0);
                check(
                    mc.currentScreen == picker && preview.getQueryPlayer() == null && !preview.canPlayModelSound(),
                    "return and release central preview");
                check(AnimatableCacheUtil.ENTITIES_CACHE.size() == 0, "mount cleanup");
                preview = null;
                view = null;
                next(Step.RETURN);
            }
            case RETURN -> {
                check(AUTHOR.equals(searchBox().getText()) && modelCard() != null, "return preserves query");
                shot("return");
                close();
                ysmu.LOG.info(
                    "[YSMU-DEBUG][PICKER] PASS search, hover, paging, skin, animation, reset, mounts, cleanup shots={}",
                    shots);
                return true;
            }
        }
        return false;
    }

    private boolean applied(ResourceLocation texture) {
        var current = AppliedModelRegistry.applied(mc.thePlayer);
        return !ClientSelectionOwner.get()
            .isWaitingForSelectionOrInstall() && texture.equals(
                picker.getTarget()
                    .getTextureId())
            && current != null
            && texture.equals(current.textureId());
    }

    private void mount(String kind) {
        check(
            !preview.getQueryPlayer()
                .isPlayerSleeping(),
            "sleep pose released before riding");
        var entity = AnimatableCacheUtil.ENTITIES_CACHE.getIfPresent(new ResourceLocation(kind));
        check(entity != null && entity.worldObj == mc.theWorld, "preview mount " + kind);
        shot(kind);
    }

    private void search(String query) {
        picker.mouseClicked(x + 270, y + 12, 0);
        release(picker, x + 270, y + 12, 0);
        check(searchBox().isFocused(), "search field focus");
        picker.keyTyped((char) 0, Keyboard.KEY_END);
        int length = searchBox().getText()
            .length();
        for (int i = 0; i < length; i++) picker.keyTyped('\b', Keyboard.KEY_BACK);
        // lwjgl3ify 3.0.33's MixinGuiTextField redirects printable keys to its native input
        // buffer. Synthetic keyTyped calls have no such event. Deliver the committed text to
        // the same vanilla field and exercise the screen's real change handler.
        searchBox().writeText(query);
        picker.searchChanged();
        check(
            query.equals(searchBox().getText()),
            "typed query " + query + " actual=[" + searchBox().getText() + "] focused=" + searchBox().isFocused());
    }

    private GuiTextField searchBox() {
        return field(picker, PlayerModelScreen.class, "textField", GuiTextField.class);
    }

    private ModelButton modelCard() {
        return buttons(picker).stream()
            .filter(ModelButton.class::isInstance)
            .map(ModelButton.class::cast)
            .filter(card -> model.equals(card.modelId()))
            .findFirst()
            .orElseThrow();
    }

    private GuiButton button(int id) {
        return buttons(textures).stream()
            .filter(b -> b.id == id)
            .findFirst()
            .orElseThrow();
    }

    private void click(int id) {
        GuiButton button = button(id);
        check(button.enabled && button.visible, "disabled button " + id);
        int mx = button.xPosition + 5;
        int my = button.yPosition + 5;
        textures.mouseClicked(mx, my, 0);
        release(textures, mx, my, 0);
    }

    private void select(String animation) {
        int index = view.animations.indexOf(animation);
        check(index >= 0, "missing clip " + animation);
        int page = index / TexturePreviewState.ANIMATIONS_PER_PAGE;
        int delta = page - view.animationPage;
        for (int i = 0; i < Math.abs(delta); i++) click(delta < 0 ? 6 : 7);
        check(view.animationPage == page, "clip page for " + animation);
        click(10 + index % TexturePreviewState.ANIMATIONS_PER_PAGE);
        check(animation.equals(view.selectedAnimation), "select clip " + animation);
    }

    private String playing() {
        if (preview == null) return "";
        AnimationController<?> controller = preview.getFactory()
            .getOrCreateAnimationData(preview.hashCode())
            .getAnimationControllers()
            .get(ControllerUtils.CAP_CONTROLLER);
        var animation = controller == null ? null : controller.getCurrentAnimation();
        return animation == null ? "" : animation.animationName;
    }

    private boolean clip(String expected) {
        if (!expected.equals(playing())) return false;
        check(
            expected.equals(preview.getPreviewAnimation()) && preview.canPlayModelSound(),
            "selected clip owns sound interaction " + expected);
        return true;
    }

    private void drag(int button, int dx, int dy) {
        int mx = x + 175;
        int my = y + 100;
        textures.mouseClicked(mx, my, button);
        textures.mouseClickMove(mx + dx, my + dy, button, 20L);
        release(textures, mx + dx, my + dy, button);
    }

    private static void release(GuiScreen screen, int mx, int my, int button) {
        try {
            Method release = GuiScreen.class.getDeclaredMethod("mouseMovedOrUp", int.class, int.class, int.class);
            release.setAccessible(true);
            release.invoke(screen, mx, my, button);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Could not release picker input", error);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<GuiButton> buttons(GuiScreen screen) {
        return field(screen, GuiScreen.class, "buttonList", List.class);
    }

    private static <T> T field(Object instance, Class<?> owner, String name, Class<T> type) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return type.cast(field.get(instance));
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Missing debug observation " + name, error);
        }
    }

    private void next(Step target) {
        step = target;
        frames = 0;
        settled = 0;
        ysmu.LOG.info("[YSMU-DEBUG][PICKER] step={}", target);
    }

    private void shot(String label) {
        ScreenShotHelper
            .saveScreenshot(output, "picker_" + label + ".png", mc.displayWidth, mc.displayHeight, mc.getFramebuffer());
        shots++;
        ysmu.LOG.info(
            "[YSMU-DEBUG][PICKER] shot={} frames={} animation={} texture={} interactive={}",
            label,
            frames,
            playing(),
            view == null ? "" : view.texture,
            preview != null && preview.canPlayModelSound());
    }

    private void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError("[YSMU-DEBUG][PICKER] FAIL " + step + " " + detail);
    }

    @Override
    public void close() {
        if (closed) return;
        boolean active = ownsScreen();
        closed = true;
        MinecraftForge.EVENT_BUS.unregister(this);
        Config.MODEL_SCREEN_EAGER_LOADING = originalEager;
        if (active) mc.displayGuiScreen(null);
    }
}
