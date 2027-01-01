package com.fox.ysmu.client.debug;

import java.io.File;
import java.io.StringReader;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.ScreenShotHelper;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.common.MinecraftForge;

import org.joml.Matrix4f;
import org.joml.Vector3f;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.rendering.YsmAnimationClip;
import com.fox.ysmu.api.rendering.event.RenderLayerEvent;
import com.fox.ysmu.api.rendering.event.RenderModelEvent;
import com.fox.ysmu.client.gui.PickerDebugProbe;
import com.fox.ysmu.client.preview.PreviewDebugProbe;
import com.fox.ysmu.client.render.PlayerPhysicsSession;
import com.fox.ysmu.model.resource.mxc.PhysicsDebug;
import com.fox.ysmu.ysmu;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;

/**
 * Opt-in integrated-server acceptance for the isolated review_runtime fixture. Exercises the real render
 * listeners and client commands. The harness selects the next model while debug selection is still live.
 */
public final class RuntimeDebugProbe implements AutoCloseable {

    private final Minecraft mc;
    private final File output;
    private final ResourceLocation model;
    private PreviewDebugProbe previewProbe;
    private PickerDebugProbe pickerProbe;
    private final Map<String, YsmAnimationClip> clips = YsmAnimationClip.read(new StringReader("""
        {"animations":{
            "action":{"animation_length":1,"bones":{"ReviewMarker":{
                "position":{"0":[0,0,0],"1":[2,4,6]},"rotation":[90,90,90]}}},
            "expression":{"animation_length":1,"bones":{"reviewmarker":{
                "rotation":{"0":[10,0,0],"1":[30,40,60]}}}}
        }}
        """), Set.of("action", "expression"));

    private PlayerPhysicsSession session;
    private int ticks;
    private int draws;
    private int hiddenTicks = -1;
    private int hiddenDraws;
    private boolean savedHud;
    private int savedCamera;
    private int layers;
    private Matrix4f bodyRoot;
    private boolean controllerPose;
    private boolean closed;
    private String failure;

    static boolean enabled(String label) {
        return "review_runtime".equals(label) && "1".equals(System.getenv("YSMU_DEBUG_RUNTIME"));
    }

    RuntimeDebugProbe(Minecraft mc, File output, ResourceLocation model) {
        this.model = model;
        this.mc = mc;
        this.output = output;
        mc.gameSettings.hideGUI = false;
        MinecraftForge.EVENT_BUS.register(this);
    }

    // Upstream GeoReplacedEntityRenderer.java:157-170. Observe the actual outgoing body and the following layer.
    @SubscribeEvent
    public void body(RenderModelEvent event) {
        if (closed || failure != null || event.target() != mc.thePlayer) return;
        try {
            var bones = event.bones();
            var marker = bones.get("ReviewMarker");
            if (marker == null) return;
            // Native projector.cc:395-436 and RawYsmModelAdapter.createPolyMeshPojo keep quads after sync.
            // Check the actual six faces and all eight corners of the fixture, including the native mesh path.
            if (draws == 0) {
                bodyRoot = event.pose();
                check(bodyRoot.isFinite(), "non-finite body root");
                var faces = marker.faces();
                check("Root".equals(marker.parent()), "marker parent " + marker.parent());
                check(faces.size() == 6, "marker face count " + faces.size());
                Vector3f min = new Vector3f(Float.POSITIVE_INFINITY);
                Vector3f max = new Vector3f(Float.NEGATIVE_INFINITY);
                for (var face : faces) {
                    check(face.length == 4, "marker quad");
                    for (var vertex : face) {
                        min.min(vertex);
                        max.max(vertex);
                    }
                }
                check(
                    near(max.x - min.x, .125) && near(max.y - min.y, .125) && near(max.z - min.z, .125),
                    "marker extents " + min + " .. " + max);
                int seen = 0;
                for (var face : faces) for (var vertex : face) {
                    int corner = (near(vertex.x, max.x) ? 1 : 0) | (near(vertex.y, max.y) ? 2 : 0)
                        | (near(vertex.z, max.z) ? 4 : 0);
                    seen |= 1 << corner;
                }
                check(seen == 255, "missing marker corner " + seen);
                ysmu.LOG.info(
                    "[YSMU-DEBUG][RUNTIME] marker parent={} cubes={} faces={} corners={}",
                    marker.parent(),
                    marker.cubes()
                        .size(),
                    faces.size(),
                    Integer.bitCount(seen));
            }
            check(marker.visible() && marker.childrenVisible(), "visibility restored after draw");
            float[] initial = marker.snapshot();
            for (int i = 0; i < initial.length; i++) {
                check(near(initial[i], i < 6 ? 0 : 1), "pose restored after draw");
            }
            var controller = bones.get("ReviewControl")
                .snapshot();
            if (draws == 0 || !controllerPose && draws == 15)
                ysmu.LOG.info("[YSMU-DEBUG][RUNTIME] controller sample={}", Arrays.toString(controller));
            controllerPose |= near(controller[4], 4);
            // MoreAnimation YsmAnimationBridge.java:228-283. The expression overrides rotation only.
            event.applyAnimations(clips.get("action"), 1.5, true, clips.get("expression"), 1.25);
            checkOverlay(marker.snapshot());
            marker.setHidden(false, true);
            draws++;
        } catch (RuntimeException | AssertionError error) {
            failure = "body " + error;
        }
    }

