package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;

import com.fox.ysmu.command.CacheCommand;
import com.fox.ysmu.model.format.CacheInventoryCheck;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.format.ModelIndexCache.Scanner;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.storage.CacheMaintenance.Status;

/** Never opens the user's cache or invokes the physical-process initializer. */
public final class CacheMaintenanceCheck {

    private static int passed;
    private static final long NOW = 2_000_000;

    public static void main(String[] args) throws Exception {
        Path base = Files.createTempDirectory("ysmu-cache-maintenance-");
        try {
            check(CacheMaintenance.INTERVAL == 72 * 3600, "72 h in UTC");
            check(Arrays.equals(CacheCommand.suggestions(new String[] { "cache", "" }),
                new String[] { "prune-next" }), "prune-next suggestions");
            check(Arrays.equals(CacheCommand.suggestions(new String[] { "cache", "prune-next", "" }),
                new String[] { "all" }), "all suggestions");
            check(CacheCommand.suggestions(new String[] { "cache", "other", "" }).length == 0,
                "unknown subcommand");
            cadence(base.resolve("cadence"));
            qualification(base.resolve("qualification"));
            supersession(base.resolve("supersession"));
            malformed(base.resolve("malformed"));
            passed += CacheInventoryCheck.run(base.resolve("discovery"));
            retired(base.resolve("retired"));
            System.out.println("CACHE_MAINTENANCE_RESULT pass=" + passed + " fail=0");
        } finally {
            try (var files = Files.walk(base)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }

    private static CacheMaintenance owner(Path root, long seconds) throws IOException {
        return new CacheMaintenance(root, Clock.fixed(Instant.ofEpochSecond(seconds), ZoneOffset.UTC));
    }

    private static int unexpected() {
        throw new AssertionError("Unexpected cleanup");
    }

    private static void cadence(Path root) throws IOException {
        try (var initial = owner(root, NOW)) {
            var result = initial.attempt(true, () -> 3);
            check(result.status() == Status.RECORDED && result.removed() == 3, "first eligible scan");
            check(initial.attempt(true, CacheMaintenanceCheck::unexpected).status() == Status.ALREADY_ATTEMPTED,
                "one attempt per process");
        }
        for (long time : new long[] { -1, NOW - 1, NOW, NOW + CacheMaintenance.INTERVAL - 1 }) {
            try (var early = owner(root, time)) {
                check(early.attempt(true, CacheMaintenanceCheck::unexpected).status() == Status.NOT_DUE,
                    "not due at " + time);
            }
        }
        try (var due = owner(root, NOW + CacheMaintenance.INTERVAL)) {
            check(due.attempt(true, () -> 0).status() == Status.RECORDED, "due exactly 72 h later");
            due.reset().join();
            check(due.attempt(true, CacheMaintenanceCheck::unexpected).status() == Status.ALREADY_ATTEMPTED,
                "reset cannot clean the running process");
        }
        try (var next = owner(root, NOW + CacheMaintenance.INTERVAL + 1)) {
            check(next.attempt(true, () -> 1).status() == Status.RECORDED, "durable reset bypasses interval");
        }
    }

    private static void qualification(Path root) throws IOException {
        try (var invalid = owner(root, NOW)) {
            check(invalid.attempt(false, CacheMaintenanceCheck::unexpected).status() == Status.INCOMPLETE_OBSERVATION,
                "missing observation or unpublished index");
            check(invalid.attempt(true, CacheMaintenanceCheck::unexpected).status() == Status.ALREADY_ATTEMPTED,
                "ordinary reload cannot qualify a failed startup");
        }
        try (var peer = owner(root, NOW);
            var channel = FileChannel.open(root.resolve("maintenance.lock"), StandardOpenOption.WRITE);
            var admission = channel.lock(0, 1, false)) {
            check(peer.attempt(true, CacheMaintenanceCheck::unexpected).status() == Status.PEER_PRESENT,
                "competing process admission");
        }
        try (var failed = owner(root, NOW)) {
            try {
                failed.attempt(true, () -> { throw new IOException("injected deletion failure"); });
                throw new AssertionError("failed cleanup advanced the date");
            } catch (IOException expected) {
                check(!Files.exists(root.resolve("maintenance")), "incomplete scans never advance UTC");
            }
        }
        try (var retry = owner(root, NOW)) {
            check(retry.attempt(true, () -> 2).status() == Status.RECORDED, "retry next startup");
        }
    }

    private static void supersession(Path root) throws IOException {
        try (var startup = owner(root, NOW)) {
            startup.reset().join();
            check(startup.attempt(true, CacheMaintenanceCheck::unexpected).status() == Status.RESET_AFTER_STARTUP,
                "request during discovery waits for the next process");
        }
        try (var inFlight = owner(root, NOW)) {
            var result = inFlight.attempt(true, () -> {
                inFlight.reset().join();
                return 1;
            });
            check(result.status() == Status.COMPLETION_SUPERSEDED && result.removed() == 1,
                "a later request wins even after acceptance");
        }
        try (var next = owner(root, NOW)) {
            check(next.attempt(true, () -> 0).status() == Status.RECORDED, "superseded date stays cleared");
        }
    }

    private static void malformed(Path root) throws IOException {
        Files.createDirectories(root);
        Path invalid = Files.writeString(root.resolve("maintenance"), "truncated");
        try (var owner = owner(root, NOW)) {
            check(owner.attempt(true, CacheMaintenanceCheck::unexpected).status() == Status.NO_STARTUP_SNAPSHOT,
                "corrupt state");
            try {
                owner.reset().join();
                throw new AssertionError("reset silently replaced invalid state");
            } catch (CompletionException expected) {
                check(Files.readString(invalid).equals("truncated"), "corrupt state left intact");
            }
        }
    }

    private static void retired(Path root) throws IOException {
        Path server = Files.createDirectories(root.resolve("server"));
        Path custom = Files.createDirectories(root.resolve("custom"));
        String old = "1".repeat(32);
        String live = "a".repeat(32);
        String active = "b".repeat(32);
        String oldSync = "c".repeat(32);
        String unknown = "d".repeat(32);
        Path user = Files.writeString(server.resolve(unknown), "unknown");
        Path temp = Files.writeString(server.resolve("unrelated.tmp"), "unowned");
        Path password = Files.writeString(server.resolve("PASSWORD"), "unowned");
        Files.writeString(server.resolve(old), "old");
        Files.writeString(server.resolve(live), "current");
        Files.writeString(server.resolve(active), "runtime");
        var failing = Files.createDirectory(server.resolve(oldSync));
        var index = new ModelIndexCache(server, "test", "key", "password");
        for (String name : new String[] { old, live, active }) {
            Path file = Files.writeString(custom.resolve(name + ".ysm"), name);
            index.record(ModelIndexCache.Source.of(Scanner.LEGACY_YSM, custom, file), name, model(name),
                name.equals(old) ? new OpenYsmSyncInfo(name, oldSync, 0, 1, 32, false) : null);
        }
        check(index.entryCount() == 3 && index.save(), "first reference publication");
        index.load();
        index.complete(Scanner.LEGACY_YSM, "custom");
        index.record(ModelIndexCache.Source.of(Scanner.LEGACY_YSM, custom, custom.resolve(live + ".ysm")),
            live, model(live), null);
        check(index.save(), "live reload retires old payloads");
        index.load();
        check(index.save() && Files.exists(server.resolve(old)), "retirement survives further reloads");
        var current = Map.of("live", model(active.toUpperCase(Locale.ROOT)));
        try (var interrupted = owner(root, NOW)) {
            try {
                interrupted.attempt(true, () -> ModelIndexCache.pruneRetiredCaches(server, current, Map.of()));
                throw new AssertionError("retired directory should fail cleanup");
            } catch (IOException expected) {
                check(Files.isDirectory(failing) && !Files.exists(server.resolve(old)),
                    "partial deletion retains directory and retires the page");
                check(!Files.exists(root.resolve("maintenance")), "partial deletion preserves interval");
            }
        }
        Files.delete(failing);
        Files.writeString(failing, "old OpenYSM");
        try (var retry = owner(root, NOW)) {
            var result = retry.attempt(true, () -> ModelIndexCache.pruneRetiredCaches(server, current, Map.of()));
            check(result.status() == Status.RECORDED && result.removed() == 1, "retry reclaims remaining object");
        }
        check(Files.isRegularFile(server.resolve(active)), "protected active payload, case insensitive");
        check(Files.isRegularFile(server.resolve(live)), "all indexed references protected");
        check(Files.exists(user) && Files.exists(temp) && Files.exists(password), "unknown files never reclaimed");
        check(!Files.exists(failing), "retired OpenYSM payload removed");
        check(ModelIndexCache.pruneRetiredCaches(server, current, Map.of()) == 0, "no repeat deletion");
    }

    private static ServerModelInfo model(String md5) {
        var info = new ServerModelInfo(Set.of("default"), Type.YSM);
        info.setMd5(md5);
        return info;
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        passed++;
    }
}
