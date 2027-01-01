package com.fox.ysmu.model.resource;

// MoreAnimation 1.20.1 scripts/ysm/YsmAnimationClipCheck.java:1-119.
// MIT, Copyright (c) 2025 TartaricAcid. See META-INF/ysmu-moreanimation-LICENSE.txt.
import java.io.Reader;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import net.minecraft.entity.EntityLivingBase;
import net.minecraft.item.ItemStack;

import com.fox.ysmu.api.rendering.Bone;
import com.fox.ysmu.api.rendering.YsmAnimationBridge;
import com.fox.ysmu.api.rendering.YsmAnimationClip;
import com.fox.ysmu.api.rendering.event.RenderLayerEvent;
import com.fox.ysmu.api.rendering.event.RenderModelEvent;

import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;

public final class YsmAnimationClipCheck {
    // MoreAnimation YsmAnimationBridge.java:30-45,191-220 loads standing gestures from a second file.
    private static final Set<String> STANDING_ACTIONS = Set.of(
            "hand_hold_front_start", "hand_hold_front_hold", "hand_hold_front_end", "hand_hold_rejected");
    private static final Set<String> ACTIONS = Set.of(
            "circledance", "!??!", "come", "come2", "weidu", "ha", "tastetail", "eattail", "sleep2", "situp",
            "sit2", "moresleep4", "moresleep5", "moresleep6",
            "animation.wine_fox.lean_look_left", "animation.wine_fox.lean_look_right",
            "cold_hug_shiver", "ground_hurt",
            "maid_bow", "refuse", "injured_kneel", "death_fall", "death_drown", "death_burn",
            "death_ranged", "fear_retreat_fall", "pet_reaction", "pet_reaction_hold", "pet_other_head",
            "pet_other_head_raise", "hugtogether", "morebeg", "catchbyhook", "hurt", "kowtow",
            "drowning", "pray", "watchtombstone", "CLEANTAIL", "game_lost2", "tailcircle", "tailpull",
            "ear_pull_left", "ear_pull_right", "hang", "dance1", "lips",
            "water_shake", "kick_butt", "kick_launch_front", "beg2",
            "fallen_broken_leg", "broken_leg_crawl", "slapright", "slapleft");
    private static final Set<String> EXPRESSIONS = Set.of(
            "veryangry", "wuyu", "sosad", "provoke", "lips", "sneer", "dizziness", "kuang", "uhoh");
    private static void equal(double actual, double expected) {
        if (!Double.isFinite(actual) || Math.abs(actual - expected) > 0.0001) {
            throw new AssertionError(actual + " != " + expected);
        }
    }

    private static YsmAnimationClip.Channel channel(YsmAnimationClip clip, String bone, int offset) {
        return clip.channels.stream().filter(c -> c.bone().equals(bone) && c.offset() == offset)
                .findFirst().orElseThrow();
    }

    private static final class Subject extends EntityLivingBase {
        Subject() { super(null); }
        public ItemStack getHeldItem() { return null; }
        public ItemStack getEquipmentInSlot(int slot) { return null; }
        public void setCurrentItemOrArmor(int slot, ItemStack stack) {}
        public ItemStack[] getLastActiveItems() { return new ItemStack[5]; }
    }

    private static final float[] BIND = { .25f, -.5f, .75f };
    private static final float[] BASE = { -.3f, .4f, -.6f, -2, 3, 4, .8f, .9f, 1.1f };

    private static GeoBone animatedBone(String name) {
        GeoBone bone = new GeoBone();
        bone.name = name;
        bone.setRotationX(BIND[0]);
        bone.setRotationY(BIND[1]);
        bone.setRotationZ(BIND[2]);
        bone.saveInitialSnapshot();
        bone.setRotationX(BASE[0]);
        bone.setRotationY(BASE[1]);
        bone.setRotationZ(BASE[2]);
        bone.setPositionX(BASE[3]);
        bone.setPositionY(BASE[4]);
        bone.setPositionZ(BASE[5]);
        bone.setScaleX(BASE[6]);
        bone.setScaleY(BASE[7]);
        bone.setScaleZ(BASE[8]);
        return bone;
    }

    // MoreAnimation compat/ysm/YsmAnimationBridge.java:453-500 replaces only the named triple.
    // A second rotation starts at bind, even when the action already rotated the same bone.
    private static void expect(Map<String, float[]> poses, YsmAnimationClip clip, double time, float health) {
        for (var channel : clip.channels) {
            float[] pose = poses.computeIfAbsent(channel.bone(), ignored -> BASE.clone());
            float[] values = channel.sample(time, health, 20);
            for (int axis = 0; axis < 3; axis++) {
                pose[channel.offset() + axis] = channel.offset() == 0
                        ? BIND[axis] + (float) Math.toRadians(values[axis]) * (axis == 2 ? 1 : -1)
                        : values[axis];
            }
        }
    }

