package com.fox.ysmu.nativebridge;

import java.lang.ref.Cleaner;

/**
 * One-way cooperative cancellation token. Upstream modules/core/src/cancellation.h:6-16 and
 * modules/lib-jni/src/handle/cancellation.cc:8-26 use a shared atomic state retained by each consumer.
 */
public final class NativeCancellation implements AutoCloseable {

    private static final Cleaner CLEANER = Cleaner.create();

    private static final class Release implements Runnable {

        private long handle;

        private Release(long handle) {
            this.handle = handle;
        }

        @Override
        public synchronized void run() {
            if (handle != 0) {
                releaseNative(handle);
                handle = 0;
            }
        }
    }

    private final Release release;
    private final Cleaner.Cleanable cleanup;

    public NativeCancellation() {
        if (!NativeLoader.moduleUsable("cancellation"))
            throw new IllegalStateException("Native cancellation unavailable");
        long handle = createNative();
        if (handle == 0) throw new IllegalStateException("Native cancellation returned no owner");
        try {
            release = new Release(handle);
            cleanup = CLEANER.register(this, release);
        } catch (RuntimeException | Error failure) {
            releaseNative(handle);
            throw failure;
        }
    }

    public synchronized void request() {
        if (release.handle == 0) return;
        requestNative(release.handle);
    }

    public synchronized boolean isRequested() {
        return release.handle != 0 && queryNative(release.handle) == 1;
    }

    @Override
    public synchronized void close() {
        cleanup.clean();
    }

    // Instance JNI receivers keep the Java owner strongly reachable for the complete native borrow.
    private static native long createNative();

    private native boolean requestNative(long handle);

    private native int queryNative(long handle);

    private static native void releaseNative(long handle);
}
