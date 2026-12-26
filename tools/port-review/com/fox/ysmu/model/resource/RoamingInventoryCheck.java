package com.fox.ysmu.model.resource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.fox.ysmu.client.animation.controller.RenderControllerCheck;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;

public final class RoamingInventoryCheck {

    public static void run() throws Exception {
        var model = new RawYsmModel();
        var clip = YSMFolderDeserializer.parseAnimations("""
            {"animations":{"v.roaming.name":{"blend_weight":"R.Weight","bones":{
                "v.roaming.bone":{"position":["roaming.X",0,"variable.roaming.Z"]}},
                "timeline":{"0":["v.roaming.Y=1;", "v.test='v.roaming.quoted';"]}}}}
            """.getBytes(StandardCharsets.UTF_8), false);
        model.mainEntity.animationFiles.put("main", clip);
        var arm = new RawYsmModel.RawAnimationFile();
        var ignored = new RawYsmModel.RawAnimation();
        ignored.blendWeight = "r.arm_only";
        arm.animations.put("idle", ignored);
        model.mainEntity.animationFiles.put("fp_arm", arm);
        var file = new RawYsmModel.RawAnimationControllerFile();
        YSMFolderDeserializer.parseAnimationControllers("""
            {"animation_controllers":{"test":{"states":{"default":{
              "animations":[{"idle":"r.First"},{"idle":"r.Clip"}],"transitions":[{"next":"r.Before"},{"next":"roaming.Step"}],
              "on_entry":["v.roaming.begin=1;"],"on_exit":["r.end=1;"]}}}}}
            """.getBytes(StandardCharsets.UTF_8), file.controllers);
        model.mainEntity.animationControllerFiles.add(file);
        model.functionFiles.put("tick@player_update", new RawYsmModel.RawDataFile("",
            "r.Script=1; // v.roaming.comment".getBytes(StandardCharsets.UTF_8)));
        model.functionFiles.put("@unknown", new RawYsmModel.RawDataFile("",
            "r.unhandled=1;".getBytes(StandardCharsets.UTF_8)));
        model.functionFiles.put("call@unknown", new RawYsmModel.RawDataFile("",
            "r.callable=1;".getBytes(StandardCharsets.UTF_8)));
        model.functionFiles.put("@SYNC", new RawYsmModel.RawDataFile("",
            "r.sync=1;".getBytes(StandardCharsets.UTF_8)));
        if (!"call".equals(MolangScriptRegistry.functionNameOf("Call@unknown.molang"))
            || MolangScriptRegistry.eventOf("Call@unknown.molang") != null
            || MolangScriptRegistry.functionNameOf("@SYNC.molang") != null
            || !"sync".equals(MolangScriptRegistry.eventOf("@SYNC.molang"))
            || !"main".equals(MolangScriptRegistry.controlSlotOf("a@PLAYER_CTRL_MAIN.molang"))) {
            throw new AssertionError("event and callable classification");
        }
        var button = new RawYsmModel.ExtraAnimationButton();
        var form = new RawYsmModel.ConfigForm();
        form.type = "radio";
        form.defaultValue = "v.roaming.WEIGHT";
        form.labels.put("v.roaming.label", "r.Action = 2;");
        button.forms.add(form);
        model.properties.extraAnimationButtons.add(button);
        var expected = List.of("action", "before", "begin", "callable", "clip", "end", "first", "script", "step", "sync",
            "weight", "x", "y", "z");
        var actual = RoamingFieldsClosure.main(model);
        if (!actual.equals(expected)) throw new AssertionError("MAIN programs " + actual);
        model.properties.roamingFields = expected;
        RoamingFieldsClosure.requireSelf(model);
        model.functionFiles.put("tick", new RawYsmModel.RawDataFile("",
            "r.shadowed=1;".getBytes(StandardCharsets.UTF_8)));
        model.functionFiles.put("standalone", new RawYsmModel.RawDataFile("",
            "r.direct=1;".getBytes(StandardCharsets.UTF_8)));
        var replacement = new RawYsmModel.RawSubEntity();
        replacement.animationFiles.put("main", arm);
        model.projectiles.put("arrow", replacement);
        model.vehicles.put("boat", replacement);
        var borrowed = RoamingFieldsClosure.borrowedMain(model);
        if (!borrowed.equals(List.of("callable", "direct", "script", "weight", "x", "y", "z")))
            throw new AssertionError("borrowed MAIN includes other domains, handlers or shadowed functions " + borrowed);
        ignored.blendWeight = "r." + "a".repeat(33);
        try {
            RoamingFieldsClosure.requireSelf(model);
            throw new AssertionError("invalid arm-only field accepted");
        } catch (IOException invalid) {
            if (!invalid.getMessage().contains("Invalid roaming field")) throw invalid;
        }
        var binary = new RawYsmModel();
        binary.mainEntity.animationControllerFiles.add(file);
        try (var payload = YSMBinarySerializer.serialize(binary, 32, true);
            var reader = new YSMBinaryDeserializer(payload.toArray(), 32)) {
            var state = reader.deserializeKeepOpen().mainEntity.animationControllerFiles.get(0)
                .controllers.get("test").states.get(0);
            if (state.animationEntries.size() != 2 || !state.animationEntries.get(0).value.equals("r.First")
                || !state.animationEntries.get(1).value.equals("r.Clip") || state.transitionEntries.size() != 2
                || !state.transitionEntries.get(0).value.equals("r.Before")
                || !state.transitionEntries.get(1).value.equals("roaming.Step")) {
                throw new AssertionError("repeated controller entries changed during binary round trip");
            }
        }
        checkFolder(false);
        checkFolder(true);
        System.out.println("Roaming MAIN inventory and ordered controller round trip passed " + actual);
    }

