package com.fox.ysmu.nativebridge;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

import com.fox.ysmu.Config;
import com.fox.ysmu.ysmu;

/**
 * Rust PNG codec (module {@code image}).
 *
 * <p>
 * Replaces the {@code javax.imageio.ImageIO} PNG decode that every model texture upload pays
 * ({@code client/texture/OuterFileTexture}, {@code ClientModelManager} on the loader thread) and the PNG
 * re-encode of {@code model/resource/ModelImageConverter}. The reference is upstream's
 * {@code natives/image/Image.java} plus {@code modules/codec/src/codec/image/png.cc}.
 *
 * <p>
 * The decoder does the whole normalisation the Java call sites used to get from {@code ImageIO.read} plus their
 * {@code TYPE_INT_ARGB} conversion: every colour type and bit depth ImageIO reads is expanded to unmultiplied
 * 8-bit ARGB, including palettes, grayscale with and without alpha, colour-key ({@code tRNS}) transparency, 16-bit
 * samples and Adam7 interlacing. PNG {@code gAMA}/{@code iCCP} chunks are ignored exactly as they were before.
 * The pixels were verified equal to the Java path on every built-in texture and on synthetic images of every
 * colour type/bit depth (see {@code rust/ysmu_native/src/image/mod.rs}).
 *
 * <p>
 * Only PNG is fully ported in this milestone, plus WebP when the shipped texture is VP8L lossless: those are
 * normalised to PNG here without going through a {@code BufferedImage}. Lossy and animated WebP keep the vendored
 * Java decoder ({@code rip/ysm/imagestream/**}), as do BMP/JPEG/AVIF: they are rare in shipped packs and the
 * vendored decoders are the upstream-shaped answer for those formats.
 */
public final class NativeImages {

    private static final String MODULE = "image";
    private static volatile boolean pngProbeUnavailable;
    private static volatile boolean webpUnavailable;
    /**
     * Offline seam for the additive WebP entry. {@code null} in production, so {@link #encodeWebpAsPng} calls the JNI
     * symbol exactly as before; the fixture installs a throwing encoder to reproduce an older ABI-compatible DLL
     * that lacks the symbol and asserts the fallback/latch/module-stays-usable contract without carrying a DLL.
     */
    private static volatile WebpEncoder webpEncoderForTest;

    private NativeImages() {}

    /** Package-private seam for the old-DLL fallback fixture; {@code null} restores the JNI symbol and the latch. */
    interface WebpEncoder {

        byte[] encode(byte[] source, int level);
    }

    static void installWebpEncoderForTest(WebpEncoder encoder) {
        webpEncoderForTest = encoder;
        // A previous real miss (or an earlier fixture run) may have latched the fallback; the seam test starts from
        // "symbol present" so the first call deterministically reaches the override.
        webpUnavailable = false;
    }

    /** Diagnostics only: whether the optional WebP entry was found missing and the Java decoder took over. */
    static boolean webpUnavailableForTest() {
        return webpUnavailable;
    }

    /**
     * Decodes a PNG into {@code [width, height, argb...]}, row-major {@code 0xAARRGGBB}.
     *
     * @return the decoded image, or {@code null} when the native module cannot handle this input (the
     *         caller then keeps its ImageIO path, which reports malformed textures itself)
     */
    public static int[] decodePng(byte[] source) {
        if (source == null || source.length == 0 || !NativeLoader.moduleUsable(MODULE)) {
            return null;
        }
        try {
            return decodePngNative(source);
        } catch (Throwable failure) {
            NativeLoader.onModuleFailure(MODULE, failure);
            return null;
        }
    }

