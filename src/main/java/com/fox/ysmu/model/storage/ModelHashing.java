package com.fox.ysmu.model.storage;

import java.util.Objects;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.nativebridge.NativeBlake3;

/** ModelHashing.java:17-33 and BufferHash.java:12-25, with the original Java implementation on older platforms. */
public final class ModelHashing {

    private ModelHashing() {}

    public static byte[] blake3(byte[] data) {
        return blake3(data, 0, data.length);
    }

    public static byte[] blake3(byte[] data, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, data.length);
        byte[] hash = NativeBlake3.computeHash(data, offset, length, false);
        if (hash != null) return hash;
        return Blake3.initHash()
            .update(data, offset, length)
            .doFinalize(32);
    }

    /** Hash a single logical stream without joining large 1.7 heap arrays. */
    public static byte[] blake3Segments(byte[][] segments) {
        byte[] hash = NativeBlake3.computeHashSegments(segments);
        if (hash != null) return hash;
        var digest = Blake3.initHash();
        for (byte[] segment : segments) digest.update(segment);
        return digest.doFinalize(32);
    }
}
