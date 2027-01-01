package com.fox.ysmu.expression.host;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.api.molang.DeclarationSchema;
import com.fox.ysmu.api.molang.DeclarationSchema.Member;
import com.fox.ysmu.api.molang.DeclarationSchema.Value;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.entity.AnimatableEntity;
import com.fox.ysmu.client.renderer.ModelQueryCheck;
import com.fox.ysmu.expression.host.ComponentLifecycleException.Phase;
import com.fox.ysmu.expression.host.SubjectSample.Control;
import com.fox.ysmu.expression.host.builtin.ControllerPredicateBuiltins;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.resource.client.ModelRenderTarget;

import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.core.manager.AnimationData;
import software.bernie.geckolib3.core.molang.MolangStringPool;
import software.bernie.geckolib3.core.processor.AnimationProcessor;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.model.provider.data.EntityModelData;

/** Detached hooks exercise owner lifetime and cleanup. The extension review tests the actual generated adapters. */
public final class ProviderLifecycleCheck {

    private static final List<String> calls = new ArrayList<>();
    private static boolean failBegin;
    private static boolean failEnd;
    private static int passed;

    public static Entity subject() {
        var subject = new ProbeEntity();
        subject.prevPosX = 10;
        subject.prevPosY = 4;
        subject.prevPosZ = 1;
        subject.setPosition(18, 12, 9);
        subject.ticksExisted = 10;
        return subject;
    }

    public static AnimationEvent<?> event() {
        var data = new EntityModelData();
        data.netHeadYaw = 16;
        data.headPitch = -7;
        var event = new AnimationEvent<>(null, 0, 0, 0.375f, false, List.of(data));
        event.animationTick = 10.375;
        return event;
    }

    public static final class ProbeEntity extends Entity implements SubjectSampleAccess {
        private SubjectSample sample = SubjectSample.MISSING;
        ProbeEntity() { super(null); }
        protected void entityInit() {}
        protected void readEntityFromNBT(NBTTagCompound tag) {}
        protected void writeEntityToNBT(NBTTagCompound tag) {}
        public SubjectSample ysm$subjectSample() { return sample; }
        public void ysm$subjectSample(SubjectSample value) { sample = value; }
    }

    private static final class LadderEntity extends EntityLivingBase {
        LadderEntity() { super(null); }
        public ItemStack getHeldItem() { return null; }
        public ItemStack getEquipmentInSlot(int slot) { return null; }
        public void setCurrentItemOrArmor(int slot, ItemStack stack) {}
        public ItemStack[] getLastActiveItems() { return new ItemStack[5]; }
        public boolean isOnLadder() { return true; }
    }

    public static final class First {}
    public static final class Second {}

    public abstract static class Hooks implements EntityComponent<Entity> {
        final String name;
        Hooks(String name) { this.name = name; }
        public void setRenderTarget(ModelRenderTarget target) { calls.add(name + ".target"); }
        public void beginEval(AnimationEvent<?> event) {
            calls.add(name + ".begin");
            if (failBegin && name.equals("b")) throw new IllegalStateException("before borrow");
        }
        public void tick(int before, int now) { calls.add(name + ".tick:" + before + "/" + now); }
        public void update(float before, float now, float partial) { calls.add(name + ".update:" + before + "/" + now); }
        public void endEval() {
            calls.add(name + ".end");
            if (failEnd) throw new IllegalStateException("after borrow");
        }
    }

    public static final class FirstMolangBindings extends Hooks {
        private final First instance = new First();
        public FirstMolangBindings(AnimatableEntity<Entity> owner) { super("a"); }
        public First provider() { return instance; }
    }

    public static final class SecondMolangBindings extends Hooks {
        private final Second instance = new Second();
        public SecondMolangBindings(AnimatableEntity<Entity> owner) { super("b"); }
        public Second provider() { return instance; }
    }

    private static LinkedDeclaration declaration(Class<?> type, Class<?> helper) {
        String subject = Entity.class.getName();
        var result = new Value("FLOAT", "float", "", null, List.of());
        var member = new Member("review", "read", "read", "()F", "m0", subject, false, false, "CONTEXT",
            "ORIGIN", 0, 0, List.of(), List.of(), null, result, false);
        var schema = new DeclarationSchema(type.getName(), helper.getName(), "review", "review", false, false,
            subject, List.of(), List.of(member));
        return new LinkedDeclaration(schema, "review", type, helper, type.getClassLoader(), List.of());
    }