    /**
     * Probes the PNG container without decoding pixels. The result packs width in the high 32 bits and height in the
     * low 32 bits; {@code -1} means the declared dimensions violate the legacy image bounds, while {@code 0} means
     * the probe is unavailable or the PNG is outside its deliberately narrow fast path and the caller should retain
     * its Java decoder.
     *
     * <p>
     * This follows upstream {@code PngDecoder::Probe}: model admission reads image metadata, and the texture owner
     * later performs the actual decode when it publishes the image.
     */
    public static long probePngDimensions(byte[] source) {
        if (source == null || source.length == 0 || pngProbeUnavailable || !NativeLoader.moduleUsable(MODULE)) {
            return 0;
        }
        try {
            return probePngNative(source);
        } catch (UnsatisfiedLinkError missingOptionalProbe) {
            // An older ABI-compatible DLL may lack this additive entry. Keep its existing decode/encode calls usable.
            pngProbeUnavailable = true;
            return 0;
        } catch (Throwable failure) {
            NativeLoader.onModuleFailure(MODULE, failure);
            return 0;
        }
    }

    /**
     * Encodes ARGB pixels as an RGBA8 PNG.
     *
     * @param level deflate effort, 0..=9. The {@code png} crate exposes three compressor configurations rather than
     *              numeric levels, so the native side buckets it (0..=2 fastest, 3..=7 default, 8..=9 best); every
     *              bucket is lossless. The pixels also survive a decode exactly, alpha unmultiplied.
     * @return the PNG bytes, or {@code null} when the native module cannot handle this input
     */
    public static byte[] encodePng(int width, int height, int[] argb, int level) {
        if (width <= 0 || height <= 0
            || argb == null
            || argb.length < width * height
            || !NativeLoader.moduleUsable(MODULE)) {
            return null;
        }
        try {
            return encodePngNative(width, height, argb, Math.max(0, Math.min(9, level)));
        } catch (Throwable failure) {
            NativeLoader.onModuleFailure(MODULE, failure);
            return null;
        }
    }

    /** Diagnostics only: whether the additive PNG probe entry is missing from the loaded DLL (stale extraction). */
    public static boolean probeUnavailable() {
        return pngProbeUnavailable;
    }

    /**
     * Normalises a lossless (VP8L) WebP texture to PNG without materialising a {@code BufferedImage}: the native
     * decoder hands its pixels straight to the PNG encoder.
     *
     * <p>
     * Only non-animated lossless input is handled; lossy (VP8 or VP8X carrying VP8/ALPH) and animated files return
     * {@code null} so the caller keeps the Java {@code WebpDecoder}. The output is RGBA8 as soon as any decoded pixel
     * is not fully opaque, and RGB8 only when every decoded alpha sample is 255. The VP8L {@code alpha_is_used} hint
     * is advisory (RFC 9649 §3.4) and never decides the colour type, so decoding the PNG gives back the decoder's
     * pixels exactly, with unmultiplied alpha.
     *
     * @param level deflate effort, 0..=9, bucketed on the native side exactly like
     *              {@link #encodePng(int, int, int[], int)}
     * @return the PNG bytes, or {@code null} when the native module cannot handle this input or a DLL predating this
     *         additive entry is loaded
     */
    public static byte[] encodeWebpAsPng(byte[] source, int level) {
        if (source == null || source.length == 0 || webpUnavailable || !NativeLoader.moduleUsable(MODULE)) {
            return null;
        }
        try {
            WebpEncoder override = webpEncoderForTest;
            if (override != null) {
                return override.encode(source, Math.max(0, Math.min(9, level)));
            }
            return encodeWebpAsPngNative(source, Math.max(0, Math.min(9, level)));
        } catch (UnsatisfiedLinkError missingOptionalEntry) {
            // An older ABI-compatible DLL may lack this additive symbol. Keep its PNG entries (and the module) usable
            // and let every WebP texture keep the Java decoder, exactly like the additive probe entry above.
            webpUnavailable = true;
            return null;
        } catch (Throwable failure) {
            NativeLoader.onModuleFailure(MODULE, failure);
            return null;
        }
    }

