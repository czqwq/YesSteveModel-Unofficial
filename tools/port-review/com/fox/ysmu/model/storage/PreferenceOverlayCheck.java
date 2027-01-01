package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import com.fox.ysmu.model.storage.PlayerPreferences.LocalSelection;
import com.fox.ysmu.nativebridge.NativePlayerData;

/** StorageWriteBufferTest.java:195-249,284-359,458-474. Run in GlobalCacheCheck's isolated current JVM. */
final class PreferenceOverlayCheck {

    private static final UUID PLAYER = new UUID(0, 7);
    private static final UUID OTHER = new UUID(0, 8);
    private static final String MODEL = "author/model@1.0.0";
    private static final String CLEARED = "author/cleared@1.0.0";
    private static final Set<String> FIELDS = Set.of("x", "y", "z");
    private static int passed;

    private PreferenceOverlayCheck() {}

    static void run(Path base) throws IOException {
        // A regular file in place of a new directory makes the real storage owner fail before its first open.
        // Only this fixture's marker is removed. There is no open database or directory guard to invalidate.
        Path root = Files.createFile(base.resolve("failed-preferences"));
        try (var store = new PlayerPreferences(root)) {
            failWrites(store);
            Files.delete(root);
            try (var peer = new PlayerPreferences(root)) {
                recover(store, peer);
            }
        }
        try (var reopened = new PlayerPreferences(root)) {
            check(reopened.readRoaming(PLAYER, "author/uncommitted", FIELDS).join() == null,
                "closing discards remaining failed values without replay");
            admission(reopened);
        }
        eviction(Files.createFile(base.resolve("bounded-failures")));
        selectionRows(Files.createDirectory(base.resolve("selection-rows")));
        System.out.println("PREFERENCE_OVERLAY_RESULT pass=" + passed + " fail=0");
    }

    // PlayerPreferencesTest.java:341-364,384-415. Insert structurally valid legacy blobs through the JNI
    // owner to exercise Java's business validation and its preflight against the actual stored value.
    private static void selectionRows(Path root) {
        try (var raw = new NativePlayerData(root); var store = new PlayerPreferences(root)) {
            String legacy = "ysmu:_name_416c6578";
            String texture = legacy + "/skin";
            String hash = "hash:" + "a".repeat(64);
            raw.put(PLAYER.toString(), 2, "", selectionBytes(hash, texture, legacy), 1, false);
            var old = store.readSelection(PLAYER).join();
            check(hash.equals(old.identity()) && legacy.equals(old.location()) && texture.equals(old.texture()),
                "deployed internal resource and full texture names stay readable");
            var valid = new LocalSelection(MODEL, "", "day", "local:folder/\u6a21\u578b");
            store.writeSelection(PLAYER, valid).join();
            check(valid.location().equals(store.readSelection(PLAYER).join().location()),
                "a valid catalog position can replace a legacy resource name");
            int index = 0;
            for (var bytes : new byte[][] {
                selectionBytes("owner/item@1.2.03", "", "global:model"),
                selectionBytes("default", "day", ""),
                selectionBytes(MODEL, "", "local:"),
                selectionBytes(MODEL, "", "builtin:folder/../model"),
                selectionBytes(MODEL, "", "ysmu:") }) {
                var player = new UUID(1, ++index);
                raw.put(player.toString(), 2, "", bytes, 1, false);
                invalidContent(store.readSelection(player));
                invalidContent(store.writeSelection(player, valid));
                check(valid.identity().equals(store.readSelection(player).join().identity()),
                    "a failed replacement is visible to the same owner");
                invalidContent(store.writeSelection(player, valid));
                check(Arrays.equals(bytes, raw.read(player.toString(), 2, "")),
                    "a failed value cannot hide a malformed physical selection during preflight");
            }
            modelKeys(store, raw);
            damagedDonor(store, raw);
        }
    }

