package com.fox.ysmu.client.sync;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.audio.YSMSoundManager;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.storage.StorageFile;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;
import com.google.gson.stream.JsonReader;

import rip.ysm.algorithms.CityHash;
import rip.ysm.security.YsmCrypt;

/**
 * 评审 16 的加密目录侧车。首次解析后把目录所需的贴图名、预览/语言/链接、作者、函数和声音名称
 * 写到客户端缓存目录；后续同步只解密侧车并建立目录，内容载荷留到第一次展示再从加密客户端缓存读取。
 *
 * <p>
 * 侧车使用本机稳定的 local client key 加密，不是远端会话的临时 clientKey；不含几何/动画/贴图字节，
 * 因此不会把受限模型的完整载荷另存一份明文。侧车损坏或版本不符时调用方回退到完整解析。
 * </p>
 *
 * <p>
 * 侧车以内容 hash 对命名；同一路径上已有完整且版本匹配的侧车时直接复用，不重复序列化/加密/原子写。完整读取失败过
 * 的路径会被记下，下一次成功解析后的写入绕过前缀复用修复一次，随后恢复正常复用。读取还要求结构完整：Gson 能把
 * {@code "textures":null} 解析成一个合法对象，但目录无法用它登记模型，所以这种文件按未命中处理并触发同一修复路径。
 * </p>
 */
final class CatalogSidecar {

    /**
     * Bump whenever the encoded fields or their meaning change. The reuse check trusts this value, so a shape change
     * without a bump would keep serving the previous build's sidecar.
     */
    // v3 carries the full MAIN roaming inventory even while the animation payload is still parked.
    private static final int VERSION = 4;
    private static final String DIRECTORY = "catalog";
    /** Plaintext prefix long enough for the leading JSON fields, including a reordered {@code version} key. */
    private static final int HEADER_BYTES = 128;
    private static final AtomicLong WRITES = new AtomicLong();
    private static final AtomicLong REUSES = new AtomicLong();
    /**
     * Sidecars whose full read failed in this process. The reuse check only inspects the encrypted prefix and the
     * trailer, so a body that no longer parses (truncated JSON, a duplicate field whose last value is invalid, a
     * damaged
     * GUI image) would otherwise be reused forever. Keyed by the sidecar path, which is the content hash pair, so one
     * model never inherits another's mark; a {@link #VERSION} bump ships in a new process with an empty set. Concurrent
     * because sync workers read and parse different models in parallel.
     */
    private static final Set<Path> REFRESH_REQUIRED = ConcurrentHashMap.newKeySet();

    private CatalogSidecar() {}

    static void write(long hash1, long hash2, ModelData data, List<RawYsmModel.RawMetadata.Author> authors,
        Map<String, Integer> soundNames, Map<String, RawYsmModel.RawDataFile> functionFiles) {
        byte[] key = OpenYsmModelSyncClient.localClientKey();
        if (key == null || data == null) {
            return;
        }
        Path target = file(hash1, hash2);
        // A failed full read is the one piece of evidence the prefix check cannot see: the body can be unparseable
        // while the version prefix and trailer are still intact. Honour such a mark once, then clear it after the
        // successful atomic replace below; an ordinary hot start has no mark and keeps the reuse shortcut.
        if (!REFRESH_REQUIRED.contains(target) && hasCurrentSidecar(target, key)) {
            REUSES.incrementAndGet();
            return;
        }
        try {
            StoredCatalog stored = new StoredCatalog();
            stored.version = VERSION;
            stored.modelId = data.getModelId();
            // 整张贴图键表，而不是玩家皮肤子集：目录阶段也要回答“这个模型有没有 arrow/boat 子实体贴图”。
            stored.textures = new ArrayList<>(
                data.getTexture()
                    .keySet());
            stored.projectileMatchIds = subEntityMatchIds(data, ModelData.PROJECTILE_KEY_PREFIX);
            stored.vehicleMatchIds = subEntityMatchIds(data, ModelData.VEHICLE_KEY_PREFIX);
            stored.declaredDefaultTexture = data.getInfo()
                .getDeclaredDefaultTexture();
            stored.previewAnimation = data.getPreviewAnimation();
            stored.disablePreviewRotation = data.isDisablePreviewRotation();
            stored.links = new LinkedHashMap<>(data.getLinks());
            stored.languageFiles = new LinkedHashMap<>(data.getLanguageFiles());
            stored.guiImages = new LinkedHashMap<>(data.getGuiImages());
            stored.wheelDeclarations = ModelIdentities.catalogDeclarations(data)
                .encode();
            stored.authors = new ArrayList<>(authors);
            stored.soundNames = new LinkedHashMap<>(soundNames);
            stored.functionFiles = new LinkedHashMap<>(functionFiles);
            byte[] json = ysmu.GSON.toJson(stored)
                .getBytes(StandardCharsets.UTF_8);
            byte[] encrypted = YsmCrypt.encrypt(json, key, false)
                .data();
            writeAtomically(target, encrypted);
            REFRESH_REQUIRED.remove(target);
            WRITES.incrementAndGet();
        } catch (Exception failure) {
            ysmu.LOG.warn("Failed to write catalog sidecar for {}: {}", data.getModelId(), failure.getMessage());
        }
    }

