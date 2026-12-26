package com.fox.ysmu.model.resource;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import javax.annotation.Nullable;

import com.fox.ysmu.model.format.LoadingPerf;
import com.fox.ysmu.model.resource.SupportedAudioProbe.Encoding;
import com.fox.ysmu.model.resource.SupportedAudioProbe.MediaInfo;

import io.github.jaredmdobson.concentus.OpusApplication;
import io.github.jaredmdobson.concentus.OpusBandwidth;
import io.github.jaredmdobson.concentus.OpusDecoder;
import io.github.jaredmdobson.concentus.OpusEncoder;
import io.github.jaredmdobson.concentus.OpusException;

/**
 * Import-time sound conversion. Format decisions follow SoundMediaGeneration.java:19-100 and projector.cc:1125-1182.
 */
public final class SoundMediaGeneration {

    private static final int RATE = 48_000;
    private static final int BITRATE = 70_000;
    private static final int FRAME = 960;

    public enum Role {
        RETAINED,
        TRANSCODED
    }

    private SoundMediaGeneration() {}

    /** projector.cc:1133-1151. The caller supplies the one-based ordinal in sorted sound-name order. */
    public static int serial(String modelId, int oneBasedOrdinal) {
        if (oneBasedOrdinal < 1) throw new IllegalArgumentException("Expected a positive sound ordinal");
        int hash = 0;
        for (byte value : modelId.getBytes(StandardCharsets.UTF_8)) hash = 31 * hash + (value & 255);
        return hash ^ oneBasedOrdinal;
    }

    /** Legacy conversion retains Opus packets regardless of bitrate. Only Vorbis requires an encoder. */
    public static Candidate normalizeLegacy(byte[] source, int transcodedSerial) throws IOException {
        MediaInfo media = inspect(source);
        return media.encoding() == Encoding.OGG_OPUS ? retained(source, media)
            : transcode(source, media, transcodedSerial);
    }

    @FunctionalInterface
    public interface CandidateSizer {

        long serializedLength(Candidate candidate) throws IOException;
    }

    /** RawModelAssembler.java:595-618 supplies the serialized manifest and chunk length for each candidate. */
    public static Candidate normalize(byte[] source, int transcodedSerial, CandidateSizer sizer) throws IOException {
        Objects.requireNonNull(sizer, "sizer");
        return prepare(source, transcodedSerial).select(sizer);
    }

    /**
     * RawModelAssembler.java:549-618 and SoundMediaGeneration.java:19-69. The source bytes and serial determine
     * the audio candidates. Only the owning manifest can determine which one makes the smaller file.
     */
    public static Candidates prepare(byte[] source, int transcodedSerial) throws IOException {
        return prepare(source, inspect(source), transcodedSerial, null);
    }

    /** RawModelAssembler.java:576-596. Only managed imports use a serial derived from the full source hash. */
    public static Candidates prepareManaged(byte[] source, ByteBuffer identity) throws IOException {
        MediaInfo media = inspect(source);
        Candidate bundled = BuiltinSound.read(source, identity, media.outputGain());
        Candidates result = prepare(source, media, identity.getInt(0), bundled);
        LoadingPerf.managedAudioPrepared(result.hasTranscodedAudio(), bundled != null);
        return result;
    }

    private static Candidates prepare(byte[] source, MediaInfo media, int transcodedSerial, @Nullable Candidate bundled)
        throws IOException {
        if (media.encoding() == Encoding.OGG_VORBIS)
            return new Candidates(bundled != null ? bundled : transcode(source, media, transcodedSerial), null);
        Candidate retained = retained(source, media, bundled != null);
        if (!exceedsTargetRate(retained.audioPacketBytes(), retained.frames())) return new Candidates(retained, null);
        try {
            return new Candidates(retained, bundled != null ? bundled : transcode(source, media, transcodedSerial));
        } catch (EncoderRejected unavailable) {
            return new Candidates(retained, null);
        }
    }

    /** Immutable encoded media. Every caller receives independent read-only buffer views. */
    public static final class Candidates {

        private final Candidate primary;
        @Nullable
        private final Candidate alternative;

        private Candidates(Candidate primary, @Nullable Candidate alternative) {
            this.primary = primary;
            this.alternative = alternative;
        }

        public Candidate select(CandidateSizer sizer) throws IOException {
            Objects.requireNonNull(sizer, "sizer");
            if (alternative == null) return primary;
            long originalLength = sizer.serializedLength(primary);
            return sizer.serializedLength(alternative) < originalLength ? alternative : primary;
        }

        public int encodedBytes() {
            return Math.addExact(primary.encodedBytes(), alternative == null ? 0 : alternative.encodedBytes());
        }

        public boolean hasTranscodedAudio() {
            return primary.role() == Role.TRANSCODED || alternative != null;
        }
    }

