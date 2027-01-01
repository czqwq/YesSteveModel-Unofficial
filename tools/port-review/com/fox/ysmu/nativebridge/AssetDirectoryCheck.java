package com.fox.ysmu.nativebridge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.storage.PlayerPreferences;
import com.fox.ysmu.model.storage.PlayerPreferences.LocalSelection;
import com.fox.ysmu.nativebridge.AssetDirectoryPlatform.Kind;

/** AssetDirectoryProbe.java:28-92. Only injected locations beneath the caller's fresh test directory. */
public final class AssetDirectoryCheck {
    private AssetDirectoryCheck() {}

    public static void run(Path game, Path sandbox) throws IOException {
        var local = sandbox.resolve("local-data");
        var windows = Map.of("LOCALAPPDATA", local.toString());
        var invalid = AssetDirectoryProbe.discover(game,
            Map.of("YSM_HOME", "relative", "LOCALAPPDATA", local.toString()), Kind.WINDOWS, null);
        check(invalid.modelsRoot() == null && Files.notExists(local)
            && invalid.diagnostics().get(0).operation().equals("SELECT"), "no fallback after invalid YSM_HOME");
        var inside = game.resolve("shared");
        check(AssetDirectoryProbe.discover(game, Map.of("YSM_HOME", inside.toString()), Kind.WINDOWS, null)
            .modelsRoot() == null && Files.notExists(inside), "game directory must remain untouched");
        checkRejectedLayouts(game, sandbox);
        checkLinkedLayouts(game, sandbox);
        var win = AssetDirectoryProbe.discover(game, windows, Kind.WINDOWS, null);
        check(win.modelsRoot() != null && Files.isSameFile(win.modelsRoot(), local.resolve("ysm/model")),
            "Windows selection " + win.diagnostics());
        var preferences = local.resolve("ysm/data");
        boolean shared = win.roots().preferencesGuard() != null;
        check(preferenceRoot(win.roots(), preferences, shared)
            && Files.isSameFile(win.roots().cacheRoot(), local.resolve("ysm/cache")), "Windows global SQLite roots");
        var data = sandbox.resolve("data");
        var cache = sandbox.resolve("cache");
        var linux = AssetDirectoryProbe.discover(game, Map.of("XDG_DATA_HOME", data.toString(),
            "XDG_CACHE_HOME", cache.toString()), Kind.LINUX, null);
        check(linux.modelsRoot() != null && Files.isSameFile(linux.modelsRoot(), data.resolve("ysm/model"))
            && preferenceRoot(linux.roots(), data.resolve("ysm/data"), shared)
            && Files.isSameFile(linux.roots().cacheRoot(), cache.resolve("ysm/cache")), "Linux data and cache roots");
        check(AssetDirectoryProbe.discover(game, Map.of("XDG_DATA_HOME", data.toString()), Kind.LINUX, null)
            .modelsRoot() == null, "incomplete XDG falls back to local");
        check(AssetDirectoryProbe.discover(game, Map.of(), Kind.MACOS, null).modelsRoot() == null,
            "unavailable native Mac directory lookup falls back to local");
        checkMacDirectories(game, sandbox, shared);
        checkAndroidDirectories(sandbox);
        var previous = Config.ENABLE_RUST_NATIVE;
        try {
            Config.ENABLE_RUST_NATIVE = false;
            var unused = sandbox.resolve("disabled-native");
            var unavailable = AssetDirectoryProbe.discover(game, Map.of("YSM_HOME", unused.toString()),
                Kind.WINDOWS, null);
            check(unavailable.roots().preferencesRoot() == null && unavailable.roots().cacheRoot() == null
                && unavailable.modelsRoot() == null && Files.notExists(unused)
                && unavailable.diagnostics().stream().anyMatch(d -> d.operation().equals("LOCK")),
                "disabled SQLite leaves the entire global layout untouched");
        } finally {
            Config.ENABLE_RUST_NATIVE = previous;
        }
        try (var files = Files.walk(sandbox)) {
            check(files.map(path -> path.getFileName().toString()).noneMatch(name -> name.startsWith(".ysm-probe-")
                || name.startsWith(".sqlite-probe-") || name.contains(".sqlite")), "probe cleanup");
        }
        check(shared == atomicPatchSupported(sandbox), "shared preference admission follows native patch capability");
        var existing = preferences.resolve("preferences-c2.sqlite");
        var upstream = preferences.resolve("preferences-c4.sqlite");
        var index = Files.createDirectories(win.roots().cacheRoot().resolve("ysmu")).resolve("catalog-c1.sqlite");
        byte[] marker = new byte[] { 4, 3, 2, 1 };
        Files.write(existing, marker);
        Files.write(upstream, marker);
        Files.write(index, marker);
        var repeated = AssetDirectoryProbe.discover(game, windows, Kind.WINDOWS, null);
        check(repeated.modelsRoot() != null && preferenceRoot(repeated.roots(), preferences, shared)
            && Arrays.equals(Files.readAllBytes(existing), marker)
            && Arrays.equals(Files.readAllBytes(upstream), marker) && Arrays.equals(Files.readAllBytes(index), marker),
            "admission never opens or changes a business database");
        if (!shared) return;
        try (var incompatible = new NativePlayerData(preferences, true)) {
            throw new AssertionError("foreign database accepted as preferences");
        } catch (IllegalStateException expected) {
            check(NativeLoader.moduleUsable("storage") && Arrays.equals(Files.readAllBytes(existing), marker),
                "incompatible content is preserved without disabling the JNI module");
        }
    }

