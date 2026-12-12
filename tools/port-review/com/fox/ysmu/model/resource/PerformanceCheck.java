package com.fox.ysmu.model.resource;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import javax.imageio.ImageIO;

import com.fox.ysmu.Config;
import com.fox.ysmu.nativebridge.NativeLoader;
import software.bernie.geckolib3.core.controller.EnginePerformanceCheck;

/** Independent old-algorithm pixel oracle and warmed, alternating same-process codec measurements. */
public final class PerformanceCheck {
    private static int passed;
    private static volatile byte[] sink;

    public static void main(String[] args) throws Exception {
        boolean saved = Config.ENABLE_RUST_NATIVE;
        try {
            Config.ENABLE_RUST_NATIVE = true;
            NativeLoader.ensureLoaded();
            check(NativeLoader.moduleUsable("image"), "packaged native image module is available");
            Random random = new Random(7193901);
            for (int[] shape : new int[][] { {1, 1}, {17, 3}, {256, 1}, {67, 79}, {256, 256} }) {
                byte[] rgba = new byte[shape[0] * shape[1] * 4 + 3];
                random.nextBytes(rgba);
                for (int i = 0; i < Math.min(256, rgba.length / 4); i++) {
                    rgba[i * 4] = (byte) i; rgba[i * 4 + 3] = (byte) i;
                }
                pixels(rgba, shape[0], shape[1], "synthetic " + shape[0] + "x" + shape[1]);
            }
            int corpus = 0;
            try (var files = Files.walk(Path.of("src/main/resources/assets/ysmu/builtin"))) {
                for (Path file : files.filter(p -> p.toString().endsWith(".png")).sorted().toList()) {
                    BufferedImage image = ImageIO.read(file.toFile());
                    if (image == null) continue;
                    int w = image.getWidth(), h = image.getHeight();
                    int[] argb = image.getRGB(0, 0, w, h, null, 0, w);
                    byte[] rgba = new byte[w * h * 4];
                    for (int i = 0; i < argb.length; i++) {
                        rgba[i * 4] = (byte) (argb[i] >>> 16); rgba[i * 4 + 1] = (byte) (argb[i] >>> 8);
                        rgba[i * 4 + 2] = (byte) argb[i]; rgba[i * 4 + 3] = (byte) (argb[i] >>> 24);
                    }
                    pixels(rgba, w, h, file.toString()); corpus++;
                }
            }
            check(corpus > 20, "built-in image corpus exercised: " + corpus);
            check(ModelImageConverter.rgbaToPng(null, 1, 1) == null, "null raw data declines");
            check(ModelImageConverter.rgbaToPng(new byte[3], 1, 1) == null, "truncated raw data declines");
            check(ModelImageConverter.rgbaToPng(new byte[4], -1, -1) == null, "negative dimensions decline");
            check(ModelImageConverter.rgbaToPng(new byte[4], Integer.MAX_VALUE, Integer.MAX_VALUE) == null,
                "dimension product cannot overflow admission");
            Config.ENABLE_RUST_NATIVE = true;
            for (int size : new int[] {256, 1024}) {
                byte[] rgba = new byte[size * size * 4];
                // Typical smoothly varying texture plus alpha detail; benchmark both on identical bytes.
                for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
                    int i = (y * size + x) * 4;
                    rgba[i] = (byte) x; rgba[i + 1] = (byte) y;
                    rgba[i + 2] = (byte) (x ^ y); rgba[i + 3] = (byte) ((x + y) % 5 == 0 ? 0 : 255);
                }
                benchmark(rgba, size);
            }
            EnginePerformanceCheck.run();
            System.out.println("PERFORMANCE_RESULT pass=" + passed + " fail=0 corpus=" + corpus);
        } finally { Config.ENABLE_RUST_NATIVE = saved; }
    }

    private static void pixels(byte[] rgba, int w, int h, String label) throws Exception {
        byte[] before = rgba.clone();
        byte[] expected = oldEncode(rgba, w, h);
        int[] reference = ImageIO.read(new ByteArrayInputStream(expected)).getRGB(0, 0, w, h, null, 0, w);
        for (boolean nativeOn : new boolean[] {true, false}) {
            Config.ENABLE_RUST_NATIVE = nativeOn;
            for (Class<?> bridge : new Class<?>[] {YSMBinarySerializer.class, RawYsmModelAdapter.class}) {
                Method method = bridge.getDeclaredMethod("convertRgbaToPng", byte[].class, int.class, int.class);
                method.setAccessible(true);
                byte[] actual = (byte[]) method.invoke(null, rgba, w, h);
                BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(actual));
                check(decoded.getWidth() == w && decoded.getHeight() == h
                    && Arrays.equals(reference, decoded.getRGB(0, 0, w, h, null, 0, w)),
                    bridge.getSimpleName() + " pixels native=" + nativeOn + " " + label);
                if (!nativeOn) check(Arrays.equals(expected, actual), "Java fallback retains encoded bytes " + label);
            }
        }
        check(Arrays.equals(before, rgba), "source bytes retained " + label);
    }

    private static byte[] oldEncode(byte[] rgba, int w, int h) throws Exception {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        int[] pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) pixels[i] = ((rgba[i * 4 + 3] & 255) << 24)
            | ((rgba[i * 4] & 255) << 16) | ((rgba[i * 4 + 1] & 255) << 8) | (rgba[i * 4 + 2] & 255);
        image.setRGB(0, 0, w, h, pixels, 0, w);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "PNG", out); return out.toByteArray();
        }
    }

    private static void benchmark(byte[] rgba, int size) throws Exception {
        for (int i = 0; i < 4; i++) { sink = oldEncode(rgba, size, size); sink = ModelImageConverter.rgbaToPng(rgba, size, size); }
        long[][] time = new long[2][7], alloc = new long[2][7];
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long id = Thread.currentThread().threadId();
        for (int trial = 0; trial < 7; trial++) for (int j = 0; j < 2; j++) {
            int mode = (j + trial) % 2;
            long bytes = bean.getThreadAllocatedBytes(id), start = System.nanoTime();
            sink = mode == 0 ? oldEncode(rgba, size, size) : ModelImageConverter.rgbaToPng(rgba, size, size);
            time[mode][trial] = System.nanoTime() - start;
            alloc[mode][trial] = bean.getThreadAllocatedBytes(id) - bytes;
        }
        for (int mode = 0; mode < 2; mode++) { Arrays.sort(time[mode]); Arrays.sort(alloc[mode]); }
        System.out.printf(Locale.ROOT, "PNG_BENCH size=%d old_ms=%.3f new_ms=%.3f speedup=%.3f old_bytes=%d new_bytes=%d%n",
            size, time[0][3] / 1e6, time[1][3] / 1e6, (double) time[0][3] / time[1][3], alloc[0][3], alloc[1][3]);
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        passed++;
    }
}
