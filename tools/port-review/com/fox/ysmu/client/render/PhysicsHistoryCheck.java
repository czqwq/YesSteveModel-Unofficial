package com.fox.ysmu.client.render;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.ResourceLocation;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import com.fox.ysmu.client.animation.molang.CameraDistanceQuery;
import com.fox.ysmu.client.animation.molang.Rot2CameraFunction;
import com.fox.ysmu.client.render.PhysicsLodScheduler.Camera;
import com.fox.ysmu.client.render.PhysicsLodScheduler.Candidate;
import com.fox.ysmu.client.render.PhysicsLodScheduler.Mode;
import com.fox.ysmu.client.render.PhysicsLodScheduler.Settings;
import com.fox.ysmu.client.render.PlayerPhysicsSession.FrameCamera;
import com.fox.ysmu.nativebridge.NativePhysics.Action;
import com.fox.ysmu.nativebridge.NativePhysics.Root;

import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.IMolangPhysicsScope;
import software.bernie.geckolib3.core.molang.MolangPhysicsRuntime;
import software.bernie.geckolib3.core.molang.MolangStringPool;
import software.bernie.geckolib3.core.processor.AnimationProcessor;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.RiderPose;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;

public final class PhysicsHistoryCheck {
    private PhysicsHistoryCheck() {}

    public static void run() {
        var history = new PlayerPhysicsSession.History(1);
        Root origin = new Root(0, 0, 0, 0, 0, 0, 1);
        expect(history.decide(1, 0, 0, origin, false, true), Action.HOLD);
        expect(history.decide(1, 0, 0, origin, false, false), Action.RESET);
        history.root = origin;
        history.ticks = 10;
        history.published = 1;
        expect(history.decide(2, 10, 0, origin, false, false), Action.REUSE);
        expect(history.decide(2, 9, 0, origin, false, false), Action.REUSE);
        expect(history.decide(2, 11, 0, origin, true, false), null);
        expect(history.decide(3, 12, 0, origin, true, false), Action.ADVANCE);
        expect(history.decide(2, 15, 0, origin, true, false), Action.RESET);
        expect(history.decide(2, 11, 0, new Root(16, 0, 0, 0, 0, 0, 1), true, false), Action.RESET);
        expect(history.decide(2, 11, 1, origin, false, false), Action.RESET);
        history.hasDelta = true;
        history.discontinuity();
        if (history.hasDelta || history.root != null) throw new AssertionError("stale sample");
        if (!history.needsLanding()) throw new AssertionError("landing before first interpolation sample");
        history.processed = 4;
        if (history.needsLanding()) throw new AssertionError("ordinary sample cannot land again");
        history.held = true;
        if (!history.needsLanding()) throw new AssertionError("held sample must admit its landing");
        history.failed = true;
        if (history.needsLanding()) throw new AssertionError("failed physics cannot bypass the animation rate");
        System.out.println("PHYSICS_HISTORY_RESULT pass=14 fail=0");
        checkLod();
    }

    private static int passed;

