package com.fox.ysmu.model.format;

import static com.fox.ysmu.model.ServerModelManager.*;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.filefilter.FileFileFilter;
import org.jetbrains.annotations.NotNull;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.resource.LegacyArrow;
import com.fox.ysmu.model.resource.LegacyInfo;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.ysmu;
import com.google.common.collect.Maps;

public final class FolderFormat {

    /**
     * 夹具用计数：{@link #isModelDirectory} 真正打开 main.json/arm.json 的次数。一次 {@code LongAdder} 自增相对一次
     * 文件打开可以忽略，而它让"先看 png 就不再打开模型文件"成为可断言的（见 {@code LoadingPerfCheck}）。
     */
    private static final LongAdder MODEL_FILE_OPENS = new LongAdder();

    private FolderFormat() {}

    static long modelFileOpenCount() {
        return MODEL_FILE_OPENS.sum();
    }

    /**
     * M-12:改用 {@code walkFileTree} + {@link OpenYsmFormat#toModelName}(与 OpenYsmFormat/YsmFormat
     * 同一套命名),这样放在分组目录里的模型({@code custom/group/model})也会被登记成 {@code group/model},
     * 而不是被降级成 {@code model} 与其它目录撞车。
     * <p>
     * M-21:带 {@code ysm.json} 的目录属于 OpenYSM 布局,由 {@link OpenYsmFormat} 负责,这里按 modelId
     * 去重 —— 只有当该 id 已经在 {@code CACHE_NAME_INFO} 里(即 OpenYSM 扫描器确实登记成功)时才跳过整棵
     * 子树,否则一个 ysm.json 解析失败的目录会被两套扫描器同时放弃、模型整个消失。去重依赖
     * {@code ServerModelManager.rebuildModelCaches} 的执行顺序:两个 OpenYsmFormat.cacheAllModels 都在
     * {@code cacheAllModels(CUSTOM)} 之前。两个扫描器算 id 用的是同一个
     * {@link OpenYsmFormat#toModelName} + {@link ModelIdUtil#getInternalModelId}。
     */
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
                    if (isPackRoot(dir)) {
                        // 包根只是容器：继续下钻去登记包里的模型，但绝不把包根自身登记成模型，否则
                        // config/ysmu/custom/wine_fox（包根 + 内置写入的 main.json/arm.json/skin.png）
                        // 会变成一个和包同名的模型，并把包封面 ysm-pack.png 当贴图收进去。
                        return FileVisitResult.CONTINUE;
                    }
                    // 评审 17：目录探测由共享快照回答（符号链接节点仍回退到 Files.isRegularFile）。
                    if (ModelScanWork.isRegularFile(dir.resolve("ysm.json"))
                        && hasOpenYsmRegistration(rootPath, dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (!isModelDirectory(dir)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String modelId = ModelIdUtil.getInternalModelId(OpenYsmFormat.toModelName(rootPath, dir));
                    ModelIndexCache.Source source = ModelIndexCache.Source
                        .of(ModelIndexCache.Scanner.LEGACY_FOLDER, rootPath, dir);
                    ModelScanWork.submit(dir, () -> cacheDiscoveredFolder(rootPath, dir, modelId, source));
                    return FileVisitResult.SKIP_SUBTREE;
                }
            });
        } catch (IOException e) {
            ysmu.LOG.warn("Failed to scan legacy folder models under {}", rootPath, e);
        }
    }

    /**
     * M-21:该目录的 modelId 是否已经被 OpenYSM 扫描器登记。id 的算法与
     * {@link OpenYsmFormat#cacheAllModels} 完全一致({@link OpenYsmFormat#toModelName} +
     * {@link ModelIdUtil#getInternalModelId}),所以命中即代表"同一目录已经登记过"。
     */
    private static boolean hasOpenYsmRegistration(Path rootPath, Path dir) {
        return CACHE_NAME_INFO.containsKey(ModelIdUtil.getInternalModelId(OpenYsmFormat.toModelName(rootPath, dir)));
    }

    private static void cacheDiscoveredFolder(Path root, Path dir, String modelId, ModelIndexCache.Source source) {
        // Modern work runs before this fallback, including when both were discovered before either was processed.
        if (Files.isRegularFile(dir.resolve("ysm.json")) && hasOpenYsmRegistration(root, dir)) return;
        if (ModelIndexCache.restoreIfHit(source, modelId)) return;
        BakedModel baked = cacheModel(dir, modelId);
        if (baked != null) {
            registerModel(modelId, baked.info, null, dir, root, baked.declarations);
            ModelIndexCache.remember(source, modelId, baked.info, null, baked.declarations);
        }
    }

    /**
     * dev 基线的判定条件原样保留:非空 main.json + 非空 arm.json + 至少一个 png。
     * <p>
     * 包内可见是为了让 {@link ZipModelFormat} 用同一份规则判断 {@code .zip} 解出来的暂存目录是不是 legacy 平铺模型
     * ——"怎么算一个平铺文件夹模型"只有这一处定义。
     * <p>
     * 评审 17：先看文件名里有没有 {@code .png}，没有就直接判否。旧顺序对每个普通目录都会先打开 main.json/arm.json
     * 各读 4 KiB 再发现没有贴图——目录树里这类目录占绝大多数，而 {@code hasTextureFile} 是三个条件里唯一只能看
     * 文件名的一个。判定结果不变：缺 png 时旧实现同样返回 false。
     */
    static boolean isModelDirectory(Path dir) {
        Collection<File> files = filesUnder(dir);
        if (!hasTextureFile(files)) {
            return false;
        }
        boolean hasMainModelFile = false;
        boolean hasArmModelFile = false;
        for (File file : files) {
            String fileName = file.getName();
            if (!hasMainModelFile && MAIN_MODEL_FILE_NAME.equals(fileName) && isNotBlankFile(file)) {
                hasMainModelFile = true;
            }
            if (!hasArmModelFile && ARM_MODEL_FILE_NAME.equals(fileName) && isNotBlankFile(file)) {
                hasArmModelFile = true;
            }
            if (hasMainModelFile && hasArmModelFile) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasTextureFile(Collection<File> files) {
        for (File file : files) {
            if (file.getName()
                .endsWith(".png")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 评审 13：扫描根下的候选目录直接用共享快照，不再为每个候选递归 {@code FileUtils.listFiles}。
     * ZIP 暂存目录不在快照里，仍回退到文件系统列表。
     */
    private static Collection<File> filesUnder(Path dir) {
        ModelScanWork.ScanTree tree = ModelScanWork.currentScanTree();
        if (tree != null) {
            List<Path> paths = tree.regularFilesUnder(dir);
            if (paths != null) {
                List<File> files = new ArrayList<>(paths.size());
                for (Path path : paths) files.add(path.toFile());
                return files;
            }
        }
        return FileUtils.listFiles(dir.toFile(), FileFileFilter.FILE, null);
    }

    private static BakedModel cacheModel(Path modelPath, String modelId) {
        return cacheModel(modelPath, modelId, modelPath);
    }

    /**
     * 解析并烘一个 legacy 平铺模型目录，登记留给调用方。{@link ZipModelFormat} 用它在 {@code .zip} 解出的暂存目录
     * 上跑**与磁盘平铺目录完全相同**的解析：上游的 raw directory 与 archive 走同一个 parser
     * （{@code model/catalog/RawModelImporter.java:21-30}），所以同内容的 {@code custom/foo/} 与 {@code foo.zip}
     * 必须烘出同一份 {@link ModelData}。
     *
     * @param displayPath 日志里显示的来源（ZIP 传 {@code .zip} 文件，不把暂存目录名写进日志）
     */
    static BakedModel cacheExtractedFolderModel(Path modelPath, String modelId, Path displayPath) {
        return cacheModel(modelPath, modelId, displayPath == null ? modelPath : displayPath);
    }

    private static BakedModel cacheModel(Path modelPath, String modelId, Path displayPath) {
        try {
            ModelData data = getModelDataFromPath(modelPath, modelId);
            ServerModelInfo info = ModelCacheWriter.write(data);
            // 声明快照与登记来自同一个 ModelData；legacy 平铺模型没有 ysm.json，所以这里通常是空声明
            // （无 button，sha256 为空），roaming key 于是回落到 id 派生的那一个，与客户端一致。
            return new BakedModel(
                info,
                ConfigDeclarations.from(
                    data.getWheelDeclarations()
                        .values()));
        } catch (Exception | LinkageError e) {
            // M-16/M-18:统一日志,且单个模型失败不影响其余模型。
            ysmu.LOG.warn("Failed to cache legacy folder model {}", displayPath, e);
        }
        return null;
    }

    /**
     * Read-only twin of {@link #cacheExtractedFolderModel}: parses a legacy flat model directory and throws if it
     * cannot
     * be parsed, without writing the server cache. Used by {@link ZipModelFormat.Archive#validate()} for
     * {@code /ysm upload}, whose contract is that the uploaded content passes the complete model parse; the scan itself
     * never uses this.
     */
    static void validateModelData(Path modelPath, String modelId) throws IOException {
        getModelDataFromPath(modelPath, modelId);
    }

    @NotNull
    public static ModelData getModelData(Path rootPath, String modelName) throws IOException {
        return getModelDataFromPath(rootPath.resolve(modelName), ModelIdUtil.getInternalModelId(modelName));
    }

    @NotNull
    private static ModelData getModelDataFromPath(Path modelPath, String modelId) throws IOException {
        Map<String, byte[]> model = Maps.newHashMap();
        byte[] mainModel = getBytes(modelPath, MAIN_MODEL_FILE_NAME);
        // A flat (pre-ysm.json) model's metadata lives in info.json, which upstream reads as its legacy manifest
        // (tmp/YesSteveModel-dev-1.20/.../format/parser/LegacyManifestBuilder.java:18,72-93). The legacy payload has no
        // metadata field, so the manifest is folded into the geometry's `ysm_extra_info` block - the carrier the client
        // already reads for name/tips/authors/license/extra labels (see model/resource/LegacyInfo). A model without
        // info.json keeps its bytes untouched.
        model.put("main", LegacyInfo.mergeIntoGeometry(mainModel, LegacyInfo.readFile(modelPath)));
        model.put("arm", getBytes(modelPath, ARM_MODEL_FILE_NAME));

        Map<String, byte[]> texture = Maps.newHashMap();
        Collection<File> textures = FileUtils.listFiles(modelPath.toFile(), new String[] { "png" }, false);
        for (File png : textures) {
            String fileName = png.getName();
            if (PACK_ICON_FILE_NAME.equals(fileName)) {
                // 包封面是包自己的资源，不是模型贴图；把它当贴图会让模型默认皮肤变成那张封面。
                continue;
            }
            if (ARROW_TEXTURE_FILE_NAME.equals(fileName)) {
                // 平铺模型根下这个 png 是**箭的**贴图，不是玩家皮肤：上游的 legacy 清单把根目录每个 png 都收成
                // 玩家贴图，唯独把这个名字单独拿去建 arrow 替换目标
                // （format/parser/LegacyManifestBuilder.java:22,49-66）。
                continue;
            }
            texture.put(fileName, getBytes(modelPath, fileName));
        }

        Map<String, byte[]> animation = Maps.newHashMap();
        animation.put("main", getBytes(modelPath, MAIN_ANIMATION_FILE_NAME));
        animation.put("arm", getBytes(modelPath, ARM_ANIMATION_FILE_NAME));
        animation.put("extra", getBytes(modelPath, EXTRA_ANIMATION_FILE_NAME));

        LegacyArrow.append(
            model,
            texture,
            animation,
            readOptional(modelPath, LegacyArrow.MODEL_FILE),
            readOptional(modelPath, LegacyArrow.TEXTURE_FILE),
            readOptional(modelPath, LegacyArrow.ANIMATION_FILE));

        return new ModelData(modelId, Type.FOLDER, model, texture, animation);
    }

    private static byte[] readOptional(Path root, String fileName) throws IOException {
        Path file = root.resolve(fileName);
        return Files.isRegularFile(file) ? Files.readAllBytes(file) : null;
    }

    private static byte[] getBytes(Path root, String fileName) throws IOException {
        Path filePath = root.resolve(fileName);
        // M1/D7:模型自己没带这份动画时落到内置 default。SOURCE 的 FolderFormat.getBytes(:202-237) 只有
        // CUSTOM/default 一条路径（连它自己都没修），本仓按实际布局补上内置回退，见
        // ServerModelManager.defaultAnimationFile。
        if (MAIN_ANIMATION_FILE_NAME.equals(fileName) && !filePath.toFile()
            .isFile()) {
            filePath = defaultAnimationFile(MAIN_ANIMATION_FILE_NAME);
        }
        if (ARM_ANIMATION_FILE_NAME.equals(fileName) && !filePath.toFile()
            .isFile()) {
            filePath = defaultAnimationFile(ARM_ANIMATION_FILE_NAME);
        }
        if (EXTRA_ANIMATION_FILE_NAME.equals(fileName) && !filePath.toFile()
            .isFile()) {
            filePath = defaultAnimationFile(EXTRA_ANIMATION_FILE_NAME);
        }

        if (MAIN_MODEL_FILE_NAME.equals(fileName) || ARM_MODEL_FILE_NAME.equals(fileName)) {
            String modelJson = FileUtils.readFileToString(filePath.toFile(), StandardCharsets.UTF_8);
            // Only refuse a file that is not a geometry object at all; the JSON itself is what gets cached.
            // This used to run Converter.fromJsonString and throw the parsed model away, which built the whole
            // Bundle of POJOs for every geometry of every changed folder on the server's scan. The client still
            // parses the real JSON with Converter when it builds the model, and /ysm upload still runs the full
            // ModelFileValidator, so no gate downstream loses its answer here.
            if (!isGeometryObject(modelJson)) {
                throw new IOException("Invalid geometry JSON " + filePath);
            }
            return modelJson.getBytes(StandardCharsets.UTF_8);
        }

        return FileUtils.readFileToByteArray(filePath.toFile());
    }

    /**
     * Whether the text is at least a JSON object declaring {@code minecraft:geometry}.
     * <p>
     * Deliberately a tree check, not a POJO bind: callers only need "is this a geometry file", and the cheap answer
     * keeps the scan from building an object graph it immediately discards.
     */
    private static boolean isGeometryObject(String modelJson) {
        try {
            com.google.gson.JsonElement element = new com.google.gson.JsonParser().parse(modelJson);
            return element != null && element.isJsonObject()
                && element.getAsJsonObject()
                    .has("minecraft:geometry");
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isNotBlankFile(File file) {
        MODEL_FILE_OPENS.increment();
        try (Reader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            char[] buffer = new char[4096];
            int read;
            while ((read = reader.read(buffer)) >= 0) {
                for (int i = 0; i < read; i++) {
                    if (!Character.isWhitespace(buffer[i])) {
                        return true;
                    }
                }
            }
            return false;
        } catch (IOException e) {
            // M-16:统一走日志。
            ysmu.LOG.warn("Failed to read model file {}", file, e);
        }
        return false;
    }
}
