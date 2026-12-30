package com.fox.ysmu.model.format;

import static com.fox.ysmu.model.ServerModelManager.CACHE_SERVER;
import static com.fox.ysmu.model.ServerModelManager.OPEN_YSM_SERVER_KEY;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.fox.ysmu.Config;
import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.storage.StorageFile;
import com.fox.ysmu.util.Md5Utils;
import com.fox.ysmu.ysmu;

import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YsmCrypt;

public final class ModelCacheWriter {

    private static final int OPEN_YSM_SYNC_FORMAT = 32;
    private static final AtomicLong LEGACY_WRITES = new AtomicLong();
    private static final AtomicLong LEGACY_REUSES = new AtomicLong();
    private static final AtomicLong OPEN_YSM_WRITES = new AtomicLong();
    private static final AtomicLong OPEN_YSM_REUSES = new AtomicLong();

    /** 评审 13：每轮 reload 的冷烘焙统计；reset 由 reload 起点调用，日志在发布后输出。 */
    public static void resetBakeStats() {
        LEGACY_WRITES.set(0L);
        LEGACY_REUSES.set(0L);
        OPEN_YSM_WRITES.set(0L);
        OPEN_YSM_REUSES.set(0L);
    }

    public static long legacyWrites() {
        return LEGACY_WRITES.get();
    }

    public static long legacyReuses() {
        return LEGACY_REUSES.get();
    }

    public static long openYsmWrites() {
        return OPEN_YSM_WRITES.get();
    }

    public static long openYsmReuses() {
        return OPEN_YSM_REUSES.get();
    }