    /**
     * Compact PNG container shape for diagnostics. It walks chunk headers and CRCs only; it does not inflate IDAT or
     * decode pixels, and it never changes what {@link #probePngDimensions(byte[])} or {@link #decodePng(byte[])} do.
     */
    public static String describePng(byte[] source) {
        if (source == null || source.length < 8
            || (source[0] & 0xFF) != 0x89
            || source[1] != 'P'
            || source[2] != 'N'
            || source[3] != 'G') {
            return "sig=bad";
        }
        Map<String, Integer> kinds = new LinkedHashMap<>();
        int offset = 8;
        int idat = 0;
        int chunks = 0;
        boolean apng = false;
        boolean unknownCritical = false;
        boolean crcBad = false;
        boolean truncated = false;
        boolean iend = false;
        CRC32 crc = new CRC32();
        for (; chunks < 256; chunks++) {
            if (offset + 12 > source.length) {
                truncated = true;
                break;
            }
            int length = bigEndian32(source, offset);
            if (length < 0 || length > source.length - offset - 12) {
                truncated = true;
                break;
            }
            String kind = new String(source, offset + 4, 4, StandardCharsets.ISO_8859_1);
            if ("IDAT".equals(kind)) {
                idat++;
            } else {
                kinds.merge(kind, 1, Integer::sum);
            }
            if ("acTL".equals(kind) || "fcTL".equals(kind) || "fdAT".equals(kind)) {
                apng = true;
            }
            char first = kind.charAt(0);
            if (Character.isUpperCase(first) && !"IHDR".equals(kind)
                && !"PLTE".equals(kind)
                && !"IDAT".equals(kind)
                && !"IEND".equals(kind)) {
                unknownCritical = true;
            }
            crc.reset();
            crc.update(source, offset + 4, 4 + length);
            if (crc.getValue() != (bigEndian32(source, offset + 8 + length) & 0xFFFF_FFFFL)) {
                crcBad = true;
            }
            offset += 12 + length;
            if ("IEND".equals(kind)) {
                iend = true;
                break;
            }
        }
        StringBuilder shape = new StringBuilder("chunks=");
        for (Map.Entry<String, Integer> entry : kinds.entrySet()) {
            if (shape.length() > 7) {
                shape.append('/');
            }
            shape.append(entry.getKey());
            if (entry.getValue() > 1) {
                shape.append('x')
                    .append(entry.getValue());
            }
        }
        if (idat > 0) {
            if (shape.length() > 7) {
                shape.append('/');
            }
            shape.append("IDATx")
                .append(idat);
        }
        return shape.append(" apng=")
            .append(apng ? "yes" : "no")
            .append(" critical=")
            .append(unknownCritical ? "unknown" : "ok")
            .append(" crc=")
            .append(crcBad ? "bad" : "ok")
            .append(" truncated=")
            .append(truncated ? "yes" : "no")
            .append(" iend=")
            .append(iend ? "yes" : "no")
            .append(" trailing=")
            .append(iend ? source.length - offset : -1)
            .append(" more=")
            .append(chunks >= 256)
            .toString();
    }

    private static int bigEndian32(byte[] source, int offset) {
        return ((source[offset] & 0xFF) << 24) | ((source[offset + 1] & 0xFF) << 16)
            | ((source[offset + 2] & 0xFF) << 8)
            | (source[offset + 3] & 0xFF);
    }

