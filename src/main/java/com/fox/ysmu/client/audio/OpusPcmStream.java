package com.fox.ysmu.client.audio;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

import com.fox.ysmu.format.AssetLoadException;
import com.fox.ysmu.model.resource.SupportedAudioProbe;

import io.github.jaredmdobson.concentus.OpusDecoder;
import io.github.jaredmdobson.concentus.OpusException;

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
    private int segment;
    private int segmentEnd;
    private int body;

    public OpusPcmStream(byte[] data) throws IOException {
        this(data, SupportedAudioProbe.inspect(ByteBuffer.wrap(data)), null);
    }

    OpusPcmStream(byte[] data, SupportedAudioProbe.Inspection inspection, EncodedWindow window) throws IOException {
        this.window = window;
        if (!inspection.playable() || inspection.media()
            .encoding() != SupportedAudioProbe.Encoding.OGG_OPUS) {
            throw AssetLoadException.content("Invalid Ogg Opus: " + inspection.diagnostic());
        }
        encoded = data;
        media = inspection.media();
        skip = media.preSkip();
        remaining = media.frames();
        pcm = new short[5760 * media.channels()];
        try {
            decoder = new OpusDecoder(48000, media.channels());
            decoder.setGain(media.outputGain());
        } catch (OpusException failure) {
            throw new IOException("Could not initialize Opus", failure);
        }
        nextPacket(); // OpusHead and OpusTags have already been admitted by the upstream probe.
        nextPacket();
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
            byte[] packet = nextPacket();
            if (packet == null) throw AssetLoadException.content("Opus ended before the admitted frame count");
            int frames = decode(packet);
            int discarded = (int) Math.min(skip, frames);
            skip -= discarded;
            sampleIndex = discarded * media.channels();
            sampleEnd = frames * media.channels();
        } while (sampleIndex >= sampleEnd);
    }

    private int decode(byte[] packet) throws IOException {
        int frames;
        try {
            frames = decoder.decode(packet, 0, packet.length, pcm, 0, 5760, false);
        } catch (OpusException | RuntimeException failure) {
            throw AssetLoadException.content("Invalid Opus packet", failure);
        }
        if (frames <= 0 || frames > 5760) throw AssetLoadException.content("Opus decoder made no progress");
        return frames;
    }

    private void verifyEnd() throws IOException {
        if (verifiedEnd) return;
        // Native decoder validates every packet, including packets entirely removed by final-page trimming.
        byte[] packet;
        while ((packet = nextPacket()) != null) decode(packet);
        verifiedEnd = true;
    }

    /** Packet extraction is Parser.parsePage:168-177, after the complete upstream CRC/sequence/granule admission. */
    private byte[] nextPacket() throws IOException {
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        while (true) {
            if (segment == segmentEnd) {
                if (pageEnd == encoded.length) return null;
                int page = pageEnd;
                int count = encoded[page + 26] & 255;
                segment = page + 27;
                segmentEnd = segment + count;
                body = segmentEnd;
                pageEnd = body;
                for (int i = segment; i < segmentEnd; i++) pageEnd += encoded[i] & 255;
                if (window != null) window.requireThrough(pageEnd);
                if (count == 0) continue;
            }
            int size = encoded[segment++] & 255;
            packet.write(encoded, body, size);
            body += size;
            if (size < 255) return packet.toByteArray();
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
