package parity;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.nativebridge.NativeBlake3;

/** Upstream util/BufferHash.java:12-25 and natives/Blake3.java:31-39 cover slices and the 4096-byte JNI boundary. */
public final class ParityBlake3 {

    private static final String MODULE = "blake3";
    private static final int[] LENGTHS = { 0, 1, 31, 32, 63, 64, 65, 1023, 1024, 1025, 4095, 4096, 4097,
        65535, 65536, 65537, 3 * 65536 + 77 };

    private ParityBlake3() {}

    public static void run(Path repo, Report report) {
        boolean previous = NativeBootstrap.setRustEnabled(false);
        try {
            byte[] data = Corpus.noise(LENGTHS[LENGTHS.length - 1] + 29);
            require(NativeBlake3.computeHash(data, 0, data.length, false) == null, "disabled facade accepted data");
            require(NativeBlake3.computeHashSegments(new byte[][] { data }) == null, "disabled segmented digest");
            report.pass(MODULE, "Config.EnableRustNative=false", "", "", "", "Caller can use Commons Codec");
            NativeBootstrap.setRustEnabled(true);
            if (!"windows-x86_64".equals(NativeBootstrap.platformTag())
                && (!NativeBootstrap.available() || NativeBlake3.computeHash(data, 0, data.length, false) == null)) {
                require(!NativeBootstrap.moduleDisabled(MODULE), "native call disabled the module");
                report.pending(MODULE, "optional ABI 3 entry", "Native BLAKE3 unavailable on this platform");
                return;
            }
            require(NativeBootstrap.available(), NativeBootstrap.status());
            checkSlices(data);
            report.pass(MODULE, "byte ranges and 4/64 KiB boundaries", "", "", "",
                "Both interruption modes match Commons Codec, including empty and offset slices");
            checkCancellation(data);
            report.pass(MODULE, "cancellation and recovery", "", "", "", "Interrupt flag preserved");
            var inputs = Corpus.payloads(repo, 4L * 1024 * 1024);
            checkCorpus(inputs, report);
            checkSegments(inputs, report);
        } catch (AssertionError | IOException failure) {
            report.fail(MODULE, "native parity", "", "", "", failure.toString());
        } finally {
            NativeBootstrap.setRustEnabled(previous);
        }
    }

    // ModelHashCanonicalizer.java:36-56. Headers and content form one stream, including empty files.
    private static void checkSegments(List<byte[]> inputs, Report report) {
        var empty = new byte[0][];
        if (!"windows-x86_64".equals(NativeBootstrap.platformTag())
            && NativeBlake3.computeHashSegments(empty) == null) {
            require(!NativeBootstrap.moduleDisabled(MODULE), "segmented call disabled the module");
            report.pending(MODULE, "optional ABI 3 segmented entry", "Segmented native BLAKE3 unavailable");
            return;
        }
        require(Arrays.equals(reference(new byte[0]), NativeBlake3.computeHashSegments(empty)), "empty sequence");
        require(NativeBlake3.computeHashSegments(null) == null, "accepted absent sequence");
        require(NativeBlake3.computeHashSegments(new byte[][] { new byte[1], null }) == null, "null segment");
        var tiny = new byte[16_384][];
        var flat = new byte[tiny.length / 2];
        for (int i = 0; i < tiny.length; i++) {
            if ((i & 1) == 0) {
                tiny[i] = new byte[0];
            } else {
                flat[i / 2] = (byte) i;
                tiny[i] = new byte[] { (byte) i };
            }
        }
        require(Arrays.equals(reference(flat), NativeBlake3.computeHashSegments(tiny)), "many local references");
        byte[][] pieces = inputs.toArray(new byte[0][]);
        byte[] joined = new byte[inputs.stream().mapToInt(b -> b.length).sum()];
        int pos = 0;
        for (var piece : pieces) {
            System.arraycopy(piece, 0, joined, pos, piece.length);
            pos += piece.length;
        }
        byte[] expected = reference(joined);
        require(Arrays.equals(expected, NativeBlake3.computeHashSegments(pieces)), "concatenated input");
        report.pass(MODULE, "ordered segments", "", "", "", "Empty files, 16384 references and model corpus");
        Bench.Result java = Bench.time(pos, () -> {
            var digest = Blake3.initHash();
            for (byte[] part : pieces) digest.update(part);
            require(Arrays.equals(expected, digest.doFinalize(32)), "Java stream mismatch");
        });
        Bench.Result rust = Bench.time(pos, () -> require(
            Arrays.equals(expected, NativeBlake3.computeHashSegments(pieces)), "native stream mismatch"));
        report.pass(MODULE, "ordered source throughput", Bench.mb(java), Bench.mb(rust),
            Report.speedup(java.mbPerSecond(), rust.mbPerSecond()), pieces.length + " segments");
    }

