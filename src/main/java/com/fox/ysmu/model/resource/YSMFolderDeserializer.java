package com.fox.ysmu.model.resource;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.ysmu;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import software.bernie.geckolib3.geo.raw.pojo.FormatVersion;

public class YSMFolderDeserializer implements AutoCloseable {

    private static final String YSM_JSON = "ysm.json";
    private static final String MAIN_JSON = "main.json";
    private static final String ARM_JSON = "arm.json";
    private static final String MAIN_ANIMATION_JSON = "main.animation.json";
    private static final String ARM_ANIMATION_JSON = "arm.animation.json";
    private static final String EXTRA_ANIMATION_JSON = "extra.animation.json";

    /**
     * The resource directories a manifest may rename with {@code files.sound_path} / {@code files.function_path} /
     * {@code files.language_path} ({@code format/parser/RawModelAssembler.java:294-306}: {@code soundPath} defaults to
     * {@code "sounds"} and may also be declared on the deprecated {@code files.player.sound_path}, {@code functionPath}
     * to {@code "functions"}, {@code languagePath} to {@code "lang"}). Upstream collects each kind from its declared
     * root only, recursively, and names an entry by its path under that root without the extension
     * ({@code RawModelSource.collectFileNames:81-108} -> {@code writeSounds:422-461} / {@code writeFunctions:463-473} /
     * {@code writeLanguageFiles:475-489}).
     */
    private static final String DEFAULT_SOUND_PATH = "sounds";
    private static final String DEFAULT_FUNCTION_PATH = "functions";
    private static final String DEFAULT_LANGUAGE_PATH = "lang";

    private final Map<String, String> readFilesMd5Map = new TreeMap<>();
    private final Path rootPath;
    private final RawYsmModel model = new RawYsmModel();
    private String finalFolderHash = "";
    /** See {@link #DEFAULT_SOUND_PATH}; replaced by the manifest's declaration when it has one. */
    private String soundPath = DEFAULT_SOUND_PATH;
    /** See {@link #DEFAULT_FUNCTION_PATH}. */
    private String functionPath = DEFAULT_FUNCTION_PATH;
    /** See {@link #DEFAULT_LANGUAGE_PATH}. */
    private String languagePath = DEFAULT_LANGUAGE_PATH;

    public YSMFolderDeserializer(Path sourcePath) throws IOException {
        if (sourcePath == null || !Files.exists(sourcePath)) {
            throw new FileNotFoundException("Model source not found: " + sourcePath);
        }
        if (!Files.isDirectory(sourcePath)) {
            throw new IllegalArgumentException("Expected an OpenYSM model directory: " + sourcePath);
        }
        this.rootPath = sourcePath.toAbsolutePath()
            .normalize();
        this.model.formatVersion = 65535;
        this.model.modelId = sourcePath.getFileName() == null ? ""
            : sourcePath.getFileName()
                .toString();
    }

    public RawYsmModel deserialize() throws IOException {
        byte[] ysmJsonBytes = readResource(YSM_JSON);
        if (ysmJsonBytes != null) {
            JsonObject ysmJson = parseObject(ysmJsonBytes, YSM_JSON);
            parseYsmJson(ysmJson);
        } else {
            parseLegacyFormat();
        }

        parseGlobalResources();
        this.finalFolderHash = calculateFinalFolderHash();
        // S-03:字段名沿用 RawProperties.sha256，但这里写入的是"已读文件表"的 MD5 十六进制串，
        // 不是真正的 SHA-256。该值会经 ModelCacheWriter.getHashSource 参与 OpenYSM 二进制缓存名
        // 与哈希计算(rip.ysm.security.YsmCrypt.calculateModelHashes)，客户端侧用同一份数据得出
        // 同一个值，属于已上线的协议耦合，因此保留字段名与内容，仅在此说明。
        this.model.properties.sha256 = this.finalFolderHash;
        this.model.footer.version = 65535;
        validateMainPlayerModel();
        return this.model;
    }

    @Override
    public void close() {}

    public String getFolderHash() {
        return this.finalFolderHash;
    }

    private byte[] readResource(String relativePath) throws IOException {
        if (relativePath == null || relativePath.isEmpty()) {
            return null;
        }
        String normalizedRelative = normalizeResourcePath(relativePath);
        Path target = this.rootPath.resolve(normalizedRelative)
            .normalize();
        if (!target.startsWith(this.rootPath) || !Files.isRegularFile(target)) {
            return null;
        }
        byte[] data = Files.readAllBytes(target);
        if (!this.readFilesMd5Map.containsKey(normalizedRelative)) {
            this.readFilesMd5Map.put(normalizedRelative, md5Hex(data));
        }
        return data;
    }

    private static String normalizeResourcePath(String relativePath) {
        String normalized = relativePath.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    private void parseYsmJson(JsonObject ysmJson) throws IOException {
        // Upstream ModelManifest.java:25-43 / RawModelAssembler.java:143-145 (81509d78).
        if (ysmJson.has("owner") || ysmJson.has("name") || ysmJson.has("version")) {
            String identity = identityString(ysmJson, "owner") + "/" + identityString(ysmJson, "name");
            if (ysmJson.has("version")) identity += "@" + identityString(ysmJson, "version");
            try {
                model.properties.stableModelId = ModelId.parse(identity)
                    .toString();
            } catch (IllegalArgumentException invalid) {
                throw new IOException("Invalid declared model identity", invalid);
            }
        }
        if (hasObject(ysmJson, "metadata")) {
            parseMetadata(ysmJson.getAsJsonObject("metadata"));
        }
        if (hasObject(ysmJson, "properties")) {
            parseProperties(ysmJson.getAsJsonObject("properties"));
        }
        if (!hasObject(ysmJson, "files")) {
            throw new IOException("OpenYSM model is missing files section");
        }

        JsonObject files = ysmJson.getAsJsonObject("files");
        parseResourcePaths(files);
        if (hasObject(files, "player")) {
            parseMainEntity(files.getAsJsonObject("player"));
        }
        if (files.has("vehicles")) {
            parseSubEntities(files.get("vehicles"), this.model.vehicles, "vehicle");
        }
        if (files.has("projectiles")) {
            parseSubEntities(files.get("projectiles"), this.model.projectiles, "projectile");
        }
    }

    /**
     * Reads the manifest's resource roots: {@code files.sound_path} (with the deprecated
     * {@code files.player.sound_path}
     * as its fallback), {@code files.function_path} and {@code files.language_path}. All three are optional and default
     * to {@code sounds} / {@code functions} / {@code lang}, which is what upstream's
     * {@code RawModelAssembler.writeCommonAssets:294-306} does with the same keys.
     * <p>
     * This used to be hard-coded in {@link #parseGlobalResources()}, so a pack that renamed one of the three
     * directories had its sounds, {@code .molang} functions or language tables silently dropped - upstream parses and
     * reads them. The declared path is normalised like every other resource path of the manifest, and a declaration
     * that would escape the model directory is ignored (the model folder is the only readable root here).
     */
    private void parseResourcePaths(JsonObject files) {
        String declaredSoundPath = getStr(files, "sound_path", "");
        if (declaredSoundPath.isEmpty() && hasObject(files, "player")) {
            declaredSoundPath = getStr(files.getAsJsonObject("player"), "sound_path", "");
        }
        this.soundPath = normalizeResourceRoot(declaredSoundPath, DEFAULT_SOUND_PATH);
        this.functionPath = normalizeResourceRoot(getStr(files, "function_path", ""), DEFAULT_FUNCTION_PATH);
        this.languagePath = normalizeResourceRoot(getStr(files, "language_path", ""), DEFAULT_LANGUAGE_PATH);
    }

    /**
     * A manifest-declared resource root, or {@code defaultPath} when it is absent/blank or unusable. Usable means a
     * relative path that stays inside the model directory: {@link #readResource(String)} reads relative to
     * {@link #rootPath} and refuses to escape it, so a declaration like {@code ../sounds} is dropped here rather than
     * turning every resource read into a silent miss.
     */
    private static String normalizeResourceRoot(String declared, String defaultPath) {
        if (declared == null) {
            return defaultPath;
        }
        String normalized = normalizeResourcePath(declared.trim());
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty() || normalized.equals("..")
            || normalized.startsWith("../")
            || normalized.contains("/../")) {
            return defaultPath;
        }
        return normalized;
    }

    private void parseMetadata(JsonObject metaObj) throws IOException {
        this.model.metadata.name = getStr(metaObj, "name", "");
        this.model.metadata.tips = getStr(metaObj, "tips", "");
        if (hasObject(metaObj, "license")) {
            JsonObject license = metaObj.getAsJsonObject("license");
            this.model.metadata.licenseType = getStr(license, "type", "");
            this.model.metadata.licenseDescription = getStr(license, "desc", "");
        }

        if (hasArray(metaObj, "authors")) {
            for (JsonElement elem : metaObj.getAsJsonArray("authors")) {
                if (!elem.isJsonObject()) {
                    continue;
                }
                JsonObject authorObj = elem.getAsJsonObject();
                RawYsmModel.RawMetadata.Author author = new RawYsmModel.RawMetadata.Author();
                author.name = getStr(authorObj, "name", "");
                author.role = getStr(authorObj, "role", "");
                author.comment = getStr(authorObj, "comment", "");
                if (hasObject(authorObj, "contact")) {
                    copyStringMap(authorObj.getAsJsonObject("contact"), author.contacts);
                }
                author.avatar = getStr(authorObj, "avatar", "");
                if (!author.avatar.isEmpty()) {
                    byte[] avatarData = readResource(author.avatar);
                    if (avatarData != null) {
                        author.avatarImage = parseImage(author.name, avatarData);
                    }
                }
                this.model.metadata.authors.add(author);
            }
        }

        if (hasObject(metaObj, "link")) {
            copyStringMap(metaObj.getAsJsonObject("link"), this.model.metadata.links);
        }
    }

    private static String identityString(JsonObject root, String field) throws IOException {
        JsonElement value = root.get(field);
        if (value == null || !value.isJsonPrimitive()
            || !value.getAsJsonPrimitive()
                .isString()) {
            throw new IOException("Model identity field must be a string: " + field);
        }
        return value.getAsString();
    }

    private void parseProperties(JsonObject propsObj) throws IOException {
        String originVer = getStr(propsObj, "origin_ver", getStr(propsObj, "originVer", ""));
        if (!originVer.isBlank()) this.model.properties.originVer = originVer;
        this.model.properties.widthScale = (float) getDouble(propsObj, "width_scale", 0.7d);
        this.model.properties.heightScale = (float) getDouble(propsObj, "height_scale", 0.7d);
        this.model.properties.defaultTexture = getStr(propsObj, "default_texture", "default");
        this.model.properties.previewAnimation = getStr(propsObj, "preview_animation", "");
        this.model.properties.isFree = getBool(propsObj, "free", false);
        this.model.properties.renderLayersFirst = getBool(propsObj, "render_layers_first", false);
        this.model.properties.allCutout = getBool(propsObj, "all_cutout", false);
        this.model.properties.disablePreviewRotation = getBool(propsObj, "disable_preview_rotation", false);
        this.model.properties.guiNoLighting = getBool(propsObj, "gui_no_lighting", false);
        this.model.properties.mergeMultilineExpr = getBool(propsObj, "merge_multiline_expr", false);
        this.model.properties.guiForeground = getStr(propsObj, "gui_foreground", "");
        this.model.properties.guiBackground = getStr(propsObj, "gui_background", "");

        if (hasObject(propsObj, "extra_animation")) {
            copyStringMap(propsObj.getAsJsonObject("extra_animation"), this.model.properties.extraAnimations);
        }
        if (hasArray(propsObj, "extra_animation_classify")) {
            for (JsonElement elem : propsObj.getAsJsonArray("extra_animation_classify")) {
                if (!elem.isJsonObject()) {
                    continue;
                }
                JsonObject classifyObj = elem.getAsJsonObject();
                RawYsmModel.ExtraAnimationClassify classify = new RawYsmModel.ExtraAnimationClassify();
                classify.id = getStr(classifyObj, "id", "");
                if (hasObject(classifyObj, "extra_animation")) {
                    copyStringMap(classifyObj.getAsJsonObject("extra_animation"), classify.extras);
                }
                this.model.properties.extraAnimationClassifies.add(classify);
            }
        }
        if (hasArray(propsObj, "extra_animation_buttons")) {
            parseExtraAnimationButtons(propsObj.getAsJsonArray("extra_animation_buttons"));
        }

        loadGuiImage(this.model.properties.guiForeground, "gui_foreground");
        loadGuiImage(this.model.properties.guiBackground, "gui_background");
    }

