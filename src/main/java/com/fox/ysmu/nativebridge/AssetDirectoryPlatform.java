package com.fox.ysmu.nativebridge;

import java.nio.file.Path;
import java.util.Locale;

/** Host facts only; launcher admission does not participate in directory selection. */
final class AssetDirectoryPlatform {

    private AssetDirectoryPlatform() {}

    public enum Kind {
        WINDOWS,
        LINUX,
        ANDROID,
        MACOS,
        UNSUPPORTED
    }

    public record MacDirectories(Path applicationSupport, Path caches) {}

    public static Kind current() {
        var os = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) return Kind.WINDOWS;
        if (os.contains("mac") || os.contains("darwin")) return Kind.MACOS;
        if (os.contains("linux")) {
            return NativePlatform.libc() == NativePlatform.Libc.BIONIC ? Kind.ANDROID : Kind.LINUX;
        }
        return Kind.UNSUPPORTED;
    }

    // AssetDirectoryPlatform.java:30-33, NativeRuntime.java:47-73. The cache location is optional.
    static MacDirectories queryMacDirectories() {
        if (!NativeLoader.moduleUsable("mac_directories"))
            throw new IllegalStateException("macOS directory query unavailable");
        return decodeMacDirectories(macUserDirectoriesNative());
    }

    static MacDirectories decodeMacDirectories(String[] directories) {
        if (directories == null || directories.length != 2)
            throw new IllegalStateException("Invalid macOS directory report");
        return new MacDirectories(macDirectory(directories[0]), macDirectory(directories[1]));
    }

    private static Path macDirectory(String directory) {
        if (directory == null) return null;
        var path = Path.of(directory);
        if (!path.isAbsolute()) throw new IllegalStateException("Relative macOS directory");
        return path.normalize();
    }

    private static native String[] macUserDirectoriesNative();
}
