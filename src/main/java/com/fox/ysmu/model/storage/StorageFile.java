package com.fox.ysmu.model.storage;

import java.io.Closeable;
import java.io.IOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.diagnostics.StorageTrace.Event;

/**
 * StorageFileChannel:45-89 and FileImageSource:35-53, adapted to the streams and whole-file reads used here.
 * The trace overlay is visible in captures. Keep the target a fixed label instead of a filesystem path.
 */
public final class StorageFile<T extends Closeable> implements Closeable {

    public enum Target {
        MODEL,
        INDEX,
        CACHE,
        PREVIEW,
        MAINTENANCE
    }

    @FunctionalInterface
    public interface Opener<T> {

        T open() throws IOException;
    }

    private final StorageTrace.Origin trace;
    private final String operation;
    private final Target target;
    private final T delegate;
    private boolean closed;

    private StorageFile(StorageTrace.Origin trace, String operation, Target target, T delegate) {
        this.trace = trace;
        this.operation = operation;
        this.target = target;
        this.delegate = delegate;
    }

    public static byte[] readAllBytes(Path file, Target target) throws IOException {
        var trace = StorageTrace.capture();
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException | RuntimeException failure) {
            StorageTrace.report(trace, Event.FILE_READ_FAILED, "file", target);
            throw failure;
        }
        StorageTrace.report(trace, Event.FILE_READ, "file", target);
        return bytes;
    }

    @FunctionalInterface
    public interface Verifier {

        boolean verify(SeekableByteChannel input) throws IOException;
    }

    /** Preserve one FILE_READ event per cache verification even when it takes many block reads. */
    public static boolean verify(Path file, Target target, Verifier verifier) throws IOException {
        var trace = StorageTrace.capture();
        boolean valid;
        try (var input = Files.newByteChannel(file)) {
            valid = verifier.verify(input);
        } catch (IOException | RuntimeException failure) {
            StorageTrace.report(trace, Event.FILE_READ_FAILED, "file", target);
            throw failure;
        }
        StorageTrace.report(trace, Event.FILE_READ, "file", target);
        return valid;
    }

    /** One whole-file read for tracing, including close. The caller owns the digest and scratch buffer. */
    public static void updateDigest(Path file, Target target, MessageDigest digest, byte[] buffer) throws IOException {
        if (buffer.length == 0) throw new IllegalArgumentException("Empty digest buffer");
        var trace = StorageTrace.capture();
        try (var input = Files.newInputStream(file)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        } catch (IOException | RuntimeException failure) {
            StorageTrace.report(trace, Event.FILE_READ_FAILED, "file", target);
            throw failure;
        }
        StorageTrace.report(trace, Event.FILE_READ, "file", target);
    }

    public static <T extends Closeable> StorageFile<T> open(String operation, Target target, Opener<T> opener)
        throws IOException {
        var trace = StorageTrace.capture();
        T delegate;
        try {
            delegate = opener.open();
        } catch (IOException | RuntimeException failure) {
            StorageTrace.report(trace, Event.FILE_OPEN_FAILED, operation, target);
            throw failure;
        }
        StorageTrace.report(trace, Event.FILE_OPEN, operation, target);
        return new StorageFile<>(trace, operation, target, delegate);
    }

    public T stream() {
        return delegate;
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        try {
            delegate.close();
        } catch (IOException | RuntimeException failure) {
            StorageTrace.report(trace, Event.FILE_CLOSE_FAILED, operation, target);
            throw failure;
        }
        StorageTrace.report(trace, Event.FILE_CLOSE, operation, target);
    }
}