    private static void checkLod() {
        var buffer = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
        // Vanilla zero yaw looks down +Z. This camera's four-block boom has been clipped to 1.25 blocks.
        new Matrix4f().translate(0, 0, -1.25f).rotateY((float) Math.PI).get(buffer);
        var rear = Camera.fromView(buffer, 20_000_000, 65.5, 12);
        check(close(rear.x(), 20_000_000) && close(rear.y(), 65.5) && close(rear.z(), 10.75),
            "third person collision and double precision origin");
        check(close(rear.lookZ(), 1) && close(rear.lookX(), 0) && close(rear.lookY(), 0), "rear camera facing");
        check(buffer.position() == 0 && close(buffer.get(14), -1.25), "shared ActiveRenderInfo buffer unchanged");
        new Matrix4f().translate(0, 0, -4).get(buffer);
        var front = Camera.fromView(buffer, 0, 0, 0);
        check(close(front.z(), 4) && close(front.lookZ(), -1), "front camera facing and offset");
        check(!front.candidate(3, false, 0, 0, 10).behindCamera(), "six block threshold");
        check(front.candidate(3, false, 0, 0, 10.1).behindCamera(), "distant behind");
        check(!front.candidate(3, false, 20, 0, 7).behindCamera(), "peripheral owner exempt from behind test");
        check(!front.candidate(3, true, 0, 0, 35).behindCamera(), "exempt owner never behind");
        new Matrix4f().scale(1, 0.7f, 2).rotateX((float) Math.PI / 2).get(buffer);
        var tilted = Camera.fromView(buffer, 0, 0, 0);
        check(close(tilted.lookY(), -1) && close(tilted.lookZ(), 0), "tilted view normalized");
        new Matrix4f().zero().get(buffer);
        check(Camera.fromView(buffer, 0, 0, 0) == null, "non-invertible matrix is ignored");
        checkCameraQueries();

        var lod = new PhysicsLodScheduler();
        var result = new ArrayList<Mode>();
        var settings = new Settings(true, 32, 16, 2, 30);
        var nearest = new Candidate(7, false, 9, false);
        var firstTie = new Candidate(1, false, 625, false);
        var lastTie = new Candidate(2, false, 625, false);
        var exempt = new Candidate(9, true, 4096, false);
        var order = List.of(firstTie, exempt, nearest, lastTie);
        lod.evaluate(order, settings, 10, 0, result);
        check(result.equals(List.of(Mode.REUSE_ONLY, Mode.FULL, Mode.FULL, Mode.SUSPENDED)),
            "nearest budget and stable tie with exempt owner");
        lod.evaluate(order, settings, 11, 0.5, result);
        check(result.get(0) == Mode.FULL, "reduced parity rotates");
        lod.evaluate(List.of(new Candidate(1, false, 256, false), new Candidate(2, false, 1024, false),
            new Candidate(3, false, 1024.01, false)), settings, 10, 1, result);
        check(result.equals(List.of(Mode.FULL, Mode.FULL, Mode.SUSPENDED)), "inclusive distance thresholds");
        lod.evaluate(order, new Settings(true, 32, 16, 0, 0), 11, 2, result);
        check(result.equals(List.of(Mode.SUSPENDED, Mode.FULL, Mode.SUSPENDED, Mode.SUSPENDED)),
            "zero capacity keeps local and debug");
        lod.evaluate(order, new Settings(false, 32, 16, 2, 30), 12, 3, result);
        check(result.stream().allMatch(mode -> mode == Mode.SUSPENDED), "disabled suspends all");
        var hidden = List.of(new Candidate(3, false, 64, true));
        lod.evaluate(hidden, settings, 13, 50.25, result);
        lod.evaluate(hidden, settings, 14, 80.24, result);
        check(result.equals(List.of(Mode.FULL)), "grace includes partial ticks");
        lod.evaluate(hidden, settings, 15, 80.25, result);
        check(result.equals(List.of(Mode.SUSPENDED)), "grace expires at the boundary");
        lod.evaluate(List.of(new Candidate(3, false, 64, false)), settings, 16, 81, result);
        lod.evaluate(hidden, settings, 17, 82, result);
        check(result.equals(List.of(Mode.FULL)), "returning to view resets grace");
        lod.evaluate(List.of(), settings, 18, 83, result);
        lod.evaluate(hidden, settings, 19, 122, result);
        check(result.equals(List.of(Mode.FULL)), "absent owner leaves no behind history");
        lod.clear();
        lod.evaluate(hidden, settings, 20, 160, result);
        check(result.equals(List.of(Mode.FULL)), "clear releases grace histories");
        check(PlayerPhysicsSession.runRequired(true, true, true), "hidden producer still publishes");
        check(!PlayerPhysicsSession.runRequired(false, false, true), "server disabled consumer");
        check(!PlayerPhysicsSession.runRequired(false, true, false), "client disabled consumer");
        check(PlayerPhysicsSession.runRequired(false, false, false), "ordinary consumer");
        animationFrameRate();
        nestedSnapshots();
        retainedPoses();
        completedWorldPose();
        System.out.println("PHYSICS_LOD_RESULT pass=" + passed + " fail=0");
    }

