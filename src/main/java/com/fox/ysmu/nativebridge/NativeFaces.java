package com.fox.ysmu.nativebridge;

import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferInt;
import java.awt.image.Raster;
import java.awt.image.SinglePixelPackedSampleModel;
import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import javax.vecmath.Matrix3f;
import javax.vecmath.Matrix4f;

import net.minecraft.client.renderer.Tessellator;

import software.bernie.geckolib3.geo.IGeoRenderer;
import software.bernie.geckolib3.geo.render.built.GeoCube;

/**
 * Native baked_model.cc:390-515,685-734 and render_state_impl.inc:35-62. The host keeps GL state and
 * sorting across uninterrupted draw segments; only the current vertex stream crosses JNI. No Java raw
 * geometry or material-face graph is retained by the native resource path.
 */
public final class NativeFaces {

    public static final int STRIDE = 25;
    public static final int MAX_GROUP = 64;
    private static volatile boolean groupsAvailable = true;
    /** Position (4 x 3), UV (4 x 2) and normal (3), followed in the stream by depth and partition. */
    public static final int VERTEX_FLOATS = 23;
    private static final Cleaner CLEANER = Cleaner.create();
    private static final ThreadLocal<Stream> STREAM = ThreadLocal.withInitial(Stream::new);

    private NativeFaces() {}

    public static final class Pixels implements AutoCloseable {

        private final long handle;
        private final Cleaner.Cleanable cleanup;

        public Pixels(BufferedImage image) {
            int width = image.getWidth();
            int height = image.getHeight();
            // The extraction may hand back the image's own int[]: textureNative copies it synchronously (it never
            // retains the Java array), so keeping the whole image alive for one JNI call is not a leak. See
            // argbPixels for when the copy is exactly getRGB's result and when it has to build one.
            handle = textureNative(width, height, argbPixels(image, width, height));
            if (handle == 0) throw new IllegalStateException("Native material texture has no owner");
            try {
                cleanup = CLEANER.register(this, new Release(handle));
            } catch (RuntimeException | Error failure) {
                freeTextureNative(handle);
                throw failure;
            }
        }

        public long handle() {
            return handle;
        }

        @Override
        public void close() {
            cleanup.clean();
        }
    }

    private record Release(long handle) implements Runnable {

        @Override
        public void run() {
            freeTextureNative(handle);
        }
    }

    /** A reused frame stream, consumed before the next call on the rendering thread. */
    public static final class Stream {

        private ByteBuffer bytes = ByteBuffer.allocateDirect(100)
            .order(ByteOrder.nativeOrder());
        private FloatBuffer floats = bytes.asFloatBuffer();
        private final float[] matrices = new float[45];
        private int count;

        public int count() {
            return count;
        }

        public float get(int face, int component) {
            return floats.get(face * STRIDE + component);
        }

        /** Copy the vertex payload before the next cube reuses the direct buffer. */
        public void copyVertices(int face, float[] target) {
            floats.position(face * STRIDE);
            floats.get(target, 0, VERTEX_FLOATS);
        }
    }

    public static Stream transform(GeoCube cube, Matrix4f model, Matrix3f normal, Matrix4f clip, float[] coefficient,
        boolean mirrored, Pixels texture, boolean forceCulling) {
        Stream stream = prepare(cube.nativeQuadCount, model, normal, clip, coefficient);
        stream.count = emitNative(
            cube.nativeGeometry,
            cube.nativeCubeIndex,
            texture == null ? 0 : texture.handle(),
            forceCulling,
            mirrored,
            stream.matrices,
            stream.bytes,
            texture);
        if (stream.count < 0 || stream.count > cube.nativeQuadCount)
            throw new IllegalStateException("Native face stream count is invalid");
        return stream;
    }

    public static boolean groupsAvailable() {
        return groupsAvailable;
    }