    static boolean exceedsTargetRate(long bytes, long frames) {
        if (bytes < 0 || frames <= 0) throw new IllegalArgumentException("Invalid audio rate facts");
        return BigInteger.valueOf(bytes)
            .multiply(BigInteger.valueOf(8L * RATE))
            .compareTo(
                BigInteger.valueOf(frames)
                    .multiply(BigInteger.valueOf(BITRATE)))
            > 0;
    }

    private static MediaInfo inspect(byte[] source) throws IOException {
        if (source.length == 0 || source.length > 128 * 1024 * 1024) throw new IOException("Invalid audio size");
        var result = SupportedAudioProbe.inspect(ByteBuffer.wrap(source));
        if (!result.playable()) throw new IOException("Invalid audio: " + result.diagnostic());
        if (result.media()
            .frames() == 0) throw new IOException("Empty audio timeline");
        return result.media();
    }

    // audio.cc:315-443,734-804. Decode every packet, retain its bytes and remove any granule origin.
    private static Candidate retained(byte[] source, MediaInfo media) throws IOException {
        return retained(source, media, false);
    }

    static Candidate retained(byte[] source, MediaInfo media, boolean verifiedAtBuild) throws IOException {
        var reader = new NormalizedOgg.Reader(source, true);
        byte[] head = reader.next()
            .bytes();
        byte[] tags = NormalizedOgg.tags(
            reader.next()
                .bytes());
        var writer = new NormalizedOgg.Writer(reader.serial(), head, tags);
        if (verifiedAtBuild) {
            // audio.cc:315-443,734-804. The build tool has already decoded every packet of this exact
            // input and compared both mux paths. Keep the original packets and normalize the origin
            // using the admitted Opus timeline, without allocating PCM a second time on the JVM.
            long decoded = 0;
            long end = media.preSkip() + media.frames();
            while (true) {
                var packet = reader.next();
                decoded += SupportedAudioProbe.admittedPacketFrames(packet.bytes());
                writer.audio(packet.bytes(), packet.eos() ? end : decoded);
                if (packet.eos()) break;
            }
            if (decoded < end) throw new IOException("Opus stream shorter than declared timeline");
        } else {
            opus(reader, media, writer, null);
        }
        return writer.finish(Role.RETAINED, media.channels(), media.frames(), media.outputGain());
    }

    // audio.cc:1102-1166. Gain stays in OpusHead, so the transcode decoder uses zero gain.
    private static void opus(NormalizedOgg.Reader reader, MediaInfo media, NormalizedOgg.Writer retained,
        Encoder encoder) throws IOException {
        int channels = media.channels();
        long first = media.preSkip();
        long end = first + media.frames();
        long decoded = 0;
        short[] pcm = new short[5760 * channels];
        try {
            var decoder = new OpusDecoder(RATE, channels);
            while (true) {
                var packet = reader.next();
                byte[] bytes = packet.bytes();
                int count = decoder.decode(bytes, 0, bytes.length, pcm, 0, 5760, false);
                if (count < 1 || count > 5760) throw new IOException("Invalid Opus packet duration");
                long after = decoded + count;
                if (retained != null) {
                    retained.audio(bytes, packet.eos() ? end : after);
                } else {
                    int from = (int) Math.max(0, first - decoded);
                    int to = (int) Math.min(count, Math.max(0L, end - decoded));
                    for (int i = from; i < to; i++) {
                        if (channels == 1) encoder.accept(pcm[i] / 32768f);
                        else encoder.accept((pcm[2 * i] + pcm[2 * i + 1]) / 65536f);
                    }
                }
                decoded = after;
                if (packet.eos()) break;
            }
        } catch (OpusException | RuntimeException invalid) {
            throw new IOException("Invalid Opus packet", invalid);
        }
        if (decoded < end) throw new IOException("Opus stream shorter than declared timeline");
    }

    private static Candidate transcode(byte[] source, MediaInfo media, int serial) throws IOException {
        if (serial == 0) {
            // codec/audio.cc:1252-1259,1313-1315. Zero requests a stable serial derived from the exact source.
            int hash = 0x811c9dc5;
            for (byte value : source) hash = (hash ^ (value & 255)) * 16_777_619;
            serial = hash ^ 0x54534d59;
            if (serial == 0) serial = 1;
        }
        var encoder = new Encoder(serial, media.outputGain());
        if (media.encoding() == Encoding.OGG_VORBIS) {
            VorbisTranscoder.decode(source, media, encoder);
        } else {
            var reader = new NormalizedOgg.Reader(source, true);
            reader.next();
            reader.next();
            opus(reader, media, null, encoder);
            if (encoder.frames != media.frames()) throw new IOException("Incomplete Opus transcode");
        }
        return encoder.finish();
    }

    private static final class EncoderRejected extends IOException {