    private static ModelRenderTarget target(AnimationStore store, String skin) {
        return new ModelRenderTarget(ModelId.parse("review/probe"), "review/probe", store, null,
            new ResourceLocation("ysmu", skin));
    }

    public static void main(String[] args) {
        var declarations = List.of(declaration(First.class, FirstMolangBindings.class),
            declaration(Second.class, SecondMolangBindings.class));
        var host = ExpressionHost.createFrozen(HostAvailability.none(), ExpressionPolicy.COMPILATION,
            declarations, declarations);
        var subject = subject();
        var publication = (SubjectSampleAccess) subject;
        var event = event();
        var manager = new AnimationData();
        manager.bindPlayerSession(new ResourceLocation("ysmu", "probe/main"));
        var owner = manager.declarationOwner(subject, false, false);
        var store = AnimationStore.eager(Map.of());
        var first = target(store, "one");
        check(DeclarationComponentScope.current() == null, "outside owner window");
        var processor = new AnimationProcessor<>(null);
        var bone = new GeoBone();
        bone.name = "probe";
        processor.registerModelRenderer(bone);
        int pooled = MolangStringPool.intern("probe");
        check(owner.getBone(pooled) == null && !owner.resolveAnimation("missing").cacheable(), "before installation");
        owner.evaluate(host, first, event, true, processor, () -> {
            check(owner.getBone(pooled) == bone && owner.animationResolutionSource() == store.view(), "bound queries");
            check(owner.resolveAnimation("missing").cacheable(), "stable absence on bound store");
            var scope = DeclarationComponentScope.current();
            check(scope.owner() == owner && scope.subject() == subject && scope.event() == event, "borrowed inputs");
            check(owner.exactComponent(First.class).isPresent()
                && owner.exactComponent(Hooks.class).isEmpty(), "exact component only");
            var sample = scope.captureSubjectSample();
            check(scope.captureSubjectSample() == sample, "sample reused within the same invocation");
            check(sample.position(0) == 13 && sample.position(1) == 7 && sample.position(2) == 4, "interpolation");
            check(sample.headYaw() == 16 && sample.headPitch() == -7, "head angles");
            check(sample.sampleSpan() == 0 && sample.positionDelta(0) == 0, "zero-span initialization");
            check(publication.ysm$subjectSample() == SubjectSample.MISSING, "no partial world publication");
            var origin = new MolangContext<>(subject, sample, null, host.executionLimits());
            check(MolangContext.derive(origin, subject).subjectSample() == SubjectSample.MISSING,
                "arrow to self cannot see the current draft");
        });
        check(calls.equals(List.of("a.target", "b.target", "a.begin", "b.begin",
            "a.tick:10/10", "b.tick:10/10", "a.update:10.375/10.375", "b.update:10.375/10.375",
            "b.end", "a.end")), "first round lifecycle " + calls);
        check(owner.getBone(pooled) == null, "released processor");
        ModelQueryCheck.eventAndReplacement();
        var provider = owner.exactComponent(First.class).orElseThrow();
        check(DeclarationComponentScope.current() == null, "successful cleanup");
        var published = publication.ysm$subjectSample();
        check(published.position(0) == 13, "world sample committed after cleanup");
        calls.clear();
        event.setRenderContext(RenderContext.inventoryPass());
        owner.evaluate(host, first, event, false, () -> {});
        check(calls.equals(List.of("a.begin", "b.begin", "b.end", "a.end")), "inventory observation");
        check(publication.ysm$subjectSample() == published, "inventory cannot publish");
        calls.clear();
        event.setRenderContext(RenderContext.NONE);
        event.animationTick += 2;
        subject.ticksExisted += 2;
        subject.prevPosZ += 2;
        subject.posZ += 2;
        subject.prevPosY += 1;
        subject.posY += 1;
        var changed = target(store, "two");
        owner.evaluate(host, changed, event, true, () -> {
            var scope = DeclarationComponentScope.current();
            var sample = scope.captureSubjectSample();
            check(sample.positionDelta(2) == 2 && sample.positionDelta(1) == 1, "motion sample");
            check(sample.trackedGroundSpeed() == 20 && sample.verticalSpeed() == 10, "sample speed");
            check(sample.inputVertical() == 1 && sample.inputHorizontal() == 0, "relative input");
            check(scope.renderTickDelta() == 2 && sample.sampleSpan() == 2, "true animation span");
            var origin = new MolangContext<>(subject, sample, null, host.executionLimits());
            check(MolangContext.derive(origin, subject).subjectSample() == published,
                "arrow to self reads the last completed sample");
        });
        check(owner.exactComponent(First.class).orElseThrow() == provider, "texture rebind preserves provider");
        check(calls.contains("a.target") && calls.contains("a.tick:10/12")
            && calls.contains("a.update:10.375/12.375"), "actual intervals");
        check(owner.getTextureLocation().equals(changed.textureId()), "rebound texture");
        check(owner.hasInstallation() && owner.getModelRenderTarget() == changed
            && owner.getModelHash().equals(changed.modelHash()) && owner.getModelId().equals("review/probe"),
            "owner exposes installed target");
        var next = AnimationStore.eager(Map.of());
        owner.evaluate(host, target(next, "two"), event, true, () -> {});
        check(owner.exactComponent(First.class).orElseThrow() != provider, "new store replaces components");
        manager.dispose();
        check(owner.exactComponent(First.class).isEmpty(), "animation disposal retires components");
        check(publication.ysm$subjectSample() == SubjectSample.MISSING, "retired owner clears sample");
        check(!store.isClosed() && !next.isClosed(), "component owner only borrows stores");
        store.close();
        next.close();
        checkFailures(declarations);
        var ladder = new LadderEntity();
        ladder.prevPosY = 2;
        ladder.posY = 2.001;
        check(ControllerPredicateBuiltins.classify(ladder, false, 1) == Control.LADDER_UP, "slow ladder ascent");
        ladder.posY = 2;
        check(ControllerPredicateBuiltins.classify(ladder, false, 0) == Control.LADDER_STILLNESS, "still on ladder");
        ladder.posY = 1.999;
        check(ControllerPredicateBuiltins.classify(ladder, false, 1) == Control.LADDER_DOWN, "slow ladder descent");
        check(ControllerPredicateBuiltins.classify(ladder, true, 1) == Control.NONE, "preview has no main state");
        System.out.println("PROVIDER_LIFECYCLE_RESULT pass=" + passed + " fail=0");
    }

