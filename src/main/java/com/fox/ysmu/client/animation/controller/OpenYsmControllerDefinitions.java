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
        /**
         * 懒计算的具名并行槽位表（key = 族名 pre_parallel / parallel），见
         * {@link OpenYsmAnimationControllerRegistry#namedParallelSlots}。
         * 缓存挂在 ControllerSet 上而不是静态 map 里：注册时整个 set 被替换、clear() 时被移除，
         * 所以不可能读到过期结果；同时池控制器的谓词每帧都要问一次，不能每帧重建集合。
         * <p>
         * 列表还可能含"只有控制脚本、没有 JSON 控制器"的槽位，那部分依赖
         * {@code MolangScriptRegistry} 的内容；缓存项因此同时记下算它时的脚本版本，
         * 版本不匹配就重算（见 {@link NamedParallelSlots#scriptGeneration}）。
         */
        final Map<String, NamedParallelSlots> namedParallelSlotCache = new java.util.concurrent.ConcurrentHashMap<>();
        /**
         * GeckoLib 控制器名 → 解析出的匹配列表
         * （{@link OpenYsmPlayerControllerRuntime#resolveControllers}）。
         * 解析只看"这个 set 里有哪些控制器名"和传入的控制器名，所以按模型缓存即可；
         * 挂在 set 上意味着注册时整个 set 被替换、clear() 时被移除，不可能读到过期结果
         * （set 发布后不再被改动：构建与合成隐式控制器都发生在 CONTROLLERS.put 之前）。
         * <p>
         * 池控制器的谓词每帧都要问一次（预览页 13 个模型各十来个控制器），
         * 缓存掉的是每次一整个 ArrayList + 若干 ControllerMatch 的分配和一组 map 查找。
         */
        final Map<String, List<OpenYsmPlayerControllerRuntime.ControllerMatch>> routeCache = new java.util.concurrent.ConcurrentHashMap<>();
        /**
         * 槽位后缀控制器的池路由表（见
         * {@link OpenYsmAnimationControllerRegistry#slotExtraControllers}）。
         * 只依赖"这个 set 里有哪些控制器名"，注册后不再变化，所以懒算一次即可。
         */
        volatile List<OpenYsmAnimationControllerRegistry.SlotExtra> slotExtraCache;
    }

    /** 具名并行槽位表的缓存项：算出这份列表时的脚本表版本 + 结果。 */
    static final class NamedParallelSlots {

        final long scriptGeneration;
        final List<String> slots;

        NamedParallelSlots(long scriptGeneration, List<String> slots) {
            this.scriptGeneration = scriptGeneration;
            this.slots = slots;
        }
    }

    static final class Controller {

        String name = "";
        String initialState = "";
        final Map<String, State> states = new LinkedHashMap<>();
        /**
         * 该控制器依赖的可选模组 modId 集合。
         * 在控制器解析阶段通过扫描条件和动画关键帧自动检测。
         * 运行时若集合中任一 mod 未加载，则跳过此控制器。
         */
        final Set<String> modDependencies = new LinkedHashSet<>();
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
            if (states.containsKey(initialState)) {
                return states.get(initialState);
            }
            return states.isEmpty() ? null
                : states.values()
                    .iterator()
                    .next();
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
