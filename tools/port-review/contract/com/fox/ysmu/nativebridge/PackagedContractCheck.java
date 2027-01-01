package com.fox.ysmu.nativebridge;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import com.fox.ysmu.model.format.PackagedBuiltinMxcCheck;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.model.storage.ModelHashing;
import com.fox.ysmu.model.storage.PlayerPreferences;
import com.fox.ysmu.nativebridge.AssetDirectoryProbe.GlobalRoots;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.shadow.org.apache.commons.codec.digest.Blake3;

/** Exercise the shaded mod and its native bridge on both the build JVM and an optional Java 8 host. */
public final class PackagedContractCheck {

    // Independent 9f11443 BuiltinModelIndex.java:234-239 output. Sort UTF-8 keys as unsigned bytes,
    // then write big-endian count, (key length, domain NUL name, 32-byte current hash) per entry.
    private static final String SUMMARY_SHA256 = "ec2c742733b68a0f9fd5010510538416ac7e30e6fa5b4ecaa571b4c999d37b57";
    private static int passed;

    private PackagedContractCheck() {}

    public static void main(String[] args) throws Exception {
        check(args.length == 3, "expected release JAR, class mode and native mode");
        Path archive = Paths.get(args[0]);
        String mode = args[1];
        boolean built = "build".equals(args[2]);
        check(built || "prebuilt".equals(args[2]), "unknown native mode " + args[2]);
        int profileVersion = verifyClasses(archive, mode);
        asset(archive, "builtin/default/ysm.json");
        asset(archive, "builtin-index.json");
        ByteBuffer table = DefaultAnimationProfile.currentSummary();
        check(table.isReadOnly() && table.remaining() == 29061 && table.getInt(0) == 407, "default table size");
        byte[] bytes = new byte[table.remaining()];
        table.get(bytes);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        check(SUMMARY_SHA256.equals(String.format(Locale.ROOT, "%064x", new BigInteger(1, digest))),
            "unexpected default animation keys, order or payloads");
        NativePlatform host = NativePlatform.current();
        if (host != null && host.androidRoot() == null) {
            asset(archive, "native/" + host.tag() + "/" + host.library("ysmu_native"));
            NativeLoader.ensureLoaded();
            check(NativeLoader.isAvailable(), NativeLoader.status());
            // ModelHashing.java:17-33. Exercise the packaged bridge and a slice of the real animation table.
            byte[] payload = Arrays.copyOfRange(bytes, 4, bytes.length);
            byte[] expected = Blake3.initHash().update(payload).doFinalize(32);
            byte[] actual = NativeBlake3.computeHash(bytes, 4, bytes.length - 4, true);
            check(Arrays.equals(ModelHashing.blake3(bytes, 4, bytes.length - 4), expected), "packaged model hash");
            boolean required = built || "windows-x86_64".equals(host.tag());
            if (required || actual != null) {
                check(Arrays.equals(actual, expected), "native animation table hash on " + host.tag());
            } else {
                check(NativeLoader.moduleUsable("blake3"), "unexpected failure of the optional native hash module");
                System.out.println("SKIP native BLAKE3 on the legacy ABI 3 library for " + host.tag());
            }
            segmentedHashes(host.tag(), required, bytes, payload);
            byte[] frame = NativeCodecs.zstdCompressRange(bytes, 4, payload.length, 3);
            if (required || frame != null) {
                check(frame != null && Arrays.equals(frame, NativeCodecs.zstdCompress(payload, 3)),
                    "packaged range compression differs from the original codec on " + host.tag());
                check(Arrays.equals(payload, NativeCodecs.zstdDecompress(frame, payload.length)),
                    "packaged range did not recover the animation table on " + host.tag());
            } else {
                check(NativeLoader.moduleUsable("codec") && NativeCodecs.zstdCompress(payload, 3) != null,
                    "missing optional range entry disabled the native codec");
            }
            if (actual != null)
                check(Arrays.equals(NativeBlake3.computeHash(bytes, 4, payload.length, true), expected),
                    "segmented BLAKE3 probe disabled the single-array entry on " + host.tag());
            GlobalRoots roots = AssetDirectoryProbe.globalRoots(Paths.get("."), System.getenv());
            check(roots.cacheGuard() != null, "packaged SQLite directory probe failed on " + host.tag());
            GlobalCache.initialize(roots.cacheGuard());
            if (GlobalCache.enabled()) {
                storage(roots, bytes);
            } else {
                // NativeCacheCoordinator.java:21-47 and NativeCacheIndex.java:90-122 disable this module
                // on a missing ABI 3 export. A directory or database failure must fail the check.
                check(!built && !host.tag().equals("windows-x86_64") && !NativeLoader.moduleUsable("cache_index"),
                    "packaged shared storage unavailable for " + args[2] + " on " + host.tag());
                System.out.println("SKIP shared storage on the legacy ABI 3 library for " + host.tag());
            }
        } else {
            check(!built, "host-built storage cannot be tested on " + host);
            System.out.println("SKIP packaged desktop native tests on " + host);
        }
        System.out.println("PACKAGED_CONTRACT_RESULT pass=" + passed + " fail=0 java="
            + System.getProperty("java.version") + " mode=" + mode + " profileRelease=" + profileVersion
            + " native=" + args[2] + " storage=" + GlobalCache.enabled());
    }

