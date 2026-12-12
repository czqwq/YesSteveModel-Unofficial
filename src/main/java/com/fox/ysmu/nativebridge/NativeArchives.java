package com.fox.ysmu.nativebridge;

import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Metadata-only ZIP owner with lazy member reads. Mirrors upstream codec/zip.cc:46-129,257-302,325-392;
 * Java keeps the host's bounded staging and path rules.
 */
public final class NativeArchives implements AutoCloseable {

    public record Entry(String name, long size, long crc, int method, int flags) {}

    private static final Cleaner CLEANER = Cleaner.create();

    private static final class Release implements Runnable {

        private long handle;

        private Release(long handle) {
            this.handle = handle;
        }

        @Override
        public synchronized void run() {
            if (handle != 0) {
                closeNative(handle);
                handle = 0;
            }
        }
    }

    private final Release release;
    private final Cleaner.Cleanable cleanup;

    private NativeArchives(Path path) {
        long handle = openZipNative(
            path.toAbsolutePath()
                .normalize()
                .toString());
        if (handle == 0) throw new IllegalStateException("Native ZIP returned no owner");
        try {
            release = new Release(handle);
            cleanup = CLEANER.register(this, release);
        } catch (RuntimeException | Error failure) {
            closeNative(handle);
            throw failure;
        }
    }

    /**
     * Returns null when the native module is absent or declines this archive; the bounded Java reader remains fallback.
     */
    public static NativeArchives open(Path path) {
        if (path == null || !NativeLoader.moduleUsable("archives")) return null;
        try {
            return new NativeArchives(path);
        } catch (LinkageError unavailable) {
            NativeLoader.onModuleFailure("archives", unavailable);
            return null;
        } catch (RuntimeException declined) {
            return null;
        }
    }

    public synchronized List<Entry> entries() {
        ByteBuffer bytes = ByteBuffer.wrap(entriesNative(release.handle))
            .order(ByteOrder.BIG_ENDIAN);
        int count = takeInt(bytes, "entry count");
        int archiveCount = takeInt(bytes, "archive entry count");
        if (count < 0 || count > 1_000_000 || archiveCount < count || archiveCount > 1_000_000)
            throw new IllegalStateException("Invalid native ZIP entry count");
        List<Entry> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int length = takeInt(bytes, "entry name length");
            if (length < 0 || length > bytes.remaining() - 16)
                throw new IllegalStateException("Invalid native ZIP entry name length");
            ByteBuffer nameBytes = bytes.slice();
            nameBytes.limit(length);
            bytes.position(bytes.position() + length);
            String name;
            try {
                name = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(nameBytes)
                    .toString();
            } catch (Exception invalid) {
                throw new IllegalStateException("Invalid native ZIP UTF-8 name", invalid);
            }
            long size = bytes.getLong();
            long crc = Integer.toUnsignedLong(bytes.getInt());
            int method = Short.toUnsignedInt(bytes.getShort());
            int flags = Short.toUnsignedInt(bytes.getShort());
            if (size < 0) throw new IllegalStateException("Invalid native ZIP size");
            result.add(new Entry(name, size, crc, method, flags));
        }
        if (bytes.hasRemaining()) throw new IllegalStateException("Trailing native ZIP metadata");
        if (archiveCount != count)
            throw new UnsupportedOperationException("ZIP contains directory entries; use the Java validator");
        return List.copyOf(result);
    }

    public synchronized byte[] extract(String name) {
        return extractNative(release.handle, name);
    }

    @Override
    public synchronized void close() {
        cleanup.clean();
    }

    private static int takeInt(ByteBuffer bytes, String what) {
        if (bytes.remaining() < Integer.BYTES) throw new IllegalStateException("Truncated native ZIP " + what);
        return bytes.getInt();
    }

    private static native long openZipNative(String path);

    // Instance receivers keep this JNI owner strongly reachable while native code borrows its file handle.
    private native byte[] entriesNative(long handle);

    private native byte[] extractNative(long handle, String name);

    private static native void closeNative(long handle);
}