    /**
     * True when {@code target} already holds a readable sidecar of this {@link #VERSION} for the same content
     * identity.
     *
     * <p>
     * The file name is the model payload hash pair, and that hash already covers the payload's own sha256, the
     * bake/sync format and the sound policy ({@code ModelCacheWriter.hashSourceFor}), so a sidecar at this path
     * describes exactly the catalog this parse would build. {@code modelId} is the only field that can differ per
     * call, and catalog registration overwrites it from the current context. Version plus the encrypted trailer is
     * therefore the whole reuse condition.
     * </p>
     *
     * <p>
     * The check reads the ciphertext once and verifies the trailer hash, but it never decrypts or parses the whole
     * sidecar: the version lives in the first JSON field, so only a small prefix is decrypted through the same
     * {@link YsmCrypt#decrypt} path (a synthetic short packet with a recomputed trailer, valid because the stream
     * cipher's keystream does not depend on the total length). Real sidecars carry GUI images and script bodies and
     * reach several megabytes; serializing, encrypting and atomically replacing one costs far more than one read
     * plus a hash pass. A missing, truncated, damaged, old-version or differently keyed sidecar returns
     * {@code false}, and the caller keeps the original write path and its failure handling.
     * </p>
     *
     * <p>
     * This is a reuse gate, not a readability proof: the body is never parsed here. A {@link #read} that fails on an
     * existing file leaves its path in {@link #REFRESH_REQUIRED}, and {@link #write} consults that set before trusting
     * this check.
     * </p>
     */
    private static boolean hasCurrentSidecar(Path target, byte[] key) {
        try (var binding = StorageTrace.batch(ResourceTrace.client())) {
            if (!Files.isRegularFile(target)) {
                return false;
            }
            byte[] packet = StorageFile.readAllBytes(target, StorageFile.Target.INDEX);
            int payloadLength = packet.length - 8;
            if (payloadLength <= HEADER_BYTES) {
                return false;
            }
            long trailer = ByteBuffer.wrap(packet, payloadLength, 8)
                .order(ByteOrder.LITTLE_ENDIAN)
                .getLong();
            if (trailer != new CityHash().hash64WithSeed(packet, 0, payloadLength, YsmCrypt.SEED_PACKET_VERIFICATION)) {
                return false;
            }
            // YsmCrypt.decrypt only looks at the bytes it is given, so a short prefix plus a trailer computed over
            // that prefix decrypts to the first HEADER_BYTES plaintext bytes. XChaCha20 and the MT19937 XOR are
            // stream ciphers: their keystream for offset 0 does not depend on how many bytes follow.
            byte[] prefix = Arrays.copyOf(packet, HEADER_BYTES + 8);
            long prefixHash = new CityHash().hash64WithSeed(prefix, 0, HEADER_BYTES, YsmCrypt.SEED_PACKET_VERIFICATION);
            ByteBuffer.wrap(prefix, HEADER_BYTES, 8)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putLong(prefixHash);
            byte[] clear = YsmCrypt.decrypt(prefix, key);
            return clear != null && versionOf(clear) == VERSION;
        } catch (Exception unreadable) {
            return false;
        }
    }

