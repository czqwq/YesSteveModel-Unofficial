package com.fox.ysmu.model.preview;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HexFormat;

import org.apache.commons.codec.digest.Blake3;

import com.fox.ysmu.diagnostics.ResourceTraceCheck;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.DirectoryAccess.ObservedDirectory;

/** GlobalCacheCheck invokes this in a fresh game directory with the actual SQLite indexes open. */
public final class GlobalPreviewCheck {

    private static final PreviewKey KEY = new PreviewKey("fixture", "o:face:77");
    private static final String NAME = KEY.cacheName();
    private static final String VERSION = GlobalCache.FORMAT;
    private static final int RED = 0xffc00042;
    private static final int BLUE = 0xff0590ff;
    private static final int GREEN = 0xff6bad14;
    private static int passed;

    private GlobalPreviewCheck() {}

    public static void runFallback() throws IOException {
        check(!GlobalCache.enabled(), "legacy ABI leaves the shared indexes disabled");
        var catalog = CatalogLocation.parse("global:fixture");
        var server = PreviewStore.server().forCatalog(catalog);
        var remote = PreviewStore.client(true, catalog);
        try (var staged = server.stage(KEY, png(RED))) {
            check(staged.commit(() -> true), "legacy catalog staging");
        }
        remote.accept(KEY, png(BLUE), () -> true);
        check(color(PreviewStore.client(false, catalog)) == RED && color(remote) == BLUE,
            "legacy ABI isolates catalog and remote previews");
        check(color(new PreviewStore(ServerModelManager.CACHE_SERVER.resolve("previews"))) == RED
            && color(new PreviewStore(ServerModelManager.CACHE_CLIENT.resolve("previews"))) == BLUE,
            "legacy ABI uses existing instance files");
        System.out.println("GLOBAL_PREVIEW_FALLBACK_RESULT pass=" + passed + " fail=0");
    }