    private static void animationFrameRate() {
        check(AnimationFrameRate.limit(false, false, 100, 144) == 144, "local or origin uses display refresh");
        check(AnimationFrameRate.limit(true, true, 40, 144) == 144, "40 blocks inclusive");
        check(AnimationFrameRate.limit(true, true, 40.1F, 144) == 60, "mid range");
        check(AnimationFrameRate.limit(true, true, 64, 144) == 60, "64 blocks inclusive");
        check(AnimationFrameRate.limit(true, true, 64.1F, 144) == 30, "far range");
        check(AnimationFrameRate.limit(true, false, 1, 144) == 10, "offscreen even at close range");

        var cadence = new AnimationFrameRate();
        check(cadence.request(100, true, 1, 100), "new installation starts immediately");
        check(cadence.request(100, true, 1, 100), "observation does not consume pending tick");
        cadence.ticked();
        check(!cadence.request(100, true, 1, 100), "same time advances once");
        check(!cadence.request(101.9F, true, 1, 100), "offscreen holds");
        check(cadence.request(102, true, 1, 100), "offscreen advances at ten Hz");
        cadence.ticked();
        check(!cadence.request(102.19F, true, 1, 100), "offscreen accumulates");
        cadence.countRender();
        check(cadence.request(102.21F, true, 1, 100), "visible rate retains offscreen remainder");
        cadence.ticked();
        check(!cadence.request(101, true, 1, 100), "negative time does not advance");
        cadence.countRender();
        check(!cadence.request(102.4F, true, 65, 100), "far visible holds");
        cadence.countRender();
        check(cadence.request(102.9F, true, 65, 100), "far visible advances");
        cadence.ticked();

        var local = new AnimationFrameRate();
        check(local.request(10, false, 0, 100), "local starts");
        local.ticked();
        check(!local.request(10.11F, false, 0, 100), "local capped at display rate");
        check(local.request(10.21F, false, 0, 100), "unrendered local still uses display rate");
    }

    private static void nestedSnapshots() {
        var model = new GeoModel();
        var root = new GeoBone();
        var child = new GeoBone();
        var sibling = new GeoBone();
        root.name = child.name = sibling.name = "same";
        root.childBones.add(child);
        model.topLevelBones.add(root);
        model.topLevelBones.add(sibling);
        var order = model.sortedBones();
        check(order == model.sortedBones() && order.size() == 3 && order.get(0) == root
            && order.get(1) == child && order.get(2) == sibling, "model-owned pre-order includes duplicates");
        root.setPositionX(2);
        child.setPivotZ(7);
        sibling.setHidden(true, true);
        var world = ModelPoseSnapshot.capture(model);
        root.setPositionX(4);
        child.setPivotZ(8);
        sibling.setHidden(false, false);
        var hud = ModelPoseSnapshot.capture(model);
        world.apply();
        check(root.getPositionX() == 2 && child.getPivotZ() == 7 && sibling.isHidden(), "independent WORLD values");
        hud.restore();
        check(root.getPositionX() == 4 && child.getPivotZ() == 8 && !sibling.isHidden(), "nested snapshot restore");
        world.restore();
        ModelPoseSnapshot.capture(new GeoModel()).restore();
        check(root.getPositionX() == 2 && child.getPivotZ() == 7 && sibling.isHidden(), "empty snapshot after reuse");
    }

