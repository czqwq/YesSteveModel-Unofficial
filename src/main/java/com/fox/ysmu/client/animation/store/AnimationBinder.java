package com.fox.ysmu.client.animation.store;

import java.util.List;
import java.util.function.Consumer;

import javax.annotation.Nullable;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.animation.AnimationDomain;
import com.fox.ysmu.client.animation.store.AnimationStore.ExpressionWarning;
import com.fox.ysmu.diagnostics.MolangTrace;
import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ResourceDiagnostics;

import software.bernie.geckolib3.core.builder.Animation;
import software.bernie.geckolib3.core.molang.MolangException;
import software.bernie.geckolib3.core.molang.MolangParser;

/**
 * Turns one animation name into the engine's {@link Animation}, on demand.
 *
 * <p>
 * Upstream has the same seam - {@code AnimationStore.AnimationBinder}
 * ({@code tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/model/resource/client/AnimationStore.java:338-341}),
 * one method, {@code Animation bind(AnimationProto)}. Upstream pairs it with a separate {@code AnimationSource} that
 * loads a name's raw form ({@code :57-65}, {@code :333-336}), because its clips live in per-animation chunks of a baked
 * container. The port has no proto layer and no per-name chunk: a payload reaches the client either as JSON bytes for a
 * whole file or as {@code RawYsmModel.RawAnimationFile} structures, so the binder closes over its payload and answers
 * by name - upstream's two steps (load the raw form, bind it) in one call. The store's contract is unchanged: it asks
 * for one name, caches what comes back, and never asks for the same name twice.
 *
 * <p>
 * Two implementations exist, one per payload shape: {@link JsonAnimationBinder} (a file's JSON, parsed once) and
 * {@link StructuredAnimationBinder} (the binary channel's structures). A payload key that is a controller file has no
 * animations at all and is simply not given a binder.
 *
 * <p>
 * <b>Called on the client thread only</b>, at most once per name per store. Any {@link Exception} means "this clip
 * could not be bound"; the store records the name as failed, warns once exactly as the whole-file rule used to
 * ({@code ClientModelManager#animationFileFromJson}) and answers from its fallback from then on. An {@link Error} is
 * deliberately not caught - it says nothing about the clip's content (out of memory, a linkage failure), so the store
 * must not remember the name as broken.
 */
@FunctionalInterface
public interface AnimationBinder {

    /**
     * @param name the animation name to bind
     * @return the clip, or {@code null} when this binder's payload does not define {@code name}
     * @throws Exception when the clip exists but could not be built; recorded by the store, never retried
     */
    @Nullable
    Animation bind(String name) throws Exception;

    @Nullable
    default Animation bind(String name, Consumer<ExpressionWarning> warnings) throws Exception {
        return bind(name);
    }

    /** Forward the owning store's sink through composed and source-aware binders, including nested binds. */
    @FunctionalInterface
    interface Reporting extends AnimationBinder {

        @Override
        @Nullable
        Animation bind(String name, Consumer<ExpressionWarning> warnings) throws Exception;

        @Override
        @Nullable
        default Animation bind(String name) throws Exception {
            return bind(name, ignored -> {});
        }
    }

    static AnimationBinder composite(List<AnimationBinder> binders) {
        return (Reporting) (name, warnings) -> {
            // Same override order as the merged file. A later payload wins.
            for (int i = binders.size() - 1; i >= 0; i--) {
                Animation bound = binders.get(i)
                    .bind(name, warnings);
                if (bound != null) return bound;
            }
            return null;
        };
    }

    // CatalogReconciler.java:315-318. Here the engine parses expressions lazily, sometimes while another
    // model is being drawn. Take identity from the payload, including for default and sub-model clips.
    default AnimationBinder withSource(ResourceLocation model, String file, MolangParser parser) {
        return (Reporting) (name, warnings) -> {
            var previous = parser.swapParseDiagnostics((expression, failure) -> {
                Throwable cause = failure;
                while (cause.getCause() != null) cause = cause.getCause();
                int segment = failure instanceof MolangException molang ? molang.segmentIndex : -1;
                int offset = failure instanceof MolangException molang ? molang.sourceOffset : -1;
                MolangTrace.parseFailure(
                    RuntimeTrace.clientIfStarted(),
                    model.toString(),
                    file + "/" + name,
                    segment,
                    offset,
                    cause + " expression=" + expression);
                if (failure instanceof MolangException.RecoveredStatement) {
                    // MolangSourceParser.recoverStatement emitted UNSET. A failed parse alone is not a warning.
                    String set = ModelIdUtil.getSubNameFromId(model);
                    if (set.isEmpty() || "main".equals(set)) set = AnimationDomain.ofAnimationSet(file);
                    warnings.accept(
                        new ExpressionWarning(
                            ModelIdUtil.getModelDisplayName(ModelIdUtil.getParentModelId(model)),
                            set + "/" + file + "/" + name + " segment=" + segment + " offset=" + offset,
                            failure.getMessage()));
                }
            });
            try {
                Animation bound = bind(name, warnings);
                if (bound != null) {
                    // AnimationProtoMapper.java:37-42. Observe only a clip the engine actually materialized.
                    int bones = bound.boneAnimations == null ? 0 : bound.boneAnimations.size();
                    ResourceDiagnostics.track(
                        ResourceDiagnostics.Kind.ANIM,
                        bound,
                        file + "/" + name + " bones=" + bones + " ticks=" + bound.animationLength);
                }
                return bound;
            } finally {
                parser.swapParseDiagnostics(previous);
            }
        };
    }
}
