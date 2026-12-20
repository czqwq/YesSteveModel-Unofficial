package com.fox.ysmu.model.format;

import static com.fox.ysmu.model.ServerModelManager.CACHE_SERVER;
import static com.fox.ysmu.model.ServerModelManager.PASSWORD_FILE;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.fox.ysmu.Config;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.catalog.CatalogRoot;
import com.fox.ysmu.model.catalog.CatalogRootKind;
import com.fox.ysmu.model.catalog.ModelScanReport;
import com.fox.ysmu.model.format.ModelIndexCache.Scanner;
import com.fox.ysmu.model.format.ModelIndexCache.Source;
import com.fox.ysmu.model.format.ModelScanWork.ScanTree;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcModelExporter;
import com.fox.ysmu.model.storage.CacheMaintenance;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.nativebridge.NativeCacheIndex.ReferenceState;
import com.fox.ysmu.nativebridge.NativeCacheIndex.Role;
import com.fox.ysmu.nativebridge.NativeLoader;
import com.fox.ysmu.util.DirectoryAccess;
import com.fox.ysmu.util.Md5Utils;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonObject;

import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YsmCrypt;

/** Standalone JVM with a fresh working directory, its own YSM_HOME and the real SQLite catalog. */
public final class GlobalCatalogCheck {

    private static final Path INDEX = CACHE_SERVER.resolve(ModelIndexCache.INDEX_FILE_NAME);
    private static int checks;

    public static void main(String[] args) throws Exception {
        Config.ENABLE_RUST_NATIVE = true;
        Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = true;
        check(Files.notExists(ServerModelManager.FOLDER), "a disposable working directory is required");
        Files.createDirectories(CACHE_SERVER);
        Path work = Path.of("").toAbsolutePath().normalize();
        Path game = Files.createDirectory(work.resolve("game"));
        var roots = ServerModelManager.initializeModelRoots(game, Map.of("YSM_HOME", work.resolve("shared").toString()));
        GlobalCache.initialize(roots.cacheGuard());
        check(GlobalCache.enabled(), "native catalog initialization " + NativeLoader.status());
        Path root = roots.modelsRoot();
        Path auth = Files.createDirectories(ServerModelManager.AUTH);
        Path custom = Files.createDirectories(ServerModelManager.CUSTOM);
        var catalogPreviews = PreviewStore.server().forCatalog(new CatalogLocation(CatalogRoot.GLOBAL, "modern"));
        check(PreviewStore.server(root) == catalogPreviews && catalogPreviews != PreviewStore.server()
            && PreviewStore.server(custom) == PreviewStore.server() && PreviewStore.server(auth) == PreviewStore.server(),
            "preview scanner uses the admitted global root only");
        var legacy = Source.of(Scanner.LEGACY_YSM, root, Files.writeString(root.resolve("legacy.ysm"), "source"));
        var modern = Source.of(Scanner.OPEN_YSM, root, Files.writeString(root.resolve("modern.ysm"), "source"));
        var privateSource = Source.of(Scanner.LEGACY_YSM, auth, Files.writeString(auth.resolve("auth.ysm"), "auth"));
        var local = Source.of(Scanner.LEGACY_YSM, custom, Files.writeString(custom.resolve("local.ysm"), "local"));
        byte[] key = new byte[56];
        for (int i = 0; i < key.length; i++) key[i] = (byte) (i * 13 + 3);
        ServerModelManager.OPEN_YSM_SERVER_KEY = key;
        Files.writeString(PASSWORD_FILE, "fixture");
        var info = legacyInfo("legacy conversion");
        var privateInfo = legacyInfo("auth conversion");
        var customInfo = legacyInfo("custom conversion");
        var modernInfo = new ServerModelInfo(Set.of("modern.png"), Type.FOLDER);
        long first = 0x1234_5678_9abc_def0L;
        long second = 0x0fed_cba9_8765_4321L;
        String name = String.format(Locale.US, "%016x%016x", first, second);
        var sync = new OpenYsmSyncInfo("modern", name, first, second, 32, false);
        byte[] signed = YsmCrypt.encryptServerCache("modern".getBytes(StandardCharsets.UTF_8), key, first, second);
        Path modernFile = Files.write(CACHE_SERVER.resolve(name), signed);
        Path legacyFile = CACHE_SERVER.resolve(info.getMd5());
        byte[] legacyBytes = Files.readAllBytes(legacyFile);
        ModelIndexCache.beginReload(false);
        ModelIndexCache.remember(legacy, "legacy", info, null);
        ModelIndexCache.remember(modern, "modern", modernInfo, sync);
        ModelIndexCache.remember(privateSource, "auth", privateInfo, null);
        ModelIndexCache.remember(local, "local", customInfo, null);
        var firstScan = finish(root, auth, custom);
        check(firstScan.indexPublished() && firstScan.globalPublished(), "complete scan publishes both regions");
        var inventory = ModelIndexCache.globalInventory(firstScan.global());
        check(inventory.names().equals(Set.of(info.getMd5(), name)), "only global cache objects");
        String scope = inventory.scope();
        var sidecar = json(Files.readAllBytes(INDEX));
        String version = ModelIndexCache.GLOBAL_SCHEMA;
        check(version.equals(sidecar.get("schema").getAsString() + "-" + sidecar.get("version").getAsInt()),
            "shared schema follows the instance index");
        byte[] snapshot = GlobalCache.read(Role.CATALOG, "sources", scope, version, 1 << 20);
        check(json(snapshot).getAsJsonArray("entries").size() == 2, "auth and custom excluded");
        check(!GlobalCache.contains(Role.CATALOG, scope, privateInfo.getMd5(), version)
            && !GlobalCache.contains(Role.CATALOG, scope, customInfo.getMd5(), version), "no local object published");
        var storage = DirectoryAccess.ensureDirectory(roots.cacheRoot().resolve("ysmu"));
        var containers = List.of("l:" + info.getMd5(), "o:" + Long.toHexString(first) + ":" + Long.toHexString(second));
        var referenced = List.of(ReferenceState.REFERENCED, ReferenceState.REFERENCED);
        try (var catalog = new NativeCacheIndex(storage, Role.CATALOG)) {
            check(catalog.referencesMany(containers).equals(referenced)
                && catalog.referencesMany(List.of("other")).equals(List.of(ReferenceState.UNKNOWN)),
                "ordinary publication establishes references without authorizing cleanup");
            independentRegions(root, auth, custom, legacy, modern, inventory);
            // CachePruner.java:97-123. A previous cleanup stopped after source reconciliation,
            // before the unchanged productions could be retired. Reload has no maintenance window.
            var before = catalog.lookup("sources", scope, version);
            var conversion = catalog.lookup(scope, name, version);
            catalog.finishScan(scope, "");
            check(catalog.referencesMany(containers)
                .equals(List.of(ReferenceState.UNREFERENCED, ReferenceState.UNREFERENCED)),
                "interrupted cleanup detached both source references");
            ModelIndexCache.beginReload();
            check(ModelIndexCache.restoreIfHit(legacy, "legacy") && ModelIndexCache.restoreIfHit(modern, "modern")
                && finish(root).globalPublished(), "ordinary reload republishes verified hits");
            check(before.equals(catalog.lookup("sources", scope, version))
                && conversion.equals(catalog.lookup(scope, name, version))
                && catalog.referencesMany(containers).equals(referenced)
                && catalog.referencesMany(List.of("other")).equals(List.of(ReferenceState.UNREFERENCED)),
                "unchanged snapshot and conversions reattach references without resetting coverage");
        }

        // The SQLite row survives both faults. Successful local hits must heal both shared objects.
        Path pool = roots.cacheRoot().resolve("ysmu/converted");
        Files.delete(findObject(pool, signed));
        Files.writeString(findObject(pool, legacyBytes), "damaged");
        rejectInventory(firstScan, "lost or damaged global object");
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(legacy, "legacy") && ModelIndexCache.restoreIfHit(modern, "modern"),
            "local copies still valid");
        var repaired = finish(root);
        check(repaired.globalPublished(), "repaired objects published");
        check(inventory.equals(ModelIndexCache.globalInventory(repaired.global())), "repaired inventory");