    private static void retainedPoses() {
        var model = new GeoModel();
        var bone = new GeoBone();
        model.topLevelBones.add(bone);
        var manager = new AnimationData();
        var id = new ResourceLocation("ysmu", "main");
        var texture = new ResourceLocation("ysmu", "first");
        var poses = manager.bindPlayerSession(id).poses;
        var slots = poses.slots(null, model, texture);
        var world = PlayerPoses.Source.WORLD;
        long frame = PlayerPhysicsSession.frameId();
        float yaw = (float) Math.toRadians(43.422);
        var head = new PlayerPoses.Head(1, -yaw);
        var hud = new PlayerPoses.Head(0, yaw);
        var pass = RenderContext.paperDollPass();
        check(PlayerPoses.select(pass, true, false, false) == world, "default HUD borrows the world pose");
        check(PlayerPoses.select(pass, true, true, false) == PlayerPoses.Source.PAPER_DOLL,
            "independently animated HUD keeps its own source");
        bone.setRotationY(0.75F);
        slots.publish(world, head);
        for (long drawFrame : new long[] { frame, frame + 1 }) {
            bone.setRotationY(0.75F + head.yaw());
            check(slots.restoreWorld(pass, () -> hud, drawFrame) == hud && bone.getRotationY() == 0.75F,
                "HUD uses its own angles on both sampled and skipped frames");
            check(slots.reuse(world) == head, "HUD does not replace the world head or advance its frame");
        }
        bone.setRotationY(3);
        var changed = new PlayerPoses.Head(3, 4);
        check(slots.restoreWorld(RenderContext.NONE, () -> changed, frame) == head,
            "same-frame world draw keeps its own angles");
        check(slots.restoreWorld(RenderContext.NONE, () -> changed, frame + 1) == changed && bone.getRotationY() == 0.75F,
            "skipped world tick restores uncoded pose with new head");
        bone.setRotationY(-1);
        check(slots.restoreWorld(RenderContext.NONE, () -> head, frame + 1) == changed && bone.getRotationY() == 0.75F,
            "same frame keeps recoded angles");
        slots.publish(world, changed);
        poses.releaseGeometry(Set.of(new GeoBone()));
        check(slots.reuse(world) == changed, "unrelated geometry is independent");
        poses.releaseGeometry(Set.of(bone));
        check(slots.reuse(world) == null, "geometry release clears snapshot");
        var replacement = poses.slots(null, model, texture);
        replacement.publish(world, head);
        manager.bindPlayerSession(new ResourceLocation("ysmu", "replacement"));
        check(replacement.reuse(world) == null, "reinstall clears snapshot");
        var last = manager.bindPlayerSession(id).poses.slots(null, model, texture);
        last.publish(world, head);
        manager.dispose();
        check(last.reuse(world) == null, "disposal clears snapshot");
    }

