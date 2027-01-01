package com.fox.ysmu.expression.host;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

import net.minecraft.entity.Entity;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.client.entity.AnimatableEntity;
import com.fox.ysmu.expression.host.builtin.PositionComponent;
import com.fox.ysmu.model.resource.client.ModelRenderTarget;

import dev.semaweave.ProviderInstanceTable;
import dev.semaweave.compilation.BindingPlan;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;

/**
 * Constructs one instance for each applicable declaration and binds its exact provider directory.
 *
 * <p>
 * Invariant: provider lookup happens at Root construction, never during generated calls. Successful begin hooks form
 * the cleanup prefix, so a hook that throws before returning must release its own unfinished borrow.
 *
 * <p>
 * Failure: hook failure does not undo prior component mutations. Invalidation during evaluation revokes directory
 * access immediately and retains the entered lifecycle prefix only for cleanup.
 *
 * <p>
 * Seam: implements [component lifecycle](docs/architecture/animation/molang-declarations.md#组件生命周期) through the
 * ComponentScope contract.
 */
public final class DeclarationComponentScope implements ComponentScope {

    // GeckoLib 3 on 1.7 passes one parser through alternating player instances. The synchronous evaluation
    // window is the only time that parser may borrow a declaration owner (EntityAnimation.java:362-381).
    private static final ThreadLocal<DeclarationComponentScope> ACTIVE = new ThreadLocal<>();
    private final AnimatableEntity<?> owner;
    private final Entity subject;
    private final Map<Class<?>, Object> instances = new LinkedHashMap<>();
    private final Map<String, Object> providers = new LinkedHashMap<>();
    private Entry[] lifecycle;
    private AnimationEvent<?> evaluationEvent;
    private SubjectSample capturedSample;
    private final PositionComponent position;
    ExtensionPrograms programs;
    private ModelRenderTarget target;
    private boolean invalidated;
    private boolean evaluating;

    private record Entry(Class<?> declaration, EntityComponent<?> component) {}

    public DeclarationComponentScope(AnimatableEntity<?> owner, List<LinkedDeclaration> declarations) {
        this.owner = Objects.requireNonNull(owner);
        this.subject = Objects.requireNonNull(owner.getEntity());
        var entries = new ArrayList<Entry>();
        // PositionComponent.java:14-80. This built-in input producer is native to the 1.7 owner. Its
        // motion history follows that same entity across target replacement (AnimationSession.java:86-90).
        position = owner.positionComponent();
        instances.put(PositionComponent.class, position);
        entries.add(new Entry(PositionComponent.class, position));
        for (var declaration : declarations) {
            try {
                if (!declaration.hasComponent() || !declaration.componentSubject()
                    .isInstance(subject)) continue;
                Object helper = declaration.helper()
                    .getConstructor(AnimatableEntity.class)
                    .newInstance(owner);
                providers.put(LinkedDeclaration.providerId(declaration.schema()), helper);
                instances.put(declaration.helper(), helper);
                instances.put(
                    declaration.owner(),
                    declaration.helper()
                        .getMethod("provider")
                        .invoke(helper));
                entries.add(new Entry(declaration.owner(), (EntityComponent<?>) helper));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                invalidate();
                Throwable cause = failure instanceof InvocationTargetException wrapped ? wrapped.getCause() : failure;
                throwFailure(failure(declaration.owner(), ComponentLifecycleException.Phase.CONSTRUCT, cause));
            }
        }
        lifecycle = entries.toArray(new Entry[0]);
    }

    public AnimatableEntity<?> owner() {
        requireActive();
        return owner;
    }

    public Entity subject() {
        requireActive();
        return subject;
    }

    /** The installed model snapshot that owns a live extension call. */
    @Nullable
    public ModelRenderTarget renderTarget() {
        return invalidated ? null : target;
    }

    @Nullable
    public static DeclarationComponentScope current() {
        var scope = ACTIVE.get();
        return scope == null || scope.invalidated ? null : scope;
    }

    /** Available to MolangContext only within the call that owns the matching component inputs. */
    @Nullable
    public AnimationEvent<?> event() {
        return invalidated ? null : evaluationEvent;
    }

    public float renderTickDelta() {
        return position.renderTickDelta();
    }

    public SubjectSample captureSubjectSample() {
        requireActive();
        if (evaluationEvent == null) return SubjectSample.MISSING;
        if (capturedSample == null) {
            try {
                position.captureOrientationAndControl(evaluationEvent);
                capturedSample = owner.subjectSampleDraft()
                    .freeze();
            } catch (Throwable cause) {
                throwFailure(failure(PositionComponent.class, ComponentLifecycleException.Phase.CAPTURE_SAMPLE, cause));
            }
        }
        return capturedSample;
    }

    public void setRenderTarget(ModelRenderTarget next, BooleanSupplier current) {
        requireCurrent(current);
        Objects.requireNonNull(next);
        if (target == next) return;
        for (var entry : lifecycle) {
            try {
                entry.component()
                    .setRenderTarget(next);
            } catch (Throwable cause) {
                throwFailure(failure(entry.declaration(), ComponentLifecycleException.Phase.SET_RENDER_TARGET, cause));
            }
            requireCurrent(current);
        }
        target = next;
    }

