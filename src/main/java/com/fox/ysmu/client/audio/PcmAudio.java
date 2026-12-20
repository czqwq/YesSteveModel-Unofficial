package com.fox.ysmu.client.audio;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

final class PcmAudio {

    private final byte[][] segments;
    private final int[] segmentEnds;
    private final int size;

    /** PcmAudio.java:20-41. Transfer only the private candidate arrays. The host can mutate its SoundBuffers. */
    PcmAudio(List<byte[]> segments) {
        var retained = new ArrayList<byte[]>();
        int total = 0;
        for (var segment : segments) {
            Objects.requireNonNull(segment, "segment");
            if (segment.length != 0) {
                retained.add(segment);
                total = Math.addExact(total, segment.length);
            }
        }
        if (total == 0 || (total & 1) != 0) throw new IllegalArgumentException("Invalid mono PCM length");
        this.segments = retained.toArray(new byte[retained.size()][]);
        segmentEnds = new int[this.segments.length];
        int end = 0;
        for (int i = 0; i < this.segments.length; i++) {
            end += this.segments[i].length;
            segmentEnds[i] = end;
        }
        size = total;
    }

    /** PcmAudio.java:47-70. Paulscode consumes mutable byte arrays, so copy directly to its requested buffer. */
    void read(int offset, byte[] output, int length) {
        Objects.checkFromIndexSize(0, length, output.length);
        Objects.checkFromIndexSize(offset, length, size);
        if (length == 0) return;
        int index = Arrays.binarySearch(segmentEnds, offset + 1);
        if (index < 0) index = -index - 1;
        int localOffset = offset - (index == 0 ? 0 : segmentEnds[index - 1]);
        int written = 0;
        while (written < length) {
            var segment = segments[index++];
            int count = Math.min(length - written, segment.length - localOffset);
            System.arraycopy(segment, localOffset, output, written, count);
            written += count;
            localOffset = 0;
        }
    }

    public int size() {
        return size;
    }
}
