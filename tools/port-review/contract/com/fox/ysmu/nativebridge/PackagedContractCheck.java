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

import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.model.storage.GlobalCache;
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
            for (Class<?> type : new Class<?>[] { DefaultAnimationProfile.class, GlobalCache.class,
                PlayerPreferences.class, AssetDirectoryProbe.class, GlobalRoots.class, NativeLoader.class,
                NativePlatform.class, NativeCacheCoordinator.class, NativeCacheIndex.class, Role.class,
                NativePlayerData.class, Blake3.class }) {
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
                byte[] packaged = readClass(zip.getInputStream(expected), expected);
                byte[] loaded = readClass(type.getResourceAsStream("/" + path), expected);
                check(Arrays.equals(loaded, packaged), "wrong runtime selection for " + expected.getName());
                check(ByteBuffer.wrap(loaded).getShort(6) == release + 44, "wrong major for " + expected.getName());
                if (type == DefaultAnimationProfile.class) profileVersion = release;
            }
        }
        check(multi ? profileVersion >= 17 : profileVersion == 8, "missing expected animation profile for " + mode);
        return profileVersion;
    }

    private static byte[] readClass(InputStream input, ZipEntry expected) throws IOException {
        if (input == null) throw new IOException("Missing class resource for " + expected.getName());
        try (DataInputStream data = new DataInputStream(input)) {
            byte[] bytes = new byte[Math.toIntExact(expected.getSize())];
            data.readFully(bytes);
            check(data.read() == -1, "wrong runtime class length for " + expected.getName());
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