    /**
     * Bump this whenever the baked payload changes meaning - the serializer, {@code RawYsmModelAdapter}, or which
     * parts of a model the deserializer bakes.
     * <p>
     * The sync cache file name is derived from the model's own sha256 (see {@link #hashSourceFor}), which says
     * nothing about the code that baked it. Without this salt a payload written by an older build keeps passing
     * {@link #isStoredOpenYsmCacheValid} - the signature still matches - and is served to every client whose cache
     * hashes match as well, so a model can stay invisible across reloads and restarts even after the bug that baked
     * it was fixed. Bumping the value changes every hash, which re-bakes the payload and makes the client miss.
     *
     * <p>
     * 3 -> 4: {@code YSMBinarySerializer.writeAnimationFileContent} now appends Bedrock's per-animation
     * {@code anim_speed} / {@code anim_time_update} to every animation record of a baked payload. A payload baked
     * before this change does not carry them and the reader would read the next animation's name as a flag byte, so
     * every cache written by bake version 3 has to be re-baked rather than served.
     *
     * <p>
     * 4 -> 5: {@code RawYsmModelAdapter.getExtraAnimationNames} now fills the wheel labels for a pack whose
     * {@code extra_animation} uses <b>named</b> keys (LaPluma 2.5.3's {@code HI}/{@code WHAT}/{@code Bird}/… and the
     * {@code #} sub-menus) instead of the {@code extra0..extra7} slots; before it, such a pack produced an empty
     * array. On the OpenYSM channel the labels are computed by the client from the raw model it just received, so
     * that half heals itself - but on the <b>legacy</b> channel (and for any model the server bakes, e.g. a flat
     * folder or a bare-YSGP {@code .ysm}) the {@code ModelData} is baked into the cache file by the server, so a
     * payload baked by an older build keeps carrying the empty array and the named pack's roulette stays empty no
     * matter what the client does.
     *
     * <p>
     * 5 -> 6: {@code RawYsmModelAdapter} now forwards {@code raw.vehicles} as well - the {@code vehicle_<matchId>}
     * geometry, its {@code vehicle_<matchId>_<file>.png} textures, the {@code vehicle_<matchId>} animation set and the
     * {@code vehicle_ctrl_<matchId>} controller. A payload baked before this change carries none of those keys, so the
     * vehicle renderer would find no geometry for a vehicle the pack does declare and fall back to drawing the host
     * (vanilla boat / minecart / pig / horse) - a payload that looks valid and is simply missing a target kind.
     */
    // 6 -> 7: folder timelines honour merge_multiline_expr (upstream default false), and
    // adapter metadata changes require a re-bake even when the source signature still matches.
    // 7 -> 8: the folder cube bake ({@code YSMFolderDeserializer.CubeBakeTransform}) now applies the cube
    // rotation in the renderer's order (X then Y then Z, i.e. JOML's {@code Rz * Ry * Rx}); the previous
    // reverse order placed every multi-axis-rotated cube (hair, clothing, tilted decals) somewhere else in
    // the baked payload than the legacy channel draws it. Every folder model - including the built-in
    // default fallback - must be re-baked instead of being served from a cache written by bake version 7.
    // 8 -> 9: YSMFolderDeserializer.parseGlobalResources now reads the manifest's files.sound_path /
    // files.function_path / files.language_path (with the deprecated files.player.sound_path fallback) instead of
    // the hard-coded sounds/functions/lang prefixes. A pack that renamed one of those directories now contributes
    // sounds/functions/language tables it never did before; a payload baked by an older build has them missing
    // while the source signature still matches, so it must be re-baked rather than served.
    // 9 -> 10: the folder cube bake now keeps upstream's two mirror flags apart
    // (YSMFolderDeserializer.parseCube/bakeFace): `mirroredLayout = boneMirror || cube.mirror` selects the corner
    // group while only the cube's own `mirror` flips the uv order and the normal x sign
    // (tmp/YesSteveModel-dev-1.20/format/parser/GeoBuilder.java:120,122,125,142-157,251-253,282-285). The old bake
    // merged both into one flag, so every cube under a bone-declared mirror was baked with the opposite east/west and
    // up/down uv direction and normal sign relative to the legacy channel; those payloads must be re-baked.
    // 10 -> 11: two payload-meaning changes. (a) A payload's texture keys are now classified: the sub-entity
    // (projectile/vehicle) entries are no longer part of the model's skin list, so a payload baked by an older build
    // keeps offering an arrow's or a boat's texture as a selectable skin. (b) a legacy (format <= 15) .ysm's author
    // avatars are no longer baked into the player texture list - they are baked as the authors' avatars instead
    // (YSMBinaryDeserializer.assignLegacyAvatars), so an old payload carries them on the wrong side entirely. Both
    // are baked-payload meanings, so every cache has to be re-baked rather than served.
    // 11 -> 12: flat legacy sources now carry their arrow render target, including its optional animation.
    // 12 -> 13: MXC targets carry body/arm numeric types and animation-domain types into the existing sync format.
    // 13 -> 15: preserve source origin and default-animation provenance. Version 14 was an intermediate
    // rejected payload with a duplicate legacy origin field; invalidate it as well as pre-origin caches.
    // 15 -> 16: historical decoder now follows upstream v1..32 layouts, property order,
    // nullable resources and replacement match vectors; old baked meanings must be rebuilt.
    // 16 stays: the Jackson boolean-coercion acceptance fix only widened the validation gate, while the folder bake
    // keeps Gson's getBool for `mirror` (YSMFolderDeserializer.parseGeometry/parseCube). That makes the baked mirror
    // geometry byte-identical to 86c8923 again; the intermediate Jackson-valued bake existed only on this unmerged
    // branch, so a salt bump would force a full re-bake for no payload difference.
    // 19 preserves repeated controller entries in folder and MXC conversions and rebuilds MAIN roaming declarations.
    // 20 carries the canonical source identity for models without an explicit declaration.
    // 20 -> 21: Vector3v.java:24-41 and Animation.java:153-178,194-202. Rebuild stale scalar channels,
    // inferred durations and same-time sound lists, even if a development build used the same source hash.
    // 22 carries the resolved default texture and source version for projectile and vehicle geometry.
    // 23 filters raw animation clips before either channel bakes a payload. An older sidecar can
    // contain local copies that change the fallback flag even when the source bytes are identical.
    // 24: ModelManifestLookup.java:13-28. Older v32 caches can hold the first projectile or vehicle
    // texture even when the target declares a different default, including its material components.
    static final int OPEN_YSM_BAKE_VERSION = 24;

    /**
     * M-19:传统缓存容器的最小长度 = 幻数/版本(8) + 载荷 MD5(16) + 至少一个 AES 分组(16)。
     * 短于它的"缓存"一定是坏文件,不允许写盘。
     */
    private static final int MIN_CACHE_FILE_LENGTH = 8 + ServerModelInfo.CACHE_HEADER_MD5_LENGTH + 16;