    private static void checkFailures(List<LinkedDeclaration> declarations) {
        var outer = new DeclarationComponentScope(new AnimatableEntity<>(subject()), declarations);
        var inner = new DeclarationComponentScope(new AnimatableEntity<>(subject()), declarations);
        var event = event();
        check(outer.exact(First.class).orElseThrow() != inner.exact(First.class).orElseThrow(), "owner isolation");
        outer.evaluate(event, () -> true, () -> {
            inner.evaluate(event, () -> true, () -> check(DeclarationComponentScope.current() == inner, "nested scope"));
            check(DeclarationComponentScope.current() == outer, "restored outer scope");
        });
        calls.clear();
        failBegin = true;
        try {
            outer.evaluate(event, () -> true, () -> { throw new AssertionError("body entered after failed begin"); });
            throw new AssertionError("begin failure ignored");
        } catch (ComponentLifecycleException expected) {
            check(expected.phase() == Phase.BEGIN_EVAL && expected.declaration() == Second.class, "begin attribution");
            check(calls.equals(List.of("a.begin", "b.begin", "a.end")), "only released successful borrows");
        } finally {
            failBegin = false;
        }
        calls.clear();
        failEnd = true;
        try {
            outer.evaluate(event, () -> true, () -> { throw new IllegalArgumentException("body"); });
            throw new AssertionError("body failure ignored");
        } catch (IllegalArgumentException expected) {
            check(expected.getSuppressed().length == 2, "cleanup failures suppressed");
            check(calls.equals(List.of("a.begin", "b.begin", "b.end", "a.end")), "cleanup order");
        } finally {
            failEnd = false;
        }
        calls.clear();
        try {
            outer.evaluate(event, () -> true, () -> {
                outer.invalidate();
                check(DeclarationComponentScope.current() == null, "revoked directory");
            });
            throw new AssertionError("cancellation ignored");
        } catch (CancellationException expected) {
            check(calls.equals(List.of("a.begin", "b.begin", "b.end", "a.end")), "cancelled cleanup");
        }
        check(outer.exact(First.class).isEmpty() && outer.event() == null, "borrow ended on cancellation");
        check(DeclarationComponentScope.current() == null, "no leaked thread owner");
        inner.invalidate();
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
    }
}