    // AssetPathsTest.java:83-153. Reject every part of a candidate before creating any of its directories.
    private static void checkRejectedLayouts(Path game, Path sandbox) throws IOException {
        var unused = sandbox.resolve("unused-platform");
        for (String value : List.of("", "  ", game.toString())) {
            var failed = AssetDirectoryProbe.discover(game,
                Map.of("YSM_HOME", value, "LOCALAPPDATA", unused.toString()), Kind.WINDOWS, null);
            check(failed.modelsRoot() == null && !failed.diagnostics().isEmpty() && Files.notExists(unused),
                "explicit invalid root excludes every platform candidate");
        }
        var blocked = Files.createDirectory(sandbox.resolve("blocked-preferences"));
        var occupied = Files.writeString(blocked.resolve("data"), "original");
        var rejected = AssetDirectoryProbe.discover(game, Map.of("YSM_HOME", blocked.toString()), Kind.WINDOWS, null);
        check(rejected.modelsRoot() == null && Files.readString(occupied).equals("original")
            && Files.notExists(blocked.resolve("model")) && Files.notExists(blocked.resolve("cache")),
            "occupied preference path is preserved");
        var inside = game.resolve("cache-area");
        var linux = AssetDirectoryProbe.discover(game,
            Map.of("XDG_DATA_HOME", unused.toString(), "XDG_CACHE_HOME", inside.toString()), Kind.LINUX, null);
        check(linux.modelsRoot() == null && Files.notExists(unused) && Files.notExists(inside),
            "an XDG cache inside the instance blocks creation of the separate data directory");
        var invalid = AssetDirectoryProbe.discover(game, Map.of("XDG_DATA_HOME", "relative",
            "XDG_CACHE_HOME", unused.toString(), "HOME", unused.toString()), Kind.LINUX, null);
        check(invalid.modelsRoot() == null && Files.notExists(unused), "invalid XDG data never falls back to HOME");
    }

    // CacheDirectoryGuardTest.java:70-84,144-222. Only use real symbolic links where the host permits them.
    private static void checkLinkedLayouts(Path game, Path sandbox) throws IOException {
        var alias = sandbox.resolve("game-link");
        try {
            Files.createSymbolicLink(alias, game);
        } catch (IOException | UnsupportedOperationException denied) {
            System.out.println("SKIP global symbolic link checks " + denied);
            return;
        }
        var rejected = AssetDirectoryProbe.discover(game,
            Map.of("YSM_HOME", alias.resolve("absent/global").toString()), Kind.WINDOWS, null);
        check(rejected.modelsRoot() == null && Files.notExists(game.resolve("absent")) && Files.isSymbolicLink(alias),
            "a linked ancestor cannot create directories inside the instance");
        var missing = sandbox.resolve("missing-target");
        var dangling = Files.createSymbolicLink(sandbox.resolve("dangling"), missing);
        rejected = AssetDirectoryProbe.discover(game, Map.of("YSM_HOME", dangling.toString()), Kind.WINDOWS, null);
        check(rejected.modelsRoot() == null && Files.notExists(missing) && Files.isSymbolicLink(dangling),
            "a broken link is never repaired");
        var home = sandbox.resolve("linked-preferences");
        var models = Files.createDirectories(home.resolve("model"));
        var marker = Files.writeString(models.resolve("untouched"), "source");
        var preferences = Files.createSymbolicLink(home.resolve("data"), models);
        rejected = AssetDirectoryProbe.discover(game, Map.of("YSM_HOME", home.toString()), Kind.WINDOWS, null);
        check(rejected.modelsRoot() == null && Files.isSymbolicLink(preferences)
            && Files.readString(marker).equals("source") && Files.notExists(home.resolve("cache")),
            "the preference database cannot alias the model sources");
        var physical = Files.createDirectory(sandbox.resolve("physical-data"));
        var logical = Files.createSymbolicLink(sandbox.resolve("selected-data"), physical);
        var accepted = AssetDirectoryProbe.discover(game, Map.of("YSM_HOME", logical.toString()), Kind.WINDOWS, null);
        check(logical.equals(accepted.roots().dataRoot()) && Files.isSameFile(accepted.modelsRoot(), physical.resolve("model"))
            && accepted.roots().cacheRoot().equals(physical.resolve("cache").toRealPath()),
            "a legal directory link retains its configured label and pins the cache to its observed target");
    }

