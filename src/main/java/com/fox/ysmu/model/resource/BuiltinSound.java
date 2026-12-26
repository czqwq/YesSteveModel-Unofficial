package com.fox.ysmu.model.resource;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.model.resource.SoundMediaGeneration.Candidate;
import com.fox.ysmu.model.resource.SoundMediaGeneration.Role;
import com.fox.ysmu.model.storage.ModelHashing;
import com.fox.ysmu.util.Md5Utils;

/**
 * RawModelAssembler.java:576-618 groups by source digest and chooses a candidate per manifest.
 * gradle/builtin-index.gradle:43-82,93-102 prepares and verifies bundled resources at build time.
 * The 1.7 port uses a pure Java Opus encoder. Cache just its deterministic output for shipped inputs.
 * The editable originals, Opus packet retention and final size election remain on the import path.
 */
final class BuiltinSound {

    static final int LIMIT = 4 * 1024 * 1024;
    static final String ROOT = "/assets/ysmu/compiled-sounds/v1/";

    private BuiltinSound() {}

    @Nullable
    static Candidate read(byte[] source, ByteBuffer identity, int gain) {
        byte[] key = new byte[32];
        identity.duplicate()
            .get(key);
        try (var stream = BuiltinSound.class.getResourceAsStream(ROOT + Md5Utils.toHexString(key))) {
            if (stream == null || !Arrays.equals(key, ModelHashing.blake3(source))) return null;
            return decode(stream.readNBytes(LIMIT + 1), key, gain);
        } catch (IOException ignored) {
            return null;
        }
    }

    @Nullable
    static Candidate decode(byte[] data, byte[] key, int gain) throws IOException {
        if (data.length > LIMIT || data.length < 64) return null;
        int end = data.length - 32;
        byte[] digest = ModelHashing.blake3(data, 0, end);
        if (!Arrays.equals(digest, 0, 32, data, end, data.length)) return null;
        var in = new DataInputStream(new ByteArrayInputStream(data, 0, end));
        if (!Arrays.equals(key, in.readNBytes(32))) return null;
        long frames = in.readLong();
        long packetBytes = in.readLong();
        byte[] head = in.readNBytes(RawSoundFile.HEAD_SIZE);
        if (head.length != RawSoundFile.HEAD_SIZE || frames <= 0 || packetBytes <= 0 || packetBytes > in.available())
            return null;
        ByteBuffer page = ByteBuffer.wrap(head)
            .order(ByteOrder.LITTLE_ENDIAN);
        int serial = page.getInt(14);
        int expected = ByteBuffer.wrap(key)
            .getInt();
        if (page.get(37) != 1 || page.getShort(44) != gain || expected != 0 && serial != expected) return null;
        var chunks = new ArrayList<byte[]>();
        while (in.available() > 0) {
            int length = in.readInt();
            if (length <= 0 || length > in.available()
                || chunks.size() >= 1024
                || !chunks.isEmpty() && length > RawSoundFile.REGULAR_CHUNK_LIMIT) return null;
            chunks.add(in.readNBytes(length));
        }
        if (chunks.isEmpty()) return null;
        return new Candidate(
            Role.TRANSCODED,
            1,
            frames,
            Short.toUnsignedInt(page.getShort(38)),
            gain,
            serial,
            packetBytes,
            head,
            chunks);
    }
}
