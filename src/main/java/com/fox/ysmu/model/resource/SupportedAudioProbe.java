package com.fox.ysmu.model.resource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import java.util.Optional;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.format.AssetLoadException;

/** Port of upstream format/media/SupportedAudioProbe.java:10-444, preserving Ogg admission and timeline rules. */
public final class SupportedAudioProbe {

    private static final byte[] OGG = { 'O', 'g', 'g', 'S' };
    private static final byte[] OPUS_HEAD = { 'O', 'p', 'u', 's', 'H', 'e', 'a', 'd' };
    private static final byte[] OPUS_TAGS = { 'O', 'p', 'u', 's', 'T', 'a', 'g', 's' };
    private static final byte[] VORBIS_IDENTIFICATION = { 1, 'v', 'o', 'r', 'b', 'i', 's' };
    private static final byte[] VORBIS_COMMENT = { 3, 'v', 'o', 'r', 'b', 'i', 's' };
    private static final byte[] VORBIS_SETUP = { 5, 'v', 'o', 'r', 'b', 'i', 's' };
    private static final int[] SILK_FRAME_SAMPLES = { 480, 960, 1920, 2880 };
    private static final int[] HYBRID_FRAME_SAMPLES = { 480, 960 };
    private static final int[] CELT_FRAME_SAMPLES = { 120, 240, 480, 960 };
    private static final int[] OGG_CRC_TABLE = createCrcTable();

    private SupportedAudioProbe() {}

    /** SoundMedia.java:45-65,234-251. MXC requires a canonical, standalone version-one OpusHead. */
    public static void validateOpusHead(byte[] head, int channels) throws IOException {
        parseOpusHead(head, channels);
    }

    private static Parser parseOpusHead(byte[] head, int channels) throws IOException {
        if (head == null || head.length != RawSoundFile.HEAD_SIZE
            || head[5] != 2
            || head[26] != 1
            || head[27] != 19
            || head[36] != 1
            || (head[37] & 255) != channels) throw AssetLoadException.content("Invalid model OpusHead page");
        var parser = new Parser(ByteBuffer.wrap(head));
        try {
            parser.parsePage(false);
            require(parser.timeline instanceof OpusTimeline && parser.littleLong(6) == 0, "Invalid model OpusHead");
            return parser;
        } catch (InvalidMedia | UnknownMedia failure) {
            throw AssetLoadException.content("Invalid model OpusHead: " + failure.getMessage(), failure);
        }
    }

    /** A decode plan ending at the last complete audio packet on the first page with effective PCM. */
    public record OpusPrefix(MediaInfo media, int packetCount) {}

    /**
     * SoundMedia.java:107-122,157-182 and native codec/opus.cc:176-188,491-523 stop after the first page
     * producing output. The descriptor bounds its frame count. A prefix need not contain the EOS page.
     */
    public static OpusPrefix inspectOpusPrefix(byte[] head, byte[] firstChunk, int channels, long frames)
        throws IOException {
        var header = parseOpusHead(head, channels);
        if (firstChunk == null || frames <= 0) throw AssetLoadException.content("Invalid model Opus prefix");
        var parser = new Parser(ByteBuffer.wrap(firstChunk));
        parser.firstPage = false;
        parser.serial = header.serial;
        parser.expectedSequence = header.expectedSequence;
        parser.timeline = header.timeline;
        var audio = (OpusTimeline) parser.timeline;
        try {
            while (parser.source.hasRemaining()) {
                parser.parsePage(true);
                long end = parser.sawEos ? audio.finalGranule - audio.origin : audio.decodedFrames;
                long produced = end - audio.preSkip;
                require(produced <= frames, "Opus output exceeds descriptor frame count");
                if (produced > 0) {
                    var media = new MediaInfo(
                        Encoding.OGG_OPUS,
                        channels,
                        48_000,
                        produced,
                        audio.preSkip,
                        audio.outputGain);
                    return new OpusPrefix(media, audio.packetIndex - 2);
                }
            }
        } catch (InvalidMedia | UnknownMedia | ArithmeticException failure) {
            throw AssetLoadException.content("Invalid model Opus prefix: " + failure.getMessage(), failure);
        }
        throw AssetLoadException.content("Sound prefix produced no effective PCM");
    }

