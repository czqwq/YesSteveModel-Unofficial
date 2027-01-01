package com.fox.ysmu.expression.host;

import java.util.Objects;

import net.minecraft.util.ResourceLocation;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.model.catalog.ModelId;

/** One ordinary extension-call failure attributed to the exact model target that invoked it. */
public final class MolangExtensionExecutionFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String extension;
    @Nullable
    private final ResourceLocation modelId;
    @Nullable
    private final ModelId modelHash;
    private final long registrationEpoch;
    @Nullable
    private final String modelPath;

    public MolangExtensionExecutionFailure(String extension, @Nullable ResourceLocation modelId,
        @Nullable ModelId modelHash, long registrationEpoch, @Nullable String modelPath, Throwable cause) {
        super("Molang extension execution failed: " + Objects.requireNonNull(extension, "extension"), cause);
        this.extension = extension;
        this.modelId = modelId;
        this.modelHash = modelHash;
        this.registrationEpoch = registrationEpoch;
        this.modelPath = modelPath;
    }

    public String extension() {
        return extension;
    }

    @Nullable
    public ResourceLocation modelId() {
        return modelId;
    }

    @Nullable
    public ModelId modelHash() {
        return modelHash;
    }

    public long registrationEpoch() {
        return registrationEpoch;
    }

    @Nullable
    public String modelPath() {
        return modelPath;
    }
}
