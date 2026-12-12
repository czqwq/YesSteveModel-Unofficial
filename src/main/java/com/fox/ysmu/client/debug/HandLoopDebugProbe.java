package com.fox.ysmu.client.debug;

import java.io.File;
import java.lang.reflect.Method;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.ScreenShotHelper;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientProxy;
import com.fox.ysmu.client.animation.store.AnimationResolution;
import com.fox.ysmu.util.ControllerUtils;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.AnimationState;
import software.bernie.geckolib3.core.builder.ILoopType;
import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** Opt-in acceptance: real held item, host bow use and left-click, then inspect actual engine playback. */
final class HandLoopDebugProbe {

    private final Minecraft mc = Minecraft.getMinecraft();
    private final ResourceLocation model;
    private final File output;
    private final String label;
    private final boolean old, fallback;
    private ItemStack saved;
    private int slot, phase, tick, passed;
    private boolean done;
    private AnimationController<?> sampled;
    private ILoopType effective;
    private float beforePose;
    private boolean moved;
    private int wraps;
    private double lastPosition;

    static boolean enabled() {
        return "1".equals(System.getenv("YSMU_DEBUG_HAND_LOOP"));
    }

    HandLoopDebugProbe(ResourceLocation model, File output, int index) {
        this.model = model;
        this.output = output;
        label = "model" + index;
        String name = ModelIdUtil.getModelDisplayName(model);
        old = !name.endsWith("new");
        fallback = name.endsWith("fallback");
    }

    boolean tick() {
        if (done) return true;
        try {
            tick++;
            switch (phase) {
                case 0 -> {
                    slot = mc.thePlayer.inventory.currentItem;
                    saved = mc.thePlayer.inventory.mainInventory[slot];
                    mc.thePlayer.inventory.mainInventory[slot] = new ItemStack(Items.bow);
                    mc.gameSettings.thirdPersonView = 2;
                    mc.gameSettings.hideGUI = false;
                    GeoModel geo = geometry();
                    check(
                        geo.properties.getOriginVersion() != null
                            && geo.properties.getOriginVersion() == (old ? 18 : 19),
                        "synced drawn model retains source version");
                    next();
                }
                case 1 -> {
                    if (tick == 8) sample(
                        ControllerUtils.HOLD_MAINHAND_CONTROLLER,
                        "hold_mainhand:bow",
                        ILoopType.EDefaultLoopTypes.LOOP,
                        "hold");
                    observe();
                    if (tick < 50) return false;
                    completion("hold", false);
                    check(moved, "hold changes actual arm pose");
                    KeyBinding.setKeyBindState(mc.gameSettings.keyBindUseItem.getKeyCode(), true);
                    invoke("func_147121_ag");
                    check(mc.thePlayer.isUsingItem(), "host right-click starts bow use");
                    next();
                }
                case 2 -> {
                    if (tick == 8) sample(
                        ControllerUtils.USE_CONTROLLER,
                        "use_mainhand:bow",
                        ILoopType.EDefaultLoopTypes.LOOP,
                        "use");
                    observe();
                    if (tick < 50) return false;
                    check(mc.thePlayer.isUsingItem(), "host continues bow use through completion window");
                    completion("use", false);
                    check(moved, "use changes actual arm pose");
                    KeyBinding.setKeyBindState(mc.gameSettings.keyBindUseItem.getKeyCode(), false);
                    mc.playerController.onStoppedUsingItem(mc.thePlayer);
                    mc.thePlayer.inventory.mainInventory[slot] = null;
                    next();
                }
                case 3 -> {
                    if (tick < 15) return false;
                    invoke("func_147116_af");
                    check(mc.thePlayer.isSwingInProgress, "host left-click starts empty-hand swing");
                    next();
                }
                case 4 -> {
                    if (tick == 4) sample(
                        ControllerUtils.SWING_CONTROLLER,
                        "swing_hand",
                        ILoopType.EDefaultLoopTypes.PLAY_ONCE,
                        "swing");
                    observe();
                    if (tick < 50) return false;
                    check(!mc.thePlayer.isSwingInProgress, "host swing flag has cleared");
                    completion("swing", true);
                    check(moved, "swing changes actual arm pose");
                    restore();
                    done = true;
                    ysmu.LOG.info("[YSMU-DEBUG][HAND-LOOP] model={} RESULT pass={} fail=0", model, passed);
                }
                default -> throw new IllegalStateException();
            }
        } catch (Exception | AssertionError failure) {
            restore();
            done = true;
            ysmu.LOG.error("[YSMU-DEBUG][HAND-LOOP] model=" + model + " RESULT pass=" + passed + " fail=1", failure);
        }
        return done;
    }

