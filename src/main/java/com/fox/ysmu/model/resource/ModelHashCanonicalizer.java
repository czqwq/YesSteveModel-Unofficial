package com.fox.ysmu.model.resource;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.TreeMap;

import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.storage.ModelHashing;
import com.fox.ysmu.util.Md5Utils;

/**
 * RawModelSource.java:37-48 and ModelHashCanonicalizer.java:13-106. Each recorded source is the original file
 * before JSON parsing, texture conversion or animation preprocessing. A payload's wire-cache key is independent.
 */
public final class ModelHashCanonicalizer {

    // Upstream UniBuffer.MAX_SIZE applies to the complete encoded stream, including its count and lengths.
    private static final long MAX_SIZE = 256L * 1024 * 1024;
    private final TreeMap<RecordKey, byte[]> items = new TreeMap<>();
    private long size = Integer.BYTES;

    public void add(String role, String portablePath, byte[] original) {
        add(role, portablePath, original, false);
    }

    /**
     * Upstream ModelHashCanonicalizer.java:16-34 gives addOwned a private snapshot of the VFS buffer.
     * The 1.7 folder reader already has that snapshot. Keep it read-only until this import finishes.
     */
    void addOwned(String role, String portablePath, byte[] original) {
        add(role, portablePath, original, true);
    }

    private void add(String role, String portablePath, byte[] original, boolean owned) {
        Objects.requireNonNull(original, "original");
        var key = new RecordKey(asciiRole(role), portablePath(portablePath));
        byte[] previous = items.get(key);
        if (previous != null) {
            if (!Arrays.equals(previous, original))
                throw new IllegalArgumentException("Canonical source changed for " + role + ":" + portablePath);
            return;
        }
        size += 2L * Integer.BYTES + Long.BYTES + key.role.length + key.path.length + original.length;
        items.put(key, owned ? original : original.clone());
    }

    public String modelId() {
        return ModelId.fromHash(Md5Utils.toHexString(aggregate()))
            .toString();
    }

    // ModelHashCanonicalizer.java:36-56 writes count, header, original bytes in sorted order. The
    // 1.7 scanner already owns the files. Pass references instead of another model-sized allocation.
    private byte[] aggregate() {
        if (size > MAX_SIZE) throw new IllegalArgumentException("Canonical model source is too large");
        var segments = new byte[1 + 2 * items.size()][];
        segments[0] = ByteBuffer.allocate(Integer.BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(items.size())
            .array();
        int next = 1;
        for (var entry : items.entrySet()) {
            var key = entry.getKey();
            byte[] data = entry.getValue();
            var header = ByteBuffer.allocate(2 * Integer.BYTES + Long.BYTES + key.role.length + key.path.length)
                .order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(key.role.length)
                .put(key.role);
            header.putInt(key.path.length)
                .put(key.path);
            header.putLong(data.length);
            segments[next++] = header.array();
            segments[next++] = data;
        }
        return ModelHashing.blake3Segments(segments);
    }

    private static byte[] asciiRole(String role) {
        Objects.requireNonNull(role, "role");
        if (role.isEmpty()) throw new IllegalArgumentException("Canonical role must not be empty");
        for (int i = 0; i < role.length(); i++) {
            if (role.charAt(i) > 0x7f) throw new IllegalArgumentException("Canonical role must be ASCII: " + role);
        }
        return role.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] portablePath(String path) {
        Objects.requireNonNull(path, "portablePath");
        if (path.isEmpty() || path.startsWith("/")
            || path.indexOf('\\') >= 0
            || path.indexOf('\0') >= 0
            || path.length() >= 3 && Character.isLetter(path.charAt(0)) && path.startsWith(":/", 1)) {
            throw new IllegalArgumentException("Invalid portable path: " + path);
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals(".."))
                throw new IllegalArgumentException("Invalid portable path: " + path);
        }
        for (int i = 0; i < path.length(); i++) {
            char current = path.charAt(i);
            if (Character.isHighSurrogate(current)) {
                if (++i >= path.length() || !Character.isLowSurrogate(path.charAt(i)))
                    throw new IllegalArgumentException("Portable path contains invalid UTF-16");
            } else if (Character.isLowSurrogate(current)) {
                throw new IllegalArgumentException("Portable path contains invalid UTF-16");
            }
        }
        return path.getBytes(StandardCharsets.UTF_8);
    }

    private record RecordKey(byte[] role, byte[] path) implements Comparable<RecordKey> {

        @Override
        public int compareTo(RecordKey other) {
            int byRole = Arrays.compareUnsigned(role, other.role);
            return byRole != 0 ? byRole : Arrays.compareUnsigned(path, other.path);
        }
    }
}