    /**
     * M-19:OpenYSM 二进制同步载荷的最小长度(序列化后的干净字节,至少要有 format/footer 骨架)。
     */
    private static final int MIN_OPEN_YSM_PAYLOAD_LENGTH = 16;

    /** 本类原子写入使用的临时文件后缀(清理陈旧缓存时会连同它们一起回收)。 */
    private static final String TEMP_FILE_SUFFIX = ".tmp";

    private ModelCacheWriter() {}

    static ServerModelInfo write(ModelData data) throws Exception {
        // Legacy cache identity is the COMPLETE freshly baked container, not the source model hash. The v2 -> v3
        // model header and dedicated GUI map therefore change its MD5 even when the source pack is unchanged:
        // reload writes the new file, clients miss the new name, and a qualified startup can reclaim the retired file.
        // PASSWORD stays v2 (same AES key/IV); no key rotation or OpenYSM bake-salt bump is needed for this container.
        byte[] dataBytes = EncryptTools.assembleEncryptModels(data);
        data.getInfo()
            .setMd5(
                Md5Utils.md5Hex(dataBytes)
                    .toUpperCase(Locale.US),
                dataBytes.length);

        // M-19:写完之前的自检 —— 容器结构合法、头部 MD5 与载荷一致。
        if (dataBytes.length < MIN_CACHE_FILE_LENGTH) {
            throw new IOException("Refusing to write a truncated model cache (" + dataBytes.length + " bytes)");
        }

        String md5 = data.getInfo()
            .getMd5();
        File target = CACHE_SERVER.resolve(md5)
            .toFile();
        // M-09:文件名就是内容 MD5,磁盘上已有同名且内容一致的文件时直接复用,不再重写。
        if (isStoredLegacyCacheValid(target, md5)) {
            LEGACY_REUSES.incrementAndGet();
            return data.getInfo();
        }

        writeAtomically(target, dataBytes);
        LEGACY_WRITES.incrementAndGet();
        return data.getInfo();
    }

    static OpenYsmSyncInfo writeOpenYsm(RawYsmModel raw, String modelId, Path scanRoot) throws Exception {
        return writeOpenYsm(raw, modelId, scanRoot, null);
    }

    static OpenYsmSyncInfo writeOpenYsm(RawYsmModel raw, String modelId, Path scanRoot,
        MxcCatalogSource.Production production) throws Exception {
        if (OPEN_YSM_SERVER_KEY == null || OPEN_YSM_SERVER_KEY.length != 56) {
            throw new IllegalStateException("OpenYSM server key is not initialized");
        }

        String hashSource = production == null ? hashSourceFor(raw, modelId, scanRoot)
            : hashSourceForProduction(production);
        long[] hashes = YsmCrypt.calculateModelHashes(hashSource, OPEN_YSM_SERVER_KEY);
        String cacheFileName = String.format(Locale.US, "%016x%016x", hashes[0], hashes[1]);
        // RawModelAssembler.java:420-430. Folder/ZIP conversion binds its own verified thumbnail
        // alongside ServerModelInfo. Direct MXC already owns the chunk, so only prime its local card.
        if (raw.previewImage != null && raw.formatVersion != 65535) {
            var key = new PreviewKey(modelId, "o:" + Long.toHexString(hashes[0]) + ":" + Long.toHexString(hashes[1]));
            PreviewStore.server(scanRoot)
                .embedded(key, raw.previewImage);
        }
        File target = CACHE_SERVER.resolve(cacheFileName)
            .toFile();

        // M-09:复用磁盘上已通过签名校验(rip.ysm.security.YsmCrypt#verifyServerCache)的缓存,
        // 而不是每次 reload 都重算重写。
        if (isStoredOpenYsmCacheValid(target, hashes[0], hashes[1])) {
            OPEN_YSM_REUSES.incrementAndGet();
            return new OpenYsmSyncInfo(modelId, cacheFileName, hashes[0], hashes[1], OPEN_YSM_SYNC_FORMAT, false);
        }

        byte[] cacheBytes;
        try (YSMByteBuf serialized = serializeForOpenYsmSync(raw)) {
            if (serialized.getRawBuf()
                .readableBytes() < MIN_OPEN_YSM_PAYLOAD_LENGTH) {
                throw new IOException("Refusing to write a truncated OpenYSM cache for " + modelId);
            }
            cacheBytes = YsmCrypt.encryptServerCacheBuffer(serialized, OPEN_YSM_SERVER_KEY, hashes[0], hashes[1]);
        }
        writeAtomically(target, cacheBytes);
        OPEN_YSM_WRITES.incrementAndGet();
        return new OpenYsmSyncInfo(modelId, cacheFileName, hashes[0], hashes[1], OPEN_YSM_SYNC_FORMAT, false);
    }

