package com.fox.ysmu.client.animation.controller;

import java.util.List;

import net.minecraft.util.ResourceLocation;

import org.apache.commons.lang3.StringUtils;

import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.ActiveAnimation;
import com.fox.ysmu.client.animation.controller.ProjectileControllerRuntime.Frame;
import com.fox.ysmu.client.animation.molang.CtrlScriptBinding;
import com.fox.ysmu.client.animation.molang.MolangInstructionExecutor;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.audio.MolangSoundPlayback;
import com.fox.ysmu.client.renderer.ReplacementPose;

import software.bernie.geckolib3.core.PlayState;
import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.builder.ILoopType;
import software.bernie.geckolib3.core.builder.ILoopType.EDefaultLoopTypes;
import software.bernie.geckolib3.core.controller.BlendTransition;
import software.bernie.geckolib3.core.keyframe.EventKeyFrame;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.MolangActionPermission;
import software.bernie.geckolib3.core.molang.expressions.MolangExpression;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** Per-entry event cursors for projectile and vehicle controllers. AnimationPlayer.java:193-317,476-525. */
public final class ProjectileTimelineRuntime {

    public static final int MAX_DISPATCHES_PER_FRAME = 1024;
    private static int frameBudget = MAX_DISPATCHES_PER_FRAME;

    private ProjectileTimelineRuntime() {}

    public static void beginRenderFrame() {
        frameBudget = MAX_DISPATCHES_PER_FRAME;
        ProjectileControllerRuntime.retireRemovedEntities();
    }

    public static void forget(int entityId, ResourceLocation animId) {
        ProjectileControllerRuntime.forget(entityId, animId);
    }

    public static void clear() {
        ProjectileControllerRuntime.clear();
    }

    /** Compatibility entry for a caller with a flat list of animations and no controller definition. */
    public static void dispatch(int entityId, ResourceLocation animId, AnimationStore store, List<String> names,
        double ageInTicks) {
        if (animId == null || store == null || names == null) return;
        try (Frame frame = ProjectileControllerRuntime.begin(entityId, animId, store, ageInTicks)) {
            frame.legacy(names);
        }
    }

    static final class Player implements CtrlScriptBinding.ReplacementTarget {

        private final boolean coded;
        private final ReplacementPose.Track samples = new ReplacementPose.Track();
        private BlendTransition transition;
        private String name;
        private ILoopType override;
        private boolean reload;
        private Animation clip;
        private double startTick;
        private double loopStart;
        private double sampleTick;
        private double endingStart = Double.NaN;
        private int sound;
        private int instruction;
        private boolean started;
        private boolean finished;
        private boolean stopped;

        Player(BlendTransition transition, boolean coded) {
            this.transition = transition;
            this.coded = coded;
        }

        boolean finished() {
            return clip == null || finished;
        }

        String debugState() {
            return finished() ? "Coded" : "Coded -> " + clip.animationName;
        }

        double sampleTick() {
            return sampleTick;
        }

        @Override
        public void setAnimation(String requested, ILoopType loop) {
            if (!reload && requested.equals(name) && override == loop) return;
            reset();
            name = requested;
            override = loop;
        }

        @Override
        public void setBeginningTransitionLength(double seconds) {
            if (transition.length() != seconds * 20) transition = BlendTransition.linear(seconds * 20);
        }

        @Override
        public void indicateReload() {
            reload = true;
        }

        @Override
        public void reset() {
            if (clip != null) MolangSoundPlayback.stopAll(this);
            samples.reset();
            clip = null;
            name = null;
            override = null;
            sampleTick = 0;
            endingStart = Double.NaN;
            sound = instruction = 0;
            started = finished = stopped = reload = false;
        }

        /** CodedAnimationController.java:81-105. Pause advances its clock without output or pose contribution. */
        void advance(Frame frame, String controller, PlayState choice, boolean additiveRotation) {
            if (choice == PlayState.STOP) {
                if (clip == null || stopped) return;
                if (Double.isNaN(endingStart)) {
                    endingStart = frame.age;
                    finished = true;
                    indicateReload();
                }
            }
            boolean paused = choice == PlayState.PAUSE;
            process(frame, controller, true, additiveRotation, paused);
        }

