package com.fox.ysmu.model.format;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.model.format.ModelIndexCache.Scanner;
import com.fox.ysmu.model.format.ModelIndexCache.Source;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcMetadataPrefixCheck;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonObject;

/** Isolation between the immutable managed pool, signed working files and still readable catalogs. */
final class ManagedIndexCheck {

    private static final String OLD = "a".repeat(32);
    private static final String CURRENT = "b".repeat(32);
    private static final String REVISION = "F0a1".repeat(8);
    private static final String WORKING = "00000000000000010000000000000002";

    private ManagedIndexCheck() {}

    static int run(Path base) throws IOException {
        var server = Files.createDirectories(base.resolve("server"));
        var pool = MxcCatalogSource.convertedDirectory(server);
        var root = Files.createDirectories(base.resolve("custom"));
        var source = Source.of(Scanner.ZIP, root, Files.writeString(root.resolve("fixture.zip"), "source"));
        var bytes = MxcMetadataPrefixCheck.unillustratedFixture();
        var old = model(Files.write(pool.resolve(OLD), bytes), bytes);
        var current = model(Files.write(pool.resolve(CURRENT), bytes), bytes);
        var declarations = new ConfigDeclarations();
        declarations.stableModelId = old.getMxcSource().modelId();
        declarations.sha256 = REVISION;
        var sync = new OpenYsmSyncInfo("fixture", WORKING, 1, 2, 32, false);
        var index = new ModelIndexCache(server, "test", "key", "password");
        var file = server.resolve(ModelIndexCache.INDEX_FILE_NAME);
        index.record(source, "fixture", old, sync, declarations);
        check(index.save(), "initial managed publication");
        index.load();
        check(index.entryCount() == 1, "read initial production");
        index.record(source, "fixture", current, sync, declarations);
        check(index.save(), "replace managed publication");
        var stored = read(file);
        var production = production(stored);
        check(REVISION.equals(production.get("sourceRevision").getAsString())
            && CURRENT.equals(production.get("fileId").getAsString())
            && current.getMxcSource().production().fileDigest().equals(production.get("fileDigest").getAsString()),
            "preserve exact original revision and immutable object identity");
        check(!stored.has("retired") && OLD.equals(stored.getAsJsonArray("retiredManaged").get(0).getAsString()),
            "rotating a production does not retire the signed working file");
        var unrelated = Files.writeString(pool.resolve("c".repeat(32)), "unowned");
        var shadow = Files.writeString(server.resolve(OLD), "different pool");
        var working = Files.writeString(server.resolve(WORKING), "signed working file");
        check(ModelIndexCache.pruneRetiredCaches(server, List.of(current, old), List.of(sync)) == 0
            && Files.exists(pool.resolve(OLD)), "the published catalog still owns its old version");
        // Simulate a retained retirement carried across a partial maintenance run. Even without a
        // visible model, the current index must protect a source hidden by a registration conflict.
        stored.getAsJsonArray("retiredManaged").add(ysmu.GSON.toJsonTree(CURRENT));
        Files.writeString(file, ysmu.GSON.toJson(stored));
        check(ModelIndexCache.pruneRetiredCaches(server, Map.of(), Map.of()) == 1 && !Files.exists(pool.resolve(OLD)),
            "only the retired and unreferenced production is deleted");
        check(Files.isRegularFile(pool.resolve(CURRENT)) && Files.exists(unrelated) && Files.exists(shadow)
            && Files.exists(working), "indexed, unknown and cross-pool files remain untouched");
        check(ModelIndexCache.pruneRetiredCaches(server, Map.of(), Map.of()) == 0, "maintenance is idempotent");

        var valid = Files.readString(file);
        var invalid = read(file);
        invalid.getAsJsonArray("retiredManaged").add(ysmu.GSON.toJsonTree("../" + OLD));
        Files.writeString(file, ysmu.GSON.toJson(invalid));
        try {
            ModelIndexCache.pruneRetiredCaches(server, Map.of(), Map.of());
            throw new AssertionError("invalid retired object name accepted");
        } catch (IOException | RuntimeException expected) {
            check(Files.isRegularFile(shadow) && Files.isRegularFile(pool.resolve(CURRENT)),
                "reject untrusted names before deleting anything");
        }
        for (String[] change : List.of(
            new String[] { "fileId", "../" + OLD },
            new String[] { "fileId", "A".repeat(32) },
            new String[] { "modelId", "Other/Model" },
            new String[] { "sourceRevision", "d".repeat(32) },
            new String[] { "fileDigest", "wrong" })) {
            var bad = ysmu.GSON.fromJson(valid, JsonObject.class);
            production(bad).addProperty(change[0], change[1]);
            Files.writeString(file, ysmu.GSON.toJson(bad));
            index.load();
            check(index.entryCount() == 0, "reject malformed production " + change[0]);
        }
        var conflict = ysmu.GSON.fromJson(valid, JsonObject.class);
        var duplicate = ysmu.GSON.fromJson(valid, JsonObject.class).getAsJsonArray("entries").get(0).getAsJsonObject();
        duplicate.addProperty("source", "second.zip");
        duplicate.getAsJsonObject("production").addProperty("fileDigest", "e".repeat(64));
        conflict.getAsJsonArray("entries").add(duplicate);
        conflict.getAsJsonArray("retiredManaged").add(ysmu.GSON.toJsonTree(unrelated.getFileName().toString()));
        Files.writeString(file, ysmu.GSON.toJson(conflict));
        index.load();
        check(index.entryCount() == 0 && index.save() && !read(file).has("retiredManaged"),
            "conflicting production identities cannot authorize any cleanup");
        Files.writeString(file, valid);
        var migrated = new ModelIndexCache(server, "test", "new-key", "password");
        migrated.load();
        check(migrated.entryCount() == 0 && migrated.save(), "changed key retires the previous generation");
        check(ModelIndexCache.pruneRetiredCaches(server, Map.of(), Map.of()) == 2 && !Files.exists(working)
            && !Files.exists(pool.resolve(CURRENT)) && Files.exists(shadow) && Files.exists(unrelated),
            "key migration retains only the original pool-specific deletion authority");
        return 18;
    }

    private static ServerModelInfo model(Path file, byte[] bytes) throws IOException {
        var info = new ServerModelInfo(Set.of("skin.png"), Type.FOLDER);
        info.setMxcSource(MxcCatalogSource.managed(file, new MxcContainer(bytes), REVISION));
        return info;
    }

    private static JsonObject read(Path file) throws IOException {
        return ysmu.GSON.fromJson(Files.readString(file), JsonObject.class);
    }

    private static JsonObject production(JsonObject index) {
        return index.getAsJsonArray("entries").get(0).getAsJsonObject().getAsJsonObject("production");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
