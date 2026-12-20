package com.fox.ysmu.nativebridge;

import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.diagnostics.StorageTrace.Event;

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
    private final StorageTrace.Origin openTrace;

    public NativePlayerData(Path root) {
        openTrace = StorageTrace.capture();
        long handle = 0;
        try {
            if (!NativeLoader.moduleUsable("storage"))
                throw new IllegalStateException("Native preferences unavailable");
            handle = openNative(
                root.toAbsolutePath()
                    .normalize()
                    .toString());
            if (handle == 0) throw new IllegalStateException("Native preferences returned no owner");
            release = new Release(handle);
            cleanup = CLEANER.register(this, release);
        } catch (RuntimeException | Error failure) {
            if (handle != 0) releaseNative(handle);
            if (openTrace != null) openTrace.direct("db_open database=preferences path=local outcome=delivery_failed");
            throw failure;
        }
        // This JNI ABI delivers a handle without reporting whether schema creation occurred.
        if (openTrace != null) openTrace.direct("db_open database=preferences path=local");
    }

    private long handle() {
        if (release.handle == 0) throw new IllegalStateException("Preferences closed");
        return release.handle;
    }

    // Instance JNI receivers keep this owner strongly reachable throughout the borrow.
    public synchronized byte[] read(String player, int kind, String identity) {
        byte[] value;
        try {
            value = readNative(handle(), player, kind, identity);
        } catch (RuntimeException failure) {
            report(Event.DB_FAILED, "read");
            throw failure;
        }
        report(value == null ? Event.DB_MISSING : Event.DB_FOUND, "read");
        return value;
    }

    public synchronized byte[] put(String player, int kind, String identity, byte[] value, long updated,
        boolean first) {
        byte[] result;
        try {
            result = putNative(handle(), player, kind, identity, value, updated, first);
        } catch (RuntimeException failure) {
            // player_data.rs:216,409-411 may fail while returning the value after a successful commit.
            report(Event.DB_FAILED, "put");
            report(Event.DB_UNKNOWN, "put");
            throw failure;
        }
        report(Event.DB_COMMIT, "put");
        return result;
    }

    public synchronized Map<String, byte[]> page(String player, int kind, String after) {
        Map<String, byte[]> page;
        try {
            page = decodePage(ByteBuffer.wrap(pageNative(handle(), player, kind, after)));
        } catch (RuntimeException failure) {
            report(Event.DB_FAILED, "page");
            throw failure;
        }
        report(page.isEmpty() ? Event.DB_MISSING : Event.DB_FOUND, "page");
        return page;
    }

    private static void report(Event event, String operation) {
        var origin = StorageTrace.capture();
        if (origin != null) origin.reportDatabase(event, "preferences", operation, "local", null);
    }

    private static Map<String, byte[]> decodePage(ByteBuffer bytes) {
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
        if (release.handle == 0) return;
        cleanup.clean();
        if (openTrace != null) openTrace.direct("db_handle_close database=preferences path=local");
    }

    private static native long openNative(String root);

    private native byte[] readNative(long handle, String player, int kind, String identity);

    private native byte[] putNative(long handle, String player, int kind, String identity, byte[] value, long updated,
        boolean first);

    private native byte[] pageNative(long handle, String player, int kind, String after);

    private static native void releaseNative(long handle);
}
