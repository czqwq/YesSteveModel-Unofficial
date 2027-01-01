package com.fox.ysmu.client.audio;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

import com.fox.ysmu.format.AssetLoadException;
import com.fox.ysmu.model.resource.SupportedAudioProbe;

import io.github.jaredmdobson.concentus.OpusDecoder;
import io.github.jaredmdobson.concentus.OpusException;
import io.github.jaredmdobson.concentus.OpusPacketInfo;

/**
 * Upstream codec/opus.cc:408-424,491-557: 48 kHz mono s16le, header gain, pre-skip and exact EOS trimming.
 * Concentus replaces the unavailable 1.20 native decoder; Ogg admission is the upstream Java probe.
 * Encoded model bytes already live in memory; only one packet of PCM is retained, never a decoded whole clip.
 */
public final class OpusPcmStream implements Closeable {

    @FunctionalInterface
    interface EncodedWindow {

        void requireThrough(int pageEnd) throws IOException;
    }

    private final EncodedWindow window;
    private byte[] encoded;
    private OpusDecoder decoder;
    private final SupportedAudioProbe.MediaInfo media;
    private final short[] pcm;
    private long skip;
    private long remaining;
    private int sampleIndex;
    private int sampleEnd;
    private boolean verifiedEnd;
    private int pageEnd;
    private boolean missingGranule;
    private int segment;
    private int segmentEnd;
    private int body;

    public OpusPcmStream(byte[] data) throws IOException {
        this(data, SupportedAudioProbe.inspect(ByteBuffer.wrap(data)), null);
    }

    OpusPcmStream(byte[] data, SupportedAudioProbe.Inspection inspection, EncodedWindow window) throws IOException {
        this(data, requireOpus(inspection), window);
        nextPacket(false); // OpusHead and OpusTags have already been admitted by the upstream probe.
        nextPacket(false);
    }

    /**
     * SoundMedia.java:107-122,157-182 validates a target's first chunk by decoding through the first
     * effective page. Native codec/opus.cc:176-188,493-523 decodes every complete packet on that page.
     * The chunk starts with OpusTags. Keep it separate from the descriptor's already validated OpusHead.
     */
    public static void validatePrefix(byte[] head, byte[] firstChunk, int channels, long frames) throws IOException {
        var prefix = SupportedAudioProbe.inspectOpusPrefix(head, firstChunk, channels, frames);
        try (var stream = new OpusPcmStream(firstChunk, prefix.media(), null)) {
            stream.nextPacket(false);
            long decoded = 0;
            for (int i = 0; i < prefix.packetCount(); i++) {
                int count = stream.nextPacket(true);
                if (count < 0) throw AssetLoadException.content("Incomplete Opus prefix");
                decoded += count;
            }
            if (decoded - stream.skip < stream.frames())
                throw AssetLoadException.content("Sound prefix produced insufficient PCM");
        }
    }

    private static SupportedAudioProbe.MediaInfo requireOpus(SupportedAudioProbe.Inspection inspection)
        throws IOException {
        if (!inspection.playable() || inspection.media()
            .encoding() != SupportedAudioProbe.Encoding.OGG_OPUS) {
            throw AssetLoadException.content("Invalid Ogg Opus: " + inspection.diagnostic());
        }
        return inspection.media();
    }

    private OpusPcmStream(byte[] data, SupportedAudioProbe.MediaInfo media, EncodedWindow window) throws IOException {
        this.window = window;
        encoded = data;
        this.media = media;
        skip = media.preSkip();
        remaining = media.frames();
        pcm = new short[5760 * media.channels()];
        try {
            decoder = new OpusDecoder(48000, media.channels());
            decoder.setGain(media.outputGain());
        } catch (OpusException failure) {
            throw new IOException("Could not initialize Opus", failure);
        }
    }

    public long frames() {
        return media.frames();
    }

