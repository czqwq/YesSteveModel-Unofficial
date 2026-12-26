package com.fox.ysmu.model.resource;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.joml.Matrix4f;
import org.joml.Vector3f;

import com.fox.ysmu.api.rendering.Bone;
import com.fox.ysmu.api.rendering.YsmAnimationBridge;
import com.fox.ysmu.api.rendering.YsmAnimationClip;
import com.fox.ysmu.api.rendering.event.RenderLayerEvent;
import com.fox.ysmu.api.rendering.event.RenderModelEvent;
import com.fox.ysmu.client.model.locator.PlayerLocator;
import com.fox.ysmu.client.model.locator.VehicleLocator;

import software.bernie.geckolib3.geo.raw.pojo.Cube;
import software.bernie.geckolib3.geo.raw.pojo.UvUnion;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoCube;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/** Runs inside nativeModelCheck, including its short lifecycle mode. No OpenGL context required. */
final class BoneAdapterCheck {

    static void nativeGeometry(GeoModel expected, GeoModel actual, String label) {
        try (RenderModelEvent left = draw(expected); RenderModelEvent right = draw(actual)) {
            for (String name : left.bones().keySet()) {
                List<Vector3f[]> expectedFaces = left.bones().get(name).faces();
                List<Vector3f[]> actualFaces = right.bones().get(name).faces();
                require(actualFaces.size() == expectedFaces.size(), label + " face count " + name);
                for (int face = 0; face < expectedFaces.size(); face++) {
                    for (int vertex = 0; vertex < 4; vertex++) {
                        require(actualFaces.get(face)[vertex].distance(expectedFaces.get(face)[vertex]) < 1e-5,
                            label + " face vertex " + name + "/" + face + "/" + vertex);
                    }
                }
            }
        }
    }