    private static void checkFolder(boolean merge) throws Exception {
        Path folder = Files.createTempDirectory("ysmu-controller-");
        try {
            var assets = Path.of("src/main/resources/assets/ysmu/builtin/default");
            Files.copy(assets.resolve("models/arm.json"), folder.resolve("geo.json"));
            Files.copy(assets.resolve("textures/default.png"), folder.resolve("texture.png"));
            Files.writeString(folder.resolve("ysm.json"), """
                {"properties":{"merge_multiline_expr":%s},"files":{
                    "player":{"model":{"main":"geo.json","arm":"geo.json"},"texture":["texture.png"],
                              "animation_controllers":["controls.json"]},
                    "vehicles":[{"match":["boat"],"model":"geo.json","texture":"texture.png","controller":"controls.json"}],
                    "projectiles":[{"match":["arrow"],"model":"geo.json","texture":"texture.png","controller":"controls.json"}]}}
                """.formatted(merge));
            Files.writeString(folder.resolve("controls.json"), """
                {"animation_controllers":{
                    "test":{"states":{"other":{},"default":{
                        "animations":[{"idle":"r.first"},{"idle":"r.second"}],
                        "transitions":[{"other":"r.before"},{"other":"r.after"}],
                        "on_entry":["r.action =",null,"1;"],"on_exit":["r.end =","2;"]}}},
                    "missing":{"initial_state":"absent","states":{"default":{}}},
                    "explicit":{"initial_state":"other","states":{"default":{},"other":{}}}}}
                """);
            try (var reader = new YSMFolderDeserializer(folder)) {
                var raw = reader.deserialize();
                checkTargets(raw, merge);
                try (var payload = YSMBinarySerializer.serialize(raw, 32, true);
                    var binary = new YSMBinaryDeserializer(payload.toArray(), 32)) {
                    checkTargets(binary.deserializeKeepOpen(), merge);
                }
            }
            System.out.println("Folder and binary player, vehicle, projectile controllers passed, merge=" + merge);
        } finally {
            for (String name : List.of("geo.json", "texture.png", "ysm.json", "controls.json"))
                Files.deleteIfExists(folder.resolve(name));
            Files.delete(folder);
        }
    }

    private static void checkTargets(RawYsmModel raw, boolean merge) throws Exception {
        var entry = merge ? List.of("r.action =\n\n1;") : List.of("r.action =", "", "1;");
        var exit = merge ? List.of("r.end =\n2;") : List.of("r.end =", "2;");
        var data = RawYsmModelAdapter.toLegacyModelData(raw, "controller_test");
        for (String key : List.of(YsmControllerResources.resourceName("controls", 0), "vehicle_ctrl_boat",
            "projectile_ctrl_arrow")) {
            var json = data.getAnimation().get(key);
            if (json == null) throw new AssertionError("missing controller " + key + " in " + data.getAnimation().keySet());
            RenderControllerCheck.checkController(json, entry, exit);
        }
    }
}
