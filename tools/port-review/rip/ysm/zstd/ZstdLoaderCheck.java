package rip.ysm.zstd;

import static rip.ysm.zstd.UnsafeUtil.UNSAFE;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

/** Repeated bit-stream refills and the Java fallback used by MXC chunk verification. */
@SuppressWarnings("removal")
public final class ZstdLoaderCheck {

    private ZstdLoaderCheck() {}

    public static void run() {
        refills();
        roundTrip(191);
        roundTrip(2 * Constants.MAX_BLOCK_SIZE + 97);
        System.out.println("ZSTD_LOADER_RESULT refill=pass frames=pass malformed=pass");
    }

    private static void refills() {
        byte[] bytes = new byte[32];
        new Random(87).nextBytes(bytes);
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        long start = UNSAFE.arrayBaseOffset(byte[].class) + 3L;
        var loader = new BitInputStream.Loader(bytes, start);
        for (int distance : new int[] { 0, 3, 7, 8, 11 }) {
            // Every overflow must be forgotten, even when the next refill needs no memory read.
            for (int consumed : new int[] { 65, 0, 7, 8, 63, 64 }) {
                long bits = 0x1234ABCDL + distance + consumed;
                boolean done = loader.load(start + distance, bits, consumed);
                boolean overflow = consumed > 64;
                int moved = overflow ? 0 : Math.min(distance, consumed / 8);
                boolean reload = !overflow && distance > 0 && (moved > 0 || distance < 8);
                long expected = reload ? buffer.getLong(3 + distance - moved) : bits;
                if (done != (overflow || distance == 0 || consumed / 8 > distance)
                    || loader.isOverflow() != overflow || loader.getCurrentAddress() != start + distance - moved
                    || loader.getBitsConsumed() != consumed - moved * 8 || loader.getBits() != expected)
                    throw new AssertionError("Incorrect refill at distance " + distance + ", consumed " + consumed);
            }
        }
    }

    private static void roundTrip(int length) {
        var random = new Random(123);
        byte[] plain = new byte[length];
        // Alternating repeated runs and diverse literals exercise sequences and Huffman streams.
        for (int i = 0; i < length; i++) {
            plain[i] = (byte) (i % 32 < 8 ? i % 8 : 80 + random.nextInt(16));
        }
        var encoder = new ZstdCompressor();
        byte[] output = new byte[encoder.maxCompressedLength(length)];
        int written = encoder.compress(plain, 0, length, output, 0, output.length);
        byte[] frame = Arrays.copyOf(output, written);
        if (written >= length || !Arrays.equals(plain, ZstdUtil.decompress(frame, length)))
            throw new AssertionError("Incorrect compressed frame of " + length + " bytes");

        // Retain the blocks and checksum, using a 512 KiB window without a content-size field.
        long base = UNSAFE.arrayBaseOffset(byte[].class);
        int blocks = 4 + (int) ZstdFrameDecompressor.readFrameHeader(frame, base + 4, base + written).headerSize;
        byte[] streamed = ByteBuffer.allocate(6 + written - blocks).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(Constants.MAGIC_NUMBER).put((byte) 4).put((byte) 0x48)
            .put(frame, blocks, written - blocks).array();
        if (!Arrays.equals(plain, ZstdUtil.decompress(streamed, length)))
            throw new AssertionError("Incorrect streamed frame of " + length + " bytes");

        reject(Arrays.copyOf(frame, written - 1), "Not enough input bytes");
        reject(Arrays.copyOf(frame, written + 4), "Invalid magic prefix");
        frame[written - 1] ^= 1;
        reject(frame, "Bad checksum");
    }

    private static void reject(byte[] frame, String reason) {
        try {
            ZstdUtil.decompress(frame);
            throw new AssertionError("Expected " + reason);
        } catch (MalformedInputException expected) {
            if (!expected.getMessage().startsWith(reason)) throw expected;
        }
    }
}