    private void sample(String controllerName, String clip, ILoopType legacyLoop, String suffix) throws Exception {
        sampled = ClientProxy.getInstance()
            .getCustomPlayerEntity()
            .getFactory()
            .getOrCreateAnimationData(mc.thePlayer.getEntityId())
            .getAnimationControllers()
            .get(controllerName);
        check(
            sampled != null && sampled.getCurrentAnimation() != null
                && clip.equals(sampled.getCurrentAnimation().animationName),
            suffix + " resolves expected engine clip");
        AnimationResolution resolution = ClientModelManager.animationStoreFor(ModelIdUtil.getMainId(model))
            .resolve(clip);
        check(resolution.fallback() == fallback, suffix + " resolution records actual default provenance");
        ILoopType override = sampled.currentAnimationBuilder.getRawAnimationList()
            .get(0).loopType;
        check(
            old && !fallback ? override == legacyLoop : override == null,
            suffix + " request matches upstream compatibility rule");
        Method method = AnimationController.class.getDeclaredMethod("currentLoopType");
        method.setAccessible(true);
        effective = (ILoopType) method.invoke(sampled);
        check(
            effective == (old && !fallback ? legacyLoop : resolution.animation().loop),
            suffix + " actual engine loop matches request/file");
        beforePose = armPose();
        moved = false;
        wraps = 0;
        lastPosition = sampled.getSyncTick();
        screenshot(suffix + "_start");
        ysmu.LOG.info(
            "[YSMU-DEBUG][HAND-LOOP] model={} channel={} override={} file={} effective={} fallback={}",
            model,
            suffix,
            override,
            resolution.animation().loop,
            effective,
            resolution.fallback());
    }

    private void observe() {
        if (sampled == null) return;
        if (Math.abs(armPose() - beforePose) > 0.005f) moved = true;
        double position = sampled.getSyncTick();
        if (position + 0.5 < lastPosition) wraps++;
        lastPosition = position;
    }

    private void completion(String suffix, boolean swing) {
        ysmu.LOG.info(
            "[YSMU-DEBUG][HAND-LOOP] model={} channel={} lateState={} finished={} position={} wraps={}",
            model,
            suffix,
            sampled.getAnimationState(),
            sampled.hasCurrentAnimationFinished(),
            sampled.getSyncTick(),
            wraps);
        if (!fallback) {
            boolean loops = swing ? !old : old;
            check(
                loops ? sampled.getAnimationState() == AnimationState.Running && wraps > 0
                    : sampled.hasCurrentAnimationFinished() || sampled.getAnimationState() == AnimationState.Stopped,
                suffix + (loops ? " repeats beyond declared duration" : " finishes once and stays stopped"));
        } else {
            check(
                sampled.getCurrentAnimation() != null && sampled.getCurrentAnimation().loop == effective,
                suffix + " inherited declaration remains unchanged");
        }
        screenshot(suffix + "_late");
    }

    private GeoModel geometry() {
        return GeckoLibCache.getInstance()
            .getGeoModels()
            .get(ModelIdUtil.getMainId(model));
    }

    private float armPose() {
        var bone = geometry().getBone("RightArm");
        return bone.isPresent() ? bone.get()
            .getRotationX() : 0;
    }

    private void invoke(String name) throws Exception {
        Method method = Minecraft.class.getDeclaredMethod(name);
        method.setAccessible(true);
        method.invoke(mc);
    }

    private void screenshot(String suffix) {
        ScreenShotHelper.saveScreenshot(
            output,
            label + "_hand_loop_" + suffix + ".png",
            mc.displayWidth,
            mc.displayHeight,
            mc.getFramebuffer());
    }

    private void next() {
        phase++;
        tick = 0;
        sampled = null;
    }

    private void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
        ysmu.LOG.info("[YSMU-DEBUG][HAND-LOOP] model={} PASS {}", model, message);
    }

    private void restore() {
        KeyBinding.setKeyBindState(mc.gameSettings.keyBindUseItem.getKeyCode(), false);
        mc.thePlayer.clearItemInUse();
        mc.thePlayer.inventory.mainInventory[slot] = saved;
    }
}