    // PlayerPreferencesTest.java:259-278. Neither an older version nor an ordinary replacement may
    // silently cover an unreadable donor. An explicit clear is allowed to repair it.
    private static void damagedDonor(PlayerPreferences store, NativePlayerData raw) {
        String old = "owner/bad@1.0.0";
        String donor = "owner/bad@1.1.0";
        String next = "owner/bad@1.2.0";
        store.writeRoaming(PLAYER, old, Map.of("x", 1.0)).join();
        byte[] nonFinite = { 1, 1, 1, 'x', 0x7f, (byte) 0x80, 0, 0 };
        raw.put(PLAYER.toString(), 0, donor, nonFinite, 1, false);
        invalidContent(store.restoreRoaming(PLAYER, next, FIELDS));
        check(raw.read(PLAYER.toString(), 0, next) == null, "an unreadable donor never fills a new version");
        invalidContent(store.writeRoaming(PLAYER, donor, Map.of("x", 9.0)));
        check(Arrays.equals(nonFinite, raw.read(PLAYER.toString(), 0, donor)), "replacement preserves damaged fields");
        store.writeRoaming(PLAYER, donor, Map.of()).join();
        check(store.restoreRoaming(PLAYER, next, FIELDS).join().isEmpty()
            && store.readRoaming(PLAYER, old, FIELDS).join().equals(Map.of("x", 1.0)),
            "explicit clear repairs the donor and its empty scope blocks an older version");
    }

    // PlayerPreferences.java:138-179,306-315 and NativePlayerData.java:285-297. An invalid version in
    // the same family would otherwise be inserted by a restore and block the next valid donor scan.
    private static void modelKeys(PlayerPreferences store, NativePlayerData raw) {
        String invalid = "owner/item@1.02.0";
        invalidContent(store.restoreRoaming(OTHER, invalid, FIELDS));
        invalidContent(store.writeRoaming(OTHER, invalid, Map.of()));
        invalidContent(store.patchRoaming(OTHER, invalid, Map.of("x", 5.0)));
        check(raw.read(OTHER.toString(), 0, invalid) == null, "refused identities never create a scope");
        store.writeRoaming(OTHER, "owner/item@1.2.0-alpha.2", Map.of("x", 2.0)).join();
        store.writeRoaming(OTHER, "owner/item@1.2.0-alpha.10", Map.of("x", 10.0)).join();
        store.writeRoaming(OTHER, "owner/item@1.2.0+a", Map.of("x", 20.0)).join();
        check(store.restoreRoaming(OTHER, "owner/item@1.2.0+b", FIELDS).join().equals(Map.of("x", 10.0)),
            "numeric prerelease order wins and a different build of the same version is never lower");
        check(store.restoreRoaming(OTHER, "default", FIELDS).join().isEmpty(),
            "the intrinsic role still owns a roaming scope");
        invalidContent(store.writeFavourite(OTHER, "default", true));
        invalidContent(store.writeTexture(OTHER, "default", "day"));
        check(raw.read(OTHER.toString(), 1, "default") == null && raw.read(OTHER.toString(), 3, "default") == null,
            "only ordinary model identities may own favourites and textures");
        raw.put(OTHER.toString(), 1, invalid, new byte[] { 0 }, 1, false);
        invalidContent(store.readFavourites(OTHER));
    }

    private static byte[] selectionBytes(String identity, String texture, String location) {
        var id = identity.getBytes(StandardCharsets.UTF_8);
        var skin = texture.getBytes(StandardCharsets.UTF_8);
        var address = location.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(9 + id.length + skin.length + address.length)
            .put((byte) 1)
            .putShort((short) id.length)
            .put(id)
            .putShort((short) skin.length)
            .put(skin)
            .putInt(address.length)
            .put(address)
            .array();
    }

    private static void invalidContent(CompletableFuture<?> operation) {
        try {
            operation.join();
            throw new AssertionError("invalid preference content accepted");
        } catch (CompletionException failure) {
            if (!(failure.getCause() instanceof IllegalArgumentException)) throw failure;
        }
    }

    private static void failWrites(PlayerPreferences store) {
        failed(store.patchRoaming(PLAYER, MODEL, Map.of("x", 1.0, "y", 2.0)));
        failed(store.patchRoaming(PLAYER, MODEL, Map.of("x", 0.1)));
        failed(store.readRoaming(PLAYER, MODEL, FIELDS)); // patches need a successful base read
        failed(store.writeRoaming(PLAYER, CLEARED, Map.of("x", 3.0)));
        failed(store.writeRoaming(PLAYER, CLEARED, Map.of()));
        check(store.restoreRoaming(PLAYER, CLEARED, FIELDS).join().isEmpty(), "clear replaces an older failed row");
        failed(store.writeRoaming(PLAYER, "author/new@1.0.0+b", Map.of("x", 7.0, "y", 5.0)));
        failed(store.patchRoaming(PLAYER, "author/new@1.0.0+b", Map.of("x", 8.0)));
        failed(store.writeRoaming(OTHER, "author/new@1.5.0", Map.of("x", 99.0)));
        failed(store.writeRoaming(PLAYER, "author/uncommitted", Map.of("x", 6.0)));
        failed(store.writeRoaming(PLAYER, "author/fallback", Map.of("x", 4.0)));
        failed(store.patchRoaming(PLAYER, "author/fallback@2.0.0", Map.of()));
        failed(store.writeFavourite(PLAYER, MODEL, true));
        failed(store.writeFavourite(PLAYER, CLEARED, false));
        failed(store.writeTexture(PLAYER, MODEL, "night"));
        failed(store.writeSelection(PLAYER, new LocalSelection(MODEL, "", "night", "")));
        check(store.readFavourite(PLAYER, MODEL).join() && "night".equals(store.readTexture(PLAYER, MODEL).join())
            && MODEL.equals(store.readSelection(PLAYER).join().identity()),
            "full values survive an unavailable database");
    }

