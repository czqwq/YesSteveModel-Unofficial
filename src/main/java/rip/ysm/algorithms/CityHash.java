package rip.ysm.algorithms;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class CityHash {

    public static final long k0 = 0xE4986A230E5AAA17L;
    public static final long k1 = 0x91AF10802CAB25A5L;
    public static final long k2 = 0xAF29CE778879D9C7L;
    public static final long kMul = 0xDE0F6EE09BDBAB91L;
    public static final int c1 = 0xcc9e2d51;
    public static final int c2 = 0x1b873593;

    public int hash32(String raw) {
        byte[] byteArray = convertString2UTF8(raw);
        int len = byteArray.length;
        if (len <= 24) {
            return len <= 12 ? (len <= 4 ? hash32Len0to4(byteArray) : hash32Len5to12(byteArray))
                : hash32Len13to24(byteArray);
        }

        // len > 24
        int h = len, g = c1 * len, f = g;
        int a0 = rotate32(fetch32(byteArray, len - 4) * c1, 17) * c2;
        int a1 = rotate32(fetch32(byteArray, len - 8) * c1, 17) * c2;
        int a2 = rotate32(fetch32(byteArray, len - 16) * c1, 17) * c2;
        int a3 = rotate32(fetch32(byteArray, len - 12) * c1, 17) * c2;
        int a4 = rotate32(fetch32(byteArray, len - 20) * c1, 17) * c2;
        h ^= a0;
        h = rotate32(h, 19);
        h = h * 5 + 0xe6546b64;
        h ^= a2;
        h = rotate32(h, 19);
        h = h * 5 + 0xe6546b64;
        g ^= a1;
        g = rotate32(g, 19);
        g = g * 5 + 0xe6546b64;
        g ^= a3;
        g = rotate32(g, 19);
        g = g * 5 + 0xe6546b64;
        f += a4;
        f = rotate32(f, 19);
        f = f * 5 + 0xe6546b64;
        int iters = (len - 1) / 20;

        int pos = 0;
        do {
            a0 = rotate32(fetch32(byteArray, pos) * c1, 17) * c2;
            a1 = fetch32(byteArray, pos + 4);
            a2 = rotate32(fetch32(byteArray, pos + 8) * c1, 17) * c2;
            a3 = rotate32(fetch32(byteArray, pos + 12) * c1, 17) * c2;
            a4 = fetch32(byteArray, pos + 16);
            h ^= a0;
            h = rotate32(h, 18);
            h = h * 5 + 0xe6546b64;
            f += a1;
            f = rotate32(f, 19);
            f = f * c1;
            g += a2;
            g = rotate32(g, 18);
            g = g * 5 + 0xe6546b64;
            h ^= a3 + a1;
            h = rotate32(h, 19);
            h = h * 5 + 0xe6546b64;
            g ^= a4;
            g = Integer.reverseBytes(g) * 5;
            h += a4 * 5;
            h = Integer.reverseBytes(h);
            f += a0;
            int swapValue = f;
            f = g;
            g = h;
            h = swapValue;

            pos += 20;
        } while (--iters != 0);

        g = rotate32(g, 11) * c1;
        g = rotate32(g, 17) * c1;
        f = rotate32(f, 11) * c1;
        f = rotate32(f, 17) * c1;
        h = rotate32(h + g, 19);
        h = h * 5 + 0xe6546b64;
        h = rotate32(h, 17) * c1;
        h = rotate32(h + f, 19);
        h = h * 5 + 0xe6546b64;
        h = rotate32(h, 17) * c1;
        return h;
    }

    public long hash64(byte[] byteArray) {
        return hash64(byteArray, 0, byteArray.length);
    }

    /** Hashes a range without copying it into a temporary array. */
    public long hash64(byte[] byteArray, int start, int length) {
        if (start < 0 || length < 0 || start > byteArray.length - length) {
            throw new IndexOutOfBoundsException("Invalid CityHash range");
        }
        int len = length;
        if (len <= 32) {
            if (len <= 16) {
                return hashLen0to16(byteArray, start, len);
            } else {
                return hashLen17to32(byteArray, start, len);
            }
        } else if (len <= 64) {
            return hashLen33to64(byteArray, start, len);
        }

        LongHashState state = new LongHashState(byteArray, start + len - 64, len);
        state.update(byteArray, start, (len - 1) & ~63, true);
        return state.finish();
    }

    // Same tail-first layout as modules/legacy/src/v3/codec/modified_city_hash.cc:165-231.
    // The port's signed server cache is a separate file. Read only the payload, excluding its trailer.
    public long hash64WithSeed(SeekableByteChannel file, int length, long seed, byte[] scratch) throws IOException {
        if (length < 0 || scratch.length < 64) throw new IllegalArgumentException("Invalid hash input");
        ByteBuffer buffer = ByteBuffer.wrap(scratch);
        if (length <= scratch.length) {
            readFully(file.position(0), buffer, length);
            return hash64WithSeed(scratch, 0, length, seed);
        }
        readFully(file.position(length - 64), buffer, 64);
        LongHashState state = new LongHashState(scratch, 0, length);
        file.position(0);
        int blocks = (length - 1) & ~63;
        for (int offset = 0; offset < blocks;) {
            int count = Math.min(blocks - offset, scratch.length & ~63);
            readFully(file, buffer, count);
            state.update(scratch, 0, count, offset == 0);
            offset += count;
        }
        return hashLen16(state.finish() - k2, seed);
    }

    private static void readFully(SeekableByteChannel file, ByteBuffer buffer, int count) throws IOException {
        buffer.clear();
        buffer.limit(count);
        while (buffer.hasRemaining()) {
            if (file.read(buffer) <= 0) throw new EOFException("Incomplete cache payload");
        }
    }

    private final class LongHashState {

        private long x, y, z;
        private final Number128 v, w;

        LongHashState(byte[] tail, int pos, int length) {
            x = fetch64(tail, pos + 24);
            y = fetch64(tail, pos + 48) + fetch64(tail, pos + 8);
            z = hashLen16(fetch64(tail, pos + 16) + length, fetch64(tail, pos + 40));
            v = weakHashLen32WithSeeds(tail, pos, length, z);
            w = weakHashLen32WithSeeds(tail, pos + 32, y + k1, x);
        }

        void update(byte[] byteArray, int start, int count, boolean first) {
            if (first) x = x * k1 + fetch64(byteArray, start);
            for (int pos = start; pos < start + count; pos += 64) {
                x = rotate(x + y + v.getLowValue() + fetch64(byteArray, pos + 8), 37) * k1;
                y = rotate(y + v.getHiValue() + fetch64(byteArray, pos + 48), 42) * k1;
                x ^= w.getHiValue();
                y += v.getLowValue() + fetch64(byteArray, pos + 40);
                z = rotate(z + w.getLowValue(), 33) * k1;
                weakHashLen32WithSeeds(byteArray, pos, v.getHiValue() * k1, x + w.getLowValue(), v);
                weakHashLen32WithSeeds(byteArray, pos + 32, z + w.getHiValue(), y + fetch64(byteArray, pos + 16), w);
                long swapValue = x;
                x = z;
                z = swapValue;
            }
        }

        long finish() {
            return hashLen16(
                hashLen16(v.getLowValue(), w.getLowValue()) + shiftMix(y) * k1 + z,
                hashLen16(v.getHiValue(), w.getHiValue()) + x);
        }
    }

    public long hash64WithSeeds(byte[] raw, long seed0, long seed1) {
        return hashLen16(hash64(raw) - seed0, seed1);
    }

    public long hash64WithSeeds(byte[] raw, int start, int length, long seed0, long seed1) {
        return hashLen16(hash64(raw, start, length) - seed0, seed1);
    }

    public long hash64WithSeed(String raw, long seed) {
        byte[] byteArray = convertString2UTF8(raw);
        return hash64WithSeeds(byteArray, k2, seed);
    }

    public long hash64WithSeed(byte[] raw, long seed) {
        return hash64WithSeeds(raw, k2, seed);
    }

    public long hash64WithSeed(byte[] raw, int start, int length, long seed) {
        return hash64WithSeeds(raw, start, length, k2, seed);
    }

    public Number128 hash128(String raw) {
        byte[] byteArray = this.convertString2UTF8(raw);
        int len = byteArray.length;
        return len >= 16
            ? hash128WithSeed(byteArray, 16, new Number128(fetch64(byteArray, 0), fetch64(byteArray, 8) + k0))
            : hash128WithSeed(byteArray, 0, new Number128(k0, k1));
    }

    public Number128 hash128WithSeed(String raw, final Number128 seed) {
        byte[] byteArray = this.convertString2UTF8(raw);
        return hash128WithSeed(byteArray, 0, seed);
    }

    private Number128 hash128WithSeed(final byte[] byteArray, int start, final Number128 seed) {
        int len = byteArray.length - start;

        if (len < 128) {
            return cityMurmur(Arrays.copyOfRange(byteArray, start, byteArray.length), seed);
        }

        Number128 v = new Number128(0L, 0L);
        Number128 w = new Number128(0L, 0L);
        long x = seed.getLowValue();
        long y = seed.getHiValue();
        long z = len * k1;
        v.setLowValue(rotate(y ^ k1, 49) * k1 + fetch64(byteArray, start));
        v.setHiValue(rotate(v.getLowValue(), 42) * k1 + fetch64(byteArray, start + 8));
        w.setLowValue(rotate(y + z, 35) * k1 + x);
        w.setHiValue(rotate(x + fetch64(byteArray, start + 88), 53) * k1);

        int pos = start;
        do {
            x = rotate(x + y + v.getLowValue() + fetch64(byteArray, pos + 8), 37) * k1;
            y = rotate(y + v.getHiValue() + fetch64(byteArray, pos + 48), 42) * k1;
            x ^= w.getHiValue();
            y += v.getLowValue() + fetch64(byteArray, pos + 40);
            z = rotate(z + w.getLowValue(), 33) * k1;
            v = weakHashLen32WithSeeds(byteArray, pos, v.getHiValue() * k1, x + w.getLowValue());
            w = weakHashLen32WithSeeds(byteArray, pos + 32, z + w.getHiValue(), y + fetch64(byteArray, pos + 16));

            long swapValue = x;
            x = z;
            z = swapValue;
            pos += 64;
            x = rotate(x + y + v.getLowValue() + fetch64(byteArray, pos + 8), 37) * k1;
            y = rotate(y + v.getHiValue() + fetch64(byteArray, pos + 48), 42) * k1;
            x ^= w.getHiValue();
            y += v.getLowValue() + fetch64(byteArray, pos + 40);
            z = rotate(z + w.getLowValue(), 33) * k1;
            v = weakHashLen32WithSeeds(byteArray, pos, v.getHiValue() * k1, x + w.getLowValue());
            w = weakHashLen32WithSeeds(byteArray, pos + 32, z + w.getHiValue(), y + fetch64(byteArray, pos + 16));
            swapValue = x;
            x = z;
            z = swapValue;
            pos += 64;
            len -= 128;
        } while (len >= 128);
        x += rotate(v.getLowValue() + z, 49) * k0;
        y = y * k0 + rotate(w.getHiValue(), 37);
        z = z * k0 + rotate(w.getLowValue(), 27);
        w.setLowValue(w.getLowValue() * 9);
        v.setLowValue(v.getLowValue() * k0);

        for (int tail_done = 0; tail_done < len;) {
            tail_done += 32;
            y = rotate(x + y, 42) * k0 + v.getHiValue();
            w.setLowValue(w.getLowValue() + fetch64(byteArray, pos + len - tail_done + 16));
            x = x * k0 + w.getLowValue();
            z += w.getHiValue() + fetch64(byteArray, pos + len - tail_done);
            w.setHiValue(w.getHiValue() + v.getLowValue());
            v = weakHashLen32WithSeeds(byteArray, pos + len - tail_done, v.getLowValue() + z, v.getHiValue());
            v.setLowValue(v.getLowValue() * k0);
        }
        x = hashLen16(x, v.getLowValue());
        y = hashLen16(y + z, w.getLowValue());
        return new Number128(
            hashLen16(x + v.getHiValue(), w.getHiValue()) + y,
            hashLen16(x + w.getHiValue(), y + v.getHiValue()));

    }

    private int hash32Len0to4(final byte[] byteArray) {
        int b = 0;
        int c = 9;
        int len = byteArray.length;
        for (int i = 0; i < len; i++) {
            int v = byteArray[i];
            b = b * c1 + v;
            c ^= b;
        }
        return fmix(mur(b, mur(len, c)));
    }

    private int hash32Len5to12(final byte[] byteArray) {
        int len = byteArray.length;
        int a = len, b = len * 5, c = 9, d = b;
        a += fetch32(byteArray, 0);
        b += fetch32(byteArray, len - 4);
        c += fetch32(byteArray, ((len >>> 1) & 4));
        return fmix(mur(c, mur(b, mur(a, d))));
    }

    private int hash32Len13to24(byte[] byteArray) {
        int len = byteArray.length;
        int a = fetch32(byteArray, (len >>> 1) - 4);
        int b = fetch32(byteArray, 4);
        int c = fetch32(byteArray, len - 8);
        int d = fetch32(byteArray, (len >>> 1));
        int e = fetch32(byteArray, 0);
        int f = fetch32(byteArray, len - 4);
        int h = len;

        return fmix(mur(f, mur(e, mur(d, mur(c, mur(b, mur(a, h)))))));
    }

    private long hashLen0to16(byte[] byteArray) {
        return hashLen0to16(byteArray, 0, byteArray.length);
    }

    private long hashLen0to16(byte[] byteArray, int start, int len) {
        if (len >= 8) {
            long mul = k2 + len * 2;
            long a = fetch64(byteArray, start) + k2;
            long b = fetch64(byteArray, start + len - 8);
            long c = rotate(b, 37) * mul + a;
            long d = (rotate(a, 25) + b) * mul;
            return hashLen16(c, d, mul);
        }
        if (len >= 4) {
            long mul = k2 + len * 2;
            long a = fetch32(byteArray, start) & 0xffffffffL;
            return hashLen16(len + (a << 3), fetch32(byteArray, start + len - 4) & 0xffffffffL, mul);
        }
        if (len > 0) {
            int a = byteArray[start] & 0xff;
            int b = byteArray[start + (len >>> 1)] & 0xff;
            int c = byteArray[start + len - 1] & 0xff;
            int y = a + (b << 8);
            int z = len + (c << 2);
            return shiftMix(y * k2 ^ z * k0) * k2;
        }
        return k2;
    }

    private long hashLen17to32(byte[] byteArray) {
        return hashLen17to32(byteArray, 0, byteArray.length);
    }

    private long hashLen17to32(byte[] byteArray, int start, int len) {
        long mul = k2 + len * 2;
        long a = fetch64(byteArray, start) * k1;
        long b = fetch64(byteArray, start + 8);
        long c = fetch64(byteArray, start + len - 8) * mul;
        long d = fetch64(byteArray, start + len - 16) * k2;
        return hashLen16(rotate(a + b, 43) + rotate(c, 30) + d, a + rotate(b + k2, 18) + c, mul);
    }

    private long hashLen33to64(byte[] byteArray) {
        return hashLen33to64(byteArray, 0, byteArray.length);
    }

    private long hashLen33to64(byte[] byteArray, int start, int len) {
        long mul = k2 + len * 2;
        long a = fetch64(byteArray, start) * k2;
        long b = fetch64(byteArray, start + 8);
        long c = fetch64(byteArray, start + len - 24);
        long d = fetch64(byteArray, start + len - 32);
        long e = fetch64(byteArray, start + 16) * k2;
        long f = fetch64(byteArray, start + 24) * 9;
        long g = fetch64(byteArray, start + len - 8);
        long h = fetch64(byteArray, start + len - 16) * mul;
        long u = rotate(a + g, 43) + (rotate(b, 30) + c) * 9;
        long v = ((a + g) ^ d) + f + 1;
        long w = Long.reverseBytes((u + v) * mul) + h;
        long x = rotate(e + f, 42) + c;
        long y = (Long.reverseBytes((v + w) * mul) + g) * mul;
        long z = e + f + c;
        a = Long.reverseBytes((x + z) * mul + y) + b;
        b = shiftMix((z + a) * mul + d + h) * mul;
        return b + x;
    }

    private long loadUnaligned64(final byte[] byteArray, final int start) {
        return (byteArray[start] & 0xffL) | ((byteArray[start + 1] & 0xffL) << 8)
            | ((byteArray[start + 2] & 0xffL) << 16)
            | ((byteArray[start + 3] & 0xffL) << 24)
            | ((byteArray[start + 4] & 0xffL) << 32)
            | ((byteArray[start + 5] & 0xffL) << 40)
            | ((byteArray[start + 6] & 0xffL) << 48)
            | ((byteArray[start + 7] & 0xffL) << 56);
    }

    private int loadUnaligned32(final byte[] byteArray, final int start) {
        return (byteArray[start] & 0xff) | ((byteArray[start + 1] & 0xff) << 8)
            | ((byteArray[start + 2] & 0xff) << 16)
            | ((byteArray[start + 3] & 0xff) << 24);
    }

    private long fetch64(byte[] byteArray, final int start) {
        return loadUnaligned64(byteArray, start);
    }

    private int fetch32(byte[] byteArray, final int start) {
        return loadUnaligned32(byteArray, start);
    }

    private long rotate(long val, int shift) {
        return shift == 0 ? val : ((val >>> shift) | (val << (64 - shift)));
    }

    static int rotate32(int val, int shift) {
        return shift == 0 ? val : ((val >>> shift) | (val << (32 - shift)));
    }

    private long hashLen16(long u, long v, long mul) {
        long a = (u ^ v) * mul;
        a ^= (a >>> 47);
        long b = (v ^ a) * mul;
        b ^= (b >>> 47);
        b *= mul;
        return b;
    }

    private long hashLen16(long u, long v) {
        return hash128to64(new Number128(u, v));
    }

    private long hash128to64(final Number128 number128) {
        long low = number128.getLowValue();
        long high = number128.getHiValue();

        // kMul * ShiftMix(kMul * (ShiftMix((low ^ high) * kMul) ^ low))
        long term1 = (low ^ high) * kMul;
        long term2 = (shiftMix(term1) ^ low) * kMul;

        return kMul * shiftMix(term2);
    }

    private long shiftMix(long val) {
        return val ^ (val >>> 47);
    }

    private int fmix(int h) {
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        h ^= h >>> 16;
        return h;
    }

    private int mur(int a, int h) {
        a *= c1;
        a = rotate32(a, 17);
        a *= c2;
        h ^= a;
        h = rotate32(h, 19);
        return h * 5 + 0xe6546b64;
    }

    private Number128 weakHashLen32WithSeeds(byte[] byteArray, int start, long a, long b) {
        Number128 result = new Number128(0L, 0L);
        weakHashLen32WithSeeds(byteArray, start, a, b, result);
        return result;
    }

    private void weakHashLen32WithSeeds(byte[] byteArray, int start, long a, long b, Number128 result) {
        long w = fetch64(byteArray, start);
        long x = fetch64(byteArray, start + 8);
        long y = fetch64(byteArray, start + 16);
        long z = fetch64(byteArray, start + 24);
        a += w;
        b = rotate(b + a + z, 21);
        long c = a;
        a += x;
        a += y;
        b += rotate(a, 44);
        result.setLowValue(a + z);
        result.setHiValue(b + c);
    }

    private Number128 cityMurmur(final byte[] byteArray, Number128 seed) {
        int len = byteArray.length;
        long a = seed.getLowValue();
        long b = seed.getHiValue();
        long c = 0L;
        long d = 0L;
        int l = len - 16;
        if (l <= 0) { // len <= 16
            a = shiftMix(a * k1) * k1;
            c = b * k1 + hashLen0to16(byteArray);
            d = shiftMix(a + (len >= 8 ? fetch64(byteArray, 0) : c));
        } else { // len > 16
            c = hashLen16(fetch64(byteArray, len - 8) + k1, a);
            d = hashLen16(b + len, c + fetch64(byteArray, len - 16));
            a += d;
            int pos = 0;
            do {
                a ^= shiftMix(fetch64(byteArray, pos) * k1) * k1;
                a *= k1;
                b ^= a;
                c ^= shiftMix(fetch64(byteArray, pos + 8) * k1) * k1;
                c *= k1;
                d ^= c;
                pos += 16;
                l -= 16;
            } while (l > 0);
        }
        a = hashLen16(a, c);
        b = hashLen16(d, b);
        return new Number128(a ^ b, hashLen16(b, a));
    }

    private byte[] convertString2UTF8(String raw) {
        return raw.getBytes(StandardCharsets.UTF_8);
    }

    class Number128 {

        private long lowValue;
        private long hiValue;

        public Number128(long lowValue, long hiValue) {
            this.setLowValue(lowValue);
            this.setHiValue(hiValue);
        }

        public long getLowValue() {
            return lowValue;
        }

        public long getHiValue() {
            return hiValue;
        }

        public void setLowValue(long lowValue) {
            this.lowValue = lowValue;
        }

        public void setHiValue(long hiValue) {
            this.hiValue = hiValue;
        }
    }
}
