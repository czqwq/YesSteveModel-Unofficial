package com.fox.ysmu.client.preview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.util.ResourceLocation;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.texture.CustomTextureManager;
import com.fox.ysmu.client.texture.OuterFileTexture;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewSource;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.RenderUtil;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.geo.render.built.GeoModel;
import software.bernie.geckolib3.resource.GeckoLibCache;

/** PreviewRenderHost.java:33-67,79-173. Called on the render thread with a ready player model. */
final class PreviewRenderHost {

    private PreviewRenderHost() {}

    /** A null result keeps the operation pending. Never bake the port's intrinsic fallback into a model card. */
    static BufferedImage poll(PreviewKey key) throws IOException {
        var model = new ResourceLocation(ysmu.MODID, key.model());
        if (!key.signature()
            .equals(ClientModelManager.previewContentKey(model))) throw new IOException("Catalog identity retired");
        if (ClientModelManager.previewFailed(model)) throw new IOException("Preview target failed");
        ResourceLocation main = ModelIdUtil.getMainId(model);
        ClientModelManager.ensureBoundGeometry(model);
        if (!ClientModelManager.isModelPublished(model)) return null;
        ClientModelManager.ensureBoundGeometry(main);
        ClientModelManager.ensureAnimations(main);
        return ready(key);
    }

    /** Detached acquisition may borrow an exact ready target, but must never trigger ordinary model loading. */
    static BufferedImage ready(PreviewKey key) throws IOException {
        var model = new ResourceLocation(ysmu.MODID, key.model());
        var main = ModelIdUtil.getMainId(model);
        if (!key.signature()
            .equals(ClientModelManager.previewContentKey(model))
            || !ClientModelManager.isModelReady(model)
            || GeckoLibCache.getInstance()
                .getGeoModels()
                .get(main) == null)
            return null;
        var textures = ClientModelManager.MODELS.get(model);
        if (textures == null || textures.isEmpty()) throw new IOException("Preview target has no texture");
        // ModelManifestLookup.java:21-28 selects the model default, then its first skin.
        var declared = ClientModelManager.DECLARED_DEFAULT_TEXTURES.get(model);
        return capture(model, declared != null && textures.contains(declared) ? declared : textures.get(0));
    }

    @FunctionalInterface
    interface Source {

        PreviewSource open() throws IOException;
    }

    // ClientPreviewGenerator.java:196-226,432-508. The 1.7 parser and GL context belong to the
    // render thread. Serialize the final binding and draw, retaining at most one prepared geometry.
    private static final ConcurrentLinkedQueue<Request> QUEUED = new ConcurrentLinkedQueue<>();
    private static Request active;

    static CompletableFuture<BufferedImage> submit(PreviewKey key, Source source, BooleanSupplier current) {
        var work = new Request(key, source, current);
        QUEUED.add(work);
        return work.result;
    }

    static void tick() {
        if (active == null) active = QUEUED.poll();
        if (active == null) return;
        try {
            active.advance();
        } catch (Throwable failure) {
            active.result.completeExceptionally(failure);
        } finally {
            if (active.result.isDone()) {
                active.release();
                active = null;
            }
        }
    }

    private static final class Request {

        final PreviewKey key;
        final Source source;
        final BooleanSupplier current;
        final CompletableFuture<BufferedImage> result = new CompletableFuture<>();
        CompletableFuture<Prepared> waiting;

        Request(PreviewKey key, Source source, BooleanSupplier current) {
            this.key = key;
            this.source = source;
            this.current = current;
        }

        void advance() throws IOException {
            if (result.isDone()) return;
            var mc = Minecraft.getMinecraft();
            if (!current.getAsBoolean() || mc.thePlayer == null || mc.theWorld == null)
                throw new CancellationException("Preview owner retired");
            if (waiting == null) {
                var ready = ready(key);
                if (ready != null) {
                    if (!result.complete(ready)) ready.flush();
                    return;
                }
                waiting = CompletableFuture.supplyAsync(() -> {
                    try {
                        return Prepared.bake(key, source.open());
                    } catch (IOException failure) {
                        throw new CompletionException(failure);
                    }
                }, ThreadTools.THREAD_POOL);
            }
            if (!waiting.isDone()) return;
            var prepared = waiting.join();
            waiting = null;
            BufferedImage image;
            try (prepared) {
                image = prepared.render();
            }
            if (!result.complete(image)) image.flush();
        }

        void release() {
            // Cancellation never abandons a native handle currently being produced by the worker.
            if (waiting != null) waiting.thenAccept(Prepared::close);
        }
    }