    private void parseExtraAnimationButtons(JsonArray buttons) {
        for (JsonElement elem : buttons) {
            if (!elem.isJsonObject()) {
                continue;
            }
            JsonObject buttonObj = elem.getAsJsonObject();
            RawYsmModel.ExtraAnimationButton button = new RawYsmModel.ExtraAnimationButton();
            button.id = getStr(buttonObj, "id", "");
            button.name = getStr(buttonObj, "name", "");
            button.description = getStr(buttonObj, "description", "");
            if (hasArray(buttonObj, "config_forms")) {
                for (JsonElement formElem : buttonObj.getAsJsonArray("config_forms")) {
                    if (!formElem.isJsonObject()) {
                        continue;
                    }
                    JsonObject formObj = formElem.getAsJsonObject();
                    RawYsmModel.ConfigForm form = new RawYsmModel.ConfigForm();
                    form.type = getStr(formObj, "type", "");
                    form.title = getStr(formObj, "title", "");
                    form.description = getStr(formObj, "description", "");
                    form.defaultValue = getStr(formObj, "value", "");
                    // 上游的 ConfigForms POJO 用字段初值给缺省（tmp/YesSteveModel-dev-1.20/.../
                    // format/parser/pojo/manifest/settings/ConfigForms.java:10-12：step=1、min=0、max=100），
                    // Gson 只在字段缺失时保留初值。这里此前默认 0/0/0，会让没写这三个键的第三方包得到
                    // 步长 0、上下界 0 的滑块（无法拖动）。
                    form.step = (float) getDouble(formObj, "step", 1d);
                    form.min = (float) getDouble(formObj, "min", 0d);
                    form.max = (float) getDouble(formObj, "max", 100d);
                    if (hasObject(formObj, "labels")) {
                        copyStringMap(formObj.getAsJsonObject("labels"), form.labels);
                    }
                    button.forms.add(form);
                }
            }
            this.model.properties.extraAnimationButtons.add(button);
        }
    }

    private void loadGuiImage(String path, String id) throws IOException {
        if (path == null || path.isEmpty()) {
            return;
        }
        byte[] data = readResource(path);
        if (data == null) {
            data = readResource("background/" + id + ".png");
        }
        if (data != null) {
            this.model.properties.backgroundImages.add(parseImage(id, data));
        }
    }

    private void parseMainEntity(JsonObject playerObj) throws IOException {
        if (!hasObject(playerObj, "model")) {
            throw new IOException("OpenYSM player section is missing model object");
        }
        JsonObject modelObj = playerObj.getAsJsonObject("model");
        if (modelObj.has("main")) {
            byte[] data = readResource(
                modelObj.get("main")
                    .getAsString());
            if (data != null) {
                this.model.mainEntity.mainModel = parseGeometry(
                    data,
                    1,
                    modelObj.get("main")
                        .getAsString());
            }
        }
        if (modelObj.has("arm")) {
            byte[] data = readResource(
                modelObj.get("arm")
                    .getAsString());
            if (data != null) {
                this.model.mainEntity.armModel = parseGeometry(
                    data,
                    2,
                    modelObj.get("arm")
                        .getAsString());
            }
        }

        if (playerObj.has("texture")) {
            Iterable<JsonElement> textureElements = asIterable(playerObj.get("texture"));
            for (JsonElement elem : textureElements) {
                parseTextureReference(elem, this.model.mainEntity.textures);
            }
        }

        if (hasObject(playerObj, "animation")) {
            JsonObject animObj = playerObj.getAsJsonObject("animation");
            for (Map.Entry<String, JsonElement> entry : animObj.entrySet()) {
                if (!entry.getValue()
                    .isJsonPrimitive()) {
                    continue;
                }
                byte[] animData = readResource(
                    entry.getValue()
                        .getAsString());
                if (animData != null) {
                    RawYsmModel.RawAnimationFile animationFile = parseAnimations(animData);
                    animationFile.sourceJson = animData;
                    animationFile.fileHash = sha256Hex(animData);
                    animationFile.animType = getAnimTypeFromKey(entry.getKey());
                    this.model.mainEntity.animationFiles.put(entry.getKey(), animationFile);
                }
            }
        }

        if (hasArray(playerObj, "animation_controllers")) {
            for (JsonElement elem : playerObj.getAsJsonArray("animation_controllers")) {
                if (!elem.isJsonPrimitive()) {
                    continue;
                }
                String path = elem.getAsString();
                byte[] data = readResource(path);
                if (data != null) {
                    RawYsmModel.RawAnimationControllerFile file = new RawYsmModel.RawAnimationControllerFile();
                    file.name = extractFileName(path);
                    file.hash = sha256Hex(data);
                    file.sourceJson = data;
                    parseAnimationControllers(data, file.controllers);
                    this.model.mainEntity.animationControllerFiles.add(file);
                }
            }
        }
    }

    private void parseTextureReference(JsonElement elem, Map<String, RawYsmModel.RawTexture> textures)
        throws IOException {
        String texturePath = null;
        if (elem.isJsonPrimitive()) {
            texturePath = elem.getAsString();
        } else if (elem.isJsonObject() && elem.getAsJsonObject()
            .has("uv")) {
                texturePath = elem.getAsJsonObject()
                    .get("uv")
                    .getAsString();
            }
        if (texturePath == null || texturePath.isEmpty()) {
            return;
        }
        byte[] textureData = readResource(texturePath);
        if (textureData == null) {
            return;
        }

        RawYsmModel.RawTexture texture = parseTexture(texturePath, textureData);
        if (elem.isJsonObject()) {
            JsonObject obj = elem.getAsJsonObject();
            if (obj.has("normal")) {
                addSubTexture(
                    texture,
                    obj.get("normal")
                        .getAsString(),
                    1);
            }
            if (obj.has("specular")) {
                addSubTexture(
                    texture,
                    obj.get("specular")
                        .getAsString(),
                    2);
            }
        }
        textures.put(texture.name, texture);
    }

    private void addSubTexture(RawYsmModel.RawTexture texture, String path, int specularType) throws IOException {
        byte[] data = readResource(path);
        if (data == null) {
            return;
        }
        ModelImageConverter.Result converted = ModelImageConverter.toPng(data, path);
        RawYsmModel.RawTexture.SubTexture subTexture = new RawYsmModel.RawTexture.SubTexture();
        subTexture.specularType = specularType;
        subTexture.hash = sha256Hex(converted.data);
        subTexture.width = converted.width;
        subTexture.height = converted.height;
        subTexture.imageFormat = converted.format;
        subTexture.data = converted.data;
        subTexture.unknownFlag = 1;
        texture.subTextures.add(subTexture);
    }

    private RawYsmModel.RawTexture parseTexture(String path, byte[] data) throws IOException {
        ModelImageConverter.Result converted = ModelImageConverter.toPng(data, path);
        RawYsmModel.RawTexture texture = new RawYsmModel.RawTexture();
        texture.name = extractFileName(path);
        texture.sourceFileName = extractFileNameWithExtension(path);
        texture.hash = sha256Hex(converted.data);
        texture.width = converted.width;
        texture.height = converted.height;
        texture.imageFormat = converted.format;
        texture.data = converted.data;
        texture.unknownFlag = 1;
        return texture;
    }

    private void parseSubEntities(JsonElement sectionElem, Map<String, RawYsmModel.RawSubEntity> targetMap,
        String defaultIdentifier) throws IOException {
        if (!sectionElem.isJsonArray() && !sectionElem.isJsonObject()) {
            return;
        }
        List<JsonObject> items = new ArrayList<>();
        if (sectionElem.isJsonArray()) {
            for (JsonElement elem : sectionElem.getAsJsonArray()) {
                if (elem.isJsonObject()) {
                    items.add(elem.getAsJsonObject());
                }
            }
        } else {
            JsonObject object = sectionElem.getAsJsonObject();
            for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
                if (entry.getValue()
                    .isJsonObject()) {
                    JsonObject item = entry.getValue()
                        .getAsJsonObject();
                    if (!item.has("match")) {
                        item.addProperty("__temp_identifier", entry.getKey());
                    }
                    items.add(item);
                }
            }
        }