    // AssetPathsTest.java:155-172. An explicit override is exclusive even on a launcher with two candidates.
    private static void checkAndroidDirectories(Path sandbox) throws IOException {
        var game = Files.createDirectories(sandbox.resolve(".minecraft/versions/game"));
        var secondary = sandbox.resolve(".minecraft/ysm");
        var home = sandbox.resolve("android-home");
        var primary = AssetDirectoryProbe.discover(game, Map.of("HOME", home.toString()), Kind.ANDROID, null);
        check(primary.modelsRoot() != null && Files.isSameFile(primary.modelsRoot(), home.resolve("ysm/model"))
            && Files.notExists(secondary), "Android HOME wins without probing the secondary location");
        var invalid = AssetDirectoryProbe.discover(game, Map.of("YSM_HOME", " ", "HOME", home.toString()),
            Kind.ANDROID, null);
        check(invalid.modelsRoot() == null && Files.notExists(secondary), "Android honors an invalid explicit override");
        var blocked = Files.writeString(sandbox.resolve("android-blocked"), "original");
        var fallback = AssetDirectoryProbe.discover(game, Map.of("HOME", blocked.toString()), Kind.ANDROID, null);
        check(fallback.modelsRoot() != null && Files.isSameFile(fallback.modelsRoot(), secondary.resolve("model"))
            && Files.readString(blocked).equals("original") && !fallback.diagnostics().isEmpty(),
            "Android secondary location follows a failed primary");
        var other = sandbox.resolve("wrong/versions/game");
        check(AssetDirectoryProbe.discover(other, Map.of(), Kind.ANDROID, null).modelsRoot() == null
            && Files.notExists(sandbox.resolve("wrong")), "Android secondary location requires a .minecraft parent");
    }

    private static boolean preferenceRoot(AssetDirectoryProbe.GlobalRoots roots, Path expected, boolean shared)
        throws IOException {
        return shared ? roots.preferencesRoot() != null && Files.isSameFile(roots.preferencesRoot(), expected)
            : roots.preferencesGuard() == null;
    }

    // Independent ABI fixture in the test sandbox. Never use a user's database to discover optional symbols.
    public static boolean atomicPatchSupported(Path sandbox) throws IOException {
        try (var api = new NativePlayerData(Files.createTempDirectory(sandbox, "patch-abi-"))) {
            return api.tryPatch(new UUID(0, 0).toString(), "author/model", new byte[] { 1, 0 }, 0);
        }
    }

