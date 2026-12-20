package com.fox.ysmu.client.model;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

import javax.annotation.Nullable;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.util.Md5Utils;
import com.fox.ysmu.util.ThreadTools;

/**
 * BakedModelCache.java:55-94,103-135 and AnimationInputStore.java:98-130,147-183. The global bake index
 * points at immutable, typed data. No shared path is ever passed to the instance cache's ObjectInputStream.
 * The port's mesh is independent of texture pixels (MaterialDrawSession classifies faces at draw time).
 */
record SharedBakeCache(String scope, String key, String version, String container) {

    static final int LIMIT = 64 * 1024 * 1024;
    // DerivedStorageWork.java:25-26,65-90. Reuse the port's I/O pool, with bounded, non-blocking admission.
    private static final Semaphore WRITES = new Semaphore(16);

    static SharedBakeCache of(String scope, String version, String identity, String target, String input) {
        MessageDigest digest = sha256();
        for (String part : new String[] { scope, version, identity, target, input }) {
            byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
            digest.update(
                ByteBuffer.allocate(Integer.BYTES)
                    .putInt(bytes.length)
                    .array());
            digest.update(bytes);
        }
        return new SharedBakeCache(scope, Md5Utils.toHexString(digest.digest()), version, identity);
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Nullable
    <T> T load(Reader<T> reader) {
        var trace = ResourceTrace.client();
        byte[] bytes;
        try (var binding = StorageTrace.use(trace)) {
            bytes = GlobalCache.read(Role.BAKE, scope, key, version, LIMIT);
        }
        String event = GlobalCache.GEOMETRY.equals(scope) ? "geometry_cache_load" : "animation_set_load";
        if (bytes == null) {
            ResourceTrace.info(trace, event, key, "miss");
            return null;
        }
        try {
            T value = decode(bytes, reader);
            ResourceTrace.info(trace, event, key, "success");
            return value;
        } catch (IOException | RuntimeException invalid) {
            ResourceTrace.error(trace, event, key, invalid);
            return null;
        }
    }

    void store(Writer writer) {
        var trace = ResourceTrace.client();
        String event = GlobalCache.GEOMETRY.equals(scope) ? "geometry_cache_write" : "animation_set_write";
        if (!WRITES.tryAcquire()) {
            ResourceTrace.info(trace, event, key, "rejected");
            return;
        }
        boolean accepted = false;
        try {
            // A GeoModel becomes mutable on publication. Only the snapshot can outlive this loader call.
            byte[] snapshot = encode(writer);
            ThreadTools.THREAD_POOL.execute(() -> {
                try (var binding = StorageTrace.use(trace)) {
                    boolean committed = GlobalCache.publishBytes(Role.BAKE, scope, key, version, snapshot, container);
                    ResourceTrace.info(trace, event, key, committed ? "committed" : "failed");
                } finally {
                    WRITES.release();
                }
            });
            accepted = true;
        } catch (RejectedExecutionException closed) {
            ResourceTrace.info(trace, event, key, "rejected");
        } catch (IOException | RuntimeException failure) {
            ResourceTrace.error(trace, event, key, failure);
        } finally {
            if (!accepted) WRITES.release();
        }
    }

    byte[] encode(Writer writer) throws IOException {
        var bytes = new ByteArrayOutputStream(8192) {

            @Override
            public synchronized void write(int value) {
                if (count >= LIMIT) throw new IllegalArgumentException("Oversize bake");
                super.write(value);
            }

            @Override
            public synchronized void write(byte[] buffer, int offset, int length) {
                if (length > LIMIT - count) throw new IllegalArgumentException("Oversize bake");
                super.write(buffer, offset, length);
            }
        };
        try (var out = new DataOutputStream(bytes)) {
            out.writeUTF(scope);
            out.writeUTF(version);
            out.writeUTF(key);
            writer.write(out);
        }
        return bytes.toByteArray();
    }

    <T> T decode(byte[] bytes, Reader<T> reader) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (bytes.length > LIMIT || !scope.equals(in.readUTF())
                || !version.equals(in.readUTF())
                || !key.equals(in.readUTF())) throw new IOException("Mismatched bake identity");
            T value = reader.read(in);
            if (in.available() != 0) throw new IOException("Trailing bake data");
            return value;
        }
    }

    static int count(DataInputStream in, int maximum, int minimumBytes) throws IOException {
        int value = in.readInt();
        if (value < 0 || value > maximum || value > in.available() / minimumBytes)
            throw new IOException("Invalid bake count");
        return value;
    }

    static String readText(DataInputStream in, int maximum) throws IOException {
        byte[] text = new byte[count(in, maximum, 1)];
        in.readFully(text);
        return StandardCharsets.UTF_8.newDecoder()
            .decode(ByteBuffer.wrap(text))
            .toString();
    }

    static void writeText(DataOutputStream out, String text, int maximum) throws IOException {
        if (text.length() > maximum) throw new IOException("Oversize bake text");
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maximum) throw new IOException("Oversize bake text");
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    interface Writer {

        void write(DataOutputStream out) throws IOException;
    }

    interface Reader<T> {

        T read(DataInputStream in) throws IOException;
    }
}
