package com.fox.ysmu.nativebridge;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Old-DLL fallback fixture for the additive WebP entry.
 *
 * <p>
 * {@link NativeImages#encodeWebpAsPng} treats {@link UnsatisfiedLinkError} differently from a module failure: a DLL
 * built before the symbol existed must not disable the image module, it only latches {@code webpUnavailable} so every
 * WebP texture keeps the Java decoder while PNG decode/encode continue to use the same loaded DLL. Loading that older
 * DLL inside a Gradle JVM would mean carrying a second binary in the repository, so this fixture replaces only the JNI
 * call boundary with an encoder that throws the same error. The production catch/latch/module-state path under test is
 * unchanged; no behaviour is faked.
 *
 * <p>
 * Entered from {@code CatalogLifecycleCheck}, which already owns a Gradle task and loads {@link NativeImages}.
 */
public final class NativeWebpFallbackCheck {

    private static int passed;

    private NativeWebpFallbackCheck() {}

    public static void main(String[] args) {
        try {
            int count = run();
            System.out.println("NATIVE_WEBP_FALLBACK_RESULT pass=" + count + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.out.println("NATIVE_WEBP_FALLBACK_RESULT pass=" + passed + " fail=1");
            System.exit(1);
        }
    }

    /** Runs every check and returns the number that passed; throws {@link AssertionError} on the first failure. */
    public static int run() {
        passed = 0;
        if (!NativeLoader.moduleUsable("image")) {
            // The fallback under test only exists in the branch that calls a loaded DLL. A host without the image
            // module (unsupported platform, read-only game directory, ABI mismatch) is a legitimate Java-only setup;
            // the fixture is skipped rather than faked.
            System.out.println("SKIP native WebP fallback: the image module is not loaded on this host");
            return 0;
        }
        int[] pixels = { 0x11223344, 0x55667788, 0x99AABBCC, 0xDEADBEEF };
        byte[] pngBefore = NativeImages.encodePng(2, 2, pixels, 2);
        boolean moduleBefore = NativeLoader.moduleUsable("image");
        if (!moduleBefore) {
            System.out.println("SKIP native WebP fallback: the PNG call disabled the image module on this host");
            return 0;
        }

        AtomicInteger calls = new AtomicInteger();
        NativeImages.installWebpEncoderForTest((source, level) -> {
            calls.incrementAndGet();
            throw new UnsatisfiedLinkError(
                "ysmu_native: missing Java_com_fox_ysmu_nativebridge_NativeImages_encodeWebpAsPngNative");
        });
        try {
            check(
                NativeImages.encodeWebpAsPng(new byte[] { 1, 2, 3 }, 2) == null,
                "a missing optional WebP symbol falls back to the Java decoder");
            check(NativeImages.webpUnavailableForTest(), "the missing symbol latches webpUnavailable");
            check(calls.get() == 1, "the first WebP call reaches the missing symbol exactly once");

            check(
                NativeImages.encodeWebpAsPng(new byte[] { 4, 5, 6 }, 2) == null,
                "the latched path keeps returning null for WebP");
            check(calls.get() == 1, "the latched path no longer resolves the missing symbol");
            check(
                NativeLoader.moduleUsable("image") == moduleBefore,
                "the optional WebP miss does not disable the image module");

            byte[] pngAfter = NativeImages.encodePng(2, 2, pixels, 2);
            check(Arrays.equals(pngBefore, pngAfter), "PNG encoding is unchanged by the WebP symbol miss");
            if (pngAfter != null) {
                int[] decoded = NativeImages.decodePng(pngAfter);
                check(
                    decoded != null && decoded.length == 6 && decoded[0] == 2 && decoded[1] == 2
                        && decoded[2] == pixels[0]
                        && decoded[3] == pixels[1]
                        && decoded[4] == pixels[2]
                        && decoded[5] == pixels[3],
                    "the same DLL still round-trips PNG pixels after the WebP miss");
            }
        } finally {
            NativeImages.installWebpEncoderForTest(null);
        }
        check(!NativeImages.webpUnavailableForTest(), "restoring the seam clears the WebP latch");
        return passed;
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++;
        System.out.println("PASS " + label);
    }
}
