package com.fox.ysmu.model.resource;

import java.io.IOException;

/**
 * codec/audio.cc:947-1100 uses the mono SpeexDSP 1.2.1 quality-5 profile with zero-delay start.
 * The 1.7 port has no Speex JNI. Evaluate its Kaiser-windowed sinc phases from their defining
 * functions, advancing a single ring buffer on the exact rational 48 kHz clock.
 */
final class AudioResampler {

    private static final int RATE = 48_000;
    private static final int BASE_TAPS = 80;
    private static final double[] WINDOW = kaiser10();

    private final SoundMediaGeneration.Encoder encoder;
    private final int inputRate;
    private final float[] history;
    private final float[][] filters;
    private final int phases;
    private final boolean direct;
    private long position;
    private long received;
    private long produced;
    private int index;
    private int fraction;

    AudioResampler(int inputRate, SoundMediaGeneration.Encoder encoder) {
        this.encoder = encoder;
        this.inputRate = inputRate;
        int taps = BASE_TAPS;
        int resolution = 16;
        double cutoff = 0.940;
        if (inputRate > RATE) {
            cutoff = 0.922 * RATE / inputRate;
            taps = (int) (((long) BASE_TAPS * inputRate / RATE + 7) & ~7L);
            for (int ratio = 2; ratio <= 16 && inputRate > ratio * RATE; ratio *= 2) resolution /= 2;
        }
        int denominator = RATE / gcd(inputRate, RATE);
        direct = denominator <= resolution;
        phases = direct ? denominator : resolution;
        history = new float[taps];
        position = taps / 2;
        filters = new float[direct ? phases : phases + 3][taps];
        for (int i = 0; i < filters.length; i++) {
            double phase = (double) (direct ? i : i - 1) / phases;
            for (int tap = 0; tap < taps; tap++) {
                double offset = tap - taps / 2 + 1 - phase;
                double x = Math.PI * cutoff * offset;
                double sinc = x == 0 ? 1 : Math.sin(x) / x;
                filters[i][tap] = (float) (cutoff * sinc * window(2 * Math.abs(offset) / taps));
            }
        }
    }

    void accept(float sample) throws IOException {
        push(sample, Long.MAX_VALUE);
    }

    void finish() throws IOException {
        long frames = frameCount(received, inputRate);
        if (frames == 0 || produced > frames) throw new IOException("Invalid resampled audio timeline");
        while (produced < frames) push(0f, frames);
    }

    static long frameCount(long frames, int rate) {
        return Math.addExact(Math.multiplyExact(frames / rate, RATE), (frames % rate * RATE + rate / 2L) / rate);
    }

    private void push(float sample, long limit) throws IOException {
        history[index++] = sample;
        if (index == history.length) index = 0;
        received++;
        while (position < received && produced < limit) {
            int scaled = fraction * phases;
            int base = scaled / RATE;
            float output;
            if (direct) {
                output = dot(filters[base]);
            } else {
                double part = (double) (scaled % RATE) / RATE;
                output = interpolate(base, part);
                // Java 8 HotSpot can choose a different NaN sign when the four sums are interleaved.
                // Preserve the original scalar evaluation for non-finite PCM, including overflow.
                if (!Float.isFinite(output)) {
                    output = (float) cubic(
                        dot(filters[base]),
                        dot(filters[base + 1]),
                        dot(filters[base + 2]),
                        dot(filters[base + 3]),
                        part);
                }
            }
            encoder.accept(output);
            produced++;
            long total = (long) fraction + inputRate;
            position += total / RATE;
            fraction = (int) (total % RATE);
        }
    }

    private float dot(float[] filter) {
        int cursor = index;
        float sum = 0;
        for (float coefficient : filter) {
            sum += history[cursor++] * coefficient;
            if (cursor == history.length) cursor = 0;
        }
        return sum;
    }

    // codec/audio.cc:956-968,1000-1022,1040-1067. The 1.7 Java implementation shares one
    // traversal of the PCM window across the four phases. Split at the ring boundary to keep
    // each float accumulation in tap order and widen only the completed sums for interpolation.
    private float interpolate(int base, double part) {
        float[] first = filters[base];
        float[] second = filters[base + 1];
        float[] third = filters[base + 2];
        float[] fourth = filters[base + 3];
        float a = 0, b = 0, c = 0, d = 0;
        int split = history.length - index;
        for (int i = 0; i < split; i++) {
            float sample = history[index + i];
            a += sample * first[i];
            b += sample * second[i];
            c += sample * third[i];
            d += sample * fourth[i];
        }
        for (int i = split; i < first.length; i++) {
            float sample = history[i - split];
            a += sample * first[i];
            b += sample * second[i];
            c += sample * third[i];
            d += sample * fourth[i];
        }
        return (float) cubic(a, b, c, d, part);
    }

    private static int gcd(int a, int b) {
        while (b != 0) {
            int next = a % b;
            a = b;
            b = next;
        }
        return a;
    }

    // Cubic Lagrange interpolation through points at -1, 0, 1 and 2.
    private static double cubic(double a, double b, double c, double d, double x) {
        return b
            + (x / 6) * ((-2 * a - 3 * b + 6 * c - d) + x * (3 * a - 6 * b + 3 * c + x * (-a + 3 * b - 3 * c + d)));
    }

    private static double window(double distance) {
        if (distance > 1) return 0;
        double scaled = distance * 32;
        int i = (int) scaled;
        return cubic(WINDOW[i], WINDOW[i + 1], WINDOW[i + 2], WINDOW[i + 3], scaled - i);
    }

    private static double[] kaiser10() {
        double[] table = new double[36];
        double base = bessel(10);
        for (int i = -1; i <= 32; i++) {
            double x = i / 32.0;
            table[i + 1] = bessel(10 * Math.sqrt(1 - x * x)) / base;
        }
        return table;
    }

    private static double bessel(double x) {
        double sum = 1;
        double term = 1;
        for (int k = 1; term > Math.ulp(sum); k++) {
            term *= x * x / (4.0 * k * k);
            sum += term;
        }
        return sum;
    }
}