    public static Inspection inspect(ByteBuffer source) {
        Objects.requireNonNull(source, "source");
        var parser = new Parser(source.duplicate());
        try {
            return Inspection.playable(parser.parse());
        } catch (UnknownMedia exception) {
            return Inspection.failure(Disposition.UNKNOWN, exception.getMessage());
        } catch (InvalidMedia | ArithmeticException exception) {
            var disposition = parser.encoding == null ? Disposition.UNKNOWN : Disposition.CORRUPT_SUPPORTED;
            return Inspection.failure(disposition, exception.getMessage());
        }
    }

    public static Inspection admit(ByteBuffer source, Encoding encoding, int channels, long sampleRate, long frames) {
        Objects.requireNonNull(encoding, "encoding");
        var inspection = inspect(source);
        if (!inspection.playable()) {
            return inspection;
        }
        var media = inspection.media();
        if (media.encoding() != encoding || media.channels() != channels
            || media.sampleRate() != sampleRate
            || media.frames() != frames) {
            return Inspection
                .failure(Disposition.CORRUPT_SUPPORTED, "declared audio metadata does not match the encoded stream");
        }
        return inspection;
    }

    public static Optional<Encoding> detect(ByteBuffer source) {
        var inspection = inspect(source);
        return inspection.playable() ? Optional.of(
            inspection.media()
                .encoding())
            : Optional.empty();
    }

    public enum Encoding {
        OGG_VORBIS,
        OGG_OPUS
    }

    public enum Disposition {
        PLAYABLE,
        UNKNOWN,
        CORRUPT_SUPPORTED
    }

    public record MediaInfo(Encoding encoding, int channels, long sampleRate, long frames, int preSkip,
        int outputGain) {

        public MediaInfo {
            Objects.requireNonNull(encoding, "encoding");
            if ((channels != 1 && channels != 2) || sampleRate <= 0
                || frames < 0
                || preSkip < 0
                || outputGain < Short.MIN_VALUE
                || outputGain > Short.MAX_VALUE) {
                throw new IllegalArgumentException("invalid audio metadata");
            }
        }

        public boolean shortEligible() {
            return frames < Math.multiplyExact(4L, sampleRate);
        }
    }

    public record Inspection(Disposition disposition, @Nullable MediaInfo media, String diagnostic) {

        public Inspection {
            Objects.requireNonNull(disposition, "disposition");
            Objects.requireNonNull(diagnostic, "diagnostic");
            if ((disposition == Disposition.PLAYABLE) != (media != null)) {
                throw new IllegalArgumentException("playable inspection requires media metadata");
            }
        }

        public boolean playable() {
            return disposition == Disposition.PLAYABLE;
        }

        private static Inspection playable(MediaInfo media) {
            return new Inspection(Disposition.PLAYABLE, media, "");
        }

        private static Inspection failure(Disposition disposition, String diagnostic) {
            return new Inspection(disposition, null, diagnostic == null ? "invalid media" : diagnostic);
        }
    }

    private static final class Parser {

        private final ByteBuffer source;
        private final ByteBuffer packetPrefix;
        private @Nullable Timeline timeline;
        private @Nullable Encoding encoding;
        private long serial;
        private long expectedSequence;
        private boolean firstPage = true;
        private boolean sawEos;

        private Parser(ByteBuffer source) {
            this.source = source;
            packetPrefix = source.duplicate()
                .order(ByteOrder.LITTLE_ENDIAN);
            packetPrefix.limit(packetPrefix.position());
        }

        private MediaInfo parse() throws InvalidMedia, UnknownMedia {
            while (source.hasRemaining()) {
                parsePage(false);
            }
            require(!firstPage, "empty Ogg stream");
            require(sawEos, "Ogg stream has no EOS page");
            require(!packetPrefix.hasRemaining(), "Ogg stream ends in a partial packet");
            if (timeline == null) {
                throw new UnknownMedia("Ogg stream has no supported identification packet");
            }
            return timeline.finish();
        }