        void process(Frame frame, String controller, boolean applies, boolean additiveRotation, boolean paused) {
            if (name == null || stopped) return;
            if (clip == null) {
                clip = frame.clip(name);
                if (clip == null) return;
                startTick = frame.age;
                loopStart = startTick + transition.length();
                if (transition.length() > 0) samples.capture(frame.history(), clip);
            }
            if (!Double.isNaN(endingStart)) {
                ending(frame, controller, applies && !paused);
                return;
            }

            // AnimationPlayer.java:216-249. During entry, sample the destination at zero, withholding the
            // zero-time instructions and sounds until the transition finishes.
            double entering = Math.max(0, frame.age - startTick);
            if (!started && entering < transition.length()) {
                pose(frame, controller, applies && !paused, false, (float) transition.progress(entering), Float.NaN);
                return;
            }
            if (!started) loopStart = startTick + transition.length();
            double length = OpenYsmPlayerControllerRuntime.playbackLengthTicks(clip);
            ILoopType mode = override == null ? clip.loop : override;
            double tick = Math.max(0, frame.age - loopStart);
            boolean once = mode == EDefaultLoopTypes.PLAY_ONCE;
            boolean ended = started && (once ? tick >= length : tick > length);
            started = true;
            if (ended) {
                finished = true;
                if (once || mode == EDefaultLoopTypes.LOOP) {
                    // AnimationPlayer.resetEventKeyframes drains instructions only, then stops the clip's sounds.
                    run(frame, controller, length, applies && !paused, true);
                    sound = instruction = 0;
                    MolangSoundPlayback.stopAll(this);
                    if (once) {
                        endingStart = frame.age;
                        sampleTick = length;
                        ending(frame, controller, applies && !paused);
                        return;
                    }
                    tick = length > 0 ? tick % length : 0;
                    loopStart = frame.age - tick;
                } else {
                    tick = length;
                }
            }
            sampleTick = tick;
            run(frame, controller, tick, applies && !paused, false);
            pose(frame, controller, applies && !paused, additiveRotation, Float.NaN, Float.NaN);
        }

        private void ending(Frame frame, String controller, boolean applies) {
            double elapsed = Math.max(0, frame.age - endingStart);
            if (elapsed >= AnimationData.DEFAULT_ENDING_TRANSITION_LENGTH) {
                MolangSoundPlayback.stopAll(this);
                samples.reset();
                stopped = true;
                return;
            }
            // An ending queue can contribute only channels that have a previous sample.
            if (samples.hasSamples()) pose(
                frame,
                controller,
                applies,
                false,
                Float.NaN,
                (float) (elapsed / AnimationData.DEFAULT_ENDING_TRANSITION_LENGTH));
        }

        private void pose(Frame frame, String controller, boolean applies, boolean additiveRotation, float beginning,
            float ending) {
            var parser = GeckoLibCache.getInstance().parser;
            parser.setValue("query.anim_time", sampleTick / 20);
            var expression = clip.blendWeightExpression(parser);
            float weight = expression == null ? 1f : (float) expression.get();
            if (applies && weight > 0) {
                frame.poses.add(
                    new ActiveAnimation(
                        name,
                        startTick,
                        sampleTick,
                        additiveRotation,
                        controller,
                        weight,
                        samples,
                        coded,
                        beginning,
                        ending));
            }
        }

        private void run(Frame frame, String controller, double tick, boolean applies, boolean remaining) {
            var parser = GeckoLibCache.getInstance().parser;
            parser.setValue("query.anim_time", tick / 20);
            var effects = clip.soundKeyFrames;
            List<EventKeyFrame<MolangExpression>> events = clip.instructionKeyframes(parser);
            if ((remaining || effects == null || sound >= effects.size()) && instruction >= events.size()) return;
            try (var sounds = frame.soundScope(this, applies);
                var actions = MolangActionPermission.push(frame.allows(applies))) {
                // SoundKeyframeExecutor.java:25-45. Muted events still advance their cursors.
                if (!remaining && effects != null) {
                    while (sound < effects.size()) {
                        var effect = effects.get(sound);
                        if (effect != null && effect.getStartTick() > tick) break;
                        sound++;
                        if (frame.allows(applies) && effect != null && StringUtils.isNotEmpty(effect.getEventData()))
                            frame.play(effect.getEventData());
                    }
                }
                // InstructionKeyFrameExecutor.java:17-40. Conditional tracks still perform variable writes.
                while (instruction < events.size()) {
                    var event = events.get(instruction);
                    if (!remaining && event.getStartTick() > tick) break;
                    instruction++;
                    if (frameBudget <= 0) continue;
                    frameBudget--;
                    MolangInstructionExecutor.noteTimelineExecution(controller, event.getEventData());
                    MolangInstructionExecutor.execute(event.getEventData(), controller);
                }
            }
        }
    }
}
