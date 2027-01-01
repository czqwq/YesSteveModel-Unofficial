package com.fox.ysmu.model.resource.client;

import java.util.Objects;
import java.util.Set;

import net.minecraft.util.ResourceLocation;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.store.AnimationStore;
import com.fox.ysmu.client.entity.CustomPlayerEntity;
import com.fox.ysmu.client.preview.DetachedPreviewTarget;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.resource.mxc.PlayerPhysics;
import com.fox.ysmu.util.ModelIdUtil;

import software.bernie.geckolib3.core.processor.IBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/**
 * Borrowed player binding for declaration callbacks. Upstream ModelRenderTarget.java:86-112,143-173,201-208.
 * ClientModelManager owns the geometry, texture and stores. Components must not close those shared resources.
 */
public final class ModelRenderTarget {

    private final ModelId modelHash;
    private final ResourceLocation modelId;
    private final String modelPath;
    private final AnimationStore main;
    private final AnimationStore arm;
    private final ResourceLocation texture;
    private final GeoModel geometry;
    private final long registrationEpoch;

    public ModelRenderTarget(ModelId id, String path, AnimationStore main, @Nullable AnimationStore arm,
        ResourceLocation texture) {
        this(id, null, path, main, arm, texture, null, -1L);
    }

    private ModelRenderTarget(ModelId id, @Nullable ResourceLocation modelId, String path, AnimationStore main,
        @Nullable AnimationStore arm, ResourceLocation texture, @Nullable GeoModel geometry, long registrationEpoch) {
        this.modelHash = Objects.requireNonNull(id);
        this.modelId = modelId;
        this.modelPath = Objects.requireNonNull(path);
        this.main = Objects.requireNonNull(main);
        this.arm = arm;
        this.texture = Objects.requireNonNull(texture);
        this.geometry = geometry;
        this.registrationEpoch = registrationEpoch;
    }

    /** Resolve at the same installation boundary as CustomPlayerModel, never from a declaration query. */
    @Nullable
    public static ModelRenderTarget installed(CustomPlayerEntity player, GeoModel geometry,
        @Nullable ModelRenderTarget previous) {
        var mainId = player.getMainModel();
        if (geometry == null || mainId == null) return null;
        var supplied = DetachedPreviewTarget.current(mainId);
        if (supplied == null ? !ClientModelManager.isModelReady(mainId) : supplied.model() != geometry) return null;
        var modelId = ModelIdUtil.getParentModelId(mainId);
        long registrationEpoch = supplied == null ? ClientModelManager.modelRegistrationEpoch(mainId) : -1L;
        String identity = supplied == null ? ModelIdentities.identity(modelId) : supplied.identity();
        if (identity == null) return null;
        var main = ClientModelManager.animationStoreFor(mainId);
        if (main == null || main.isClosed()) return null;
        var armId = ModelIdUtil.getArmId(modelId);
        var arm = supplied != null || ClientModelManager.isAnimationStoreInstalled(armId)
            ? ClientModelManager.animationStoreFor(armId)
            : null;
        var texture = player.resolvedTexture();
        if (previous != null && previous.geometry == geometry
            && Objects.equals(previous.modelId, modelId)
            && previous.main == main
            && previous.arm == arm
            && previous.registrationEpoch == registrationEpoch
            && previous.texture.equals(texture)
            && previous.modelHash.toString()
                .equals(identity))
            return previous;
        return new ModelRenderTarget(
            ModelId.parse(identity),
            modelId,
            ModelIdUtil.getModelDisplayName(modelId),
            main,
            arm,
            texture,
            geometry,
            registrationEpoch);
    }

    public String modelPath() {
        return modelPath;
    }

    public ModelId modelHash() {
        return modelHash;
    }

    /** The exact registered payload version that owns this target, or {@code -1} for detached targets. */
    public long registrationEpoch() {
        return registrationEpoch;
    }

    @Nullable
    public ResourceLocation modelId() {
        return modelId;
    }

    public String renderTargetId() {
        return "player";
    }

    @Nullable
    public GeoModel geometry() {
        return geometry;
    }

    public AnimationStore animationStore() {
        return main;
    }

    public AnimationStore animations() {
        return main;
    }

    @Nullable
    public AnimationStore armAnimationStoreOrNull() {
        return arm;
    }

    public AnimationStore armAnimationStore() {
        return Objects.requireNonNull(arm, "target has no arm animation store");
    }

    public AnimationStore armAnimations() {
        return armAnimationStore();
    }

    public ResourceLocation textureId() {
        return texture;
    }

    @Nullable
    public PlayerPhysics.Prepared physics() {
        return geometry == null ? null : geometry.playerPhysics;
    }

    public boolean isStateCompatible(@Nullable ModelRenderTarget next) {
        return next != null && modelHash.equals(next.modelHash)
            && registrationEpoch == next.registrationEpoch
            && main == next.main
            && !main.isClosed()
            && arm == next.arm
            && (arm == null || !arm.isClosed())
            && physics() == next.physics();
    }

    public boolean uses(Set<IBone> released) {
        if (geometry == null) return false;
        for (var root : geometry.topLevelBones) if (released.contains(root)) return true;
        return false;
    }
}