        private void parsePage(boolean opusPrefix) throws InvalidMedia, UnknownMedia {
            int pageOffset = source.position();
            require(source.remaining() >= 27, "truncated Ogg page header");
            require(matches(source, pageOffset, OGG), "invalid Ogg capture pattern");
            require(unsignedByte(pageOffset + 4) == 0, "unsupported Ogg version");

            int flags = unsignedByte(pageOffset + 5);
            require((flags & ~0x07) == 0, "invalid Ogg page flags");
            boolean continued = (flags & 0x01) != 0;
            boolean bos = (flags & 0x02) != 0;
            boolean eos = (flags & 0x04) != 0;
            long granule = littleLong(pageOffset + 6);
            long pageSerial = unsignedInt(pageOffset + 14);
            long sequence = unsignedInt(pageOffset + 18);
            int segmentCount = unsignedByte(pageOffset + 26);
            require(source.remaining() >= 27 + segmentCount, "truncated Ogg segment table");

            int bodySize = 0;
            for (int index = 0; index < segmentCount; index++) {
                bodySize += unsignedByte(pageOffset + 27 + index);
            }
            int pageSize = 27 + segmentCount + bodySize;
            require(source.remaining() >= pageSize, "truncated Ogg page body");
            if (firstPage) {
                rememberSupportedEncoding(pageOffset + 27 + segmentCount);
            }
            require(checksum(pageOffset, pageSize) == unsignedInt(pageOffset + 22), "Ogg page checksum mismatch");

            if (firstPage) {
                require(bos && !continued && sequence == 0, "invalid initial Ogg page");
                serial = pageSerial;
                firstPage = false;
            } else {
                require(!bos, "multiple Ogg logical streams are not supported");
                require(pageSerial == serial, "multiple Ogg serial numbers are not supported");
                require(sequence == expectedSequence, "non-contiguous Ogg page sequence");
                require(continued == packetPrefix.hasRemaining(), "invalid Ogg packet continuation");
            }
            require(!sawEos, "bytes follow the Ogg EOS page");
            expectedSequence = (sequence + 1) & 0xffff_ffffL;

            int cursor = pageOffset + 27 + segmentCount;
            for (int index = 0; index < segmentCount; index++) {
                int size = unsignedByte(pageOffset + 27 + index);
                // Native codec/opus.cc:325-365 borrows a packet view. The Java metadata probe reads at
                // most 30 bytes (Vorbis identification), and its only exact size check is OpusHead == 19
                // (SupportedAudioProbe.java:249-315,354-376). Every continued packet starts with a full
                // 255-byte lace, so even across pages its first lace contains everything the probe needs.
                if (!packetPrefix.hasRemaining()) {
                    packetPrefix.limit(cursor + size);
                    packetPrefix.position(cursor);
                }
                cursor += size;
                if (size < 255) {
                    acceptPacket(packetPrefix);
                    packetPrefix.position(packetPrefix.limit());
                }
            }
            require(!eos || !packetPrefix.hasRemaining(), "EOS page ends in a partial packet");
            // Native codec/opus.cc:426-433,463-465 checks audio granules while feeding the decoder.
            // The general Java metadata inspector retains its own permissive endPage rules.
            if (opusPrefix && timeline instanceof OpusTimeline opus && opus.pageFrames == 0) {
                require(!eos, "Opus EOS page has no audio packet");
            } else if (timeline != null) {
                if (opusPrefix) require(granule >= 0, "Opus audio page lacks a granule");
                timeline.endPage(granule, eos);
            }
            sawEos = eos;
            source.position(pageOffset + pageSize);
        }

        private void rememberSupportedEncoding(int packetOffset) {
            if (matches(source, packetOffset, OPUS_HEAD)) {
                encoding = Encoding.OGG_OPUS;
            } else if (matches(source, packetOffset, VORBIS_IDENTIFICATION)) {
                encoding = Encoding.OGG_VORBIS;
            }
        }

        private void acceptPacket(ByteBuffer bytes) throws InvalidMedia, UnknownMedia {
            if (timeline == null) {
                if (matches(bytes, OPUS_HEAD)) {
                    encoding = Encoding.OGG_OPUS;
                    timeline = new OpusTimeline();
                } else if (matches(bytes, VORBIS_IDENTIFICATION)) {
                    encoding = Encoding.OGG_VORBIS;
                    timeline = new VorbisTimeline();
                } else {
                    throw new UnknownMedia("Ogg stream uses an unsupported codec");
                }
            }
            timeline.acceptPacket(bytes);
        }

