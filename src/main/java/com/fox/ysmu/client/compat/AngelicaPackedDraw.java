package com.fox.ysmu.client.compat;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import net.minecraft.client.renderer.Tessellator;

import org.lwjgl.opengl.GL11;

import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.geo.IGeoRenderer;
import software.bernie.geckolib3.geo.material.MaterialDrawSession;
import software.bernie.geckolib3.util.GeoStats;
import software.bernie.geckolib3.util.TessellatorRawAccess;

/**
 * Optional 1.7 HUD vertex writer (native render_impl.inc:29-35,65-87). Angelica 2.2.46
 * TessellatorStreamingDrawer.java:110-161,252-265 accepts already packed GTNHLib vertices.
 * Only bypass the immediate path of ModelPartBatcher.java:853-893, never capture or replay.
 */
public final class AngelicaPackedDraw implements MaterialDrawSession.PackedDraw {

    private static final String ANGELICA = "com.gtnewhorizons.angelica.";
    private static final String RENDERER = "com.gtnewhorizon.gtnhlib.client.renderer.";
    private static final MethodType BOOLEAN = MethodType.methodType(boolean.class);
    private static AngelicaPackedDraw instance = resolve();

    private final MethodHandle submit, expanded, brightness, vanilla, capturing, intercept, recording, exitCapture,
        batching, flattened;
    private final int compactFlags, fullFlags;
    private ByteBuffer buffer;
    private boolean full;
    private int light;

