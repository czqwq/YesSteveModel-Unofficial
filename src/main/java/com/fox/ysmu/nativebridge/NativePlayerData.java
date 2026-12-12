package com.fox.ysmu.nativebridge;

import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Upstream natives/storage/NativePlayerData.java and storage/player_data.cc:24-146. */
public final class NativePlayerData implements AutoCloseable {

    private static final Cleaner CLEANER = Cleaner.create();

    private static final class Release implements Runnable {

        private long handle;

        Release(long handle) {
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

    public NativePlayerData(Path root) {
        if (!NativeLoader.moduleUsable("storage")) throw new IllegalStateException("Native preferences unavailable");
        long handle = openNative(
            root.toAbsolutePath()
                .normalize()
                .toString());
        if (handle == 0) throw new IllegalStateException("Native preferences returned no owner");
        try {
            release = new Release(handle);
            cleanup = CLEANER.register(this, release);
        } catch (RuntimeException | Error failure) {
            releaseNative(handle);
            throw failure;
        }
    }

    private long handle() {
        if (release.handle == 0) throw new IllegalStateException("Preferences closed");
        return release.handle;
    }

    // Instance JNI receivers keep this owner strongly reachable throughout the borrow.
    public synchronized byte[] read(String player, int kind, String identity) {
        return readNative(handle(), player, kind, identity);
    }

    public synchronized byte[] put(String player, int kind, String identity, byte[] value, long updated,
        boolean first) {
        return putNative(handle(), player, kind, identity, value, updated, first);
    }

    public synchronized Map<String, byte[]> page(String player, int kind, String after) {
        ByteBuffer bytes = ByteBuffer.wrap(pageNative(handle(), player, kind, after));
        int count = bytes.getInt();
        if (count < 0 || count > 64) throw new IllegalStateException("Invalid preference page");
        Map<String, byte[]> result = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            String identity = text(bytes);
            int size = bytes.getInt();
            if (size < 0 || size > bytes.remaining()) throw new IllegalStateException("Invalid preference value");
            byte[] value = new byte[size];
            bytes.get(value);
            if (result.put(identity, value) != null) throw new IllegalStateException("Duplicate preference key");
        }
        if (bytes.hasRemaining()) throw new IllegalStateException("Trailing preference page");
        return result;
    }

    private static String text(ByteBuffer bytes) {
        int length = bytes.getInt();
        if (length < 0 || length > bytes.remaining()) throw new IllegalStateException("Invalid preference identity");
        ByteBuffer part = bytes.slice();
        part.limit(length);
        bytes.position(bytes.position() + length);
        try {
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .decode(part)
                .toString();
        } catch (Exception failure) {
            throw new IllegalStateException("Invalid preference UTF-8", failure);
        }
    }

    @Override
    public synchronized void close() {
        cleanup.clean();
    }

    private static native long openNative(String root);

    private native byte[] readNative(long handle, String player, int kind, String identity);

    private native byte[] putNative(long handle, String player, int kind, String identity, byte[] value, long updated,
        boolean first);

    private native byte[] pageNative(long handle, String player, int kind, String after);

    private static native void releaseNative(long handle);
}