    static void run(GeoModel nativeModel) {
        RenderEventLocatorCheck.run();
        try (RenderModelEvent event = draw(nativeModel)) {
            require(!event.bones().isEmpty(), "native skeleton bones");
            require(event.bones().values().stream().allMatch(b -> b.pose() != null && b.name() != null),
                "native skeleton bone views");
            require(event.bones().values().stream().mapToInt(b -> b.faces().size()).sum() > 0,
                "native mesh faces");
        }

        GeoModel model = new GeoModel();
        GeoBone root = new GeoBone();
        root.name = "Root";
        model.topLevelBones.add(root);
        GeoBone head = new GeoBone();
        head.name = "Head";
        head.parent = root;
        root.childBones.add(head);
        head.setRotationY(0.5f);
        head.saveInitialSnapshot();
        head.setRotationY(1);
        head.setPivotZ(7);
        head.childCubes.add(box(false));
        for (boolean mirror : List.of(false, true)) {
            for (int side = 0; side < 6; side++) {
                GeoCube single = box(mirror);
                for (int q = 0; q < 6; q++) {
                    if (q != side) single.quads[q] = null;
                }
                head.childCubes.add(single);
            }
        }

        try (var custom = new RenderModelEvent(null, model, null, .5f, 1, 1, 0x80A0C0D0)) {
            require(custom.color() == 0x80A0C0D0, "body ARGB override");
        }
        var clips = YsmAnimationClip.read(new StringReader("""
            {"animations":{
              "action":{"animation_length":1,"bones":{
                "head":{"position":{"0":[0,0,0],"1":[4,0,0]},"rotation":[90,30,45]},
                "Missing":{"scale":1}}},
              "expression":{"loop":true,"animation_length":1,"bones":{
                "Head":{"scale":["q.health/q.max_health","math.cos(60)","q.anim_time"]}}}
            }}
            """), Set.of("action", "expression"));
        try (RenderModelEvent event = draw(model)) {
            var action = clips.get("action");
            var expression = clips.get("expression");
            require(YsmAnimationBridge.applyClip(event.bones(), action, action.time(0.5), 5, 20), "action");
            require(YsmAnimationBridge.applyClip(event.bones(), expression, expression.time(1.25), 5, 20),
                "expression");
            require(Math.abs(head.getRotationX() + Math.PI / 2) < 1e-5
                && Math.abs(head.getRotationY() - (0.5 - Math.PI / 6)) < 1e-5
                && Math.abs(head.getRotationZ() - Math.PI / 4) < 1e-5, "bind and axis conversion");
            require(head.getPositionX() == 2 && head.getScaleX() == .25f && head.getScaleY() == .5f
                && head.getScaleZ() == .25f, "overlapping clips retain other channels");
        }
        require(head.getRotationY() == 1 && head.getPositionX() == 0 && head.getScaleZ() == 1, "clip unwind");

        // MoreAnimation YsmAnimationBridge.java:230-241,468-476 resolves names against each
        // draw's model. Sharing a clip must never pin it to the previous model's MAllBody alias.
        var rootClip = YsmAnimationClip.read(new StringReader("""
            {"animations":{"root":{"bones":{"MRoot":{"position":[0,3,0]}}}}}
            """), Set.of("root")).get("root");
        GeoModel alternate = new GeoModel();
        GeoBone allBody = new GeoBone();
        allBody.name = "MAllBody";
        alternate.topLevelBones.add(allBody);
        try (var event = draw(alternate)) {
            require(YsmAnimationBridge.applyClip(event.bones(), rootClip, 0, 5, 20), "MRoot alias");
            require(allBody.getPositionY() == 3, "MAllBody receives missing MRoot channel");
        }
        GeoBone exact = new GeoBone();
        exact.name = "MRoot";
        model.topLevelBones.add(exact);
        try (var event = draw(model)) {
            require(YsmAnimationBridge.applyClip(event.bones(), rootClip, 0, 5, 20), "rebound MRoot");
            require(exact.getPositionY() == 3 && allBody.getPositionY() == 0, "fresh target after model switch");
        }
        model.topLevelBones.remove(exact);
        require(exact.getPositionY() == 0, "new model pose unwound");

        String invalidSample = """
            {"animations":{"bad":{"bones":{"Head":{"position":[4,5,6],"scale":"1 / q.health"}}}}}
            """;
        try (RenderModelEvent event = draw(model)) {
            var bones = event.bones();
            var invalid = YsmAnimationClip.read(new StringReader(invalidSample), Set.of("bad")).get("bad");
            require(!YsmAnimationBridge.applyClip(bones, invalid, 0, 0, 20), "reject non-finite keyframe");
            require(head.getPositionX() == 0, "invalid clip cannot apply partial pose");
            require(!YsmAnimationBridge.applyClip(bones, invalid, 0, 10, 20), "failed clip stays isolated");
            require(YsmAnimationBridge.applyClip(bones, clips.get("action"), .5, 10, 20), "other clip unaffected");
            require(head.getPositionX() == 2, "independent clip still applies");
            var reloaded = YsmAnimationClip.read(new StringReader(invalidSample), Set.of("bad")).get("bad");
            require(YsmAnimationBridge.applyClip(bones, reloaded, 0, 10, 20), "fresh clip after reload");
            require(head.getPositionX() == 4 && head.getScaleX() == .1f, "reloaded clip pose");
        }

        Bone live;
        try (RenderModelEvent event = draw(model)) {
            require(event.modelKey() == model && event.partialTicks() == 0.5f, "draw identity");
            require(event.color() == 0xFFFFFFFF, "legacy constructor uses opaque white");
            require(List.copyOf(event.bones().keySet()).equals(List.of("Head", "Root")), "sorted names");
            live = event.bones().get("Head");
            require(live.parent().equals("Root") && event.bones().get("Root").parent().isEmpty(), "hierarchy");
            require(live.pose().getPivotZ() == 7 && live.bind().y == 0.5f, "pivot and bind");
            head.setCubesHidden(true);
            require(!live.visible() && live.childrenVisible(), "cubes only");
            head.setCubesHidden(false);
            head.setHidden(false, true);
            require(live.visible() && !live.childrenVisible(), "children only");

            List<Vector3f[]> cubes = live.cubes();
            require(cubes.size() == 13 && cubes.get(0).length == 8, "Java cube count");
            require(live.faces().size() == 18, "Java and single-face surface count");
            for (int face = 0; face < live.faces().size(); face++) {
                Vector3f[] corners = cubes.get(face < 6 ? 0 : face - 5);
                for (Vector3f vertex : live.faces().get(face)) {
                    require(Arrays.stream(corners).anyMatch(c -> c.distance(vertex) < 1e-5),
                        "rotated face and corner positions disagree at face " + face);
                }
            }
            for (int i = 0; i < 8; i++) {
                // A Z quarter-turn around (0, 1, 0) maps (x, y, z) to (1-y, 1+x, z).
                Vector3f expected = new Vector3f((i & 2) == 0 ? 1 : -1, (i & 1) == 0 ? 0 : 1,
                    (i & 4) == 0 ? 0 : 3);
                require(cubes.get(0)[i].distance(expected) < 1e-5, "rotated corner " + i);
                for (int side = 0; side < 6; side++) {
                    require(cubes.get(1 + side)[i].distance(expected) < 1e-5, "face " + side + " corner " + i);
                    require(cubes.get(7 + side)[i ^ 1].distance(expected) < 1e-5,
                        "mirrored face " + side + " corner " + i);
                }
            }

            float[] original = live.snapshot();
            float[] values = { 1, 2, 3, 4, 5, 6, 7, 8, 9 };
            live.apply(values);
            require(Arrays.equals(values, live.snapshot()) && original[1] == 1, "pose order and independent copy");
            live.rotation(new Vector3f(7, 6, 5));
            require(head.getRotationZ() == 5 && head.getPositionX() == 4, "write through");
            try (RenderModelEvent nested = draw(model)) {
                nested.bones().get("Head").apply(original);
            }
            require(head.getRotationZ() == 5, "nested draw restored outer pose");
            live.setColor(12, 34, 56);
            live.setTransparency(123);
            live.setGlow(7);
            int color = head.getRenderColor();
            Bone layer;
            var layers = new RenderLayerEvent(null, model, 0, 0, .5f, 0, 0, 0);
            try (layers) {
                require(layers.modelKey() == event.modelKey(), "same model in layer");
                layer = layers.bones().get("Head");
                layer.apply(original);
                layer.setHidden(true, false);
                layer.setColor(111, 222, 99);
                layer.setTransparency(42);
                layer.setGlow(0);
                require(!live.visible() && live.childrenVisible(), "layer visibility applied");
            }
            require(head.getRotationZ() == 5 && live.visible() && !live.childrenVisible(), "layer pose unwind");
            require(head.getRenderColor() == color && head.getRenderTransparency() == 123
                && head.getRenderGlow() == 7, "layer material unwind");
            try {
                layers.poseStack();
                throw new AssertionError("expired layer matrix");
            } catch (IllegalStateException expected) {}
            try {
                layer.pose();
                throw new AssertionError("expired layer view");
            } catch (IllegalStateException expected) {}
        }
        require(head.getRotationY() == 1 && head.getPositionX() == 0 && head.getScaleZ() == 1, "restore");
        try {
            live.rotation(new Vector3f());
            throw new AssertionError("expired view wrote through");
        } catch (IllegalStateException expected) {}
        try (RenderModelEvent event = draw(model)) {
            event.bones().get("Head").rotation(new Vector3f());
            throw new IllegalArgumentException("listener");
        } catch (IllegalArgumentException expected) {
            require(head.getRotationY() == 1, "exception cleanup");
        }
        checkLocators();
        System.out.println("BONE_ADAPTER_RESULT fail=0");
    }