    /** Diagnostics only: RIFF/WebP container shape (lossless/lossy, alpha, animation, chunk names). */
    public static String describeWebp(byte[] source) {
        if (source == null || source.length < 12
            || source[0] != 'R'
            || source[1] != 'I'
            || source[2] != 'F'
            || source[3] != 'F'
            || source[8] != 'W'
            || source[9] != 'E'
            || source[10] != 'B'
            || source[11] != 'P') {
            return "sig=bad";
        }
        int declared = littleEndian32(source, 4);
        int end = Math.max(12, Math.min(source.length, declared + 8));
        Map<String, Integer> kinds = new LinkedHashMap<>();
        int offset = 12;
        boolean alpha = false;
        boolean animated = false;
        boolean truncated = false;
        String mode = "-";
        for (int chunks = 0; chunks < 256 && offset + 8 <= end; chunks++) {
            String kind = new String(source, offset, 4, StandardCharsets.ISO_8859_1);
            int size = littleEndian32(source, offset + 4);
            if (size < 0 || size > end - offset - 8) {
                truncated = true;
                break;
            }
            kinds.merge(kind, 1, Integer::sum);
            if ("VP8X".equals(kind) && size >= 1) {
                int flags = source[offset + 8] & 0xFF;
                alpha = alpha || (flags & 0x10) != 0;
                animated = animated || (flags & 0x02) != 0;
            } else if ("ALPH".equals(kind)) {
                alpha = true;
            } else if ("ANIM".equals(kind) || "ANMF".equals(kind)) {
                animated = true;
            } else if ("VP8L".equals(kind)) {
                mode = "lossless";
            } else if ("VP8 ".equals(kind)) {
                mode = "lossy";
            }
            offset += 8 + size + (size & 1);
        }
        StringBuilder shape = new StringBuilder("webp=");
        shape.append(mode)
            .append(" alpha=")
            .append(alpha ? "yes" : "no")
            .append(" animated=")
            .append(animated ? "yes" : "no")
            .append(" truncated=")
            .append(truncated ? "yes" : "no")
            .append(" chunks=");
        for (Map.Entry<String, Integer> entry : kinds.entrySet()) {
            if (shape.charAt(shape.length() - 1) != '=') {
                shape.append('/');
            }
            shape.append(entry.getKey());
            if (entry.getValue() > 1) {
                shape.append('x')
                    .append(entry.getValue());
            }
        }
        return shape.toString();
    }

    private static int littleEndian32(byte[] source, int offset) {
        return (source[offset] & 0xFF) | ((source[offset + 1] & 0xFF) << 8)
            | ((source[offset + 2] & 0xFF) << 16)
            | ((source[offset + 3] & 0xFF) << 24);
    }

    /**
     * Low-noise diagnostics around one {@code NativeModel.validateImages} call.
     * <p>
     * The session is thread-local, collects at most {@link #MAX_SAMPLES} images, and logs one line per binary decode
     * only when a non-PNG texture, a probe miss, a native-decode failure or an image failure appears. With
     * {@code -Dysmu.perf.imageProbe=true}, {@code YSMU_PERF_IMAGE_PROBE=1} or {@code Config.DEBUG_MODEL_LOAD}, every
     * image is listed. The snapshot is read-only and is used by the client lifecycle fixture.
     */
    public static final class ImageDiagnostics {

        private static final int MAX_SAMPLES = 16;
        private static final String DETAIL_PROPERTY = "ysmu.perf.imageProbe";
        private static final String DETAIL_ENV = "YSMU_PERF_IMAGE_PROBE";
        private static final AtomicReference<Snapshot> LAST = new AtomicReference<>();
        private static final ThreadLocal<Session> CURRENT = new ThreadLocal<>();

        private ImageDiagnostics() {}

        private static boolean detailEnabled() {
            return Boolean.getBoolean(DETAIL_PROPERTY) || "1".equals(System.getenv(DETAIL_ENV))
                || Config.DEBUG_MODEL_LOAD;
        }

        public static void begin(String model) {
            end();
            CURRENT.set(new Session(model));
        }

        public static void beginImage(String label, byte[] data, int encoding, int width, int height) {
            Session session = CURRENT.get();
            if (session != null) {
                session.beginImage(label, data, encoding, width, height);
            }
        }

        public static void noteProbe(long probe) {
            Sample sample = current();
            if (sample != null) {
                sample.probe = probe;
            }
        }

        public static void noteNativeDecode(boolean succeeded) {
            Sample sample = current();
            if (sample != null) {
                sample.nativeDecodeAttempted = true;
                sample.nativeDecodeSucceeded = succeeded;
            }
        }

