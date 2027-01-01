package com.fox.ysmu.client.gui.overlay;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.AnimationDomain;
import com.fox.ysmu.client.animation.store.AnimationBinder;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.animation.store.AnimationStore.ExpressionWarning;
import com.fox.ysmu.client.animation.store.DefaultAnimationStores;
import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.diagnostics.TraceSubject;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.molang.MolangException;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.file.AnimationFile;

/** Exercises the actual model recovery, lazy binding and panel delivery without a world or renderer. */
public final class AnimationWarningCheck {

    private AnimationWarningCheck() {}

    public static void main(String[] args) throws Exception {
        check("q.health".equals(DebugAnimationScreen.sourceName("query:health"))
            && "pi".equals(DebugAnimationScreen.sourceName("global:pi"))
            && "ysm.foo".equals(DebugAnimationScreen.sourceName("ysm:foo"))
            && DebugAnimationScreen.sourceName("malformed") == null, "watch symbol projection");
        var candidates = List.of(DebugAnimationScreen.variables(true, List.of("active", "active")));
        check(candidates.contains("q.health") && candidates.contains("v.roaming.hairderss") && candidates.contains("fn.active")
            && candidates.indexOf("fn.active") == candidates.lastIndexOf("fn.active"), "installed watch options");
        check(List.of(DebugAnimationScreen.variables(false, List.of())).stream()
            .noneMatch(name -> name.startsWith("v.roaming.") || name.equals("fn.active")), "no stale options");
        var scope = RuntimeTrace.client();
        var subject = new TraceSubject();
        scope.set(TraceCategory.ANIMATION, false);
        scope.panelTarget(subject);
        check(!DebugAnimationScreen.tracksWarnings(scope, subject), "panel-only tracing");
        scope.set(TraceCategory.ANIMATION, true);
        check(DebugAnimationScreen.tracksWarnings(scope, subject), "global and selected");
        check(!DebugAnimationScreen.tracksWarnings(scope, new TraceSubject()), "wrong subject");
        scope.panelTarget(null);
        check(!DebugAnimationScreen.tracksWarnings(scope, subject), "panel closed");
        scope.set(TraceCategory.ANIMATION, false);

        var parser = new MolangParser();
        var id = ModelIdUtil.getMainId(new ResourceLocation("ysmu", ModelIdUtil.getInternalModelId("probe/model")));
        AnimationBinder source = name -> {
            if ("strict".equals(name)) {
                try {
                    parser.parseExpression("math.sin(1))");
                    throw new AssertionError("strict parse accepted a broken expression");
                } catch (MolangException expected) {
                    // This parsing failure must not become an UNSET replacement.
                }
            } else {
                check(parser.parseAnimationSample("4; math.sin(1)); 7").get() == 7, "statement recovery");
            }
            Animation animation = new Animation();
            animation.animationName = name;
            animation.animationLength = 1.0;
            return animation;
        };
        AnimationBinder shadowed = name -> { throw new AssertionError("earlier payload executed"); };
        var body = AnimationBinder.composite(List.of(shadowed, source.withSource(id, "main", parser)));
        var arm = source.withSource(id, "fp_arm", parser);
        var panel = new DebugAnimationScreen.WarningTracker();
        var hand = new DebugAnimationScreen.WarningTracker();
        var messages = new ArrayList<ExpressionWarning>();
        try (var main = AnimationStore.lazy(List.of("one", "two", "strict"), body, null);
            var firstPerson = AnimationStore.lazy(List.of("one"), arm, null);
            var fallback = AnimationStore.lazy(List.of(), null, main)) {
            var warnings = main.statementWarnings();
            check(main.get("strict") != null && warnings.isEmpty(), "strict parser excluded");
            check(fallback.get("one") != null && fallback.statementWarnings().isEmpty(), "fallback ownership");
            check(main.get("one") != null && warnings.size() == 1, "same clip cached");
            check(warnings.get(0).modelPath().equals("probe/model")
                && warnings.get(0).sourceLocation().startsWith("player/main/main/one segment=0 offset=")
                && !warnings.get(0).detail().isBlank(), "warning provenance");
            panel.observe(warnings, ignored -> false);
            panel.observe(warnings, messages::add);
            panel.observe(main.statementWarnings(), messages::add);
            check(messages.equals(warnings), "retry failed delivery, once per warning");
            check(firstPerson.get("one") != null, "arm bind");
            hand.observe(firstPerson.statementWarnings(), messages::add);
            check(messages.size() == 2 && messages.get(1).sourceLocation().startsWith("player/first-person/"),
                "separate first-person warnings");
            check(main.get("two") != null, "second clip");
            panel.observe(main.statementWarnings(), messages::add);
            check(messages.size() == 3 && messages.get(2) == warnings.get(1), "only new lazy warnings");
            hand.reset();
            hand.observe(firstPerson.statementWarnings(), messages::add);
            panel.observe(warnings, messages::add);
            check(messages.size() == 4, "arm reset leaves body position alone");
            var pinned = DefaultAnimationStores.instance();
            var file = new AnimationFile();
            file.putAnimation("one", main.get("one"));
            pinned.publish(AnimationDomain.MAIN, file, warnings);
            panel.observe(pinned.store(AnimationDomain.MAIN).statementWarnings(), messages::add);
            check(messages.size() == 6, "equal warnings replay after execution changes");
            panel.reset();
            panel.observe(warnings, messages::add);
            check(messages.size() == 8, "new panel visit");
        }
        check(parser.swapParseDiagnostics(null) == null, "parser callback restored");
        System.out.println("ANIMATION_WARNINGS_RESULT delivered=" + messages.size() + " fail=0");
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError("animation warning " + label);
    }
}