    private static GeoBone child(GeoBone parent, String name) {
        GeoBone child = new GeoBone();
        child.parent = parent;
        child.name = name;
        parent.childBones.add(child);
        return child;
    }

    // GeoModelState.java:121-205 and native model_state_impl.inc:162-167,185-190,203-225.
    private static void checkLocators() {
        PlayerLocator.init(ignored -> {});
        VehicleLocator.init(ignored -> {});
        var backpack = PlayerLocator.get().backpack;
        GeoModel model = new GeoModel();
        GeoBone root = new GeoBone();
        root.name = "Root";
        root.setPositionX(16);
        root.setPositionY(8);
        root.setRotationZ((float) Math.PI / 2);
        root.setScaleX(2);
        model.topLevelBones.add(root);
        GeoBone first = child(root, "BackpackLocator");
        first.setPivotX(16);
        GeoBone second = child(first, "BackpackLocator2");
        second.setPivotY(16);
        model.bindLocators(PlayerLocator.get());
        var body = new RenderModelEvent(null, model, null, .25f, 2, 3);
        var data = body.renderData();
        var state = data.modelState;
        Matrix4f pose = new Matrix4f().translation(10, 20, 30).scale(2);
        Matrix4f original = new Matrix4f(pose);
        try (body) {
            require(state.isValid() && data.widthScale == 2 && data.heightScale == 3 && data.partialTicks == .25f,
                "body draw data");
            require(state.locatorGroupSize(backpack) == 2, "nested numbered locators");
            List<Vector3f> positions = new ArrayList<>();
            state.visitLocatorGroupOrDefault(backpack, pose, current -> {
                positions.add(current.getTranslation(new Vector3f()));
                current.identity();
            }, ignored -> { throw new AssertionError("unexpected default pose"); });
            require(positions.size() == 2 && positions.get(0).distance(8, 25, 30) < 1e-5
                && positions.get(1).distance(6, 21, 30) < 1e-5 && pose.equals(original),
                "independent root, rotation, scale and pivot transforms");
            RuntimeException problem = new IllegalArgumentException("visitor");
            try {
                state.visitLocatorGroup(backpack, pose, current -> { throw problem; });
                throw new AssertionError("visitor failure swallowed");
            } catch (RuntimeException thrown) {
                require(thrown == problem && pose.equals(original), "visitor failure restored input");
            }
            try {
                state.locatorGroupSize(VehicleLocator.get().passenger);
                throw new AssertionError("locator from another model type");
            } catch (IllegalArgumentException expected) {}
            body.bones().get("Root").setHidden(true, false);
            require(state.locatorGroupSize(backpack) == 2, "hidden parent cubes retain children");
            body.bones().get(first.name).setHidden(true, false);
            require(state.locatorGroupSize(backpack) == 1, "hidden first locator retains second");
            var layer = new RenderLayerEvent(null, model, 0, 0, .25f, 0, 0, 0, 2, 3);
            var layerState = layer.renderData().modelState;
            try (layer) {
                require(layerState.locatorGroupSize(backpack) == 1, "layer observes live body visibility");
                layer.bones().get(first.name).setHidden(true);
                require(layerState.locatorGroupSize(backpack) == 0, "hidden locator subtree");
                layerState.visitLocatorGroupOrDefault(backpack, pose, current -> {
                    positions.add(current.getTranslation(new Vector3f()));
                }, current -> current.translate(1, 2, 3));
                require(positions.size() == 3 && positions.get(2).distance(12, 24, 36) < 1e-5 && pose.equals(original),
                    "one default visit at empty group");
                try {
                    layerState.visitLocatorGroupOrDefault(backpack, pose, current -> {
                        throw new AssertionError("visitor after failed default");
                    }, current -> {
                        current.identity();
                        throw problem;
                    });
                    throw new AssertionError("default failure swallowed");
                } catch (RuntimeException thrown) {
                    require(thrown == problem && pose.equals(original), "default failure restored input");
                }
            }
            require(!layerState.isValid() && state.locatorGroupSize(backpack) == 1, "independent layer expiry");
            Bone live = body.bones().get(first.name);
            live.setHidden(false, false);
            float[] values = live.snapshot();
            values[6] = 0;
            live.apply(values);
            require(state.locatorGroupSize(backpack) == 0, "collapsed parent excludes descendants");
            values[6] = 1;
            values[0] = Float.NaN;
            live.apply(values);
            require(state.locatorGroupSize(backpack) == 0, "non-finite locator pose");
        }
        require(!state.isValid(), "body data expired");
        try {
            state.locatorGroupSize(backpack);
            throw new AssertionError("expired locator state");
        } catch (IllegalStateException expected) {}
        GeoModel vehicle = new GeoModel();
        GeoBone seat = new GeoBone();
        seat.name = "PassengerLocator2";
        seat.setPivotY(8);
        vehicle.topLevelBones.add(seat);
        vehicle.bindLocators(VehicleLocator.get());
        try (var event = draw(vehicle)) {
            var passenger = event.renderData().modelState;
            require(passenger.passengerPose(0) == null && passenger.passengerPose(1).m31() == .5f,
                "passenger seat and pivot");
            event.bones().get(seat.name).setHidden(true);
            require(passenger.passengerPose(1) == null, "inactive seat");
        }
        System.out.println("LOCATOR_VISIT_RESULT fail=0");
    }

    private static RenderModelEvent draw(GeoModel model) {
        return new RenderModelEvent(null, model, null, 0.5f, 1, 1);
    }

    private static GeoCube box(boolean mirror) {
        Cube cube = new Cube();
        cube.setOrigin(new double[] { 0, 0, 0 });
        cube.setSize(new double[] { 16, 32, 48 });
        cube.setPivot(new double[] { 0, 16, 0 });
        cube.setRotation(new double[] { 0, 0, 90 });
        cube.setMirror(mirror);
        UvUnion uv = new UvUnion();
        uv.isBoxUV = true;
        uv.boxUVCoords = new double[] { 0, 0 };
        cube.setUv(uv);
        return GeoCube.createFromPojoCube(cube, null, null, false);
    }

    private static void require(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }
}
