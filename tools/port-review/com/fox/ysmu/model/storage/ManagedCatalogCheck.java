package com.fox.ysmu.model.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.format.ModelIndexCache;
import com.fox.ysmu.model.format.MxcCatalogSource;
import com.fox.ysmu.model.format.MxcCatalogSource.Production;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcModelExporter;
import com.fox.ysmu.model.storage.GlobalCache.CatalogSource;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Location;
import com.fox.ysmu.nativebridge.NativeCacheIndex.ReferenceState;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.util.DirectoryAccess;

/** Run in a disposable working directory with the actual SQLite catalog and an exported inline MXC. */
public final class ManagedCatalogCheck {

    private static final String VERSION = ModelIndexCache.GLOBAL_SCHEMA;
    private static final String SCOPE = "d".repeat(64);
    private static final String LEGACY = "b".repeat(32);
    private static final String COMPAT = "00000000000000010000000000000002";
    private static final String MANAGED = "a".repeat(32);
    private static final String OPEN = "o:1:2";
    private static final byte[] SNAPSHOT = { 1, 2, 3 };
    private static int checks;

    private ManagedCatalogCheck() {}

    public static void main(String[] args) throws IOException {
        check(Files.notExists(Path.of("config/ysmu")), "a disposable working directory is required");
        Config.ENABLE_RUST_NATIVE = true;
        var root = Files.createDirectory(Path.of("").toRealPath().resolve("managed-catalog"));
        GlobalCache.initialize(DirectoryAccess.ensureDirectory(root.resolve("shared")));
        check(GlobalCache.enabled(), NativeLoader.status());
        var storage = DirectoryAccess.ensureDirectory(root.resolve("shared/ysmu"));
        try (var index = new NativeCacheIndex(storage, Role.CATALOG)) {
            run(root, storage.label().resolve("converted"), index);
        }
        System.out.println("MANAGED_CATALOG_RESULT pass=" + checks + " fail=0");
    }

    private static Path export(Path base) throws IOException {
        Path folder = Files.createDirectory(base.resolve("source"));
        for (String file : List.of("models/main.json", "models/arm.json", "textures/default.png")) {
            try (var input = ManagedCatalogCheck.class.getResourceAsStream("/assets/ysmu/builtin/default/" + file)) {
                if (input == null) throw new IOException("Missing builtin " + file);
                Files.copy(input, folder.resolve(Path.of(file).getFileName()));
            }
        }
        Files.writeString(folder.resolve("ysm.json"), """
            {"spec":2,"owner":"Review","name":"Managed","version":"1.0.0","files":{"player":{
              "model":{"main":"main.json","arm":"arm.json"},"texture":["default.png"]}}}
            """);
        var output = base.resolve("converted").resolve(MANAGED);
        try (var reader = new YSMFolderDeserializer(folder)) {
            return MxcModelExporter.export(reader.deserialize(), Files.readAllBytes(folder.resolve("default.png")),
                output, null, MxcModelExporter.Commit::run);
        }
    }