        // Equal file names alone do not prove that the current source index was completely published.
        var stale = json(snapshot);
        at(stale, "legacy").addProperty("modelId", "stale");
        var superseded = legacyInfo("superseded scan conversion");
        ModelIndexCache.beginReload(false);
        ModelIndexCache.remember(legacy, "legacy", superseded, null);
        publish(scope, version, stale);
        long baseline = fileCount(pool);
        var localFailure = new ModelScanReport.Builder();
        localFailure.failure(CatalogRootKind.AUTH, "auth.ysm", new AccessDeniedException("fixture"));
        observe(root, auth, custom);
        var late = ModelIndexCache.finalizeObservedCatalog(localFailure.finish(), null, root, auth, custom);
        check(!late.globalPublished() && fileCount(pool) == baseline
            && !GlobalCache.contains(Role.CATALOG, scope, superseded.getMd5(), version),
            "a rejected late scan discards the staged conversion and snapshot without touching the peer's files");
        try (var catalog = new NativeCacheIndex(storage, Role.CATALOG)) {
            check(catalog.referencesMany(containers).equals(referenced)
                && catalog.referencesMany(List.of("l:" + superseded.getMd5()))
                    .equals(List.of(ReferenceState.UNREFERENCED)), "late scan cannot alter the peer's sources");
        }
        rejectInventory(repaired, "stale metadata with the same files");
        var unknown = legacyInfo("unowned by this index");
        at(stale, "stale").addProperty("md5", unknown.getMd5());
        publish(scope, version, stale);
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(legacy, "legacy"), "stale shared candidate cannot replace local hit");
        check(ModelIndexCache.restoreIfHit(modern, "modern") && finish(root).globalPublished(), "republish current metadata");
        ModelIndexCache.pruneRetiredCaches(CACHE_SERVER, Map.of(), Map.of());
        check(Files.exists(CACHE_SERVER.resolve(unknown.getMd5())), "shared-only name never retired locally");
        ModelIndexCache.beginReload();
        check(!finish(custom).indexPublished(), "omitting the global root cannot authorize maintenance");

        Files.delete(INDEX);
        Files.delete(legacyFile);
        Files.delete(modernFile);
        ModelIndexCache.beginReload(false);
        check(!ModelIndexCache.restoreIfHit(legacy, "legacy"), "forced rebuild skips shared cache");
        ModelIndexCache.uninstall();
        ServerModelManager.OPEN_YSM_SERVER_KEY = new byte[56];
        expectMiss(legacy, "different server key");
        ServerModelManager.OPEN_YSM_SERVER_KEY = key;
        Files.writeString(PASSWORD_FILE, "different");
        expectMiss(legacy, "different password");
        Files.writeString(PASSWORD_FILE, "fixture");
        Files.writeString(legacy.getAbsolute(), "changed");
        expectMiss(legacy, "changed source");
        Files.writeString(legacy.getAbsolute(), "source");
        for (String field : new String[] { "scope", "schema", "modVersion", "serverKeyFp", "passwordFp" }) {
            var bad = json(snapshot);
            bad.addProperty(field, "different");
            publish(scope, version, bad);
            expectMiss(legacy, "wrong " + field);
        }
        var bad = json(snapshot);
        at(bad, "modern").addProperty("namespace", "auth");
        publish(scope, version, bad);
        expectMiss(legacy, "mixed source scope");
        bad = json(snapshot);
        at(bad, "modern").addProperty("source", "../modern.ysm");
        publish(scope, version, bad);
        expectMiss(legacy, "escaping source path");
        bad = json(snapshot);
        at(bad, "modern").getAsJsonObject("openYsm").addProperty("hash1", 42);
        publish(scope, version, bad);
        expectMiss(legacy, "mismatched hash and filename");
        check(GlobalCache.publishBytes(Role.CATALOG, "sources", scope, version, snapshot), "valid snapshot restored");
        check(GlobalCache.publishBytes(Role.CATALOG, scope, info.getMd5(), version, signed), "wrong logical payload");
        expectMiss(legacy, "legacy MD5 checked before promotion");
        check(Files.notExists(legacyFile), "rejected payload never enters working directory");
        check(GlobalCache.publishBytes(Role.CATALOG, scope, info.getMd5(), version, legacyBytes), "valid payload restored");
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(legacy, "legacy") && ModelIndexCache.restoreIfHit(modern, "modern"),
            "both channels recover without any instance sidecar or converted files");
        check(Arrays.equals(legacyBytes, Files.readAllBytes(legacyFile))
            && Arrays.equals(signed, Files.readAllBytes(modernFile)), "restoration preserves bytes");
        var restored = finish(root);
        check(restored.globalPublished() && inventory.equals(ModelIndexCache.globalInventory(restored.global())),
            "restored ownership");
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(legacy, "legacy") && ModelIndexCache.restoreIfHit(modern, "modern"),
            "both source observations matched before the source changed");
        observe(root);
        Files.writeString(legacy.getAbsolute(), "changed after discovery");
        var changed = ModelIndexCache.finalizeCatalog(null, root);
        check(!changed.confirmsAbsence() && !changed.globalPublished()
            && Arrays.equals(snapshot, GlobalCache.read(Role.CATALOG, "sources", scope, version, 1 << 20)),
            "a changed discovery cannot replace the previous snapshot even with identical recorded entries");
        Files.writeString(legacy.getAbsolute(), "source");
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(legacy, "legacy") && ModelIndexCache.restoreIfHit(modern, "modern"),
            "both conversions matched before the working copy changed");
        var damaged = legacyBytes.clone();
        damaged[0] ^= 1;
        Files.write(legacyFile, damaged);
        baseline = fileCount(pool);
        var failed = finish(root);
        check(failed.confirmsAbsence() && failed.indexPublished() && !failed.globalPublished(),
            "a same-size working-copy replacement blocks global cleanup despite identical snapshot bytes");
        check(fileCount(pool) == baseline
            && Arrays.equals(legacyBytes, GlobalCache.read(Role.CATALOG, scope, info.getMd5(), version, 1 << 20)),
            "replaced local bytes neither displace a valid global file nor leave a failed candidate");
        rejectInventory(failed, "partial publication");
        rejectInventory(restored, "the current working copy no longer matches the prior publication");
        try (var catalog = new NativeCacheIndex(storage, Role.CATALOG)) {
            check(catalog.referencesMany(containers).equals(referenced),
                "a failed shared publication cannot erase either previously verified source");
        }
        embeddedPreviews(work, custom, root);
        System.out.println("GLOBAL_CATALOG_RESULT pass=" + checks + " fail=0");
    }

    // ServerAssetTransfers.java:549-561,896-905. Exercise both registrations and both replay stores
    // with an actual MXC. Its model identity and thumbnail travel between local and shared roots.
    private static void embeddedPreviews(Path work, Path custom, Path root) throws Exception {
        var folder = Files.createDirectory(work.resolve("preview-source"));
        for (String file : List.of("models/main.json", "models/arm.json", "textures/default.png")) {
            try (var input = GlobalCatalogCheck.class.getResourceAsStream("/assets/ysmu/builtin/default/" + file)) {
                if (input == null) throw new IOException("Missing builtin " + file);
                Files.copy(input, folder.resolve(Path.of(file).getFileName()));
            }
        }
        Files.writeString(folder.resolve("ysm.json"), """
            {"spec":2,"properties":{"thumbnail":"author.png"},"files":{"player":{
              "model":{"main":"main.json","arm":"arm.json"},"texture":["default.png"]}}}
            """);
        var pixels = new BufferedImage(3, 5, BufferedImage.TYPE_INT_ARGB);
        pixels.setRGB(1, 2, 0xffff0000);
        byte[] author = PreviewStore.encode(pixels);
        Files.write(folder.resolve("author.png"), author);
        pixels.setRGB(1, 2, 0xff00ff00);
        byte[] generated = PreviewStore.encode(pixels);
        pixels.flush();
        Path localFile = custom.resolve("embedded_local.ysm");
        try (var reader = new YSMFolderDeserializer(folder)) {
            MxcModelExporter.export(reader.deserialize(), generated, localFile, null, MxcModelExporter.Commit::run);
        }
        Path globalFile = Files.copy(localFile, root.resolve("embedded.mxc"));
        var local = Source.of(Scanner.OPEN_YSM, custom, localFile);
        var global = Source.of(Scanner.OPEN_YSM, root, globalFile);
        ModelIndexCache.beginReload(false);
        OpenYsmFormat.cacheAllModels(custom);
        OpenYsmFormat.cacheAllModels(root);
        var publication = finish(root, custom);
        check(publication.indexPublished() && publication.globalPublished(), "MXC published to both indexes");
        String globalId = ModelIdUtil.getInternalModelId("global:embedded");
        var info = ServerModelManager.CACHE_NAME_INFO.get(globalId);
        var globalKey = PreviewKey.of(globalId, info, ServerModelManager.OPEN_YSM_SYNC_INFO.get(globalId));
        var localInfo = ServerModelManager.CACHE_NAME_INFO.get("embedded_local");
        var localKey = PreviewKey.of("embedded_local", localInfo, ServerModelManager.OPEN_YSM_SYNC_INFO.get("embedded_local"));
        check(globalKey != null && localKey != null && globalKey.signature().equals(localKey.signature()),
            "same MXC loaded via global .mxc and instance .ysm");
        var localStore = PreviewStore.server(custom);
        var globalStore = PreviewStore.server(root);
        requireThumbnail(globalStore, globalKey, info, author);
        requireThumbnail(localStore, localKey, localInfo, author);
        globalStore.accept(globalKey, generated, () -> true);
        check(color(globalStore.read(globalKey)) == 0xff00ff00, "independent generated image installed");
        Path localPreview;
        try (var files = Files.list(CACHE_SERVER.resolve("previews"))) {
            localPreview = files.filter(path -> path.toString().endsWith(".preview")).findFirst().orElseThrow();
        }
        Files.writeString(localPreview, "damaged");
        check(localStore.read(localKey) == null, "instance image is corrupt");
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(local, "embedded_local"), "MXC instance sidecar replay");
        ModelIndexCache.uninstall();
        var replay = ServerModelManager.CACHE_NAME_INFO.get("embedded_local");
        check(replay != localInfo, "local replay replaces the cold record");
        requireThumbnail(localStore, localKey, replay, author);
        Files.delete(localPreview);
        requireThumbnail(localStore, localKey, replay, author);

        Files.delete(INDEX);
        ModelIndexCache.beginReload();
        LoadingPerf.snapshotAndReset();
        check(ModelIndexCache.restoreIfHit(global, globalId), "MXC SQLite-only replay");
        ModelIndexCache.uninstall();
        var restored = ServerModelManager.CACHE_NAME_INFO.get(globalId);
        check(restored != info && LoadingPerf.snapshotAndReset().sourceFullReads == 1,
            "shared replay binds the thumbnail during the sole fingerprint read");
        Files.delete(localFile);
        requireThumbnail(globalStore, globalKey, restored, author);
        check(color(globalStore.read(globalKey)) == 0xff00ff00, "embedded display leaves generated bytes alone");
        var bytes = Files.readAllBytes(globalFile);
        int offset = new String(bytes, StandardCharsets.ISO_8859_1)
            .indexOf(new String(author, StandardCharsets.ISO_8859_1));
        check(offset >= 0, "source contains authored PNG");
        bytes[offset + author.length - 1] ^= 1;
        Files.write(globalFile, bytes);
        for (boolean transfer : List.of(true, false)) {
            try {
                globalStore.readPublished(globalKey, restored.getThumbnail(), transfer);
                throw new AssertionError("corrupt source fell back to the generated preview");
            } catch (IOException expected) {
                checks++;
            }
        }
        rawPreviews(folder, custom, root, author, generated);
        historicalPreviews(work, author, generated);
        convertedDimensions(work);
        legacyMxc(work, folder, author, generated);
    }

    private static void convertedDimensions(Path work) throws IOException {
        var store = new PreviewStore(work.resolve("sizing"));
        var key = new PreviewKey("sizing", "o:1:2");
        for (int[] size : List.of(new int[] { 312, 179, 156, 90 }, new int[] { 103, 540, 52, 270 },
            new int[] { 3, 5, 3, 5 })) {
            var source = new BufferedImage(size[0], size[1], BufferedImage.TYPE_INT_ARGB);
            byte[] png = PreviewStore.encode(source);
            source.flush();
            for (boolean fit : List.of(true, false)) {
                var result = PreviewStore.decode(store.convertThumbnail(key, png, fit).read());
                check(result.getWidth() == size[fit ? 2 : 0] && result.getHeight() == size[fit ? 3 : 1],
                    "thumbnail role respects source encoding, aspect ratio and original size");
                result.flush();
            }
        }
    }

    private static void historicalPreviews(Path work, byte[] author, byte[] generated) throws Exception {
        var root = Files.createDirectory(work.resolve("historical"));
        var rgba = new byte[3 * 5 * 4];
        rgba[(2 * 3 + 1) * 4] = rgba[(2 * 3 + 1) * 4 + 3] = (byte) 255;
        var source = Source.of(Scanner.OPEN_YSM, root, Files.write(root.resolve("historical.ysm"),
            historicalModel(generated, rgba)));
        Files.write(root.resolve("icon_only.ysm"), historicalModel(generated, null));
        ModelIndexCache.beginReload(false);
        OpenYsmFormat.cacheAllModels(root);
        ModelIndexCache.commitReload();
        var info = ServerModelManager.CACHE_NAME_INFO.get("historical");
        var sync = ServerModelManager.OPEN_YSM_SYNC_INFO.get("historical");
        var iconOnly = ServerModelManager.CACHE_NAME_INFO.get("icon_only");
        check(info != null && sync != null && iconOnly != null && iconOnly.getThumbnail() == null,
            "historical GUI backgrounds and icons cannot supply a missing thumbnail");
        var key = PreviewKey.of("historical", info, sync);
        var store = PreviewStore.server(root);
        requireThumbnail(store, key, info, author);
        store.accept(key, generated, () -> true);
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(source, "historical"), "historical .ysm preview survives sidecar replay");
        ModelIndexCache.uninstall();
        requireThumbnail(store, key, ServerModelManager.CACHE_NAME_INFO.get("historical"), author);
        check(color(store.read(key)) == 0xff00ff00, "historical replay keeps the separate generated preview");
    }

    // Native legacy/v3/container/decoder.cc:1145-1245, projector.cc:932-947,1024-1033.
    // Minimal historical v32 wire fixture. The 1.7 sync serializer adds private fields and cannot
    // supply this file layout. In particular image encoding 1 is raw RGBA on the historical wire.
    private static byte[] historicalModel(byte[] background, byte[] rgba) throws Exception {
        try (var wire = new YSMByteBuf(Unpooled.buffer())) {
            wire.writeDword(32);
            wire.getRawBuf().writeZero(5); // sounds, functions, languages, vehicles, projectiles
            wire.writeVarInt(1); // player
            wire.getRawBuf().writeZero(2); // animations, controllers
            wire.writeVarInt(1);
            wire.writeString("skin");
            wire.writeString("");
            historicalImage(wire, background, 2);
            wire.writeVarInt(0); // PBR
            wire.writeVarInt(2);
            for (int type : List.of(1, 2)) {
                wire.writeVarInt(type);
                wire.writeString("");
                wire.writeVarInt(1); // bone
                wire.writeString("");
                wire.writeVarInt(1); // cube
                wire.writeVarInt(1); // face
                wire.getRawBuf().writeZero(23 * Float.BYTES + 3);
                wire.writeString("bone");
                wire.getRawBuf().writeZero(5 + 6 * Float.BYTES);
                wire.writeString("geometry");
                for (int i = 0; i < 4; i++) wire.writeFloat(1);
                wire.writeVarInt(0);
                wire.writeFloat(1);
                wire.writeFloat(1);
                wire.getRawBuf().writeZero(4); // no extra info, variables, init or pre-animation
            }
            wire.writeString(rgba == null ? "a".repeat(32) : "b".repeat(32));
            wire.writeVarInt(0); // metadata
            wire.writeFloat(1);
            wire.writeFloat(1);
            wire.getRawBuf().writeZero(3); // extra animations, buttons, categories
            wire.writeString("skin");
            wire.getRawBuf().writeZero(10); // preview animation, six flags, GUI names and avatars
            wire.writeVarInt(rgba == null ? 2 : 3);
            for (String name : List.of("gui_background", "thumb-icon")) {
                wire.writeString(name);
                historicalImage(wire, background, 2);
            }
            if (rgba != null) {
                wire.writeString("thumb-button");
                historicalImage(wire, rgba, 1);
            }
            wire.writeVarInt(19);
            wire.getRawBuf().writeZero(2); // no export record or order
            return YsmCrypt.encryptYsmFile(wire.toArray());
        }
    }

    private static void historicalImage(YSMByteBuf wire, byte[] bytes, int encoding) {
        wire.writeByteArray(bytes);
        wire.writeVarInt(3);
        wire.writeVarInt(5);
        wire.writeVarInt(encoding);
        wire.writeVarInt(1);
    }

    private static void legacyMxc(Path work, Path folder, byte[] author, byte[] generated) throws Exception {
        var root = Files.createDirectory(work.resolve("legacy-mxc"));
        var file = root.resolve("dedicated.mxc");
        try (var reader = new YSMFolderDeserializer(folder)) {
            MxcModelExporter.export(reader.deserialize(), generated, file, null, MxcModelExporter.Commit::run);
        }
        var source = Source.of(Scanner.OPEN_YSM, root, file);
        var serverKey = ServerModelManager.OPEN_YSM_SERVER_KEY;
        boolean enabled = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL;
        try {
            EncryptTools.createRandomPassword();
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = false;
            ServerModelManager.OPEN_YSM_SERVER_KEY = null; // force auxiliary writeOpenYsm failure
            ModelIndexCache.install(new ModelIndexCache(CACHE_SERVER, "fixture", "legacy", "password"));
            OpenYsmFormat.cacheAllModels(root);
            ModelIndexCache.commitReload();
            var info = ServerModelManager.CACHE_NAME_INFO.get("dedicated");
            var key = PreviewKey.of("dedicated", info, null);
            check(key != null && !ServerModelManager.OPEN_YSM_SYNC_INFO.containsKey("dedicated")
                && ModelCacheWriter.isStoredLegacyCacheValid(CACHE_SERVER.resolve(info.getMd5()).toFile(), info.getMd5()),
                "dedicated server keeps the legacy MXC after auxiliary conversion failed");
            requireThumbnail(PreviewStore.server(root), key, info, author);
            var replay = new ModelIndexCache(CACHE_SERVER, "fixture", "legacy", "password");
            replay.load();
            ModelIndexCache.install(replay);
            check(ModelIndexCache.restoreIfHit(source, "dedicated"), "the surviving legacy conversion is indexed");
            requireThumbnail(PreviewStore.server(root), key, ServerModelManager.CACHE_NAME_INFO.get("dedicated"), author);
        } finally {
            ModelIndexCache.uninstall();
            ServerModelManager.OPEN_YSM_SERVER_KEY = serverKey;
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = enabled;
        }
    }

    private static void rawPreviews(Path folder, Path custom, Path root, byte[] author, byte[] generated)
        throws Exception {
        var localFolder = Files.createDirectory(custom.resolve("embedded_folder"));
        var archive = root.resolve("embedded_archive.zip");
        try (var files = Files.list(folder); var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (var file : files.toList()) {
                Files.copy(file, localFolder.resolve(file.getFileName()));
                zip.putNextEntry(new ZipEntry("nested/" + file.getFileName()));
                Files.copy(file, zip);
                zip.closeEntry();
            }
        }
        var raw = Source.of(Scanner.OPEN_YSM, custom, localFolder);
        var packed = Source.of(Scanner.ZIP, root, archive);
        ModelIndexCache.beginReload(false);
        OpenYsmFormat.cacheAllModels(custom);
        ZipModelFormat.cacheAllModels(root);
        var published = finish(root, custom);
        check(published.indexPublished() && published.globalPublished(), "raw previews committed to both indexes");
        var localInfo = ServerModelManager.CACHE_NAME_INFO.get("embedded_folder");
        String globalId = ModelIdUtil.getInternalModelId("global:embedded_archive");
        var globalInfo = ServerModelManager.CACHE_NAME_INFO.get(globalId);
        var localKey = PreviewKey.of("embedded_folder", localInfo,
            ServerModelManager.OPEN_YSM_SYNC_INFO.get("embedded_folder"));
        var globalKey = PreviewKey.of(globalId, globalInfo, ServerModelManager.OPEN_YSM_SYNC_INFO.get(globalId));
        var localStore = PreviewStore.server(custom);
        var globalStore = PreviewStore.server(root);
        requireThumbnail(localStore, localKey, localInfo, author);
        requireThumbnail(globalStore, globalKey, globalInfo, author);
        String digest = localInfo.getThumbnail().convertedDigest();
        check(!digest.isEmpty() && digest.equals(globalInfo.getThumbnail().convertedDigest()),
            "same authored pixels from folder and ZIP");
        localStore.accept(localKey, generated, () -> true);
        globalStore.accept(globalKey, generated, () -> true);
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(raw, "embedded_folder") && ModelIndexCache.restoreIfHit(packed, globalId),
            "folder and ZIP preserve source previews on fast replay without staging an archive");
        ModelIndexCache.uninstall();
        requireThumbnail(localStore, localKey, ServerModelManager.CACHE_NAME_INFO.get("embedded_folder"), author);
        requireThumbnail(globalStore, globalKey, ServerModelManager.CACHE_NAME_INFO.get(globalId), author);
        check(color(localStore.read(localKey)) == 0xff00ff00 && color(globalStore.read(globalKey)) == 0xff00ff00,
            "fast replay does not replace independent images");
        String name = digest + ".thumbnail";
        Files.writeString(CACHE_SERVER.resolve("previews").resolve(name), "damaged");
        check(GlobalCache.publishBytes(Role.CATALOG, GlobalCache.CATALOG_PREVIEW, name, GlobalCache.FORMAT, generated),
            "replace the converted ZIP image with a different SQLite-verified image");
        ModelIndexCache.beginReload();
        check(!ModelIndexCache.restoreIfHit(raw, "embedded_folder") && !ModelIndexCache.restoreIfHit(packed, globalId),
            "missing or substituted converted images require rebuilding the affected source");
        OpenYsmFormat.cacheAllModels(custom);
        ZipModelFormat.cacheAllModels(root);
        check(finish(root, custom).globalPublished(), "corrupt conversion can be repaired from the original source");
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(raw, "embedded_folder") && ModelIndexCache.restoreIfHit(packed, globalId),
            "repaired folder and ZIP can be replayed");
        ModelIndexCache.uninstall();
        requireThumbnail(localStore, localKey, ServerModelManager.CACHE_NAME_INFO.get("embedded_folder"), author);
        requireThumbnail(globalStore, globalKey, ServerModelManager.CACHE_NAME_INFO.get(globalId), author);
    }

    private static int color(byte[] png) throws IOException {
        var image = PreviewStore.decode(png);
        try {
            return image.getRGB(1, 2);
        } finally {
            image.flush();
        }
    }

    private static void requireThumbnail(PreviewStore store, PreviewKey key, ServerModelInfo info, byte[] author)
        throws IOException {
        check(info != null && info.getThumbnail() != null
            && color(store.readPublished(key, info.getThumbnail(), true)) == color(author)
            && color(store.readPublished(key, info.getThumbnail(), false)) == color(author),
            "display and management use the same embedded preview at " + key.model());
    }

    // ModelStorageInfra.java:181-198. Access, discovery, and publication failures belong to one physical root.
    private static void independentRegions(Path root, Path auth, Path custom, Source legacy, Source modern,
        ModelIndexCache.GlobalInventory inventory) throws IOException {
        byte[] original = Files.readAllBytes(INDEX);
        var denied = new ModelScanReport.Builder();
        denied.failure(CatalogRootKind.AUTH, "auth.ysm", new AccessDeniedException("fixture"));
        var localFailure = denied.finish();
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(legacy, "legacy") && ModelIndexCache.restoreIfHit(modern, "modern"),
            "complete global discovery while auth is unreadable");
        observe(root, auth, custom);
        var globalOnly = ModelIndexCache.finalizeObservedCatalog(localFailure, null, root, auth, custom);
        check(!globalOnly.confirmsAbsence() && !globalOnly.indexPublished() && globalOnly.globalPublished()
            && Arrays.equals(Files.readAllBytes(INDEX), original), "auth access failure keeps the old instance index");
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(legacy, "legacy") && ModelIndexCache.restoreIfHit(modern, "modern"),
            "global sources restored before incomplete instance discovery");
        observe(root, custom);
        var missing = ModelIndexCache.finalizeCatalog(null, root, auth, custom);
        check(!missing.confirmsAbsence() && !missing.indexPublished() && missing.globalPublished(),
            "missing local inventory cannot block global publication");

        Files.delete(INDEX);
        Files.createDirectory(INDEX);
        Path occupied = Files.createFile(INDEX.resolve("occupied"));
        try {
            ModelIndexCache.beginReload();
            check(ModelIndexCache.restoreIfHit(legacy, "legacy") && ModelIndexCache.restoreIfHit(modern, "modern"),
                "global discovery independent of instance sidecar");
            var failed = finish(root, auth, custom);
            check(!failed.indexPublished() && failed.globalPublished()
                && inventory.equals(ModelIndexCache.globalInventory(failed.global())),
                "failed sidecar write still yields an independently verifiable global publication");
            String removed = "7".repeat(32);
            check(GlobalCache.publishBytes(Role.CATALOG, inventory.scope(), removed, ModelIndexCache.GLOBAL_SCHEMA,
                new byte[] { 1, 2, 3 }), "unlinked global object fixture");
            check(CacheMaintenance.finishStartupScan(false, globalOnly.global(), localFailure, Map.of(), Map.of()) > 0
                && !GlobalCache.contains(Role.CATALOG, inventory.scope(), removed, ModelIndexCache.GLOBAL_SCHEMA)
                && inventory.equals(ModelIndexCache.globalInventory(globalOnly.global())),
                "local access failure and missing sidecar allow only the confirmed global cleanup");
        } finally {
            Files.delete(occupied);
            Files.delete(INDEX);
            Files.write(INDEX, original);
        }

        denied = new ModelScanReport.Builder();
        denied.failure(CatalogRootKind.GLOBAL, "modern.ysm", new AccessDeniedException("fixture"));
        ModelIndexCache.beginReload();
        check(ModelIndexCache.restoreIfHit(legacy, "legacy"), "one global entry observed before access failure");
        observe(root, auth, custom);
        var localOnly = ModelIndexCache.finalizeObservedCatalog(denied.finish(), null, root, auth, custom);
        check(!localOnly.confirmsAbsence() && localOnly.indexPublished() && !localOnly.globalPublished()
            && inventory.equals(ModelIndexCache.globalInventory(globalOnly.global())),
            "global access failure preserves shared metadata and permits independent instance publication");
        var preserved = json(Files.readAllBytes(INDEX));
        check(at(preserved, "modern") != null && at(preserved, "legacy") != null,
            "partial global observations cannot remove the prior global working copies");
        var old = json(original);
        old.addProperty("version", 4);
        Files.writeString(INDEX, ysmu.GSON.toJson(old));
        ModelIndexCache.beginReload();
        observe(auth, custom);
        var unverified = ModelIndexCache.finalizeCatalog(null, root, auth, custom);
        check(!unverified.indexPublished() && !unverified.globalPublished()
            && json(Files.readAllBytes(INDEX)).get("version").getAsInt() == 4,
            "incomplete global discovery cannot retire older working copies during sidecar migration");
        Files.write(INDEX, original);
    }

    private static ServerModelInfo legacyInfo(String text) throws IOException {
        var info = new ServerModelInfo(Set.of("skin.png"), Type.YSM);
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        info.setMd5(Md5Utils.md5Hex(bytes).toUpperCase(Locale.ROOT));
        Files.write(CACHE_SERVER.resolve(info.getMd5()), bytes);
        return info;
    }

    private static long fileCount(Path pool) throws IOException {
        try (var children = Files.list(pool)) {
            return children.count();
        }
    }

    private static Path findObject(Path pool, byte[] bytes) throws IOException {
        try (var children = Files.list(pool)) {
            for (var file : children.toList()) {
                if (Files.isRegularFile(file) && Arrays.equals(Files.readAllBytes(file), bytes)) return file;
            }
        }
        throw new AssertionError("missing converted fixture");
    }

    private static void publish(String scope, String version, JsonObject snapshot) {
        check(GlobalCache.publishBytes(Role.CATALOG, "sources", scope, version,
            ysmu.GSON.toJson(snapshot).getBytes(StandardCharsets.UTF_8)), "fixture snapshot published");
    }

    private static JsonObject json(byte[] bytes) {
        return ysmu.GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
    }

    private static JsonObject at(JsonObject snapshot, String id) {
        for (var entry : snapshot.getAsJsonArray("entries")) {
            if (entry.getAsJsonObject().get("modelId").getAsString().equals(id)) return entry.getAsJsonObject();
        }
        throw new AssertionError("missing source " + id);
    }

    private static void expectMiss(Source source, String reason) {
        ModelIndexCache.beginReload();
        try {
            check(!ModelIndexCache.restoreIfHit(source, "legacy"), reason);
        } finally {
            ModelIndexCache.uninstall();
        }
    }

    private static ModelIndexCache.Finalization finish(Path... roots) {
        observe(roots);
        return ModelIndexCache.finalizeCatalog(null, roots);
    }

    private static void observe(Path... roots) {
        for (Path root : roots) {
            ModelIndexCache.observe(ScanTree.capture(root));
            for (Scanner scanner : Scanner.values()) ModelIndexCache.scanCompleted(scanner, root);
        }
    }

    private static void rejectInventory(ModelIndexCache.Finalization result, String reason) {
        try {
            ModelIndexCache.globalInventory(result.global());
            throw new AssertionError(reason);
        } catch (IOException expected) {
            checks++;
        }
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }
}