    /** Null leaves the whole range unconsumed. Old ABI-compatible DLLs only export emitNative. */
    public static Stream transformGroup(GeoCube first, int length, int quads, Matrix4f model, Matrix3f normal,
        Matrix4f clip, float[] coefficient, boolean mirrored, Pixels texture, boolean forceCulling) {
        if (!groupsAvailable || length < 2 || length > MAX_GROUP || texture == null) return null;
        Stream stream = prepare(quads, model, normal, clip, coefficient);
        try {
            stream.count = emitGroupNative(
                first.nativeGeometry,
                first.nativeCubeIndex,
                length,
                texture.handle(),
                forceCulling,
                mirrored,
                stream.matrices,
                stream.bytes,
                texture);
            if (stream.count < 0 || stream.count > quads)
                throw new IllegalStateException("Native group face count is invalid");
            return stream;
        } catch (UnsatisfiedLinkError legacy) {
            groupsAvailable = false;
        } catch (RuntimeException | LinkageError failure) {
            groupsAvailable = false;
            NativeLoader.onModuleFailure("faceGroups", failure);
        }
        return null;
    }

    private static Stream prepare(int quads, Matrix4f model, Matrix3f normal, Matrix4f clip, float[] coefficient) {
        Stream stream = STREAM.get();
        int needed = Math.multiplyExact(quads, STRIDE * 4);
        if (stream.bytes.capacity() < needed) {
            stream.bytes = ByteBuffer.allocateDirect(Math.max(needed, Math.min(64 * 1024, stream.bytes.capacity() * 2)))
                .order(ByteOrder.nativeOrder());
            stream.floats = stream.bytes.asFloatBuffer();
        }
        float[] m = stream.matrices;
        IGeoRenderer.copyModelMatrix(model, m);
        m[16] = normal.m00;
        m[17] = normal.m01;
        m[18] = normal.m02;
        m[19] = normal.m10;
        m[20] = normal.m11;
        m[21] = normal.m12;
        m[22] = normal.m20;
        m[23] = normal.m21;
        m[24] = normal.m22;
        if (clip != null) {
            m[25] = clip.m00;
            m[26] = clip.m01;
            m[27] = clip.m02;
            m[28] = clip.m03;
            m[29] = clip.m10;
            m[30] = clip.m11;
            m[31] = clip.m12;
            m[32] = clip.m13;
            m[33] = clip.m20;
            m[34] = clip.m21;
            m[35] = clip.m22;
            m[36] = clip.m23;
            m[37] = clip.m30;
            m[38] = clip.m31;
            m[39] = clip.m32;
            m[40] = clip.m33;
            System.arraycopy(coefficient, 0, m, 41, 4);
        }
        return stream;
    }

    /** The plain path still uses the host Tessellator, including its translation and shader integration. */
    public static void draw(Tessellator builder, GeoCube cube, Matrix4f model, Matrix3f normal, float red, float green,
        float blue, float alpha) {
        Stream stream = transform(cube, model, normal, null, null, false, null, false);
        for (int face = 0; face < stream.count(); face++) {
            IGeoRenderer.flushBatchIfNearlyFull(builder);
            builder.setColorRGBA_F(red, green, blue, alpha);
            builder.setNormal(stream.get(face, 20), stream.get(face, 21), stream.get(face, 22));
            for (int v = 0; v < 4; v++) builder.addVertexWithUV(
                stream.get(face, v * 3),
                stream.get(face, v * 3 + 1),
                stream.get(face, v * 3 + 2),
                stream.get(face, 12 + v * 2),
                stream.get(face, 13 + v * 2));
        }
    }

    /** Same corner sampling as ClientModelManager's Java path, without materializing native quads. */
    public static boolean samplesTranslucent(long geometry, BufferedImage image) {
        try (Pixels pixels = new Pixels(image)) {
            return samplesTranslucent(geometry, pixels);
        }
    }

    /**
     * 评审 11a：调用方已经为一整轮多几何采样建立了 {@link Pixels} 时复用同一份纹理副本。
     * 所有权仍属于调用方，本方法只借用，不关闭。
     */
    public static boolean samplesTranslucent(long geometry, Pixels pixels) {
        return samplesNative(geometry, pixels.handle(), pixels);
    }