    public void evaluate(AnimationEvent<?> event, BooleanSupplier current, Runnable body) {
        requireCurrent(current);
        Objects.requireNonNull(event);
        if (evaluating) throw new IllegalStateException("component evaluation is already active");
        var previous = ACTIVE.get();
        ACTIVE.set(this);
        evaluating = true;
        evaluationEvent = event;
        owner.subjectSampleDraft()
            .clear();
        Entry[] captured = lifecycle;
        int begun = 0;
        Throwable primary = null;
        SubjectSample completed = null;
        try {
            for (var entry : captured) {
                try {
                    entry.component()
                        .beginEval(event);
                } catch (Throwable cause) {
                    throwFailure(failure(entry.declaration(), ComponentLifecycleException.Phase.BEGIN_EVAL, cause));
                }
                begun++;
                requireCurrent(current);
            }
            body.run();
            requireCurrent(current);
            completed = capturedSample;
        } catch (Throwable failure) {
            primary = failure;
        } finally {
            while (begun > 0) {
                var entry = captured[--begun];
                try {
                    entry.component()
                        .endEval();
                } catch (Throwable cause) {
                    var cleanupFailure = failure(
                        entry.declaration(),
                        ComponentLifecycleException.Phase.END_EVAL,
                        cause);
                    if (primary == null) primary = cleanupFailure;
                    else if (fatal(cleanupFailure) && !fatal(primary)) {
                        cleanupFailure.addSuppressed(primary);
                        primary = cleanupFailure;
                    } else if (primary != cleanupFailure) primary.addSuppressed(cleanupFailure);
                }
            }
            if (previous == null) ACTIVE.remove();
            else ACTIVE.set(previous);
            evaluating = false;
            evaluationEvent = null;
            capturedSample = null;
            owner.subjectSampleDraft()
                .clear();
            if (invalidated) clearReferences();
        }
        if (primary != null) throwFailure(primary);
        // EntityAnimation.java:310-315 publishes only after all end hooks returned successfully and
        // the exact installation still owns the world output. No actor is accessed while unwinding.
        if (completed != null && !invalidated
            && current.getAsBoolean()
            && owner.publishes(event)
            && subject instanceof SubjectSampleAccess publisher) publisher.ysm$subjectSample(completed);
    }

    public void tick(int previousTick, int currentTick, BooleanSupplier current) {
        requireCurrent(current);
        capturedSample = null;
        for (var entry : lifecycle) {
            try {
                entry.component()
                    .tick(previousTick, currentTick);
            } catch (Throwable cause) {
                throwFailure(failure(entry.declaration(), ComponentLifecycleException.Phase.TICK, cause));
            }
            requireCurrent(current);
        }
    }

    public void update(float previousTime, float currentTime, float partialTicks, BooleanSupplier current) {
        requireCurrent(current);
        capturedSample = null;
        for (var entry : lifecycle) {
            try {
                entry.component()
                    .update(previousTime, currentTime, partialTicks);
            } catch (Throwable cause) {
                throwFailure(failure(entry.declaration(), ComponentLifecycleException.Phase.UPDATE, cause));
            }
            requireCurrent(current);
        }
    }

    public void invalidate() {
        if (invalidated) return;
        invalidated = true;
        instances.clear();
        providers.clear();
        target = null;
        if (!evaluating) clearReferences();
        ExtensionPrograms.retire(this);
    }

    private void clearReferences() {
        lifecycle = null;
    }

    public <T> Optional<T> exact(Class<T> type) {
        return Optional.ofNullable(type.cast(instances.get(type)));
    }

    public ProviderInstanceTable providers(ExpressionHost host, BindingPlan plan) {
        requireActive();
        var selected = new LinkedHashMap<String, Object>();
        for (String id : plan.providerIds(host.registry()))
            if (providers.containsKey(id)) selected.put(id, providers.get(id));
        return ProviderInstanceTable.create(host.registry(), plan, selected);
    }

    private void requireActive() {
        if (invalidated) throw new CancellationException("component holder invalidated");
    }

    private void requireCurrent(BooleanSupplier current) {
        requireActive();
        if (!current.getAsBoolean()) throw new CancellationException("component installation is no longer current");
    }

    private static Throwable failure(Class<?> declaration, ComponentLifecycleException.Phase phase, Throwable cause) {
        if (fatal(cause)) return cause;
        try {
            // A component callback can evaluate a Molang expression too. Preserve its model-attributed terminal
            // failure across this lifecycle boundary so AnimatableEntity can quarantine that model instead of
            // treating it as an ordinary provider error and rethrowing into the render loop.
            MolangExecutionFailures.rethrowIfExtensionFailure(cause);
        } catch (MolangExtensionExecutionFailure failure) {
            return failure;
        }
        return new ComponentLifecycleException(declaration, phase, cause);
    }

    // Upstream DeclarationComponentScope.java:227-229. Thread.stop can still raise ThreadDeath on Java 8.
    @SuppressWarnings("removal")
    private static boolean fatal(Throwable failure) {
        return failure instanceof VirtualMachineError || failure instanceof ThreadDeath;
    }

    private static void throwFailure(Throwable failure) {
        if (failure instanceof RuntimeException runtime) throw runtime;
        if (failure instanceof Error error) throw error;
        throw new AssertionError(failure);
    }
}
