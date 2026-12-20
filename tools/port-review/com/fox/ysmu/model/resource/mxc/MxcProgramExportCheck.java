package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fox.ysmu.client.animation.RawAnimationBuilder;
import com.fox.ysmu.client.animation.store.JsonAnimationBinder;
import com.fox.ysmu.expression.frontend.MolangFrontend;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceFailure;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceLocation;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceMode;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationControllerFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawProperties;
import com.google.gson.JsonParser;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.easing.EasingType;
import software.bernie.geckolib3.core.molang.MolangParser;

/** Exercise both formal-schema fields and the independent legacy transport/binders after a folder import. */
public final class MxcProgramExportCheck {

    private static int passed;

    private MxcProgramExportCheck() {}

    public static void main(String[] args) throws Exception {
        var raw = fixture();
        var failures = new ArrayList<SourceFailure>();
        var writer = new MxcProgramWriter(raw.properties, failures::add);
        var source = raw.mainEntity;
        var definition = new MxcProto();
        writer.animations(definition, source.animationFiles, source.animationControllerFiles);
        check(failures.isEmpty(), "clean fixture compiles");
        var data = MixelMessage.read(definition.encode());
        var files = new LinkedHashMap<String, RawAnimationFile>();
        var controllers = new ArrayList<RawAnimationControllerFile>();
        var main = new HashSet<String>();
        var arm = new HashSet<String>();
        MxcModelReader.animations(data, files, controllers, main, arm);
        check(files.keySet().equals(Set.of("main", "fp_arm")), "empty domains omitted");
        check(main.equals(Set.of("weight", "motion", "exit", "trigger", "active", "timeline")),
            "body references " + main);
        check(arm.equals(Set.of("wrist")), "independent fp_arm references");
        checkWire(data, files, controllers);
        checkPrograms(raw, writer, failures);
        checkHistorical(source.animationFiles, source.animationControllerFiles);
        checkReplacement(writer, source.animationFiles.get("main"), source.animationControllerFiles);
        checkDefaultAnimations(writer);
        checkBindings(raw, files);
        System.out.println("MXC_PROGRAM_EXPORT_RESULT pass=" + passed + " fail=0");
    }

    private static void checkDefaultAnimations(MxcProgramWriter writer) throws IOException {
        var defaults = DefaultAnimationProfile.builtin();
        check(defaults.profileHash() != null && defaults.profileHash().length() == 64, "materialized builtin profile");
        var file = YSMFolderDeserializer.parseAnimations(Files.readAllBytes(
            Path.of("src/main/resources/assets/ysmu/builtin/default/animations/fp.arm.animation.json")), true);
        var parallel = file.animations.get("parallel0");
        var key = new DefaultAnimationProfile.Key("player/first-person", parallel.name);
        byte[] current = writer.animation(parallel, "fp_arm#animation/parallel0").encode();
        check(defaults.isCurrent(key, current), "current default animation payload");
        check(!defaults.accepts("player/main", parallel.name, current), "same name in another domain retained");
        var omitted = new MxcProto();
        writer.animations(omitted, Map.of("fp_arm", file), List.of());
        check(omitted.size() == 0, "empty inherited file omitted");
        parallel.length = 1.25f;
        var changed = new MxcProto();
        writer.animations(changed, Map.of("fp_arm", file), List.of());
        var retained = MixelMessage.read(changed.encode()).message(2).message(2).messages(1);
        check(retained.size() == 1 && retained.get(0).text(1).equals(parallel.name)
            && retained.get(0).scalar(2) == 25, "edited default clip stays in MXC");
        String domain = DefaultAnimationProfile.replacementDomain("vehicle", List.of("minecraft:boat"));
        check(domain.equals("render_target_kind_vehicle/14dfe0e92be706a4/main"), "builtin boat domain");
        check(DefaultAnimationProfile.replacementDomain("vehicle", List.of("b", "a"))
            .equals(DefaultAnimationProfile.replacementDomain("vehicle", List.of("a", "b"))), "sorted target matches");
        var boat = YSMFolderDeserializer.parseAnimations(Files.readAllBytes(
            Path.of("src/main/resources/assets/ysmu/builtin/default/animations/boat.animation.json")), true);
        var ground = boat.animations.get("ground");
        check(defaults.accepts(domain, ground.name, writer.animation(ground, "boat#animation/ground").encode()),
            "replacement domain payload");
        var preserved = new MxcProto();
        writer.subAnimations(preserved, Map.of("main", boat), List.of());
        check(preserved.size() > 0, "1.7 replacement without fallback retains clips");

        var hex = HexFormat.of();
        String oldHash = hex.formatHex(MxcContainerWriter.hash(current));
        byte[] newer = writer.animation(parallel, "fp_arm#animation/parallel0").encode();
        String newHash = hex.formatHex(MxcContainerWriter.hash(newer));
        var history = new JsonParser().parse("""
            {"animations":[{"domain":"player/first-person","name":"parallel0","payloadHashes":["%s"]}]}
            """.formatted(oldHash)).getAsJsonObject();
        var profile = new DefaultAnimationProfile(Map.of(key, newHash), history);
        check(profile.accepts(key.domain(), key.name(), current) && !profile.isCurrent(key, current)
            && profile.isCurrent(key, newer), "historical payload accepted without changing current");
        var previous = new DefaultAnimationProfile(Map.of(key, oldHash), new JsonParser().parse("""
            {"animations":[{"domain":"player/first-person","name":"parallel0","payloadHashes":["%s"]}]}
            """.formatted(newHash)).getAsJsonObject());
        check(profile.profileHash().equals(previous.profileHash()), "profile hashes sorted accepted set");
        try {
            new DefaultAnimationProfile(Map.of(), history);
            throw new AssertionError("unknown history key accepted");
        } catch (IOException expected) {
            check(true, "unknown history rejected");
        }
    }

