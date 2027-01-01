package com.fox.ysmu.model.format;

import static com.fox.ysmu.model.ServerModelManager.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Map;

import org.jetbrains.annotations.NotNull;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.resource.ModelHashCanonicalizer;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.YesModelUtils;
import com.fox.ysmu.ysmu;

import software.bernie.geckolib3.geo.raw.pojo.Converter;

public final class YsmFormat {

    private YsmFormat() {}

    /**
     * M-12:与 {@link OpenYsmFormat} / {@link FolderFormat} 统一用 {@code walkFileTree} +
     * {@link OpenYsmFormat#toModelName} 取模型名(嵌套目录里的 .ysm 也会被登记成 {@code group/model})。
     * M-18:单个 .ysm 失败(含解压/解析异常与 LinkageError)只 warn,不中断整次扫描。
     */
    public static void cacheAllModels(Path rootPath) {
        if (rootPath == null || !Files.isDirectory(rootPath)) {
            return;
        }
        try {
            ModelScanWork.walkTree(rootPath, new SimpleFileVisitor<Path>() {

                @Override
                public FileVisitResult visitFile(@NotNull Path file, @NotNull BasicFileAttributes attrs) {
                    // 评审 17：regular/目录项判定直接用本次遍历已读到的属性；符号链接节点回退到跟随链接的旧判定。
                    if (!ModelScanWork.isRegularFile(file, attrs) || !file.getFileName()
                        .toString()
                        .endsWith(".ysm")) {
                        return FileVisitResult.CONTINUE;
                    }
                    // 评审 04：同一份小写现代 .ysm 也会走到这里。先读短头识别，现代容器/MXC 已由
                    // OpenYsmFormat 负责，legacy 扫描器不再为它算一次完整源指纹、再整读一次才发现不是 YSGP。
                    if (OpenYsmFormat.isModernBinaryFile(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    ModelScanWork.submit(file, () -> cacheFile(rootPath, file));
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            scanFailure(rootPath, rootPath, e);
            ysmu.LOG.warn("Failed to scan .ysm models under {}", rootPath, e);
        }
    }

    private static void cacheFile(Path rootPath, Path file) {
        String modelId = ModelIdUtil.getInternalModelId(removeExtension(OpenYsmFormat.toModelName(rootPath, file)));
        ModelIndexCache.Source source = ModelIndexCache.Source.of(ModelIndexCache.Scanner.LEGACY_YSM, rootPath, file);
        // 命中索引则跳过这个 .ysm：不解包、不解密、不烘 ModelData、不加密。
        if (ModelIndexCache.restoreIfHit(source, modelId)) {
            return;
        }
        try {
            LoadingPerf.sourceFullRead(Files.size(file));
            Map<String, byte[]> data = YesModelUtils.input(file.toFile());
            if (!data.containsKey(MAIN_MODEL_FILE_NAME) || !data.containsKey(ARM_MODEL_FILE_NAME)
                || data.keySet()
                    .stream()
                    .noneMatch(
                        fileName -> fileName.toLowerCase(Locale.ROOT)
                            .endsWith(".png"))) {
                scanFailure(rootPath, file, null);
                return;
            }

            BakedModel baked = cacheModel(data, modelId, rootPath, file);
            if (baked != null) {
                // 第 6 项：唯一登记入口（显式来源优先级 + 同名冲突日志），不再是裸 put。
                // phase78：设置声明快照与登记一起交出。
                registerModel(modelId, baked.info, null, file, rootPath, baked.declarations);
                ModelIndexCache.remember(source, modelId, baked.info, null, baked.declarations);
            }
        } catch (Exception | LinkageError e) {
            scanFailure(rootPath, file, e);
            ysmu.LOG.warn("Failed to cache legacy .ysm model {}", file, e);
        }
    }

    private static BakedModel cacheModel(Map<String, byte[]> input, String modelId, Path root, Path file) {
        try {
            ModelData data = getModelData(root, input, modelId);
            ServerModelInfo info = ModelCacheWriter.write(data);
            // 声明快照与登记来自同一个 ModelData（.ysm 容器没有 ysm.json 声明段，通常是空声明）。
            return new BakedModel(
                info,
                ConfigDeclarations.from(
                    data.getWheelDeclarations()
                        .values()));
        } catch (Exception | LinkageError e) {
            // M-16/M-18:统一日志,单个模型失败不影响其余模型。
            scanFailure(root, file, e);
            ysmu.LOG.warn("Failed to cache .ysm model {}", modelId, e);
        }
        return null;
    }

    @NotNull
    private static ModelData getModelData(Path root, Map<String, byte[]> data, String modelId) throws IOException {
        var sources = new ModelHashCanonicalizer();
        // RawModelAssembler.java:394-410,549-554,655-675. The old file-list envelope retains the original
        // source names and bytes, unlike a fully baked model which only has a declared identity.
        for (var entry : data.entrySet()) {
            String name = entry.getKey();
            String lower = name.toLowerCase(Locale.ROOT);
            if (name.startsWith("sounds/")) sources.add("sound", name, entry.getValue());
            if (name.startsWith("functions/") && lower.endsWith(".molang"))
                sources.add("molang-func", name, entry.getValue());
            if (name.startsWith("lang/") && lower.endsWith(".json")) sources.add("language", name, entry.getValue());
        }
        return LegacyModelFiles.assemble(root, modelId, Type.YSM, sources, data.keySet(), name -> {
            byte[] original = data.get(name);
            if (MAIN_MODEL_FILE_NAME.equals(name) || ARM_MODEL_FILE_NAME.equals(name))
                Converter.fromJsonString(new String(original, StandardCharsets.UTF_8));
            return original;
        });
    }
}
