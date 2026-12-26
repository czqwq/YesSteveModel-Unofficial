package com.fox.ysmu.model.resource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import com.fox.ysmu.client.audio.OpusPcmStream;
import com.fox.ysmu.model.resource.SoundMediaGeneration.Candidate;
import com.fox.ysmu.model.resource.SoundMediaGeneration.Role;
import com.fox.ysmu.model.resource.SupportedAudioProbe.Encoding;

/** Mirrors native modules/test/src/audio_normalizer_test.cc:141-239 with independent Ogg input. */
public final class SoundMediaGenerationCheck {

    private static final Path INPUT = Path.of("tmp/opus-fixtures");
    private static final byte[] HEAD = { 'O', 'p', 'u', 's', 'H', 'e', 'a', 'd', 1, 1, 0, 0, (byte) 128,
        (byte) 187, 0, 0, (byte) 192, (byte) 255, 0 };
    private static int checks;

    private SoundMediaGenerationCheck() {}

    public static void main(String[] args) throws IOException {
        check(SoundMediaGeneration.serial("owner/\u6a21\u578b@1", 3) == 116203939, "legacy unsigned UTF-8 serial");
        check(!SoundMediaGeneration.exceedsTargetRate(8750, 48000), "strict threshold");
        check(SoundMediaGeneration.exceedsTargetRate(8751, 48000), "above threshold");
        check(SoundMediaGeneration.exceedsTargetRate(Long.MAX_VALUE, Long.MAX_VALUE), "overflow-safe comparison");
        check(AudioResampler.frameCount(1103, 44100) == 1201, "44.1 kHz nearest frame");
        check(AudioResampler.frameCount(2400, 96000) == 1200, "96 kHz nearest frame");

        var canonical = SoundMediaGeneration.normalizeLegacy(fixture(480, "r128_album_gain=+32",
            "artist=discarded", "R128_TRACK_GAIN=-64"), 77);
        check(canonical.role() == Role.RETAINED && canonical.frames() == 480
            && canonical.outputGain() == -64 && canonical.serialNumber() == 0x12345678, "retain Opus");
        check(canonical.firstPage().isReadOnly() && canonical.chunks()[0].isReadOnly(), "read-only output");
        canonical.firstPage().get();
        canonical.chunks()[0].get();
        check(canonical.firstPage().position() == 0 && canonical.chunks()[0].position() == 0, "independent cursors");
        String text = new String(flatten(canonical), StandardCharsets.ISO_8859_1);
        check(!text.contains("discarded") && !text.contains("fixture") && text.contains("YSM")
            && text.contains("R128_TRACK_GAIN=-64") && text.contains("R128_ALBUM_GAIN=32")
            && text.indexOf("TRACK_GAIN") < text.indexOf("ALBUM_GAIN"), "canonical R128 tags and vendor");
        check(Arrays.equals(flatten(canonical), flatten(SoundMediaGeneration.normalizeLegacy(flatten(canonical), 0))),
            "idempotent repagination");
        decode(canonical);
        decode(SoundMediaGeneration.normalizeLegacy(fixture(1), 0));
        reject(fixture(960, "R128_TRACK_GAIN=+-1"), "multiple signs");
        reject(fixture(960, "R128_TRACK_GAIN=0", "r128_track_gain=1"), "duplicate R128");
        reject(fixture(960, "R128_ALBUM_GAIN=32768"), "gain overflow");
        reject(new byte[0], "empty stream");
        byte[] corrupt = fixture(960);
        corrupt[corrupt.length - 1] ^= 1;
        reject(corrupt, "bad checksum");

        byte[] mono = Files.readAllBytes(INPUT.resolve("mono.ogg"));
        byte[] stereo = Files.readAllBytes(INPUT.resolve("stereo.ogg"));
        Candidate low = SoundMediaGeneration.normalize(mono, 23, candidate -> {
            throw new AssertionError("Low-rate Opus should not request serialized lengths");
        });
        check(low.role() == Role.RETAINED && low.frames() == 54576, "low-rate path");
        check(Arrays.equals(decode(low), pcm(mono)), "exact PCM after repagination");
        var retained = SoundMediaGeneration.normalizeLegacy(stereo, 91);
        check(retained.role() == Role.RETAINED && retained.channels() == 2, "legacy stereo retained");
        check(Arrays.equals(decode(retained), pcm(stereo)), "stereo PCM unchanged");
        List<Role> visited = new ArrayList<>();
        var compressed = SoundMediaGeneration.normalize(stereo, 91, candidate -> {
            visited.add(candidate.role());
            return candidate.role() == Role.TRANSCODED ? 1 : 2;
        });
        check(visited.equals(List.of(Role.RETAINED, Role.TRANSCODED)), "ordered raw candidates");
        check(compressed.role() == Role.TRANSCODED && compressed.serialNumber() == 91 && compressed.preSkip() > 0
            && compressed.channels() == 1 && compressed.frames() == 54576, "raw stereo transcode");
        decode(compressed);
        check(SoundMediaGeneration.normalize(stereo, 91, candidate -> 1).role() == Role.RETAINED,
            "equal serialized lengths retain original");
        var shared = SoundMediaGeneration.prepare(stereo, 91);
        var smaller = shared.select(candidate -> candidate.role() == Role.TRANSCODED ? 1 : 2);
        var tied = shared.select(candidate -> 1);
        check(smaller.role() == Role.TRANSCODED && tied.role() == Role.RETAINED
            && Arrays.equals(flatten(smaller), flatten(compressed))
            && Arrays.equals(flatten(tied), flatten(retained)), "each manifest owns its size comparison");
        check(shared.encodedBytes() == flatten(smaller).length + flatten(tied).length,
            "cache weight includes retained and transcoded media");
        try {
            shared.select(candidate -> { throw new IOException("invalid manifest"); });
            throw new AssertionError("A failed size comparison selected a payload");
        } catch (IOException expected) {
            check(shared.select(candidate -> 1) == tied, "size failure does not invalidate source media");
        }
        checkMultipleChunks(stereo);
        checkLacing();

        byte[] vorbis = Files.readAllBytes(INPUT.resolve("vorbis.ogg"));
        Candidate fromVorbis = SoundMediaGeneration.normalizeLegacy(vorbis, 42);
        check(fromVorbis.role() == Role.TRANSCODED && fromVorbis.channels() == 1 && fromVorbis.sampleRate() == 48000
            && fromVorbis.frames() == 12000 && fromVorbis.preSkip() > 0 && fromVorbis.outputGain() == 0
            && fromVorbis.serialNumber() == 42, "quarter second Vorbis to mono Opus");
        byte[] samples = decode(fromVorbis);
        double sin = 0, cos = 0;
        ByteBuffer audio = ByteBuffer.wrap(samples).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; audio.hasRemaining(); i++) {
            double angle = 2 * Math.PI * 660 * i / 48000;
            short value = audio.getShort();
            sin += value * Math.sin(angle);
            cos += value * Math.cos(angle);
        }
        check(Math.hypot(sin, cos) / fromVorbis.frames() > 500, "660 Hz Vorbis signal survived conversion");
        checkNativeFixtures();
        checkBuiltin();
        System.out.println("SOUND_MEDIA_GENERATION_RESULT pass=" + checks + " fail=0");
    }

    private static void checkBuiltin() throws IOException {
        var base = Path.of("src/main/resources/assets/ysmu/builtin/wine_fox");
        for (String file : List.of("18_wedding/sounds/motor.ogg", "01_taisho_maid/sounds/zufolo_impazzito.ogg",
            "21_saint/sounds/magicbow.ogg", "14_momo/sounds/fly_on.ogg")) {
            byte[] data = Files.readAllBytes(base.resolve(file));
            var source = SupportedAudioProbe.inspect(ByteBuffer.wrap(data)).media();
            var normalized = SoundMediaGeneration.normalizeLegacy(data, 77);
            boolean retained = source.encoding() == Encoding.OGG_OPUS;
            check(normalized.role() == (retained ? Role.RETAINED : Role.TRANSCODED), "builtin role " + file);
            check(normalized.channels() == (retained ? source.channels() : 1), "builtin channels " + file);
            decode(normalized);
        }
    }

    private static void checkNativeFixtures() throws IOException {
        Path fixture = Path.of("tmp/YesSteveModel-Native-dev/modules/test/src/audio_test_fixture.h");
        if (!Files.isRegularFile(fixture)) {
            System.out.println("Native Vorbis corpus unavailable, skipped the upstream 44.1 and 96 kHz vectors");
            return;
        }
        String header = Files.readString(fixture);
        for (int rate : new int[] {44100, 96000}) {
            String name = "kVorbis" + rate + "Base64";
            int start = header.indexOf('=', header.indexOf(name)) + 1;
            String value = header.substring(start, header.indexOf(';', start)).replace("\"", "");
            byte[] data = Base64.getMimeDecoder().decode(value);
            Candidate converted = SoundMediaGeneration.normalizeLegacy(data, 0);
            check(converted.serialNumber() != 0 && converted.frames() == (rate == 44100 ? 1201 : 1200),
                "native " + rate + " Hz trim");
            decode(converted);
        }
    }

    private static void checkMultipleChunks(byte[] stereo) throws IOException {
        var input = new NormalizedOgg.Reader(stereo, true);
        byte[] head = input.next().bytes();
        byte[] tags = input.next().bytes();
        List<byte[]> packets = new ArrayList<>();
        NormalizedOgg.Packet packet;
        do {
            packet = input.next();
            packets.add(packet.bytes());
        } while (!packet.eos());
        var writer = new NormalizedOgg.Writer(input.serial(), head, tags);
        long frames = 0;
        for (int repeat = 0; repeat < 8; repeat++) {
            for (byte[] bytes : packets) writer.audio(bytes, frames += 960);
        }
        var result = writer.finish(Role.RETAINED, 2, frames - 312, 0);
        Candidate normalized = SoundMediaGeneration.normalizeLegacy(flatten(result), 13);
        check(normalized.chunks().length >= 3, "multiple independent chunks");
        for (int i = 1; i < normalized.chunks().length; i++) {
            ByteBuffer chunk = normalized.chunks()[i];
            check(chunk.remaining() <= 57344 && chunk.getInt() == 0x4f676753, "page-aligned bounded chunk");
        }
        decode(normalized);
    }

    private static void checkLacing() throws IOException {
        // Ogg transport only. This oversized synthetic packet forces a continued page and a terminal zero lace.
        var writer = new NormalizedOgg.Writer(55, HEAD, NormalizedOgg.tags(null));
        byte[] payload = new byte[255 * 255];
        Arrays.fill(payload, (byte) 13);
        writer.audio(payload, 960);
        var packed = writer.finish(Role.RETAINED, 1, 960, -64);
        check(packed.chunks().length == 1 && packed.chunks()[0].remaining() > 57344, "large effective prefix");
        var reader = new NormalizedOgg.Reader(flatten(packed), true);
        reader.next();
        reader.next();
        var last = reader.next();
        check(last.eos() && last.granule() == 960 && Arrays.equals(payload, last.bytes()), "continued exact lacing");
    }

    private static byte[] decode(Candidate candidate) throws IOException {
        byte[] encoded = flatten(candidate);
        check(SupportedAudioProbe.admit(ByteBuffer.wrap(encoded), Encoding.OGG_OPUS, candidate.channels(),
            candidate.sampleRate(), candidate.frames()).playable(), "normalized headers, CRC, granules");
        byte[] result = pcm(encoded);
        check(result.length == candidate.frames() * 2, "decoded frames " + candidate.frames());
        return result;
    }

    private static byte[] pcm(byte[] source) throws IOException {
        try (var stream = new OpusPcmStream(source)) {
            var output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = stream.read(buffer, 0, buffer.length)) != -1; ) output.write(buffer, 0, n);
            return output.toByteArray();
        }
    }

    private static byte[] flatten(Candidate candidate) {
        int length = candidate.firstPage().remaining();
        var chunks = candidate.chunks();
        for (var chunk : chunks) length += chunk.remaining();
        var result = ByteBuffer.allocate(length).put(candidate.firstPage());
        for (var chunk : chunks) result.put(chunk);
        return result.array();
    }

    public static byte[] silenceFixture() {
        return fixture(960);
    }

    private static byte[] fixture(int samples, String... comments) {
        var tags = ByteBuffer.allocate(255).order(ByteOrder.LITTLE_ENDIAN);
        tags.put("OpusTags".getBytes(StandardCharsets.US_ASCII));
        text(tags, "fixture");
        tags.putInt(comments.length);
        for (String value : comments) text(tags, value);
        var output = new ByteArrayOutputStream();
        output.writeBytes(page(HEAD, 2, 0, 0));
        output.writeBytes(page(Arrays.copyOf(tags.array(), tags.position()), 0, 0, 1));
        output.writeBytes(page(new byte[] { (byte) 0xf8, (byte) 0xff, (byte) 0xfe }, 4, samples, 2));
        return output.toByteArray();
    }

    private static void text(ByteBuffer target, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.US_ASCII);
        target.putInt(bytes.length).put(bytes);
    }

    private static byte[] page(byte[] bytes, int flags, long granule, int sequence) {
        var data = ByteBuffer.allocate(28 + bytes.length).order(ByteOrder.LITTLE_ENDIAN);
        data.put("OggS".getBytes(StandardCharsets.US_ASCII)).put((byte) 0).put((byte) flags);
        data.putLong(granule).putInt(0x12345678).putInt(sequence).putInt(0).put((byte) 1).put((byte) bytes.length);
        data.put(bytes);
        int crc = 0;
        for (byte value : data.array()) {
            crc ^= value << 24;
            for (int bit = 0; bit < 8; bit++) crc = (crc << 1) ^ (crc < 0 ? 0x04c11db7 : 0);
        }
        data.putInt(22, crc);
        return data.array();
    }

    private static void reject(byte[] data, String reason) throws IOException {
        try {
            SoundMediaGeneration.normalizeLegacy(data, 23);
            throw new AssertionError("accepted " + reason);
        } catch (IOException expected) {
            check(true, reason);
        }
    }

    private static void check(boolean passed, String reason) {
        if (!passed) throw new AssertionError(reason);
        checks++;
    }
}