    /** Reads only the leading {@code version} field from the decrypted prefix; any truncation rejects the reuse. */
    private static int versionOf(byte[] clear) throws Exception {
        try (JsonReader reader = new JsonReader(new StringReader(new String(clear, StandardCharsets.UTF_8)))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if ("version".equals(name)) {
                    return reader.nextInt();
                }
                reader.skipValue();
            }
            return -1;
        }
    }

    /** Process-wide count of sidecars that were actually serialized, encrypted and written; diagnostics only. */
    static long writeCount() {
        return WRITES.get();
    }

    /** Process-wide count of writes skipped because a current sidecar was already on disk; diagnostics only. */
    static long reuseCount() {
        return REUSES.get();
    }

    static StoredCatalog read(long hash1, long hash2) {
        byte[] key = OpenYsmModelSyncClient.localClientKey();
        if (key == null) {
            return null;
        }
        Path target = file(hash1, hash2);
        if (!Files.isRegularFile(target)) {
            return null;
        }
        try (var binding = StorageTrace.batch(ResourceTrace.client())) {
            byte[] clear = YsmCrypt.decrypt(StorageFile.readAllBytes(target, StorageFile.Target.INDEX), key);
            if (clear == null) {
                REFRESH_REQUIRED.add(target);
                return null;
            }
            StoredCatalog stored = ysmu.GSON.fromJson(new String(clear, StandardCharsets.UTF_8), StoredCatalog.class);
            if (stored == null || stored.version != VERSION || !isComplete(stored)) {
                // Includes a duplicate version key whose first value satisfied hasCurrentSidecar's prefix read but
                // whose last value (the one Gson applies) does not match, and a well-formed JSON body that lost a
                // field the catalog needs (e.g. "textures": null), which would otherwise be reused forever.
                REFRESH_REQUIRED.add(target);
                return null;
            }
            REFRESH_REQUIRED.remove(target);
            return stored;
        } catch (Exception failure) {
            REFRESH_REQUIRED.add(target);
            return null;
        }
    }

    /**
     * Structural check for a decrypted sidecar. {@link #write} always emits every reference field below, and the
     * catalog side cannot substitute null for any of them: {@code textures} is iterated by
     * {@link StoredCatalog#toCatalogData} and {@code modelId} identifies the registered model, while the remaining
     * maps/lists are the tables the catalog registration and auxiliary indexes are built from. An explicit JSON null
     * or a missing key leaves the Gson field null without a parse error, which is exactly the shape that used to be
     * accepted and then thrown out of {@code toCatalogData}. Null is not the empty value: empty maps, lists and strings
     * are legal and are emitted as such; only a malformed or foreign file lacks the field, so treating it as invalid
     * makes the next write repair it once.
     */
    private static boolean isComplete(StoredCatalog stored) {
        return stored.modelId != null && stored.textures != null
            && stored.projectileMatchIds != null
            && stored.vehicleMatchIds != null
            && stored.previewAnimation != null
            && stored.links != null
            && stored.languageFiles != null
            && stored.guiImages != null
            && stored.wheelDeclarations != null
            && stored.authors != null
            && stored.soundNames != null
            && stored.functionFiles != null;
    }

    /** 子实体 match id 在几何键与预解析几何键里二选一，与 ClientModelManager.geometryKeys 的口径一致。 */
    private static List<String> subEntityMatchIds(ModelData data, String prefix) {
        List<String> matchIds = new ArrayList<>();
        collectSubEntityMatchIds(
            matchIds,
            data.getModel()
                .keySet(),
            prefix);
        collectSubEntityMatchIds(
            matchIds,
            data.getPreParsedGeometry()
                .keySet(),
            prefix);
        return matchIds;
    }

    private static void collectSubEntityMatchIds(List<String> matchIds, Iterable<String> keys, String prefix) {
        for (String key : keys) {
            if (key.startsWith(prefix)) {
                String matchId = key.substring(prefix.length());
                if (!matchId.isEmpty() && !matchIds.contains(matchId)) {
                    matchIds.add(matchId);
                }
            }
        }
    }

    /** 夹具清理；生产路径不做删除，侧车按内容 hash 命名，旧 hash 不会命中。 */
    static void delete(long hash1, long hash2) {
        Path target = file(hash1, hash2);
        REFRESH_REQUIRED.remove(target);
        try {
            Files.deleteIfExists(target);
        } catch (Exception ignored) {
            // best effort
        }
    }

    private static Path file(long hash1, long hash2) {
        return ServerModelManager.CACHE_CLIENT.resolve(DIRECTORY)
            .resolve(String.format("%016x%016x.ysmc", hash1, hash2));
    }

    private static void writeAtomically(Path target, byte[] bytes) throws Exception {
        Path directory = target.getParent();
        Files.createDirectories(directory);
        Path temp = Files.createTempFile(
            directory,
            target.getFileName()
                .toString(),
            ".tmp");
        try {
            Files.write(temp, bytes);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicUnsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** 磁盘侧车形状；只含目录需要的字段，不含几何/动画/贴图字节。Gson 负责 byte[] 的 base64。 */
    static final class StoredCatalog {

        int version;
        String modelId;
        List<String> textures;
        /** 子实体 match id；目录阶段没有几何键，必须单独带过来才能恢复箭头/载具的替换索引。 */
        List<String> projectileMatchIds;
        List<String> vehicleMatchIds;
        String declaredDefaultTexture;
        String previewAnimation;
        boolean disablePreviewRotation;
        Map<String, String> links;
        Map<String, Map<String, String>> languageFiles;
        Map<String, byte[]> guiImages;
        String wheelDeclarations;
        List<RawYsmModel.RawMetadata.Author> authors;
        Map<String, Integer> soundNames;
        Map<String, RawYsmModel.RawDataFile> functionFiles;

        /**
         * 建立只够目录使用的 ModelData：贴图键存在但字节为空；registerAll 会索引目录和声明，
         * 随后 markCatalogContentReloadable 会立即丢弃这份占位载荷。
         */
        ModelData toCatalogData() {
            Map<String, byte[]> texture = new LinkedHashMap<>();
            for (String name : textures) {
                texture.put(name, new byte[0]);
            }
            WheelDeclarations wheel = wheelDeclarations == null || wheelDeclarations.isEmpty()
                ? WheelDeclarations.empty()
                : WheelDeclarations.decode(wheelDeclarations);
            return new ModelData(
                modelId,
                Type.FOLDER,
                Collections.emptyMap(),
                texture,
                Collections.emptyMap(),
                guiImages,
                wheel,
                Collections.emptyMap(),
                links,
                previewAnimation,
                disablePreviewRotation,
                languageFiles,
                declaredDefaultTexture == null ? "" : declaredDefaultTexture);
        }

        /**
         * 目录阶段登记作者、声音名称、子实体替换索引和脚本；这些在真正内容解析之前也必须可用。
         * {@code registerAll} 因为没有几何键会清掉子实体索引，所以这里必须补回。
         */
        void applyAuxiliary(String modelIdPath) {
            ResourceLocation modelId = new ResourceLocation(ysmu.MODID, modelIdPath);
            ResourceLocation mainModelId = ModelIdUtil.getMainId(modelId);
            if (authors != null && !authors.isEmpty()) {
                ClientModelMetadataRegistry.acceptStructuredAuthors(modelId, authors);
            }
            if (soundNames != null && !soundNames.isEmpty()) {
                YSMSoundManager.registerModelSoundNames(mainModelId, soundNames);
            }
            applySubEntityIndex(
                modelId,
                projectileMatchIds,
                ModelData.PROJECTILE_KEY_PREFIX,
                ClientModelManager.PROJECTILE_MODEL_IDS,
                ClientModelManager.PROJECTILE_TEXTURE_IDS);
            applySubEntityIndex(
                modelId,
                vehicleMatchIds,
                ModelData.VEHICLE_KEY_PREFIX,
                ClientModelManager.VEHICLE_MODEL_IDS,
                ClientModelManager.VEHICLE_TEXTURE_IDS);
            if (functionFiles == null || functionFiles.isEmpty()) {
                return;
            }
            Map<String, String> scriptFunctions = new LinkedHashMap<>();
            Map<String, List<String>> scriptEvents = new LinkedHashMap<>();
            Map<String, String> scriptControls = new LinkedHashMap<>();
            for (Map.Entry<String, RawYsmModel.RawDataFile> entry : functionFiles.entrySet()) {
                RawYsmModel.RawDataFile file = entry.getValue();
                if (file == null || file.data == null) {
                    continue;
                }
                String controlSlot = MolangScriptRegistry.controlSlotOf(entry.getKey());
                if (controlSlot != null) {
                    String body = MolangScriptRegistry.decode(file.data);
                    if (body != null && !body.trim()
                        .isEmpty()) {
                        scriptControls.putIfAbsent(controlSlot, body);
                    }
                    continue;
                }
                String name = MolangScriptRegistry.functionNameOf(entry.getKey());
                if (name == null) {
                    continue;
                }
                String body = MolangScriptRegistry.decode(file.data);
                if (body == null || body.trim()
                    .isEmpty()) {
                    continue;
                }
                scriptFunctions.put(name, body);
                String event = MolangScriptRegistry.eventOf(entry.getKey());
                if (event != null) {
                    scriptEvents.computeIfAbsent(event, key -> new ArrayList<>())
                        .add(name);
                }
            }
            PackUserFunctions.register(modelId, functionFiles);
            MolangScriptRegistry.register(mainModelId, scriptFunctions, scriptEvents, scriptControls);
        }

        private void applySubEntityIndex(ResourceLocation modelId, List<String> matchIds, String prefix,
            Map<ResourceLocation, List<String>> modelIndex,
            Map<ResourceLocation, List<ResourceLocation>> textureIndex) {
            if (matchIds == null || matchIds.isEmpty()) {
                modelIndex.remove(modelId);
                textureIndex.remove(modelId);
                return;
            }
            modelIndex.put(modelId, new ArrayList<>(matchIds));
            List<ResourceLocation> textureIds = new ArrayList<>();
            if (textures != null) {
                for (String name : textures) {
                    if (name.startsWith(prefix)) {
                        textureIds.add(ModelIdUtil.getSubModelId(modelId, name));
                    }
                }
            }
            if (textureIds.isEmpty()) {
                textureIndex.remove(modelId);
            } else {
                textureIndex.put(modelId, textureIds);
            }
        }
    }
}
