package com.fox.ysmu.expression.host;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import net.minecraft.entity.Entity;

import com.eliotlash.mclib.math.Constant;
import com.eliotlash.mclib.math.Group;
import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.Negative;
import com.eliotlash.mclib.math.Operator;
import com.eliotlash.mclib.math.Ternary;
import com.fox.ysmu.api.molang.DeclarationSchema;
import com.fox.ysmu.api.molang.MolangInputs;
import com.fox.ysmu.client.animation.molang.MolangContextHandles;
import com.fox.ysmu.client.animation.molang.MolangFrameContext;
import com.fox.ysmu.expression.frontend.MolangFrontend;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceLocation;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceMode;
import com.fox.ysmu.expression.frontend.MolangFrontendException;

import dev.semaweave.BuiltinType;
import dev.semaweave.EntryPermissions;
import dev.semaweave.EntryResult;
import dev.semaweave.LocalName;
import dev.semaweave.ProgramKey;
import dev.semaweave.ProgramShape;
import dev.semaweave.RequiredParameter;
import dev.semaweave.RoamingRole;
import dev.semaweave.SymbolKey;
import dev.semaweave.TopLevelEntrySignature;
import dev.semaweave.UnionType;
import dev.semaweave.ValueType;
import dev.semaweave.compilation.CompilerOptions;
import dev.semaweave.compilation.DiagnosticLocation;
import dev.semaweave.interpreter.InterpretedValue;
import dev.semaweave.interpreter.InterpreterDiagnostics;
import dev.semaweave.interpreter.InterpreterEnvironment;
import dev.semaweave.interpreter.InterpreterFunctions;
import dev.semaweave.interpreter.InterpreterInstance;
import dev.semaweave.interpreter.InterpreterProgram;
import dev.semaweave.interpreter.InterpreterSource;
import dev.semaweave.program.EncodedProgram;
import dev.semaweave.program.PortableProgramCodecs;
import dev.semaweave.program.PortablePrograms;
import dev.semaweave.program.ProgramNode;
import dev.semaweave.program.ProgramStructuralException;
import dev.semaweave.program.ReadOnlyBytes;
import software.bernie.geckolib3.core.molang.MolangActionPermission;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.core.molang.MolangStringPool;

/**
 * InterpretedExpressionPrograms.java:65-82,216-246,263-307 and EntityExpressionRuntime.java:1514-1533.
 * The 1.7 engine already evaluates call arguments. Pass them as typed local parameters to an engine-owned
 * invocation, so that defaults, variadic tails, overloads, component binding and effect guards have one owner.
 */
public final class ExtensionPrograms implements AutoCloseable {

    /** Avoid parsing assignments twice when the frozen registry has no extension declarations. */
    public static final MolangParser.ExtensionResolver RESOLVER = new MolangParser.ExtensionResolver() {

        @Override
        public boolean isActive() {
            var host = MolangExtensionLoader.host();
            return host != null && !host.declarations()
                .isEmpty();
        }

        @Override
        public IValue resolve(String expression) {
            return resolveExpression(expression);
        }
    };

    private record Call(String symbol, List<ValueType> arguments, EncodedProgram source) {}

    private final InterpreterEnvironment<MolangContext> environment;
    private final InterpreterInstance<MolangContext> instance;
    private final Map<Call, InterpreterProgram> programs = new HashMap<>();

    private ExtensionPrograms(ExpressionHost host, DeclarationComponentScope scope) {
        var binding = host.linkInterpreterBinding(
            host.expressionBinding(
                scope.subject()
                    .getClass()));
        environment = new InterpreterEnvironment<>(
            host.registry(),
            binding.bindingPlan(),
            CompilerOptions.DEFAULT,
            host.compilationPolicy()
                .numericPolicy()
                .nonFinite(),
            binding.interpreterBindings(),
            new InterpreterFunctions() {

                @Override
                public Reference bind(ProgramKey caller, SymbolKey name, int argumentCount) {
                    // Pack functions are resolved by PackUserFunctions before this adapter is entered.
                    return new Missing();
                }

                @Override
                public Result acquire(Known reference) {
                    throw new IllegalStateException("No user function was bound");
                }
            });
        try {
            instance = environment.newInstance(
                scope.providers(host, binding.bindingPlan()),
                environment.newRoamingState(RoamingRole.PRODUCER),
                InterpreterDiagnostics.NONE);
        } catch (RuntimeException | Error failure) {
            environment.close();
            throw failure;
        }
    }

    public static boolean contains(String name) {
        var host = MolangExtensionLoader.host();
        return host != null && name != null && host.extension(name) != null;
    }

    /**
     * mclib and the controller compiler evaluate arguments outside the portable program. Mirror the
     * per-call guards in molang-declarations.md:16-23 before those eager arguments can run.
     */
    public static boolean skipArguments(String name) {
        var host = MolangExtensionLoader.host();
        if (host == null || host.declarations()
            .isEmpty()) return false;
        var member = host.extension(name);
        return member != null && denied(member);
    }

