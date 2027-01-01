package com.fox.ysmu.client.renderer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.joml.Quaternionf;
import org.joml.Vector3f;

import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.ActiveAnimation;
import com.fox.ysmu.client.animation.store.AnimationStore;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.keyframe.BoneAnimation;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

/**
 * AnimationProcessor.java:102-221 and BoneAnimationQueue.java:46-85. The 1.7 replacement renderer shares
 * GeoBones between entities. Keep the last displayed channels on the owning session, and entry / exit samples
 * on each actual player, so another entity's last draw never supplies a transition offset.
 */
public final class ReplacementPose {

    private static final int ROTATION = 0;
    private static final int POSITION = 1;
    private static final int SCALE = 2;
    private static final Vector3f ZERO = new Vector3f();
    private static final Vector3f ONE = new Vector3f(1);

    private final Map<String, Bone> bones = new HashMap<>();
    private GeoModel geometry;
    private final List<Bone> batch = new ArrayList<>();
    private final Quaternionf from = new Quaternionf();
    private final Quaternionf to = new Quaternionf();

    public static final class Track {

        private final Map<String, Vector3f[]> entry = new HashMap<>();
        private final Map<String, Vector3f[]> samples = new HashMap<>();

        public void reset() {
            entry.clear();
            samples.clear();
        }

        public boolean hasSamples() {
            return !samples.isEmpty();
        }

        /** AnimationPlayer.java:123-132,476-496 captures the actual previous pose once on entry. */
        public void capture(ReplacementPose previous, Animation clip) {
            if (clip.boneAnimations == null) return;
            for (var channel : clip.boneAnimations) {
                var bone = previous.bones.get(channel.boneName);
                if (bone == null) continue;
                var values = new Vector3f[3];
                for (int i = 0; i < values.length; i++) values[i] = new Vector3f(bone.displayed[i]);
                entry.put(channel.boneName, values);
            }
        }

        private Vector3f offset(String name, int axis) {
            var offsets = entry.get(name);
            return offsets == null ? null : offsets[axis];
        }

        /** AnimationPlayer.java:323-352. An ending clip reads its last sampled values, never a new endpoint. */
        private Vector3f[] read(BoneAnimation bone, ActiveAnimation clip) {
            if (!Float.isNaN(clip.ending)) return samples.get(bone.boneName);
            Vector3f[] values = samples.computeIfAbsent(bone.boneName, ignored -> new Vector3f[3]);
            if (ArrowProjectileRenderer.hasAllAxes(bone.rotationKeyFrames)) {
                vector(values, ROTATION)
                    .set(ArrowProjectileRenderer.evaluateKeyFrameList(bone.rotationKeyFrames, clip.sampleTick));
            }
            if (ArrowProjectileRenderer.hasAllAxes(bone.positionKeyFrames)) {
                vector(values, POSITION)
                    .set(ArrowProjectileRenderer.evaluateKeyFrameList(bone.positionKeyFrames, clip.sampleTick));
            }
            if (ArrowProjectileRenderer.hasAllAxes(bone.scaleKeyFrames)) {
                vector(values, SCALE)
                    .set(ArrowProjectileRenderer.evaluateKeyFrameList(bone.scaleKeyFrames, clip.sampleTick));
            }
            return values;
        }

        private static Vector3f vector(Vector3f[] vectors, int i) {
            if (vectors[i] == null) vectors[i] = new Vector3f();
            return vectors[i];
        }
    }

    /** Fold a group of authored entries together, then layer that controller over earlier slots. */
    public void apply(GeoModel model, AnimationStore store, List<ActiveAnimation> entries, double tick) {
        batch.clear();
        if (geometry != model) {
            geometry = model;
            bones.clear();
        }
        for (var bone : bones.values()) bone.beginFrame();
        String controller = null;
        for (var entry : entries) {
            if (!entry.controller.equals(controller)) {
                flush();
                controller = entry.controller;
            }
            var clip = store.get(entry.name);
            if (clip == null || clip.boneAnimations == null) continue;
            GeckoLibCache.getInstance().parser.setValue("query.anim_time", entry.sampleTick / 20);
            for (var channel : clip.boneAnimations) {
                var values = entry.track.read(channel, entry);
                if (values == null) continue;
                var target = bones.get(channel.boneName);
                if (target == null) {
                    var geo = model.getBone(channel.boneName)
                        .orElse(null);
                    if (geo == null) continue;
                    target = new Bone(geo);
                    bones.put(channel.boneName, target);
                }
                if (!target.queued) {
                    target.queued = true;
                    batch.add(target);
                }
                target.accumulate(entry, values);
            }
        }
        flush();
        for (var bone : bones.values()) bone.publish(tick);
    }

    private void flush() {
        for (var bone : batch) bone.commit();
        batch.clear();
    }

    private static Vector3f[] vectors() {
        return new Vector3f[] { new Vector3f(), new Vector3f(), new Vector3f(1) };
    }

    private final class Bone {

        final GeoBone target;
        final Vector3f[] displayed = vectors();
        final Vector3f[] release = vectors();
        final double[] lastUpdate = { Double.NaN, Double.NaN, Double.NaN };
        final Vector3f[] folded = vectors();
        final Vector3f[] output = vectors();
        final ActiveAnimation[] first = new ActiveAnimation[3];
        final float[] ending = new float[3];
        int active;
        boolean queued;

