package com.fox.ysmu.client.entity;

import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.controller.OpenYsmAnimationControllerRegistry;
import com.fox.ysmu.client.animation.store.AnimationResolution;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.expression.host.ComponentLifecycleException;
import com.fox.ysmu.expression.host.DeclarationComponentScope;
import com.fox.ysmu.expression.host.ExpressionHost;
import com.fox.ysmu.expression.host.MolangExtensionExecutionFailure;
import com.fox.ysmu.expression.host.SubjectSample;
import com.fox.ysmu.expression.host.SubjectSampleAccess;
import com.fox.ysmu.expression.host.builtin.PositionComponent;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.resource.client.ModelRenderTarget;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.builder.controller.AnimationControllerData;
import software.bernie.geckolib3.core.event.predicate.AnimationEvent;
import software.bernie.geckolib3.core.processor.AnimationProcessor;
import software.bernie.geckolib3.core.processor.BoneView;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * Persistent declaration owner. The 1.7 renderer itself is shared across players, so AnimationData owns this
 * binding by instance. See AnimatableEntity.java:120-122,230-255,291-298,450-454 and AnimationSession.java:54-95.
 */
public final class AnimatableEntity<E extends Entity> {

    private final E entity;
    private final boolean preview;
    private final boolean firstPerson;
    private final SubjectSample.Draft draft = new SubjectSample.Draft();
    private final PositionComponent position;
    private ModelRenderTarget target;
    private AnimationProcessor<?> processor;
    private ExpressionHost host;
    private DeclarationComponentScope components;
    private boolean sampled;
    private int sampledTick;
    private float sampledTime;

    public AnimatableEntity(E subject) {
        this(subject, false, false);
    }

    public AnimatableEntity(E subject, boolean preview, boolean firstPerson) {
        this.entity = Objects.requireNonNull(subject);
        this.preview = preview;
        this.firstPerson = firstPerson;
        this.position = new PositionComponent(this);
    }

    public E getEntity() {
        return entity;
    }

    public boolean isFakePlayer() {
        return preview;
    }

    public SubjectSample.Draft subjectSampleDraft() {
        return draft;
    }

    public PositionComponent positionComponent() {
        return position;
    }

    @Nullable
    public ModelRenderTarget getModelRenderTarget() {
        return target;
    }

    @Nullable
    public ModelId getModelHash() {
        return target == null ? null : target.modelHash();
    }

    public String getModelId() {
        return target == null ? "default" : target.modelPath();
    }

    @Nullable
    public String getInstalledModelId() {
        return target == null ? null : target.modelPath();
    }

    public boolean hasInstalledModel() {
        return target != null && !target.animationStore()
            .isClosed();
    }

    public boolean hasInstallation() {
        return hasInstalledModel();
    }

    @Nullable
    public ResourceLocation getTextureLocation() {
        return target == null ? null : target.textureId();
    }

    @Nullable
    public Animation getAnimation(String name) {
        var source = animationResolutionSource();
        return source == null ? null : source.get(name);
    }

    /** YSM AnimatableEntity.java:247-255,301-303,571-575. */
    @Nullable
    public AnimationStore.View animationResolutionSource() {
        if (!hasInstalledModel()) return null;
        var store = firstPerson ? target.armAnimationStoreOrNull() : target.animationStore();
        return store == null || store.isClosed() ? null : store.view();
    }

    public AnimationResolution resolveAnimation(String name) {
        var source = animationResolutionSource();
        return source == null ? new AnimationResolution(getAnimation(name), false, false) : source.resolve(name);
    }

    @Nullable
    public AnimationControllerData getAnimationControllerData(String name) {
        if (!hasInstalledModel() || target.modelId() == null) return null;
        var id = firstPerson ? ModelIdUtil.getArmId(target.modelId()) : ModelIdUtil.getMainId(target.modelId());
        return OpenYsmAnimationControllerRegistry.controllerData(id, name);
    }

    @Nullable
    public GeoModel getLoadedGeoModel() {
        return hasInstalledModel() ? target.geometry() : null;
    }

    /** The shared 1.7 processor may represent a different entity immediately after evaluation. */
    @Nullable
    public BoneView getBone(int pooledName) {
        return processor == null || !hasInstalledModel() ? null : processor.getBone(pooledName);
    }

    public <T> Optional<T> exactComponent(Class<T> type) {
        return components == null ? Optional.empty() : components.exact(type);
    }

    public boolean publishes(AnimationEvent<?> event) {
        var pass = event.getRenderContext();
        return !preview && !firstPerson && pass.isWorldBody();
    }

    public void retire() {
        var previous = components;
        components = null;
        target = null;
        host = null;
        sampled = false;
        if (previous != null) {
            if (!preview && !firstPerson && entity instanceof SubjectSampleAccess publisher)
                publisher.ysm$subjectSample(SubjectSample.MISSING);
            previous.invalidate();
        }
    }

