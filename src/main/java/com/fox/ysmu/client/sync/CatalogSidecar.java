package com.fox.ysmu.client.sync;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.ClientModelMetadataRegistry;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.animation.molang.PackUserFunctions;
import com.fox.ysmu.client.audio.YSMSoundManager;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import rip.ysm.security.YsmCrypt;

/**
 * 评审 16 的加密目录侧车。首次解析后把目录所需的贴图名、预览/语言/链接、作者、函数和声音名称
 * 写到客户端缓存目录；后续同步只解密侧车并建立目录，内容载荷留到第一次展示再从加密客户端缓存读取。
 *
 * <p>
 * 侧车使用本机稳定的 local client key 加密，不是远端会话的临时 clientKey；不含几何/动画/贴图字节，
 * 因此不会把受限模型的完整载荷另存一份明文。侧车损坏或版本不符时调用方回退到完整解析。
 * </p>
 */
final class CatalogSidecar {

    private static final int VERSION = 2;
    private static final String DIRECTORY = "catalog";

    private CatalogSidecar() {}

    static void write(long hash1, long hash2, ModelData data, List<RawYsmModel.RawMetadata.Author> authors,
        Map<String, Integer> soundNames, Map<String, RawYsmModel.RawDataFile> functionFiles) {
        byte[] key = OpenYsmModelSyncClient.localClientKey();
        if (key == null || data == null) {
            return;
        }
        try {
            StoredCatalog stored = new StoredCatalog();
            stored.version = VERSION;
            stored.modelId = data.getModelId();
            // 整张贴图键表，而不是玩家皮肤子集：目录阶段也要回答“这个模型有没有 arrow/boat 子实体贴图”。
            stored.textures = new ArrayList<>(data.getTexture()
                .keySet());
            stored.projectileMatchIds = subEntityMatchIds(data, ModelData.PROJECTILE_KEY_PREFIX);
            stored.vehicleMatchIds = subEntityMatchIds(data, ModelData.VEHICLE_KEY_PREFIX);
            stored.previewAnimation = data.getPreviewAnimation();
            stored.disablePreviewRotation = data.isDisablePreviewRotation();
            stored.links = new LinkedHashMap<>(data.getLinks());
            stored.languageFiles = new LinkedHashMap<>(data.getLanguageFiles());
            stored.guiImages = new LinkedHashMap<>(data.getGuiImages());
            stored.wheelDeclarations = data.getWheelDeclarations()
                .encode();
            stored.authors = new ArrayList<>(authors);
            stored.soundNames = new LinkedHashMap<>(soundNames);
            stored.functionFiles = new LinkedHashMap<>(functionFiles);
            byte[] json = ysmu.GSON.toJson(stored)
                .getBytes(StandardCharsets.UTF_8);
            byte[] encrypted = YsmCrypt.encrypt(json, key, false)
                .data();
            writeAtomically(file(hash1, hash2), encrypted);
        } catch (Exception failure) {
            ysmu.LOG.warn("Failed to write catalog sidecar for {}: {}", data.getModelId(), failure.getMessage());
        }
    }

    static StoredCatalog read(long hash1, long hash2) {
        byte[] key = OpenYsmModelSyncClient.localClientKey();
        if (key == null) {
            return null;
        }
        File file = file(hash1, hash2).toFile();
        if (!file.isFile()) {
            return null;
        }
        try {
            byte[] clear = YsmCrypt.decrypt(Files.readAllBytes(file.toPath()), key);
            if (clear == null) {
                return null;
            }
            StoredCatalog stored = ysmu.GSON.fromJson(new String(clear, StandardCharsets.UTF_8), StoredCatalog.class);
            return stored != null && stored.version == VERSION ? stored : null;
        } catch (Exception failure) {
            return null;
        }
    }

    /** 子实体 match id 在几何键与预解析几何键里二选一，与 ClientModelManager.geometryKeys 的口径一致。 */
    private static List<String> subEntityMatchIds(ModelData data, String prefix) {
        List<String> matchIds = new ArrayList<>();
        collectSubEntityMatchIds(matchIds, data.getModel()
            .keySet(), prefix);
        collectSubEntityMatchIds(matchIds, data.getPreParsedGeometry()
            .keySet(), prefix);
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
        try {
            Files.deleteIfExists(file(hash1, hash2));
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
        Path temp = Files.createTempFile(directory, target.getFileName()
            .toString(), ".tmp");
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
                languageFiles);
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
                        scriptControls.put(controlSlot, body);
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
            Map<ResourceLocation, List<String>> modelIndex, Map<ResourceLocation, List<ResourceLocation>> textureIndex) {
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