    private static void completedWorldPose() {
        var model = new GeoModel();
        var head = new GeoBone();
        head.name = "Head";
        var child = new GeoBone();
        child.name = "Child";
        child.parent = head;
        head.childBones.add(child);
        model.topLevelBones.add(head);
        var texture = new ResourceLocation("ysmu", "texture");
        var other = new ResourceLocation("ysmu", "other");
        var manager = new AnimationData();
        var poses = manager.bindPlayerSession(texture).poses;
        var slots = poses.slots(null, model, texture);
        var world = PlayerPoses.Source.WORLD;
        var angles = new PlayerPoses.Head(0, (float) Math.PI / 2);
        slots.publish(world, angles);
        check(slots.previousModelState() == null && pivot(slots) == 0, "pre-offset pose is not a completed output");
        head.setRotationY(angles.yaw());
        head.setCubesHidden(true);
        child.setPivotX(4);
        child.setPositionX(-12);
        child.setRenderColor(1, 2, 3);
        child.setRenderTransparency(4);
        child.setRenderGlow(7);
        var expected = RiderPose.locatorPose(child);
        slots.complete(world, RenderContext.NONE);
        var view = poses.previousModelState(null, model, texture);
        check(view != null && view.getBoneCount() == 2 && view.getBoneIndex("Child") == 1
            && view.getBoneIndex("missing") == -1 && view.getParentIndex(1) == 0
            && view.getParentIndex(0) == -1 && view.getBoneName(0).equals("Head"), "WORLD bone lookup");
        check(poses.previousModelState(null, new GeoModel(), texture) == null
            && poses.previousModelState(null, model, other) == null && view.isValid(), "read never rebinds slots");
        var second = new PlayerPoses().slots(null, model, texture);
        head.setRotationY(0);
        child.setPositionX(20);
        child.setPivotX(0);
        second.complete(world, RenderContext.NONE);
        slots.complete(world, RenderContext.paperDollPass());
        slots.complete(PlayerPoses.Source.PAPER_DOLL, RenderContext.paperDollPass());
        slots.complete(PlayerPoses.Source.SHADOW, RenderContext.SHADOW);
        slots.complete(PlayerPoses.Source.INVENTORY, RenderContext.inventoryPass());
        check(!view.isVisible(0) && view.hasPose(0) && view.isVisible(1), "hidden cubes retain child transform");
        var matrix = view.getPose(1, new Matrix4f());
        var pivot = view.getPivot(1, new Vector3f()).mul(1f / 16);
        check(new Matrix4f(matrix).translate(pivot).equals(expected, 1E-5F), "detached WORLD agrees with locator");
        check(view.getColor(1) == 0x04030201 && view.getLightLevel(1) == 7 && view.getLightmapUv(1) == 0x700070
            && view.getLightmapUv(0) == -1, "captured packed attributes");
        check(close(pivot(slots), -16) && close(pivot(second), 0) && close(second.bonePivot("Child", 'x'), 20),
            "same-model Molang pivots stay with the owner");
        check(head.getRotationY() == 0 && child.getPositionX() == 20 && child.getPivotX() == 0,
            "query never writes shared geometry");
        slots.restoreWorld(RenderContext.NONE, () -> angles, PlayerPhysicsSession.frameId() + 1);
        check(view == slots.previousModelState() && child.getPositionX() == 0 && head.getRotationY() == 0,
            "next frame can borrow last complete output while restoring uncoded bones");
        head.setScaleX(-2);
        head.setScaleY(2);
        head.setScaleZ(2);
        child.setScaleY(4);
        slots.complete(world, RenderContext.NONE);
        check(!view.isValid() && close(matrix.m32(), -0.75), "next extraction expires view but keeps copied matrix");
        try {
            view.getPose(1, new Matrix4f());
            throw new AssertionError("expired pose returned live values");
        } catch (IllegalStateException expectedFailure) {
            check(true, "expired view rejected");
        }
        var scaled = slots.previousModelState();
        var normal = scaled.getNormal(1, new Matrix3f());
        check(scaled.isUniformScale(0) && !scaled.isUniformScale(1) && scaled.getTangentOrientation(1) == -1
            && scaled.getNormalScale(1) == 2 && close(normal.m00(), -1) && close(normal.m11(), 0.25),
            "native mirror and normal scale rules");
        head.setHidden(false, true);
        slots.complete(world, RenderContext.NONE);
        check(!slots.previousModelState().hasPose(1), "hidden descendants cannot expose old matrices");
        head.setHidden(false, false);
        head.setScaleX(0);
        slots.complete(world, RenderContext.NONE);
        check(!slots.previousModelState().hasPose(0) && pivot(slots) == 0, "collapsed parent skips subtree");
        head.setScaleX(1);
        child.setPositionX(Float.NaN);
        slots.complete(world, RenderContext.NONE);
        check(!slots.previousModelState().hasPose(1), "non-finite subtree");
        var old = slots.previousModelState();
        var replaced = poses.slots(null, model, other);
        check(!old.isValid() && replaced.previousModelState() == null, "texture replacement retires output");
        replaced.complete(world, RenderContext.NONE);
        old = replaced.previousModelState();
        poses.releaseGeometry(Set.of(head));
        check(!old.isValid() && poses.previousModelState(null, model, other) == null, "geometry release retires output");
        replaced = poses.slots(null, model, other);
        replaced.complete(world, RenderContext.NONE);
        old = replaced.previousModelState();
        manager.bindPlayerSession(other);
        check(!old.isValid(), "model replacement retires output");
        manager.dispose();
    }

