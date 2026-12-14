package com.fox.ysmu.model.format;

import static com.fox.ysmu.model.ServerModelManager.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;

import org.apache.commons.io.FileUtils;
import org.jetbrains.annotations.NotNull;

import com.fox.ysmu.data.ConfigDeclarations;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.resource.LegacyArrow;
import com.fox.ysmu.model.resource.LegacyInfo;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.YesModelUtils;
import com.fox.ysmu.ysmu;
import com.google.common.collect.Maps;

import software.bernie.geckolib3.geo.raw.pojo.Converter;
import software.bernie.geckolib3.geo.raw.pojo.RawGeoModel;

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
            if (data.isEmpty()) {
                return;
            }
            if (!data.containsKey(MAIN_MODEL_FILE_NAME)) {
                return;
            }
            if (!data.containsKey(ARM_MODEL_FILE_NAME)) {
                return;
            }
            if (data.keySet()
                .stream()
                .noneMatch(fileName -> fileName.endsWith(".png"))) {
                return;
            }

            BakedModel baked = cacheModel(data, modelId);
            if (baked != null) {
                // 第 6 项：唯一登记入口（显式来源优先级 + 同名冲突日志），不再是裸 put。
                // phase78：设置声明快照与登记一起交出。
                registerModel(modelId, baked.info, null, file, rootPath, baked.declarations);
                ModelIndexCache.remember(source, modelId, baked.info, null, baked.declarations);
            }
        } catch (Exception | LinkageError e) {
            ysmu.LOG.warn("Failed to cache legacy .ysm model {}", file, e);
        }
    }

    private static BakedModel cacheModel(Map<String, byte[]> input, String modelId) {
        try {
            ModelData data = getModelData(input, modelId);
            ServerModelInfo info = ModelCacheWriter.write(data);
            // 声明快照与登记来自同一个 ModelData（.ysm 容器没有 ysm.json 声明段，通常是空声明）。
            return new BakedModel(
                info,
                ConfigDeclarations.from(
                    data.getWheelDeclarations()
                        .values()));
        } catch (Exception | LinkageError e) {
            // M-16/M-18:统一日志,单个模型失败不影响其余模型。
            ysmu.LOG.warn("Failed to cache .ysm model {}", modelId, e);
        }
        return null;
    }

    @NotNull
    private static ModelData getModelData(Map<String, byte[]> data, String modelId) throws IOException {
        Map<String, byte[]> model = Maps.newHashMap();
        byte[] mainModel = getBytes(data, MAIN_MODEL_FILE_NAME);
        // An old file-list container may carry info.json next to main.json/arm.json; upstream reads it as the legacy
        // model's manifest (format/parser/LegacyManifestBuilder.java:18,72-93). Fold it into the geometry's
        // `ysm_extra_info` block, the carrier the client already reads (see model/resource/LegacyInfo); a container
        // without the entry keeps its geometry bytes untouched.
        model.put("main", LegacyInfo.mergeIntoGeometry(mainModel, LegacyInfo.parse(data.get(LegacyInfo.FILE_NAME))));
        model.put("arm", getBytes(data, ARM_MODEL_FILE_NAME));

        Map<String, byte[]> texture = Maps.newHashMap();
        data.forEach((name, textureData) -> {
            if (ARROW_TEXTURE_FILE_NAME.equals(name)) {
                // Same rule as FolderFormat: a flat model's arrow.png is the arrow sub-entity's texture, not one of
                // the player's skins (upstream's legacy manifest, format/parser/LegacyManifestBuilder.java:49-66).
                return;
            }
            if (name.endsWith(".png")) {
                texture.put(name, textureData);
            }
        });

        Map<String, byte[]> animation = Maps.newHashMap();
        animation.put("main", getBytes(data, MAIN_ANIMATION_FILE_NAME));
        animation.put("arm", getBytes(data, ARM_ANIMATION_FILE_NAME));
        animation.put("extra", getBytes(data, EXTRA_ANIMATION_FILE_NAME));

        LegacyArrow.append(
            model,
            texture,
            animation,
            data.get(LegacyArrow.MODEL_FILE),
            data.get(LegacyArrow.TEXTURE_FILE),
            data.get(LegacyArrow.ANIMATION_FILE));

        return new ModelData(modelId, Type.YSM, model, texture, animation);
    }

    private static byte[] getBytes(Map<String, byte[]> data, String fileName) throws IOException {
        // M1/D7:模型自己没带这份动画时落到内置 default。SOURCE 里根本没有 YsmFormat（.ysm 的解包路径是本仓自己的
        // 实现），所以这条内置回退是本仓的扩展，不是照抄；路径解析与 FolderFormat 共用
        // ServerModelManager.defaultAnimationFile。
        if (MAIN_ANIMATION_FILE_NAME.equals(fileName) && !data.containsKey(MAIN_ANIMATION_FILE_NAME)) {
            Path filePath = defaultAnimationFile(MAIN_ANIMATION_FILE_NAME);
            return FileUtils.readFileToByteArray(filePath.toFile());
        }
        if (ARM_ANIMATION_FILE_NAME.equals(fileName) && !data.containsKey(ARM_ANIMATION_FILE_NAME)) {
            Path filePath = defaultAnimationFile(ARM_ANIMATION_FILE_NAME);
            return FileUtils.readFileToByteArray(filePath.toFile());
        }
        if (EXTRA_ANIMATION_FILE_NAME.equals(fileName) && !data.containsKey(EXTRA_ANIMATION_FILE_NAME)) {
            Path filePath = defaultAnimationFile(EXTRA_ANIMATION_FILE_NAME);
            return FileUtils.readFileToByteArray(filePath.toFile());
        }

        if (MAIN_MODEL_FILE_NAME.equals(fileName) || ARM_MODEL_FILE_NAME.equals(fileName)) {
            String modelJson = new String(data.get(fileName), StandardCharsets.UTF_8);
            RawGeoModel rawModel = Converter.fromJsonString(modelJson);
            // 直接返回JSON字符串的字节数组，而不是尝试序列化RawGeoModel对象
            return modelJson.getBytes(StandardCharsets.UTF_8);
        }

        return data.get(fileName);
    }
}
