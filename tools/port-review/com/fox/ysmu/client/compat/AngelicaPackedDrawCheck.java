package com.fox.ysmu.client.compat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

import net.minecraft.client.renderer.Tessellator;

import software.bernie.geckolib3.util.TessellatorRawAccess;

/** Compare both GTNHLib 0.11.58 layouts to the real 1.7 producer without GL or Angelica. */
public final class AngelicaPackedDrawCheck {

    private AngelicaPackedDrawCheck() {}

    public static void run() {
        if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) return;
        var random = new Random(34797);
        var v = new float[23];
        var buffer = ByteBuffer.allocateDirect(128).order(ByteOrder.nativeOrder());
        var tess = new Tessellator();
        tess.startDrawingQuads();
        for (int face = 0; face < 256; face++) {
            for (int i = 0; i < v.length; i++) v[i] = random.nextFloat() * 2 - 1;
            v[0] = -0F;
            float r = random.nextFloat(), g = random.nextFloat(), b = face / 100F, a = 1 - b;
            int light = random.nextInt();
            tess.setBrightness(light);
            tess.setColorRGBA_F(r, g, b, a);
            tess.setNormal(v[20], v[21], v[22]);
            for (int i = 0; i < 4; i++)
                tess.addVertexWithUV(v[i * 3], v[i * 3 + 1], v[i * 3 + 2], v[12 + i * 2], v[13 + i * 2]);
            int[] raw = TessellatorRawAccess.rawBuffer(tess);
            for (boolean full : new boolean[] { false, true }) {
                buffer.clear();
                AngelicaPackedDraw.writeQuad(buffer, full, light, v, r, g, b, a);
                buffer.flip();
                int[] order = full ? new int[] { 0, 1, 2, 5, 3, 4, 7, 6 } : new int[] { 0, 1, 2, 3, 4, 5, 6 };
                for (int i = 0; i < 4; i++) for (int slot : order)
                    if (buffer.getInt() != raw[face * 32 + i * 8 + slot])
                        throw new AssertionError("packed face " + face + " component " + slot + " expanded " + full);
                if (buffer.hasRemaining()) throw new AssertionError("unexpected stride");
            }
        }
        System.out.println("PACKED_VERTEX_RESULT layouts=2 vertices=2048 fail=0");
    }
}
