package com.fox.ysmu.nativebridge;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Random;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.storage.ModelHashing;

import rip.ysm.algorithms.YsmZstd;

/**
 * Upstream ModelHashing.java:17-27, BufferHash.java:12-25 and natives/Blake3.java:31-39,61-85.
 * The port also supports ABI 3 libraries predating all three optional entries (--legacy) and those with
 * only the first hash entry (--previous-segments). Verify actual JNI resolution in an isolated process.
 */
public final class NativeBlake3Check {

    private static int passed;

    private enum Library {
        CURRENT("current", true, true, true),
        LEGACY("legacy", false, false, false),
        PREVIOUS_SEGMENTS("previous-segments", true, false, false);

        final String label;
        final boolean single;
        final boolean segments;
        final boolean range;

        Library(String label, boolean single, boolean segments, boolean range) {
            this.label = label;
            this.single = single;
            this.segments = segments;
            this.range = range;
        }
    }

    private NativeBlake3Check() {}

    public static void main(String[] args) throws Exception {
        var host = NativePlatform.current();
        if (host == null || host.androidRoot() != null) throw new IllegalStateException("Desktop host required");
        String library = host.library("ysmu_native");
        String resource = "assets/ysmu/native/" + host.tag() + "/" + library;
        if (args.length >= 2 && args[0].equals("--worker")) {
            Library expected = Library.valueOf(args[1]);
            if (args.length != (expected == Library.CURRENT ? 2 : 3))
                throw new IllegalArgumentException("Invalid fixture for " + expected.label);
            if (!Files.isSameFile(Path.of("runtime.jar"), Path.of(System.getProperty("java.class.path"))))
                throw new IllegalArgumentException("Expected an isolated runtime");
            verify(resource, library, expected, args.length == 3 ? Path.of(args[2]) : null);
        } else if (args.length == 0) {
            isolated(resource, Library.CURRENT, null);
        } else if (args.length == 2 && Path.of(args[1]).isAbsolute()) {
            Library expected = switch (args[0]) {
                case "--legacy" -> Library.LEGACY;
                case "--previous-segments" -> Library.PREVIOUS_SEGMENTS;
                default -> throw new IllegalArgumentException("Unknown fixture mode " + args[0]);
            };
            isolated(resource, expected, Path.of(args[1]).toRealPath());
        } else {
            throw new IllegalArgumentException("Expected no arguments or --legacy/--previous-segments <absolute path>");
        }
    }