    private static boolean denied(LinkedDeclaration.Member member) {
        if (member.schema()
            .effect()
            .equals("ACTION") && !MolangActionPermission.isAllowed()) return true;
        var scope = DeclarationComponentScope.current();
        if (scope == null) return true;
        Entity origin = scope.subject();
        Entity actor = MolangFrameContext.getFrameEntity();
        if (actor != null && actor != origin && !MolangContext.canDerive(origin, actor)) return true;
        return !member.subject()
            .isInstance(
                actor != null && member.schema()
                    .scope()
                    .equals("SUBJECT") ? actor : origin);
    }

    /** Delay mclib's numeric projection until an untyped consumer actually requests it. */
    public interface TypedExpression extends IValue {

        InterpretedValue evaluateTyped();

        @Override
        default double get() {
            return project(evaluateTyped());
        }
    }

    /** Preserve upstream STRING/F32 overload selection through transparent groups and the chosen branch. */
    public static IValue selected(IValue value) {
        while (true) {
            if (value instanceof Group group) value = group.expression();
            else if (value instanceof Ternary ternary) value = ternary.selected();
            else return value;
        }
    }

    public static InterpretedValue argument(IValue expression) {
        var value = selected(expression);
        if (value instanceof MolangStringPool.Literal literal) return InterpretedValue.ofString(literal.text);
        if (value instanceof TypedExpression typed) {
            var result = typed.evaluateTyped();
            if (result != null && !result.isMissing()
                && (result.type() == BuiltinType.STRING || result.type() == BuiltinType.F32)) return result;
            return InterpretedValue.ofFloat((float) project(result));
        }
        double number = value.get();
        // Scalar-only variables and legacy query functions may still carry pooled handles.
        if (!(value instanceof Constant || value instanceof Operator || value instanceof Negative)
            && number == (int) number) {
            String text = MolangStringPool.get((int) number);
            if (text != null) return InterpretedValue.ofString(text);
        }
        return InterpretedValue.ofFloat((float) number);
    }

    public static IValue resolve(String name, List<IValue> arguments) {
        var host = MolangExtensionLoader.host();
        var member = host == null || name == null ? null : host.extension(name);
        if (member == null) return null;
        var values = arguments.toArray(new IValue[0]);
        return (TypedExpression) () -> {
            if (denied(member)) return null;
            var args = new ArrayList<InterpretedValue>(values.length);
            for (var value : values) args.add(argument(value));
            return evaluateTyped(name, args, null);
        };
    }

    /**
     * Keep record and list values in Semaweave until their final scalar projection. Mixed expressions with
     * existing game queries and variables continue through the dynamic argument adapter above.
     */
    public static IValue resolveExpression(String expression) {
        var host = MolangExtensionLoader.host();
        if (host == null || host.declarations()
            .isEmpty()) return null;
        int open = expression.indexOf('(');
        if (open <= 0) return null;
        String name = expression.substring(0, open)
            .trim();
        if (host.extension(name) == null) return null;
        try {
            var result = new MolangFrontend().compile(expression, SourceMode.EXPRESSION, new SourceLocation(name));
            for (var ref : result.referencedSymbols()) {
                if (ref.domain() != ProgramNode.SymbolDomain.EXTERNAL || host.extension(
                    ref.name()
                        .replace(':', '.'))
                    == null) return null;
            }
            return (TypedExpression) () -> evaluateTyped(name, List.of(), result.program());
        } catch (MolangFrontendException invalid) {
            return null;
        }
    }

    public static double evaluate(String name, List<InterpretedValue> args) {
        return project(evaluateTyped(name, args, null));
    }

    private static double project(InterpretedValue result) {
        if (result == null || result.isMissing()) return 0;
        // The interpreter has already selected the builtin type. Read its scalar carrier without
        // invoking an additional (potentially throwing) conversion on user-defined values.
        Object carrier = result.carrier();
        if (result.type() == BuiltinType.F32 && carrier instanceof Float number) return number;
        if (result.type() == BuiltinType.BOOL) return Boolean.TRUE.equals(carrier) ? 1 : 0;
        if (result.type() == BuiltinType.STRING && carrier instanceof String text) return MolangStringPool.intern(text);
        if (carrier instanceof Entity entity) return MolangContextHandles.publish(entity);
        return 0;
    }

    private static InterpretedValue evaluateTyped(String name, List<InterpretedValue> args, EncodedProgram source) {
        var scope = DeclarationComponentScope.current();
        var host = MolangExtensionLoader.host();
        if (scope == null || host == null) return null;
        var member = host.extension(name);
        if (member == null) return null;
        try {
            if (scope.programs == null) scope.programs = new ExtensionPrograms(host, scope);
            return scope.programs.invoke(host, scope, member.schema(), args, source);
        } catch (Error fatal) {
            // EntityExpressionRuntime.java:1486-1489 propagates execution errors before ordinary failure handling.
            throw fatal;
        } catch (ComponentLifecycleException | CancellationException | MolangExtensionExecutionFailure failure) {
            throw failure;
        } catch (Throwable failure) {
            var target = scope.renderTarget();
            throw new MolangExtensionExecutionFailure(
                name,
                target == null ? null : target.modelId(),
                target == null ? null : target.modelHash(),
                target == null ? -1L : target.registrationEpoch(),
                target == null ? null : target.modelPath(),
                failure);
        }
    }

