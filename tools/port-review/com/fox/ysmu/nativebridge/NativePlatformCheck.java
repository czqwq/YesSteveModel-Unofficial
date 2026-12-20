package com.fox.ysmu.nativebridge;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarFile;

import com.fox.ysmu.Config;
import com.fox.ysmu.nativebridge.NativePlatform.Libc;

/** Tests target selection and real packaged binaries. Only the matching host libraries are executed. */
public final class NativePlatformCheck {

    private static final String ROOT = "assets/ysmu/native/";
    private static int checks;

    private NativePlatformCheck() {}

    public static void main(String[] args) throws IOException {
        testDispatch();
        Set<String> resources = new HashSet<>();
        try (var jar = new JarFile(args[0])) {
            for (var entry : jar.stream().filter(e -> !e.isDirectory() && e.getName().startsWith(ROOT)).toList()) {
                String name = entry.getName();
                require(resources.add(name), "duplicate native artifact " + name);
                String[] parts = name.substring(ROOT.length()).split("/");
                require(parts.length == 2, "unexpected artifact path " + name);
                var platform = new NativePlatform(parts[0], null);
                require(parts[0].matches("((windows|macos|linux)-(x86_64|aarch64)|android-aarch64)"), name);
                require(parts[1].equals(platform.library("ysmu_native"))
                    || parts[1].equals(platform.library("ysmu_physics")), name);
                try (var embedded = jar.getInputStream(entry);
                    var staged = NativePlatformCheck.class.getResourceAsStream("/" + name)) {
                    byte[] data = embedded.readAllBytes();
                    require(staged != null && Arrays.equals(staged.readAllBytes(), data), "staged and release " + name);
                    checkArchitecture(platform.tag(), ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN));
                    if (parts[0].equals(args[2]) && parts[1].equals(platform.library("ysmu_physics")))
                        require(Arrays.equals(data, Files.readAllBytes(Path.of(args[3]))), "fresh CMake output " + name);
                }
            }
        }
        for (String os : List.of("windows", "linux", "macos")) {
            for (String arch : List.of("x86_64", "aarch64")) {
                var platform = new NativePlatform(os + "-" + arch, null);
                require(resources.contains(resource(platform, "ysmu_native")), "missing Rust " + platform.tag());
            }
        }
        require(resources.contains(ROOT + "windows-x86_64/ysmu_physics.dll"), "missing prebuilt Windows x64 physics");
        if (!args[2].equals("prebuilt")) {
            require(resources.contains(resource(new NativePlatform(args[2], null), "ysmu_physics")),
                "rebuilt bridge missing for " + args[2]);
        }

        var host = NativePlatform.current();
        if (host != null && host.androidRoot() == null) {
            require(host.tag().equals(args[1]), "runtime/build platform mismatch " + host.tag() + " vs " + args[1]);
            Config.ENABLE_RUST_NATIVE = true;
            NativeLoader.ensureLoaded();
            require(NativeLoader.isAvailable(), NativeLoader.status());
            if (resources.contains(resource(host, "ysmu_physics"))) {
                require(NativePhysics.available(), "physics load " + host.tag());
                require(DeviceQuality.query(0) == DeviceQuality.UNKNOWN, "invalid heap");
                if (host.tag().equals(args[2])) {
                    require(DeviceQuality.query(4L << 30) == DeviceQuality.LOW, "rebuilt device probe");
                    System.out.println("NATIVE_DEVICE_QUALITY heap8GiB=" + DeviceQuality.query(8L << 30));
                }
                require(DeviceQuality.highEnd() == (DeviceQuality.query(Runtime.getRuntime().maxMemory())
                    == DeviceQuality.HIGH), "lazy device quality");
            }
        }
        System.out.println("NATIVE_PLATFORM_RESULT pass=" + checks + " fail=0 artifacts=" + resources.size()
            + " host=" + (host == null ? "unsupported" : host.tag()));
    }

    private static void testDispatch() {
        for (String arch : List.of("amd64", "x86_64", "X86-64", "x64")) {
            checkHost("Windows 11", arch, "windows-x86_64", "ysmu_native.dll");
            checkHost("Linux", arch, "linux-x86_64", "libysmu_native.so");
            checkHost("Mac OS X", arch, "macos-x86_64", "libysmu_native.dylib");
        }
        for (String arch : List.of("aarch64", "arm64")) {
            checkHost("Windows 10", arch, "windows-aarch64", "ysmu_native.dll");
            checkHost("Linux", arch, "linux-aarch64", "libysmu_native.so");
            checkHost("Darwin", arch, "macos-aarch64", "libysmu_native.dylib");
            for (Libc libc : List.of(Libc.BIONIC, Libc.UNPROBED)) {
                var mobile = NativePlatform.detect("Linux", arch, libc, "launcher");
                require(mobile != null && mobile.tag().equals("android-aarch64")
                    && mobile.library("ysmu_physics").equals("libysmu_physics.so")
                    && mobile.androidRoot().equals(Path.of("launcher", "unstable")), "Android dispatch " + arch);
            }
        }
        require(NativePlatform.detect("Linux", "aarch64", Libc.BIONIC, null) == null, "missing launcher");
        require(NativePlatform.detect("Linux", "amd64", Libc.BIONIC, "launcher") == null, "unsupported Android");
        require(NativePlatform.detect("Linux", "amd64", Libc.UNSUPPORTED, null) == null, "unsupported libc");
        require(NativePlatform.detect("Windows 11", "i386", Libc.UNPROBED, null) == null, "unsupported arch");
        require(NativePlatform.detect("FreeBSD", "amd64", Libc.UNPROBED, null) == null, "unsupported OS");
        require(NativePlatform.detect("Linux", "amd64", Libc.UNPROBED, null).tag().equals("linux-x86_64"),
            "Linux without JNA");
    }

    private static void checkHost(String os, String arch, String tag, String filename) {
        var platform = NativePlatform.detect(os, arch, Libc.GNU, null);
        require(platform != null && platform.tag().equals(tag) && platform.library("ysmu_native").equals(filename)
            && platform.androidRoot() == null, os + "/" + arch);
    }

    private static String resource(NativePlatform platform, String stem) {
        return ROOT + platform.tag() + "/" + platform.library(stem);
    }

    private static void checkArchitecture(String tag, ByteBuffer file) {
        boolean arm = tag.endsWith("-aarch64");
        if (tag.startsWith("windows-")) {
            int header = file.getInt(0x3c);
            require(file.getShort(0) == 0x5a4d && file.getInt(header) == 0x4550
                && Short.toUnsignedInt(file.getShort(header + 4)) == (arm ? 0xaa64 : 0x8664), "PE " + tag);
        } else if (tag.startsWith("macos-")) {
            require(file.getInt(0) == 0xfeedfacf && file.getInt(4) == (arm ? 0x0100000c : 0x01000007)
                && file.getInt(12) == 6, "Mach-O " + tag);
        } else {
            require(file.getInt(0) == 0x464c457f && file.get(4) == 2 && file.get(5) == 1
                && file.getShort(16) == 3 && file.getShort(18) == (arm ? 183 : 62), "ELF " + tag);
        }
    }

    private static void require(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
        checks++;
    }
}