    // ModelHashCanonicalizer.java:36-56. The count and payload form one stream, with no segment framing.
    private static void segmentedHashes(String host, boolean required, byte[] table, byte[] payload) {
        byte[] count = Arrays.copyOf(table, 4);
        byte[] empty = new byte[0];
        byte[][] split = { count, payload };
        byte[][] padded = { empty, count, empty, payload, empty };
        byte[][] blanks = { empty, empty };
        byte[][] none = new byte[0][];
        byte[] fullHash = Blake3.initHash().update(table).doFinalize(32);
        byte[] emptyHash = Blake3.initHash().doFinalize(32);
        byte[] actual = NativeBlake3.computeHashSegments(split);
        check(Arrays.equals(ModelHashing.blake3Segments(split), fullHash), "packaged split animation table");
        check(Arrays.equals(ModelHashing.blake3Segments(padded), fullHash), "packaged table with empty segments");
        check(Arrays.equals(ModelHashing.blake3Segments(blanks), emptyHash), "packaged empty segments");
        check(Arrays.equals(ModelHashing.blake3Segments(none), emptyHash), "packaged zero segments");
        if (required || actual != null) {
            check(Arrays.equals(actual, fullHash), "native split animation table on " + host);
            check(Arrays.equals(NativeBlake3.computeHashSegments(padded), fullHash), "native padded table on " + host);
            check(Arrays.equals(NativeBlake3.computeHashSegments(blanks), emptyHash), "native empty stream on " + host);
            check(Arrays.equals(NativeBlake3.computeHashSegments(none), emptyHash), "native zero segments on " + host);
        } else {
            check(NativeLoader.moduleUsable("blake3"), "missing segmented entry disabled the native hash module");
            System.out.println("SKIP segmented BLAKE3 on the legacy ABI 3 library for " + host);
        }
    }