    @SubscribeEvent
    public void layer(RenderLayerEvent event) {
        if (closed || failure != null || event.target() != mc.thePlayer) return;
        try {
            var marker = event.bones()
                .get("ReviewMarker");
            if (marker == null) return;
            if (layers == 0) {
                Matrix4f layerRoot = event.poseStack();
                check(
                    bodyRoot != null && layerRoot.isFinite() && bodyRoot.equals(layerRoot, 1E-5F),
                    "layer root differs from body root");
                ysmu.LOG.info("[YSMU-DEBUG][RUNTIME] body and layer roots match");
                bodyRoot = null;
            }
            checkOverlay(marker.snapshot());
            check(marker.visible() && !marker.childrenVisible(), "layer sees body visibility edits");
            marker.setHidden(true, true);
            layers++;
        } catch (RuntimeException | AssertionError error) {
            failure = "layer " + error;
        }
    }

    private static void checkOverlay(float[] pose) {
        check(near(pose[3], 1) && near(pose[4], 2) && near(pose[5], 3), "looping action position");
        check(
            near(pose[0], Math.toRadians(-15)) && near(pose[1], Math.toRadians(-10))
                && near(pose[2], Math.toRadians(15)),
            "independently timed expression rotation");
    }

    private static boolean near(float actual, double expected) {
        return Math.abs(actual - expected) < 1E-4;
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError("[YSMU-DEBUG][RUNTIME] FAIL " + detail);
    }

    private void command(String args) {
        check(ClientCommandHandler.instance.executeCommand(mc.thePlayer, "/ysmclient physics " + args) == 1, args);
    }

