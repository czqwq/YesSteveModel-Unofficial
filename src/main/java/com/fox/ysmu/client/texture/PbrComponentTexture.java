package com.fox.ysmu.client.texture;

import java.awt.image.BufferedImage;

import net.minecraft.client.resources.IResourceManager;

import com.fox.ysmu.diagnostics.TextureTrace;
import com.fox.ysmu.util.ResourceDiagnostics;

/** Angelica holder-owned component, never registered as a skin. Upstream CustomPBRTextureSet:160-166. */
public final class PbrComponentTexture extends ResourceTexture implements AutoCloseable {

    private final BufferedImage image;
    private final OuterFileTexture owner;
    private long bytes;

    PbrComponentTexture(BufferedImage image, OuterFileTexture owner, Object identity) {
        super(owner.trace, identity);
        this.image = image;
        this.owner = owner;
    }

    @Override
    public void loadTexture(IResourceManager manager) {
        deleteGlTexture();
        // Upstream uploads original component pixels, with no colour/normal-map resize invented here.
        uploadPixels(image, false, true);
        bytes = (long) image.getWidth() * image.getHeight() * 4;
        owner.componentBytesChanged(bytes);
    }

    @Override
    public void deleteGlTexture() {
        super.deleteGlTexture();
        // CustomPBRTextureSet.java:259-265. Angelica releases through deleteGlTexture as well as close.
        ResourceDiagnostics.untrack(ResourceDiagnostics.Kind.TEXTURE, this);
        if (bytes != 0) {
            owner.componentBytesChanged(-bytes);
            bytes = 0;
        }
    }

    @Override
    public void close() {
        boolean allocated = glTextureId != -1;
        deleteGlTexture();
        if (allocated) report(TextureTrace.HOST_CLOSED);
    }
}