        EncoderRejected(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** codec/audio.cc:806-945,1261-1380. Concentus uses mono signed 16-bit input for its Java encoder. */
    static final class Encoder {

        private final OpusEncoder codec;
        private final OpusDecoder validator;
        private final NormalizedOgg.Writer writer;
        private final short[] pcm = new short[FRAME];
        private final short[] validation = new short[FRAME];
        private final byte[] packet = new byte[4000];
        private final int skip;
        private final int gain;
        private int used;
        private long frames;
        private long emitted;
        private byte[] pending;

        Encoder(int serial, int gain) throws IOException {
            this.gain = gain;
            try {
                codec = new OpusEncoder(RATE, 1, OpusApplication.OPUS_APPLICATION_AUDIO);
                validator = new OpusDecoder(RATE, 1);
            } catch (OpusException failure) {
                throw new IOException("Cannot initialize Opus conversion", failure);
            }
            try {
                codec.setBitrate(BITRATE);
                codec.setUseVBR(true);
                codec.setUseConstrainedVBR(false);
                codec.setBandwidth(OpusBandwidth.OPUS_BANDWIDTH_FULLBAND);
                codec.setMaxBandwidth(OpusBandwidth.OPUS_BANDWIDTH_FULLBAND);
                skip = codec.getLookahead();
            } catch (IllegalArgumentException failure) {
                throw new EncoderRejected("Cannot configure Opus encoder", failure);
            }
            if (skip < 0 || skip > 65535) throw new EncoderRejected("Invalid Opus lookahead", null);
            ByteBuffer head = ByteBuffer.allocate(19)
                .order(ByteOrder.LITTLE_ENDIAN);
            head.put("OpusHead".getBytes(StandardCharsets.US_ASCII))
                .put((byte) 1)
                .put((byte) 1);
            head.putShort((short) skip)
                .putInt(RATE)
                .putShort((short) gain)
                .put((byte) 0);
            writer = new NormalizedOgg.Writer(serial, head.array(), NormalizedOgg.tags(null));
        }

        void accept(float sample) throws IOException {
            frames++;
            push((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.rint(sample * 32768.0))));
        }

        private void push(short sample) throws IOException {
            pcm[used++] = sample;
            if (used != FRAME) return;
            used = 0;
            final int size;
            try {
                size = codec.encode(pcm, 0, FRAME, packet, 0, packet.length);
            } catch (OpusException | IllegalArgumentException failure) {
                throw new EncoderRejected("Opus rejected the input samples", failure);
            }
            if (size <= 0 || size > packet.length) throw new EncoderRejected("Invalid Opus packet size", null);
            try {
                if (validator.decode(packet, 0, size, validation, 0, FRAME, false) != FRAME)
                    throw new IOException("Unexpected encoded duration");
            } catch (OpusException | RuntimeException failure) {
                throw new IOException("Invalid encoded Opus packet", failure);
            }
            if (pending != null) {
                emitted += FRAME;
                writer.audio(pending, emitted);
            }
            // Only the final packet needs the trimmed granule. Keep a single packet until that fact is known.
            pending = Arrays.copyOf(packet, size);
        }

        private Candidate finish() throws IOException {
            if (frames == 0) throw new IOException("No normalized samples");
            for (int i = 0; i < skip; i++) push((short) 0);
            while (used != 0) push((short) 0);
            if (pending == null) throw new IOException("Opus encoder produced no packets");
            writer.audio(pending, frames + skip);
            return writer.finish(Role.TRANSCODED, 1, frames, gain);
        }
    }

    public static final class Candidate {

        private final Role role;
        private final int channels;
        private final long frames;
        private final int preSkip;
        private final int outputGain;
        private final int serialNumber;
        private final long audioPacketBytes;
        private final byte[] firstPage;
        private final List<byte[]> chunks;

        Candidate(Role role, int channels, long frames, int preSkip, int outputGain, int serialNumber,
            long audioPacketBytes, byte[] firstPage, List<byte[]> chunks) {
            this.role = role;
            this.channels = channels;
            this.frames = frames;
            this.preSkip = preSkip;
            this.outputGain = outputGain;
            this.serialNumber = serialNumber;
            this.audioPacketBytes = audioPacketBytes;
            this.firstPage = firstPage;
            this.chunks = List.copyOf(chunks);
        }

        public Role role() {
            return role;
        }

        public int channels() {
            return channels;
        }

        public int sampleRate() {
            return RATE;
        }

        public long frames() {
            return frames;
        }

        public int preSkip() {
            return preSkip;
        }

        public int outputGain() {
            return outputGain;
        }

        public int serialNumber() {
            return serialNumber;
        }

        public long audioPacketBytes() {
            return audioPacketBytes;
        }

        public ByteBuffer firstPage() {
            return ByteBuffer.wrap(firstPage)
                .asReadOnlyBuffer();
        }

        private int encodedBytes() {
            int bytes = firstPage.length;
            for (byte[] chunk : chunks) bytes = Math.addExact(bytes, chunk.length);
            return bytes;
        }

        public ByteBuffer[] chunks() {
            ByteBuffer[] views = new ByteBuffer[chunks.size()];
            for (int i = 0; i < views.length; i++) views[i] = ByteBuffer.wrap(chunks.get(i))
                .asReadOnlyBuffer();
            return views;
        }
    }
}