    private static RawYsmModel fixture() throws IOException {
        Path boy = Path.of("src/main/resources/assets/ysmu/builtin/misc/3_default_boy");
        Path base = Path.of("tmp/mxc-program-export-check");
        Files.createDirectories(base.resolve("functions"));
        for (String file : List.of("models/main.json", "models/arm.json", "textures/blue.png")) {
            Files.copy(boy.resolve(file), base.resolve(Path.of(file).getFileName()), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.writeString(base.resolve("ysm.json"), """
            {"spec":2,"properties":{"origin_ver":"3.0.0"},"files":{"player":{
              "model":{"main":"main.json","arm":"arm.json"},"texture":["blue.png"],
              "animation":{"main":"body.json","fp_arm":"hand.json","extra":"empty.json"},
              "animation_controllers":["test.ctrl.json"]}}}
            """);
        Files.writeString(base.resolve("body.json"), """
            {"animations":{
              "walk":{"loop":"HOLD_ON_LAST_FRAME","blend_weight":"v.roaming.Weight",
                "bones":{"Root":{"scale":[2],"rotation":45,
                  "position":{"1.5":{"vector":[4,5,6],"easing":"CatmullRom"},
                    "0.5":{"pre":[0],"post":[1,2,3]},"0.0":{"post":[7,8,9]}}}},
                "timeline":{"0.5":["v.test=1;","v.test=v.roaming.timeline;"]},
                "sound_effects":{"1.25":{"effect":"end"},"0.5":[{"effect":"one"},{"effect":"two"}]}},
              "idle":{"animation_length":0.75,"blend_weight":0.5,
                "bones":{"Z":{"rotation":[0,1,2]},"A":{"scale":"v.roaming.motion"}}},
              "constant":{"loop":"LOOP","bones":{"Root":{"scale":1}}}
            }}
            """);
        Files.writeString(base.resolve("hand.json"), """
            {"animations":{"hand":{"animation_length":1,"blend_weight":"v.roaming.wrist"}}}
            """);
        Files.writeString(base.resolve("empty.json"), "{\"animations\":{}}");
        Files.writeString(base.resolve("test.ctrl.json"), """
            {"animation_controllers":{"player.main":{"initial_state":"wait","states":{
              "wait":{"animations":["idle",{"idle":"v.roaming.active"}],
                "transitions":[{"run":"v.roaming.trigger"},{"run":"false"}],
                "on_entry":["v.a=1;","v.b=2;"],"on_exit":["v.a=v.roaming.exit;"],
                "blend_transition":{"0.0":0.9,"0.5":0.1},
                "sound_effects":[{"effect":"first"},{"effect":"second"}]},
              "run":{"animations":["walk"],"blend_transition":0.125}}}}}
            """);
        Files.writeString(base.resolve("functions/@SYNC.molang"), "v.roaming.sync_value=args[0];");
        Files.writeString(base.resolve("functions/@unknown.molang"), "v.roaming.discarded=1;");
        Files.writeString(base.resolve("functions/fn@unknown.molang"), "return v.roaming.kept;");
        try (var reader = new YSMFolderDeserializer(base)) {
            return reader.deserialize();
        }
    }

    private static void checkWire(MixelMessage data, Map<String, RawAnimationFile> files,
        List<RawAnimationControllerFile> controllers) throws IOException {
        var body = data.messages(2).get(0);
        check(body.text(1).equals("main"), "player domain key");
        var clips = body.message(2).messages(1);
        check(clips.size() == 3 && clips.get(0).text(1).equals("constant") && clips.get(1).text(1).equals("idle")
            && clips.get(2).text(1).equals("walk"), "sorted names");
        check(clips.get(0).scalar(2) == Float.MAX_VALUE && clips.get(0).integer(3) == 1, "static duration and loop");
        var idle = clips.get(1);
        check(idle.scalar(2) == 15 && idle.integer(3) == 2, "explicit duration and play once");
        check(idle.message(4).scalar(1) == 0.5f && !idle.message(4).has(2), "literal oneof");
        check(idle.messages(5).get(0).text(1).equals("A"), "sorted bone names");
        var walk = clips.get(2);
        check(walk.scalar(2) == 30 && walk.integer(3) == 3, "inferred tick duration and hold");
        var position = walk.message(5).messages(3);
        check(position.get(0).messages(3).get(0).scalar(1) == 7 && !position.get(0).has(4), "post-only vector");
        check(position.get(1).scalar(1) == 10 && position.get(1).messages(3).size() == 1
            && position.get(1).messages(4).size() == 3, "scalar pre and vector post");
        check(position.get(2).integer(2) == 2 && position.get(2).scalar(1) == 30, "catmullrom vector");
        check(walk.message(6).messages(1).size() == 1 && walk.message(6).scalar(2) == 10, "timeline return boundary");
        check(walk.messages(7).size() == 3 && walk.messages(7).get(0).scalar(2) == 10, "sound order and ticks");
        var clip = files.get("main").animations.get("walk");
        check(clip.length == 1.5f && clip.loopMode == 3 && "v.roaming.weight".equals(clip.blendWeight), "clip units");
        var controller = controllers.get(0);
        check(controller.name.equals("test.ctrl") && controller.controllers.containsKey("player.main"), "file stem");
        var machine = controller.controllers.get("player.main");
        check(machine.initialState.equals("wait") && machine.states.get(0).name.equals("run"), "default and sort");
        check(machine.states.get(0).blendTransitionValue == 0.125f, "linear blend in seconds");
        var wait = machine.states.get(1);
        check(wait.blendTransitions.equals(Map.of(0f, 0.9f, 0.5f, 0.1f)), "blend curve");
        check(wait.animationEntries.size() == 2 && "1".equals(wait.animationEntries.get(0).value)
            && "v.roaming.active".equals(wait.animationEntries.get(1).value), "repeated clips and default condition");
        check(wait.transitionEntries.size() == 2 && wait.transitionEntries.get(0).value.equals("v.roaming.trigger")
            && wait.transitionEntries.get(1).value.equals("0"), "ordered repeated transitions");
        check(wait.onEntry.size() == 1 && wait.onExit.size() == 1, "entry and exit programs");
        check(wait.soundEffects.equals(List.of("first", "second")), "controller sounds");
    }

    private static void checkPrograms(RawYsmModel raw, MxcProgramWriter writer, List<SourceFailure> failures)
        throws Exception {
        var functions = MixelMessage.read(writer.functions(raw.functionFiles)).messages(1);
        check(functions.size() == 3, "function entries including pure events");
        var fields = new HashSet<String>();
        for (var function : functions) {
            var body = function.message(2);
            check(body.bytes(2).length > 0 && !body.has(3), "portable body " + function.text(1));
            PortableMolang.function(body, fields, function.text(1));
        }
        check(fields.equals(Set.of("sync_value", "kept")), "event suffix admission " + fields);
        var source = "v.roaming.write=t.value";
        var output = MixelMessage.read(writer.program(source, SourceMode.CONFIG_WRITE).encode());
        var expected = new MolangFrontend().compileModelSource(source, SourceMode.CONFIG_WRITE,
            new SourceLocation("check/write"), failures::add).program();
        check(output.integer(1) == expected.formatId() && Arrays.equals(output.bytes(2), expected.payload().toByteArray()),
            "engine-owned program bytes");
        check("return".equals(PortableMolang.source(
            MixelMessage.read(writer.program("return;", SourceMode.CONFIG_WRITE).encode()), fields)), "empty config write");
        var malformed = writer.program("4; math.sin(1)); v.roaming.good", SourceMode.EXPRESSION);
        var recovered = PortableMolang.source(MixelMessage.read(malformed.encode()), fields);
        check(failures.size() == 1 && recovered.contains("null") && fields.contains("good"), "recover one statement");
        check(PortableMolang.source(MixelMessage.read(writer.program("null", SourceMode.EXPRESSION).encode()), fields)
            .equals("null"), "unset preserved");
    }

    private static void checkHistorical(Map<String, RawAnimationFile> files, List<RawAnimationControllerFile> controllers)
        throws IOException {
        var origin = new RawProperties();
        origin.originVer = "2.7.0";
        var definition = new MxcProto();
        new MxcProgramWriter(origin).animations(definition, files, controllers);
        var historical = MixelMessage.read(definition.encode());
        var walk = historical.messages(2).get(0).message(2).messages(1).get(2);
        check(walk.message(6).messages(1).size() == 2, "historical timeline segment boundaries");
        var wait = historical.message(3).message(2).message(1).messages(3).get(1);
        check(wait.messages(4).size() == 2, "historical controller segments");
        origin.mergeMultilineExpr = true;
        var merged = new MxcProto();
        new MxcProgramWriter(origin).animations(merged, Map.of(), controllers);
        var state = MixelMessage.read(merged.encode()).message(3).message(2).message(1).messages(3).get(1);
        check(state.messages(4).size() == 1, "merged controller entries");
    }

    private static void checkReplacement(MxcProgramWriter writer, RawAnimationFile animation,
        List<RawAnimationControllerFile> controllers) throws IOException {
        var definition = new MxcProto();
        writer.subAnimations(definition, Map.of("boat.animation", animation), controllers);
        var replacement = MixelMessage.read(definition.encode());
        check(replacement.message(2).text(1).equals("main") && replacement.message(3).text(1).equals("main"),
            "replacement domain and controller stem");
    }

    private static void checkBindings(RawYsmModel raw, Map<String, RawAnimationFile> files) throws Exception {
        var parser = new MolangParser();
        checkBound("source", new JsonAnimationBinder("main", raw.mainEntity.animationFiles.get("main").sourceJson,
            parser).bind("walk"));
        raw.mainEntity.animationFiles = files;
        checkBound("MXC", RawAnimationBuilder.toAnimation(files.get("main").animations.get("walk"), parser));
        var projected = RawYsmModelAdapter.toLegacyModelData(raw, "review_export");
        checkBound("legacy", new JsonAnimationBinder("main", projected.getAnimation().get("main"), parser).bind("walk"));
        try (var payload = YSMBinarySerializer.serialize(raw, 32, true);
            var reader = new YSMBinaryDeserializer(payload.toArray(), 32)) {
            var synced = reader.deserializeKeepOpen();
            reader.parseYSMFooter(synced);
            var walk = synced.mainEntity.animationFiles.get("main").animations.get("walk");
            checkBound("binary", RawAnimationBuilder.toAnimation(walk, parser));
        }
    }

    private static void checkBound(String path, Animation clip) {
        check(clip != null && clip.animationLength == 30, path + " bound length");
        check(clip.soundKeyFrames.size() == 3 && clip.soundKeyFrames.get(0).getEventData().equals("one")
            && clip.soundKeyFrames.get(1).getEventData().equals("two") && clip.soundKeyFrames.get(2).getStartTick() == 25,
            path + " simultaneous audio");
        var root = clip.boneAnimations.get(0);
        check(root.scaleKeyFrames.yKeyFrames.get(0).getEndValue().get() == 2
            && root.scaleKeyFrames.zKeyFrames.get(0).getEndValue().get() == 2, path + " scalar broadcast");
        var frames = root.positionKeyFrames.xKeyFrames;
        check(frames.size() == 4 && frames.get(0).getEndValue().get() == 7
            && frames.get(1).getEndValue().get() == 0 && frames.get(2).getEndValue().get() == 1
            && frames.get(3).easingType == EasingType.Catmullrom, path + " mixed keyframe forms");
    }

    private static void check(boolean passedCheck, String label) {
        if (!passedCheck) throw new AssertionError(label);
        passed++;
    }
}
