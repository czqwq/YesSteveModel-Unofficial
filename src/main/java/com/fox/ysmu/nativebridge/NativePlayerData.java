package com.fox.ysmu.nativebridge;

import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
                try {
                    releaseNative(handle);
                } catch (UnsatisfiedLinkError missing) {
                    throw unavailable(missing);
                } finally {
                    handle = 0;
                }
            }
        }
    }

    private final Release release;
    private final Cleaner.Cleanable cleanup;
    private final StorageTrace.Origin openTrace;
    private final String location;
    private boolean patchSupported = true;
    private boolean roamingPageSupported = true;

    public NativePlayerData(Path root) {
        this(root, false);
    }

    public NativePlayerData(Path root, boolean global) {
        // NativeBusinessObject.java:144-186. Trace only the region, never the user's filesystem path.
        location = global ? "global" : "local";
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
            if (handle != 0) {
                try {
                    releaseNative(handle);
                } catch (RuntimeException | LinkageError cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            if (openTrace != null)
                openTrace.direct("db_open database=preferences path=" + location + " outcome=delivery_failed");
            if (failure instanceof UnsatisfiedLinkError missing) throw unavailable(missing);
            throw failure;
        }
        // This JNI ABI delivers a handle without reporting whether schema creation occurred.
        if (openTrace != null) openTrace.direct("db_open database=preferences path=" + location);
    }

    private long handle() {
        if (release.handle == 0) throw new IllegalStateException("Preferences closed");
        return release.handle;
    }

    // Missing base JNI symbols disable only player preferences. A malformed row or busy database
    // must not disable the native storage module for other owners in this process.
    private static IllegalStateException unavailable(UnsatisfiedLinkError missing) {
        NativeLoader.onModuleFailure("storage", missing);
        return new IllegalStateException("Native preferences unavailable in this library", missing);
    }

    // Instance JNI receivers keep this owner strongly reachable throughout the borrow.
    public synchronized byte[] read(String player, int kind, String identity) {
        byte[] value;
        try {
            value = readNative(handle(), player, kind, identity);
        } catch (UnsatisfiedLinkError missing) {
            report(Event.DB_DELIVERY, "read");
            throw unavailable(missing);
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
        } catch (UnsatisfiedLinkError missing) {
            report(Event.DB_DELIVERY, "put");
            throw unavailable(missing);
        } catch (RuntimeException failure) {
            // player_data.rs may fail while returning the value after a successful commit.
            report(Event.DB_FAILED, "put");
            report(Event.DB_UNKNOWN, "put");
            throw failure;
        }
        report(Event.DB_COMMIT, "put");
        return result;
    }

    /**
     * player_data.cc:490-523 performs PATCH inside one writer transaction. ABI 3 libraries predating this
     * optional entry point can still run the old preference path. A database error must never retry as a replace.
     */
    public synchronized boolean tryPatch(String player, String identity, byte[] patch, long updated) {
        long owner = handle();
        if (!patchSupported) return false;
        try {
            patchNative(owner, player, identity, patch, updated);
        } catch (UnsatisfiedLinkError missing) {
            patchSupported = false;
            return false;
        } catch (RuntimeException failure) {
            report(Event.DB_FAILED, "patch");
            throw failure;
        }
        report(Event.DB_COMMIT, "patch");
        return true;
    }

    public synchronized Map<String, byte[]> page(String player, int kind, String after) {
        Map<String, byte[]> page;
        try {
            page = decodePage(ByteBuffer.wrap(pageNative(handle(), player, kind, after)));
        } catch (UnsatisfiedLinkError missing) {
            report(Event.DB_DELIVERY, "page");
            throw unavailable(missing);
        } catch (RuntimeException failure) {
            report(Event.DB_FAILED, "page");
            throw failure;
        }
        report(page.isEmpty() ? Event.DB_MISSING : Event.DB_FOUND, "page");
        return page;
    }

    /** NativePlayerData.java:185-199. Donor pages contain model IDs only, bounded on both sides. */
    public synchronized List<String> pageRoaming(String player, String after, String before) {
        if (roamingPageSupported) {
            try {
                var bytes = ByteBuffer.wrap(pageRoamingNative(handle(), player, after, before));
                int count = bytes.getInt();
                if (count < 0 || count > 64) throw new IllegalStateException("Invalid roaming page");
                var results = new ArrayList<String>(count);
                for (int i = 0; i < count; i++) results.add(text(bytes));
                if (bytes.hasRemaining()) throw new IllegalStateException("Trailing roaming identities");
                report(results.isEmpty() ? Event.DB_MISSING : Event.DB_FOUND, "pageRoaming");
                return results;
            } catch (UnsatisfiedLinkError missing) {
                roamingPageSupported = false;
            } catch (RuntimeException failure) {
                report(Event.DB_FAILED, "pageRoaming");
                throw failure;
            }
        }
        // Older ABI 3 libraries can seek after a key, but can only return whole rows.
        return page(player, 0, after).keySet()
            .stream()
            .filter(identity -> identity.compareTo(before) < 0)
            .toList();
    }

    private void report(Event event, String operation) {
        var origin = StorageTrace.capture();
        if (origin != null) origin.reportDatabase(event, "preferences", operation, location, null);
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
        if (openTrace != null) openTrace.direct("db_handle_close database=preferences path=" + location);
    }

    private static native long openNative(String root);

    private native byte[] readNative(long handle, String player, int kind, String identity);

    private native byte[] putNative(long handle, String player, int kind, String identity, byte[] value, long updated,
        boolean first);

    private native void patchNative(long handle, String player, String identity, byte[] patch, long updated);

    private native byte[] pageNative(long handle, String player, int kind, String after);

    private native byte[] pageRoamingNative(long handle, String player, String after, String before);

    private static native void releaseNative(long handle);
}
