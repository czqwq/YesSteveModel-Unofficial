package com.fox.ysmu.nativebridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import com.fox.ysmu.nativebridge.AssetDirectoryPlatform.Kind;

/** AssetDirectoryProbe.java:28-92. Only injected locations beneath the caller's fresh test directory. */
public final class AssetDirectoryCheck {
    private AssetDirectoryCheck() {}

    public static void run(Path game, Path sandbox) throws IOException {
        var local = sandbox.resolve("local-data");
        var windows = Map.of("LOCALAPPDATA", local.toString());
        var invalid = AssetDirectoryProbe.discover(game,
            Map.of("YSM_HOME", "relative", "LOCALAPPDATA", local.toString()), Kind.WINDOWS, null);
        check(invalid.modelsRoot() == null && Files.notExists(local), "no fallback after invalid YSM_HOME");
        var inside = game.resolve("shared");
        check(AssetDirectoryProbe.discover(game, Map.of("YSM_HOME", inside.toString()), Kind.WINDOWS, null)
            .modelsRoot() == null && Files.notExists(inside), "game directory must remain untouched");
        var win = AssetDirectoryProbe.discover(game, windows, Kind.WINDOWS, null);
        check(win.modelsRoot() != null && Files.isSameFile(win.modelsRoot(), local.resolve("ysm/model")),
            "Windows selection " + win.diagnostics());
        var data = sandbox.resolve("data");
        var cache = sandbox.resolve("cache");
        var linux = AssetDirectoryProbe.discover(game, Map.of("XDG_DATA_HOME", data.toString(),
            "XDG_CACHE_HOME", cache.toString()), Kind.LINUX, null);
        check(linux.modelsRoot() != null && Files.isSameFile(linux.modelsRoot(), data.resolve("ysm/model"))
            && Files.isDirectory(cache.resolve("ysm/cache")), "Linux data and cache roots");
        check(AssetDirectoryProbe.discover(game, Map.of("XDG_DATA_HOME", data.toString()), Kind.LINUX, null)
            .modelsRoot() == null, "incomplete XDG falls back to local");
        check(AssetDirectoryProbe.discover(game, Map.of(), Kind.MACOS, null).modelsRoot() == null,
            "unavailable native Mac directory lookup falls back to local");
        var android = Files.createDirectories(sandbox.resolve(".minecraft/versions/game"));
        var result = AssetDirectoryProbe.discover(android, Map.of(), Kind.ANDROID, null);
        check(result.modelsRoot() != null && Files.isSameFile(result.modelsRoot(), sandbox.resolve(".minecraft/ysm/model")),
            "Android secondary location");
        try (var files = Files.walk(sandbox)) {
            check(files.noneMatch(path -> path.getFileName().toString().startsWith(".ysm-probe-")), "probe cleanup");
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        System.out.println("PASS " + label);
    }
}
