package com.fox.ysmu.model.format;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import com.fox.ysmu.model.format.ModelIndexCache.Scanner;
import com.fox.ysmu.model.format.ModelScanWork.ScanTree;

/** Package access to the actual catalog coordinator seams, with isolated roots. */
public final class CacheInventoryCheck {

    private CacheInventoryCheck() {}

    public static int run(Path base) throws IOException {
        Path server = Files.createDirectories(base.resolve("server"));
        Path root = Files.createDirectories(base.resolve("custom"));
        Path file = Files.writeString(root.resolve("one.ysm"), "first");
        var cache = new ModelIndexCache(server, "test", "key", "password");
        var inventory = ScanTree.capture(root);
        check(inventory.stillCurrent(), "unchanged source tree");
        ModelIndexCache.install(cache);
        ModelIndexCache.observe(inventory);
        for (Scanner scanner : Scanner.values()) ModelIndexCache.scanCompleted(scanner, root);
        check(ModelIndexCache.commitForMaintenance(root), "complete inventory publishes");
        cache.load();
        ModelIndexCache.install(cache);
        ModelIndexCache.observe(inventory);
        ModelIndexCache.scanCompleted(Scanner.OPEN_YSM, root);
        check(!ModelIndexCache.commitForMaintenance(root), "missing scanner cannot authorize deletion");
        cache.load();
        ModelIndexCache.install(cache);
        ModelIndexCache.observe(inventory);
        for (Scanner scanner : Scanner.values()) ModelIndexCache.scanCompleted(scanner, root);
        check(!ModelIndexCache.commitForMaintenance(root, base.resolve("auth")), "missing root");
        cache.load();
        ModelIndexCache.install(cache);
        ModelIndexCache.observe(inventory);
        for (Scanner scanner : Scanner.values()) ModelIndexCache.scanCompleted(scanner, root);
        Path added = Files.writeString(root.resolve("two.mxc"), "addition");
        check(!ModelIndexCache.commitForMaintenance(root), "addition during scan");
        Files.delete(added);
        check(inventory.stillCurrent(), "ignore directory mtime adjustment");
        Files.writeString(file, "changed size");
        check(!inventory.stillCurrent(), "replacement during scan");
        inventory = ScanTree.capture(root);
        Files.delete(file);
        check(!inventory.stillCurrent(), "removal during scan");
        Path auth = Files.createDirectories(base.resolve("auth"));
        Path builtin = Files.createDirectories(base.resolve("builtin"));
        observeEmpty(cache, root, auth, builtin);
        var result = ModelIndexCache.finalizeCatalog(builtin, root, auth);
        check(result.confirmsAbsence() && result.indexPublished(), "complete empty roots confirm absence");
        observeEmpty(cache, root, builtin);
        result = ModelIndexCache.finalizeCatalog(builtin, root, auth);
        check(!result.confirmsAbsence() && !result.indexPublished(), "an unobserved optional root blocks absence");
        observeEmpty(cache, root, auth);
        result = ModelIndexCache.finalizeCatalog(builtin, root, auth);
        check(result.confirmsAbsence() && !result.indexPublished(), "absence excludes builtin, maintenance includes it");
        observeEmpty(cache, root, auth, builtin);
        added = Files.writeString(auth.resolve("added.ysm"), "addition");
        result = ModelIndexCache.finalizeCatalog(builtin, root, auth);
        check(!result.confirmsAbsence() && !result.indexPublished(), "changed inventory blocks confirmation");
        Files.delete(added);
        return 12 + ManagedIndexCheck.run(base.resolve("managed"));
    }

    private static void observeEmpty(ModelIndexCache cache, Path... roots) {
        cache.load();
        ModelIndexCache.install(cache);
        for (var root : roots) {
            ModelIndexCache.observe(ScanTree.capture(root));
            for (Scanner scanner : Scanner.values()) ModelIndexCache.scanCompleted(scanner, root);
        }
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
