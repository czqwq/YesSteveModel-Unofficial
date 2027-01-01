package com.fox.ysmu.client;

import java.nio.file.FileSystemException;
import java.util.concurrent.CancellationException;

import net.minecraft.util.ResourceLocation;

/** ClientFailedCatalogEntry.java:10-20. The 1.7 access publication is separate from the model index. */
public record ClientFailedCatalogEntry(ResourceLocation modelId, String displayPath, String error) {

    public boolean authorizationRequired() {
        return ClientModelAccess.requiresAuth(modelId);
    }

    // RemoteCatalogActivation.java:258-276 never exposes the underlying exception or a local path.
    public static String message(Throwable failure) {
        return failure instanceof FileSystemException || failure instanceof SecurityException
            || failure instanceof CancellationException ? "Source is inaccessible" : "Content validation failed";
    }
}
