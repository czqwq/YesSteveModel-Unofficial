package com.fox.ysmu.model.format;

import static com.fox.ysmu.model.ServerModelManager.removeExtension;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Locale;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.Config;
import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.CatalogRoot;
import com.fox.ysmu.model.format.ZipModelFormat.Archive;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.storage.StorageFile;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;

import rip.ysm.security.YsmCrypt;

public final class OpenYsmFormat {

    private static final byte[] OPEN_YSM_PREFIX = new byte[] { (byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'Y', 'S', 'G',
        'P' };

    /** 识别容器只需要前缀；MXC 的头部比 OpenYSM 长，取两者最大值。 */
    private static final int HEADER_PROBE_BYTES = 16;

    private OpenYsmFormat() {}

    // BuiltinModelIndexTool.java:193-204 and ModelParser.java:114-126. Only the intrinsic default
    // uses keepAll. Other builtins and user models (even a copy named "default") use the contract.
    static boolean intrinsicDefault(Path rootPath, String modelId) {
        return BuiltinModelIndex.REQUIRED_MODEL_PATH.equals(modelId)
            && ServerModelManager.isBuiltinOrigin(rootPath, modelId);
    }

    // ReloadableModelCatalog.java:104 and RawModelImporter.java:62-101 compile raw directories and
    // archives with the same filter. Run it after the source reads that establish the stable identity
    // (RawModelAssembler.java:147-161), before either 1.7 channel builds its payload and MAIN inventory.
    static RawYsmModel importFolder(YSMFolderDeserializer deserializer, Path rootPath, String modelId)
        throws IOException {
        var raw = deserializer.deserialize();
        raw.modelId = modelId;
        if (!intrinsicDefault(rootPath, modelId)) deserializer.filterDefaultAnimations(modelId);
        return raw;
    }

    public static void cacheAllModels(Path rootPath) {
        if (rootPath == null || !Files.isDirectory(rootPath)) {
            return;
        }

        try {
            ModelScanWork.walkTree(rootPath, new SimpleFileVisitor<Path>() {

                @Override
                public FileVisitResult preVisitDirectory(@NotNull Path dir, @NotNull BasicFileAttributes attrs) {
                    if (dir.equals(rootPath)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (ServerModelManager.isPackRoot(dir)) {
                        // 包根本身不是模型（即使里面还残留 ysm.json）；继续下钻登记包内模型。
                        return FileVisitResult.CONTINUE;
                    }
                    // 评审 17：目录探测改由共享快照回答。原来的第二个条件
                    // `YSMFolderDeserializer.isModelFolder(dir)` 在这里是恒真的：它只做
                    // `isDirectory(dir)`（preVisitDirectory 恒真）与"有 ysm.json 或 main+arm"，而本行已经要求
                    // ysm.json 是普通文件；同一个 `Files.isRegularFile` 每次都对每个候选目录再 stat 一遍没有意义。
                    if (!ModelScanWork.isRegularFile(dir.resolve("ysm.json"))) {
                        return FileVisitResult.CONTINUE;
                    }

                    String diskModelName = toModelName(rootPath, dir);
                    ModelScanWork.submit(
                        dir,
                        () -> cacheFolderModel(
                            rootPath,
                            dir,
                            ModelIdUtil.getInternalModelId(diskModelName),
                            ModelIndexCache.Source.of(ModelIndexCache.Scanner.OPEN_YSM, rootPath, dir)));
                    return FileVisitResult.SKIP_SUBTREE;
                }

                @Override
                public FileVisitResult visitFile(@NotNull Path file, @NotNull BasicFileAttributes attrs) {
                    if (ModelScanWork.isRegularFile(file, attrs)) {
                        String name = file.getFileName()
                            .toString()
                            .toLowerCase(Locale.ROOT);
                        if (name.endsWith(".mxc")) ModelScanWork.submit(file, () -> cacheMxcModel(rootPath, file));
                        else if (name.endsWith(".ysm"))
                            ModelScanWork.submit(file, () -> cacheBinaryModel(rootPath, file));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            ServerModelManager.scanFailure(rootPath, rootPath, e);
            ysmu.LOG.warn("Failed to scan OpenYSM models under {}", rootPath, e);
        }
    }

    /**
     * {@code source} 是这个目录在 {@link ModelIndexCache} 里的身份（扫描器 + 扫描根 + 相对路径）。
     * 命中索引时整段跳过：不解密、不解析 {@code ysm.json} 树、不烘 {@code ModelData}、不加密。
     * <p>
     * {@code rootPath} 只用于第 6 项的来源判定（{@code ServerModelManager.registerModel} 需要扫描根来区分内置与
     * 用户域）；它不参与模型 id 的计算，id 仍由 {@code source} 的相对路径决定。
     */
    private static void cacheFolderModel(Path rootPath, Path dir, String modelId, ModelIndexCache.Source source) {
        if (ModelIndexCache.restoreIfHit(source, modelId)) {
            return;
        }
        cacheExtractedFolderModel(rootPath, dir, modelId, source, null);
    }

    /**
     * 解析/烘焙/登记一个"不是扫描直接走到的"文件夹模型：{@link ZipModelFormat} 把 {@code .zip} 解到暂存目录后，
     * 用这一份实现把暂存目录当成原始模型目录来解析——与上游"raw directory 与 archive 走同一个 parser"的形态一致
     * （{@code model/catalog/RawModelImporter.java:21-30}；本仓的 folder parser 是 {@link Path} 读取，所以先落到
     * 暂存目录再交给它，理由见 {@link ZipModelFormat} 的类注释）。索引命中判定留在调用方：ZIP 扫描器在解压**之前**
     * 就要问索引，命中时连暂存目录都不建。
     *
     * @param display 扫描与登记的原始目录或压缩包路径
     * @param staged  压缩包独占的暂存目录，普通目录传入 {@code null}
     */
    static void cacheExtractedFolderModel(Path rootPath, Path display, String modelId, ModelIndexCache.Source source,
        @Nullable Archive staged) {
        try (var deserializer = staged == null ? new YSMFolderDeserializer(display)
            : YSMFolderDeserializer.forStagedArchive(staged)) {
            // CatalogReconciler.java:315-317. Use the same relative source on a fresh scan and
            // a cache hit, including an archive whose extraction directory is temporary.
            String location = source == null ? modelId : source.getRelativePath();
            boolean intrinsic = intrinsicDefault(rootPath, modelId);
            // ModelSourceResolver.java:129-136. An exact build-time observation can supply the
            // converted file before parsing the editable directory. Archives have their own VFS.
            if (staged == null && !intrinsic && Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL) {
                String key = ModelIndexCache.observedBuiltinKey(source, modelId);
                if (key != null) {
                    var packaged = ManagedModelConversion.builtin(rootPath, location, modelId, key);
                    if (packaged != null) {
                        registerConverted(rootPath, display, modelId, source, packaged);
                        LoadingPerf.builtinConversion();
                        return;
                    }
                }
            }
            RawYsmModel raw = deserializer.deserialize();
            raw.modelId = modelId;
            if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SCAN) {
                int texCount = raw.mainEntity != null ? raw.mainEntity.textures.size() : 0;
                ysmu.LOG
                    .info("[YSMU-MODEL] Folder model {} ({}): textures={}", display.getFileName(), modelId, texCount);
            }
            if (!RawYsmModelAdapter.isBridgeable(raw)) {
                ServerModelManager.scanFailure(rootPath, display, null);
                ysmu.LOG.warn("OpenYSM folder model {} parsed but cannot be bridged to legacy ModelData", display);
                return;
            }
            boolean binaryPayloadBridgeable = RawYsmModelAdapter.isBinaryPayloadBridgeable(raw);
            boolean openYsmOnly = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL && binaryPayloadBridgeable;
            // ModelSourceDiscovery.java:32, ModelSourceResolver.java:116-141 and RawModelAssembler.java:256-272.
            // Directories, ZIP and 7z share one conversion. The compiler filters the actual emitted clips.
            // Keep the 1.7 intrinsic fallback and imports with no owning index on their original path.
            var compiler = ModelIndexCache.managedCompiler();
            if (openYsmOnly && !intrinsic && source != null && compiler != null) {
                var converted = ManagedModelConversion
                    .prepare(compiler, raw, rootPath, location, deserializer.diagnostics());
                if (converted != null) {
                    registerConverted(rootPath, display, modelId, source, converted);
                    return;
                }
            }
            // RawModelAssembler.java:151-171,256-272. The scanner owns the freshly parsed source
            // until both outputs are built. Keep syntax diagnostics with this source in either case.
            var diagnostics = new ArrayList<>(deserializer.diagnostics());
            if (!intrinsic) DefaultAnimationProfile.filterParsedFolder(raw, location, diagnostics::add);
            OpenYsmSyncInfo syncInfo = null;
            if (openYsmOnly) {
                try {
                    syncInfo = ModelCacheWriter.writeOpenYsm(raw, modelId, rootPath);
                    ServerModelInfo info = RawYsmModelAdapter.toServerModelInfo(raw, modelId);
                    bindThumbnail(raw, rootPath, info, syncInfo);
                    ConfigDeclarations declarations = ConfigDeclarations.from(
                        WheelDeclarations.from(raw.properties)
                            .values());
                    ServerModelManager.registerModel(modelId, info, syncInfo, display, rootPath, declarations);
                    ModelIndexCache.remember(source, modelId, info, syncInfo, declarations, diagnostics);
                    return;
                } catch (Exception | LinkageError openYsmFailure) {
                    ysmu.LOG.warn(
                        "Failed to prepare OpenYSM cache for {}; falling back to the legacy model cache",
                        display,
                        openYsmFailure);
                }
            }
            ModelData data = RawYsmModelAdapter.toLegacyFolderData(raw, modelId);
            ServerModelInfo info = ModelCacheWriter.write(data);
            bindThumbnail(raw, rootPath, info, null);
            // phase78：服务端设置声明快照（只留 button id/form 类型/label 名）与登记一起交出，服务端 config 动作
            // 授权与 roaming modelKey 校验都用它；来源就是模型自己的 ysm.json 声明，客户端读的是同一份。
            ConfigDeclarations declarations = ConfigDeclarations.from(
                WheelDeclarations.from(raw.properties)
                    .values());
            if (info != null) {
                // 第 6 项：唯一登记入口的第一次调用（legacy 半边）。拿到 17 载荷后同一来源会再登记一次＝补齐，
                // 不产生冲突（见 ServerModelManager.registerModel 的 javadoc 第 4 条）。
                ServerModelManager.registerModel(modelId, info, null, display, rootPath, declarations);
            }
            // M-01:二进制同步缓存只序列化已烘焙的 bones/cubes/faces,不能用 isBridgeable 做门控
            // ——它对散件模型因 sourceJson != null 恒 true,会写出一个几何为空的缓存。
            if (!binaryPayloadBridgeable) {
                ysmu.LOG.warn(
                    "Skipping OpenYSM binary sync cache for folder model {}: baked geometry is empty (main faces={}, arm faces={})",
                    display,
                    RawYsmModelAdapter.countBakedFaces(raw.mainEntity.mainModel),
                    RawYsmModelAdapter.countBakedFaces(raw.mainEntity.armModel));
                ModelIndexCache.remember(source, modelId, info, null, declarations, diagnostics);
                return;
            }
            if (openYsmOnly) {
                if (syncInfo != null) {
                    ServerModelManager.registerModel(modelId, info, syncInfo, display, rootPath, declarations);
                    ModelIndexCache.remember(source, modelId, info, syncInfo, declarations, diagnostics);
                } else {
                    ModelIndexCache.remember(source, modelId, info, null, declarations, diagnostics);
                }
                return;
            }
            syncInfo = ModelCacheWriter.writeOpenYsm(raw, modelId, rootPath);
            ServerModelManager.registerModel(modelId, info, syncInfo, display, rootPath, declarations);
            ModelIndexCache.remember(source, modelId, info, syncInfo, declarations, diagnostics);
        } catch (Exception | LinkageError e) {
            // S-02:类加载/链接期错误(缺类、版本不匹配)也应按"跳过并 warn"处理,而不是中断整次扫描。
            ServerModelManager.scanFailure(rootPath, display, e);
            ysmu.LOG.warn("Failed to load OpenYSM folder model {}", display, e);
        }
    }

    private static void registerConverted(Path root, Path display, String modelId, ModelIndexCache.Source source,
        ManagedModelConversion converted) {
        ServerModelManager
            .registerModel(modelId, converted.info(), converted.sync(), display, root, converted.declarations());
        ModelIndexCache.remember(
            source,
            modelId,
            converted.info(),
            converted.sync(),
            converted.declarations(),
            converted.diagnostics());
    }

    // RawModelAssembler.java:420-430 and native legacy/v3/conversion/projector.cc:932-947,1024-1033.
    // Historical .ysm stores the thumbnail among named GUI images. Neither a background nor the icon
    // is a substitute. Retain the original GUI map for the 1.7 sync payload.
    private static void bindThumbnail(RawYsmModel raw, Path root, ServerModelInfo info, OpenYsmSyncInfo sync)
        throws IOException {
        byte[] image = raw.previewImage;
        boolean fit = image != null && YSMFolderDeserializer.detectFormat(image) == ModelImageConverter.FORMAT_PNG;
        if (image == null && raw.formatVersion != 65535) {
            for (var named : raw.properties.backgroundImages) {
                if (!"thumb-button".equals(named.name)) continue;
                boolean rgba = named.format == -1 || named.format == 1;
                fit = rgba || named.format == ModelImageConverter.FORMAT_PNG;
                image = named.convertedPngData;
                if (image == null) {
                    // native legacy/v3/container/image.cc:59-98. Format 1 and pre-23 images are raw RGBA.
                    image = rgba ? ModelImageConverter.rgbaToPng(named.data, named.width, named.height) : named.data;
                }
                if (image == null) throw new IOException("Missing historical thumb-button");
                break;
            }
        }
        if (image != null) info.setThumbnail(
            PreviewStore.server(root)
                .convertThumbnail(PreviewKey.of(raw.modelId, info, sync), image, fit));
    }

    private static void cacheBinaryModel(Path rootPath, Path file) {
        try {
            checkedBinarySize(Files.size(file));
            // 评审 04：先用短头分流，再问索引。旧路径在这里无条件 Files.readAllBytes，热启动时这份完整读取
            // 白白支付；命中索引后真正需要完整源字节的只有源指纹（且由 ModelIndexCache 自己读一次）。
            byte[] header = readHeader(file);
            if (MxcContainer.matchesPrefix(header, header.length)) {
                cacheMxcModel(rootPath, file);
                return;
            }
            if (!isOpenYsmBinary(header)) {
                return;
            }
            if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SCAN) {
                ysmu.LOG
                    .info("[YSMU-MODEL] Found OpenYSM .ysm file: {} (size={})", file.getFileName(), Files.size(file));
            }
            // 模型名只由路径决定，先算出来才能问索引（原来这行在反序列化之后）。命中则整段跳过
            // 解密→解压→反序列化→烘 ModelData→加密。
            String modelId = ModelIdUtil.getInternalModelId(removeExtension(toModelName(rootPath, file)));
            ModelIndexCache.Source source = ModelIndexCache.Source.of(ModelIndexCache.Scanner.OPEN_YSM, rootPath, file);
            if (ModelIndexCache.restoreIfHit(source, modelId)) {
                return;
            }
            byte[] encrypted = readSource(file);
            byte[] rawBytes = YsmCrypt.decryptYsmFile(encrypted);
            if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SCAN) {
                ysmu.LOG.info(
                    "[YSMU-MODEL] Decrypted .ysm file {}: decompressed size={}",
                    file.getFileName(),
                    rawBytes.length);
            }
            try (YSMBinaryDeserializer deserializer = new YSMBinaryDeserializer(rawBytes)) {
                RawYsmModel raw = deserializer.deserializeKeepOpen();
                deserializer.parseYSMFooter(raw);
                raw.modelId = modelId;
                if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SCAN) {
                    int texCount = raw.mainEntity != null ? raw.mainEntity.textures.size() : 0;
                    int animCount = raw.mainEntity != null ? raw.mainEntity.animationFiles.size() : 0;
                    boolean hasMainModel = raw.mainEntity != null && raw.mainEntity.mainModel != null;
                    boolean hasArmModel = raw.mainEntity != null && raw.mainEntity.armModel != null;
                    ysmu.LOG.info(
                        "[YSMU-MODEL] Parsed .ysm {} -> modelId={}, formatVersion={}, "
                            + "mainModel={}, armModel={}, textures={}, animations={}, footer.version={}",
                        file.getFileName(),
                        modelId,
                        raw.formatVersion,
                        hasMainModel,
                        hasArmModel,
                        texCount,
                        animCount,
                        raw.footer.version);
                    if (raw.mainEntity != null) {
                        for (RawYsmModel.RawTexture tex : raw.mainEntity.textures.values()) {
                            ysmu.LOG.info(
                                "[YSMU-MODEL]   texture: name={}, format={}, w={}, h={}, dataLen={}",
                                tex.name,
                                tex.imageFormat,
                                tex.width,
                                tex.height,
                                tex.data == null ? 0 : tex.data.length);
                        }
                    }
                }
                if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_SCAN) {
                    ysmu.LOG.info("[YSMU-MODEL] isBridgeable({}) = {}", modelId, RawYsmModelAdapter.isBridgeable(raw));
                }
                if (!RawYsmModelAdapter.isBridgeable(raw)) {
                    ServerModelManager.scanFailure(rootPath, file, null);
                    ysmu.LOG.info("OpenYSM binary model {} parsed but cannot be bridged to legacy ModelData", file);
                    return;
                }
                boolean binaryPayloadBridgeable = RawYsmModelAdapter.isBinaryPayloadBridgeable(raw);
                boolean openYsmOnly = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL && binaryPayloadBridgeable;
                OpenYsmSyncInfo syncInfo = null;
                if (openYsmOnly) {
                    try {
                        syncInfo = ModelCacheWriter.writeOpenYsm(raw, modelId, rootPath);
                        ServerModelInfo info = RawYsmModelAdapter.toServerModelInfo(raw, modelId);
                        bindThumbnail(raw, rootPath, info, syncInfo);
                        ConfigDeclarations declarations = ConfigDeclarations.from(
                            WheelDeclarations.from(raw.properties)
                                .values());
                        ServerModelManager.registerModel(modelId, info, syncInfo, file, rootPath, declarations);
                        ModelIndexCache.remember(source, modelId, info, syncInfo, declarations);
                        return;
                    } catch (Exception | LinkageError openYsmFailure) {
                        ysmu.LOG.warn(
                            "Failed to prepare OpenYSM cache for {}; falling back to the legacy model cache",
                            file,
                            openYsmFailure);
                    }
                }
                ModelData data = RawYsmModelAdapter.toLegacyModelData(raw, modelId);
                ServerModelInfo info = ModelCacheWriter.write(data);
                bindThumbnail(raw, rootPath, info, null);
                // phase78：同 folder 路径，服务端声明快照与登记一起交出（.ysm 二进制的 properties 随 footer 到达）。
                ConfigDeclarations declarations = ConfigDeclarations.from(
                    WheelDeclarations.from(raw.properties)
                        .values());
                if (info != null) {
                    // 第 6 项：唯一登记入口（先 legacy 半边，拿到 17 载荷后同一来源补齐）。
                    ServerModelManager.registerModel(modelId, info, null, file, rootPath, declarations);
                }
                if (!binaryPayloadBridgeable) {
                    ysmu.LOG.warn(
                        "Skipping OpenYSM sync cache for binary model {}: baked geometry is empty (main faces={}, arm faces={})",
                        file,
                        RawYsmModelAdapter.countBakedFaces(raw.mainEntity.mainModel),
                        RawYsmModelAdapter.countBakedFaces(raw.mainEntity.armModel));
                    ModelIndexCache.remember(source, modelId, info, null, declarations);
                    return;
                }
                if (openYsmOnly) {
                    if (syncInfo != null) {
                        ServerModelManager.registerModel(modelId, info, syncInfo, file, rootPath, declarations);
                        ModelIndexCache.remember(source, modelId, info, syncInfo, declarations);
                    } else {
                        ModelIndexCache.remember(source, modelId, info, null, declarations);
                    }
                    return;
                }
                syncInfo = ModelCacheWriter.writeOpenYsm(raw, modelId, rootPath);
                ServerModelManager.registerModel(modelId, info, syncInfo, file, rootPath, declarations);
                ModelIndexCache.remember(source, modelId, info, syncInfo, declarations);
            }
        } catch (UnsupportedOperationException e) {
            ServerModelManager.scanFailure(rootPath, file, e);
            ysmu.LOG.warn("Unsupported OpenYSM binary model {}: {}", file, e.getMessage(), e);
        } catch (Exception | LinkageError e) {
            ServerModelManager.scanFailure(rootPath, file, e);
            ysmu.LOG.warn("Failed to load OpenYSM binary model {}", file, e);
            if (Config.DEBUG_MODEL_LOAD && (Config.DEBUG_MODEL_SCAN || ysmu.LOG.isDebugEnabled())) {
                ysmu.LOG.warn("[YSMU-MODEL] OpenYSM binary model {} load failure detail", file, e);
            }
        }
    }

    private static void cacheMxcModel(Path root, Path file) {
        String id = ModelIdUtil.getInternalModelId(removeExtension(toModelName(root, file)));
        ModelIndexCache.Source source = ModelIndexCache.Source.of(ModelIndexCache.Scanner.OPEN_YSM, root, file);
        try {
            // ModelSourceResolver.java:235-245,283-286. Only an existing candidate warrants a
            // streamed replay attempt. Cold admission uses one snapshot for both conversion and v5.
            var before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile()) throw new IOException("Invalid direct MXC source");
            checkedBinarySize(before.size());
            if (ModelIndexCache.restoreDirectMxcIfHit(source, id, before)) return;
            byte[] snapshot = readSource(file, LinkOption.NOFOLLOW_LINKS);
            MxcCatalogSource.requireUnchanged(file, before, snapshot.length);
            var observed = ModelIndexCache.observeDirectMxc(source, id, snapshot);
            RawYsmModel raw = MxcModelReader.read(observed.container());
            raw.modelId = id;
            boolean binaryPayloadBridgeable = RawYsmModelAdapter.isBridgeable(raw)
                && RawYsmModelAdapter.isBinaryPayloadBridgeable(raw);
            boolean openYsmOnly = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL && binaryPayloadBridgeable;
            OpenYsmSyncInfo sync = null;
            if (openYsmOnly) {
                try {
                    sync = ModelCacheWriter.writeOpenYsm(raw, id, root);
                    ServerModelInfo info = RawYsmModelAdapter.toServerModelInfo(raw, id);
                    info.setMxcSource(observed.source());
                    ConfigDeclarations declarations = ConfigDeclarations.from(
                        WheelDeclarations.from(raw.properties)
                            .values());
                    ServerModelManager.registerModel(id, info, sync, file, root, declarations);
                    ModelIndexCache.remember(source, id, info, sync, declarations);
                    return;
                } catch (Exception | LinkageError openYsmFailure) {
                    ysmu.LOG.warn(
                        "Failed to prepare OpenYSM cache for {}; falling back to the legacy model cache",
                        file,
                        openYsmFailure);
                }
            }
            ModelData data = RawYsmModelAdapter.toLegacyModelData(raw, id);
            ServerModelInfo info = ModelCacheWriter.write(data);
            info.setMxcSource(observed.source());
            if (raw.previewImage != null) PreviewStore.server(root)
                .embedded(PreviewKey.of(data.getModelId(), info, null), raw.previewImage);
            ConfigDeclarations declarations = ConfigDeclarations.from(
                WheelDeclarations.from(raw.properties)
                    .values());
            // RawModelImporter.java:62-98 publishes one conversion. The extra 1.7 cache is optional
            // when only legacy is served. Keep the successful publication if the auxiliary write fails.
            if (!Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL) {
                try {
                    sync = ModelCacheWriter.writeOpenYsm(raw, id, root);
                } catch (Exception | LinkageError failure) {
                    ysmu.LOG
                        .warn("Cannot prepare auxiliary OpenYSM cache for {}; retaining legacy model", file, failure);
                }
            }
            ServerModelManager.registerModel(id, info, sync, file, root, declarations);
            ModelIndexCache.remember(source, id, info, sync, declarations);
        } catch (Exception | LinkageError failure) {
            ServerModelManager.scanFailure(root, file, failure);
            ysmu.LOG.warn("Rejected MXC model {}", file, failure);
        }
    }