    /**
     * The ARGB pixels a {@link Pixels} copy is built from: the image's own {@code int[]} when that is exactly what
     * {@code getRGB} would return, otherwise a new array from {@code getRGB}.
     * <p>
     * The fast path exists because the publish-time translucency classification and {@code nativeMaterial()} both copy
     * a whole decoded texture (64 MiB for a 4096² image): an sRGB {@code TYPE_INT_ARGB} is a direct-colour image whose
     * raster already stores one non-premultiplied ARGB int per pixel, so a full {@code getRGB} copy would duplicate it
     * only for JNI to copy again. It only applies when the layout really is one contiguous row-major bank: a
     * single-bank {@link DataBufferInt} at offset 0, a raster starting at (0,0) with the image's dimensions, a backing
     * array of exactly {@code width * height}, and a {@link SinglePixelPackedSampleModel} whose scanline stride is the
     * width. Anything else (another image type, a non-sRGB colour space, a sub-image raster, a custom sample model)
     * keeps the exact old behaviour.
     * <p>
     * Package-visible for the offline fixture, which pins that the returned array is identical to the backing array
     * on the fast path and pixel-identical to {@code getRGB} on both paths. The returned array is read-only to the
     * caller: on the fast path it is the image's own storage, so nobody may modify it or keep it as an independent
     * snapshot.
     */
    static int[] argbPixels(BufferedImage image) {
        return argbPixels(image, image.getWidth(), image.getHeight());
    }

    private static int[] argbPixels(BufferedImage image, int width, int height) {
        if (supportsDirectArgb(image, width, height)) {
            return ((DataBufferInt) image.getRaster()
                .getDataBuffer()).getData();
        }
        return image.getRGB(0, 0, width, height, null, 0, width);
    }

    private static boolean supportsDirectArgb(BufferedImage image, int width, int height) {
        if (image.getType() != BufferedImage.TYPE_INT_ARGB) {
            return false;
        }
        // TYPE_INT_ARGB says nothing about the colour space: a linear-RGB DirectColorModel can report the same type,
        // and getRGB converts its samples to sRGB, so the raster ints are not what the old copy produced.
        if (!image.getColorModel()
            .getColorSpace()
            .isCS_sRGB()) {
            return false;
        }
        Raster raster = image.getRaster();
        if (raster.getMinX() != 0 || raster.getMinY() != 0
            || raster.getWidth() != width
            || raster.getHeight() != height) {
            return false;
        }
        if (!(raster.getSampleModel() instanceof SinglePixelPackedSampleModel sampleModel)) {
            return false;
        }
        return isContiguousArgbBank(raster.getDataBuffer(), width, height, sampleModel.getScanlineStride());
    }

    /**
     * The bank half of the fast-path test: one {@link DataBufferInt}, offset 0, exactly {@code width * height} ints
     * and a row stride equal to the width. Package-visible so a fixture can drive the multi-bank rejection even though
     * AWT refuses to build a {@link BufferedImage} whose raster has more than one bank.
     */
    static boolean isContiguousArgbBank(DataBuffer buffer, int width, int height, int scanlineStride) {
        if (!(buffer instanceof DataBufferInt ints)) {
            return false;
        }
        if (ints.getNumBanks() != 1 || ints.getOffset() != 0) {
            return false;
        }
        if ((long) ints.getData().length != (long) width * height) {
            return false;
        }
        return scanlineStride == width;
    }

    private static native long textureNative(int width, int height, int[] argb);

    private static native void freeTextureNative(long texture);

    // The JNI argument roots the alpha-data owner for the synchronous borrow (NativeObject.java:11-15).
    private static native int emitNative(long geometry, int cube, long texture, boolean forceCulling, boolean mirrored,
        float[] matrices, ByteBuffer output, Pixels owner);

    private static native int emitGroupNative(long geometry, int first, int length, long texture, boolean forceCulling,
        boolean mirrored, float[] matrices, ByteBuffer output, Pixels owner);

    private static native boolean samplesNative(long geometry, long texture, Pixels owner);
}