        Bone(GeoBone target) {
            this.target = target;
        }

        void beginFrame() {
            active = 0;
            queued = false;
            for (int i = 0; i < 3; i++) {
                first[i] = null;
                output[i].set(i == SCALE ? 1 : 0);
            }
        }

        // BedrockAnimationController.java:536-720 and CodedAnimationController.java:236-319.
        void accumulate(ActiveAnimation entry, Vector3f[] samples) {
            for (int i = 0; i < 3; i++) {
                var value = samples[i];
                if (value == null) continue;
                var sum = folded[i];
                if (first[i] == null) {
                    first[i] = entry;
                    ending[i] = 1;
                    sum.set(i == SCALE ? 1 : 0);
                }
                float progress = Float.isNaN(entry.ending) ? 0 : entry.ending;
                // BoneAnimationQueue.java:81 disables the ending fade for a bone with a scale channel.
                if (samples[SCALE] != null && progress > 0) progress = 1;
                ending[i] = Math.min(ending[i], progress);
                float weight = entry.coded ? entry.weight : entry.weight * (1 - progress);
                if (i == SCALE) {
                    sum.mul(1 + (value.x - 1) * weight, 1 + (value.y - 1) * weight, 1 + (value.z - 1) * weight);
                } else if (i == POSITION && entry.coded && !Float.isNaN(entry.beginning)) {
                    // Coded position interpolates its unweighted value and its weight separately.
                    var start = entry.track.offset(target.name, i);
                    if (start != null) sum.set(start);
                    sum.lerp(value, entry.beginning)
                        .mul(1 + (weight - 1) * entry.beginning);
                } else {
                    sum.fma(weight, value);
                }
            }
        }

        void commit() {
            for (int i = 0; i < 3; i++) {
                var entry = first[i];
                if (entry == null) continue;
                var value = folded[i];
                if (!Float.isNaN(entry.beginning) && (!entry.coded || i == ROTATION)) {
                    var start = entry.track.offset(target.name, i);
                    if (start == null) start = i == SCALE ? ONE : ZERO;
                    mix(i, start, value, entry.beginning, value);
                }
                if (i == ROTATION && entry.additiveRotation) output[i].add(value);
                else mix(i, value, output[i], ending[i], output[i]);
                active |= 1 << i;
                first[i] = null;
            }
            queued = false;
        }

        private void mix(int channel, Vector3f a, Vector3f b, float progress, Vector3f dst) {
            if (progress == 0) {
                dst.set(a);
            } else if (progress == 1) {
                dst.set(b);
            } else if (channel != ROTATION) {
                a.lerp(b, progress, dst);
            } else {
                // MathUtil.java:22-38. Include the authored bind rotation once on either side of the nlerp.
                var base = target.getInitialSnapshot();
                float x = base.rotationValueX, y = base.rotationValueY, z = base.rotationValueZ;
                from.identity()
                    .rotateZYX(a.z + z, a.y + y, a.x + x);
                to.identity()
                    .rotateZYX(b.z + z, b.y + y, b.x + x);
                from.nlerp(to, progress, to);
                dst.set(
                    (float) Math.atan2(to.y * to.z + to.w * to.x, 0.5 - to.x * to.x - to.y * to.y) - x,
                    (float) Math.asin(Math.max(-1, Math.min(1, -2 * (to.x * to.z - to.w * to.y)))) - y,
                    (float) Math.atan2(to.x * to.y + to.w * to.z, 0.5 - to.y * to.y - to.z * to.z) - z);
            }
        }

        // AnimationProcessor.java:159-221. Uncontrolled channels fade from their last committed value to bind.
        void publish(double tick) {
            for (int i = 0; i < 3; i++) {
                if ((active & (1 << i)) != 0) {
                    lastUpdate[i] = tick;
                    release[i].set(output[i]);
                    displayed[i].set(output[i]);
                } else if (!Double.isNaN(lastUpdate[i])) {
                    double progress = (tick - lastUpdate[i]) / AnimationData.DEFAULT_ENDING_TRANSITION_LENGTH;
                    if (progress >= 1) {
                        lastUpdate[i] = Double.NaN;
                        displayed[i].set(i == SCALE ? 1 : 0);
                    } else {
                        mix(i, release[i], output[i], (float) Math.max(0, progress), displayed[i]);
                    }
                }
            }
            var base = target.getInitialSnapshot();
            Vector3f r = displayed[ROTATION], p = displayed[POSITION], s = displayed[SCALE];
            target.setRotationX(base.rotationValueX + r.x);
            target.setRotationY(base.rotationValueY + r.y);
            target.setRotationZ(base.rotationValueZ + r.z);
            target.setPositionX(base.positionOffsetX + p.x);
            target.setPositionY(base.positionOffsetY + p.y);
            target.setPositionZ(base.positionOffsetZ + p.z);
            target.setScaleX(base.scaleValueX * s.x);
            target.setScaleY(base.scaleValueY * s.y);
            target.setScaleZ(base.scaleValueZ * s.z);
        }
    }
}
