package com.fox.ysmu.model.resource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import com.fox.ysmu.client.animation.molang.QueryPositionFunction;
import com.fox.ysmu.client.animation.store.AnimationBinder;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.animation.store.JsonAnimationBinder;
import com.fox.ysmu.client.animation.store.StructuredAnimationBinder;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.keyframe.BoneAnimation;
import software.bernie.geckolib3.core.molang.MolangException;
import software.bernie.geckolib3.core.molang.MolangParser;

/** Unmodified shipped main.animation.json:12656-12692, including the unmatched delimiter on line 12665. */
public final class AnimationSampleRecoveryCheck {

    private static final String CLIP = "parallel0";
    private static final Path FILE = Path.of(
        "src/main/resources/assets/ysmu/builtin/wine_fox/21_saint/animations/main.animation.json");

    private AnimationSampleRecoveryCheck() {}

    public static void run() throws Exception {
        byte[] source = Files.readAllBytes(FILE);
        var file = YSMFolderDeserializer.parseAnimations(source, false);
        var raw = file.animations.get(CLIP);
        check(raw != null && raw.boneAnimations.size() == 7, "authored bone count");
        var halo = raw.boneAnimations.stream().filter(bone -> "ysmGlowHalo".equals(bone.boneName))
            .findFirst().orElseThrow();
        String rejected = halo.position.get(0).postData[0].toString();
        check(rejected.contains("DroneX") && rejected.contains("))"), "author expression present");

        var parser = new MolangParser();
        parser.functions.put("query.position", QueryPositionFunction.class);
        parser.setValue("query.head_y_rotation", 45);
        parser.setValue("ysm.has_helmet", 0);
        var json = new JsonAnimationBinder("main", source, parser);
        bind("json", json.names(), json, parser, rejected);
        var structured = new StructuredAnimationBinder("main", file, parser);
        bind("structured", structured.names(), structured, parser, rejected);

        // A pre-existing 1.7 baked payload still contains the original uncompiled expression.
        var model = new RawYsmModel();
        file.animType = 1;
        model.mainEntity.animationFiles.put("main", file);
        try (var payload = YSMBinarySerializer.serialize(model, 32, true);
            var reader = new YSMBinaryDeserializer(payload.toArray(), 32)) {
            var synced = reader.deserializeKeepOpen();
            reader.parseYSMFooter(synced);
            var restored = new StructuredAnimationBinder("main", synced.mainEntity.animationFiles.get("main"), parser);
            bind("binary", restored.names(), restored, parser, rejected);
        }

        check(parser.parseAnimationSample("4; math.sin(1)); 7").get() == 7, "subsequent statement retained");
        check(parser.parseAnimationSample("4; math.sin(1))").get() == 0, "last invalid statement is unset");
        var invalidWeight = new Animation();
        invalidWeight.blendWeight = rejected;
        check(invalidWeight.blendWeightExpression(parser) == MolangParser.ZERO, "weight falls back to typed zero");
        check(invalidWeight.blendWeightExpression(parser) == MolangParser.ZERO, "weight reuses parsed result");
        check(new Animation().blendWeightExpression(parser) == null, "absent weight remains absent");
        try {
            parser.parseExpression(rejected);
            throw new AssertionError("strict parser unexpectedly accepted the invalid author expression");
        } catch (MolangException expected) {
            // Only model samples use the recovering frontend.
        }
        check(rejected.equals(halo.position.get(0).postData[0]), "author data unchanged");
        System.out.println("ANIMATION_SAMPLE_RESULT model=wine_fox/21_saint clip=parallel0 bones=7 paths=3 fail=0");
    }

    private static void bind(String path, Collection<String> names, AnimationBinder binder, MolangParser parser,
        String rejected) {
        var diagnostics = new ArrayList<Exception>();
        var expressions = new ArrayList<String>();
        var previous = parser.swapParseDiagnostics((source, failure) -> {
            expressions.add(source);
            diagnostics.add(failure);
        });
        try (var store = AnimationStore.lazy(names, binder, null)) {
            var resolution = store.resolve(CLIP);
            var clip = resolution.animation();
            check(clip != null && !resolution.fallback() && resolution.cacheable(), path + " local clip");
            check(store.get(CLIP) == clip && store.boundCount() == 1, path + " cached binding");
            check(clip.boneAnimations.size() == 7 && clip.animationLength == 40, path + " span and bones");
            var position = bone(clip, "ysmGlowHalo").positionKeyFrames;
            check(position.xKeyFrames.get(0).getEndValue() == MolangParser.ZERO, path + " rejected X");
            check(position.yKeyFrames.get(0).getEndValue() != MolangParser.ZERO
                && position.zKeyFrames.get(0).getEndValue() != MolangParser.ZERO, path + " intact Y/Z programs");
            check(bone(clip, "ysmGlowbone").scaleKeyFrames.yKeyFrames.get(0).getEndValue().get() == 1.5,
                path + " intact scale");
            double forward = bone(clip, "ysmGlow_sight").rotationKeyFrames.yKeyFrames.get(1).getEndValue().get();
            double reverse = bone(clip, "ysmGlow_sight2").rotationKeyFrames.yKeyFrames.get(1).getEndValue().get();
            check(Math.abs(forward + Math.PI * 2) < 1e-5 && Math.abs(reverse - Math.PI * 2) < 1e-5,
                path + " intact rotation endpoints");
            check(expressions.equals(List.of(rejected)), path + " one diagnostic " + expressions);
            check(diagnostics.get(0) instanceof MolangException failure && failure.segmentIndex == 0
                && failure.sourceOffset == rejected.indexOf("))") + 1, path + " original diagnostic coordinates");
        } finally {
            parser.swapParseDiagnostics(previous);
        }
    }

    private static BoneAnimation bone(Animation clip, String name) {
        return clip.boneAnimations.stream().filter(bone -> name.equals(bone.boneName)).findFirst().orElseThrow();
    }

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError("model sample recovery " + label);
    }
}