    // PhysicsCommand.java:99-147. Only the final JSONL file proves publication. The Python verifier checks it.
    boolean tick() {
        if (pickerProbe != null) return pickerProbe.tick();
        if (previewProbe != null) {
            if (!previewProbe.tick()) return false;
            previewProbe = null;
            return startPicker();
        }
        check(failure == null, failure);
        if (hiddenTicks >= 0) return offscreen();
        if (++ticks == 10) {
            session = PlayerPhysicsSession.installed(mc.thePlayer);
            check(session != null, "native player physics installed");
            command("debug @s");
            check(PhysicsDebug.selected(session), "debug selection");
            command("layers all");
            command("select constraint 0");
            command("record start @s 12");
            check(PhysicsDebug.recording(mc.thePlayer), "record command started");
            KeyBinding.setKeyBindState(mc.gameSettings.keyBindForward.getKeyCode(), true);
        }
        if (ticks == 25) {
            KeyBinding.setKeyBindState(mc.gameSettings.keyBindForward.getKeyCode(), false);
            ScreenShotHelper
                .saveScreenshot(output, "runtime_physics.png", mc.displayWidth, mc.displayHeight, mc.getFramebuffer());
        }
        if (ticks < 32) return false;
        check(ticks < 200, "physics recording did not finish");
        if (PhysicsDebug.recording(mc.thePlayer)) return false;
        command("record status");
        var snapshot = session.debugSnapshot();
        check(snapshot != null && snapshot.bodyCount() == 3 && snapshot.jointCount() == 1, "native chain snapshot");
        check(session.diagnostic() == null && PhysicsDebug.selected(session), "manual selection survives recording");
        check(draws >= 2 && draws == layers, "draw and layer callbacks " + draws + "/" + layers);
        check(controllerPose, "multiline entry/exit and repeated transitions and animations");
        ysmu.LOG.info(
            "[YSMU-DEBUG][RUNTIME] overlay draws={} layers={} controller={} bodies={} joints={}",
            draws,
            layers,
            controllerPose,
            snapshot.bodyCount(),
            snapshot.jointCount());
        if ("1".equals(System.getenv("YSMU_DEBUG_OFFSCREEN"))) {
            savedCamera = mc.gameSettings.thirdPersonView;
            savedHud = Config.DISABLE_PLAYER_RENDER;
            hiddenTicks = 0;
            mc.gameSettings.thirdPersonView = 0;
            mc.gameSettings.hideGUI = true;
            Config.DISABLE_PLAYER_RENDER = true;
            return false;
        }
        return finish();
    }

    private boolean offscreen() {
        check(++hiddenTicks < 200, "offscreen physics recording did not finish");
        if (hiddenTicks == 8) {
            hiddenDraws = draws;
            command("record start @s 12");
            check(PhysicsDebug.recording(mc.thePlayer), "offscreen recording started");
        }
        if (hiddenTicks < 22 || PhysicsDebug.recording(mc.thePlayer)) return false;
        check(draws == hiddenDraws, "the hidden player body was drawn");
        check(PhysicsDebug.selected(session) && session.debugSnapshot() != null, "offscreen owner continuity");
        ScreenShotHelper
            .saveScreenshot(output, "runtime_offscreen.png", mc.displayWidth, mc.displayHeight, mc.getFramebuffer());
        ysmu.LOG.info("[YSMU-DEBUG][OFFSCREEN] PASS first person, HUD hidden, zero body draws");
        return finish();
    }

    private boolean finish() {
        close();
        if ("1".equals(System.getenv("YSMU_DEBUG_PREVIEW"))) {
            previewProbe = new PreviewDebugProbe(mc, output, model);
            return false;
        }
        return startPicker();
    }

    private boolean startPicker() {
        if (!"1".equals(System.getenv("YSMU_DEBUG_PICKER"))) return true;
        pickerProbe = new PickerDebugProbe(mc, output, model, session);
        return false;
    }

    boolean ownsPickerScreen() {
        return pickerProbe != null && pickerProbe.ownsScreen();
    }

    void checkReplacement() {
        check(
            session != null && PlayerPhysicsSession.installed(mc.thePlayer) == null
                && !PhysicsDebug.selected(session)
                && !PhysicsDebug.recording(mc.thePlayer),
            "physics owner and debugger retired on model change");
        ysmu.LOG.info("[YSMU-DEBUG][RUNTIME] PASS replacement released previous physics");
    }

    @Override
    public void close() {
        if (pickerProbe != null) pickerProbe.close();
        if (previewProbe != null) previewProbe.close();
        if (closed) return;
        closed = true;
        if (hiddenTicks >= 0) {
            Config.DISABLE_PLAYER_RENDER = savedHud;
            mc.gameSettings.hideGUI = false;
            mc.gameSettings.thirdPersonView = savedCamera;
            hiddenTicks = -1;
        }
        MinecraftForge.EVENT_BUS.unregister(this);
        KeyBinding.setKeyBindState(mc.gameSettings.keyBindForward.getKeyCode(), false);
        mc.gameSettings.hideGUI = true;
    }
}