    /** AnimationSession.java:54-119. A compatible change rebinds resources on the existing component set. */
    public void evaluate(ExpressionHost host, ModelRenderTarget next, AnimationEvent<?> event, boolean advance,
        Runnable body) {
        evaluate(host, next, event, advance, null, body);
    }

    public void evaluate(ExpressionHost host, ModelRenderTarget next, AnimationEvent<?> event, boolean advance,
        AnimationProcessor<?> active, Runnable body) {
        var outer = processor;
        processor = active;
        try {
            evaluateBound(host, next, event, advance, body);
        } finally {
            processor = outer;
        }
    }

    private void evaluateBound(ExpressionHost host, ModelRenderTarget next, AnimationEvent<?> event, boolean advance,
        Runnable body) {
        try {
            if (this.host != host || target == null || !target.isStateCompatible(next)) {
                retire();
                this.host = host;
                target = next;
                components = new DeclarationComponentScope(this, host.declarations());
            }
            var scope = components;
            if (scope == null) {
                // A failed activation is local to this owner and target. Keep the port's legacy renderer available.
                body.run();
                return;
            }
            target = next;
            BooleanSupplier current = () -> components == scope && target == next
                && !next.animationStore()
                    .isClosed();
            scope.setRenderTarget(next, current);
            scope.evaluate(event, current, () -> {
                if (advance || !sampled) advanceComponentTime(event, scope, current);
                scope.captureSubjectSample();
                body.run();
            });
        } catch (ComponentLifecycleException failure) {
            // EntityAnimation.java:386-392. A provider failure must not invalidate shared model data.
            var failed = components;
            components = null;
            if (failed != null) {
                if (!preview && !firstPerson && entity instanceof SubjectSampleAccess publisher)
                    publisher.ysm$subjectSample(SubjectSample.MISSING);
                failed.invalidate();
            }
            ysmu.LOG.error(
                "Molang component activation failed for {} on {}",
                entity.getEntityId(),
                next.modelPath(),
                failure);
            throw failure;
        } catch (MolangExtensionExecutionFailure failure) {
            // Upstream AnimatableEntity.java:508-520 forwards a current runtime failure to its owning binding, and
            // EntityModelBinding.java:426-448 rejects only that active installation.
            var activeTarget = target;
            if (activeTarget == null || failure.modelHash() == null
                || !activeTarget.modelHash()
                    .equals(failure.modelHash())
                || activeTarget.registrationEpoch() != failure.registrationEpoch()) return;
            // End this owner's failing scope even when its model has already gone stale (or is a detached preview).
            // Otherwise the same bad extension runs again on every frame while the shared model state is untouched.
            var failed = components;
            components = null;
            if (failed != null) {
                if (!preview && !firstPerson && entity instanceof SubjectSampleAccess publisher)
                    publisher.ysm$subjectSample(SubjectSample.MISSING);
                failed.invalidate();
            }
            var result = failure.modelId() == null ? ClientModelManager.RuntimeModelFailureResult.STALE
                : ClientModelManager.failRuntimeModel(
                    failure.modelId(),
                    failure.modelHash()
                        .toString(),
                    failure.registrationEpoch(),
                    failure);
            if (result == ClientModelManager.RuntimeModelFailureResult.STALE) return;
            ysmu.LOG.error(
                "Molang extension {} failed for model {} ({}){}",
                failure.extension(),
                failure.modelPath(),
                failure.modelHash(),
                result == ClientModelManager.RuntimeModelFailureResult.FALLBACK_UNAVAILABLE
                    ? ". The built-in fallback is unavailable, so vanilla rendering will resume"
                    : "",
                failure);
        }
    }

    // EntityAnimation.java:398-419. A new component receives a zero-span initialization. The tick and animation
    // clocks then progress independently. The GUI has a private engine ticker rather than a world entity tick.
    private void advanceComponentTime(AnimationEvent<?> event, DeclarationComponentScope scope,
        BooleanSupplier current) {
        boolean first = !sampled;
        float time = (float) event.getAnimationTick();
        int tick = preview ? (int) time : entity.ticksExisted;
        int previousTick = sampledTick;
        float previousTime = sampledTime;
        sampledTick = first ? tick : Math.max(previousTick, tick);
        sampledTime = first ? time : Math.max(previousTime, time);
        sampled = true;
        if (first || sampledTick > previousTick) scope.tick(first ? sampledTick : previousTick, sampledTick, current);
        if (first || sampledTime > previousTime)
            scope.update(first ? sampledTime : previousTime, sampledTime, event.getPartialTick(), current);
    }
}
