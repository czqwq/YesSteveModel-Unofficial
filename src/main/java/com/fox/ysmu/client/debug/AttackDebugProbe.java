package com.fox.ysmu.client.debug;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.ScreenShotHelper;

import com.fox.ysmu.client.ClientProxy;
import com.fox.ysmu.util.ControllerUtils;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.AnimationState;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.builder.ILoopType;
import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** Opt-in real host left-click -> swing predicate -> authored controller -> engine/bone acceptance. */
final class AttackDebugProbe {

    private final Minecraft mc = Minecraft.getMinecraft();
    private final ResourceLocation model;
    private final File output;
    private final String label;
    private int phase, tick, passed, accepted;
    private ItemStack saved;
    private int slot;
    private boolean done, selected, tail;
    private double[] baseline;
    private int moved;
    private final Set<String> states = new LinkedHashSet<>();
    private final Set<String> clips = new LinkedHashSet<>();
    private final Set<String> traces = new LinkedHashSet<>();

    static boolean enabled() {
        return "1".equals(System.getenv("YSMU_DEBUG_ATTACK"));
    }

    AttackDebugProbe(ResourceLocation model, File output, int index) {
        this.model = model;
        this.output = output;
        this.label = "model" + index;
    }

    boolean tick() {
        if (done) return true;
        try {
            tick++;
            switch (phase) {
                case 0 -> {
                    slot = mc.thePlayer.inventory.currentItem;
                    saved = mc.thePlayer.inventory.mainInventory[slot];
                    mc.thePlayer.inventory.mainInventory[slot] = null;
                    mc.gameSettings.thirdPersonView = 2;
                    mc.gameSettings.hideGUI = false;
                    next();
                }
                case 1 -> {
                    if (tick < 15) return false;
                    baseline = pose();
                    check(click(), "host left-click starts empty-hand swing");
                    next();
                }
                case 2 -> {
                    observe();
                    if (tick == 4) screenshot("empty");
                    if (tick < 45) return false;
                    check(selected, "empty-hand attack resolves an actual engine clip");
                    check(moved > 0, "empty-hand attack changes bone pose");
                    checkTail();
                    mc.thePlayer.inventory.mainInventory[slot] = new ItemStack(Items.diamond_sword);
                    selected = false;
                    tail = false;
                    moved = 0;
                    next();
                }
                case 3 -> {
                    if (tick < 15) return false;
                    baseline = pose();
                    states.clear();
                    clips.clear();
                    traces.clear();
                    check(click(), "host left-click starts sword swing");
                    next();
                }
                case 4 -> {
                    observe();
                    if (tick == 4) screenshot("sword");
                    if (tick < 45) return false;
                    check(selected, "sword attack resolves an actual engine clip");
                    check(moved > 0, "sword attack changes bone pose");
                    checkTail();
                    if (ModelIdUtil.getModelDisplayName(model)
                        .contains("4_default_controllers"))
                        check(
                            states.contains("attack1") && !states.contains("attack2") && !states.contains("attack3"),
                            "single sword click emits one authored combo trigger");
                    states.clear();
                    clips.clear();
                    traces.clear();
                    next();
                }
                case 5 -> {
                    if (tick <= 25 && (tick - 1) % 4 == 0 && click()) accepted++;
                    observe();
                    if (tick == 18) screenshot("combo");
                    if (tick < 100) return false;
                    check(accepted >= 4, "repeated clicks restart host swings before prior swing ends");
                    if (ModelIdUtil.getModelDisplayName(model)
                        .contains("4_default_controllers"))
                        check(
                            states.contains("attack1") && states.contains("attack2") && states.contains("attack3"),
                            "authored default sword combo enters attack1/attack2/attack3");
                    if (ModelIdUtil.getModelDisplayName(model)
                        .contains("LaPluma"))
                        check(
                            clips.stream()
                                .anyMatch(
                                    s -> s.toLowerCase()
                                        .contains("swing")),
                            "LaPluma authored attack entries reach engine players");
                    check(!mc.thePlayer.isSwingInProgress, "host leaves swing state after clicks stop");
                    AnimationController<?> swing = controllers().get(ControllerUtils.SWING_CONTROLLER);
                    Animation swingClip = swing == null ? null : swing.getCurrentAnimation();
                    ILoopType requested = swingClip == null || swing.currentAnimationBuilder.getRawAnimationList()
                        .isEmpty() ? null
                            : swing.currentAnimationBuilder.getRawAnimationList()
                                .get(0).loopType;
                    ILoopType loop = requested == null && swingClip != null ? swingClip.loop : requested;
                    // IAnimationPredicate.java:26-33 preserves modern models' file-declared LOOP.
                    // Dragon's timeline-only swing:sword has no finite duration (upstream JsonAnimationUtils:141-168).
                    if (loop != null && loop.isRepeatingAfterEnd()) {
                        check(
                            swing.getAnimationState() == AnimationState.Running,
                            "file-declared repeating swing remains active after host swing ends");
                    } else {
                        check(
                            swingClip == null || swing.hasCurrentAnimationFinished()
                                || swing.getAnimationState() == AnimationState.Stopped,
                            "single-shot swing completes after recovery");
                    }
                    ysmu.LOG.info(
                        "[YSMU-DEBUG][ATTACK] model={} states={} clips={} accepted={}",
                        model,
                        states,
                        clips,
                        accepted);
                    finish();
                }
                default -> throw new IllegalStateException();
            }
        } catch (Exception | AssertionError failure) {
            restore();
            done = true;
            ysmu.LOG.error("[YSMU-DEBUG][ATTACK] model=" + model + " RESULT pass=" + passed + " fail=1", failure);
        }
        return done;
    }