    private static void recover(PlayerPreferences store, PlayerPreferences peer) {
        peer.writeRoaming(PLAYER, MODEL, Map.of("x", 9.0, "z", 10.0)).join();
        peer.writeRoaming(PLAYER, CLEARED, Map.of("y", 20.0)).join();
        peer.writeRoaming(PLAYER, "author/new@1.0.0+a", Map.of("x", 1.0)).join();
        peer.writeFavourite(PLAYER, CLEARED, true).join();
        peer.writeFavourite(PLAYER, "author/third", true).join();
        var old = store.readRoaming(PLAYER, MODEL, FIELDS).join();
        check(old.equals(Map.of("x", (double) 0.1f, "y", 2.0, "z", 10.0)), "failed patches merge over peer fields");
        check(store.readRoaming(OTHER, MODEL, FIELDS).join() == null, "failed writes stay UUID-scoped");
        check(store.restoreRoaming(PLAYER, "author/model@2.0.0", FIELDS).join().equals(old),
            "a donor patch uses the current database for unmodified names");
        check(store.restoreRoaming(PLAYER, "author/new@2.0.0", Set.of("x")).join().equals(Map.of("x", 8.0))
            && peer.readRoaming(PLAYER, "author/new@2.0.0", FIELDS).join().equals(Map.of("x", 8.0)),
            "new failed donor beats an older ASCII build and inherits only the requested layout");
        check(store.restoreRoaming(PLAYER, "author/fallback@1.0.0", FIELDS).join().equals(Map.of("x", 4.0)),
            "unversioned donor can come from the overlay");
        check(store.restoreRoaming(PLAYER, "author/fallback@2.0.0", FIELDS).join().isEmpty()
            && peer.readRoaming(PLAYER, "author/fallback@2.0.0", FIELDS).join() == null,
            "even an empty failed patch establishes a local scope and suppresses filling it");
        check(store.restoreRoaming(PLAYER, "author/cleared@2.0.0", FIELDS).join().isEmpty(),
            "a failed clear remains an explicit empty donor");
        store.patchRoaming(PLAYER, CLEARED, Map.of("x", 1.0)).join();
        check(store.readRoaming(PLAYER, CLEARED, FIELDS).join().equals(Map.of("x", 1.0))
            && peer.readRoaming(PLAYER, CLEARED, FIELDS).join().equals(Map.of("x", 1.0, "y", 20.0)),
            "a new patch follows the local clear without retrying it against the peer");
        store.writeRoaming(PLAYER, CLEARED, Map.of()).join();
        peer.patchRoaming(PLAYER, CLEARED, Map.of("z", 4.0)).join();
        check(store.readRoaming(PLAYER, CLEARED, FIELDS).join().equals(Map.of("z", 4.0)),
            "a committed replacement retires the failed clear");
        store.patchRoaming(PLAYER, MODEL, Map.of("y", 3.0)).join();
        check(peer.readRoaming(PLAYER, MODEL, FIELDS).join().equals(Map.of("x", 9.0, "y", 3.0, "z", 10.0)),
            "committing y never retries failed x");
        peer.patchRoaming(PLAYER, MODEL, Map.of("y", 4.0, "z", 5.0)).join();
        check(store.readRoaming(PLAYER, MODEL, FIELDS).join().equals(Map.of("x", (double) 0.1f, "y", 4.0, "z", 5.0))
            && old.get("y") == 2.0, "only the newly committed field leaves the patch and old snapshots stay stable");
        store.patchRoaming(PLAYER, MODEL, Map.of("x", 6.0)).join();
        peer.patchRoaming(PLAYER, MODEL, Map.of("x", 7.0)).join();
        check(store.readRoaming(PLAYER, MODEL, FIELDS).join().get("x") == 7.0, "last patch field retired");
        check(store.readFavourites(PLAYER).join().equals(Set.of(MODEL, "author/third")),
            "listing applies failed additions and removals");
        store.writeFavourite(PLAYER, MODEL, false).join();
        store.writeTexture(PLAYER, MODEL, "day").join();
        store.writeSelection(PLAYER, new LocalSelection(CLEARED, "", "day", "")).join();
        check(!store.readFavourite(PLAYER, MODEL).join() && "day".equals(store.readTexture(PLAYER, MODEL).join())
            && CLEARED.equals(store.readSelection(PLAYER).join().identity()),
            "successful scalar writes retire failures");
    }