    private static void checkPoses(Map<String, Bone> bones, Map<String, float[]> poses, String label) {
        for (var entry : bones.entrySet()) {
            float[] expected = poses.getOrDefault(entry.getKey(), BASE);
            float[] actual = entry.getValue().snapshot();
            if (!Arrays.equals(actual, expected)) {
                throw new AssertionError(label + " / " + entry.getKey() + " expected "
                        + Arrays.toString(expected) + " got " + Arrays.toString(actual));
            }
        }
    }

    // MoreAnimation compat/ysm/YsmAnimationBridge.java:230-284. Share one skeleton between draws
    // so a leaked expression or action also corrupts the next subject's baseline.
    private static void checkOverlays(Map<String, YsmAnimationClip> clips, Set<String> actions) {
        GeoModel model = new GeoModel();
        clips.values().stream().flatMap(clip -> clip.channels.stream())
                .map(YsmAnimationClip.Channel::bone).distinct().map(YsmAnimationClipCheck::animatedBone)
                .forEach(model.topLevelBones::add);
        Subject subject = new Subject();
        equal(subject.getMaxHealth(), 20);
        int draws = 0;
        for (String action : actions) {
            YsmAnimationClip first = clips.get(action);
            for (String expression : EXPRESSIONS) {
                YsmAnimationClip second = clips.get(expression);
                for (float health : new float[]{4, 20}) {
                    subject.setHealth(health);
                    boolean repeat = health == 4;
                    double elapsed = first.length + .125;
                    double faceElapsed = second.length + .25;
                    Map<String, float[]> expected = new HashMap<>();
                    expect(expected, first, repeat ? elapsed % first.length : first.length, health);
                    expect(expected, second, faceElapsed % second.length, health);
                    String label = action + " + " + expression + " @" + health;
                    try (var event = new RenderModelEvent(subject, model, null, .5f, 1, 1)) {
                        event.applyAnimations(first, elapsed, repeat, second, faceElapsed);
                        try (var layer = new RenderLayerEvent(subject, model, 0, 0, .5f, 0, 0, 0)) {
                            checkPoses(layer.bones(), expected, label);
                            layer.bones().get("Head").apply(BASE);
                        }
                        checkPoses(event.bones(), expected, label + " after layer");
                    }
                    try (var next = new RenderModelEvent(subject, model, null, .5f, 1, 1)) {
                        checkPoses(next.bones(), Map.of(), label + " after close");
                    }
                    draws++;
                }
            }
        }
        try (var event = new RenderModelEvent(subject, model, null, .5f, 1, 1)) {
            event.applyAnimations(clips.get("circledance"), .125, true, null, 0);
            Map<String, Bone> allowed = new HashMap<>(event.bones());
            allowed.remove("Head");
            Map<String, float[]> expected = new HashMap<>();
            expect(expected, clips.get("circledance"), .125, 20);
            float[] protectedHead = expected.get("Head").clone();
            expect(expected, clips.get("dizziness"), .25, 20);
            expected.put("Head", protectedHead);
            if (!YsmAnimationBridge.applyClip(allowed, clips.get("dizziness"), .25, 20, 20))
                throw new AssertionError("Filtered expression rejected");
            checkPoses(event.bones(), expected, "protected Head");
        }
        System.out.println("PASS: " + draws + " live action/expression draws, layer restoration and protected Head");
    }