    private static void run(Path root, Path pool, NativeCacheIndex index) throws IOException {
        Path file = export(root);
        byte[] bytes = Files.readAllBytes(file);
        var container = new MxcContainer(bytes);
        var prefix = new MxcContainer.IndexedPrefix(container);
        var production = new Production(MANAGED, prefix.modelId, prefix.containerId, prefix.prefixLength,
            prefix.fileSize, prefix.prefixDigest, COMPAT, container.fileDigest());
        var sources = new LinkedHashMap<String, CatalogSource>();
        byte[] legacy = { 3, 7 };
        byte[] compat = { 5, 9 };
        sources.put(LEGACY, new CatalogSource(Files.write(root.resolve(LEGACY), legacy), "l:" + LEGACY,
            data -> Arrays.equals(data, legacy)));
        sources.put(COMPAT, new CatalogSource(Files.write(root.resolve(COMPAT), compat), OPEN,
            data -> Arrays.equals(data, compat)));
        sources.put(MANAGED, CatalogSource.managed(file, OPEN, production));
        var chunk = container.chunks().stream().filter(c -> c.offset() >= prefix.prefixLength && c.size() > 0
            && !c.name().startsWith("thumb-")).findFirst().orElseThrow();
        var damaged = bytes.clone();
        damaged[chunk.offset()] ^= 1;
        Files.write(file, damaged);
        check(!publish(null, sources) && count(pool) == 0 && index.lookup(SCOPE, COMPAT, VERSION) == null,
            "a cold staging digest mismatch discards the entire mixed batch");
        Files.write(file, bytes);
        check(!publish(null, Map.of(LEGACY, sources.get(MANAGED))) && count(pool) == 0, "wrong opaque key");
        check(publish(null, sources) && count(pool) == 4, "one snapshot and three verified conversions");
        var snapshot = index.lookup("sources", SCOPE, VERSION);
        var first = index.lookup(SCOPE, MANAGED, VERSION);
        var references = List.of("l:" + LEGACY, OPEN);
        var present = List.of(ReferenceState.REFERENCED, ReferenceState.REFERENCED);
        check(index.referencesMany(references).equals(present) && first.digest().equals(production.fileDigest()),
            "legacy and shared OpenYSM references use the admitted object");

        var invalid = bytes.clone();
        invalid[0] ^= 1;
        Files.write(file, invalid);
        check(!publish(snapshot, sources) && first.equals(index.lookup(SCOPE, MANAGED, VERSION)) && count(pool) == 4,
            "same-length prefix replacement rejects a hot scan");
        Files.write(file, damaged);
        check(publish(snapshot, sources) && first.equals(index.lookup(SCOPE, MANAGED, VERSION))
            && snapshot.equals(index.lookup("sources", SCOPE, VERSION)), "hot local admission reads only metadata");
        var reader = MxcCatalogSource.restore(file, production);
        try {
            reader.storedVerified(chunk.name());
            throw new AssertionError("a damaged working chunk escaped verification");
        } catch (IOException expected) {
            checks++;
        }
        check(!GlobalCache.verifiedManagedCopy(SCOPE, VERSION, file, production),
            "maintenance still checks the entire working copy");
        Files.write(file, bytes);
        Files.write(root.resolve(COMPAT), legacy);
        check(!publish(snapshot, sources) && count(pool) == 4, "the compatibility verifier remains mandatory");
        Files.write(root.resolve(COMPAT), compat);
        Files.write(root.resolve(LEGACY), compat);
        check(!publish(snapshot, sources) && count(pool) == 4, "the legacy verifier remains mandatory");
        Files.write(root.resolve(LEGACY), legacy);

        Files.write(pool.resolve(first.instance()), damaged);
        check(!GlobalCache.publishSnapshot(SCOPE, VERSION, snapshot, SNAPSHOT, sources, () -> false)
            && first.equals(index.lookup(SCOPE, MANAGED, VERSION)) && index.referencesMany(references).equals(present)
            && count(pool) == 4, "cancellation cannot retire a damaged row before the replacement commits");
        check(publish(snapshot, sources), "repair the corrupted shared payload from a fully verified candidate");
        var repaired = index.lookup(SCOPE, MANAGED, VERSION);
        check(!first.equals(repaired) && Arrays.equals(Files.readAllBytes(pool.resolve(repaired.instance())), bytes),
            "same-size corruption outside the shared prefix is detected");
        Path target = root.resolve("restore").resolve(MANAGED);
        check(GlobalCache.restoreManaged(SCOPE, VERSION, target, production) && Files.mismatch(file, target) == -1
            && GlobalCache.verifiedManagedCopy(SCOPE, VERSION, target, production),
            "restore the exact snapshot production");
        Files.delete(target);
        check(GlobalCache.publishBytes(Role.CATALOG, SCOPE, MANAGED, VERSION, damaged, OPEN)
            && !GlobalCache.restoreManaged(SCOPE, VERSION, target, production) && Files.notExists(target),
            "an internally consistent but unrelated shared row cannot restore this production");
        Files.write(file, damaged);
        check(GlobalCache.verifiedCopy(Role.CATALOG, SCOPE, MANAGED, VERSION, file)
            && !GlobalCache.verifiedManagedCopy(SCOPE, VERSION, file, production),
            "two matching copies of unrelated content cannot authorize cleanup of the current snapshot");
        Files.write(file, bytes);
        long baseline = count(pool);
        check(!GlobalCache.publishSnapshot(SCOPE, VERSION, snapshot, new byte[] { 4 }, sources,
            () -> GlobalCache.publishBytes(Role.CATALOG, SCOPE, MANAGED, VERSION, bytes, OPEN))
            && snapshot.equals(index.lookup("sources", SCOPE, VERSION)) && count(pool) == baseline + 1
            && GlobalCache.restoreManaged(SCOPE, VERSION, target, production),
            "a concurrent conversion wins and the rejected batch releases only its own files");

        check(GlobalCache.publishSnapshot(SCOPE, VERSION, snapshot, new byte[] { 5 },
            Map.of(COMPAT, sources.get(COMPAT)), () -> true), "retain only the compatibility file");
        index.finishScan(SCOPE, COMPAT);
        index.retireMissing(SCOPE, COMPAT);
        check(index.lookup(SCOPE, MANAGED, VERSION) == null && index.lookup(SCOPE, COMPAT, VERSION) != null
            && index.referencesMany(references).equals(List.of(ReferenceState.UNREFERENCED, ReferenceState.REFERENCED)),
            "retiring a managed file preserves the compatibility file's shared bake reference");
        var current = index.lookup("sources", SCOPE, VERSION);
        List<Path> owned;
        try (var files = Files.list(pool)) {
            owned = files.toList();
        }
        check(!GlobalCache.publishSnapshot(SCOPE, VERSION, current, new byte[] { 6 }, sources, () -> {
            try (var files = Files.list(pool)) {
                for (Path candidate : files.toList()) {
                    if (owned.contains(candidate) || Files.size(candidate) != bytes.length) continue;
                    Files.move(candidate, root.resolve("displaced"));
                    Files.write(candidate, damaged);
                    return true;
                }
                throw new AssertionError("no managed candidate at the inventory gate");
            } catch (IOException failure) {
                throw new AssertionError(failure);
            }
        }) && current.equals(index.lookup("sources", SCOPE, VERSION)) && index.lookup(SCOPE, MANAGED, VERSION) == null
            && count(pool) == owned.size() + 1 && Files.mismatch(file, root.resolve("displaced")) == -1,
            "an equal-size replacement during the inventory check is neither published nor deleted");
        try (var files = Files.list(pool)) {
            var other = files.filter(path -> !owned.contains(path)).findFirst().orElseThrow();
            check(Arrays.equals(Files.readAllBytes(other), damaged), "surviving file belongs to the replacement");
        }
    }

    private static boolean publish(Location previous, Map<String, CatalogSource> sources) {
        return GlobalCache.publishSnapshot(SCOPE, VERSION, previous, SNAPSHOT, sources, () -> true);
    }

    private static long count(Path folder) throws IOException {
        try (var paths = Files.list(folder)) {
            return paths.count();
        }
    }

    private static void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
    }
}