        int index = 0;
        for (JsonObject item : items) {
            // 单个子实体（载具/投掷物）失败不得拖垮整个玩家模型：01_taisho_maid 的 models/foxcar.json 声明
            // format_version 1.21.0，以前会让整只"酒狐"从模型列表里消失；现在只丢这一个子实体。
            String identifier = getStr(item, "__temp_identifier", defaultIdentifier + "_" + index);
            try {
                RawYsmModel.RawSubEntity sub = new RawYsmModel.RawSubEntity();
                sub.identifier = identifier;
                if (item.has("match")) {
                    sub.matchIds = readStringArray(item.get("match"));
                }
                if (item.has("model")) {
                    byte[] modelData = readResource(
                        item.get("model")
                            .getAsString());
                    if (modelData != null) {
                        sub.model = parseGeometry(
                            modelData,
                            0,
                            item.get("model")
                                .getAsString());
                    }
                }
                if (item.has("texture")) {
                    for (JsonElement textureElem : asIterable(item.get("texture"))) {
                        parseTextureReference(textureElem, sub.textures);
                    }
                }
                if (item.has("animation")) {
                    for (JsonElement animElem : asIterable(item.get("animation"))) {
                        if (!animElem.isJsonPrimitive()) {
                            continue;
                        }
                        byte[] animData = readResource(animElem.getAsString());
                        if (animData != null) {
                            RawYsmModel.RawAnimationFile animationFile = parseAnimations(animData);
                            animationFile.sourceJson = animData;
                            animationFile.fileHash = sha256Hex(animData);
                            sub.animationFiles.put(extractFileName(animElem.getAsString()), animationFile);
                        }
                    }
                }
                targetMap.put(sub.identifier, sub);
            } catch (Exception e) {
                ysmu.LOG.warn("Skipping {} '{}' of model {}: it cannot be parsed", defaultIdentifier, identifier, e);
            }
            index++;
        }
    }

    /**
     * Parses one geometry JSON file into the bone/cube tree the binary serializer understands.
     * <p>
     * The old implementation ran {@code Converter.fromJsonString} first and discarded the bound POJOs, only to build
     * the same document as a Gson tree right after. The round-2 JFR sample put Jackson at about 10.8% of cold
     * processing, and this call's result is thrown away, so the gate is now a structure check over the tree this
     * method already needs
     * ({@link #validateGeometryDocument}); it mirrors the POJO fields the old bind checked, so malformed documents
     * keep being refused without paying for a second object graph. The gate keeps Jackson's acceptance range for
     * Boolean fields, but the values baked here stay Gson's (see {@link #getBool}), because cache version 16 was
     * written with that reading and must not change meaning under the same cache name.
     * {@code ModelFileValidator} still runs the full Jackson bind on upload, and the client still runs it when it
     * builds the geometry, so neither of those gates loses its answer.
     */
    private RawYsmModel.RawGeometry parseGeometry(byte[] data, int modelType, String sourcePath) throws IOException {
        JsonObject root;
        try {
            root = parseObject(data, sourcePath);
        } catch (RuntimeException malformed) {
            // The removed Jackson bind used to report syntax errors as IOException before this point.
            throw new IOException("Invalid geometry JSON " + sourcePath, malformed);
        }
        validateGeometryDocument(root, sourcePath);

        RawYsmModel.RawGeometry geometry = new RawYsmModel.RawGeometry();
        geometry.modelType = modelType;
        geometry.sha256 = sha256Hex(data);
        geometry.sourceJson = data;
        JsonObject description = findGeometryDescription(root);
        if (description != null) {
            geometry.identifier = getStr(description, "identifier", "");
            geometry.textureWidth = (float) getDouble(description, "texture_width", 64d);
            geometry.textureHeight = (float) getDouble(description, "texture_height", 64d);
            geometry.visibleBoundsWidth = (float) getDouble(description, "visible_bounds_width", 0d);
            geometry.visibleBoundsHeight = (float) getDouble(description, "visible_bounds_height", 0d);
            geometry.visibleBoundsOffset = getFloatArray(description, "visible_bounds_offset", 3);
        }
        JsonArray bones = findGeometryBones(root);
        if (bones != null) {
            for (JsonElement boneElem : bones) {
                if (!boneElem.isJsonObject()) {
                    continue;
                }
                JsonObject boneObj = boneElem.getAsJsonObject();
                RawYsmModel.RawBone bone = new RawYsmModel.RawBone();
                bone.name = getStr(boneObj, "name", "");
                bone.parentName = getStr(boneObj, "parent", "");
                // M-03:内部约定见 RawYsmModelAdapter.generatedPivotArray/generatedRotationArray：
                // 枢轴 X 取反；旋转以弧度保存，且 X/Y 取反、Z 保持。ysm.json / main.json 里是
                // 未取反的角度值，所以在这里做一次转换。
                float[] pivot = getFloatArray(boneObj, "pivot", 3);
                bone.pivot = new float[] { -pivot[0], pivot[1], pivot[2] };
                float[] rotation = getFloatArray(boneObj, "rotation", 3);
                bone.rotation = new float[] { (float) -Math.toRadians(rotation[0]),
                    (float) -Math.toRadians(rotation[1]), (float) Math.toRadians(rotation[2]) };

                float boneInflate = (float) getDouble(boneObj, "inflate", 0d);
                // Bake with Gson's reading, not Jackson's: bake version 16's caches were written that way, and
                // getJacksonBool only decides whether the validation gate accepts the token (see its javadoc).
                boolean boneMirror = getBool(boneObj, "mirror", false);
                if (hasArray(boneObj, "cubes")) {
                    for (JsonElement cubeElem : boneObj.getAsJsonArray("cubes")) {
                        if (!cubeElem.isJsonObject()) {
                            continue;
                        }
                        // M-02:把 JSON 立方体烘焙成二进制的 face 列表，否则 OpenYSM 二进制同步
                        // 载荷(YSMBinarySerializer.writeGeometry 只写 bones/cubes/faces)会退化成
                        // 一个没有任何几何的模型。
                        bone.cubes.add(parseCube(geometry, cubeElem.getAsJsonObject(), boneInflate, boneMirror));
                    }
                }
                geometry.bones.add(bone);
            }
        }
        return geometry;
    }

    /**
     * 把 ysm.json/main.json 里的一个 cube 烘焙成二进制格式使用的四边面列表。
     * 坐标约定与 {@code OpenYSM} 参考实现一致(位置除以 16，X 轴取反)。
     *
     * <p>
     * {@code mirror} 在上游是<b>两个</b>不同的东西，不能合成一个布尔值
     * （{@code tmp/YesSteveModel-dev-1.20/format/parser/GeoBuilder.java}）：
     * <ul>
     * <li><b>布局</b>：{@code mirroredLayout = boneMirror || cube.mirror}（{@code GeoBuilder.java:120}），决定每个方向
     * 使用哪一组顶点序——镜像布局下 west/east 必然交换，up/down 只在逐面 uv 分支交换（{@code addPerFaceQuads:142-157}），
     * box uv 分支不交换 up/down（{@code addBoxQuads:169-183}）；</li>
     * <li><b>贴图与法线</b>：只跟 <b>cube 自己的</b> {@code mirror}（{@code cubeMirror}，{@code GeoBuilder.java:122,125}
     * 传入、{@code GeoQuad} 的 {@code mirrorIn} 与 {@code CubeBuilder.addQuad:282-285} 消费），控制 u 方向是否翻转
     * 以及法线 x 分量是否取反（{@code Direction.createNormal:251-253}）。</li>
     * </ul>
     * 修复前这里把二者合并成一个 {@code mirror}（且是“cube 覆盖 bone”而不是上游的“或”）：bone 声明 mirror、cube
     * 未声明时，legacy 通道（原样转发 JSON，客户端引擎按上游语义渲染）与 OpenYSM 二进制通道（这里烘焙）会得到相反的
     * 东/西、上/下面 UV 方向与法线符号；逐面 uv + cube 自身 mirror 的 up/down 面也少了一次顶点组交换。
     */
    private static RawYsmModel.RawCube parseCube(RawYsmModel.RawGeometry geometry, JsonObject cubeObj,
        float boneInflate, boolean boneMirror) {
        RawYsmModel.RawCube cube = new RawYsmModel.RawCube();

        float inflate = cubeObj.has("inflate") ? cubeObj.get("inflate")
            .getAsFloat() : boneInflate;
        // Upstream's Bone.mirror and Cube.mirror both default to false and are OR-ed for the layout switch, while the
        // uv/normal half reads only the cube's own flag (see this method's javadoc). Gson's reading keeps the baked
        // result byte-compatible with cache version 16; the validation gate still accepts Jackson's wider token set.
        boolean cubeMirror = getBool(cubeObj, "mirror", false);
        boolean mirroredLayout = boneMirror || cubeMirror;

        float[] origin = getFloatArray(cubeObj, "origin", 3);
        float[] size = getFloatArray(cubeObj, "size", 3);

        float x = -origin[0] - size[0] - inflate;
        float y = origin[1] - inflate;
        float z = origin[2] - inflate;
        float width = size[0] + inflate * 2f;
        float height = size[1] + inflate * 2f;
        float depth = size[2] + inflate * 2f;

        CubeBakeTransform bake = null;
        if (cubeObj.has("rotation") || cubeObj.has("pivot")) {
            bake = new CubeBakeTransform(getFloatArray(cubeObj, "pivot", 3), getFloatArray(cubeObj, "rotation", 3));
        }

        JsonElement uvElem = cubeObj.get("uv");
        if (uvElem == null || uvElem.isJsonNull()) {
            return cube;
        }
        JsonObject faceUvs;
        boolean boxUv;
        if (uvElem.isJsonArray()) {
            JsonArray uvArray = uvElem.getAsJsonArray();
            float uvX = uvArray.size() > 0 ? uvArray.get(0)
                .getAsFloat() : 0f;
            float uvY = uvArray.size() > 1 ? uvArray.get(1)
                .getAsFloat() : 0f;
            faceUvs = createBoxUv(
                uvX,
                uvY,
                (float) Math.floor(size[0]),
                (float) Math.floor(size[1]),
                (float) Math.floor(size[2]));
            boxUv = true;
        } else if (uvElem.isJsonObject()) {
            faceUvs = uvElem.getAsJsonObject();
            boxUv = false;
        } else {
            return cube;
        }

        // Every face keeps its own uv data; the layout switch moves which corner group that direction is drawn on.
        bakeFace(
            cube,
            faceUvs,
            "north",
            boxUv,
            mirroredLayout,
            cubeMirror,
            x,
            y,
            z,
            width,
            height,
            depth,
            geometry,
            bake);
        bakeFace(
            cube,
            faceUvs,
            "south",
            boxUv,
            mirroredLayout,
            cubeMirror,
            x,
            y,
            z,
            width,
            height,
            depth,
            geometry,
            bake);
        bakeFace(
            cube,
            faceUvs,
            "east",
            boxUv,
            mirroredLayout,
            cubeMirror,
            x,
            y,
            z,
            width,
            height,
            depth,
            geometry,
            bake);
        bakeFace(
            cube,
            faceUvs,
            "west",
            boxUv,
            mirroredLayout,
            cubeMirror,
            x,
            y,
            z,
            width,
            height,
            depth,
            geometry,
            bake);
        bakeFace(cube, faceUvs, "up", boxUv, mirroredLayout, cubeMirror, x, y, z, width, height, depth, geometry, bake);
        bakeFace(
            cube,
            faceUvs,
            "down",
            boxUv,
            mirroredLayout,
            cubeMirror,
            x,
            y,
            z,
            width,
            height,
            depth,
            geometry,
            bake);
        return cube;
    }

    private static void bakeFace(RawYsmModel.RawCube cube, JsonObject faceUvs, String faceType, boolean boxUv,
        boolean mirroredLayout, boolean cubeMirror, float x, float y, float z, float width, float height, float depth,
        RawYsmModel.RawGeometry geometry, CubeBakeTransform bake) {
        if (!hasObject(faceUvs, faceType)) {
            return;
        }
        JsonObject faceData = faceUvs.getAsJsonObject(faceType);
        float[] uv = getFloatArray(faceData, "uv", 2);
        float[] uvSize = getFloatArray(faceData, "uv_size", 2);

        float textureWidth = geometry.textureWidth > 0f ? geometry.textureWidth : 64f;
        float textureHeight = geometry.textureHeight > 0f ? geometry.textureHeight : 64f;
        float u0 = uv[0] / textureWidth;
        float v0 = uv[1] / textureHeight;
        float u1 = (uv[0] + uvSize[0]) / textureWidth;
        float v1 = (uv[1] + uvSize[1]) / textureHeight;
        // Upstream's GeoQuad: the horizontal uv order and the normal's x sign follow the cube's OWN mirror flag
        // (GeoBuilder.java:282-285 `mirror ? {u1..} : {u2..}`, :251-253 `createNormal(boolean mirror)`), not the
        // bone's. The layout switch below is what combines the two flags.
        if (!cubeMirror) {
            float swap = u0;
            u0 = u1;
            u1 = swap;
        }

        float[] rawNormal;
        switch (faceType) {
            case "west":
                rawNormal = new float[] { -1f, 0f, 0f };
                break;
            case "east":
                rawNormal = new float[] { 1f, 0f, 0f };
                break;
            case "north":
                rawNormal = new float[] { 0f, 0f, -1f };
                break;
            case "south":
                rawNormal = new float[] { 0f, 0f, 1f };
                break;
            case "up":
                rawNormal = new float[] { 0f, 1f, 0f };
                break;
            default:
                rawNormal = new float[] { 0f, -1f, 0f };
                break;
        }
        if (cubeMirror) {
            // GeoQuad flips only the x component of the direction normal when its mirrorIn is true.
            rawNormal[0] = -rawNormal[0];
        }

        float x1 = x / 16f;
        float x2 = (x + width) / 16f;
        float y1 = y / 16f;
        float y2 = (y + height) / 16f;
        float z1 = z / 16f;
        float z2 = (z + depth) / 16f;

        float[] p1 = { x1, y1, z1 };
        float[] p2 = { x1, y1, z2 };
        float[] p3 = { x1, y2, z1 };
        float[] p4 = { x1, y2, z2 };
        float[] p5 = { x2, y1, z1 };
        float[] p6 = { x2, y1, z2 };
        float[] p7 = { x2, y2, z1 };
        float[] p8 = { x2, y2, z2 };

        float[][] points = new float[][] { p1, p2, p3, p4, p5, p6, p7, p8 };
        float[][] corners = faceCorners(faceType, points, mirroredLayout, boxUv);

        RawYsmModel.RawFace face = new RawYsmModel.RawFace();
        if (bake == null) {
            face.normal = rawNormal;
            for (int i = 0; i < 4; i++) {
                face.positions[i] = corners[i];
            }
        } else {
            bake.rotateNormal(rawNormal, face.normal);
            for (int i = 0; i < 4; i++) {
                bake.apply(corners[i], face.positions[i]);
            }
        }
        face.u = new float[] { u0, u1, u1, u0 };
        face.v = new float[] { v0, v0, v1, v1 };
        cube.faces.add(face);
    }

    /**
     * The four corners one face direction is drawn on, in the order the engine's {@code GeoQuad} consumes them.
     * {@code points} is the cube's p1..p8 in the engine's numbering (1/3/5/7 are the min-x plane, 5..8 the max-x one,
     * exactly as the port engine's {@code GeoCube.createFromPojoCube:209-237} names them; the server bake uses the same
     * order here).
     * <p>
     * In a mirrored layout the corner group moves to the opposite side. Upstream has <b>two</b> variants and they
     * differ: per-face uv swaps west/east <b>and</b> up/down
     * ({@code GeoBuilder.addPerFaceQuads:149-156}), box uv swaps only west/east
     * ({@code addBoxQuads:176-183}) - the port engine's {@code GeoCube} carries the same split
     * ({@code :329-396} per-face, {@code :476-531} box), so this must not be generalised into one rule.
     */
    private static float[][] faceCorners(String faceType, float[][] points, boolean mirroredLayout, boolean boxUv) {
        String direction = mirroredLayout ? layoutDirection(faceType, boxUv) : faceType;
        switch (direction) {
            case "west":
                return new float[][] { points[3], points[2], points[0], points[1] };
            case "east":
                return new float[][] { points[6], points[7], points[5], points[4] };
            case "north":
                return new float[][] { points[2], points[6], points[4], points[0] };
            case "south":
                return new float[][] { points[7], points[3], points[1], points[5] };
            case "up":
                return new float[][] { points[3], points[7], points[6], points[2] };
            default:
                return new float[][] { points[0], points[4], points[5], points[1] };
        }
    }

    /**
     * The corner group a face uses in a mirrored layout: west/east always swap; up/down swap only for per-face uv
     * (upstream {@code addBoxQuads:176-183} keeps them in place), north/south never do.
     */
    private static String layoutDirection(String faceType, boolean boxUv) {
        switch (faceType) {
            case "west":
                return "east";
            case "east":
                return "west";
            case "up":
                return boxUv ? "up" : "down";
            case "down":
                return boxUv ? "down" : "up";
            default:
                return faceType;
        }
    }

    /** 把 box-uv 数组形式(uv 偏移 + 尺寸)展开成六个面的 uv 节点。 */
    private static JsonObject createBoxUv(float uvX, float uvY, float dx, float dy, float dz) {
        JsonObject uv = new JsonObject();
        uv.add("north", createFaceUvNode(uvX + dz, uvY + dz, dx, dy));
        uv.add("south", createFaceUvNode(uvX + dz + dx + dz, uvY + dz, dx, dy));
        uv.add("east", createFaceUvNode(uvX, uvY + dz, dz, dy));
        uv.add("west", createFaceUvNode(uvX + dz + dx, uvY + dz, dz, dy));
        uv.add("up", createFaceUvNode(uvX + dz, uvY, dx, dz));
        uv.add("down", createFaceUvNode(uvX + dz + dx, uvY + dz, dx, -dz));
        return uv;
    }

    private static JsonObject createFaceUvNode(float u, float v, float width, float height) {
        JsonObject node = new JsonObject();
        JsonArray uv = new JsonArray();
        // t41:JsonArray.add 只接受 JsonElement,float 不会隐式转换(dev 树曾因此 BUILD FAILED)。
        // 这里用 box 成 Number 的 JsonPrimitive 显式构造,与仓库既有写法一致
        // (RawYsmModelAdapter.java:650 的 new JsonPrimitive((Number) value)、:467 的
        // new JsonPrimitive((double) value));写进去的仍是原来的四个 float 值。
        uv.add(new JsonPrimitive(Float.valueOf(u)));
        uv.add(new JsonPrimitive(Float.valueOf(v)));
        JsonArray size = new JsonArray();
        size.add(new JsonPrimitive(Float.valueOf(width)));
        size.add(new JsonPrimitive(Float.valueOf(height)));
        node.add("uv", uv);
        node.add("uv_size", size);
        return node;
    }

    private RawYsmModel.RawAnimationFile parseAnimations(byte[] data) {
        RawYsmModel.RawAnimationFile file = new RawYsmModel.RawAnimationFile();
        JsonObject root = parseObject(data, "animation");
        if (!hasObject(root, "animations")) {
            return file;
        }
        JsonObject animations = root.getAsJsonObject("animations");
        for (Map.Entry<String, JsonElement> entry : animations.entrySet()) {
            RawYsmModel.RawAnimation animation = new RawYsmModel.RawAnimation();
            animation.name = entry.getKey();
            if (entry.getValue()
                .isJsonObject()) {
                JsonObject animObj = entry.getValue()
                    .getAsJsonObject();
                // M-20（非目标）：`animation_length` 缺失时的默认值仍按 dev 保持 0d，
                // 与参考实现的 Float.POSITIVE_INFINITY 不同，本阶段不改。
                animation.length = (float) getDouble(animObj, "animation_length", 0d);
                animation.loopMode = parseLoopMode(animObj.get("loop"));
                // Bedrock's per-animation playback rate and custom time advance. Both are "number or MoLang
                // expression", so they are carried as text: the engine's Animation fields are Strings and its own
                // parser evaluates them. Without this the value never entered the structure, so it was lost on every
                // path that re-emits the animation from these fields instead of reusing the source JSON - i.e. the
                // whole OpenYSM binary channel. See RawYsmModel.RawAnimation#animSpeed.
                animation.animSpeed = getPrimitiveText(animObj, "anim_speed");
                animation.animTimeUpdate = getPrimitiveText(animObj, "anim_time_update");
                if (animObj.has("blend_weight") && !animObj.get("blend_weight")
                    .isJsonNull()) {
                    JsonElement blend = animObj.get("blend_weight");
                    if (blend.isJsonPrimitive() && blend.getAsJsonPrimitive()
                        .isNumber()) {
                        animation.blendWeight = blend.getAsFloat();
                    } else {
                        animation.blendWeight = blend.getAsString();
                    }
                }
                if (hasObject(animObj, "bones")) {
                    for (Map.Entry<String, JsonElement> boneEntry : animObj.getAsJsonObject("bones")
                        .entrySet()) {
                        if (!boneEntry.getValue()
                            .isJsonObject()) {
                            continue;
                        }
                        JsonObject boneObj = boneEntry.getValue()
                            .getAsJsonObject();
                        RawYsmModel.RawBoneAnimation bone = new RawYsmModel.RawBoneAnimation();
                        bone.boneName = boneEntry.getKey();
                        // M-02:关键帧必须真的落进 RawKeyframe，否则二进制载荷只有骨名没有轨道。
                        parseChannelToKeyframes(boneObj, "rotation", bone.rotation);
                        parseChannelToKeyframes(boneObj, "position", bone.position);
                        parseChannelToKeyframes(boneObj, "scale", bone.scale);
                        animation.boneAnimations.add(bone);
                    }
                }
                parseTimeline(animObj, animation, this.model.properties.mergeMultilineExpr);
                parseSoundEffects(animObj, animation);
            }
            file.animations.put(animation.name, animation);
        }
        return file;
    }

    /** M-02:把一条骨骼轨道的 JSON 关键帧解析成内部 {@link RawYsmModel.RawKeyframe} 列表。 */
    private static void parseChannelToKeyframes(JsonObject boneObj, String channel,
        List<RawYsmModel.RawKeyframe> target) {
        JsonElement channelElem = boneObj.get(channel);
        if (channelElem == null || channelElem.isJsonNull()) {
            return;
        }
        if (!channelElem.isJsonObject()) {
            RawYsmModel.RawKeyframe keyframe = new RawYsmModel.RawKeyframe();
            keyframe.timestamp = 0f;
            keyframe.interpolationMode = 0;
            keyframe.hasPreData = false;
            keyframe.postData = molangArray(channelElem);
            target.add(keyframe);
            return;
        }

        List<Map.Entry<String, JsonElement>> entries = new ArrayList<>(
            channelElem.getAsJsonObject()
                .entrySet());
        entries.sort((left, right) -> Float.compare(parseTimestamp(left.getKey()), parseTimestamp(right.getKey())));
        for (Map.Entry<String, JsonElement> entry : entries) {
            float timestamp = parseTimestamp(entry.getKey());
            if (timestamp < 0f) {
                continue;
            }
            RawYsmModel.RawKeyframe keyframe = new RawYsmModel.RawKeyframe();
            keyframe.timestamp = timestamp;
            keyframe.interpolationMode = 0;
            JsonElement value = entry.getValue();
            if (value != null && value.isJsonObject()) {
                JsonObject valueObj = value.getAsJsonObject();
                if (valueObj.has("lerp_mode") && !valueObj.get("lerp_mode")
                    .isJsonNull()) {
                    String lerpMode = valueObj.get("lerp_mode")
                        .getAsString();
                    if ("catmullrom".equals(lerpMode)) {
                        keyframe.interpolationMode = 2;
                    } else if ("step".equals(lerpMode)) {
                        keyframe.interpolationMode = 1;
                    }
                } else {
                    keyframe.interpolationMode = 1;
                }
                if (valueObj.has("pre") && valueObj.has("post")) {
                    keyframe.hasPreData = true;
                    keyframe.preData = molangArray(valueObj.get("pre"));
                    keyframe.postData = molangArray(valueObj.get("post"));
                } else {
                    keyframe.hasPreData = false;
                    keyframe.postData = molangArray(
                        valueObj.has("post") ? valueObj.get("post")
                            : valueObj.has("pre") ? valueObj.get("pre") : valueObj);
                }
            } else {
                keyframe.hasPreData = false;
                keyframe.postData = molangArray(value);
            }
            target.add(keyframe);
        }
    }

    // Upstream Animation.Deserializer.readTimeline:120-155: merging joins only string lines with
    // a trailing newline, while the default preserves each line as a separate instruction.
    static void parseTimeline(JsonObject animObj, RawYsmModel.RawAnimation animation, boolean mergeLines) {
        if (!hasObject(animObj, "timeline")) {
            return;
        }
        for (Map.Entry<String, JsonElement> entry : animObj.getAsJsonObject("timeline")
            .entrySet()) {
            float timestamp = parseTimestamp(entry.getKey());
            if (timestamp < 0f) {
                continue;
            }
            RawYsmModel.RawTimelineEvent event = new RawYsmModel.RawTimelineEvent();
            event.timestamp = timestamp;
            JsonElement value = entry.getValue();
            if (value != null && value.isJsonArray()) {
                StringBuilder merged = mergeLines ? new StringBuilder() : null;
                for (JsonElement line : value.getAsJsonArray()) {
                    if (line == null || line.isJsonNull()
                        || !line.isJsonPrimitive()
                        || !line.getAsJsonPrimitive()
                            .isString()) {
                        continue;
                    }
                    if (mergeLines) {
                        merged.append(line.getAsString())
                            .append('\n');
                    } else {
                        event.events.add(line.getAsString());
                    }
                }
                if (mergeLines) {
                    event.events.add(merged.toString());
                }
            } else if (value != null && value.isJsonPrimitive()
                && value.getAsJsonPrimitive()
                    .isString()) {
                        event.events.add(value.getAsString());
                    }
            animation.timelineEvents.add(event);
        }
        animation.timelineEvents.sort((left, right) -> Float.compare(left.timestamp, right.timestamp));
    }

    private static void parseSoundEffects(JsonObject animObj, RawYsmModel.RawAnimation animation) {
        if (!hasObject(animObj, "sound_effects")) {
            return;
        }
        for (Map.Entry<String, JsonElement> entry : animObj.getAsJsonObject("sound_effects")
            .entrySet()) {
            float timestamp = parseTimestamp(entry.getKey());
            if (timestamp < 0f || !entry.getValue()
                .isJsonObject()) {
                continue;
            }
            RawYsmModel.RawSoundEffect effect = new RawYsmModel.RawSoundEffect();
            effect.timestamp = timestamp;
            effect.effectName = getStr(
                entry.getValue()
                    .getAsJsonObject(),
                "effect",
                "");
            animation.soundEffects.add(effect);
        }
    }

    /** Keyframe/timeline 的时间键，非法键返回 -1 以便调用方跳过。 */
    private static float parseTimestamp(String key) {
        try {
            return Float.parseFloat(key);
        } catch (NumberFormatException e) {
            return -1f;
        }
    }

    private static Object[] molangArray(JsonElement elem) {
        Object[] values = new Object[] { 0f, 0f, 0f };
        if (elem == null || elem.isJsonNull()) {
            return values;
        }
        if (elem.isJsonArray()) {
            JsonArray array = elem.getAsJsonArray();
            for (int i = 0; i < Math.min(3, array.size()); i++) {
                JsonElement value = array.get(i);
                if (value.isJsonPrimitive() && value.getAsJsonPrimitive()
                    .isNumber()) {
                    values[i] = value.getAsFloat();
                } else {
                    values[i] = value.getAsString();
                }
            }
        } else {
            Object scalar = elem.isJsonPrimitive() && elem.getAsJsonPrimitive()
                .isNumber() ? elem.getAsFloat() : elem.getAsString();
            values[0] = scalar;
            values[1] = scalar;
            values[2] = scalar;
        }
        return values;
    }

    /**
     * ysm.json 的 {@code loop} 取值到内部 loopMode 的映射：1 = LOOP、3 = HOLD_ON_LAST_FRAME、
     * 0 = PLAY_ONCE。M-17 只修 {@code hold_on_last_frame} 的编号（dev 基线错写成 2）；
     * {@code loop} 缺失时的默认值仍按 M-20 保持 dev 的 0（参考实现为 2，属非目标）。
     */
    private static int parseLoopMode(JsonElement loop) {
        if (loop == null || loop.isJsonNull()) {
            return 0;
        }
        if (loop.isJsonPrimitive() && loop.getAsJsonPrimitive()
            .isBoolean()) {
            return loop.getAsBoolean() ? 1 : 0;
        }
        if (loop.isJsonPrimitive()) {
            String value = loop.getAsString();
            if ("true".equals(value) || "loop".equals(value)) {
                return 1;
            }
            if ("hold_on_last_frame".equals(value)) {
                return 3;
            }
        }
        return 0;
    }

    private void parseAnimationControllers(byte[] data, Map<String, RawYsmModel.RawAnimationController> targetMap) {
        JsonObject root = parseObject(data, "animation_controller");
        if (!hasObject(root, "animation_controllers")) {
            return;
        }
        JsonObject controllers = root.getAsJsonObject("animation_controllers");
        for (Map.Entry<String, JsonElement> entry : controllers.entrySet()) {
            if (!entry.getValue()
                .isJsonObject()) {
                continue;
            }
            JsonObject controllerObj = entry.getValue()
                .getAsJsonObject();
            RawYsmModel.RawAnimationController controller = new RawYsmModel.RawAnimationController();
            controller.animationName = entry.getKey();
            controller.initialState = getStr(controllerObj, "initial_state", "");
            if (hasObject(controllerObj, "states")) {
                JsonObject states = controllerObj.getAsJsonObject("states");
                for (Map.Entry<String, JsonElement> stateEntry : states.entrySet()) {
                    if (!stateEntry.getValue()
                        .isJsonObject()) {
                        continue;
                    }
                    controller.states.add(
                        parseControllerState(
                            stateEntry.getKey(),
                            stateEntry.getValue()
                                .getAsJsonObject()));
                }
            }
            targetMap.put(controller.animationName, controller);
        }
    }

    private RawYsmModel.RawControllerState parseControllerState(String name, JsonObject stateObj) {
        RawYsmModel.RawControllerState state = new RawYsmModel.RawControllerState();
        state.name = name;
        if (hasArray(stateObj, "animations")) {
            for (JsonElement elem : stateObj.getAsJsonArray("animations")) {
                if (elem.isJsonPrimitive()) {
                    state.animations.put(elem.getAsString(), "");
                } else if (elem.isJsonObject()) {
                    copyStringMap(elem.getAsJsonObject(), state.animations);
                }
            }
        }
        if (hasArray(stateObj, "transitions")) {
            for (JsonElement elem : stateObj.getAsJsonArray("transitions")) {
                if (elem.isJsonObject()) {
                    copyStringMap(elem.getAsJsonObject(), state.transitions);
                }
            }
        }
        if (hasArray(stateObj, "on_entry")) {
            addStringArray(stateObj.getAsJsonArray("on_entry"), state.onEntry);
        }
        if (hasArray(stateObj, "on_exit")) {
            addStringArray(stateObj.getAsJsonArray("on_exit"), state.onExit);
        }
        if (hasArray(stateObj, "sound_effects")) {
            for (JsonElement elem : stateObj.getAsJsonArray("sound_effects")) {
                if (elem.isJsonObject()) {
                    state.soundEffects.add(getStr(elem.getAsJsonObject(), "effect", ""));
                } else if (!elem.isJsonNull()) {
                    state.soundEffects.add(elem.getAsString());
                }
            }
        }
        if (stateObj.has("blend_transition")) {
            JsonElement blend = stateObj.get("blend_transition");
            if (blend.isJsonPrimitive() && blend.getAsJsonPrimitive()
                .isNumber()) {
                state.blendTransitionValue = blend.getAsFloat();
            } else if (blend.isJsonObject()) {
                for (Map.Entry<String, JsonElement> entry : blend.getAsJsonObject()
                    .entrySet()) {
                    state.blendTransitions.put(
                        Float.parseFloat(entry.getKey()),
                        entry.getValue()
                            .getAsFloat());
                }
            }
        }
        state.blendViaShortestPath = getBool(stateObj, "blend_via_shortest_path", false);
        return state;
    }

    private void parseGlobalResources() throws IOException {
        try (Stream<Path> stream = Files.walk(this.rootPath)) {
            for (Path path : iterable(stream)) {
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                String relative = normalizeResourcePath(
                    this.rootPath.relativize(path)
                        .toString());
                // Upstream collects each kind from its declared root only (RawModelSource.collectFiles is given that
                // root and is recursive), so a file outside every root is not part of the model's resources. The entry
                // name is the path under the root without its extension (RawModelSource.collectFileNames:98-100), which
                // is the basename for a flat sounds/functions/lang directory.
                String sound = resourceUnderRoot(relative, this.soundPath);
                if (sound != null) {
                    byte[] data = readResource(relative);
                    if (data != null) {
                        this.model.soundFiles
                            .put(stripExtension(sound), new RawYsmModel.RawDataFile(sha256Hex(data), data));
                    }
                    continue;
                }
                String function = resourceUnderRoot(relative, this.functionPath);
                if (function != null && function.endsWith(".molang")) {
                    byte[] data = readResource(relative);
                    if (data != null) {
                        this.model.functionFiles
                            .put(stripExtension(function), new RawYsmModel.RawDataFile(sha256Hex(data), data));
                    }
                    continue;
                }
                String language = resourceUnderRoot(relative, this.languagePath);
                if (language != null && language.endsWith(".json")) {
                    byte[] data = readResource(relative);
                    if (data != null) {
                        this.model.languageFiles.put(stripExtension(language), parseLanguageFile(data));
                    }
                }
            }
        }
    }

    /**
     * {@code relative} as a path under {@code root}, or {@code null} when it is not inside that root. Both arguments
     * are
     * {@code /}-separated and already normalised. {@code root} itself is never a file, so the result is always
     * non-empty
     * for a hit.
     */
    private static String resourceUnderRoot(String relative, String root) {
        if (root.isEmpty()) {
            return relative;
        }
        if (relative.equals(root)) {
            return null;
        }
        String prefix = root + "/";
        return relative.startsWith(prefix) ? relative.substring(prefix.length()) : null;
    }

    /** {@code name} without its last extension, matching {@code RawModelSource.removeExtension:128-131}. */
    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(0, dot) : name;
    }

    private RawYsmModel.RawLanguageFile parseLanguageFile(byte[] data) {
        Map<String, String> values = new LinkedHashMap<>();
        JsonObject root = parseObject(data, "lang");
        copyStringMap(root, values);
        return new RawYsmModel.RawLanguageFile(sha256Hex(data), values);
    }

    private void parseLegacyFormat() throws IOException {
        byte[] mainData = readResource(MAIN_JSON);
        byte[] armData = readResource(ARM_JSON);
        if (mainData == null) {
            throw new IOException("Legacy model missing main.json");
        }
        if (armData == null) {
            throw new IOException("Legacy model missing arm.json");
        }
        this.model.mainEntity.mainModel = parseGeometry(mainData, 1, MAIN_JSON);
        this.model.mainEntity.armModel = parseGeometry(armData, 2, ARM_JSON);

        byte[] arrowModel = readResource(LegacyArrow.MODEL_FILE);
        byte[] arrowTexture = readResource(LegacyArrow.TEXTURE_FILE);
        if (LegacyArrow.validatePair(arrowModel, arrowTexture)) {
            RawYsmModel.RawSubEntity arrow = new RawYsmModel.RawSubEntity();
            arrow.identifier = "arrow";
            arrow.matchIds = new String[] { "arrow" };
            arrow.model = parseGeometry(arrowModel, 0, LegacyArrow.MODEL_FILE);
            RawYsmModel.RawTexture texture = parseTexture(LegacyArrow.TEXTURE_FILE, arrowTexture);
            arrow.textures.put(texture.name, texture);
            byte[] arrowAnimation = readResource(LegacyArrow.ANIMATION_FILE);
            if (arrowAnimation != null) {
                RawYsmModel.RawAnimationFile animation = parseAnimations(arrowAnimation);
                animation.sourceJson = arrowAnimation;
                animation.fileHash = sha256Hex(arrowAnimation);
                arrow.animationFiles.put("arrow", animation);
            }
            this.model.projectiles.put("arrow", arrow);
        }

        // The flat model's manifest: upstream's LegacyManifestBuilder reads info.json (name/tips/license/author names,
        // the extra_animation_names wheel slots and free) when there is no ysm.json, and it is the only metadata source
        // on that path (format/parser/LegacyManifestBuilder.java:18,72-93). Filling it here keeps a RawYsmModel built
        // from a legacy directory equivalent to one built from a modern pack; the flat legacy *payload* path
        // (FolderFormat) folds the same file into the geometry's ysm_extra_info, see LegacyInfo's javadoc.
        byte[] infoData = readResource(LegacyInfo.FILE_NAME);
        if (infoData != null) {
            LegacyInfo.applyToRawModel(this.model, LegacyInfo.parse(infoData));
        }

        boolean hasTexture = false;
        try (Stream<Path> stream = Files.list(this.rootPath)) {
            for (Path path : iterable(stream)) {
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                String fileName = path.getFileName()
                    .toString();
                if (fileName.endsWith(".png")) {
                    if (ServerModelManager.ARROW_TEXTURE_FILE_NAME.equals(fileName)) {
                        // A flat model's arrow.png is the arrow sub-entity's texture, never one of the player's skins
                        // (upstream's legacy manifest, format/parser/LegacyManifestBuilder.java:49-66). Same rule as
                        // FolderFormat/YsmFormat, kept here so every reader of the flat layout agrees.
                        continue;
                    }
                    byte[] textureData = readResource(fileName);
                    RawYsmModel.RawTexture texture = parseTexture(fileName, textureData);
                    this.model.mainEntity.textures.put(texture.name, texture);
                    hasTexture = true;
                }
            }
        }
        if (!hasTexture) {
            throw new IOException("Legacy model requires at least one PNG texture");
        }

        readLegacyAnimation(MAIN_ANIMATION_JSON, "main");
        readLegacyAnimation(ARM_ANIMATION_JSON, "arm");
        readLegacyAnimation(EXTRA_ANIMATION_JSON, "extra");
        if (!this.model.mainEntity.textures.isEmpty()) {
            this.model.properties.defaultTexture = this.model.mainEntity.textures.keySet()
                .iterator()
                .next();
        }
    }

    private void readLegacyAnimation(String fileName, String key) throws IOException {
        byte[] data = readResource(fileName);
        if (data == null) {
            return;
        }
        RawYsmModel.RawAnimationFile animationFile = parseAnimations(data);
        animationFile.sourceJson = data;
        animationFile.fileHash = sha256Hex(data);
        animationFile.animType = getAnimTypeFromKey(key);
        this.model.mainEntity.animationFiles.put(key, animationFile);
    }

    private void validateMainPlayerModel() throws IOException {
        if (this.model.mainEntity.mainModel == null) {
            throw new IOException("OpenYSM model missing player main model");
        }
        if (this.model.mainEntity.armModel == null) {
            throw new IOException("OpenYSM model missing player arm model");
        }
        boolean hasPng = false;
        for (RawYsmModel.RawTexture texture : this.model.mainEntity.textures.values()) {
            if (texture.imageFormat == 2 && texture.data != null) {
                hasPng = true;
                break;
            }
        }
        if (!hasPng) {
            throw new IOException("OpenYSM model requires at least one PNG player texture");
        }
    }

    private RawYsmModel.RawImage parseImage(String name, byte[] data) throws IOException {
        // Normalise to PNG here, where every image of an OpenYSM model is read, so both sync channels and the
        // server cache only ever carry PNG (upstream does the same when it maps a model for the client).
        ModelImageConverter.Result converted = ModelImageConverter.toPng(data, name);
        RawYsmModel.RawImage image = new RawYsmModel.RawImage();
        image.name = name;
        image.data = converted.data;
        image.width = converted.width;
        image.height = converted.height;
        image.format = converted.format;
        image.unknownFlag = 1;
        image.isPng = converted.isPng();
        return image;
    }

    public static int detectFormat(byte[] data) {
        if (data == null || data.length < 2) {
            return 0;
        }
        if (data.length >= 2 && data[0] == 0x42 && data[1] == 0x4D) {
            return 1;
        }
        if (data.length >= 8 && (data[0] & 0xFF) == 0x89 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47) {
            return 2;
        }
        if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8) {
            return 3;
        }
        if (data.length >= 12 && data[0] == 'R'
            && data[1] == 'I'
            && data[2] == 'F'
            && data[3] == 'F'
            && data[8] == 'W'
            && data[9] == 'E'
            && data[10] == 'B'
            && data[11] == 'P') {
            return 4;
        }
        if (data.length >= 12 && data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p') {
            return 5;
        }
        return 0;
    }

    public static int getAnimTypeFromKey(String key) {
        if ("main".equals(key)) {
            return 1;
        }
        if ("arm".equals(key)) {
            return 2;
        }
        if ("extra".equals(key)) {
            return 3;
        }
        if ("tac".equals(key)) {
            return 4;
        }
        if ("arrow".equals(key)) {
            return 5;
        }
        if ("carryon".equals(key)) {
            return 6;
        }
        if ("parcool".equals(key)) {
            return 7;
        }
        // Native conversion/projector.cc:486-515 names the SWEM domain as type 8.
        if ("swem".equals(key)) {
            return 8;
        }
        if ("slashblade".equals(key)) {
            return 9;
        }
        if ("tlm".equals(key)) {
            return 10;
        }
        if ("fp_arm".equals(key)) {
            return 11;
        }
        if ("immersive_melodies".equals(key)) {
            return 12;
        }
        if ("irons_spell_books".equals(key) || "iss".equals(key)) {
            return 13;
        }
        return 0;
    }

    public static String getAnimKeyFromType(int type) {
        switch (type) {
            case 1:
                return "main";
            case 2:
                return "arm";
            case 3:
                return "extra";
            case 4:
                return "tac";
            case 5:
                return "arrow";
            case 6:
                return "carryon";
            case 7:
                return "parcool";
            case 8:
                return "swem";
            case 9:
                return "slashblade";
            case 10:
                return "tlm";
            case 11:
                return "fp_arm";
            case 12:
                return "immersive_melodies";
            case 13:
                return "irons_spell_books";
            default:
                return "unknown_" + type;
        }
    }

    public static boolean isModelFolder(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return false;
        }
        if (Files.isRegularFile(dir.resolve(YSM_JSON))) {
            return true;
        }
        return Files.isRegularFile(dir.resolve(MAIN_JSON)) && Files.isRegularFile(dir.resolve(ARM_JSON));
    }

    private static JsonObject findGeometryDescription(JsonObject root) {
        JsonObject geometry = findFirstGeometry(root);
        if (geometry != null && hasObject(geometry, "description")) {
            return geometry.getAsJsonObject("description");
        }
        return null;
    }

    private static JsonArray findGeometryBones(JsonObject root) {
        JsonObject geometry = findFirstGeometry(root);
        if (geometry != null && hasArray(geometry, "bones")) {
            return geometry.getAsJsonArray("bones");
        }
        return null;
    }

    private static JsonObject findFirstGeometry(JsonObject root) {
        if (hasArray(root, "minecraft:geometry")) {
            JsonArray geometries = root.getAsJsonArray("minecraft:geometry");
            for (JsonElement elem : geometries) {
                if (elem.isJsonObject()) {
                    return elem.getAsJsonObject();
                }
            }
        }
        return root;
    }

    private static JsonObject parseObject(byte[] data, String sourceName) {
        JsonElement element = new JsonParser().parse(new String(data, StandardCharsets.UTF_8));
        if (!element.isJsonObject()) {
            throw new IllegalArgumentException("Expected JSON object in " + sourceName);
        }
        return element.getAsJsonObject();
    }

    /*
     * Structure gate for geometry files. `Converter.fromJsonString` used to bind the whole Jackson POJO graph only to
     * have its result thrown away; the equivalent acceptance rules are mirrored here over the tree parseGeometry
     * already needs. Missing fields stay legal because the POJOs declare no required properties, and a JSON null is
     * legal wherever the POJO field is a wrapper/array/object - matching the old bind rather than inventing a stricter
     * schema. Unknown fields were ignored by the old mapper too (FAIL_ON_UNKNOWN_PROPERTIES=false), so they are not
     * inspected. Keep the field groups in sync with the POJOs they mirror.
     * <p>
     * Known narrow difference: Gson's tree keeps the last duplicate key, while the old stream bind validated the
     * first value before overwriting it. A duplicate key whose first value has the wrong type is therefore accepted
     * here instead of rejected; valid JSON and the full shipped/real corpus are unaffected. Upload validation still
     * runs the complete Jackson bind in {@code ModelFileValidator}.
     */

    private static final String[] BONE_STRING_FIELDS = { "name", "parent" };
    private static final String[] BONE_NUMBER_FIELDS = { "inflate" };
    private static final String[] BONE_BOOLEAN_FIELDS = { "debug", "mirror", "neverRender", "reset" };
    private static final String[] BONE_DOUBLE_ARRAY_FIELDS = { "bind_pose_rotation", "pivot", "rotation" };
    private static final String[] CUBE_DOUBLE_ARRAY_FIELDS = { "origin", "pivot", "rotation", "size" };
    private static final String[] FACE_UV_DOUBLE_ARRAY_FIELDS = { "uv", "uv_size" };
    private static final String[] UV_FACE_NAMES = { "down", "east", "north", "south", "up", "west" };
    private static final String[] MODEL_PROPERTY_STRING_FIELDS = { "identifier", "ysm_default_texture", "ysm_model_id",
        "ysm_origin_release" };
    private static final String[] MODEL_PROPERTY_NUMBER_FIELDS = { "texture_height", "texture_width",
        "visible_bounds_height", "visible_bounds_width", "ysm_height_scale", "ysm_width_scale" };
    private static final String[] MODEL_PROPERTY_BOOLEAN_FIELDS = { "animationArmsDown", "animationArmsOutFront",
        "animationDontShowArmor", "animationInvertedCrouch", "animationNoHeadBob", "animationSingleArmAnimation",
        "animationSingleLegAnimation", "animationStationaryLegs", "animationStatueOfLibertyArms",
        "animationUpsideDown", "preserve_model_pose", "ysm_all_cutout", "ysm_render_layers_first" };
    private static final String[] MODEL_PROPERTY_DOUBLE_ARRAY_FIELDS = { "visible_bounds_offset" };
    private static final String[] EXTRA_INFO_STRING_FIELDS = { "license", "name", "tips" };
    private static final String[] EXTRA_INFO_STRING_ARRAY_FIELDS = { "authors", "extra_animation_names" };
    private static final String[] TEXTURE_MESH_STRING_FIELDS = { "texture" };
    private static final String[] TEXTURE_MESH_DOUBLE_ARRAY_FIELDS = { "local_pivot", "position", "rotation", "scale" };
    private static final String[] LOCATOR_CLASS_DOUBLE_ARRAY_FIELDS = { "offset", "rotation" };
    private static final String[] POLY_MESH_DOUBLE_ARRAY_FIELDS = { "normals", "positions", "uvs" };

    private interface GeometryObjectValidator {

        void validate(JsonObject object, String sourceName, String path) throws IOException;
    }

    private static void validateGeometryDocument(JsonObject root, String sourceName) throws IOException {
        // FolderFormat.isGeometryObject() stays the cheap scan gate for flat folders (root object + the key present).
        // This parse-time gate mirrors the old POJO bind instead, which accepted a missing key (a flat-root geometry
        // and an empty object both bind without error), so tightening it here would also change the flat-root fallback
        // in findFirstGeometry(). Keep the two roles separate unless FolderFormat's behavior is being revisited.
        validateOptionalFormatVersion(root, sourceName);
        validateObjectArray(
            root,
            "minecraft:geometry",
            sourceName,
            "minecraft:geometry",
            YSMFolderDeserializer::validateGeometryObject);
    }

    /**
     * {@code format_version} was the one field the old bind validated before the tree parser ever looked at a bone.
     * Reusing {@link FormatVersion#forValue} keeps the accepted strings identical instead of forking a second list.
     */
    private static void validateOptionalFormatVersion(JsonObject root, String sourceName) throws IOException {
        JsonElement version = root.get("format_version");
        if (version == null || version.isJsonNull()) {
            return;
        }
        if (!version.isJsonPrimitive() || !version.getAsJsonPrimitive()
            .isString()) {
            throw invalidGeometry(sourceName, "format_version", "must be a string");
        }
        String value = version.getAsString();
        try {
            FormatVersion.forValue(value);
        } catch (IOException unsupported) {
            throw invalidGeometry(sourceName, "format_version", "has an unsupported value: " + value);
        }
    }

    private static void validateGeometryObject(JsonObject geometry, String sourceName, String path) throws IOException {
        validateOptionalString(geometry, "cape", sourceName, path);
        validateOptionalObject(
            geometry,
            "description",
            sourceName,
            path,
            YSMFolderDeserializer::validateModelProperties);
        validateObjectArray(geometry, "bones", sourceName, path + ".bones", YSMFolderDeserializer::validateBone);
    }

    private static void validateBone(JsonObject bone, String sourceName, String path) throws IOException {
        validateOptionalStringFields(bone, BONE_STRING_FIELDS, sourceName, path);
        validateOptionalNumberFields(bone, BONE_NUMBER_FIELDS, sourceName, path);
        validateOptionalBooleanFields(bone, BONE_BOOLEAN_FIELDS, sourceName, path);
        validateOptionalDoubleArrayFields(bone, BONE_DOUBLE_ARRAY_FIELDS, sourceName, path);
        validateOptionalInteger(bone, "render_group_id", sourceName, path, Long.MIN_VALUE, Long.MAX_VALUE);
        validateObjectArray(bone, "cubes", sourceName, path + ".cubes", YSMFolderDeserializer::validateCube);
        validateObjectArray(
            bone,
            "texture_meshes",
            sourceName,
            path + ".texture_meshes",
            YSMFolderDeserializer::validateTextureMesh);
        validateOptionalObject(bone, "poly_mesh", sourceName, path, YSMFolderDeserializer::validatePolyMesh);
        validateOptionalObject(bone, "__ysm_neg_mesh", sourceName, path, YSMFolderDeserializer::validatePolyMesh);
        validateLocators(bone, sourceName, path);
    }

    private static void validateCube(JsonObject cube, String sourceName, String path) throws IOException {
        validateOptionalNumber(cube, "inflate", sourceName, path);
        validateOptionalBoolean(cube, "mirror", sourceName, path);
        validateOptionalDoubleArrayFields(cube, CUBE_DOUBLE_ARRAY_FIELDS, sourceName, path);
        JsonElement uv = cube.get("uv");
        if (uv == null || uv.isJsonNull()) {
            return;
        }
        if (uv.isJsonArray()) {
            validateDoubleArray(uv, sourceName, path + ".uv");
        } else if (uv.isJsonObject()) {
            validateUvFaces(uv.getAsJsonObject(), sourceName, path + ".uv");
        } else {
            throw invalidGeometry(sourceName, path + ".uv", "must be an array or object");
        }
    }

    private static void validateUvFaces(JsonObject faces, String sourceName, String path) throws IOException {
        for (String face : UV_FACE_NAMES) {
            validateOptionalObject(faces, face, sourceName, path, YSMFolderDeserializer::validateFaceUv);
        }
    }

    private static void validateFaceUv(JsonObject face, String sourceName, String path) throws IOException {
        validateOptionalString(face, "material_instance", sourceName, path);
        validateOptionalDoubleArrayFields(face, FACE_UV_DOUBLE_ARRAY_FIELDS, sourceName, path);
        validateOptionalInteger(face, "uv_rotation", sourceName, path, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    private static void validateModelProperties(JsonObject properties, String sourceName, String path)
        throws IOException {
        validateOptionalInteger(
            properties,
            "ysm_origin_version",
            sourceName,
            path,
            Integer.MIN_VALUE,
            Integer.MAX_VALUE);
        validateOptionalStringFields(properties, MODEL_PROPERTY_STRING_FIELDS, sourceName, path);
        validateOptionalNumberFields(properties, MODEL_PROPERTY_NUMBER_FIELDS, sourceName, path);
        validateOptionalBooleanFields(properties, MODEL_PROPERTY_BOOLEAN_FIELDS, sourceName, path);
        validateOptionalDoubleArrayFields(properties, MODEL_PROPERTY_DOUBLE_ARRAY_FIELDS, sourceName, path);
        validateOptionalObject(
            properties,
            "ysm_extra_info",
            sourceName,
            path,
            YSMFolderDeserializer::validateExtraInfo);
    }

    private static void validateExtraInfo(JsonObject extra, String sourceName, String path) throws IOException {
        validateOptionalStringFields(extra, EXTRA_INFO_STRING_FIELDS, sourceName, path);
        for (String key : EXTRA_INFO_STRING_ARRAY_FIELDS) {
            validateOptionalStringArray(extra, key, sourceName, path);
        }
    }

    /**
     * {@code locators} is a map of union values: an array of numbers or a locator object. A JSON null map value was
     * accepted by the old bind without invoking the union creator, so it stays accepted here.
     */
    private static void validateLocators(JsonObject bone, String sourceName, String path) throws IOException {
        JsonElement locators = bone.get("locators");
        if (locators == null || locators.isJsonNull()) {
            return;
        }
        if (!locators.isJsonObject()) {
            throw invalidGeometry(sourceName, path + ".locators", "must be an object");
        }
        for (Map.Entry<String, JsonElement> entry : locators.getAsJsonObject()
            .entrySet()) {
            JsonElement value = entry.getValue();
            if (value.isJsonNull()) {
                continue;
            }
            String valuePath = path + ".locators." + entry.getKey();
            if (value.isJsonArray()) {
                validateDoubleArray(value, sourceName, valuePath);
            } else if (value.isJsonObject()) {
                validateLocatorClass(value.getAsJsonObject(), sourceName, valuePath);
            } else {
                throw invalidGeometry(sourceName, valuePath, "must be an array or object");
            }
        }
    }

    private static void validateLocatorClass(JsonObject locator, String sourceName, String path) throws IOException {
        validateOptionalBoolean(locator, "ignore_inherited_scale", sourceName, path);
        validateOptionalDoubleArrayFields(locator, LOCATOR_CLASS_DOUBLE_ARRAY_FIELDS, sourceName, path);
    }

    private static void validatePolyMesh(JsonObject mesh, String sourceName, String path) throws IOException {
        validateOptionalBoolean(mesh, "normalized_uvs", sourceName, path);
        validateOptionalDoubleArrayFields(mesh, POLY_MESH_DOUBLE_ARRAY_FIELDS, sourceName, path);
        JsonElement polys = mesh.get("polys");
        if (polys == null || polys.isJsonNull()) {
            return;
        }
        if (polys.isJsonPrimitive()) {
            // PolysUnion swallows an unknown enum string and leaves the field null, so any string is accepted.
            if (polys.getAsJsonPrimitive()
                .isString()) {
                return;
            }
            throw invalidGeometry(sourceName, path + ".polys", "must be a string or array");
        }
        if (!polys.isJsonArray()) {
            throw invalidGeometry(sourceName, path + ".polys", "must be a string or array");
        }
        validateNestedDoubleArray(polys, 3, sourceName, path + ".polys");
    }

    private static void validateTextureMesh(JsonObject mesh, String sourceName, String path) throws IOException {
        validateOptionalStringFields(mesh, TEXTURE_MESH_STRING_FIELDS, sourceName, path);
        validateOptionalDoubleArrayFields(mesh, TEXTURE_MESH_DOUBLE_ARRAY_FIELDS, sourceName, path);
    }

    private static void validateObjectArray(JsonObject parent, String key, String sourceName, String path,
        GeometryObjectValidator validator) throws IOException {
        JsonElement element = parent.get(key);
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (!element.isJsonArray()) {
            throw invalidGeometry(sourceName, path, "must be an array");
        }
        JsonArray array = element.getAsJsonArray();
        for (int i = 0; i < array.size(); i++) {
            JsonElement item = array.get(i);
            if (item.isJsonNull()) {
                // An object-array element may be null without failing the old bind; the tree parser skips it.
                continue;
            }
            if (!item.isJsonObject()) {
                throw invalidGeometry(sourceName, path + "[" + i + "]", "must be an object");
            }
            validator.validate(item.getAsJsonObject(), sourceName, path + "[" + i + "]");
        }
    }

    private static void validateOptionalObject(JsonObject parent, String key, String sourceName, String path,
        GeometryObjectValidator validator) throws IOException {
        JsonElement element = parent.get(key);
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (!element.isJsonObject()) {
            throw invalidGeometry(sourceName, path + "." + key, "must be an object");
        }
        validator.validate(element.getAsJsonObject(), sourceName, path + "." + key);
    }

    private static void validateOptionalStringFields(JsonObject parent, String[] keys, String sourceName, String path)
        throws IOException {
        for (String key : keys) {
            validateOptionalString(parent, key, sourceName, path);
        }
    }

    private static void validateOptionalNumberFields(JsonObject parent, String[] keys, String sourceName, String path)
        throws IOException {
        for (String key : keys) {
            validateOptionalNumber(parent, key, sourceName, path);
        }
    }

    private static void validateOptionalBooleanFields(JsonObject parent, String[] keys, String sourceName, String path)
        throws IOException {
        for (String key : keys) {
            validateOptionalBoolean(parent, key, sourceName, path);
        }
    }

    private static void validateOptionalDoubleArrayFields(JsonObject parent, String[] keys, String sourceName,
        String path) throws IOException {
        for (String key : keys) {
            validateOptionalDoubleArray(parent, key, sourceName, path);
        }
    }

    private static void validateOptionalString(JsonObject parent, String key, String sourceName, String path)
        throws IOException {
        JsonElement element = parent.get(key);
        if (element == null || element.isJsonNull()) {
            return;
        }
        // Jackson's StringDeserializer coerces numbers/booleans through getText(), so `"name": 1` was accepted too.
        if (!element.isJsonPrimitive()) {
            throw invalidGeometry(sourceName, path + "." + key, "must be a string");
        }
    }

    private static void validateOptionalNumber(JsonObject parent, String key, String sourceName, String path)
        throws IOException {
        JsonElement element = parent.get(key);
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (!isJsonDouble(element)) {
            throw invalidGeometry(sourceName, path + "." + key, "must be a number");
        }
    }

    private static void validateOptionalBoolean(JsonObject parent, String key, String sourceName, String path)
        throws IOException {
        JsonElement element = parent.get(key);
        if (element == null || element.isJsonNull()) {
            return;
        }
        try {
            // Validation-only use of Jackson's BooleanDeserializer: it decides the accepted token range. The value
            // it returns is deliberately not used by the bake (see parseGeometry and getBool).
            getJacksonBool(parent, key, false);
        } catch (IllegalArgumentException rejected) {
            throw invalidGeometry(sourceName, path + "." + key, "must be a boolean");
        }
    }

    private static void validateOptionalInteger(JsonObject parent, String key, String sourceName, String path,
        long minimum, long maximum) throws IOException {
        JsonElement element = parent.get(key);
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (!isJsonInteger(element, minimum, maximum)) {
            throw invalidGeometry(sourceName, path + "." + key, "must be an integer");
        }
    }

    private static void validateOptionalDoubleArray(JsonObject parent, String key, String sourceName, String path)
        throws IOException {
        JsonElement element = parent.get(key);
        if (element == null || element.isJsonNull()) {
            return;
        }
        validateDoubleArray(element, sourceName, path + "." + key);
    }

    private static void validateDoubleArray(JsonElement element, String sourceName, String path) throws IOException {
        if (!element.isJsonArray()) {
            throw invalidGeometry(sourceName, path, "must be an array of numbers");
        }
        JsonArray array = element.getAsJsonArray();
        for (int i = 0; i < array.size(); i++) {
            JsonElement item = array.get(i);
            if (item.isJsonNull()) {
                // Primitive array elements: the old bind coerces a null element to 0.
                continue;
            }
            if (!isJsonDouble(item)) {
                throw invalidGeometry(sourceName, path + "[" + i + "]", "must be a number");
            }
        }
    }

    private static void validateOptionalStringArray(JsonObject parent, String key, String sourceName, String path)
        throws IOException {
        JsonElement element = parent.get(key);
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (!element.isJsonArray()) {
            throw invalidGeometry(sourceName, path + "." + key, "must be an array of strings");
        }
        JsonArray array = element.getAsJsonArray();
        for (int i = 0; i < array.size(); i++) {
            JsonElement item = array.get(i);
            if (item.isJsonNull()) {
                continue;
            }
            if (!item.isJsonPrimitive()) {
                throw invalidGeometry(sourceName, path + "." + key + "[" + i + "]", "must be a string");
            }
        }
    }

    private static void validateNestedDoubleArray(JsonElement element, int depth, String sourceName, String path)
        throws IOException {
        if (depth == 0) {
            if (!isJsonDouble(element)) {
                throw invalidGeometry(sourceName, path, "must be a number");
            }
            return;
        }
        if (!element.isJsonArray()) {
            throw invalidGeometry(sourceName, path, "must be a nested array");
        }
        JsonArray array = element.getAsJsonArray();
        for (int i = 0; i < array.size(); i++) {
            JsonElement item = array.get(i);
            if (item.isJsonNull()) {
                continue;
            }
            validateNestedDoubleArray(item, depth - 1, sourceName, path + "[" + i + "]");
        }
    }

    private static boolean isJsonDouble(JsonElement element) {
        if (!element.isJsonPrimitive()) {
            return false;
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (primitive.isNumber()) {
            return true;
        }
        if (!primitive.isString()) {
            return false;
        }
        String text = primitive.getAsString();
        if (text.isEmpty()) {
            // Jackson reads an empty String property as 0.
            return true;
        }
        try {
            Double.parseDouble(text);
            return true;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static boolean isJsonInteger(JsonElement element, long minimum, long maximum) {
        if (!element.isJsonPrimitive()) {
            return false;
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        String text;
        if (primitive.isNumber()) {
            text = primitive.getAsString();
        } else if (primitive.isString()) {
            text = primitive.getAsString()
                .trim();
            // A String property had to be integral ("2"), while a number token could be fractional and truncated.
            if (!text.isEmpty() && !isIntegerText(text)) {
                return false;
            }
        } else {
            return false;
        }
        if (text.isEmpty()) {
            return true;
        }
        try {
            BigDecimal value = new BigDecimal(text);
            return value.compareTo(BigDecimal.valueOf(minimum)) >= 0
                && value.compareTo(BigDecimal.valueOf(maximum)) <= 0;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static boolean isIntegerText(String text) {
        if (text.isEmpty()) {
            return false;
        }
        int start = text.charAt(0) == '-' ? 1 : 0;
        if (start == text.length()) {
            return false;
        }
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static IOException invalidGeometry(String sourceName, String path, String problem) {
        return new IOException("Invalid geometry JSON " + sourceName + ": " + path + " " + problem);
    }

    private static String[] readStringArray(JsonElement elem) {
        if (elem.isJsonArray()) {
            JsonArray array = elem.getAsJsonArray();
            String[] values = new String[array.size()];
            for (int i = 0; i < array.size(); i++) {
                values[i] = array.get(i)
                    .getAsString();
            }
            return values;
        }
        return new String[] { elem.getAsString() };
    }

    private static Iterable<JsonElement> asIterable(JsonElement elem) {
        if (elem == null || elem.isJsonNull()) {
            return Collections.emptyList();
        }
        if (elem.isJsonArray()) {
            return elem.getAsJsonArray();
        }
        return Collections.singletonList(elem);
    }

    private static <T> Iterable<T> iterable(final Stream<T> stream) {
        return stream::iterator;
    }

    private static void copyStringMap(JsonObject source, Map<String, String> target) {
        for (Map.Entry<String, JsonElement> entry : source.entrySet()) {
            if (!entry.getValue()
                .isJsonNull()) {
                target.put(
                    entry.getKey(),
                    entry.getValue()
                        .getAsString());
            }
        }
    }

    private static void addStringArray(JsonArray array, List<String> target) {
        for (JsonElement elem : array) {
            if (!elem.isJsonNull()) {
                target.add(elem.getAsString());
            }
        }
    }

    private static float[] getFloatArray(JsonObject obj, String key, int size) {
        float[] values = new float[size];
        if (hasArray(obj, key)) {
            JsonArray array = obj.getAsJsonArray(key);
            for (int i = 0; i < Math.min(size, array.size()); i++) {
                values[i] = array.get(i)
                    .getAsFloat();
            }
        }
        return values;
    }

    private static String extractFileName(String fullPath) {
        String fileName = extractFileNameWithExtension(fullPath);
        int dot = fileName.lastIndexOf('.');
        return dot >= 0 ? fileName.substring(0, dot) : fileName;
    }

    private static String extractFileNameWithExtension(String fullPath) {
        String name = normalizeResourcePath(fullPath);
        int slash = name.lastIndexOf('/');
        return slash >= 0 ? name.substring(slash + 1) : name;
    }

    private static boolean hasObject(JsonObject obj, String key) {
        return obj.has(key) && obj.get(key)
            .isJsonObject();
    }

    private static boolean hasArray(JsonObject obj, String key) {
        return obj.has(key) && obj.get(key)
            .isJsonArray();
    }

    private static String getStr(JsonObject obj, String key, String def) {
        return obj.has(key) && !obj.get(key)
            .isJsonNull() ? obj.get(key)
                .getAsString() : def;
    }

    /**
     * A "number or MoLang expression" field as text, or {@code null} when it is absent, null or not a primitive.
     * <p>
     * The primitive guard matters: {@code anim_speed} / {@code anim_time_update} are usually a string or a number,
     * but Gson's {@code getAsString()} throws {@code UnsupportedOperationException} on an object or array, and a
     * malformed pack must not take the whole model parse down.
     */
    private static String getPrimitiveText(JsonObject obj, String key) {
        if (!obj.has(key)) {
            return null;
        }
        JsonElement element = obj.get(key);
        return element.isJsonPrimitive() ? element.getAsString() : null;
    }

    /**
     * Gson's boolean read for model JSON that was never bound by Jackson (ysm.json properties, controller states) and
     * for the folder bake's {@code mirror} flags.
     * <p>
     * The geometry bake deliberately keeps this Gson reading instead of {@link #getJacksonBool}'s value: cache version
     * 16 was written while the mirror flags went through here, and Jackson and Gson disagree on accepted spellings
     * such as {@code " true "}, {@code 1} and {@code -1}. Switching the bake would change face order, normals and UVs
     * while the cache hash still matches and old files keep being served.
     */
    private static boolean getBool(JsonObject obj, String key, boolean def) {
        return obj.has(key) && !obj.get(key)
            .isJsonNull() ? obj.get(key)
                .getAsBoolean() : def;
    }

    /**
     * Validation-only replay of the removed Jackson bind's Boolean field (2.9
     * {@code NumberDeserializers.BooleanDeserializer}). It returns the value the bind would have stored and throws
     * {@link IllegalArgumentException} for a token the bind rejected; {@link #validateOptionalBoolean} turns that into
     * the geometry diagnostic. The bake never calls this method: it uses {@link #getBool} to stay byte-compatible with
     * the caches written under version 16.
     */
    private static boolean getJacksonBool(JsonObject obj, String key, boolean def) {
        if (!obj.has(key)) {
            return def;
        }
        JsonElement element = obj.get(key);
        if (element.isJsonNull()) {
            return def;
        }
        if (!element.isJsonPrimitive()) {
            throw new IllegalArgumentException(key + " is not a primitive");
        }
        JsonPrimitive primitive = element.getAsJsonPrimitive();
        if (primitive.isBoolean()) {
            return primitive.getAsBoolean();
        }
        if (primitive.isNumber()) {
            // StdDeserializer._parseBooleanFromInt: only an integer token reaches this branch, and it is false only
            // when its text is exactly "0". A fractional token was a Jackson mismatch.
            String token = primitive.getAsString();
            if (!isIntegerText(token)) {
                throw new IllegalArgumentException(key + " is not an integer token");
            }
            return !"0".equals(token);
        }
        String text = primitive.getAsString()
            .trim();
        if ("true".equals(text) || "True".equals(text)) {
            return true;
        }
        if ("false".equals(text) || "False".equals(text)) {
            return false;
        }
        if (text.isEmpty() || "null".equals(text)) {
            // Jackson's textual-null coercions; the wrapper field stays null.
            return def;
        }
        // The bind trims but does not fold case, so "TRUE" and "1" were rejected.
        throw new IllegalArgumentException(key + " is not a boolean");
    }

    private static double getDouble(JsonObject obj, String key, double def) {
        return obj.has(key) && !obj.get(key)
            .isJsonNull() ? obj.get(key)
                .getAsDouble() : def;
    }

    /**
     * S-03:散件模型的"文件夹哈希"。名字容易误解 —— 它用 MD5(不是 SHA-256)拼接
     * "相对路径 + 文件 MD5" 后取摘要，结果存入 {@code RawProperties.sha256}。
     * 保持现有算法与字段名是为了与已发布客户端的缓存名/哈希协议一致；若要改成真
     * SHA-256，必须同时升级两侧协议。
     */
    private String calculateFinalFolderHash() {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            for (Map.Entry<String, String> entry : this.readFilesMd5Map.entrySet()) {
                digest.update(
                    entry.getKey()
                        .getBytes(StandardCharsets.UTF_8));
                digest.update(
                    entry.getValue()
                        .getBytes(StandardCharsets.UTF_8));
            }
            return toHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
    }

    private static String md5Hex(byte[] data) {
        return digestHex("MD5", data);
    }

    private static String sha256Hex(byte[] data) {
        return digestHex("SHA-256", data);
    }

    private static String digestHex(String algorithm, byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            return toHex(digest.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " digest is not available", e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] output = new char[bytes.length * 2];
        char[] hex = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xFF;
            output[i * 2] = hex[value >>> 4];
            output[i * 2 + 1] = hex[value & 0x0F];
        }
        return new String(output);
    }

    /**
     * cube 级旋转的烘焙变换，等价于参考实现的
     * {@code T(-pivot/16) * Rz(rot.z) * Ry(-rot.y) * Rx(-rot.x) * T(pivot/16)}(JOML 后乘约定)。
     * 这里用普通 float 数学实现，避免为一个 cube 再引入矩阵库。
     * <p>
     * 这个变换必须逐位等价于渲染器从同一份 JSON 走的路径：{@code GeoCube#createFromPojoCube} 只把
     * pivot/rotation 存进 cube，{@link software.bernie.geckolib3.util.MatrixStack#beginCube} 再按
     * {@code T(pivot) * Rz * Ry * Rx * T(-pivot)} 把它叠加到骨骼矩阵上；JOML / vecmath 的矩阵乘法都是
     * "后乘"约定，所以作用到顶点上的实际顺序是 <b>先 X、再 Y、最后 Z</b>。上游参考实现是
     * {@code GeoBuilder.CubeBuilder#applyTransform -> rotateVector}（X→Y→Z，
     * {@code tmp/YesSteveModel-dev-1.20/src/main/java/com/elfmcys/ysm/format/parser/GeoBuilder.java:334-347}），
     * 参考分支是 {@code translate/rotateZ/rotateY/rotateX/translate} 的 JOML 链
     * （{@code tmp/YesSteveModel-Unofficial-perf-previewUI/src/main/java/com/fox/ysmu/model/resource/YSMFolderDeserializer.java:566-577}）。
     * 只有单轴旋转的 cube 交换顺序也不变，多轴旋转的 cube（头发、衣饰、斜置的贴片）会明显错位——
     * 烘焙位置与渲染位置不一致时，走 OpenYSM 二进制通道的文件夹模型就会在与原渲染不同的地方出现几何。
     */
    private static final class CubeBakeTransform {

        private final float pivotX;
        private final float pivotY;
        private final float pivotZ;
        private final float cosZ;
        private final float sinZ;
        private final float cosY;
        private final float sinY;
        private final float cosX;
        private final float sinX;

        private CubeBakeTransform(float[] pivot, float[] rotation) {
            this.pivotX = pivot[0] / 16f;
            this.pivotY = pivot[1] / 16f;
            this.pivotZ = pivot[2] / 16f;
            this.cosZ = (float) Math.cos(Math.toRadians(rotation[2]));
            this.sinZ = (float) Math.sin(Math.toRadians(rotation[2]));
            this.cosY = (float) Math.cos(-Math.toRadians(rotation[1]));
            this.sinY = (float) Math.sin(-Math.toRadians(rotation[1]));
            this.cosX = (float) Math.cos(-Math.toRadians(rotation[0]));
            this.sinX = (float) Math.sin(-Math.toRadians(rotation[0]));
        }

        private void apply(float[] in, float[] out) {
            float[] rotated = new float[3];
            rotate(new float[] { in[0] + this.pivotX, in[1] - this.pivotY, in[2] - this.pivotZ }, rotated);
            out[0] = rotated[0] - this.pivotX;
            out[1] = rotated[1] + this.pivotY;
            out[2] = rotated[2] + this.pivotZ;
        }

        private void rotateNormal(float[] in, float[] out) {
            rotate(in, out);
            float length = (float) Math.sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2]);
            if (length > 1.0E-6f) {
                out[0] /= length;
                out[1] /= length;
                out[2] /= length;
            }
        }

        private void rotate(float[] in, float[] out) {
            // 先 X、再 Y、最后 Z：这是 T(pivot) * Rz * Ry * Rx * T(-pivot) 作用到顶点上的实际顺序，
            // 与渲染器（MatrixStack#beginCube）和上游 GeoBuilder#rotateVector 一致。反过来的顺序
            // （先 Z 再 Y 再 X）对单轴旋转没有区别，但把多轴旋转的 cube（头发/衣饰/斜置贴片）烘到错误位置。
            float x = in[0];
            float y = in[1] * this.cosX - in[2] * this.sinX;
            float z = in[1] * this.sinX + in[2] * this.cosX;
            float rotatedX = x * this.cosY + z * this.sinY;
            z = -x * this.sinY + z * this.cosY;
            out[0] = rotatedX * this.cosZ - y * this.sinZ;
            out[1] = rotatedX * this.sinZ + y * this.cosZ;
            out[2] = z;
        }
    }
}
