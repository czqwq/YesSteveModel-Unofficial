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

import javax.annotation.Nullable;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.storage.DerivedStorageWork;
import com.fox.ysmu.model.storage.DerivedStorageWork.Job;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.util.Md5Utils;

/**
 * BakedModelCache.java:55-94,103-135 and AnimationInputStore.java:98-130,147-183. The global bake index
 * points at immutable, typed data. No shared path is ever passed to the instance cache's ObjectInputStream.
 * The port's mesh is independent of texture pixels (MaterialDrawSession classifies faces at draw time).
 */
record SharedBakeCache(String scope, String key, String version, String container) {

    static final int LIMIT = 64 * 1024 * 1024;

    static SharedBakeCache of(String scope, String version, String identity, String target, String input) {
        MessageDigest digest = sha256();
        ByteBuffer length = ByteBuffer.allocate(Integer.BYTES);
        for (String part : new String[] { scope, version, identity, target, input }) {
            byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
            length.putInt(0, bytes.length);
            digest.update(length.array());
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

    @Nullable
    Job store(Writer writer) {
        return store(writer, false);
    }

    // AnimationInputStore.java:100-122. The worker may retain unbound, immutable clip texts for encoding.
    @Nullable
    Job storeImmutable(Writer writer) {
        return store(writer, true);
    }

    // ModelStorageInfra.java:28,38-45,285-299 and BakedModelCache.java:67-88. The process owns the same
    // derived work queue for remote chunks, geometry and unbound animation inputs.
    @Nullable
    private Job store(Writer writer, boolean deferEncoding) {
        var trace = ResourceTrace.client();
        String event = GlobalCache.GEOMETRY.equals(scope) ? "geometry_cache_write" : "animation_set_write";
        var work = GlobalCache.derivedWork();
        // The 1.7 GeoModel becomes mutable on publication. Skip an expensive synchronous snapshot when
        // the process queue is already full. Only submit decides admission if another producer races us.
        var state = work == null || deferEncoding ? null : work.snapshot();
        if (work == null
            || state != null && (state.closed() || state.jobs() >= DerivedStorageWork.DEFAULT_MAXIMUM_JOBS)) {
            ResourceTrace.info(trace, event, key, "rejected");
            return null;
        }
        var origin = StorageTrace.capture();
        try (var binding = origin == null ? StorageTrace.use(trace) : StorageTrace.bind(origin)) {
            byte[] snapshot = deferEncoding ? null : encode(writer);
            Writer deferred = deferEncoding ? writer : null;
            var job = work.submit(gate -> {
                try {
                    byte[] bytes = deferred == null ? snapshot : encode(deferred);
                    GlobalCache.publishBake(scope, key, version, bytes, container, gate);
                    ResourceTrace.info(trace, event, key, "committed");
                } catch (IOException | RuntimeException | LinkageError failure) {
                    ResourceTrace.error(trace, event, key, failure);
                    // A missing optional JNI entry point must not shut down the process queue.
                    if (failure instanceof LinkageError) throw new IOException("Shared bake unavailable", failure);
                    throw failure;
                }
            });
            if (job == null) ResourceTrace.info(trace, event, key, "rejected");
            return job;
        } catch (IOException | RuntimeException failure) {
            ResourceTrace.error(trace, event, key, failure);
            return null;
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
