package software.bernie.geckolib3.core.builder.controller;

import java.util.List;
import java.util.Map;

import software.bernie.geckolib3.core.controller.BlendTransition;

/**
 * YSM AnimationControllerData.java:11-26 and AnimationControllerState.java:18-50.
 * The 1.7 interpreter keeps expression text in place of compiled programs.
 */
public record AnimationControllerData(int initialState, Map<Integer, State> states) {

    public AnimationControllerData {
        states = Map.copyOf(states);
    }

    public record Entry(String animationName, String condition) {}

    public record Transition(int targetState, String condition) {}

    public record State(String name, int pooledName, List<Entry> animations, List<Transition> transitions,
        List<String> soundEffects, List<String> onEntry, List<String> onExit, BlendTransition blendTransition,
        boolean blendViaShortestPath) {

        public State {
            animations = List.copyOf(animations);
            transitions = List.copyOf(transitions);
            soundEffects = List.copyOf(soundEffects);
            onEntry = List.copyOf(onEntry);
            onExit = List.copyOf(onExit);
        }

        public boolean builtin() {
            return "ysm-builtin".equals(name);
        }

        public String subEntryName() {
            return name.startsWith("ysm-entry-") ? name.substring("ysm-entry-".length()) : null;
        }
    }
}
