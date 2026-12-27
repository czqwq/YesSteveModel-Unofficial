package com.fox.ysmu.client.animation.molang;

import com.eliotlash.mclib.math.IValue;
import com.eliotlash.mclib.math.functions.Function;

/**
 * AdditionalMathBuiltins.java:66-71 uses STB's signed, seeded noise. 1.7.10 runs LWJGL 2, so
 * evaluate the same float operations here. Permutation and gradient mapping from Sean Barrett's
 * public domain stb_perlin.h (also in JoltPhysics/TestFramework/External/Perlin.cpp:8-144).
 */
public class PerlinNoiseFunction extends Function {

    public PerlinNoiseFunction(IValue[] values, String name) throws Exception {
        super(values, name);
    }

    @Override
    public int getRequiredArguments() {
        return 2;
    }

    @Override
    public double get() {
        int seed = (int) getArg(0);
        double x = getArg(1);
        // Function.getArg supplies zero for absent trailing coordinates.
        double y = getArg(2);
        double z = getArg(3);
        return noise(seed, x, y, z);
    }

    private static final int[] PERM = { 23, 125, 161, 52, 103, 117, 70, 37, 247, 101, 203, 169, 124, 126, 44, 123, 152,
        238, 145, 45, 171, 114, 253, 10, 192, 136, 4, 157, 249, 30, 35, 72, 175, 63, 77, 90, 181, 16, 96, 111, 133, 104,
        75, 162, 93, 56, 66, 240, 8, 50, 84, 229, 49, 210, 173, 239, 141, 1, 87, 18, 2, 198, 143, 57, 225, 160, 58, 217,
        168, 206, 245, 204, 199, 6, 73, 60, 20, 230, 211, 233, 94, 200, 88, 9, 74, 155, 33, 15, 219, 130, 226, 202, 83,
        236, 42, 172, 165, 218, 55, 222, 46, 107, 98, 154, 109, 67, 196, 178, 127, 158, 13, 243, 65, 79, 166, 248, 25,
        224, 115, 80, 68, 51, 184, 128, 232, 208, 151, 122, 26, 212, 105, 43, 179, 213, 235, 148, 146, 89, 14, 195, 28,
        78, 112, 76, 250, 47, 24, 251, 140, 108, 186, 190, 228, 170, 183, 139, 39, 188, 244, 246, 132, 48, 119, 144,
        180, 138, 134, 193, 82, 182, 120, 121, 86, 220, 209, 3, 91, 241, 149, 85, 205, 150, 113, 216, 31, 100, 41, 164,
        177, 214, 153, 231, 38, 71, 185, 174, 97, 201, 29, 95, 7, 92, 54, 254, 191, 118, 34, 221, 131, 11, 163, 99, 234,
        81, 227, 147, 156, 176, 17, 142, 69, 12, 110, 62, 27, 255, 0, 194, 59, 116, 242, 252, 19, 21, 187, 53, 207, 129,
        64, 135, 61, 40, 167, 237, 102, 223, 106, 159, 197, 189, 215, 137, 36, 32, 22, 5, };

    private static final int[] GRADIENTS = { 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 0, 9, 1, 11, 0, 1, 2, 3, 4, 5, 6, 7,
        8, 9, 10, 11, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 0, 1, 2, 3, 4, 5, 6,
        7, 8, 9, 10, 11 };

    public static double noise(int seed, double x, double y, double z) {
        return sample(seed, (float) x, (float) y, (float) z);
    }

    private static float sample(int seed, float x, float y, float z) {
        int ix = (int) Math.floor(x);
        int iy = (int) Math.floor(y);
        int iz = (int) Math.floor(z);
        x -= ix;
        y -= iy;
        z -= iz;
        int a = PERM[(ix + seed) & 255] + iy;
        int b = PERM[(ix + seed + 1) & 255] + iy;
        float v = fade(y);
        float w = fade(z);
        float left = lerp(column(a, iz, x, y, z, w), column(a + 1, iz, x, y - 1, z, w), v);
        float right = lerp(column(b, iz, x - 1, y, z, w), column(b + 1, iz, x - 1, y - 1, z, w), v);
        return lerp(left, right, fade(x));
    }

    private static float column(int row, int iz, float x, float y, float z, float w) {
        int base = PERM[row & 255] + iz;
        return lerp(gradient(base, x, y, z), gradient(base + 1, x, y, z - 1), w);
    }

    private static float gradient(int index, float x, float y, float z) {
        int g = GRADIENTS[PERM[index & 255] & 63];
        float a = g < 8 ? x : y;
        float b = g < 4 ? y : z;
        return ((g & 1) == 0 ? a : -a) + ((g & 2) == 0 ? b : -b);
    }

    private static float fade(float t) {
        return ((t * 6 - 15) * t + 10) * t * t * t;
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }
}
