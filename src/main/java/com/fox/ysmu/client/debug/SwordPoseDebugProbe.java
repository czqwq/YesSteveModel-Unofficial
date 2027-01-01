package com.fox.ysmu.client.debug;

import java.io.File;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.ScreenShotHelper;

import com.fox.ysmu.client.ClientProxy;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.controller.AnimationController;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** Opt-in diagnostic of the dragon's authored parallel_2 pose, using actual host item changes. */
final class SwordPoseDebugProbe {

    private final Minecraft mc = Minecraft.getMinecraft();
    private final ResourceLocation model;
    private final File output;
    private ItemStack saved;
    private int slot, tick;
    private boolean done;

    static boolean enabled() {
        return "1".equals(System.getenv("YSMU_DEBUG_SWORD_POSE"));
    }

    SwordPoseDebugProbe(ResourceLocation model, File output) {
        this.model = model;
        this.output = output;
    }

    boolean tick() {
        if (done) return true;
        try {
            tick++;
            if (tick == 1) {
                slot = mc.thePlayer.inventory.currentItem;
                saved = mc.thePlayer.inventory.mainInventory[slot];
                equip(null);
                mc.gameSettings.thirdPersonView = 2;
                mc.gameSettings.hideGUI = false;
            }
            if (tick == 80) {
                dump("empty");
                screenshot("empty");
                equip(new ItemStack(Items.diamond_sword));
            }
            if (tick == 100) screenshot("sword_early");
            if (tick == 180) {
                screenshot("sword_late");
                double error = dump("sword");
                equip(saved);
                done = true;
                if (error > 0.0001) throw new AssertionError(
                    "Authored Bedrock pose must replace lower rotations; max error radians=" + error);
                ysmu.LOG.info("[YSMU-DEBUG][SWORD-POSE] RESULT pass=1 fail=0 maxErrorRadians={}", error);
            }
        } catch (Exception | AssertionError failure) {
            equip(saved);
            done = true;
            ysmu.LOG.error("[YSMU-DEBUG][SWORD-POSE] RESULT pass=0 fail=1", failure);
        }
        return done;
    }

    @SuppressWarnings("unchecked")
    private double dump(String phase) throws Exception {
        Map<String, AnimationController> controllers = ClientProxy.getInstance()
            .getCustomPlayerEntity()
            .getFactory()
            .getOrCreateAnimationData(mc.thePlayer.getEntityId())
            .getAnimationControllers();
        AnimationController<?> controller = controllers.get("parallel_2_controller");
        Field players = AnimationController.class.getDeclaredField("concurrentPlayers");
        players.setAccessible(true);
        boolean found = false;
        for (Object holder : (List<?>) players.get(controller)) {
            Field childField = holder.getClass()
                .getDeclaredField("controller");
            childField.setAccessible(true);
            AnimationController<?> child = (AnimationController<?>) childField.get(holder);
            if (child.getCurrentAnimation() != null) {
                String name = child.getCurrentAnimation().animationName;
                found |= "hold_sword_idle".equals(name);
                ysmu.LOG.info(
                    "[YSMU-DEBUG][SWORD-POSE] phase={} clip={} time={} parentAdditive={}",
                    phase,
                    name,
                    child.getSyncTick(),
                    controller.isAdditiveRotation());
            }
        }
        if ("sword".equals(phase) && !found) throw new AssertionError("Expected actual hold_sword_idle child");
        Field folded = AnimationController.class.getDeclaredField("concurrentFolded");
        folded.setAccessible(true);
        Map<String, ?> values = (Map<String, ?>) folded.get(controller);
        GeoModel geo = GeckoLibCache.getInstance()
            .getGeoModels()
            .get(ModelIdUtil.getMainId(model));
        double maxError = 0;
        for (String name : List.of("AllBody", "LeftLeg", "RightLeg", "LeftLowerLeg", "RightLowerLeg")) {
            var bone = geo.getBone(name)
                .orElseThrow();
            var initial = bone.getInitialSnapshot();
            double[] actual = { bone.getRotationX(), bone.getRotationY(), bone.getRotationZ() };
            double[] base = { initial.rotationValueX, initial.rotationValueY, initial.rotationValueZ };
            Object foldedBone = values.get(name);
            double[][] contribution = null;
            if (foldedBone != null) {
                Field active = foldedBone.getClass()
                    .getDeclaredField("active");
                active.setAccessible(true);
                if (active.getBoolean(foldedBone)) {
                    Field foldedValues = foldedBone.getClass()
                        .getDeclaredField("values");
                    foldedValues.setAccessible(true);
                    contribution = (double[][]) foldedValues.get(foldedBone);
                }
            }
            if ("sword".equals(phase) && (contribution == null || contribution[0][3] == 0))
                throw new AssertionError("Expected authored rotation for " + name);
            for (int axis = 0; axis < 3; axis++) {
                double expected = contribution == null ? base[axis] : base[axis] + contribution[0][axis];
                maxError = Math.max(maxError, Math.abs(expected - actual[axis]));
                ysmu.LOG.info(
                    "[YSMU-DEBUG][SWORD-POSE] phase={} bone={} axis={} actual={} authoredPlusBind={} error={}",
                    phase,
                    name,
                    axis,
                    actual[axis],
                    expected,
                    actual[axis] - expected);
            }
        }
        return maxError;
    }

    private void equip(ItemStack item) {
        mc.thePlayer.inventory.mainInventory[slot] = item;
        mc.playerController.sendSlotPacket(item, 36 + slot);
    }

    private void screenshot(String name) {
        ScreenShotHelper.saveScreenshot(
            output,
            "sword_pose_" + name + ".png",
            mc.displayWidth,
            mc.displayHeight,
            mc.getFramebuffer());
    }
}