    /**
     * M-10:名字 == 内容 MD5 的口径,见 {@link ServerModelInfo#matchesCacheContent(String, byte[])}。
     * <p>
     * 包内可见（不是 private）：{@code ModelIndexCache} 判断"索引命中"时调用的就是这一份判定，
     * 而不是自己再写一遍 —— 两边一旦分叉，索引就会重放一份完整路径不会复用的缓存。
     */
    static boolean isStoredLegacyCacheValid(File target, String expectedMd5) {
        if (expectedMd5 == null || !target.isFile()) {
            return false;
        }
        if (!ServerModelInfo.hasWellFormedCacheFileName(target.getName()) || !target.getName()
            .equalsIgnoreCase(expectedMd5)) {
            return false;
        }
        try {
            var digest = Md5Utils.newDigest();
            StorageFile.updateDigest(target.toPath(), StorageFile.Target.CACHE, digest, ModelScanWork.readBuffer());
            return ServerModelInfo.matchesCacheDigest(target.getName(), digest.digest());
        } catch (IOException e) {
            ysmu.LOG.warn("Failed to verify existing model cache {}", target, e);
            return false;
        }
    }

    /** 包内可见的理由同上：{@code ModelIndexCache} 必须用同一份签名判定，不能各写一份。 */
    static boolean isStoredOpenYsmCacheValid(File target, long hash1, long hash2) {
        if (!target.isFile()) {
            return false;
        }
        try {
            return StorageFile.verify(
                target.toPath(),
                StorageFile.Target.CACHE,
                input -> YsmCrypt.verifyServerCache(input, hash1, hash2, ModelScanWork.readBuffer()));
        } catch (IOException e) {
            ysmu.LOG.warn("Failed to verify existing OpenYSM cache {}", target, e);
            return false;
        }
    }