        public static void noteJavaFallback() {
            Sample sample = current();
            if (sample != null) {
                sample.javaFallback = true;
            }
        }

        public static void noteConverted(byte[] png) {
            Sample sample = current();
            if (sample != null) {
                sample.convertedBytes = png == null ? 0 : png.length;
            }
        }

        public static void noteFailure(Throwable failure) {
            Sample sample = current();
            if (sample != null) {
                sample.failure = failure.getClass()
                    .getSimpleName();
            }
        }

        public static void endImage() {
            Session session = CURRENT.get();
            if (session != null) {
                session.endImage();
            }
        }

        public static void end() {
            Session session = CURRENT.get();
            CURRENT.remove();
            if (session == null) {
                return;
            }
            session.endImage();
            Snapshot snapshot = session.snapshot();
            LAST.set(snapshot);
            if (snapshot.interesting || detailEnabled()) {
                ysmu.LOG.info(snapshot.line(detailEnabled()));
            }
        }

        public static Snapshot lastProfileForTest() {
            return LAST.get();
        }

        /** Diagnostic-only image count/format/timing snapshot; all times are nanoseconds. */
        public static final class Snapshot {

            public final String model;
            public final int images;
            public final int png;
            public final int webp;
            public final int jpeg;
            public final int avif;
            public final int rgba;
            public final int other;
            public final int probeHits;
            public final int probeMisses;
            public final int probeRejected;
            public final int nativeDecodes;
            public final int nativeDecodeFailures;
            public final int javaFallbacks;
            public final int failures;
            public final long totalNanos;
            public final boolean interesting;
            public final List<Sample> samples;

            private Snapshot(String model, int png, int webp, int jpeg, int avif, int rgba, int other, int probeHits,
                int probeMisses, int probeRejected, int nativeDecodes, int nativeDecodeFailures, int javaFallbacks,
                int failures, long totalNanos, boolean interesting, List<Sample> samples) {
                this.model = model;
                this.images = png + webp + jpeg + avif + rgba + other;
                this.png = png;
                this.webp = webp;
                this.jpeg = jpeg;
                this.avif = avif;
                this.rgba = rgba;
                this.other = other;
                this.probeHits = probeHits;
                this.probeMisses = probeMisses;
                this.probeRejected = probeRejected;
                this.nativeDecodes = nativeDecodes;
                this.nativeDecodeFailures = nativeDecodeFailures;
                this.javaFallbacks = javaFallbacks;
                this.failures = failures;
                this.totalNanos = totalNanos;
                this.interesting = interesting;
                this.samples = samples;
            }

