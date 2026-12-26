package com.fox.ysmu.model.resource;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.resource.SoundMediaGeneration.Role;
import com.fox.ysmu.model.resource.mxc.MxcManagedSupport;
import com.fox.ysmu.util.Md5Utils;

/** Build-only, using the same assembler eligibility, serial and encoder as MxcManagedCompiler. */
public final class BuiltinSoundTool {

    private BuiltinSoundTool() {}

    public static void main(String[] args) throws IOException {
        Config.ENABLE_RUST_NATIVE = false;
        Path root = Path.of(args[0]);
        Path output = Path.of(args[1])
            .resolve(BuiltinSound.ROOT.substring(1));
        Files.createDirectories(output);
        var visited = new HashSet<String>();
        int count = 0;
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(f -> f.endsWith("ysm.json"))
                .sorted()
                .toList()) {
                Path dir = file.getParent();
                if (dir.equals(root.resolve("default"))) continue;
                try (var reader = new YSMFolderDeserializer(dir)) {
                    var raw = reader.deserialize();
                    if (!MxcManagedSupport.canCompile(raw)) continue;
                    for (var sound : raw.soundFiles.values()) {
                        byte[] key = Blake3.initHash()
                            .update(sound.data)
                            .doFinalize(32);
                        String name = Md5Utils.toHexString(key);
                        if (!visited.add(name)) continue;
                        if (write(sound.data, key, output.resolve(name))) count++;
                    }
                }
            }
        }
        System.out.println("Builtin sound candidates " + count + " from " + visited.size() + " distinct sources");
    }

    private static boolean write(byte[] data, byte[] key, Path path) throws IOException {
        var candidates = SoundMediaGeneration.prepare(
            data,
            ByteBuffer.wrap(key)
                .getInt());
        if (!candidates.hasTranscodedAudio()) return false;
        var original = candidates.select(c -> c.role() == Role.RETAINED ? 0 : 1);
        if (original.role() == Role.RETAINED) {
            var media = SupportedAudioProbe.inspect(ByteBuffer.wrap(data))
                .media();
            var repacked = SoundMediaGeneration.retained(data, media, true);
            if (!original.firstPage()
                .equals(repacked.firstPage()) || !Arrays.equals(original.chunks(), repacked.chunks())
                || original.audioPacketBytes() != repacked.audioPacketBytes())
                throw new IOException("Retained Opus differs from verified packets " + path);
        }
        var encoded = candidates.select(c -> c.role() == Role.TRANSCODED ? 0 : 1);
        var buffer = new ByteArrayOutputStream();
        var out = new DataOutputStream(buffer);
        out.write(key);
        out.writeLong(encoded.frames());
        out.writeLong(encoded.audioPacketBytes());
        copy(out, encoded.firstPage());
        for (var chunk : encoded.chunks()) {
            out.writeInt(chunk.remaining());
            copy(out, chunk);
        }
        if (buffer.size() + 32 > BuiltinSound.LIMIT) return false;
        out.write(
            Blake3.initHash()
                .update(buffer.toByteArray())
                .doFinalize(32));
        byte[] bytes = buffer.toByteArray();
        var restored = BuiltinSound.decode(bytes, key, encoded.outputGain());
        if (restored == null || !restored.firstPage()
            .equals(encoded.firstPage())
            || !Arrays.equals(restored.chunks(), encoded.chunks())
            || restored.frames() != encoded.frames()
            || restored.audioPacketBytes() != encoded.audioPacketBytes()
            || restored.preSkip() != encoded.preSkip()
            || restored.serialNumber() != encoded.serialNumber()) throw new IOException("Invalid sound " + path);
        byte[] wrongSource = key.clone();
        wrongSource[31] ^= 1;
        if (BuiltinSound.decode(bytes, wrongSource, encoded.outputGain()) != null)
            throw new IOException("Foreign sound accepted " + path);
        bytes[bytes.length - 33] ^= 1;
        if (BuiltinSound.decode(bytes, key, encoded.outputGain()) != null)
            throw new IOException("Damaged sound accepted " + path);
        bytes[bytes.length - 33] ^= 1;
        Files.write(path, bytes);
        return true;
    }

    private static void copy(DataOutputStream out, ByteBuffer value) throws IOException {
        byte[] bytes = new byte[value.remaining()];
        value.get(bytes);
        out.write(bytes);
    }
}
