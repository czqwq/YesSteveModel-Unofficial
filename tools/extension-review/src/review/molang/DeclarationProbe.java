package review.molang;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;

import com.fox.ysmu.api.molang.DeclarationLinkage;
import com.fox.ysmu.api.molang.DeclarationSchema;
import com.fox.ysmu.api.molang.DeclarationSchema.Member;
import com.fox.ysmu.api.molang.MolangContextView;
import com.fox.ysmu.client.entity.AnimatableEntity;
import com.fox.ysmu.expression.host.EntityComponent;
import com.fox.ysmu.expression.host.MolangContext;
import com.fox.ysmu.model.resource.client.ModelRenderTarget;

import software.bernie.geckolib3.core.event.predicate.AnimationEvent;

/** Verify the generated contract without creating a game world, instantiating components or invoking providers. */
public final class DeclarationProbe {

    private static int checks;

    private DeclarationProbe() {}

    public static void main(String[] args) throws Exception {
        DeclarationSchema functions = verify(DemoFunctions.class);
        check(!functions.manual() && functions.componentSubject().isEmpty(), "static declaration");
        check(functions.members().size() == 4, "function count");
        var sum = member(functions, "sum");
        check(sum.shape().equals("FIXED") && sum.minimum() == 2 && sum.maximum() == 2
            && sum.effect().equals("STABLE") && sum.descriptor().equals("(FF)F"), "fixed signature");
        var partial = member(functions, "partial");
        check(partial.injectContext() && partial.fixed().isEmpty() && partial.effect().equals("CONTEXT"),
            "subject context is outside script arity");
        var optional = member(functions, "optional");
        check(optional.shape().equals("OPTIONAL") && optional.minimum() == 1 && optional.maximum() == 2,
            "optional argument count");
        check(Float.valueOf(2.5f).equals(DeclarationSchema.literal(optional.fixed().get(1),
            optional.defaults().get(0))), "float literal");
        var variadic = member(functions, "variadic");
        check(variadic.shape().equals("VARIADIC") && variadic.minimum() == 1 && variadic.maximum() == 6
            && variadic.tail().kind().equals("FLOAT"), "bounded typed tail");

        var component = verify(DemoComponent.class);
        check(component.componentSubject().equals(Entity.class.getName()) && !component.manual(), "component owner");
        var increment = member(component, "increment");
        check(!increment.isStatic() && increment.scope().equals("ORIGIN") && increment.effect().equals("ACTION"),
            "instance call scope and effect");
        check(member(component, "count").scope().equals("ORIGIN"), "instance reader");

        var results = verify(DemoResults.class);
        check(results.manual() && results.dependencies().equals(List.of(new DeclarationSchema.Dependency("alpha", ""),
            new DeclarationSchema.Dependency("zeta", "[1,2)"))), "manual declaration, sorted dependency ranges");
        var detail = member(results, "detail");
        check(detail.mayReturnMissing() && detail.result().kind().equals("RECORD")
            && detail.result().fields().stream().map(DeclarationSchema.Field::name).toList()
                .equals(List.of("count", "scale", "label", "enabled")), "record schema");
        check(member(results, "subject").result().carrier().equals(Entity.class.getName())
            && member(results, "subject").mayReturnMissing(), "missing entity result");
        check(member(results, "boxed").mayReturnMissing(), "boxed result");
        check(results.members().stream().filter(m -> m.symbol().equals("sampleext:format")).count() == 2,
            "normalized overload group");
        var exact = member(results, "exact");
        check(Integer.valueOf(16_777_217).equals(DeclarationSchema.literal(exact.fixed().get(0),
            exact.defaults().get(0))), "integer literal preserves all bits");
        var helper = Class.forName(results.helper(), false, DemoResults.class.getClassLoader());
        var type = DemoResults.Detail.class;
        String record = detail.result().prefix();
        signature(helper, record + "Read_count", float.class, type);
        signature(helper, record + "Read_scale", float.class, type);
        signature(helper, record + "Read_label", String.class, type);
        signature(helper, record + "Read_enabled", boolean.class, type);
        signature(helper, record + "Equal", boolean.class, type, type);
        for (String name : List.of("rows", "labels")) {
            var value = member(results, name).result();
            check(value.array() && value.carrier().equals(List.class.getName()), "list shape");
            signature(helper, value.prefix() + "Read", name.equals("rows") ? type : String.class, List.class, int.class);
            signature(helper, value.prefix() + "Equal", boolean.class, List.class, List.class);
            signature(helper, value.prefix() + "Length", int.class, List.class);
            signature(helper, value.prefix() + "Zero", List.class);
        }
        byte[] encoded = functions.encode();
        reject(Arrays.copyOf(encoded, encoded.length - 1), "truncated resource");
        reject(Arrays.copyOf(encoded, encoded.length + 1), "trailing bytes");
        encoded[2] ^= 1;
        reject(encoded, "mismatched format");
        System.out.println("MOLANG_DECLARATION_RESULT pass=" + checks + " fail=0");
    }