    private static double pivot(PlayerPoses.Slots slots) {
        var owner = new IMolangPhysicsScope() {
            public EntityLivingBase getMolangEntity() { return null; }
            public ResourceLocation getMolangModelId() { return null; }
            public ResourceLocation getMolangAnimationId() { return null; }
        };
        MolangPhysicsRuntime.begin(owner, 0, new AnimationProcessor<>(null), null, slots);
        try {
            return MolangPhysicsRuntime.bonePivot(MolangStringPool.intern("Child"), 'z');
        } finally {
            MolangPhysicsRuntime.end();
        }
    }

    private static void checkCameraQueries() {
        var buffer = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder()).asFloatBuffer();
        // Vanilla EntityRenderer.orientCamera:592-645. Nonzero pitch, a full yaw turn, and a clipped boom.
        float pitch = 30, yaw = 450;
        float halfTurn = (float) Math.PI;
        double horizontal = Math.cos(Math.toRadians(pitch)) * 1.25;
        for (boolean front : new boolean[] { false, true }) {
            var matrix = new Matrix4f();
            if (front) matrix.rotateY(halfTurn).rotateX(-halfTurn);
            matrix.translate(0, 0, -1.25f);
            if (front) matrix.rotateX(halfTurn);
            matrix.rotateX((float) Math.toRadians(pitch)).rotateY((float) Math.toRadians(yaw + 180)).get(buffer);
            var pose = Camera.fromView(buffer, 20_000_000, 65.62, 12);
            var camera = new FrameCamera(null, pose, pitch, yaw, front);
            int sign = front ? -1 : 1;
            check(close(pose.x(), 20_000_000 + sign * horizontal) && close(pose.y(), 65.62 + sign * 0.625)
                && close(pose.z(), 12), "camera position after vanilla F5 transforms");
            check(close(pose.lookX(), -sign * horizontal / 1.25) && close(pose.lookY(), -sign * 0.5),
                "matrix facing agrees with the camera angles");
            check(close(camera.rotationToCamera(0), -sign * pitch)
                && close(camera.rotationToCamera(1), yaw + (front ? 360 : 180)),
                "Molang preserves whole turns and applies the front view once");
            check(close(camera.distanceTo(20_000_000, 64, 12), Math.hypot(horizontal, 1.62 + sign * 0.625)),
                "local player feet instead of the interpolated eye");
            check(close(camera.distanceTo(20_000_003, 64, 12), Math.hypot(3 - sign * horizontal, 1.62 + sign * 0.625)),
                "remote target sees the clipped camera position");
            check(camera.distanceTo(Double.NaN, 0, 0) == 0 && camera.rotationToCamera(2) == 0,
                "non-finite distances and invalid axes fall back to zero");
            var invalid = new FrameCamera(null, pose, Float.NaN, Float.POSITIVE_INFINITY, front);
            check(invalid.rotationToCamera(0) == 0 && invalid.rotationToCamera(1) == 0, "non-finite camera angles");
        }
        PlayerPhysicsSession.endFrame();
        check(PlayerPhysicsSession.mainCamera() == null && CameraDistanceQuery.forEntity(null) == 0
            && Rot2CameraFunction.valueForAxis(1) == 0, "no retained camera outside the render frame");
    }

    private static boolean close(double actual, double expected) {
        return Math.abs(actual - expected) < 1E-5;
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++;
    }

    private static void expect(Action action, Action expected) {
        if (action != expected) throw new AssertionError("Expected " + expected + ", got " + action);
    }
}