    private static void checkSlices(byte[] data) {
        byte[] original = data.clone();
        checkSlice(new byte[0], 0, 0);
        for (int length : LENGTHS) {
            checkSlice(data, 0, length);
            checkSlice(data, 13, length);
            checkSlice(data, data.length - length, length);
        }
        require(Arrays.equals(original, data), "hashing modified the source array");
        require(NativeBlake3.computeHash(null, 0, 0, false) == null, "null array accepted");
        require(NativeBlake3.computeHash(data, -1, 1, false) == null, "negative offset accepted");
        require(NativeBlake3.computeHash(data, 0, -1, false) == null, "negative length accepted");
        require(NativeBlake3.computeHash(data, 1, data.length, true) == null, "oversized slice accepted");
        require(NativeBlake3.computeHash(data, 17, Integer.MAX_VALUE, true) == null, "overflowing slice accepted");
        checkSlice(data, 0, data.length);
    }

    private static byte[] checkSlice(byte[] bytes, int offset, int length) {
        byte[] slice = length == bytes.length ? bytes : Arrays.copyOfRange(bytes, offset, offset + length);
        byte[] expected = reference(slice);
        for (boolean interruptible : new boolean[] { false, true }) {
            byte[] actual = NativeBlake3.computeHash(bytes, offset, length, interruptible);
            require(Arrays.equals(expected, actual),
                "offset=" + offset + " length=" + length + " interruptible=" + interruptible
                    + (actual == null ? " declined" : " digest mismatch"));
        }
        return expected;
    }

    private static void checkCancellation(byte[] data) {
        Thread owner = Thread.currentThread();
        require(!owner.isInterrupted(), "test thread already interrupted");
        byte[] expected = reference(data);
        owner.interrupt();
        try {
            require(NativeBlake3.computeHash(data, 0, data.length, true) == null, "cancelled operation returned bytes");
            require(owner.isInterrupted(), "interruptible path cleared the flag");
            require(Arrays.equals(expected, NativeBlake3.computeHash(data, 0, data.length, false)),
                "uninterruptible chunk digest changed");
            require(owner.isInterrupted(), "ordinary path cleared the flag");
        } finally {
            Thread.interrupted();
        }
        checkSlice(data, 0, data.length);
    }

    private static byte[] reference(byte[] bytes) {
        return Blake3.initHash().update(bytes).doFinalize(32);
    }

    private static void checkCorpus(List<byte[]> inputs, Report report) {
        long bytes = 0;
        byte[][] expected = new byte[inputs.size()][];
        for (int i = 0; i < inputs.size(); i++) {
            byte[] input = inputs.get(i);
            expected[i] = checkSlice(input, 0, input.length);
            bytes += input.length;
        }
        report.pass(MODULE, "model and texture corpus", "", "", "", inputs.size() + " arrays, " + bytes + " bytes");
        Bench.Result java = Bench.time(bytes, () -> {
            for (int i = 0; i < inputs.size(); i++) {
                require(Arrays.equals(expected[i], reference(inputs.get(i))), "Java benchmark digest mismatch");
            }
        });
        Bench.Result rust = Bench.time(bytes, () -> {
            for (int i = 0; i < inputs.size(); i++) {
                byte[] input = inputs.get(i);
                byte[] result = NativeBlake3.computeHash(input, 0, input.length, true);
                require(Arrays.equals(expected[i], result), "native benchmark digest mismatch");
            }
        });
        report.pass(MODULE, "BLAKE3-256 throughput", Bench.mb(java), Bench.mb(rust),
            Report.speedup(java.mbPerSecond(), rust.mbPerSecond()), "Native cancellation checks enabled");
    }

    private static void require(boolean passed, String detail) {
        if (!passed) throw new AssertionError(detail);
    }
}