        private int unsignedByte(int index) {
            return Byte.toUnsignedInt(source.get(index));
        }

        private long unsignedInt(int index) {
            return Integer.toUnsignedLong(
                unsignedByte(index) | unsignedByte(index + 1) << 8
                    | unsignedByte(index + 2) << 16
                    | unsignedByte(index + 3) << 24);
        }

        private long littleLong(int index) {
            long result = 0;
            for (int shift = 0; shift < Long.SIZE; shift += 8) {
                result |= (long) unsignedByte(index + shift / 8) << shift;
            }
            return result;
        }

        private long checksum(int offset, int size) {
            int crc = 0;
            for (int index = 0; index < size; index++) {
                int value = index >= 22 && index < 26 ? 0 : unsignedByte(offset + index);
                crc = crc << 8 ^ OGG_CRC_TABLE[(crc >>> 24 ^ value) & 0xff];
            }
            return Integer.toUnsignedLong(crc);
        }
    }

    private interface Timeline {

        void acceptPacket(ByteBuffer packet) throws InvalidMedia;

        void endPage(long granule, boolean eos) throws InvalidMedia;

        MediaInfo finish() throws InvalidMedia;
    }

    private static final class VorbisTimeline implements Timeline {

        private int packetIndex;
        private int channels;
        private long sampleRate;
        private long finalGranule = -1;

        @Override
        public void acceptPacket(ByteBuffer packet) throws InvalidMedia {
            if (packetIndex == 0) {
                require(
                    packet.remaining() >= 30 && matches(packet, VORBIS_IDENTIFICATION),
                    "invalid Vorbis identification header");
                int start = packet.position();
                require(packet.getInt(start + 7) == 0, "unsupported Vorbis version");
                channels = Byte.toUnsignedInt(packet.get(start + 11));
                require(channels == 1 || channels == 2, "unsupported Vorbis channel count");
                sampleRate = Integer.toUnsignedLong(packet.getInt(start + 12));
                require(sampleRate != 0, "invalid Vorbis sample rate");
                require((packet.get(start + 29) & 1) != 0, "invalid Vorbis identification framing bit");
            } else if (packetIndex == 1) {
                require(matches(packet, VORBIS_COMMENT), "invalid Vorbis comment header");
            } else if (packetIndex == 2) {
                require(matches(packet, VORBIS_SETUP), "invalid Vorbis setup header");
            }
            packetIndex++;
        }

        @Override
        public void endPage(long granule, boolean eos) throws InvalidMedia {
            if (eos) {
                require(granule >= 0, "invalid Vorbis final granule");
                finalGranule = granule;
            }
        }

        @Override
        public MediaInfo finish() throws InvalidMedia {
            require(packetIndex >= 3, "incomplete Vorbis headers");
            require(finalGranule >= 0, "Vorbis stream has no final granule");
            return new MediaInfo(Encoding.OGG_VORBIS, channels, sampleRate, finalGranule, 0, 0);
        }
    }

    private static final class OpusTimeline implements Timeline {

        private int packetIndex;
        private int channels;
        private int preSkip;
        private int outputGain;
        private long decodedFrames;
        private long pageFrames;
        private long origin = Long.MIN_VALUE;
        private long finalGranule = -1;

        @Override
        public void acceptPacket(ByteBuffer packet) throws InvalidMedia {
            if (packetIndex == 0) {
                require(packet.remaining() == 19 && matches(packet, OPUS_HEAD), "invalid Opus identification header");
                int start = packet.position();
                int version = Byte.toUnsignedInt(packet.get(start + 8));
                require(version <= 15, "unsupported Opus version");
                channels = Byte.toUnsignedInt(packet.get(start + 9));
                require(channels == 1 || channels == 2, "unsupported Opus channel count");
                preSkip = Short.toUnsignedInt(packet.getShort(start + 10));
                outputGain = packet.getShort(start + 16);
                require(packet.get(start + 18) == 0, "unsupported Opus channel mapping family");
            } else if (packetIndex == 1) {
                require(matches(packet, OPUS_TAGS), "invalid Opus tags header");
            } else {
                long frames = opusPacketFrames(packet);
                decodedFrames = Math.addExact(decodedFrames, frames);
                pageFrames = Math.addExact(pageFrames, frames);
            }
            packetIndex++;
        }

