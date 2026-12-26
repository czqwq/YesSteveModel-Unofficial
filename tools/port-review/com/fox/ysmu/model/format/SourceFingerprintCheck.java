package com.fox.ysmu.model.format;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.Set;

import com.fox.ysmu.Config;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.model.format.ModelIndexCache.Scanner;
import com.fox.ysmu.model.format.ModelIndexCache.Source;
import com.fox.ysmu.model.format.ModelScanWork.ScanTree;
import com.fox.ysmu.model.resource.mxc.MxcMetadataPrefixCheck;
import com.fox.ysmu.util.Md5Utils;

/** Compare streamed fingerprints with the v5 whole-file recipe, independently of saved index entries. */
public final class SourceFingerprintCheck {

    private static final String MODEL_ID = "ysmu:fixture";
    private static int passed;

    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("ysmu-source-fingerprint-");
        try {
            Path root = Files.createDirectory(temp.resolve("custom"));
            Path model = Files.createDirectory(root.resolve("model"));
            Path assets = Files.createDirectory(model.resolve("assets"));
            Files.createDirectory(model.resolve("empty"));
            Files.createFile(model.resolve("zero"));
            Files.writeString(model.resolve("assets-1"), "sort before assets/");
            Files.writeString(model.resolve("assets_1"), "sort after assets/");
            Files.writeString(assets.resolve("毛皮.json"), "非 ASCII 路径");
            for (int i = 1023; i >= 0; i--) {
                Files.write(assets.resolve(i + ".dat"), new byte[] { (byte) i, (byte) (i >>> 8) });
            }
            byte[] data = new byte[8 * 1024 * 1024 + 19];
            new Random(917).nextBytes(data);
            Path large = Files.write(assets.resolve("large.bin"), data);
            Path archive = Files.write(root.resolve("single.ysm"), data);
            checkV5(root, archive, Scanner.OPEN_YSM);
            checkV5(root, model, Scanner.OPEN_YSM);
            checkV5(root, Files.write(root.resolve("one.zip"), new byte[65536]), Scanner.ZIP);
            checkV5(root, Files.createFile(root.resolve("zero.ysm")), Scanner.LEGACY_YSM);
            String original = checkV5(root, model, Scanner.LEGACY_FOLDER);
            var mtime = Files.getLastModifiedTime(large);
            try (var file = new RandomAccessFile(large.toFile(), "rw")) {
                file.seek(data.length - 1L);
                file.write(data[data.length - 1] ^ 1);
            }
            Files.setLastModifiedTime(large, mtime);
            String changed = checkV5(root, model, Scanner.LEGACY_FOLDER);
            check(!changed.equals(original), "same-size and same-mtime edit after the last block boundary");
            Files.writeString(assets.resolve("added"), "added");
            check(!checkV5(root, model, Scanner.LEGACY_FOLDER).equals(changed), "directory addition");
            checkLinks(temp, root);
            checkVerifiedTree(temp);
            checkQueuedChanges(temp);
            checkDirectMxc(root);
            checkMxcLimit(temp);
            System.out.println("SOURCE_FINGERPRINT_RESULT pass=" + passed + " fail=0");
        } finally {
            List<Path> paths;
            try (var walk = Files.walk(temp)) {
                paths = walk.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path path : paths) Files.deleteIfExists(path);
        }
    }

    private static void checkVerifiedTree(Path temp) throws Exception {
        Path root = Files.createDirectory(temp.resolve("builtin"));
        Path file = Files.writeString(root.resolve("one.ysm"), "first");
        ModelScanWork.resetTreeStats();
        ScanTree tree = ScanTree.capture(root);
        check(discover(root, tree) == tree, "same reload reuses the unchanged verified tree");
        check(ModelScanWork.treeCaptureCount() == 1, "no second tree captured");
        Path added = Files.writeString(root.resolve("added.ysm"), "added");
        ScanTree updated = discover(root, tree);
        check(updated != tree && updated.isRegularFile(added) && ModelScanWork.treeCaptureCount() == 2,
            "addition after verification causes one fresh capture");
        check(discover(root, updated) == updated && ModelScanWork.treeCaptureCount() == 2,
            "the refreshed inventory can be reused");
        Files.writeString(file, "changed size");
        ScanTree replaced = discover(root, updated);
        check(replaced != updated && replaced.attributesOf(file).size() == Files.size(file)
            && ModelScanWork.treeCaptureCount() == 3, "modified file causes one fresh capture");
        Files.delete(file);
        check(!discover(root, replaced).isRegularFile(file) && ModelScanWork.treeCaptureCount() == 4,
            "removed file causes one fresh capture");
        Path other = Files.createDirectory(temp.resolve("another"));
        check(discover(other, replaced).root().equals(other.toAbsolutePath().normalize()), "no cross-root reuse");
    }

    // CatalogReconciler.java:137-140 and SourceStamp.java:117-120. The worker must see changes
    // after discovery even if directory timestamps are unchanged and publication later fails.
    private static void checkQueuedChanges(Path temp) throws Exception {
        Path root = Files.createDirectory(temp.resolve("queued"));
        Path model = Files.createDirectory(root.resolve("model"));
        Path assets = Files.createDirectory(model.resolve("assets"));
        Path existing = Files.writeString(assets.resolve("one"), "first");
        Path added = assets.resolve("two");
        String initial = checkV5(root, model, Scanner.OPEN_YSM);
        var mtime = Files.getLastModifiedTime(existing);
        String changed = checkQueuedFingerprint(root, model, () -> {
            Files.writeString(existing, "other");
            Files.setLastModifiedTime(existing, mtime);
        });
        check(!initial.equals(changed), "queued same-stat edit changes the fingerprint");
        var directoryTime = Files.getLastModifiedTime(assets);
        String expanded = checkQueuedFingerprint(root, model, () -> {
            Files.writeString(added, "new");
            Files.setLastModifiedTime(assets, directoryTime);
        });
        check(!changed.equals(expanded), "queued addition changes the fingerprint");
        String removed = checkQueuedFingerprint(root, model, () -> {
            Files.delete(added);
            Files.setLastModifiedTime(assets, directoryTime);
        });
        check(changed.equals(removed), "queued deletion restores the earlier fingerprint");
    }

    @FunctionalInterface
    private interface Edit {

        void run() throws IOException;
    }

    private static String checkQueuedFingerprint(Path root, Path model, Edit edit) throws Exception {
        var index = new ModelIndexCache(root.resolveSibling("cache"), "version", "key", "password");
        Source source = Source.of(Scanner.OPEN_YSM, root, model);
        String[] result = new String[1];
        ModelIndexCache.install(index);
        try {
            ModelScanWork.execute(
                () -> ModelScanWork.withScanTree(root,
                    () -> ModelScanWork.submit(model, () -> result[0] = index.fingerprint(source, MODEL_ID))),
                counts -> {
                    if (counts.processed() != 0) return;
                    try {
                        edit.run();
                    } catch (IOException failure) {
                        throw new AssertionError(failure);
                    }
                });
        } finally {
            ModelIndexCache.uninstall();
        }
        check(checkV5(root, model, Scanner.OPEN_YSM).equals(result[0]), "queued worker sees current files");
        return result[0];
    }

    private static ScanTree discover(Path root, ScanTree verified) {
        ScanTree[] observed = new ScanTree[1];
        ModelScanWork.execute(
            () -> ModelScanWork.withScanTree(root, verified, () -> observed[0] = ModelScanWork.currentScanTree()),
            counts -> {});
        check(ModelScanWork.currentScanTree() == null, "discovery scope is released");
        return observed[0];
    }

    private static void checkDirectMxc(Path root) throws Exception {
        byte[] bytes = MxcMetadataPrefixCheck.directFixture();
        Path file = Files.write(root.resolve("direct.mxc"), bytes);
        String initial = checkV5(root, file, Scanner.OPEN_YSM);
        checkV5(root, Files.write(root.resolve("direct.ysm"), bytes), Scanner.OPEN_YSM);
        var index = new ModelIndexCache(Files.createDirectories(root.resolveSibling("mxc-cache")), "version", "key",
            "password");
        Source source = Source.of(Scanner.OPEN_YSM, root, file);
        var info = new ServerModelInfo(Set.of("skin.png"), Type.YSM);
        info.setMd5(Md5Utils.md5Hex(bytes));
        index.record(source, MODEL_ID, info, null);
        check(index.save(), "persist direct MXC candidate");
        index.load();
        check(index.entryCount() == 1, "reopen direct MXC candidate");
        var mtime = Files.getLastModifiedTime(file);
        bytes[bytes.length - 1] ^= 1;
        Files.write(file, bytes);
        Files.setLastModifiedTime(file, mtime);
        String changed = checkV5(root, file, Scanner.OPEN_YSM);
        check(!initial.equals(changed), "same-size and same-mtime change to the final MXC media byte");
        ModelIndexCache.install(index);
        try {
            LoadingPerf.snapshotAndReset();
            var before = Files.readAttributes(file, BasicFileAttributes.class);
            check(!ModelIndexCache.restoreDirectMxcIfHit(source, MODEL_ID, before), "stale MXC candidate missed");
            var reads = LoadingPerf.snapshotAndReset();
            check(reads.sourceFullReads == 1 && reads.indexMisses == 1 && reads.indexSourceReadBytes == bytes.length,
                "one stream attempted before converting a stale candidate");
            bytes[bytes.length - 1] ^= 1;
            Files.write(file, bytes);
            Files.setLastModifiedTime(file, mtime);
            try {
                ModelIndexCache.observeDirectMxc(source, MODEL_ID, bytes);
                throw new AssertionError("Paired an earlier MXC fingerprint with a changed conversion snapshot");
            } catch (IOException expected) {
                check(changed.equals(index.fingerprint(source, MODEL_ID)), "changed snapshot cannot replace observation");
            }
            bytes[bytes.length - 1] ^= 1;
            Files.write(file, bytes);
            var observed = ModelIndexCache.observeDirectMxc(source, MODEL_ID, bytes);
            check(observed.source().expectedInlineFileSize() == bytes.length, "matching conversion snapshot");
        } finally {
            ModelIndexCache.uninstall();
        }
    }

    private static void checkMxcLimit(Path temp) throws Exception {
        int limit = 128 * 1024 * 1024;
        check(OpenYsmFormat.checkedBinarySize(limit) == limit, "MXC limit inclusive");
        Path root = Files.createDirectory(temp.resolve("oversize"));
        Path file = root.resolve("huge.mxc");
        try (var channel = Files.newByteChannel(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
            StandardOpenOption.SPARSE)) {
            channel.write(ByteBuffer.wrap("\ufeffYSGP2\n\n".getBytes(StandardCharsets.UTF_8)));
            channel.position(limit);
            channel.write(ByteBuffer.wrap(new byte[1]));
        }
        var index = new ModelIndexCache(temp.resolve("cache"), "version", "key", "password");
        LoadingPerf.snapshotAndReset();
        check(index.fingerprint(Source.of(Scanner.OPEN_YSM, root, file), MODEL_ID) == null, "oversize MXC rejected");
        check(LoadingPerf.snapshotAndReset().sourceFullReads == 0, "oversize MXC never read in full");
        ModelIndexCache.install(index);
        try {
            OpenYsmFormat.cacheAllModels(root);
            var counts = LoadingPerf.snapshotAndReset();
            check(counts.sourceFullReads == 0 && counts.indexMisses == 0, "oversize MXC rejected before index lookup");
        } finally {
            ModelIndexCache.uninstall();
        }
    }

    private static void checkLinks(Path temp, Path root) throws Exception {
        Path model = Files.createDirectory(root.resolve("links"));
        Path target = Files.writeString(temp.resolve("link-target"), "first");
        Path external = Files.createDirectory(temp.resolve("other"));
        Path outside = Files.writeString(external.resolve("file"), "first");
        try {
            Files.createSymbolicLink(model.resolve("linked-file"), target);
            Files.createSymbolicLink(model.resolve("linked-dir"), external);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            System.out.println("SOURCE_FINGERPRINT_LINKS skipped=" + unavailable);
            return;
        }
        String original = checkV5(root, model, Scanner.LEGACY_FOLDER);
        Files.writeString(outside, "second");
        check(original.equals(checkV5(root, model, Scanner.LEGACY_FOLDER)), "directory links are not traversed");
        Files.writeString(target, "second");
        check(!original.equals(checkV5(root, model, Scanner.LEGACY_FOLDER)), "legacy file links are followed");
    }

    private static String checkV5(Path root, Path path, Scanner scanner) throws Exception {
        Source source = Source.of(scanner, root, path);
        List<Path> files = new ArrayList<>();
        boolean directory = Files.isDirectory(path);
        if (directory) {
            try (var walk = Files.walk(path)) {
                walk.filter(Files::isRegularFile).forEach(files::add);
            }
            files.sort(Comparator.comparing(file -> relative(path, file)));
        } else {
            files.add(path);
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long total = 0;
        try (var output = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
            text(output, "ysmu-model-index");
            output.writeInt(5);
            text(output, "version");
            text(output, "key");
            text(output, "password");
            text(output, ModelCacheWriter.hashSourceFor(null, MODEL_ID));
            output.writeInt(EncryptTools.PREVIEW_MODEL_VERSION);
            text(output, Boolean.toString(Config.ACCEPT_SOUND_FX));
            text(output, source.key());
            if (scanner == Scanner.ZIP || (directory && scanner == Scanner.OPEN_YSM))
                text(output, "raw-animation-diagnostics-v1");
            for (Path file : files) {
                if (directory) text(output, relative(path, file));
                byte[] content = Files.readAllBytes(file);
                total += content.length;
                output.writeInt(content.length);
                output.write(content);
            }
        }
        String expected = Md5Utils.toHexString(digest.digest());
        var index = new ModelIndexCache(root.resolveSibling("cache"), "version", "key", "password");
        LoadingPerf.snapshotAndReset();
        check(expected.equals(index.fingerprint(source, MODEL_ID)), "v5 fingerprint " + path);
        check(expected.equals(index.fingerprint(source, MODEL_ID)), "same observation " + path);
        var counts = LoadingPerf.snapshotAndReset();
        check(counts.sourceFullReads == files.size(), "one read per file " + path);
        check(counts.indexSourceReadBytes == total && counts.sourceFullReadBytes == total, "byte count " + path);
        return expected;
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    private static void text(DataOutputStream output, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
        passed++;
    }
}