    private InterpretedValue invoke(ExpressionHost host, DeclarationComponentScope scope,
        DeclarationSchema.Member member, List<InterpretedValue> args, EncodedProgram source) throws Throwable {
        var call = new Call(
            member.symbol(),
            args.stream()
                .map(InterpretedValue::type)
                .toList(),
            source);
        var program = programs.get(call);
        if (program == null) {
            program = source == null ? prepare(call, member) : prepareExpression(source, member);
            programs.put(call, program);
        }
        var event = scope.event();
        var controller = event.getController();
        var inputs = new MolangInputs(
            event.getPartialTick(),
            scope.renderTickDelta(),
            controller == null ? null : controller.controllerInput(),
            controller == null ? null : controller.animationInput());
        var origin = new MolangContext<>(scope.subject(), scope.captureSubjectSample(), inputs, host.executionLimits());
        var rootBinding = environment.bindSubject(scope.subject());
        origin.bindOrigin(rootBinding);
        Entity actor = MolangFrameContext.getFrameEntity();
        // The plan chooses ROOT/CURRENT per invocation. Nested arguments still see the current subject
        // when the first call uses ROOT (upstream molang-runtime.md:89-93).
        if (actor != null && actor != scope.subject()) {
            var child = MolangContext.derive(origin, actor);
            if (child == null) return null;
            return instance.execute(program, child, environment.bindSubject(actor), origin, args);
        }
        return instance.execute(program, origin, rootBinding, origin, args);
    }

    private InterpreterProgram prepareExpression(EncodedProgram source, DeclarationSchema.Member member)
        throws ProgramStructuralException {
        // ProgramRole.java:58-64,117-119. A completed expression crosses the host boundary as one scalar value.
        boolean command = member.result()
            .kind()
            .equals("VOID");
        var type = new UnionType(
            List.of(BuiltinType.UNSET, BuiltinType.BOOL, BuiltinType.F32, BuiltinType.STRING, ExpressionHost.ENTITY));
        EntryResult result = command ? new EntryResult.Void() : new EntryResult.Value(type);
        var signature = new TopLevelEntrySignature(
            command ? ProgramShape.VOID : ProgramShape.VALUE,
            result,
            List.of(),
            List.of());
        return environment.prepare(
            new InterpreterSource(
                new ProgramKey(source.payload()),
                source,
                signature,
                new DiagnosticLocation(member.symbol()),
                EntryPermissions.ACTION,
                Map.of()));
    }

    private InterpreterProgram prepare(Call call, DeclarationSchema.Member member) throws ProgramStructuralException {
        var parameters = new ArrayList<RequiredParameter>();
        var arguments = new ArrayList<ProgramNode>();
        StringBuilder key = new StringBuilder(call.symbol());
        for (int i = 0; i < call.arguments()
            .size(); i++) {
            var type = call.arguments()
                .get(i);
            String name = "arg" + i;
            key.append('/')
                .append(type.stableId());
            parameters.add(new RequiredParameter(new LocalName(name), type));
            arguments.add(
                new ProgramNode.Symbol(
                    new ProgramNode.SymbolRef(ProgramNode.SymbolDomain.LOCAL, name),
                    ProgramNode.AccessForm.READ,
                    List.of()));
        }
        var invoke = new ProgramNode.Symbol(
            new ProgramNode.SymbolRef(ProgramNode.SymbolDomain.EXTERNAL, call.symbol()),
            ProgramNode.AccessForm.INVOKE,
            arguments);
        var encoded = PortableProgramCodecs.v1()
            .encode(PortablePrograms.ofRoots(List.of(invoke)));
        var type = LinkedDeclaration.type(member.result());
        var shape = type == BuiltinType.UNSET ? ProgramShape.VOID
            : type == BuiltinType.F32 ? ProgramShape.F32
                : type == BuiltinType.BOOL ? ProgramShape.BOOLEAN : ProgramShape.VALUE;
        EntryResult result = shape == ProgramShape.VOID ? new EntryResult.Void() : new EntryResult.Value(type);
        var signature = new TopLevelEntrySignature(shape, result, parameters, List.of());
        var identity = new ProgramKey(
            ReadOnlyBytes.copyOf(
                key.toString()
                    .getBytes(StandardCharsets.UTF_8)));
        return environment.prepare(
            new InterpreterSource(
                identity,
                encoded,
                signature,
                new DiagnosticLocation(call.symbol()),
                EntryPermissions.ACTION,
                Map.of()));
    }

    static void retire(DeclarationComponentScope scope) {
        var previous = scope.programs;
        scope.programs = null;
        if (previous != null) previous.close();
    }

    @Override
    public void close() {
        try {
            instance.close();
        } finally {
            programs.clear();
            environment.close();
        }
    }
}