    private static void admission(PlayerPreferences store) {
        CompletableFuture<Void> first;
        // A patch takes this monitor before it can consume its window, so the capacity boundary is deterministic.
        synchronized (store) {
            first = store.patchRoaming(PLAYER, MODEL, Map.of("x", 0.0));
            check(store.patchRoaming(PLAYER, MODEL, Map.of("x", Double.NaN)).isCompletedExceptionally(),
                "invalid input consumes no capacity");
            for (int i = 1; i < 256; i++) {
                if (first != store.patchRoaming(PLAYER, MODEL, Map.of("x", (double) i)))
                    throw new AssertionError("patch was not admitted");
            }
            check(store.patchRoaming(PLAYER, MODEL, Map.of("x", 256.0)).isCompletedExceptionally()
                && store.writeRoaming(PLAYER, MODEL, Map.of()).isCompletedExceptionally()
                && store.readRoaming(PLAYER, MODEL, FIELDS).isCompletedExceptionally(),
                "full ingress rejects all kinds");
        }
        first.join();
        check(store.readRoaming(PLAYER, MODEL, FIELDS).join().get("x") == 255.0,
            "slots returned and refused writes never override accepted values");
        CompletableFuture<Map<String, Double>> before;
        CompletableFuture<Map<String, Double>> cleared;
        synchronized (store) {
            var receipt = store.patchRoaming(PLAYER, MODEL, Map.of("x", 3.0));
            check(receipt.cancel(false), "pending receipt cancelled");
            var next = store.patchRoaming(PLAYER, MODEL, Map.of("z", 1.0));
            check(!next.isDone(), "a subsequent patch receives a live receipt");
            check(store.restoreRoaming(PLAYER, "author/model@3.0.0", FIELDS).cancel(false),
                "pending restoration cancelled");
            before = store.readRoaming(PLAYER, MODEL, FIELDS);
            store.writeRoaming(PLAYER, MODEL, Map.of());
            cleared = store.readRoaming(PLAYER, MODEL, FIELDS);
            store.patchRoaming(PLAYER, MODEL, Map.of("y", 8.0));
        }
        check(before.join().get("x") == 3.0 && before.join().get("z") == 1.0 && cleared.join().isEmpty()
            && store.readRoaming(PLAYER, MODEL, FIELDS).join().equals(Map.of("y", 8.0)),
            "reads and clear preserve FIFO positions even after the caller cancelled its write receipt");
        check(store.readRoaming(PLAYER, "author/model@3.0.0", FIELDS).join() == null,
            "a cancelled restore does not leave a filled scope");
    }

    private static void eviction(Path root) throws IOException {
        try (var store = new PlayerPreferences(root)) {
            for (int i = 0; i < 258; i++) failed(store.writeRoaming(PLAYER, "owner/item" + i, Map.of("x", (double) i)));
            Files.delete(root);
            check(store.readRoaming(PLAYER, "owner/item1", FIELDS).join() == null
                && store.readRoaming(PLAYER, "owner/item2", FIELDS).join().equals(Map.of("x", 2.0))
                && store.readRoaming(PLAYER, "owner/item257", FIELDS).join().equals(Map.of("x", 257.0)),
                "the 256 newest failed keys remain, with no replay");
        }
    }

    private static void failed(CompletableFuture<?> operation) {
        try {
            operation.join();
            throw new AssertionError("operation unexpectedly accessed an unavailable database");
        } catch (CompletionException failure) {
            if (!(failure.getCause() instanceof IllegalStateException)) throw failure;
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++;
    }
}
