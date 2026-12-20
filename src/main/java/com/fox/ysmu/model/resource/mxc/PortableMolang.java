package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

import com.fox.ysmu.api.molang.MolangNames;
import com.fox.ysmu.client.animation.molang.MolangEventCatalog;
import com.fox.ysmu.expression.frontend.MolangFrontend;
import com.fox.ysmu.expression.frontend.MolangFrontendException;
import com.fox.ysmu.model.resource.mxc.PhysicsWire.ProgramProto;

import dev.semaweave.program.PortableProgramCodec;
import dev.semaweave.program.PortableProgramCodecs;
import dev.semaweave.program.ProgramNode;
import dev.semaweave.program.ProgramStructuralException;

/**
 * EncodedProgramMapper.java:28-50 and ModelProgramInventory.java:155-165,758-820. Decode the engine-owned V1
 * payload once and collect references from its actual syntax. Only the 1.7 interpreter needs a textual projection.
 */
public final class PortableMolang {

    private static final PortableProgramCodec CODEC = PortableProgramCodecs.v1();
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z_][a-z0-9_]{0,127}");
    private static final Pattern QUALIFIED = Pattern.compile("[a-z_][a-z0-9_.-]*:[a-z_][a-z0-9_]*");
    private static final String[] BINARY = { "", "&&", "||", "<", "<=", ">", ">=", "==", "!=", "+", "-", "*", "/" };
    private static final String[] MATH = { "", "abs", "clamp", "cos", "exp", "floor", "lerp", "max", "min_angle", "min",
        "mod", "pow", "round", "sin", "sqrt" };

    @Nullable
    private final Collection<String> fields;
    @Nullable
    private final String event;

    private PortableMolang(@Nullable Collection<String> fields, @Nullable String event) {
        this.fields = fields;
        this.event = event;
    }

    /**
     * AnimationBuilder.java:101-127 and LegacyFormalModelMapper.java:157-186 both lower individual curve
     * components through the recovering frontend. Reuse its statement boundaries and the MXC projection
     * when the 1.7 parser cannot directly bind an authored sample. Successful samples bypass this path.
     */
    public static String animationSample(String source, Consumer<MolangFrontend.SourceFailure> diagnostics)
        throws MolangFrontendException, IOException {
        var result = new MolangFrontend(CODEC).compileModelSource(
            source,
            MolangFrontend.SourceMode.EXPRESSION,
            new MolangFrontend.SourceLocation("animation/sample"),
            diagnostics);
        var program = result.program();
        return new PortableMolang(null, null).project(
            program.formatId(),
            program.payload()
                .toByteArray());
    }

    static String source(MixelMessage envelope) throws IOException {
        return source(envelope, null);
    }

    static String source(MixelMessage envelope, @Nullable Collection<String> fields) throws IOException {
        return source(ProgramProto.read(envelope), fields);
    }

    static String source(ProgramProto program, @Nullable Collection<String> fields) throws IOException {
        return new PortableMolang(fields, null).read(program, fields == null);
    }

    static String function(MixelMessage envelope, @Nullable Collection<String> fields, String name) throws IOException {
        // ModelProgramInventory.java:450-492. An unknown event with no callable part is structurally checked
        // but supplies no candidate. Named functions still contribute when their event suffix is rejected.
        int at = name.indexOf('@');
        String event = at < 0 ? null : MolangEventCatalog.declaredSuffix(name.substring(at + 1));
        boolean participates = at != 0 || event != null;
        return new PortableMolang(participates ? fields : null, event)
            .read(ProgramProto.read(envelope), fields == null);
    }

    private String read(ProgramProto program, boolean legacy) throws IOException {
        if (legacy && program.format() == 0 && program.hasSource() && !program.hasBytecode()) return program.source();
        if (!program.hasBytecode() || program.bytecode().length == 0 || program.hasSource())
            throw new IOException("Missing portable program bytecode");
        return project(program.format(), program.bytecode());
    }

    private String project(int format, byte[] payload) throws IOException {
        try {
            var syntax = CODEC.decode(format, payload);
            var roots = syntax.roots();
            return roots.size() == 1 ? node(roots.get(0)) : join(roots, ";") + ";";
        } catch (ProgramStructuralException | IllegalArgumentException invalid) {
            throw new IOException("Invalid portable program: " + invalid.getMessage(), invalid);
        }
    }

    private String join(List<ProgramNode> children, String separator) throws IOException {
        var projected = new ArrayList<String>(children.size());
        for (var child : children) projected.add(node(child));
        return String.join(separator, projected);
    }

    private String node(ProgramNode node) throws IOException {
        if (node instanceof ProgramNode.F32 number) {
            if (!Float.isFinite(number.value())) throw new IOException("Non-finite program literal");
            // The port's interpreter does not tokenize scientific notation as a numeric literal.
            return new BigDecimal(Float.toString(number.value())).toPlainString();
        }
        if (node instanceof ProgramNode.Bool value) return value.value() ? "1" : "0";
        if (node instanceof ProgramNode.StringLiteral text) return "'" + text.value()
            .replace("\\", "\\\\")
            .replace("'", "\\'") + "'";
        if (node instanceof ProgramNode.Unset) return "null";
        if (node instanceof ProgramNode.Symbol value) {
            if ("sync".equals(event) && isArgs(value))
                throw new IOException("Event args list view cannot escape indexed access");
            String name = symbol(value.ref());
            if (value.accessForm() == ProgramNode.AccessForm.READ) return name;
            return name + "(" + join(value.arguments(), ",") + ")";
        }
        if (node instanceof ProgramNode.Member value)
            return node(value.target()) + "." + checkedIdentifier(value.member());
        if (node instanceof ProgramNode.Index value) {
            // ModelProgramInventory.java:594-609. The local script runtime exposes args as an indexed view.
            String target = isArgs(value.target()) ? "args" : node(value.target());
            return target + "[" + node(value.index()) + "]";
        }
        if (node instanceof ProgramNode.Unary value) {
            String operator = switch (value.operator()) {
                case LOGICAL_NOT -> "!";
                case NEGATE -> "-";
                case POSITIVE -> "+";
            };
            return operator + "(" + node(value.operand()) + ")";
        }
        if (node instanceof ProgramNode.Binary value) return "(" + node(value.left())
            + BINARY[value.operator()
                .numericId()]
            + node(value.right())
            + ")";
        if (node instanceof ProgramNode.Math value) return "math." + MATH[value.operator()
            .numericId()] + "(" + join(value.arguments(), ",") + ")";
        if (node instanceof ProgramNode.Coalesce value)
            return "(" + node(value.left()) + "??" + node(value.right()) + ")";
        if (node instanceof ProgramNode.Conditional value)
            return "(" + node(value.condition()) + "?" + node(value.ifTrue()) + ":" + node(value.ifFalse()) + ")";
        if (node instanceof ProgramNode.Assignment value) {
            // ModelProgramInventory.java:641-646,684-690. Only the local args binding and its indexed view
            // are immutable here. An unrelated component named args has no such restriction.
            if (event != null && (isArgs(value.target())
                || value.target() instanceof ProgramNode.Index index && isArgs(index.target())))
                throw new IOException("Event args view is immutable");
            return "(" + node(value.target()) + "=" + node(value.value()) + ")";
        }
        if (node instanceof ProgramNode.Block value) return "{" + join(value.children(), ";") + ";}";
        if (node instanceof ProgramNode.Control value) {
            return switch (value.operator()) {
                case RETURN -> value.value()
                    .isPresent()
                        ? "return " + node(
                            value.value()
                                .get())
                        : "return";
                case BREAK -> "break";
                case CONTINUE -> "continue";
            };
        }
        if (node instanceof ProgramNode.Loop value)
            return "loop(" + node(value.count()) + "," + node(value.body()) + ")";
        if (node instanceof ProgramNode.ForEach value)
            return "for_each(" + symbol(value.local()) + "," + node(value.iterable()) + "," + node(value.body()) + ")";
        if (node instanceof ProgramNode.WithContext value)
            return "(" + node(value.subject()) + "->" + node(value.body()) + ")";
        throw new IOException("Unknown portable program node");
    }

    private static boolean isArgs(ProgramNode node) {
        return node instanceof ProgramNode.Symbol symbol && symbol.ref()
            .domain() == ProgramNode.SymbolDomain.LOCAL
            && symbol.ref()
                .name()
                .equals("args")
            && symbol.accessForm() == ProgramNode.AccessForm.READ;
    }

    private String symbol(ProgramNode.SymbolRef ref) throws IOException {
        String name = ref.name();
        if (ref.domain() == ProgramNode.SymbolDomain.INSTANCE) {
            if (MolangNames.isReservedRoamingSlot(name)) {
                String member = MolangNames.roamingMember(name);
                if (fields != null) fields.add(member);
                return "v.roaming." + member;
            }
            return "v." + checkedIdentifier(name);
        }
        if (ref.domain() == ProgramNode.SymbolDomain.LOCAL)
            return "_this".equals(name) ? "this" : "args".equals(name) ? "args" : "t." + checkedIdentifier(name);
        // MolangNames.java:37-54 uses ysm.user-function: and ysm.borrowed-user-function: internally.
        if (!QUALIFIED.matcher(name)
            .matches()) throw new IOException("Invalid namespaced symbol");
        int colon = name.indexOf(':');
        if (ref.domain() == ProgramNode.SymbolDomain.USER_FUNCTION) return "fn." + name.substring(colon + 1);
        if (name.startsWith("global:")) return name.substring(7);
        if (name.startsWith("ysm.context:")) return "context." + name.substring(12);
        return name.replace(':', '.');
    }

    private static String checkedIdentifier(String text) throws IOException {
        if (!IDENTIFIER.matcher(text)
            .matches()) throw new IOException("Invalid program identifier");
        return text;
    }
}