    private void next() {
        phase++;
        tick = 0;
    }

    private boolean click() throws Exception {
        boolean before = mc.thePlayer.isSwingInProgress;
        int progress = mc.thePlayer.swingProgressInt;
        Method click = Minecraft.class.getDeclaredMethod("func_147116_af");
        click.setAccessible(true);
        click.invoke(mc);
        return mc.thePlayer.isSwingInProgress && (!before || mc.thePlayer.swingProgressInt < progress);
    }

    private Map<String, AnimationController> controllers() {
        return ClientProxy.getInstance()
            .getCustomPlayerEntity()
            .getFactory()
            .getOrCreateAnimationData(mc.thePlayer.getEntityId())
            .getAnimationControllers();
    }

    private void observe() throws Exception {
        AnimationController<?> swing = controllers().get(ControllerUtils.SWING_CONTROLLER);
        Animation clip = swing == null ? null : swing.getCurrentAnimation();
        if (clip != null) {
            if (tick <= 8 && swing.getAnimationState() != AnimationState.Stopped) selected = true;
            if (!mc.thePlayer.isSwingInProgress && tick >= 7
                && swing.getSyncTick() >= 6
                && swing.getAnimationState() == AnimationState.Running) tail = true;
        }
        double[] current = pose();
        int changes = 0;
        for (int i = 0; i < Math.min(current.length, baseline.length); i++)
            if (Math.abs(current[i] - baseline[i]) > 0.005) changes++;
        moved = Math.max(moved, changes);
        for (var entry : controllers().entrySet()) inspect(entry.getKey(), entry.getValue());
    }

    private void inspect(String name, AnimationController<?> controller) throws Exception {
        if (name.contains("swing")) {
            Animation animation = controller.getCurrentAnimation();
            if (animation != null) record(name, "", animation.animationName);
        }
        Field state = AnimationController.class.getDeclaredField("concurrentStateKey");
        state.setAccessible(true);
        Object key = state.get(controller);
        String stateName = "";
        if (key != null) {
            Field field = key.getClass()
                .getDeclaredField("name");
            field.setAccessible(true);
            stateName = String.valueOf(field.get(key));
        }
        Field players = AnimationController.class.getDeclaredField("concurrentPlayers");
        players.setAccessible(true);
        for (Object player : (List<?>) players.get(controller)) {
            Field applies = player.getClass()
                .getDeclaredField("applies");
            applies.setAccessible(true);
            Field child = player.getClass()
                .getDeclaredField("controller");
            child.setAccessible(true);
            AnimationController<?> engine = (AnimationController<?>) child.get(player);
            Animation animation = engine.getCurrentAnimation();
            if (applies.getBoolean(player) && animation != null) record(name, stateName, animation.animationName);
        }
    }

    private void record(String controller, String state, String clip) {
        String lower = clip.toLowerCase();
        if (!controller.contains("swing") && !lower.contains("attack")
            && !lower.contains("swing")
            && !lower.contains("swd")) return;
        states.add(state);
        clips.add(clip);
        String trace = controller + ":" + state + ":" + clip;
        if (traces.add(trace)) ysmu.LOG.info(
            "[YSMU-DEBUG][ATTACK] model={} phase={} hostSwing={} progress={} selected={}",
            model,
            phase,
            mc.thePlayer.isSwingInProgress,
            mc.thePlayer.swingProgressInt,
            trace);
    }

    private void checkTail() {
        // Only a clip longer than the six-tick vanilla swing can exercise this assertion.
        AnimationController<?> swing = controllers().get(ControllerUtils.SWING_CONTROLLER);
        Animation clip = swing == null ? null : swing.getCurrentAnimation();
        if (clip != null && clip.animationLength > 10)
            check(tail, "authored attack tail continues after vanilla swing flag clears");
        else ysmu.LOG.info("[YSMU-DEBUG][ATTACK] short/missing swing clip: tail assertion skipped");
    }

    private double[] pose() {
        GeoModel geometry = GeckoLibCache.getInstance()
            .getGeoModels()
            .get(ModelIdUtil.getMainId(model));
        List<Double> values = new ArrayList<>();
        if (geometry != null) for (GeoBone bone : geometry.topLevelBones) pose(bone, values);
        double[] result = new double[values.size()];
        for (int i = 0; i < result.length; i++) result[i] = values.get(i);
        return result;
    }

    private void pose(GeoBone bone, List<Double> values) {
        values.add((double) bone.getRotationX());
        values.add((double) bone.getRotationY());
        values.add((double) bone.getRotationZ());
        values.add((double) bone.getPositionX());
        values.add((double) bone.getPositionY());
        values.add((double) bone.getPositionZ());
        for (GeoBone child : bone.childBones) pose(child, values);
    }

    private void screenshot(String suffix) {
        ScreenShotHelper.saveScreenshot(
            output,
            label + "_attack_" + suffix + ".png",
            mc.displayWidth,
            mc.displayHeight,
            mc.getFramebuffer());
    }

    private void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
        ysmu.LOG.info("[YSMU-DEBUG][ATTACK] model={} PASS {}", model, message);
    }

    private void restore() {
        mc.thePlayer.inventory.mainInventory[slot] = saved;
    }

    private void finish() {
        restore();
        done = true;
        ysmu.LOG.info("[YSMU-DEBUG][ATTACK] model={} RESULT pass={} fail=0 maxPoseChanges={}", model, passed, moved);
    }
}