    private record Prepared(ResourceLocation model, GeoModel geometry, BufferedImage image, boolean translucent,
        PreviewSource source, DetachedPreviewTarget.Clips clips) implements AutoCloseable {

        static Prepared bake(PreviewKey key, PreviewSource source) throws IOException {
            var model = new ResourceLocation(ysmu.MODID, key.model());
            var clips = DetachedPreviewTarget.Clips.read(source);
            var image = OuterFileTexture.decode(source.diffuse());
            GeoModel geometry = null;
            try {
                geometry = ClientModelManager.buildPreviewGeometry(ModelIdUtil.getMainId(model), source.geometry());
                boolean translucent = ClientModelManager.samplesTranslucentTexel(image, geometry);
                return new Prepared(model, geometry, image, translucent, source, clips);
            } catch (IOException | RuntimeException | Error failure) {
                release(geometry, image);
                throw failure;
            }
        }

        BufferedImage render() throws IOException {
            var texture = new OuterFileTexture(image);
            texture.setComponentData(source.components());
            GL11.glPushAttrib(GL11.GL_TEXTURE_BIT);
            try {
                // Give this temporary upload its own host slot. It can never overwrite the selected skin.
                var holder = CustomTextureManager.register(texture, 0);
                if (Minecraft.getMinecraft()
                    .getTextureManager()
                    .getTexture(holder.id()) != texture) throw new IOException("Cannot upload preview texture");
                try (var target = DetachedPreviewTarget
                    .open(model, source, geometry, holder.id(), translucent, clips, GeckoLibCache.getInstance().parser);
                    var ignored = target.bind()) {
                    return capture(model, holder.id());
                }
            } finally {
                try {
                    CustomTextureManager.release(texture);
                } finally {
                    GL11.glPopAttrib();
                }
            }
        }

        @Override
        public void close() {
            release(geometry, image);
        }

        private static void release(GeoModel geometry, BufferedImage image) {
            image.flush();
            ClientModelManager.releaseNativeGeometry(geometry);
        }
    }

    private static BufferedImage capture(ResourceLocation model, ResourceLocation texture) throws IOException {
        if (!OpenGlHelper.isFramebufferEnabled()) throw new IOException("Framebuffers are unavailable");
        int width = PreviewStore.WIDTH, height = PreviewStore.HEIGHT;
        var caps = GLContext.getCapabilities();
        boolean split = caps.OpenGL30 || caps.GL_ARB_framebuffer_object;
        int previousDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int previousRead = split ? GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING) : previousDraw;
        int matrixMode = GL11.glGetInteger(GL11.GL_MATRIX_MODE);
        GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
        GL11.glPushClientAttrib(GL11.GL_CLIENT_PIXEL_STORE_BIT);
        GL11.glMatrixMode(GL11.GL_PROJECTION);
        GL11.glPushMatrix();
        GL11.glLoadIdentity();
        GL11.glOrtho(0, width / 3.0, height / 3.0, 0, 1000, 3000);
        GL11.glMatrixMode(GL11.GL_MODELVIEW);
        GL11.glPushMatrix();
        GL11.glLoadIdentity();
        GL11.glTranslated(0, 0, -2000);
        Framebuffer target = null;
        try {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glColorMask(true, true, true, true);
            GL11.glDepthMask(true);
            target = new Framebuffer(width, height, true);
            target.bindFramebuffer(true);
            GL11.glClearColor(0, 0, 0, 0);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
            if (!RenderUtil.renderThumbnail(Minecraft.getMinecraft().thePlayer, model, texture))
                throw new IOException("Preview renderer produced no output");
            var bytes = BufferUtils.createByteBuffer(width * height * 4);
            GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
            GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS, 0);
            GL11.glReadPixels(0, 0, width, height, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, bytes);
            var result = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            for (int y = height - 1; y >= 0; y--) {
                for (int x = 0; x < width; x++) {
                    int r = bytes.get() & 255, g = bytes.get() & 255, b = bytes.get() & 255, a = bytes.get() & 255;
                    result.setRGB(x, y, a << 24 | r << 16 | g << 8 | b);
                }
            }
            return result;
        } finally {
            try {
                if (target != null) target.deleteFramebuffer();
            } finally {
                OpenGlHelper.func_153171_g(OpenGlHelper.field_153198_e, previousDraw);
                if (split && previousRead != previousDraw)
                    OpenGlHelper.func_153171_g(GL30.GL_READ_FRAMEBUFFER, previousRead);
                GL11.glMatrixMode(GL11.GL_MODELVIEW);
                GL11.glPopMatrix();
                GL11.glMatrixMode(GL11.GL_PROJECTION);
                GL11.glPopMatrix();
                GL11.glMatrixMode(matrixMode);
                GL11.glPopClientAttrib();
                GL11.glPopAttrib();
            }
        }
    }
}
