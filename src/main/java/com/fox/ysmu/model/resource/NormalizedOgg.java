package com.fox.ysmu.model.resource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Native codec/ogg_muxer.cc:21-129 and codec/audio.cc:590-804. Each output chunk owns complete Ogg pages. */
final class NormalizedOgg {

    private static final int PAGE_LIMIT = RawSoundFile.REGULAR_CHUNK_LIMIT;
    private static final String TRACK = "R128_TRACK_GAIN=";
    private static final String ALBUM = "R128_ALBUM_GAIN=";
    private static final int HEADER = 27;
    private static final int[] CRC = new int[256];

    static {
        // mini_ogg.cc:25-34. The Ogg checksum uses the polynomial in forward bit order.
        for (int i = 0; i < CRC.length; i++) {
            int value = i << 24;
            for (int bit = 0; bit < 8; bit++) value = (value << 1) ^ (value < 0 ? 0x04c11db7 : 0);
            CRC[i] = value;
        }
    }

    private NormalizedOgg() {}

    record Packet(byte[] bytes, long granule, boolean eos) {}

    /** Only used after SupportedAudioProbe has checked the complete stream, including CRC and continuation. */
    static final class Reader {

        private final ByteBuffer source;
        private int segment;
        private int end;
        private int lastComplete;
        private long granule;
        private boolean eos;
        private final boolean opus;
        private int packets;

        Reader(byte[] source, boolean opus) {
            this.opus = opus;
            this.source = ByteBuffer.wrap(source)
                .order(ByteOrder.LITTLE_ENDIAN);
        }

        int serial() {
            return source.getInt(14);
        }

        Packet next() throws IOException {
            var bytes = new ByteArrayOutputStream();
            while (true) {
                if (segment == end) {
                    if (!source.hasRemaining()) throw new IOException("Missing Ogg packet or EOS");
                    int page = source.position();
                    granule = source.getLong(page + 6);
                    eos = (source.get(page + 5) & 4) != 0;
                    segment = page + HEADER;
                    end = segment + Byte.toUnsignedInt(source.get(page + 26));
                    source.position(end);
                    lastComplete = end - 1;
                    while (lastComplete >= segment && source.get(lastComplete) == (byte) 255) lastComplete--;
                    if (lastComplete < segment && granule != -1) throw new IOException("Unexpected empty Ogg granule");
                    if (segment == end) continue;
                }
                int size = Byte.toUnsignedInt(source.get(segment));
                boolean last = segment++ == lastComplete;
                bytes.write(source.array(), source.position(), size);
                source.position(source.position() + size);
                if (size < 255) {
                    if (last && granule < 0 && (eos || opus && packets >= 2))
                        throw new IOException("Missing completed packet granule");
                    packets++;
                    return new Packet(bytes.toByteArray(), last ? granule : -1, last && eos);
                }
            }
        }
    }

    /** codec/audio.cc:226-313,590-610. Keep only the two signed R128 values, in canonical order. */
    static byte[] tags(byte[] original) throws IOException {
        Integer track = null, album = null;
        if (original != null) {
            ByteBuffer input = ByteBuffer.wrap(original)
                .order(ByteOrder.LITTLE_ENDIAN);
            if (input.remaining() < 16) throw new IOException("Truncated OpusTags");
            input.position(8);
            int vendorSize = length(input);
            input.position(input.position() + vendorSize);
            int count = length(input);
            for (int i = 0; i < count; i++) {
                int size = length(input);
                int offset = input.position();
                String key = new String(original, offset, Math.min(TRACK.length(), size), StandardCharsets.US_ASCII);
                if (key.equalsIgnoreCase(TRACK)) {
                    if (track != null) throw new IOException("Duplicate R128 track gain");
                    track = gain(original, offset + TRACK.length(), size - TRACK.length());
                } else if (key.equalsIgnoreCase(ALBUM)) {
                    if (album != null) throw new IOException("Duplicate R128 album gain");
                    album = gain(original, offset + ALBUM.length(), size - ALBUM.length());
                }
                input.position(offset + size);
            }
            if (input.hasRemaining() && (input.get() & 1) != 0) throw new IOException("Required OpusTags extension");
        }
        byte[] vendor = "YSM".getBytes(StandardCharsets.US_ASCII);
        // Signature, vendor and count, followed by at most two signed 16-bit gain comments.
        int maxSize = 8 + 4 + vendor.length + 4 + 2 * (4 + TRACK.length() + 6);
        ByteBuffer result = ByteBuffer.allocate(maxSize)
            .order(ByteOrder.LITTLE_ENDIAN);
        result.put("OpusTags".getBytes(StandardCharsets.US_ASCII))
            .putInt(vendor.length)
            .put(vendor);
        result.putInt((track == null ? 0 : 1) + (album == null ? 0 : 1));
        if (track != null) comment(result, TRACK + track);
        if (album != null) comment(result, ALBUM + album);
        return copy(result);
    }