            private String line(boolean detail) {
                Sample largest = null;
                for (Sample sample : samples) {
                    if (largest == null || sample.durationNanos > largest.durationNanos) {
                        largest = sample;
                    }
                }
                StringBuilder line = new StringBuilder(256);
                line.append("[YSMU-PERF] native image probe model=")
                    .append(model)
                    .append(" native=")
                    .append(NativeLoader.moduleUsable(MODULE) ? "yes" : "no")
                    .append(" probeUnavailable=")
                    .append(pngProbeUnavailable ? "yes" : "no")
                    .append(" images=")
                    .append(images)
                    .append(" png=")
                    .append(png)
                    .append(" webp=")
                    .append(webp)
                    .append(" jpeg=")
                    .append(jpeg)
                    .append(" avif=")
                    .append(avif)
                    .append(" rgba=")
                    .append(rgba)
                    .append(" other=")
                    .append(other)
                    .append(" probe=hits:")
                    .append(probeHits)
                    .append(" misses:")
                    .append(probeMisses)
                    .append(" rejected:")
                    .append(probeRejected)
                    .append(" nativeDecode=ok:")
                    .append(nativeDecodes)
                    .append(" fail:")
                    .append(nativeDecodeFailures)
                    .append(" fallback:")
                    .append(javaFallbacks)
                    .append(" failures:")
                    .append(failures)
                    .append(" totalMs=")
                    .append(ms(totalNanos));
                if (largest != null) {
                    line.append(" largest=")
                        .append(largest.label)
                        .append(" fmt=")
                        .append(formatName(largest.encoding))
                        .append(' ')
                        .append(largest.width)
                        .append('x')
                        .append(largest.height)
                        .append(" bytes=")
                        .append(largest.bytes)
                        .append(" timeMs=")
                        .append(ms(largest.durationNanos))
                        .append(" probe=")
                        .append(probeText(largest.probe, largest.encoding))
                        .append(" nativeDecode=")
                        .append(nativeDecodeText(largest))
                        .append(' ')
                        .append(chunkText(largest));
                }
                if (detail || samples.size() <= 4) {
                    line.append(" samples=[");
                    for (int i = 0; i < samples.size(); i++) {
                        Sample sample = samples.get(i);
                        if (i > 0) {
                            line.append("; ");
                        }
                        line.append(sample.label)
                            .append(" fmt=")
                            .append(formatName(sample.encoding))
                            .append(' ')
                            .append(sample.width)
                            .append('x')
                            .append(sample.height)
                            .append(" bytes=")
                            .append(sample.bytes)
                            .append(" probe=")
                            .append(probeText(sample.probe, sample.encoding))
                            .append(" nativeDecode=")
                            .append(nativeDecodeText(sample))
                            .append(" timeMs=")
                            .append(ms(sample.durationNanos))
                            .append(" converted=")
                            .append(sample.convertedBytes)
                            .append(' ')
                            .append(chunkText(sample));
                        if (sample.failure != null) {
                            line.append(" failure=")
                                .append(sample.failure);
                        }
                    }
                    line.append(']');
                }
                return line.toString();
            }
        }

        /** One image's diagnostic record; the data reference is cleared when the session ends. */
        public static final class Sample {

            public final String label;
            public byte[] data;
            public final int encoding;
            public final int width;
            public final int height;
            public final int bytes;
            public long probe = Long.MIN_VALUE;
            public boolean nativeDecodeAttempted;
            public boolean nativeDecodeSucceeded;
            public boolean javaFallback;
            public int convertedBytes;
            public long durationNanos;
            public String failure;
            /** Chunk summary computed before {@link #data} is released; {@code null} when not requested. */
            public String shape;

            /** Shape summary that remains available after the session has released the image bytes. */
            public String describeShape() {
                return shape != null ? shape : chunkText(this);
            }

            private Sample(String label, byte[] data, int encoding, int width, int height) {
                this.label = label;
                this.data = data;
                this.encoding = encoding;
                this.width = width;
                this.height = height;
                this.bytes = data == null ? 0 : data.length;
            }
        }

        private static final class Session {

            private final String model;
            private final List<Sample> samples = new ArrayList<>(MAX_SAMPLES);
            private Sample current;
            private int imageCount;
            private long startedAt;
            private int png;
            private int webp;
            private int jpeg;
            private int avif;
            private int rgba;
            private int other;
            private int probeHits;
            private int probeMisses;
            private int probeRejected;
            private int nativeDecodes;
            private int nativeDecodeFailures;
            private int javaFallbacks;
            private int failures;
            private long totalNanos;

            private Session(String model) {
                this.model = model;
            }

            private void beginImage(String label, byte[] data, int encoding, int width, int height) {
                endImage();
                current = new Sample(label, data, encoding, width, height);
                startedAt = System.nanoTime();
            }

