package com.fox.ysmu.model.resource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import com.fox.ysmu.model.resource.SupportedAudioProbe.MediaInfo;
import com.jcraft.jogg.Packet;
import com.jcraft.jorbis.Block;
import com.jcraft.jorbis.Comment;
import com.jcraft.jorbis.DspState;
import com.jcraft.jorbis.Info;

/**
 * codec/audio.cc:446-573,1168-1249. Minecraft's JOrbis supplies the block decoder. Make its output
 * timeline explicit since a Vorbis EOS granule can include a nonzero starting offset.
 */
final class VorbisTranscoder {

    private VorbisTranscoder() {}

    static void decode(byte[] source, MediaInfo media, SoundMediaGeneration.Encoder encoder) throws IOException {
        var reader = new NormalizedOgg.Reader(source, false);
        try {
            var info = new Info();
            var comment = new Comment();
            info.init();
            comment.init();
            for (int i = 0; i < 3; i++) {
                var input = reader.next();
                if (i == 0) {
                    int sizes = Byte.toUnsignedInt(input.bytes()[28]);
                    if (input.bytes().length != 30 || (sizes & 15) < 6
                        || (sizes >>> 4) > 13
                        || (sizes & 15) > (sizes >>> 4)) throw new IOException("Invalid Vorbis block sizes");
                }
                if (i == 1) checkComment(input.bytes());
                if (input.eos() || info.synthesis_headerin(comment, packet(input, i)) != 0)
                    throw new IOException("Invalid Vorbis header");
            }
            var dsp = new DspState();
            if (info.rate <= 0 || info.rate != media.sampleRate()
                || info.channels != media.channels()
                || dsp.synthesis_init(info) != 0) throw new IOException("Invalid Vorbis decoder setup");
            var block = new Block(dsp);
            block.init(dsp);
            var resampler = info.rate == 48_000 ? null : new AudioResampler(info.rate, encoder);
            float[][][] pcm = new float[1][][];
            int[] offsets = new int[info.channels];
            long position = 0;
            boolean foundOrigin = false;
            for (int number = 3;; number++) {
                var input = reader.next();
                if (block.synthesis(packet(input, number)) != 0 || dsp.synthesis_blockin(block) != 0)
                    throw new IOException("Invalid Vorbis audio packet");
                int available = dsp.synthesis_pcmout(pcm, offsets);
                if (available < 0) throw new IOException("Vorbis synthesis failed");
                // libvorbis block.c:763-858. Prime the overlap, trim the start at the first stamp
                // and trim the tail at EOS (also when the first stamp and EOS share a page).
                int first = number == 3 ? available : 0;
                int end = available;
                position = Math.addExact(position, end - first);
                if (input.granule() >= 0) {
                    int extra = (int) Math.min(end - first, Math.max(0, position - input.granule()));
                    if (input.eos()) end -= extra;
                    else if (!foundOrigin) first += extra;
                    foundOrigin = true;
                    position = input.granule();
                }
                for (int frame = first; frame < end; frame++) {
                    float sample = pcm[0][0][offsets[0] + frame];
                    if (info.channels == 2) sample = (sample + pcm[0][1][offsets[1] + frame]) * 0.5f;
                    if (resampler == null) encoder.accept(sample);
                    else resampler.accept(sample);
                }
                if (dsp.synthesis_read(available) != 0) throw new IOException("Invalid Vorbis PCM count");
                if (input.eos()) break;
            }
            if (resampler != null) resampler.finish();
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid Vorbis stream", invalid);
        }
    }

    private static Packet packet(NormalizedOgg.Packet input, int number) {
        var packet = new Packet();
        packet.packet_base = input.bytes();
        packet.bytes = packet.packet_base.length;
        packet.packetno = number;
        packet.b_o_s = number == 0 ? 1 : 0;
        packet.e_o_s = input.eos() ? 1 : 0;
        // Apply granule trimming once, after decoding the overlapping blocks.
        packet.granulepos = -1;
        return packet;
    }

    /** Validate all lengths against the admitted packet before allowing the legacy decoder to allocate comments. */
    private static void checkComment(byte[] packet) throws IOException {
        var data = ByteBuffer.wrap(packet)
            .order(ByteOrder.LITTLE_ENDIAN);
        data.position(7);
        skipString(data);
        if (data.remaining() < 4) throw new IOException("Missing Vorbis comment count");
        int count = data.getInt();
        if (count < 0 || count > data.remaining() / 4) throw new IOException("Invalid Vorbis comment count");
        for (int i = 0; i < count; i++) skipString(data);
        if (!data.hasRemaining() || (data.get() & 1) == 0) throw new IOException("Missing Vorbis comment framing");
    }

    private static void skipString(ByteBuffer data) throws IOException {
        if (data.remaining() < 4) throw new IOException("Truncated Vorbis comment");
        int length = data.getInt();
        if (length < 0 || length > data.remaining()) throw new IOException("Invalid Vorbis comment size");
        data.position(data.position() + length);
    }
}
