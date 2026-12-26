package com.fox.ysmu.model.resource.mxc;

import com.fox.ysmu.client.gui.overlay.EditableOverlay.Bounds;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.google.gson.JsonParser;
import com.fox.ysmu.model.resource.mxc.PhysicsObservation.*;
import com.fox.ysmu.nativebridge.NativePhysics;
import com.fox.ysmu.nativebridge.NativePhysics.Action;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.Quat;
import com.fox.ysmu.nativebridge.PhysicsDebugSnapshot.Vec3;

import software.bernie.geckolib3.core.controller.PlaybackCapture;

public final class RecordingCheck {
    public static Header header(PlayerPhysics.Prepared plan, NativePhysics binding) {
        var header = Header.read(plan, binding, Role.MODEL, "fixture");
        require(header.slots().equals(List.of(1)) && header.bones().get(1).parent() == 0, "layout");
        require(header.bodies().size() == 3 && header.joints().size() == 1, "bindings");
        return header;
    }

    public static void run(Header header, float[] pose, float[] delta, PhysicsDebugSnapshot resetSnapshot,
        PhysicsDebugSnapshot snapshot) {
        require(!resetSnapshot.contactsSampled() && snapshot.contactsSampled(), "step-specific contacts");
        var directory = Path.of("build", "physics-recordings");
        var job = new Recording(directory, 2);
        var rotation = new Quat(0, 0, 0, 1);
        var attributes = pose.clone();
        var clip = new PlaybackCapture.Sample("main", null, 0, "walk", PlaybackCapture.Phase.RUNNING, 0.2f, null, 1f);
        var reset = new Sample(Action.RESET, 0, rotation, null, null, new Pose(attributes), new Delta(delta, true), resetSnapshot);
        var advance = new Sample(Action.ADVANCE, 0.05, rotation, new Vec3(0.1f, 0, 0), List.of(clip),
            new Pose(attributes), new Delta(delta, false), snapshot);
        attributes[3] += 16;
        require(advance.pose().translation(0).x() == -pose[3] / 16, "detached pose");
        require(reset.delta().rotation(0).equals(rotation) && reset.delta().translation(0).x() == 0, "identity reset");
        require(job.accept(new Update(job.id, 0, 0, new Failure(Reason.INVALID_INPUT, null))), "recoverable failure");
        require(job.accept(new Update(job.id, 1, 0.05, reset)), "reset");
        require(!job.accept(new Update(job.id, 2, 0.1, advance)), "limit");
        job.start(header);
        job.awaitExit();
        require(job.status().error() == null && "SAMPLE_LIMIT".equals(job.status().reason()), "published");
        try {
            var lines = Files.readAllLines(job.file);
            require(lines.size() == 5 && !Files.exists(directory.resolve(job.id + ".part")), "publication");
            var parser = new JsonParser();
            var step = parser.parse(lines.get(3)).getAsJsonObject();
            var end = parser.parse(lines.get(4)).getAsJsonObject();
            require(step.getAsJsonArray("animations").get(0).getAsJsonObject().get("animation").getAsString().equals("walk"),
                "playback");
            require(end.get("samples").getAsInt() == 2 && end.get("events").getAsInt() == 1, "totals");
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
        var backlog = new Recording(directory, 600);
        for (int i = 0; i < 16; i++) require(backlog.accept(new Update(backlog.id, i, i, advance)), "queue space");
        require(!backlog.accept(new Update(backlog.id, 16, 16, advance)) && !backlog.stop("MANUAL"), "reserved end");
        var bounds = new Bounds(2, 2, 200, 100);
        require(bounds.drag(-9, 240, false, 320, 200).equals(new Bounds(0, 100, 200, 100)), "clamp");
        require(bounds.drag(-199, -99, true, 320, 200).equals(new Bounds(2, 2, 128, 36)), "resize");
        System.out.println("RecordingCheck passed " + job.file.toAbsolutePath());
    }

    private static void require(boolean result, String name) {
        if (!result) throw new AssertionError(name);
    }
}
