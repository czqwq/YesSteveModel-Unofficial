package com.fox.ysmu.client.animation.controller;

import java.nio.charset.StandardCharsets;
import java.util.List;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.expression.host.ModelSoundId;

public final class RenderControllerCheck {

    public static void checkController(byte[] json, List<String> entry, List<String> exit) {
        var id = new ResourceLocation("ysmu", "controller_test");
        OpenYsmAnimationControllerRegistry.register(id, List.of(json));
        var controllers = OpenYsmAnimationControllerRegistry.get(id).controllers;
        var state = controllers.get("test").getInitialState();
        var data = OpenYsmAnimationControllerRegistry.controllerData(id, "test");
        var initial = data.states().get(data.initialState());
        if (!"default".equals(initial.name()) || initial.animations().size() != 2
            || !"r.before".equals(initial.transitions().get(0).condition()) || !entry.equals(initial.onEntry()))
            throw new AssertionError("component controller view");
        if (state == null || !"default".equals(state.name) || !entry.equals(state.onEntry) || !exit.equals(state.onExit)
            || state.animations.size() != 2 || state.transitions.size() != 2
            || !"r.first".equals(state.animations.get(0).condition)
            || !"r.second".equals(state.animations.get(1).condition)
            || !"r.before".equals(state.transitions.get(0).condition)
            || !"r.after".equals(state.transitions.get(1).condition)) {
            throw new AssertionError("controller changed during client registration");
        }
        if (controllers.get("missing").getInitialState() != null
            || !"other".equals(controllers.get("explicit").getInitialState().name)) {
            throw new AssertionError("explicit initial_state ignored");
        }
        OpenYsmAnimationControllerRegistry.register(id, List.of());
    }

    public static void verifyPlayerRoutes() {
        var id = new ResourceLocation("ysmu", "empty_controllers");
        var json = """
            {"animation_controllers":{"player.vehicle":{},"player.passenger":{"states":{}},
                "player.fire":{},"player.parallel_3":{}}}
            """;
        OpenYsmAnimationControllerRegistry.register(id, List.of(json.getBytes(StandardCharsets.UTF_8)));
        var set = OpenYsmAnimationControllerRegistry.get(id);
        for (String name : List.of("vehicle", "passenger", "fire", "parallel_3")) {
            var matches = OpenYsmPlayerControllerRuntime.resolveControllers(set, id, name + "_controller");
            var controller = set.controllers.get("player." + name);
            if (matches.size() != 1 || controller == null || controller.getInitialState() != null) {
                throw new AssertionError("declaration incorrectly fell back to the coded predicate " + name);
            }
        }
        var numeric = OpenYsmControllerExpressionEvaluator.Argument.number(1000000).soundId();
        var named = OpenYsmControllerExpressionEvaluator.Argument.string("1000000").soundId();
        if (!numeric.equals(ModelSoundId.numeric(1000000)) || !named.equals(ModelSoundId.string("1000000"))
            || numeric.equals(named)) throw new AssertionError("typed controller audio id");
        OpenYsmAnimationControllerRegistry.register(id, List.of());
    }

    public static double evaluate(String expression) {
        return OpenYsmControllerExpressionEvaluator.evaluateNumber(expression,
            new OpenYsmControllerExpressionEvaluator.Context(null, null, null));
    }
}