            private void endImage() {
                if (current == null) {
                    return;
                }
                current.durationNanos = System.nanoTime() - startedAt;
                totalNanos += current.durationNanos;
                imageCount++;
                if (samples.size() < MAX_SAMPLES) {
                    samples.add(current);
                }
                switch (current.encoding) {
                    case 2:
                        png++;
                        break;
                    case 3:
                        jpeg++;
                        break;
                    case 4:
                        webp++;
                        break;
                    case 5:
                        avif++;
                        break;
                    case 1:
                        rgba++;
                        break;
                    default:
                        other++;
                        break;
                }
                if (current.encoding == 2) {
                    if (current.probe > 0) {
                        probeHits++;
                    } else if (current.probe == 0) {
                        probeMisses++;
                    } else if (current.probe < 0) {
                        probeRejected++;
                    }
                }
                if (current.nativeDecodeAttempted) {
                    if (current.nativeDecodeSucceeded) {
                        nativeDecodes++;
                    } else {
                        nativeDecodeFailures++;
                    }
                }
                if (current.javaFallback) {
                    javaFallbacks++;
                }
                if (current.failure != null) {
                    failures++;
                }
                if (detailEnabled() || current.encoding != 2 || current.failure != null) {
                    current.shape = chunkText(current);
                }
                // LAST is process-wide: keep only counters and the compact shape, never the image payload.
                current.data = null;
                current = null;
            }

            private Snapshot snapshot() {
                // Non-PNG is normal in shipped packs; log it only when the caller asked for image details. Failures,
                // probe misses/rejections and fallbacks stay loud because they change either admission or cost.
                boolean interesting = probeMisses > 0 || probeRejected > 0
                    || nativeDecodeFailures > 0
                    || javaFallbacks > 0
                    || failures > 0;
                return new Snapshot(
                    model,
                    png,
                    webp,
                    jpeg,
                    avif,
                    rgba,
                    other,
                    probeHits,
                    probeMisses,
                    probeRejected,
                    nativeDecodes,
                    nativeDecodeFailures,
                    javaFallbacks,
                    failures,
                    totalNanos,
                    interesting,
                    Collections.unmodifiableList(new ArrayList<>(samples)));
            }
        }

        private static Sample current() {
            Session session = CURRENT.get();
            return session == null ? null : session.current;
        }

        private static String formatName(int encoding) {
            switch (encoding) {
                case 1:
                    return "rgba";
                case 2:
                    return "png";
                case 3:
                    return "jpeg";
                case 4:
                    return "webp";
                case 5:
                    return "avif";
                default:
                    return "fmt" + encoding;
            }
        }

        private static String probeText(long probe, int encoding) {
            if (encoding != 2) {
                return "n/a";
            }
            if (probe > 0) {
                return "hit";
            }
            if (probe < 0) {
                return "-1";
            }
            if (probe == 0) {
                return "0";
            }
            return "?";
        }

        private static String nativeDecodeText(Sample sample) {
            if (sample.encoding != 2) {
                return "-";
            }
            if (!sample.nativeDecodeAttempted) {
                return "not-needed";
            }
            return sample.nativeDecodeSucceeded ? "ok" : "fail";
        }

        private static String chunkText(Sample sample) {
            if (sample.data == null) {
                return sample.shape != null ? sample.shape : "-";
            }
            if (sample.encoding == 2) {
                return describePng(sample.data);
            }
            if (sample.encoding == 4) {
                return describeWebp(sample.data);
            }
            return "-";
        }

        private static String ms(long nanos) {
            return String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0d);
        }
    }

    /** Native PNG decoder: {@code [width, height, argb...]} for a decodable PNG, {@code null} otherwise. */
    private static native int[] decodePngNative(byte[] source);

    /** Native PNG metadata/container probe; -1 is an impossible legacy dimension and 0 requests Java fallback. */
    private static native long probePngNative(byte[] source);

    /** Native PNG encoder: RGBA8 PNG bytes for {@code width*height} ARGB pixels, {@code null} on failure. */
    private static native byte[] encodePngNative(int width, int height, int[] argb, int level);

    /** Native WebP (VP8L lossless) to PNG normalisation; {@code null} for lossy/animated/invalid input. */
    private static native byte[] encodeWebpAsPngNative(byte[] source, int level);
}