    private static void checkMacDirectories(Path game, Path sandbox, boolean shared) throws IOException {
        var support = sandbox.resolve("Mac-\ud83c\udf31/Application Support");
        var cache = sandbox.resolve("Mac-\ud83c\udf31/Caches");
        var paths = AssetDirectoryPlatform.decodeMacDirectories(new String[] { support.resolve("../Application Support")
            .toString(), cache.toString() });
        var mac = AssetDirectoryProbe.discover(game, Map.of(), Kind.MACOS, paths);
        check(mac.modelsRoot() != null && Files.isSameFile(mac.modelsRoot(), support.resolve("ysm/model"))
            && preferenceRoot(mac.roots(), support.resolve("ysm/data"), shared)
            && Files.isSameFile(mac.roots().cacheRoot(), cache.resolve("ysm/cache")),
            "macOS Foundation application support and cache roots");
        paths = AssetDirectoryPlatform.decodeMacDirectories(new String[] { support.toString(), null });
        mac = AssetDirectoryProbe.discover(game, Map.of(), Kind.MACOS, paths);
        check(mac.modelsRoot() != null && Files.isSameFile(mac.roots().cacheRoot(), support.resolve("ysm/cache")),
            "missing macOS Caches falls back under Application Support");
        // AssetPathsTest.java:174-190. An inaccessible returned cache is different from an absent report.
        var blocked = Files.writeString(sandbox.resolve("mac-blocked-cache"), "original");
        var other = sandbox.resolve("mac-other-support");
        mac = AssetDirectoryProbe.discover(game, Map.of(), Kind.MACOS,
            new AssetDirectoryPlatform.MacDirectories(other, blocked));
        check(mac.modelsRoot() == null && Files.notExists(other) && Files.readString(blocked).equals("original"),
            "macOS does not merge an inaccessible cache under Application Support");
        for (String[] malformed : new String[][] { null, new String[1], { "relative", null },
            { support.toString(), "relative" } }) {
            boolean rejected = false;
            try {
                AssetDirectoryPlatform.decodeMacDirectories(malformed);
            } catch (IllegalStateException expected) {
                rejected = true;
            }
            check(rejected, "invalid native macOS directory report rejected");
        }
    }

    /** PlayerPreferences.java:47-82. Run against the actual process owner's admitted directory. */
    public static void verifyGlobalPreferences(Path home) throws IOException {
        // AssetPathsTest.java:206-228. A second owner must not probe or publish a different model directory.
        Path game = home.resolveSibling("game");
        Path unused = home.resolveSibling("later-home");
        var selected = AssetDirectoryProbe.globalRoots(game, Map.of("YSM_HOME", home.toString()));
        var independent = home.resolveSibling("other-instance");
        var probe = AssetDirectoryProbe.modelsRoot(game, Map.of("YSM_HOME", independent.toString()));
        check(probe != null && Files.isSameFile(probe, independent.resolve("model")),
            "an independent probe can reopen another layout after production startup");
        var repeated = ServerModelManager.initializeModelRoots(game, Map.of("YSM_HOME", unused.toString()));
        check(selected == repeated && Files.notExists(unused)
            && Files.isSameFile(ServerModelManager.defaultModelsRoot(), home.resolve("model")),
            "reinitializing the catalog owner preserves the first admitted process layout");
        Path preferences = home.resolve("data");
        Path original = home.resolve("admitted");
        Path database = preferences.resolve("preferences-c2.sqlite");
        UUID player = UUID.randomUUID();
        try (var store = PlayerPreferences.get()) {
            if (!atomicPatchSupported(home)) {
                PlayerPreferences.configureGlobalRoot(null);
                check(Files.notExists(database), "legacy preference owner remains on the instance root");
                return;
            }
            // FileIdentity.java:5-9 is explicitly best-effort. A provider without file keys can detect
            // disappearance but cannot distinguish a replacement directory of the same type at the same path.
            boolean hasFileKey = Files.readAttributes(preferences, BasicFileAttributes.class).fileKey() != null;
            Files.move(preferences, original);
            if (hasFileKey) Files.createDirectory(preferences);
            try {
                store.readFavourites(player).join();
                throw new AssertionError("preferences opened in a substituted directory");
            } catch (CompletionException rejected) {
                check(rejected.getCause() instanceof IllegalStateException && Files.notExists(database),
                    "missing or substituted preference directory is rejected before first open");
            } finally {
                if (hasFileKey) Files.delete(preferences);
                Files.move(original, preferences);
            }
            store.writeFavourite(player, "author/model", true).join();
            check(Files.isRegularFile(database), "preferences stored under accepted YSM_HOME/data");
            try (var peer = new PlayerPreferences(preferences); var nativePeer = new NativePlayerData(preferences, true)) {
                check(peer.readFavourite(player, "author/model").join(), "second owner sees committed favourite");
                peer.writeTexture(player, "author/model", "day").join();
                check("day".equals(store.readTexture(player, "author/model").join()),
                    "first owner sees peer texture without reopening");
                check(store.readTexture(UUID.randomUUID(), "author/model").join() == null, "player isolation");
                var first = store.patchRoaming(player, "author/model", Map.of("a", 1.0));
                peer.patchRoaming(player, "author/model", Map.of("b", 2.0)).join();
                first.join();
                check(store.readRoaming(player, "author/model", Set.of("a", "b")).join()
                    .equals(Map.of("a", 1.0, "b", 2.0)), "concurrent transactional patches");
                checkStoredSelections(store, peer, nativePeer, player);
                checkInheritance(store, peer, nativePeer, player);
            }
            try {
                PlayerPreferences.configureGlobalRoot(null);
                throw new AssertionError("active SQLite owner switched to the local root");
            } catch (IllegalStateException expected) {
                check(store == PlayerPreferences.get(), "active preference owner stays on the admitted root");
            }
        }
    }

