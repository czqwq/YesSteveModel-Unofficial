package com.fox.ysmu.model.format;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.catalog.ModelScanReport.Kind;
import com.fox.ysmu.model.resource.mxc.MxcContainer;

/**
 * BuiltinModelIndexTool.java:220-235 and ModelSourceResolver.java:129-136,189-199. The 1.7
 * distribution retains the build's converted candidate. Its receipt is private to the JAR.
 * The editable source and the actual staged MXC still pass through the normal scan and admission.
 */
record BuiltinMxc(String modelId, String revision, String fileDigest, List<Diagnostic> diagnostics,
    Map<Integer, byte[]> sourceAvatars, byte[] bytes) {

    static final String ROOT = "/assets/ysmu/compiled-models/v1/";
    static final String SOUNDS = "/assets/ysmu/compiled-sounds/v1/";
    static final String ORIGINALS = "/assets/ysmu/builtin/";
    static final int RECEIPT_LIMIT = 1024 * 1024;
    static final int DIGEST_LENGTH = 32;
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern REVISION = Pattern.compile("[0-9a-f]{32}");

    @FunctionalInterface
    interface Resources {

        @Nullable
        InputStream open(String path) throws IOException;
    }

    static byte[] digest(byte[] data, int length) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            hash.update(data, 0, length);
            return hash.digest();
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    @Nullable
    static BuiltinMxc read(String key, Resources resources) throws IOException {
        if (!HASH.matcher(key)
            .matches()) throw new IOException("Invalid builtin observation");
        byte[] receipt;
        try (var stream = resources.open(ROOT + key)) {
            if (stream == null) return null;
            receipt = stream.readNBytes(RECEIPT_LIMIT + 1);
        }
        int end = receipt.length - DIGEST_LENGTH;
        if (end <= 0 || receipt.length > RECEIPT_LIMIT
            || !Arrays.equals(receipt, end, receipt.length, digest(receipt, end), 0, DIGEST_LENGTH))
            throw new IOException("Invalid builtin conversion receipt");
        var in = new DataInputStream(new ByteArrayInputStream(receipt, 0, end));
        if (!key.equals(in.readUTF())) throw new IOException("Mismatched builtin observation");
        String model = in.readUTF(), revision = in.readUTF(), expected = in.readUTF();
        if (!ModelId.isValid(model) || !REVISION.matcher(revision)
            .matches()
            || !HASH.matcher(expected)
                .matches())
            throw new IOException("Invalid builtin conversion identity");
        int warnings = in.readUnsignedShort();
        var diagnostics = new ArrayList<Diagnostic>();
        for (int i = 0; i < warnings; i++) {
            diagnostics.add(
                new Diagnostic(Kind.valueOf(in.readUTF()), in.readUTF(), in.readUTF(), in.readInt(), in.readInt()));
        }
        // ModelInfoBuilder.java:112-145. A non-PNG avatar is normalized by the local image
        // encoder. Its bytes can differ between Java and JNI even for an identical source.
        var avatars = new LinkedHashMap<Integer, byte[]>();
        int imageCount = in.readUnsignedShort();
        int remaining = MxcContainer.MAX_FILE_SIZE;
        for (int i = 0; i < imageCount; i++) {
            int author = in.readUnsignedShort();
            String path = in.readUTF();
            int length = in.readInt();
            if (!path.startsWith(ORIGINALS) || !validPath(path)
                || length <= 0
                || length > remaining
                || avatars.containsKey(author)) throw new IOException("Invalid builtin avatar");
            remaining -= length;
            byte[] fingerprint = in.readNBytes(DIGEST_LENGTH);
            try (var stream = resources.open(path)) {
                if (stream == null) throw new IOException("Missing builtin avatar");
                byte[] source = stream.readNBytes(length + 1);
                if (source.length != length || !Arrays.equals(fingerprint, digest(source, length)))
                    throw new IOException("Changed builtin avatar");
                avatars.put(author, source);
            }
        }
        int size = in.readInt();
        if (size <= 0 || size > MxcContainer.MAX_FILE_SIZE) throw new IOException("Invalid builtin MXC length");
        var data = new byte[size];
        int pos = 0;
        // FileChunkDataSource.java:87-134 and InlineChunkReader.java:99-106. Own one stream for
        // a run of ranges. A 1.7 JAR stream can only seek forward, so reopen for earlier offsets.
        var part = readPart(in, size);
        while (pos < size) {
            String path = part.path;
            try (var stream = resources.open(path)) {
                if (stream == null) throw new IOException("Missing builtin MXC part");
                var input = new DataInputStream(stream);
                int cursor = 0;
                do {
                    int gap = part.offset - cursor;
                    if (input.skipBytes(gap) != gap) throw new IOException("Invalid builtin MXC offset");
                    input.readFully(data, pos, part.count);
                    cursor = part.offset + part.count;
                    pos += part.count;
                    if (pos == size) break;
                    part = readPart(in, size - pos);
                } while (path.equals(part.path) && part.offset >= cursor);
            }
        }
        if (in.available() != 0) throw new IOException("Trailing builtin conversion data");
        return new BuiltinMxc(model, revision, expected, List.copyOf(diagnostics), avatars, data);
    }

    private record Part(String path, int offset, int count) {}

    // ChunkDataSource.java:111-121. Reassemble the exact stored bytes. Repeated images and
    // Ogg chunks are already in the JAR. Never consult a user path or a network source.
    private static Part readPart(DataInputStream in, int remaining) throws IOException {
        if (Thread.currentThread()
            .isInterrupted()) throw new InterruptedIOException("Builtin import cancelled");
        String path = in.readUTF();
        int offset = in.readInt(), count = in.readInt();
        if (offset < 0 || count <= 0
            || count > remaining
            || offset > MxcContainer.MAX_FILE_SIZE - count
            || !(path.startsWith(ORIGINALS) || path.startsWith(SOUNDS) || path.startsWith(ROOT + "chunks/"))
            || !validPath(path)) throw new IOException("Invalid builtin MXC part");
        return new Part(path, offset, count);
    }

    private static boolean validPath(String path) {
        return !path.contains("..") && path.indexOf('\\') < 0 && path.indexOf(':') < 0;
    }
}