    /** 先写临时文件再原子替换,避免客户端/其他线程读到写了一半的缓存。 */
    private static void writeAtomically(File target, byte[] bytes) throws IOException {
        Path directory = target.toPath()
            .getParent();
        Path temp = Files.createTempFile(directory, target.getName(), TEMP_FILE_SUFFIX);
        try {
            Files.write(temp, bytes);
            try {
                Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailure) {
                Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * M-23:不再就地改共享的 {@link RawYsmModel}(dev 基线会在序列化期间把 {@code soundFiles}
     * 换成空表再换回来,任何并发的读者都可能看到一个被临时清空的模型)。
     * 这里改为写一个只替换 {@code soundFiles} 的浅拷贝。
     */
    private static YSMByteBuf serializeForOpenYsmSync(RawYsmModel raw) {
        RawYsmModel model = raw;
        if (!Config.ACCEPT_SOUND_FX && raw.soundFiles != null && !raw.soundFiles.isEmpty()) {
            model = copyWithoutSoundFiles(raw);
        }
        return YSMBinarySerializer.serialize(model, OPEN_YSM_SYNC_FORMAT, true);
    }

    private static RawYsmModel copyWithoutSoundFiles(RawYsmModel raw) {
        RawYsmModel copy = new RawYsmModel();
        copy.modelId = raw.modelId;
        copy.formatVersion = raw.formatVersion;
        copy.metadata = raw.metadata;
        copy.properties = raw.properties;
        copy.mainEntity = raw.mainEntity;
        copy.vehicles = raw.vehicles;
        copy.projectiles = raw.projectiles;
        copy.soundFiles = new LinkedHashMap<>();
        copy.functionFiles = raw.functionFiles;
        copy.languageFiles = raw.languageFiles;
        copy.footer = raw.footer;
        return copy;
    }

    /**
     * The content the sync cache hash is derived from.
     * <p>
     * The baked payload is identified by the model's own sha256, plus the {@link #OPEN_YSM_BAKE_VERSION}/
     * {@link #OPEN_YSM_SYNC_FORMAT} pair, so a build that bakes differently produces different hashes for the same
     * model instead of reusing the older payload.
     */
    static String hashSourceFor(RawYsmModel raw, String modelId) {
        return hashSourceFor(raw, modelId, null);
    }

    static String hashSourceFor(RawYsmModel raw, String modelId, Path scanRoot) {
        String content;
        if (raw != null && raw.properties != null
            && raw.properties.sha256 != null
            && !raw.properties.sha256.isEmpty()) {
            content = raw.properties.sha256;
        } else if (raw != null && raw.modelId != null && !raw.modelId.isEmpty()) {
            content = raw.modelId;
        } else {
            content = modelId;
        }
        // 评审 03：声音开关会改变最终载荷（serializeForOpenYsmSync 按它剥离 soundFiles），但它此前不在
        // 缓存身份里。把策略值加进 hash source，开关切换后文件名随之变化，第二层缓存不会再返回旧包。
        // BuiltinModelIndexTool.java:202-203 and BuiltinModelIndex.java:415-427. Identical folder
        // bytes can produce a complete intrinsic default or a deduplicated copy. The 1.7 cache is
        // keyed before serialization, so fence those policies here without changing stableModelId.
        // The null-raw call is the source index and must also observe changes to accepted history.
        String policy = "compiled";
        if (raw == null || raw.formatVersion == 65535) {
            policy = OpenYsmFormat.intrinsicDefault(scanRoot, modelId) ? "intrinsic"
                : DefaultAnimationProfile.importProfileHash();
        }
        // ModelSourceResolver.java:116-164 and ConvertedSourceIndexStore.java:53-79. The
        // source fingerprint also tracks the conversion contract. Leave unrelated baked
        // payloads alone when it changes.
        if (raw == null) policy += MANAGED_VERSION;
        return hashSource(content, policy);
    }

    private static final String MANAGED_VERSION = "|managed=1";

    // ManagedContainer.java:61-97. The port still exposes the original folder revision to
    // config/roaming and exports. Bind both identities to its v32 cache, independently of
    // which archive, directory or random local object name supplied the accepted bytes.
    static String hashSourceForProduction(MxcCatalogSource.Production production) {
        return hashSource(
            production.sourceRevision(),
            "compiled" + MANAGED_VERSION + "|container=" + production.containerId());
    }

    private static String hashSource(String content, String policy) {
        return OPEN_YSM_BAKE_VERSION + "|"
            + OPEN_YSM_SYNC_FORMAT
            + "|sound="
            + Config.ACCEPT_SOUND_FX
            + "|animations="
            + policy
            + '|'
            + content;
    }

    /** M-09:供 {@code ServerModelManager.reloadPacks()} 判断某个缓存文件本次是否仍被登记。 */
    public static boolean isRegisteredCacheFile(String fileName, Map<String, ServerModelInfo> legacy,
        Map<String, OpenYsmSyncInfo> openYsm) {
        for (ServerModelInfo info : legacy.values()) {
            if (info != null && info.getMd5() != null
                && info.getMd5()
                    .equalsIgnoreCase(fileName)) {
                return true;
            }
        }
        for (OpenYsmSyncInfo info : openYsm.values()) {
            if (info != null && fileName.equals(info.getCacheFileName())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 本轮登记的有效缓存文件名（小写）。{@link #isRegisteredCacheFile(String, Map, Map)} 保留给单文件查询；
     * 清理整目录时先用这个集合，避免每个文件都全表扫一遍（评审 13）。
     */
    static Set<String> registeredCacheFileNames(Collection<ServerModelInfo> legacy,
        Collection<OpenYsmSyncInfo> openYsm) {
        Set<String> names = new HashSet<>();
        for (ServerModelInfo info : legacy) {
            if (info != null && info.getMd5() != null) {
                names.add(
                    info.getMd5()
                        .toLowerCase(Locale.ROOT));
            }
        }
        for (OpenYsmSyncInfo info : openYsm) {
            if (info != null && info.getCacheFileName() != null) {
                names.add(
                    info.getCacheFileName()
                        .toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }
}