    private static int length(ByteBuffer input) throws IOException {
        if (input.remaining() < 4) throw new IOException("Truncated Ogg comment field");
        int length = input.getInt();
        if (length < 0 || length > input.remaining()) throw new IOException("Invalid Ogg comment length");
        return length;
    }

    private static int gain(byte[] bytes, int offset, int length) throws IOException {
        if (length < 1 || length > 6) throw new IOException("Invalid R128 gain length");
        try {
            return Short.parseShort(new String(bytes, offset, length, StandardCharsets.US_ASCII));
        } catch (NumberFormatException failure) {
            throw new IOException("Invalid signed R128 gain", failure);
        }
    }

    private static void comment(ByteBuffer target, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        target.putInt(bytes.length)
            .put(bytes);
    }

    private static byte[] copy(ByteBuffer source) {
        byte[] result = new byte[source.position()];
        source.flip();
        source.get(result);
        return result;
    }

    /** Normalized OpusHead, OpusTags and audio each start on their own page. */
    static final class Writer {

        private final int serial;
        private final int preSkip;
        private final byte[] lacing = new byte[255];
        private final byte[] body = new byte[PAGE_LIMIT];
        private final List<byte[]> chunks = new ArrayList<>();
        private final ByteArrayOutputStream chunk = new ByteArrayOutputStream();
        private int sequence;
        private int segments;
        private int used;
        private boolean continued;
        private long granule = -1;
        private long previousGranule;
        private byte[] firstPage;
        private long packetBytes;

        Writer(int serial, byte[] head, byte[] tags) throws IOException {
            this.serial = serial;
            this.preSkip = Short.toUnsignedInt(
                ByteBuffer.wrap(head)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .getShort(10));
            packet(head, 0);
            page(false);
            packet(tags, 0);
            page(false);
        }

        void audio(byte[] packet, long position) throws IOException {
            packetBytes += packet.length;
            packet(packet, position);
        }

        private void packet(byte[] packet, long position) throws IOException {
            int offset = 0;
            while (true) {
                int size = Math.min(255, packet.length - offset);
                if (segments == lacing.length || HEADER + segments + 1 + used + size > PAGE_LIMIT) {
                    page(false);
                    continued = offset != 0;
                }
                lacing[segments++] = (byte) size;
                System.arraycopy(packet, offset, body, used, size);
                offset += size;
                used += size;
                // Multiples of 255 need a zero-length lace, including across a page boundary.
                if (size < 255) {
                    granule = position;
                    return;
                }
            }
        }

        private void page(boolean eos) throws IOException {
            if (segments == 0) throw new IOException("Missing normalized Opus audio");
            if (granule != -1) {
                if (granule < previousGranule) throw new IOException("Regressing normalized audio granule");
                previousGranule = granule;
            }
            int size = HEADER + segments + used;
            int flags = (continued ? 1 : 0) | (sequence == 0 ? 2 : 0) | (eos ? 4 : 0);
            ByteBuffer page = ByteBuffer.allocate(size)
                .order(ByteOrder.LITTLE_ENDIAN);
            page.putInt(0x5367674f)
                .put((byte) 0)
                .put((byte) flags)
                .putLong(granule);
            page.putInt(serial)
                .putInt(sequence++)
                .putInt(0)
                .put((byte) segments);
            page.put(lacing, 0, segments)
                .put(body, 0, used);
            int checksum = 0;
            for (byte value : page.array()) checksum = (checksum << 8) ^ CRC[((checksum >>> 24) ^ value) & 255];
            page.putInt(22, checksum);
            if (firstPage == null) {
                firstPage = page.array();
            } else {
                // audio.cc:680-731. The prefix may exceed PAGE_LIMIT so the very first read produces PCM.
                if (!chunks.isEmpty() && chunk.size() + size > PAGE_LIMIT) seal();
                chunk.write(page.array(), 0, size);
                if (chunks.isEmpty() && granule > preSkip) seal();
            }
            segments = used = 0;
            granule = -1;
        }

        private void seal() {
            chunks.add(chunk.toByteArray());
            chunk.reset();
        }

        SoundMediaGeneration.Candidate finish(SoundMediaGeneration.Role role, int channels, long frames, int outputGain)
            throws IOException {
            page(true);
            if (chunks.isEmpty() || previousGranule != preSkip + frames)
                throw new IOException("Incomplete normalized Opus timeline");
            if (chunk.size() != 0) seal();
            return new SoundMediaGeneration.Candidate(
                role,
                channels,
                frames,
                preSkip,
                outputGain,
                serial,
                packetBytes,
                firstPage,
                chunks);
        }
    }
}
