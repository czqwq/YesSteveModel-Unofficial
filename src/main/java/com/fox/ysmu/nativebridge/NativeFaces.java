package com.fox.ysmu.nativebridge;

import java.awt.image.BufferedImage;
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
    private static final Cleaner CLEANER = Cleaner.create();
    private static final ThreadLocal<Stream> STREAM = ThreadLocal.withInitial(Stream::new);

    private NativeFaces() {}

    public static final class Pixels implements AutoCloseable {

        private final long handle;
        private final Cleaner.Cleanable cleanup;

        public Pixels(BufferedImage image) {
            handle = textureNative(
                image.getWidth(),
                image.getHeight(),
                image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth()));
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
    }

    public static Stream transform(GeoCube cube, Matrix4f model, Matrix3f normal, Matrix4f clip, float[] coefficient,
        boolean mirrored, Pixels texture, boolean forceCulling) {
        Stream stream = STREAM.get();
        int needed = Math.multiplyExact(cube.nativeQuadCount, STRIDE * 4);
        if (stream.bytes.capacity() < needed) {
            stream.bytes = ByteBuffer.allocateDirect(needed)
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
        stream.count = emitNative(
            cube.nativeGeometry,
            cube.nativeCubeIndex,
            texture == null ? 0 : texture.handle(),
            forceCulling,
            mirrored,
            m,
            stream.bytes,
            texture);
        if (stream.count < 0 || stream.count > cube.nativeQuadCount)
            throw new IllegalStateException("Native face stream count is invalid");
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

    private static native long textureNative(int width, int height, int[] argb);

    private static native void freeTextureNative(long texture);

    // The JNI argument roots the alpha-data owner for the synchronous borrow (NativeObject.java:11-15).
    private static native int emitNative(long geometry, int cube, long texture, boolean forceCulling, boolean mirrored,
        float[] matrices, ByteBuffer output, Pixels owner);

    private static native boolean samplesNative(long geometry, long texture, Pixels owner);
}