    /** Returns whole mono frames only; a short positive read is allowed at EOF. */
    public int read(byte[] output, int offset, int length) throws IOException {
        if (offset < 0 || length < 0 || offset > output.length - length) throw new IndexOutOfBoundsException();
        if (encoded == null) return -1;
        if (remaining == 0) {
            verifyEnd();
            return -1;
        }
        if (length < 2) return 0;
        int start = offset;
        int limit = offset + length - length % 2;
        while (offset < limit && remaining > 0) {
            if (sampleIndex >= sampleEnd) decodePacket();
            int value = pcm[sampleIndex++];
            // Native opus.cc:542-548 uses nearbyint, including ties-to-even, after applying per-channel gain.
            if (media.channels() == 2) value = (int) Math.rint((value + pcm[sampleIndex++]) / 2.0);
            output[offset++] = (byte) value;
            output[offset++] = (byte) (value >> 8);
            remaining--;
        }
        if (remaining == 0) verifyEnd();
        return offset - start;
    }

    private void decodePacket() throws IOException {
        do {
            int frames = nextPacket(true);
            if (frames < 0) throw AssetLoadException.content("Opus ended before the admitted frame count");
            int discarded = (int) Math.min(skip, frames);
            skip -= discarded;
            sampleIndex = discarded * media.channels();
            sampleEnd = frames * media.channels();
        } while (sampleIndex >= sampleEnd);
    }

    private int decode(byte[] packet, int offset, int length) throws IOException {
        // Native codec/opus.cc:438-455,493-503 validates the decoded duration even for a trimmed packet.
        int expected = OpusPacketInfo.getNumSamples(packet, offset, length, 48000);
        if (expected <= 0 || expected > 5760) throw AssetLoadException.content("Invalid Opus packet duration");
        int frames;
        try {
            frames = decoder.decode(packet, offset, length, pcm, 0, expected, false);
        } catch (OpusException | RuntimeException failure) {
            throw AssetLoadException.content("Invalid Opus packet", failure);
        }
        if (frames != expected) throw AssetLoadException.content("Opus packet duration mismatch");
        return frames;
    }

    private void verifyEnd() throws IOException {
        if (verifiedEnd) return;
        // Native decoder validates every packet, including packets entirely removed by final-page trimming.
        while (nextPacket(true) >= 0) {
            // Discard the trimmed samples.
        }
        verifiedEnd = true;
    }

    /**
     * Native codec/opus.cc:325-365 borrows a contiguous packet from the page body. Only a packet spanning
     * pages must be assembled. Concentus accepts an offset and length into the immutable 1.7 model bytes.
     */
    private int nextPacket(boolean audio) throws IOException {
        ByteArrayOutputStream continued = null;
        while (true) {
            if (segment == segmentEnd) {
                if (pageEnd == encoded.length) return -1;
                int page = pageEnd;
                int count = encoded[page + 26] & 255;
                segment = page + 27;
                segmentEnd = segment + count;
                body = segmentEnd;
                pageEnd = body;
                for (int i = segment; i < segmentEnd; i++) pageEnd += encoded[i] & 255;
                if (window != null) window.requireThrough(pageEnd);
                // SupportedAudioProbe.java:318-342 admits pages with no granule. At playback, native
                // codec/opus.cc:426-433,463-465 requires one on each page completing an audio packet.
                if (count == 0) {
                    if ((encoded[page + 5] & 4) != 0)
                        throw AssetLoadException.content("Opus EOS page has no audio packet");
                    continue;
                }
                missingGranule = true;
                for (int i = page + 6; i < page + 14 && missingGranule; i++) missingGranule = encoded[i] == -1;
            }
            int start = body;
            int size;
            do {
                size = encoded[segment++] & 255;
                body += size;
            } while (size == 255 && segment < segmentEnd);
            if (!audio) {
                if (size < 255) return 0;
                continue;
            }
            if (size < 255 && missingGranule) throw AssetLoadException.content("Opus audio page lacks a granule");
            if (continued == null) {
                if (size < 255) return decode(encoded, start, body - start);
                continued = new ByteArrayOutputStream(body - start);
            }
            continued.write(encoded, start, body - start);
            if (size < 255) return decode(continued.toByteArray(), 0, continued.size());
        }
    }

    @Override
    public void close() {
        encoded = null;
        decoder = null;
        remaining = 0;
        sampleIndex = sampleEnd = 0;
    }
}
