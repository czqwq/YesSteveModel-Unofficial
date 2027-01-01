package com.fox.ysmu.nativebridge;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

/**
 * NativeLibUtil.java:233-326,350-364,401-429. Keep the port's six desktop builds and distinguish
 * Android's Bionic from a GNU/Linux ARM64 build. Both independent libraries use the same host ABI.
 */
record NativePlatform(String tag, Path androidRoot) {

    enum Libc {
        GNU,
        BIONIC,
        UNSUPPORTED,
        UNPROBED
    }

    static NativePlatform current() {
        String os = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "");
        boolean linux = os.startsWith("linux");
        return detect(os, arch, linux ? libc() : Libc.UNPROBED, linux ? System.getenv("MOD_ANDROID_RUNTIME") : null);
    }

    static NativePlatform detect(String os, String arch, Libc libc, String androidRuntime) {
        os = os.toLowerCase(Locale.ROOT);
        String cpu = switch (arch.toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64", "x86-64", "x64" -> "x86_64";
            case "aarch64", "arm64" -> "aarch64";
            default -> null;
        };
        if (cpu == null) return null;
        if (os.startsWith("windows")) return new NativePlatform("windows-" + cpu, null);
        if (os.startsWith("mac") || os.startsWith("darwin")) return new NativePlatform("macos-" + cpu, null);
        if (!os.startsWith("linux") || libc == Libc.UNSUPPORTED) return null;
        // Some 1.7 launchers have no JNA. In that case the Android launcher's explicit directory is
        // the only Android signal available. Otherwise let System.load verify the desktop binary.
        if (libc == Libc.BIONIC || libc == Libc.UNPROBED && androidRuntime != null) {
            if (!cpu.equals("aarch64") || androidRuntime == null
                || androidRuntime.trim()
                    .isEmpty())
                return null;
            return new NativePlatform(
                "android-aarch64",
                Paths.get(androidRuntime)
                    .resolve("unstable"));
        }
        return new NativePlatform("linux-" + cpu, null);
    }

    String library(String stem) {
        if (tag.startsWith("windows-")) return stem + ".dll";
        return "lib" + stem + (tag.startsWith("macos-") ? ".dylib" : ".so");
    }

    // 1.7.10 does not require JNA on the game classpath. Avoid linking it on hosts without it.
    static Libc libc() {
        try {
            Class<?> type = Class.forName("com.sun.jna.NativeLibrary");
            Object library = type.getMethod("getInstance", String.class)
                .invoke(null, "c");
            Method lookup = type.getMethod("getFunction", String.class);
            if (exports(lookup, library, "android_set_abort_message")) return Libc.BIONIC;
            if (exports(lookup, library, "gnu_get_libc_version")) return Libc.GNU;
            return Libc.UNSUPPORTED;
        } catch (ReflectiveOperationException | LinkageError | SecurityException unavailable) {
            return Libc.UNPROBED;
        }
    }

    private static boolean exports(Method lookup, Object library, String symbol) throws IllegalAccessException {
        try {
            return lookup.invoke(library, symbol) != null;
        } catch (InvocationTargetException missing) {
            return false;
        }
    }
}