    private static void checkStoredSelections(PlayerPreferences store, PlayerPreferences peer, NativePlayerData nativePeer,
        UUID player) {
        var unaddressed = new LocalSelection("author/model", "ysmu:legacy", "day", "");
        store.writeSelection(player, unaddressed).join();
        check(peer.readSelection(player).join().location().isEmpty(),
            "no catalog location is invented for an unaddressed local model");
        var legacyPlayer = UUID.randomUUID();
        nativePeer.put(legacyPlayer.toString(), 2, "", new byte[] { 1, 0, 3, 'a', '/', 'b', 0, 0 }, 1, false);
        var legacy = store.readSelection(legacyPlayer).join();
        check(legacy.identity().equals("a/b") && legacy.location().isEmpty(),
            "deployed selection without address remains readable");
        int limit = 1024 * 1024;
        String prefix = "global:";
        String address = prefix + "x".repeat(limit - prefix.length());
        var selected = new LocalSelection("author/model", "ysmu:legacy", "day", address);
        peer.writeSelection(player, selected).join();
        check(store.readSelection(player).join().location().equals(address), "1 MiB selection address and metadata");
        try {
            peer.writeSelection(player, new LocalSelection("author/model", "", "", "x".repeat(limit - 1) + "\u540d"));
            throw new AssertionError("oversized UTF-8 address accepted");
        } catch (IllegalArgumentException expected) {
            check(store.readSelection(player).join().location().equals(address),
                "oversized UTF-8 selection leaves committed row intact");
        }
    }

    private static void checkInheritance(PlayerPreferences store, PlayerPreferences peer, NativePlayerData nativePeer,
        UUID player) {
        var accepted = store.patchRoaming(player, "author/window", Map.of("kept", 1.0));
        var rejected = store.patchRoaming(player, "author/window", Map.of("kept", Double.NaN));
        accepted.join();
        check(rejected.isCompletedExceptionally()
            && peer.readRoaming(player, "author/window", Set.of("kept")).join().equals(Map.of("kept", 1.0)),
            "invalid delta cannot replace or abort an accepted patch");
        String family = "author/versioned";
        store.writeRoaming(player, family, Map.of("kept", -1.0)).join();
        for (int i = 0; i < 70; i++)
            store.writeRoaming(player, family + "@1.0." + i, Map.of("kept", (double) i)).join();
        store.writeRoaming(player, family + "@1.0.69+b", Map.of("kept", 70.0, "removed", 1.0)).join();
        store.writeRoaming(player, family + "@2.0.0", Map.of("kept", 100.0)).join();
        var target = family + "@1.1.0";
        check(peer.restoreRoaming(player, target, Set.of("kept")).join().equals(Map.of("kept", 70.0))
            && store.readRoaming(player, target, Set.of("kept", "removed")).join().equals(Map.of("kept", 70.0)),
            "paged donor lookup selects the latest lower SemVer and filters removed fields");
        check(peer.restoreRoaming(player, family + "@0.1.0", Set.of("kept")).join().equals(Map.of("kept", -1.0)),
            "unversioned family is the final donor fallback");
        var bad = new byte[] { 1, 1 };
        nativePeer.put(player.toString(), 0, "author/damaged", bad, 1, false);
        try {
            peer.patchRoaming(player, "author/damaged", Map.of("x", 1.0)).join();
            throw new AssertionError("malformed roaming payload replaced");
        } catch (CompletionException expected) {
            check(Arrays.equals(bad, nativePeer.read(player.toString(), 0, "author/damaged")),
                "a failed patch leaves the damaged row untouched");
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        System.out.println("PASS " + label);
    }
}
