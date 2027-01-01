package com.fox.ysmu.client.texture;

import java.awt.image.BufferedImage;
import java.io.IOException;

import net.minecraft.client.renderer.texture.AbstractTexture;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.TextureTrace;
import com.fox.ysmu.diagnostics.TraceContext;

/** ResourceTexture.java:9-31. The 1.7 host assigns the texture id just before registration. */
abstract class ResourceTexture extends AbstractTexture {

    final TraceContext trace;
    Object identity;
    private boolean failedLoad;

    ResourceTexture() {
        trace = ResourceTrace.client();
        identity = this;
    }

    ResourceTexture(TraceContext trace, Object identity) {
        this.trace = trace;
        this.identity = identity;
    }

    final void report(TextureTrace event) {
        event.report(trace, identity);
    }

    final void registerFailed(Throwable failure) {
        // HostTexturePublisher.java:82-84. An upload or decode failure already has its own diagnostic.
        if (!failedLoad) TextureTrace.Failure.REGISTER.report(trace, identity, failure);
    }

    final BufferedImage decodeImage(byte[] data, TextureTrace outcome) throws IOException {
        try {
            var pixels = OuterFileTexture.decode(data);
            report(outcome);
            return pixels;
        } catch (IOException | RuntimeException | Error failure) {
            failedLoad = true;
            TextureTrace.decodeFailed(trace, identity, failure);
            throw failure;
        }
    }

    final void uploadPixels(BufferedImage image, boolean blur, boolean clamp) {
        try {
            // Call AbstractTexture directly. OuterFileTexture.getGlTextureId also performs lazy re-upload.
            OuterFileTexture.uploadPreparedImage(super.getGlTextureId(), image, blur, clamp);
            failedLoad = false;
            report(TextureTrace.UPLOADED);
        } catch (RuntimeException | Error failure) {
            failedLoad = true;
            TextureTrace.Failure.UPLOAD.report(trace, identity, failure);
            throw failure;
        }
    }

    @Override
    public void deleteGlTexture() {
        boolean allocated = glTextureId != -1;
        super.deleteGlTexture();
        if (allocated) report(TextureTrace.GPU_RELEASED);
    }
}