    // As in GlobalCacheCheck, forward Gradle's complete classpath via a manifest on Windows. The fixture
    // resource in the launcher jar takes precedence over processResources without changing the project's DLL.
    private static void isolated(String resource, Library expected, Path fixture) throws Exception {
        Path base = Files.createTempDirectory("ysmu-blake3-").toRealPath();
        try {
            var paths = new StringJoiner(" ");
            for (String entry : System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator))) {
                paths.add(Path.of(entry).toAbsolutePath().toUri().toASCIIString());
            }
            var manifest = new Manifest();
            var attributes = manifest.getMainAttributes();
            attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
            attributes.put(Attributes.Name.MAIN_CLASS, NativeBlake3Check.class.getName());
            attributes.put(Attributes.Name.CLASS_PATH, paths.toString());
            try (var jar = new JarOutputStream(Files.newOutputStream(base.resolve("runtime.jar")), manifest)) {
                if (fixture != null) {
                    jar.putNextEntry(new JarEntry(resource));
                    Files.copy(fixture, jar);
                    jar.closeEntry();
                }
            }
            String executable = File.separatorChar == '\\' ? "java.exe" : "java";
            Path java = Path.of(System.getProperty("java.home"), "bin", executable);
            var command = new ProcessBuilder(java.toString(), "-Xmx384m", "-jar", "runtime.jar", "--worker",
                expected.name()).directory(base.toFile())
                    .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                    .redirectError(ProcessBuilder.Redirect.INHERIT);
            if (fixture != null) command.command().add(fixture.toString());
            command.environment().put("YSM_HOME", base.resolve("home").toString());
            Process worker = command.start();
            try {
                if (!worker.waitFor(120, TimeUnit.SECONDS)) throw new AssertionError("BLAKE3 worker timed out");
                if (worker.exitValue() != 0)
                    throw new AssertionError("BLAKE3 worker exited with " + worker.exitValue());
            } finally {
                if (worker.isAlive()) worker.destroyForcibly().waitFor();
            }
        } finally {
            try (var paths = Files.walk(base)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private static void verify(String resource, String library, Library expected, Path fixture) throws Exception {
        Config.ENABLE_RUST_NATIVE = true;
        NativeLoader.ensureLoaded();
        check(NativeLoader.isAvailable() && NativeLoader.ABI_VERSION == 3, NativeLoader.status());
        byte[] loaded;
        try (var paths = Files.walk(Path.of("config/ysmu/native"))) {
            var matches = paths.filter(path -> path.getFileName().toString().equals(library)).toList();
            check(matches.size() == 1, "one extracted host library");
            loaded = Files.readAllBytes(matches.get(0));
        }
        try (var input = NativeLoader.class.getResourceAsStream("/" + resource)) {
            check(input != null && Arrays.equals(input.readAllBytes(), loaded), "extraction matches classpath bytes");
        }
        if (fixture != null)
            check(Arrays.equals(Files.readAllBytes(fixture), loaded), "extraction matches requested library");

        byte[] data = new byte[2 * 65536 + 37];
        new Random(2093).nextBytes(data);
        byte[] original = data.clone();
        verifyCodec(data);
        // Other platforms may still distribute older ABI 3 artifacts. Explicit fixtures and the current
        // Windows x64 prebuilt must match the requested capabilities even if JNI returns null.
        if (fixture == null && !"windows-x86_64".equals(NativePlatform.current().tag())) {
            if (NativeBlake3.computeHash(data, 0, data.length, false) == null) expected = Library.LEGACY;
            else if (NativeBlake3.computeHashSegments(new byte[][] { data }) == null)
                expected = Library.PREVIOUS_SEGMENTS;
        }
        verifyHashes(data, expected.single);
        verifySegments(data, expected.segments);
        if (!expected.single) {
            requireMissingExport(NativeBlake3.class.getDeclaredMethod(
                "hashNative", byte[].class, int.class, int.class, Thread.class), data, 0, data.length, null);
        }
        if (!expected.segments) {
            requireMissingExport(NativeBlake3.class.getDeclaredMethod("hashSegmentsNative", byte[][].class),
                (Object) new byte[][] { data });
        }
        verifyRange(data, expected.range);
        byte[] repetitive = data.clone();
        Arrays.fill(repetitive, 17, repetitive.length - 3, (byte) 0x5a);
        verifyRange(repetitive, expected.range);
        if (!expected.range) {
            requireMissingExport(NativeCodecs.class.getDeclaredMethod(
                "zstdCompressRangeNative", byte[].class, int.class, int.class, int.class), data, 17, 4097, 3);
        }
        verifyCodec(data);
        // A missing second export must leave the already active single-array path usable.
        verifyHashes(data, expected.single);
        try {
            Config.ENABLE_RUST_NATIVE = false;
            verifyHashes(data, false);
            verifySegments(data, false);
            verifyRange(data, false);
        } finally {
            Config.ENABLE_RUST_NATIVE = true;
        }
        verifySegments(data, expected.segments);
        verifyHashes(data, expected.single);
        verifyRange(data, expected.range);
        check(Arrays.equals(original, data), "hashing and compression preserve source bytes");
        verifyCodec(data);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(loaded));
        System.out.println("NATIVE_BLAKE3_RESULT mode=" + expected.label + " pass=" + passed
            + " fail=0 librarySha256=" + digest + " single=" + expected.single + " segments=" + expected.segments
            + " range=" + expected.range);
    }

    private static void verifyHashes(byte[] data, boolean accelerated) {
        for (int length : new int[] { 0, 1, 4095, 4096, 4097, 65535, 65536, 65537, data.length - 17 }) {
            int offset = length == 0 ? data.length : 17;
            byte[] slice = Arrays.copyOfRange(data, offset, offset + length);
            byte[] expected = Blake3.initHash().update(slice).doFinalize(32);
            check(Arrays.equals(ModelHashing.blake3(slice), expected), "complete array length " + length);
            check(Arrays.equals(ModelHashing.blake3(data, offset, length), expected), "array range length " + length);
            for (boolean interruptible : new boolean[] { false, true }) {
                byte[] result = NativeBlake3.computeHash(data, offset, length, interruptible);
                check(accelerated ? Arrays.equals(result, expected) : result == null,
                    "JNI length " + length + " interruptible=" + interruptible + " accelerated=" + accelerated);
            }
        }
    }

    // ModelHashCanonicalizer.java:36-56 hashes a single ordered stream, including all headers and files.
    // Compare each segmentation to a single update over the same contiguous bytes.
    private static void verifySegments(byte[] data, boolean accelerated) {
        byte[] empty = new byte[0];
        verifyStream(new byte[0][], empty, accelerated);
        verifyStream(new byte[][] { empty, empty }, empty, accelerated);
        verifyStream(new byte[][] { data }, data, accelerated);
        int[] lengths = { 0, 4, 4095, 0, 4097, 65537 };
        byte[][] pieces = new byte[lengths.length + 2][];
        int offset = 0;
        for (int i = 0; i < lengths.length; i++) {
            pieces[i] = Arrays.copyOfRange(data, offset, offset + lengths[i]);
            offset += lengths[i];
        }
        pieces[lengths.length] = Arrays.copyOfRange(data, offset, data.length);
        pieces[lengths.length + 1] = empty;
        verifyStream(pieces, data, accelerated);
        check(NativeBlake3.computeHashSegments(new byte[][] { data, null, empty }) == null,
            "a missing segment cannot return a partial digest");
        byte[][] tiny = new byte[4097][];
        for (int i = 0; i < tiny.length; i++) tiny[i] = new byte[] { data[i] };
        verifyStream(tiny, Arrays.copyOf(data, tiny.length), accelerated);
    }

    private static void verifyStream(byte[][] segments, byte[] joined, boolean accelerated) {
        byte[] expected = Blake3.initHash().update(joined).doFinalize(32);
        String label = segments.length + " segments, " + joined.length + " bytes";
        check(Arrays.equals(ModelHashing.blake3Segments(segments), expected), "model stream " + label);
        byte[] result = NativeBlake3.computeHashSegments(segments);
        check(accelerated ? Arrays.equals(result, expected) : result == null,
            "JNI stream " + label + " accelerated=" + accelerated);
    }

    // A null facade result alone could also indicate a disabled module or a rejected input.
    private static void requireMissingExport(Method method, Object... args) throws ReflectiveOperationException {
        method.setAccessible(true);
        try {
            method.invoke(null, args);
            throw new AssertionError("ABI 3 fixture unexpectedly provides " + method.getName());
        } catch (InvocationTargetException failure) {
            check(failure.getCause() instanceof UnsatisfiedLinkError, "missing JNI export " + method.getName());
        }
    }

    private static void verifyCodec(byte[] data) {
        byte[] encoded = NativeCodecs.zstdCompress(data, 3);
        check(encoded != null && Arrays.equals(data, NativeCodecs.zstdDecompress(encoded, data.length)),
            "native zstd remains operational");
    }

    // Upstream natives/Zstd.java:19-30 passes only the selected buffer slice to the compressor.
    // Compare the same encoder's full-array and range frames, including the 1.7 wire transformation.
    private static void verifyRange(byte[] data, boolean accelerated) throws IOException {
        int offset = 17;
        for (int length : new int[] { 4097, data.length - offset - 3 }) {
            byte[] slice = Arrays.copyOfRange(data, offset, offset + length);
            byte[] expected = YsmZstd.compress(slice);
            byte[] standard = NativeCodecs.zstdCompress(slice, 3);
            check((standard != null) == Config.ENABLE_RUST_NATIVE, "full-array compressor follows config");
            byte[] result = NativeCodecs.zstdCompressRange(data, offset, length, 3);
            check(accelerated ? Arrays.equals(result, standard) : result == null,
                "JNI range compressor length " + length + " accelerated=" + accelerated);
            byte[] wire = YsmZstd.compress(data, offset, length);
            check(Arrays.equals(wire, expected), "range and full-array YSM frames match for length " + length);
            check(Arrays.equals(slice, YsmZstd.decompress(wire, length)), "YSM range round trip length " + length);
        }
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }
}