        @Override
        public void endPage(long granule, boolean eos) throws InvalidMedia {
            if (packetIndex <= 2 || granule == -1) {
                pageFrames = 0;
                return;
            }
            require(granule >= 0, "invalid Opus granule");
            if (origin == Long.MIN_VALUE) {
                if (eos && granule < decodedFrames) {
                    origin = 0;
                } else {
                    require(granule >= decodedFrames, "Opus granule precedes decoded packets");
                    origin = granule - decodedFrames;
                }
            }
            long decodedGranule = Math.addExact(origin, decodedFrames);
            if (eos) {
                require(granule <= decodedGranule, "Opus final granule exceeds decoded packets");
                require(decodedGranule - granule <= pageFrames, "Opus end trimming exceeds the final page");
                finalGranule = granule;
            } else {
                require(granule == decodedGranule, "inconsistent Opus page granule");
            }
            pageFrames = 0;
        }

        @Override
        public MediaInfo finish() throws InvalidMedia {
            require(packetIndex >= 2, "incomplete Opus headers");
            require(origin != Long.MIN_VALUE && finalGranule >= 0, "Opus stream has no playable timeline");
            long start = Math.addExact(origin, preSkip);
            require(finalGranule >= start, "Opus final granule precedes pre-skip");
            return new MediaInfo(Encoding.OGG_OPUS, channels, 48_000, finalGranule - start, preSkip, outputGain);
        }
    }

    /** The same packet duration used by the full Opus timeline during admission. */
    static long admittedPacketFrames(byte[] packet) throws IOException {
        try {
            return opusPacketFrames(ByteBuffer.wrap(packet));
        } catch (InvalidMedia failure) {
            throw new IOException(failure);
        }
    }

    private static long opusPacketFrames(ByteBuffer packet) throws InvalidMedia {
        require(packet.hasRemaining(), "empty Opus packet");
        int toc = Byte.toUnsignedInt(packet.get(packet.position()));
        int config = toc >>> 3;
        int samplesPerFrame;
        if (config < 12) {
            samplesPerFrame = SILK_FRAME_SAMPLES[config & 3];
        } else if (config < 16) {
            samplesPerFrame = HYBRID_FRAME_SAMPLES[config & 1];
        } else {
            samplesPerFrame = CELT_FRAME_SAMPLES[config & 3];
        }
        int frameCount = switch (toc & 3) {
            case 0 -> 1;
            case 1, 2 -> 2;
            case 3 -> {
                require(packet.remaining() >= 2, "truncated Opus frame-count byte");
                yield Byte.toUnsignedInt(packet.get(packet.position() + 1)) & 0x3f;
            }
            default -> throw new AssertionError();
        };
        require(frameCount > 0 && (long) samplesPerFrame * frameCount <= 5_760, "invalid Opus packet duration");
        return (long) samplesPerFrame * frameCount;
    }

    private static boolean matches(ByteBuffer bytes, int offset, byte[] expected) {
        if (offset < bytes.position() || offset > bytes.limit() - expected.length) {
            return false;
        }
        for (int index = 0; index < expected.length; index++) {
            if (bytes.get(offset + index) != expected[index]) {
                return false;
            }
        }
        return true;
    }

    private static boolean matches(ByteBuffer bytes, byte[] expected) {
        return matches(bytes, bytes.position(), expected);
    }

    private static int[] createCrcTable() {
        int[] table = new int[256];
        for (int index = 0; index < table.length; index++) {
            int value = index << 24;
            for (int bit = 0; bit < 8; bit++) {
                value = value << 1 ^ ((value & 0x8000_0000) != 0 ? 0x04c1_1db7 : 0);
            }
            table[index] = value;
        }
        return table;
    }

    private static void require(boolean condition, String message) throws InvalidMedia {
        if (!condition) {
            throw new InvalidMedia(message);
        }
    }

    private static final class InvalidMedia extends Exception {

        private InvalidMedia(String message) {
            super(message);
        }
    }

    private static final class UnknownMedia extends Exception {

        private UnknownMedia(String message) {
            super(message);
        }
    }
}