    /**
     * 是否是 OpenYSM 二进制 {@code .ysm} 容器的开头（BOM + "YSGP"）。
     * <p>
     * phase55：上传校验器（{@code model/upload/ModelFileValidator}）也要在解密之前按同一个前缀分流，
     * 所以这里从 private 提为 public，而不是让校验器复制一份前缀常量。判定本身未变。
     * </p>
     */
    public static boolean isOpenYsmBinary(byte[] data) {
        if (data == null || data.length < OPEN_YSM_PREFIX.length) {
            return false;
        }
        for (int i = 0; i < OPEN_YSM_PREFIX.length; i++) {
            if (data[i] != OPEN_YSM_PREFIX[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * 这个文件是否由 OpenYSM/MXC 扫描器负责（评审 04）。
     * <p>
     * legacy 扫描器与 OpenYSM 扫描器都会收到小写 {@code .ysm}，旧路径让 legacy 扫描器先算一次完整源指纹、再整读
     * 一次文件才发现容器根本不是 YSGP。这里只读短头；命中现代容器或 MXC 时 legacy 扫描器直接跳过，源文件热启动
     * 的全读次数才会从约四次降到一次。
     * </p>
     */
    public static boolean isModernBinaryFile(Path file) {
        try {
            if (file == null || !Files.isRegularFile(file) || Files.size(file) < OPEN_YSM_PREFIX.length) {
                return false;
            }
            byte[] header = readHeader(file);
            return MxcContainer.matchesPrefix(header, header.length) || isOpenYsmBinary(header);
        } catch (IOException unreadable) {
            return false;
        }
    }

    private static byte[] readHeader(Path file) throws IOException {
        byte[] header = new byte[HEADER_PROBE_BYTES];
        int length = 0;
        try (InputStream input = Files.newInputStream(file)) {
            while (length < header.length) {
                int read = input.read(header, length, header.length - length);
                if (read < 0) break;
                length += read;
            }
        }
        LoadingPerf.sourceHeaderRead();
        if (length == header.length) {
            return header;
        }
        byte[] shortened = new byte[length];
        System.arraycopy(header, 0, shortened, 0, length);
        return shortened;
    }

    static int checkedBinarySize(long size) throws IOException {
        if (size < 0 || size > 128L * 1024 * 1024) throw new IOException("Model source exceeds 128 MiB");
        return (int) size;
    }

    // PreviewStore.java:185-201. Recheck the opened file and require an exact snapshot even when
    // the source was replaced between the scan, index lookup and this cold-path conversion.
    private static byte[] readSource(Path file, OpenOption... options) throws IOException {
        byte[] bytes;
        try (
            var input = StorageFile.open("file", StorageFile.Target.MODEL, () -> Files.newByteChannel(file, options))) {
            var channel = input.stream();
            bytes = new byte[checkedBinarySize(channel.size())];
            var data = ByteBuffer.wrap(bytes);
            // Bound the JDK's temporary direct buffer for heap-backed channel reads.
            while (data.position() < bytes.length) {
                data.limit(Math.min(bytes.length, data.position() + 64 * 1024));
                if (channel.read(data) < 0) throw new IOException("Model source truncated during read");
            }
            if (channel.size() != bytes.length || channel.read(ByteBuffer.allocate(1)) != -1)
                throw new IOException("Model source changed during read");
        }
        LoadingPerf.sourceFullRead(bytes.length);
        return bytes;
    }

    /**
     * M-12:各扫描器(OpenYsmFormat/FolderFormat/YsmFormat/ZipModelFormat)统一的"磁盘模型名"口径
     * —— 相对 root 的路径 + 正斜杠。分散实现会让嵌套目录的模型在不同扫描器里得到不同的 id。
     */
    public static String toModelName(Path rootPath, Path path) {
        // CatalogLocation.java:7-32. The 1.7 channel keys payloads by an encoded model name.
        // Include the global namespace before encoding so the same path can exist in both regions.
        String prefix = ServerModelManager.isGlobalRoot(rootPath) ? CatalogRoot.GLOBAL.prefix() : "";
        return prefix + rootPath.relativize(path)
            .toString()
            .replace('\\', '/');
    }
}
