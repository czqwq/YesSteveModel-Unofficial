package com.fox.ysmu.client.animation.controller;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class OpenYsmControllerDefinitions {

    private OpenYsmControllerDefinitions() {}

    static final class ControllerSet {

        final Map<String, Controller> controllers = new LinkedHashMap<>();
        /**
         * Every controller name declared by the model's controller JSON, including
         * entries that carry no states at all. OpenYSM's CompositeAnimationController
         * prefers a declared animation entry over the implicit named-animation
         * predicate, so a declared-but-empty entry has to shadow the implicit
         * controller instead of falling back to the raw animation
         * (models commonly declare empty player.pre_parallel_1..7 placeholders).
         */
        final Set<String> declaredNames = new LinkedHashSet<>();
        /** Rebuilt with the discovered inventory when script-only slots change the pool order. */
        final Map<String, List<OpenYsmPlayerControllerRuntime.ControllerMatch>> routeCache = new java.util.concurrent.ConcurrentHashMap<>();
    }

    static final class Controller {

        String name = "";
        String initialState = "";
        final Map<String, State> states = new LinkedHashMap<>();
        /**
         * 该控制器不是模型 controller JSON 声明的，而是
         * {@link OpenYsmAnimationControllerRegistry#synthesizeImplicitParallelControllers} 按动画名合成的
         * {@code player.(pre_)parallelN}。
         * <p>
         * 上游这类控制器由 {@code ParallelPredicate} 实现，谓词就是
         * {@code playLoopAnimation(event, animationName)}（{@code client/animation/predicate/ParallelPredicate.java:18-20}，
         * 控制器本身来自 {@code ParallelControllerDiscovery.java:70-79}），即**用 LOOP 播原始片段**；它不是
         * OpenYSM 的状态机。{@link OpenYsmPlayerControllerRuntime#tryApply} 因此不接管它，交回
         * {@code AnimationManager#predicateParallel} 的 {@code playParallelIfPresent}（同样是 LOOP）。
         * 用并发子控制器播它会把"作者写的 loop"当循环模式——物理片段通常是 PLAY_ONCE（LaPluma 的
         * {@code parallel3} 长度 0.0101s），时间线只跑一遍，它写的 {@code v.*} 物理量随即冻结。
         */
        boolean implicitParallel;

        State getInitialState() {
            // BedrockAnimationController.java:258-265 stops when the requested state is absent.
            return states.get(initialState);
        }

        List<State> getStatesWithAnimations() {
            List<State> result = new ArrayList<>();
            for (State s : states.values()) {
                if (!s.animations.isEmpty()) {
                    result.add(s);
                }
            }
            return result;
        }
    }

    static final class State {

        String name = "";
        final List<AnimationEntry> animations = new ArrayList<>();
        final List<Transition> transitions = new ArrayList<>();
        final List<String> onEntry = new ArrayList<>();
        final List<String> onExit = new ArrayList<>();
        final List<String> soundEffects = new ArrayList<>();
        float blendTransitionTicks = -1f;
        boolean blendViaShortestPath;
        software.bernie.geckolib3.core.controller.BlendTransition blendTransition;

        String subEntryName() {
            return name.startsWith("ysm-entry-") ? name.substring("ysm-entry-".length()) : null;
        }

        int playerCount() {
            return "ysm-builtin".equals(name) || subEntryName() != null ? 0 : animations.size();
        }
    }

    static final class AnimationEntry {

        final String animationName;
        final String condition;

        AnimationEntry(String animationName, String condition) {
            this.animationName = animationName;
            this.condition = condition;
        }
    }

    static final class Transition {

        final String targetState;
        final String condition;

        Transition(String targetState, String condition) {
            this.targetState = targetState;
            this.condition = condition;
        }
    }
}
