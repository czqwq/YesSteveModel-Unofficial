package com.fox.ysmu.nativebridge;

import java.io.IOException;
import java.io.InterruptedIOException;

import com.fox.ysmu.nativebridge.NativeCacheIndex.UnavailableException;
import com.fox.ysmu.util.DirectoryAccess.ObservedDirectory;

/**
 * Optional ABI 3 process registration for one physical cache root. See NativeCoordination.java:10-41 and
 * CacheRootCoordinator.java:188-232,341-388. The owner excludes local file access during cleanup and drains
 * existing users before closing. A failed restoration keeps admission held until close.
 */
public final class NativeCacheCoordinator implements AutoCloseable {

    private static final String MODULE = "cache_index";
    private final ObservedDirectory root;
    private volatile long handle;
    private volatile boolean failed;

    public NativeCacheCoordinator(ObservedDirectory root) throws IOException {
        this.root = root;
        if (!NativeLoader.moduleUsable(MODULE)) throw new UnavailableException(null);
        try {
            // The native attempt waits for one bounded admission interval. Retry only ordinary contention.
            do {
                checkInterrupted();
                root.verify();
                handle = openNative(
                    root.label()
                        .toString());
            } while (handle == 0);
            checkInterrupted();
            root.verify();
        } catch (LinkageError missing) {
            close();
            throw unavailable(missing);
        } catch (IllegalStateException failure) {
            close();
            throw new IOException("Cache registration failed", failure);
        } catch (IOException | RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private static UnavailableException unavailable(LinkageError missing) {
        NativeLoader.onModuleFailure(MODULE, missing);
        return new UnavailableException(missing);
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread()
            .isInterrupted()) throw new InterruptedIOException("Cache registration interrupted");
    }

    // RemoteUsageBuffer.java:23-52. A client tick must not wait on the JNI cleanup or recovery window.
    // Operations using the handle still synchronize with close.
    public boolean active() {
        return handle != 0 && !failed;
    }

    /** A competing process leaves our SHARED protection intact and returns false. */
    public synchronized boolean beginCleanup() throws IOException {
        if (!active()) throw new IOException("Cache registration unavailable");
        checkInterrupted();
        boolean acquired;
        try {
            root.verify();
            acquired = beginNative(handle);
        } catch (LinkageError missing) {
            failed = true;
            throw unavailable(missing);
        } catch (IllegalStateException failure) {
            failed = true;
            throw new IOException("Cannot acquire cache cleanup window", failure);
        } catch (IOException | RuntimeException | Error failure) {
            failed = true;
            throw failure;
        }
        if (Thread.currentThread()
            .isInterrupted()) {
            if (acquired) endCleanup();
            throw new InterruptedIOException("Cache cleanup interrupted");
        }
        return acquired;
    }

    /** Recovery has its own wait budget and must complete even when the caller has been interrupted. */
    public synchronized void endCleanup() throws IOException {
        if (!active()) throw new IOException("Cache registration unavailable");
        try {
            root.verify();
            endNative(handle);
        } catch (LinkageError missing) {
            failed = true;
            throw unavailable(missing);
        } catch (IllegalStateException failure) {
            failed = true;
            throw new IOException("Cache consumer protection restoration failed", failure);
        } catch (IOException | RuntimeException | Error failure) {
            failed = true;
            throw failure;
        }
    }

    @Override
    public synchronized void close() {
        if (handle == 0) return;
        try {
            closeNative(handle);
        } catch (LinkageError | IllegalStateException failure) {
            NativeLoader.onModuleFailure(MODULE, failure);
        } finally {
            handle = 0;
        }
    }

    private static native long openNative(String root);

    private static native boolean beginNative(long handle);

    private static native void endNative(long handle);

    private static native void closeNative(long handle);
}