    private static AngelicaPackedDraw resolve() {
        if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) return null;
        try {
            return new AngelicaPackedDraw();
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            return null;
        }
    }

    private static Class<?> optional(String name) throws ClassNotFoundException {
        return Class.forName(name, false, AngelicaPackedDraw.class.getClassLoader());
    }

    private AngelicaPackedDraw() throws ReflectiveOperationException {
        var lookup = MethodHandles.publicLookup();
        var drawer = optional(ANGELICA + "glsm.streaming.TessellatorStreamingDrawer");
        submit = lookup.findStatic(
            drawer,
            "drawPacked",
            MethodType.methodType(void.class, ByteBuffer.class, int.class, int.class, int.class));
        var config = optional(ANGELICA + "glsm.hooks.GLSMConfig");
        expanded = lookup.findStaticGetter(config, "expandVertexFormats", boolean.class);
        brightness = lookup.findStatic(config, "packedLastBrightness", MethodType.methodType(int.class));
        var manager = optional(RENDERER + "TessellatorManager");
        vanilla = lookup.findStatic(manager, "getVanillaTessellator", MethodType.methodType(Tessellator.class));
        capturing = lookup.findStatic(manager, "isCurrentlyCapturing", BOOLEAN);
        intercept = lookup
            .findStatic(manager, "shouldInterceptDraw", MethodType.methodType(boolean.class, Tessellator.class));
        var gl = optional(ANGELICA + "glsm.GLStateManager");
        recording = lookup.findStatic(gl, "isRecordingDisplayList", BOOLEAN);
        exitCapture = lookup.findStatic(gl, "isExitCaptureActive", BOOLEAN);
        var batcher = optional(ANGELICA + "rendering.tesr.ModelPartBatcher");
        batching = lookup.findVirtual(batcher, "isActive", BOOLEAN)
            .bindTo(
                batcher.getField("INSTANCE")
                    .get(null));
        flattened = lookup.findStatic(optional(ANGELICA + "rendering.tesr.FlattenedItemLighting"), "applies", BOOLEAN);
        var formats = optional(RENDERER + "vertex.DefaultVertexFormat");
        compactFlags = layout(formats, 28, "POSITION", "TEXTURE", "COLOR", "NORMAL");
        fullFlags = layout(formats, 32, "POSITION", "COLOR", "TEXTURE", "LIGHT", "NORMAL");
    }

    // DefaultVertexFormat.java:107-124. A matching stride alone cannot establish attribute order.
    private static int layout(Class<?> formats, int stride, String... names) throws ReflectiveOperationException {
        Object format = formats.getField(String.join("_", names))
            .get(null);
        Class<?> type = format.getClass();
        int flags = (int) type.getMethod("getVertexFlags")
            .invoke(format);
        Object[] all = (Object[]) formats.getField("ALL_FORMATS")
            .get(null);
        Object[] elements = (Object[]) type.getField("elementsArray")
            .get(format);
        if (all[flags] != format || type.getField("vertexSize")
            .getInt(format) != stride || elements.length != names.length)
            throw new IllegalArgumentException("Unexpected vertex format");
        for (int i = 0; i < names.length; i++) {
            if (elements[i] != formats.getField(names[i] + "_ELEMENT")
                .get(null)) throw new IllegalArgumentException("Unexpected vertex order");
        }
        return flags;
    }

    /** Called after flushing host vertices. Only the outer HUD draw borrows this render-thread buffer. */
    public static AngelicaPackedDraw begin(Tessellator tess) {
        AngelicaPackedDraw writer = instance;
        if (writer == null || !TessellatorRawAccess.offsetsZero(tess)) return null;
        try {
            if (tess != (Tessellator) writer.vanilla.invokeExact() || (boolean) writer.capturing.invokeExact()
                || (boolean) writer.intercept.invokeExact(tess)
                || (boolean) writer.recording.invokeExact()
                || (boolean) writer.exitCapture.invokeExact()
                || (boolean) writer.batching.invokeExact()
                || (boolean) writer.flattened.invokeExact()
                || !AngelicaCompat.unshaded()) return null;
            writer.full = (boolean) writer.expanded.invokeExact();
            if (writer.buffer == null) writer.buffer = ByteBuffer.allocateDirect(512 * 1024)
                .order(ByteOrder.nativeOrder());
            writer.buffer.clear();
            return writer;
        } catch (Throwable failure) {
            disable(failure);
            return null;
        }
    }

    /** Read Angelica's exact default after the segment applied its lightmap coordinates. */
    @Override
    public boolean beginRun() {
        if (instance == null) return false;
        try {
            if (full) light = (int) brightness.invokeExact();
            return true;
        } catch (Throwable failure) {
            disable(failure);
            return false;
        }
    }

    @Override
    public boolean hasRoom() {
        return buffer.remaining() >= 4 * (full ? 32 : 28);
    }

    @Override
    public void quad(float[] v, float r, float g, float b, float a) {
        writeQuad(buffer, full, light, v, r, g, b, a);
    }

    static void writeQuad(ByteBuffer out, boolean full, int light, float[] v, float r, float g, float b, float a) {
        int color = IGeoRenderer.colorChannel(r) | IGeoRenderer.colorChannel(g) << 8
            | IGeoRenderer.colorChannel(b) << 16
            | IGeoRenderer.colorChannel(a) << 24;
        int normal = ((int) (v[20] * 127f) & 255) | ((int) (v[21] * 127f) & 255) << 8
            | ((int) (v[22] * 127f) & 255) << 16;
        for (int i = 0; i < 4; i++) {
            // Tessellator.addVertex adds a positive zero translation even to negative zero.
            out.putFloat(v[3 * i] + 0f)
                .putFloat(v[3 * i + 1] + 0f)
                .putFloat(v[3 * i + 2] + 0f);
            if (full) out.putInt(color);
            out.putFloat(v[12 + 2 * i])
                .putFloat(v[13 + 2 * i]);
            out.putInt(full ? light : color)
                .putInt(normal);
        }
    }

    @Override
    public void flush() {
        if (buffer.position() == 0) return;
        buffer.flip();
        int count = buffer.remaining() / (full ? 32 : 28);
        int flags = full ? fullFlags : compactFlags;
        try {
            GeoStats.noteFlush();
            submit.invokeExact(buffer, GL11.GL_QUADS, flags, count);
        } catch (Throwable failure) {
            // The driver may already have consumed this run. Never submit it twice.
            disable(failure);
        } finally {
            buffer.clear();
        }
    }

    private static void disable(Throwable failure) {
        if (failure instanceof Error error && !(failure instanceof LinkageError)) throw error;
        instance = null;
        ysmu.LOG.warn("Angelica packed HUD draw unavailable, using Tessellator for subsequent runs", failure);
    }
}