    private static DeclarationSchema verify(Class<?> owner) throws Exception {
        String path = DeclarationSchema.RESOURCE_ROOT + owner.getName() + ".bin";
        ClassLoader loader = owner.getClassLoader();
        byte[] bytes;
        try (var input = Objects.requireNonNull(loader.getResourceAsStream(path), path)) {
            bytes = input.readAllBytes();
        }
        var schema = DeclarationSchema.decode(new ByteArrayInputStream(bytes));
        check(!schema.builtin() && schema.namespace().equals("sampleext") && schema.modId().equals("sampleext"),
            "provider namespace and ownership");
        check(schema.owner().equals(owner.getName()) && schema.helper().equals(owner.getName() + "MolangBindings"),
            "resource identity");
        Class<?> helper = Class.forName(schema.helper(), false, loader);
        check(Arrays.equals(bytes, schema.encode()), "deterministic encoding");
        check(Arrays.equals(bytes, (byte[]) helper.getMethod("schema").invoke(null)), "helper matches resource");
        for (Member member : schema.members()) {
            var subject = member.name().equals("living") ? EntityLivingBase.class : Entity.class;
            check(member.subject().equals(subject.getName()), "1.7 subject");
            MethodType descriptor = MethodType.fromMethodDescriptorString(member.descriptor(), loader);
            var original = owner.getMethod(member.javaName(), descriptor.parameterArray());
            check(original.getReturnType() == descriptor.returnType(), "original return type");
            DeclarationLinkage.verify(schema, owner, original, member, MolangContextView.class, Entity.class);
            Class<?>[] parameters = descriptor.parameterArray();
            if (member.injectContext()) parameters[0] = MolangContext.class;
            var adapter = helper.getMethod(member.adapter(), parameters);
            check(adapter.getReturnType() == descriptor.returnType()
                && Modifier.isStatic(adapter.getModifiers()) == member.isStatic(), "generated adapter");
        }
        if (!schema.componentSubject().isEmpty()) {
            DeclarationLinkage.verifyComponent(owner, helper, AnimatableEntity.class, EntityComponent.class, Entity.class);
            helper.getDeclaredMethod("setRenderTarget", ModelRenderTarget.class);
            helper.getDeclaredMethod("tick", int.class, int.class);
            helper.getDeclaredMethod("update", float.class, float.class, float.class);
            helper.getDeclaredMethod("beginEval", AnimationEvent.class);
            helper.getDeclaredMethod("endEval");
            check(helper.getDeclaredMethod("provider").getReturnType() == owner, "all lifecycle hooks forwarded");
        }
        return schema;
    }

    private static Member member(DeclarationSchema schema, String name) {
        return schema.members().stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow();
    }

    private static void signature(Class<?> helper, String name, Class<?> result, Class<?>... arguments) throws Exception {
        var method = helper.getMethod(name, arguments);
        check(Modifier.isStatic(method.getModifiers()) && method.getReturnType() == result, "helper " + name);
    }

    private static void reject(byte[] data, String reason) {
        try {
            DeclarationSchema.decode(new ByteArrayInputStream(data));
            throw new AssertionError(reason);
        } catch (IOException expected) {
            checks++;
        }
    }

    private static void check(boolean passed, String reason) {
        if (!passed) throw new AssertionError(reason);
        checks++;
    }
}