    // gradle.properties:54-64. The downgrader omits redundant overlays, so resolve the highest
    // eligible entry per class. ZipFile exposes raw paths independently of the VM's MR selection.
    private static int verifyClasses(Path archive, String mode) throws Exception {
        String specification = System.getProperty("java.specification.version");
        int runtime = "1.8".equals(specification) ? 8 : Integer.parseInt(specification);
        boolean multi = "mr".equals(mode);
        check(multi || "base".equals(mode) || "java8".equals(mode), "unknown class mode " + mode);
        check("java8".equals(mode) ? runtime == 8 : runtime >= 17, "unexpected JVM for " + mode + ": " + runtime);
        int profileVersion = 0;
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            for (Class<?> type : new Class<?>[] { DefaultAnimationProfile.class, PackagedBuiltinMxcCheck.READER,
                MxcContainer.class, GlobalCache.class, PlayerPreferences.class, AssetDirectoryProbe.class,
                GlobalRoots.class, NativeLoader.class, NativePlatform.class, NativeCacheCoordinator.class,
                ModelHashing.class, NativeBlake3.class, NativeCodecs.class,
                NativeCacheIndex.class, Role.class, NativePlayerData.class, Blake3.class }) {
                URL source = type.getProtectionDomain().getCodeSource().getLocation();
                check(Files.isSameFile(archive, Paths.get(source.toURI())), "unexpected owner of " + type.getName());
                String path = type.getName().replace('.', '/') + ".class";
                ZipEntry expected = zip.getEntry(path);
                check(expected != null, "missing base class " + path);
                int release = 8;
                for (int version = multi ? runtime : 8; version > 8; version--) {
                    ZipEntry overlay = zip.getEntry("META-INF/versions/" + version + "/" + path);
                    if (overlay != null) {
                        expected = overlay;
                        release = version;
                        break;
                    }
                }
                byte[] packaged = readEntry(zip.getInputStream(expected), expected);
                byte[] loaded = readEntry(type.getResourceAsStream("/" + path), expected);
                check(Arrays.equals(loaded, packaged), "wrong runtime selection for " + expected.getName());
                check(ByteBuffer.wrap(loaded).getShort(6) == release + 44, "wrong major for " + expected.getName());
                if (type == DefaultAnimationProfile.class) profileVersion = release;
            }
            int models = PackagedBuiltinMxcCheck.verify(zip);
            check(models > 0, "missing packaged builtin MXC receipts");
            System.out.println("Verified " + models + " packaged builtin MXCs");
            verifySoundCandidates(zip);
        }
        check(multi ? profileVersion >= 17 : profileVersion == 8, "missing expected animation profile for " + mode);
        return profileVersion;
    }

    // BuiltinSoundTool and BuiltinSound.decode use the source BLAKE3 key as the first 32 bytes and
    // the digest of the complete encoded candidate as its last 32. Check the release bytes independently.
    private static void verifySoundCandidates(ZipFile zip) throws IOException {
        String prefix = "assets/ysmu/compiled-sounds/v1/";
        int count = 0;
        for (ZipEntry file : Collections.list(zip.entries())) {
            if (file.isDirectory() || !file.getName().startsWith(prefix)) continue;
            check(file.getSize() >= 64 && file.getSize() <= 4 * 1024 * 1024, "sound size " + file.getName());
            byte[] data = readEntry(zip.getInputStream(file), file);
            String key = String.format(Locale.ROOT, "%064x", new BigInteger(1, Arrays.copyOf(data, 32)));
            check(file.getName().equals(prefix + key), "wrong packaged sound source " + file.getName());
            int end = data.length - 32;
            byte[] expected = Blake3.initHash().update(data, 0, end).doFinalize(32);
            check(Arrays.equals(expected, Arrays.copyOfRange(data, end, data.length)), "sound digest " + key);
            count++;
        }
        check(count > 0, "missing packaged sound candidates");
        System.out.println("Verified " + count + " packaged sound candidates");
    }

    private static byte[] readEntry(InputStream input, ZipEntry expected) throws IOException {
        if (input == null) throw new IOException("Missing resource for " + expected.getName());
        try (DataInputStream data = new DataInputStream(input)) {
            byte[] bytes = new byte[Math.toIntExact(expected.getSize())];
            data.readFully(bytes);
            check(data.read() == -1, "wrong resource length for " + expected.getName());
            return bytes;
        }
    }

    private static void storage(GlobalRoots roots, byte[] bytes) throws Exception {
        Path home = Paths.get(System.getenv("YSM_HOME"));
        check(Files.isSameFile(roots.cacheRoot(), home.resolve("cache")), "unexpected shared cache root");
        check(roots.preferencesRoot() != null && Files.isSameFile(roots.preferencesRoot(), home.resolve("data")),
            "unexpected preferences root");
        check(GlobalCache.publishBytes(Role.REMOTE, "test", "table", "1", bytes), "publish table");
        check(Arrays.equals(bytes, GlobalCache.read(Role.REMOTE, "test", "table", "1", bytes.length)),
            "recover the exact published bytes");
        UUID player = new UUID(0, 7);
        PlayerPreferences.configureGlobalRoot(roots.preferencesGuard());
        PlayerPreferences first = PlayerPreferences.get();
        Map<String, Double> expected = new HashMap<>();
        expected.put("arm", 1.0);
        expected.put("idle", 2.0);
        try (PlayerPreferences second = new PlayerPreferences(roots.preferencesRoot())) {
            first.patchRoaming(player, "author/model", Collections.singletonMap("arm", 1.0)).join();
            second.patchRoaming(player, "author/model", Collections.singletonMap("idle", 2.0)).join();
            check(expected.equals(first.readRoaming(player, "author/model", expected.keySet()).join()),
                "packaged preferences merge");
        }
        check(Files.isRegularFile(home.resolve("data/preferences-c2.sqlite")), "preferences were not persisted");
        check(Files.isRegularFile(home.resolve("cache/ysmu/remote-c1.sqlite")), "shared index was not persisted");
    }

    private static void asset(Path archive, String name) throws Exception {
        URL asset = DefaultAnimationProfile.class.getResource("/assets/ysmu/" + name);
        check(asset != null && "jar".equals(asset.getProtocol()) && Files.isSameFile(archive,
            Paths.get(((JarURLConnection) asset.openConnection()).getJarFileURL().toURI())),
            "unexpected resource owner for " + name);
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
        passed++;
    }
}
