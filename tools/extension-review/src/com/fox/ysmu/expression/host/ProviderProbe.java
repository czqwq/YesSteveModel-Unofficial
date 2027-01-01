package com.fox.ysmu.expression.host;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.eliotlash.mclib.math.IValue;
import com.fox.ysmu.api.molang.DeclarationSchema;
import com.fox.ysmu.api.molang.MolangDeclarations;
import com.fox.ysmu.client.animation.controller.RenderControllerCheck;
import com.fox.ysmu.client.animation.molang.MolangFrameContext;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.entity.AnimatableEntity;
import com.fox.ysmu.expression.host.MolangExtensions.DeclarationRef;
import com.fox.ysmu.expression.host.MolangExtensions.Source;

import software.bernie.geckolib3.core.molang.MolangActionPermission;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangStringPool;

/** Exercise the generated provider classes from an independent output directory against the distribution JAR. */
public final class ProviderProbe {

    private static int checks;

    public static void main(String[] args) throws Exception {
        var loader = ProviderProbe.class.getClassLoader();
        var directory = Path.of(ProviderProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var refs = List.of("DemoComponent", "DemoFunctions", "DemoResults").stream()
            .map(name -> new DeclarationRef("review.molang." + name, "sampleext", "sampleext")).toList();
        var source = new Source("external", Set.of("sampleext"), refs, loader, directory);
        var available = new HostAvailability(Set.of(), Map.of("alpha", "1.0", "zeta", "1.7"));
        var qualification = new MolangExtensions.Qualification() {
            @Override
            public boolean dependency(String modId, String range) {
                String actual = available.versions().get(modId);
                return actual != null && (range.isEmpty() || MolangExtensions.versionMatches(actual, range));
            }

            @Override
            public boolean checker(Source owner, DeclarationSchema schema) {
                // The separate CompatibilityProbe tests the loader under both client and dedicated-server sides.
                return owner == source;
            }
        };
        var first = new MolangExtensions.Collector();
        first.collect(source);
        var withoutManual = first.freeze(available, qualification);
        check(withoutManual.host().declarations().size() == 2 && withoutManual.diagnostics().size() == 1,
            "manual component requires its receipt " + withoutManual.diagnostics());
        var key = DeclarationSchema.RESOURCE_ROOT + "review.molang.DemoResults.bin";
        var location = loader.getResource(key);
        MolangDeclarations.submit(key, location, true, "independent checker");
        var admission = MolangExtensionLoader.start(available, List.of(source), qualification);
        check(admission.host().declarations().size() == 3 && admission.diagnostics().isEmpty(),
            "provider admission " + admission.diagnostics());
        try {
            MolangDeclarations.submit(key, location, true, "late");
            throw new AssertionError("late submission accepted");
        } catch (IllegalStateException expected) {
            checks++;
        }
        check(ExtensionPrograms.contains("sampleext.sum") && !ExtensionPrograms.contains("sampleext.missing"),
            "symbol visibility");
        var parser = new MolangParser();
        PackUserFunctions.installResolver(parser);
        var sum = parser.parseExpression("sampleext.sum(2, 4)");
        var partial = parser.parseExpression("sampleext.partial()");
        var optional = parser.parseExpression("sampleext.optional(5)");
        var tail = parser.parseExpression("sampleext.variadic(2,3,7)");
        var increment = parser.parseExpression("sampleext.increment()");
        var count = parser.parseExpression("sampleext.count()");
        var format = parser.parseExpression("sampleext.format(2)");
        var detail = parser.parseExpression("sampleext.detail(true).count");
        var indexed = parser.parseExpression("sampleext.rows()[0].scale");
        var mixed = parser.parseExpression("sampleext.sum(v.probe_input, 1)");
        parser.setValue("v.probe_input", 6);
        check(sum.get() == 0, "inactive invocation does not borrow a component");
        int[] reads = { 0 };
        IValue next = () -> ++reads[0];
        var ordered = ExtensionPrograms.resolve("SampleExt.Sum", List.of(next, () -> 10 * next.get()));
        var guarded = ExtensionPrograms.resolve("sampleext.apply", List.of(next));
        var living = ExtensionPrograms.resolve("sampleext.living", List.of(next));
        check(ordered.get() == 0 && reads[0] == 0, "no arguments outside an invocation");
        int text = MolangStringPool.intern("fractional-id-probe");
        var fraction = ExtensionPrograms.resolve("sampleext.sum", List.of(() -> text + .5, () -> 1));
        var nested = parser.parseExpression("SampleExt.AgePlus(sampleext.age())");
        var fail = parser.parseExpression("sampleext.fail()");
        var subject = ProviderLifecycleCheck.subject();
        var declarations = admission.host().declarations();
        var scope = new DeclarationComponentScope(new AnimatableEntity<>(subject), declarations);
        var other = new DeclarationComponentScope(new AnimatableEntity<>(ProviderLifecycleCheck.subject()), declarations);
        try {
            scope.evaluate(ProviderLifecycleCheck.event(), () -> true, () -> {
                check(sum.get() == 6, "static addition");
                check(ordered.get() == 21 && reads[0] == 2, "mixed arguments evaluated once left to right");
                check(fraction.get() == text + 1.5, "a fraction cannot name a string-pool slot");
                check(living.get() == 0 && reads[0] == 2, "subject mismatch prevents argument evaluation");
                check(RenderControllerCheck.evaluate("SampleExt.Living(sampleext.increment())") == 0 && count.get() == 0,
                    "controller guard precedes nested action");
                var actor = ProviderLifecycleCheck.subject();
                actor.ticksExisted = 23;
                MolangFrameContext.begin(actor);
                try {
                    check(nested.get() == 33, "origin call evaluates its nested argument on current actor");
                    actor.isDead = true;
                    check(ordered.get() == 0 && reads[0] == 2, "dead actor does not evaluate arguments");
                } finally {
                    MolangFrameContext.end();
                }
                check(mixed.get() == 7, "dynamic mclib argument");
                check(detail.get() == 3 && indexed.get() == 0.25, "record and list access");
                check(partial.get() == .375, "injected inputs");
                check(optional.get() == 7.5, "default parameter");
                check(tail.get() == 12, "variadic adapter");
                check(MolangStringPool.get((int) format.get()) != null, "string result");
                check(count.get() == 0 && increment.get() == 1 && count.get() == 1, "per-component storage");
                try (var ignored = MolangActionPermission.push(false)) {
                    increment.get();
                    check(guarded.get() == 0 && reads[0] == 2, "denied action cannot evaluate its argument");
                }
                check(count.get() == 1, "silent invocation blocks effects");
                check(guarded.get() == 3 && reads[0] == 3, "permission resumes after the nested frame");
                check(RenderControllerCheck.evaluate("sampleext.sum(2,6)") == 8,
                    "typed controller evaluator uses the same provider");
            });
            other.evaluate(ProviderLifecycleCheck.event(), () -> true, () -> {
                check(count.get() == 0, "isolated installation");
            });
            try {
                other.evaluate(ProviderLifecycleCheck.event(), () -> true, () -> fail.get());
                throw new AssertionError("provider error was swallowed");
            } catch (AssertionError expected) {
                check("provider execution failure".equals(expected.getMessage())
                    && DeclarationComponentScope.current() == null, "provider errors escape after cleanup");
            }
            scope.evaluate(ProviderLifecycleCheck.event(), () -> true, () -> {
                check(count.get() == 1 && increment.get() == 2, "component survives frames");
            });
        } finally {
            other.invalidate();
            scope.invalidate();
        }
        check(scope.programs == null && other.programs == null && DeclarationComponentScope.current() == null,
            "retirement releases execution and invocation context");
        System.out.println("PROVIDER_EXECUTION_RESULT pass=" + checks + " fail=0");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }
}