    public static void main(String[] args) throws Exception {
        Set<String> requested = new HashSet<>(ACTIONS);
        requested.addAll(EXPRESSIONS);
        Path source = Path.of(args[0]);
        Map<String, YsmAnimationClip> clips = new HashMap<>();
        try (Reader reader = Files.newBufferedReader(source)) {
            clips.putAll(YsmAnimationClip.read(reader, requested));
        }
        Set<String> actions = new HashSet<>(ACTIONS);
        Path standing = source.resolveSibling("hold_hand.animation.json");
        if (Files.isRegularFile(standing)) {
            try (Reader reader = Files.newBufferedReader(standing)) {
                clips.putAll(YsmAnimationClip.read(reader, STANDING_ACTIONS));
            }
            requested.addAll(STANDING_ACTIONS);
            actions.addAll(STANDING_ACTIONS);
            equal(channel(clips.get("hand_hold_front_start"), "UpperBody", 0).sample(1.6)[0], 3);
            equal(clips.get("hand_hold_front_hold").time(2.25), 0.25);
            equal(channel(clips.get("hand_hold_front_end"), "UpperBody", 0).sample(1.2083)[0], 0);
            equal(channel(clips.get("hand_hold_rejected"), "UpperBody", 0).sample(.33)[2], -4);
        } else {
            System.out.println("SKIP: standing gesture fixture missing at " + standing);
        }
        if (!clips.keySet().equals(requested)) throw new AssertionError("Animation registry mismatch");

        equal(clips.get("moresleep5").time(.5), .125);
        equal(channel(clips.get("animation.wine_fox.lean_look_left"), "UpperBody", 0).sample(1.5)[1], 15.6592);
        equal(channel(clips.get("animation.wine_fox.lean_look_right"), "UpperBody", 0).sample(1.5)[1], -15.6592);

        YsmAnimationClip dance = clips.get("circledance");
        equal(dance.length, 4);
        equal(dance.time(4.125), 0.125);
        equal(channel(dance, "LeftArm", 0).sample(0.125)[0], 30);
        equal(channel(dance, "MRoot", 0).sample(1.5)[1], 270);

        YsmAnimationClip bow = clips.get("maid_bow");
        equal(bow.length, 2.4);
        equal(bow.time(3), 2.4);
        equal(channel(bow, "UpBody", 0).sample(0.8)[0], 32);
        equal(channel(bow, "MRoot", 3).sample(0.8)[1], -1.1);

        YsmAnimationClip come = clips.get("come2");
        equal(come.length, 0.5);
        equal(come.time(0.625), 0.125);
        equal(channel(come, "Tail", 0).sample(0.125)[1], 0);

        YsmAnimationClip ha = clips.get("ha");
        equal(ha.length, 1);
        equal(ha.time(1.25), 0.25);
        equal(channel(clips.get("injured_kneel"), "RightEyePublic", 6).sample(0)[0], 0);

        YsmAnimationClip weidu = clips.get("weidu");
        equal(channel(weidu, "Expression_4", 0).sample(0)[2], 180);

        YsmAnimationClip dizziness = clips.get("dizziness");
        equal(channel(dizziness, "Head", 0).sample(0.25)[0], 5.42918125);

        String bad = "{\"animations\":{\"bad\":{\"animation_length\":1,\"bones\":"
                + "{\"Head\":{\"rotation\":[\"query.foo\",0,0]}}}}}";
        try {
            YsmAnimationClip.read(new StringReader(bad), Set.of("bad"));
            throw new AssertionError("Molang accepted silently");
        } catch (IllegalArgumentException expected) {
        }
        for (String expression : EXPRESSIONS) {
            if (clips.get(expression).channels.isEmpty()) throw new AssertionError("Empty expression: " + expression);
        }
        for (String slap : Set.of("slapright", "slapleft")) {
            YsmAnimationClip clip = clips.get(slap);
            equal(clip.length, 4);
            equal(channel(clip, "MUpBody", 0).sample(90.0 / 3500, 4, 20)[1], 0.5);
            equal(channel(clip, "MUpBody", 0).sample(90.0 / 3500, 20, 20)[1], 0);
            equal(channel(clip, "RightEyelidBase", 6).sample(0, 4, 20)[0], 0.7);
            equal(channel(clip, "RightEyelidBase", 6).sample(0, 20, 20)[0], 1);
            equal(channel(clip, "RightEyePublic", 6).sample(0, 4, 20)[0], 0);
            equal(channel(clip, "RightEyePublic", 6).sample(0, 20, 20)[0], 1);
            equal(Math.abs(channel(clip, "Head", 0).sample(0.125, 20, 20)[1]), 60);
        }

        for (var clip : clips.values()) {
            for (var channel : clip.channels) {
                for (double seconds : new double[]{0, 0.125, 0.75, 1.625, clip.length}) {
                    for (double health : new double[]{4, 20}) {
                        for (float value : channel.sample(seconds, health, 20)) {
                            if (!Float.isFinite(value)) throw new AssertionError("Non-finite pose");
                        }
                    }
                }
            }
        }
        var failures = new ArrayList<String>();
        String mixed = bad.replace("\"bad\":", "\"good\":{\"bones\":{\"Head\":{\"rotation\":[0,30,0]}}},\"bad\":");
        var surviving = YsmAnimationClip.read(new StringReader(mixed), Set.of("good", "bad", "missing"),
                (action, error) -> failures.add(action));
        if (!surviving.keySet().equals(Set.of("good")) || failures.size() != 2)
            throw new AssertionError("Bad/missing clip poisoned other animations");
        equal(channel(surviving.get("good"), "Head", 0).sample(0)[1], 30);
        checkOverlays(clips, actions);
        System.out.println("PASS: slap health/time expressions, per-maid context, all channel samples, bad-clip isolation");
        System.out.println("PASS: all " + actions.size() + " actions and " + EXPRESSIONS.size()
                + " terminal expressions parsed; numeric interpolation, scalar scale and inferred length verified");
    }
}
