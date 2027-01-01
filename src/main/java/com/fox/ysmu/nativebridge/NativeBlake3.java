package com.fox.ysmu.nativebridge;

import javax.annotation.Nullable;

/**
 * Upstream natives/Blake3.java:31-39,61-85 and util/BufferHash.java:12-25. The 1.7 reader owns heap arrays.
 * Feed bounded regions to the same native hasher without pinning a full model or copying it to a direct buffer.
 */
public final class NativeBlake3 {

    private static final String MODULE = "blake3";
    private static volatile boolean unavailable;
    private static volatile boolean segmentsUnavailable;

    private NativeBlake3() {}

    /** A declined call returns null. Only the staged file digest polls its owner's interrupt flag. */
    @Nullable
    public static byte[] computeHash(byte[] input, int offset, int length, boolean interruptible) {
        if (input == null || offset < 0 || length < 0 || offset > input.length - length || unavailable) return null;
        Thread owner = interruptible ? Thread.currentThread() : null;
        if ((owner != null && owner.isInterrupted()) || !NativeLoader.moduleUsable(MODULE)) return null;
        try {
            return checked(hashNative(input, offset, length, owner));
        } catch (UnsatisfiedLinkError missingOptionalEntry) {
            // ABI 3 libraries predating this entry continue serving their other modules.
            unavailable = true;
            return null;
        } catch (Throwable failure) {
            NativeLoader.onModuleFailure(MODULE, failure);
            return null;
        }
    }

    /** ModelHashCanonicalizer.java:36-56. Borrow the ordered source files and their encoded headers. */
    @Nullable
    public static byte[] computeHashSegments(byte[][] segments) {
        if (segments == null || segmentsUnavailable || !NativeLoader.moduleUsable(MODULE)) return null;
        try {
            return checked(hashSegmentsNative(segments));
        } catch (UnsatisfiedLinkError missingOptionalEntry) {
            segmentsUnavailable = true;
            return null;
        } catch (Throwable failure) {
            NativeLoader.onModuleFailure(MODULE, failure);
            return null;
        }
    }

    @Nullable
    private static byte[] checked(@Nullable byte[] result) {
        if (result != null && result.length != 32) throw new IllegalStateException("Invalid BLAKE3 output size");
        return result;
    }

    private static native byte[] hashNative(byte[] input, int offset, int length, @Nullable Thread interruptibleOwner);

    private static native byte[] hashSegmentsNative(byte[][] segments);
}