    public static void run(ObservedDirectory root) throws IOException {
        check(GlobalCache.enabled(), "shared preview indexes available");
        var catalog = CatalogLocation.parse("global:fixture");
        var local = PreviewStore.client(false, CatalogLocation.parse("local:fixture"));
        var builtin = PreviewStore.client(false, CatalogLocation.BUILTIN_DEFAULT);
        var server = PreviewStore.server().forCatalog(catalog);
        var global = PreviewStore.client(false, catalog);
        var remote = PreviewStore.client(true, catalog);
        check(!local.remote() && !builtin.remote() && !global.remote() && remote.remote()
            && PreviewStore.client(true, null) == remote && PreviewStore.client(false, null) == local,
            "connection ownership precedes the advertised location");
        var instanceServer = ServerModelManager.CACHE_SERVER.resolve("previews");
        var instanceClient = ServerModelManager.CACHE_CLIENT.resolve("previews");
        check(Files.notExists(instanceServer.resolve(NAME)) && Files.notExists(instanceClient.resolve(NAME)),
            "isolated instance directories");
        local.accept(KEY, png(RED), () -> true);
        check(color(PreviewStore.server()) == RED && color(builtin) == RED,
            "generated local and builtin previews use the instance catalog");
        // Simulate a pre-upgrade mixed client file. Its origin is unknowable and cannot qualify a remote hit.
        new PreviewStore(instanceClient).embedded(KEY, png(RED));
        check(global.read(KEY) == null && remote.read(KEY) == null
            && !GlobalCache.contains(Role.CATALOG, GlobalCache.CATALOG_PREVIEW, NAME, VERSION)
            && !GlobalCache.contains(Role.REMOTE, GlobalCache.REMOTE_PREVIEW, NAME, VERSION),
            "neither instance image leaks to a shared store");

        server.embedded(KEY, png(GREEN));
        check(color(global) == GREEN && remote.read(KEY) == null, "global catalog thumbnail only");
        remote.accept(KEY, png(BLUE), () -> true);
        check(color(PreviewStore.client()) == BLUE && color(server) == GREEN && color(local) == RED,
            "same container can have distinct catalog, remote and instance images");
        var alias = new PreviewKey("different/location", KEY.signature());
        check(Arrays.equals(remote.read(KEY), remote.read(alias))
            && remote.read(new PreviewKey("fixture", "o:face:78")) == null,
            "the container, not the model address, selects the preview");
        check(!GlobalCache.contains(Role.REMOTE, GlobalCache.REMOTE_MODEL, NAME, VERSION)
            && !GlobalCache.contains(Role.CATALOG, "sources", NAME, VERSION),
            "previews never populate content or inventory keys");

        var indexRoot = DirectoryAccess.ensureDirectory(root.label().resolve("ysmu"));
        try (var index = new NativeCacheIndex(indexRoot, Role.REMOTE)) {
            var before = index.lookup(GlobalCache.REMOTE_PREVIEW, NAME, VERSION);
            remote.accept(KEY, png(BLUE), () -> true);
            check(before != null && before.equals(index.lookup(GlobalCache.REMOTE_PREVIEW, NAME, VERSION)),
                "reusing a display preview does not retire the existing object");
            var file = indexRoot.label().resolve("remote").resolve(before.instance());
            // PreviewStoreTest.java:47-73. The SQLite row and the standalone PNG are independent.
            byte[] expected = png(BLUE);
            check(before.size() == expected.length && Arrays.equals(expected, Files.readAllBytes(file))
                && before.digest().equals(HexFormat.of().formatHex(Blake3.initHash().update(expected).doFinalize(32))),
                "shared index hashes exactly the encoded image with BLAKE3");
            var changed = expected.clone();
            changed[changed.length - 1] ^= 1;
            Files.write(file, changed);
            check(remote.read(KEY) == null && remote.readEncodedForTransfer(KEY) == null
                && before.equals(index.lookup(GlobalCache.REMOTE_PREVIEW, NAME, VERSION))
                && Arrays.equals(changed, Files.readAllBytes(file)), "digest mismatch leaves qualification and file intact");
            Files.write(file, new byte[0]);
            check(remote.read(KEY) == null && remote.readEncodedForTransfer(KEY) == null,
                "an empty indexed image is absent for both display and transfer");
            Files.write(file, expected);
            check(Arrays.equals(remote.readEncodedForTransfer(KEY), expected),
                "restored bytes still match the original observation");
            var saved = Files.move(file, file.resolveSibling("held-preview"));
            try {
                var invalid = Files.createDirectory(file);
                try {
                    check(remote.read(KEY) == null, "an optional image probe treats an access fault as a miss");
                    try {
                        remote.readEncodedForTransfer(KEY);
                        throw new AssertionError("an access fault was advertised as a missing image");
                    } catch (IOException accessFailure) {
                        check(before.equals(index.lookup(GlobalCache.REMOTE_PREVIEW, NAME, VERSION)),
                            "a transfer reports an access fault without retiring the row");
                    }
                } finally {
                    Files.delete(invalid);
                }
            } finally {
                Files.move(saved, file);
            }
        }
        remote.accept(KEY, png(GREEN), () -> false);
        check(color(remote) == BLUE, "retired card cannot publish");
        try (var staged = server.stage(KEY, png(BLUE))) {
            check(color(global) == GREEN && !staged.commit(() -> false), "management upload remains staged");
        }
        check(color(global) == GREEN, "rejected replacement preserves committed image");
        try (var staged = server.stage(KEY, png(BLUE))) {
            check(staged.commit(() -> true), "current upload committed");
        }
        check(color(global) == BLUE && color(local) == RED && color(new PreviewStore(instanceClient)) == RED,
            "shared replacement is visible without rewriting instance files");
        check(Arrays.equals(server.readEncodedForTransfer(KEY), global.read(KEY)),
            "the server transfers the committed PNG without its cache header");

        check(Arrays.equals(GlobalCache.read(Role.REMOTE, GlobalCache.REMOTE_PREVIEW, NAME, VERSION, 4096), png(BLUE)),
            "shared previews store the standalone PNG without the instance header");
        var notPng = new byte[64];
        damaged(remote, notPng, "correct digest but invalid PNG");
        check(Arrays.equals(remote.readEncodedForTransfer(KEY), notPng),
            "encoded transfer defers media parsing to the recipient");
        remote.accept(KEY, png(GREEN), () -> true);
        check(color(remote) == GREEN && color(global) == BLUE && color(local) == RED,
            "an ordinary image repairs the damaged remote entry only");
        ResourceTraceCheck.sharedPreview();
        System.out.println("GLOBAL_PREVIEW_RESULT pass=" + passed + " fail=0");
    }

    private static void damaged(PreviewStore store, byte[] bytes, String label) throws IOException {
        check(GlobalCache.publishBytes(Role.REMOTE, GlobalCache.REMOTE_PREVIEW, NAME, VERSION, bytes)
            && store.read(KEY) == null, label);
    }

    private static int color(PreviewStore store) throws IOException {
        var image = store.readImage(KEY);
        if (image == null) throw new AssertionError("Expected preview");
        try {
            return image.getRGB(0, 0);
        } finally {
            image.flush();
        }
    }

    private static byte[] png(int color) throws IOException {
        var image = new BufferedImage(3, 5, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, color);
        return PreviewStore.encode(image);
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++;
    }
}
