package com.fox.ysmu.model.resource.mxc;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.RawSoundFile;
import com.fox.ysmu.model.resource.RoamingFieldsClosure;
import com.fox.ysmu.model.resource.SupportedAudioProbe;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.ZtxImage;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.ConfigForm;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.ExtraAnimationButton;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.ExtraAnimationClassify;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimation;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationController;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationControllerFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawBone;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawBoneAnimation;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawControllerState;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawCube;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawFace;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawGeometry;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawKeyframe;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawLanguageFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawMetadata;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawSoundEffect;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawSubEntity;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawTexture;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawTimelineEvent;
import com.fox.ysmu.model.upload.ModelFileValidator;

/** Reads upstream src/main/proto/{manifest,asset,common} into the port's existing model representation. */
public final class MxcModelReader {

    private final MxcContainer container;
    private final RawYsmModel model = new RawYsmModel();
    private final Map<Integer, String> blobRoles = new HashMap<>();

    private MxcModelReader(MxcContainer container) {
        this.container = container;
    }

    public static RawYsmModel read(byte[] bytes) throws IOException {
        return read(new MxcContainer(bytes));
    }

    public static RawYsmModel read(MxcContainer container) throws IOException {
        return new MxcModelReader(container).read();
    }

    private RawYsmModel read() throws IOException {
        MixelMessage manifest = MixelMessage.read(container.payload("manifest"));
        MixelMessage info = manifest.message(3);
        var properties = info.message(2);
        // ModelFileView.java:84-88 checks the manifest against property 2. c0fff0bc wrote raw
        // hash bytes. 3ec70681 and subsequent releases carry canonical ASCII ModelIds instead.
        if (container.hasTextIdentity()) {
            String declared = properties.text(1);
            if (!declared.equals(container.modelHash())) throw new IOException("MXC manifest identity mismatch");
            model.properties.stableModelId = declared;
        } else {
            byte[] identity = properties.bytes(1);
            if (identity.length != 32 || !hex(identity).equals(container.modelHash()))
                throw new IOException("MXC manifest identity mismatch");
            model.properties.stableModelId = ModelId.fromHash(container.modelHash())
                .toString();
        }
        model.formatVersion = 32;
        // ModelFileIdentityReader.java:56-58. Author identity may survive a change of content.
        model.properties.sha256 = container.containerId();
        model.properties.isFree = properties.number(2) != 0;
        model.properties.originVer = properties.text(3);
        // 9f11443 manifest/info/properties.proto:9-11 distinguishes absent, false, and true.
        if (container.supportsPlayerPhysics()) {
            model.properties.individualExtraPlayerUpdate = properties.has(4) ? properties.number(4) != 0 : null;
            model.properties.individualShadowPlayerUpdate = properties.has(5) ? properties.number(5) != 0 : null;
        }
        // DirectContainerAdmission requires a usable embedded thumbnail, not merely a chunk-table name.
        if (info.integer(6) < 1 || info.integer(6) > 2 || !container.has("thumb-button"))
            throw new IOException("MXC has no embedded preview");
        // ModelFileView.java:95-98,199-209. Optional icons and their source must agree.
        int icon = info.integer(7);
        if (icon > 2 || (icon != 0) != container.has("thumb-icon"))
            throw new IOException("MXC icon source and image chunk do not match");
        model.previewImage = namedImage("thumb-button");
        // ModelFileView.java:95-98,360-368 leaves decoding optional icons to the requesting client.
        if (icon != 0) model.iconImage = container.payload("thumb-icon");
        if (info.has(4)) metadata(info.message(4));
        // RawModelAssembler.java:157-162. Settings and strings participate in every target's
        // MAIN inventory. A null collector denotes the source-compatible historical MXC schema.
        Set<String> shared = container.hasRoamingDeclaration() ? new HashSet<>() : null;
        settings(info.message(3), shared);
        common(manifest.message(2), shared);
        for (MixelMessage language : info.messages(1)) {
            RawLanguageFile file = new RawLanguageFile();
            pairs(language, 2, file.data);
            model.languageFiles.put(language.text(1), file);
        }
        Set<String> ids = new HashSet<>();
        boolean playerFound = false;
        for (MixelMessage target : manifest.messages(1)) {
            String id = target.text(1);
            int kind = target.integer(2);
            if (id.isBlank() || !ids.add(id) || kind != 1 && kind != 3 && kind != 4)
                throw new IOException("Invalid MXC target id/kind");
            int definitionId = target.unsignedInteger(4);
            List<String> declaredFields = target.texts(8);
            RoamingFieldsClosure.requireDeclaration(id, declaredFields);
            Set<String> main = shared == null ? null : new HashSet<>(shared);
            Set<String> arm = shared == null ? null : new HashSet<>();
            MixelMessage definition = MixelMessage.read(blob(definitionId, "definition"));
            if (kind == 1) {
                if (!"player".equals(id) || playerFound) throw new IOException("Invalid MXC player target");
                playerFound = true;
                Map<String, RawGeometry> geometries = new LinkedHashMap<>();
                geometryMap(definition, geometries);
                model.mainEntity.mainModel = geometries.get("main");
                model.mainEntity.armModel = geometries.get("arm");
                // ModelData.proto:15 and RenderTargetView.java:83-108 add player-only physics in schema 0.1.3.
                if (container.supportsPlayerPhysics()) model.mainEntity.physics = PlayerPhysics
                    .fromTarget(definition.messages(4), model.mainEntity.mainModel);
                // Port sync stores these by numeric type (YSMBinaryDeserializer.assignMainModels).
                // Upstream keeps this distinction in geo_models keys (RawModelAssembler:189-200).
                if (model.mainEntity.mainModel != null) model.mainEntity.mainModel.modelType = 1;
                if (model.mainEntity.armModel != null) model.mainEntity.armModel.modelType = 2;
                if (main != null && model.mainEntity.physics != null)
                    model.mainEntity.physics.collectRoamingFields(main);
                animations(
                    definition,
                    model.mainEntity.animationFiles,
                    model.mainEntity.animationControllerFiles,
                    main,
                    arm);
                textures(target, model.mainEntity.textures);
                modelSettings(target.message(6));
                model.properties.roamingFields = new ArrayList<>(declaredFields);
            } else {
                if ("player".equals(id)) throw new IOException("MXC player has wrong target kind");
                if (container.supportsPlayerPhysics() && definition.has(4))
                    throw new IOException("Physics is only allowed on the player target: " + id);
                RawSubEntity sub = new RawSubEntity();
                sub.identifier = id;
                sub.matchIds = target.texts(3)
                    .toArray(new String[0]);
                Map<String, RawGeometry> geometries = new LinkedHashMap<>();
                geometryMap(definition, geometries);
                sub.model = geometries.get("main");
                if (sub.model == null) throw new IOException("MXC sub-target has no main geometry");
                animations(definition, sub.animationFiles, sub.animationControllerFiles, main, arm);
                textures(target, sub.textures);
                (kind == 3 ? model.projectiles : model.vehicles).put(id, sub);
            }
            if (main != null) RoamingFieldsClosure.requireSelf(id, declaredFields, main, arm);
        }
        if (!playerFound || model.mainEntity.mainModel == null
            || model.mainEntity.armModel == null
            || model.mainEntity.textures.isEmpty()) throw new IOException("MXC player assets missing");
        model.properties.hasRoamingDeclaration = container.hasRoamingDeclaration();
        return model;
    }

    private void geometryMap(MixelMessage definition, Map<String, RawGeometry> target) throws IOException {
        for (MixelMessage entry : definition.messages(1)) {
            String name = entry.text(1);
            if (name.isEmpty() || target.put(name, geometry(MixelMessage.read(entry.bytes(2)))) != null)
                throw new IOException("Duplicate MXC geometry name");
        }
    }

    private RawGeometry geometry(MixelMessage source) throws IOException {
        RawGeometry geometry = new RawGeometry();
        Map<String, RawBone> bonesByName = new HashMap<>();
        MixelMessage properties = source.message(2);
        geometry.textureHeight = properties.scalar(1);
        geometry.textureWidth = properties.scalar(2);
        List<MixelMessage> cubes = MixelMessage.read(source.bytes(3))
            .messages(1);
        int cubeIndex = 0;
        Set<String> names = new HashSet<>();
        for (MixelMessage item : source.messages(1)) {
            RawBone bone = new RawBone();
            bone.name = item.text(1);
            bone.parentName = item.text(2);
            if (bone.name.isEmpty() || !names.add(bone.name)) throw new IOException("Invalid MXC bone name");
            bonesByName.put(bone.name, bone);
            bone.pivot = vector(item.floats(3));
            bone.rotation = vector(item.floats(4));
            int count = item.integer(6);
            if (count > cubes.size() - cubeIndex) throw new IOException("MXC bone cube range overflow");
            for (int i = 0; i < count; i++) bone.cubes.add(cube(cubes.get(cubeIndex++)));
            geometry.bones.add(bone);
        }
        if (cubeIndex != cubes.size()) throw new IOException("Unclaimed MXC cubes");
        for (RawBone bone : geometry.bones) {
            Set<String> ancestry = new HashSet<>();
            RawBone cursor = bone;
            while (!cursor.parentName.isEmpty()) {
                if (!ancestry.add(cursor.name)) throw new IOException("MXC bone hierarchy cycle");
                String parent = cursor.parentName;
                cursor = bonesByName.get(parent);
                if (cursor == null) throw new IOException("MXC bone parent missing");
            }
        }
        return geometry;
    }

    private static RawCube cube(MixelMessage source) throws IOException {
        int faces = source.integer(1);
        float[] positions = source.floats(2), uv = source.floats(4), normals = source.floats(6);
        List<Integer> pi = source.integers(3), ui = source.integers(5);
        if (faces > 1_000_000 || pi.size() != (long) faces * 4
            || ui.size() != pi.size()
            || normals.length != (long) faces * 3
            || positions.length % 3 != 0
            || uv.length % 2 != 0) throw new IOException("Invalid MXC cube arrays");
        RawCube cube = new RawCube();
        for (int faceIndex = 0; faceIndex < faces; faceIndex++) {
            RawFace face = new RawFace();
            face.normal = Arrays.copyOfRange(normals, faceIndex * 3, faceIndex * 3 + 3);
            for (int vertex = 0; vertex < 4; vertex++) {
                int p = pi.get(faceIndex * 4 + vertex), t = ui.get(faceIndex * 4 + vertex);
                if (p >= positions.length / 3 || t >= uv.length / 2)
                    throw new IOException("MXC cube vertex index overflow");
                face.positions[vertex] = Arrays.copyOfRange(positions, p * 3, p * 3 + 3);
                face.u[vertex] = uv[t * 2];
                face.v[vertex] = uv[t * 2 + 1];
            }
            cube.faces.add(face);
        }
        return cube;
    }

    static void animations(MixelMessage definition, Map<String, RawAnimationFile> files,
        List<RawAnimationControllerFile> controllers, Set<String> main, Set<String> arm) throws IOException {
        for (MixelMessage entry : definition.messages(2)) {
            String domain = entry.text(1);
            // ExpressionSet.java:16-25. Only this animation file belongs exclusively to FP_ARM.
            Set<String> fields = "fp_arm".equals(domain) ? arm : main;
            RawAnimationFile file = new RawAnimationFile();
            file.animType = YSMFolderDeserializer.getAnimTypeFromKey(domain);
            for (MixelMessage source : entry.message(2)
                .messages(1)) {
                RawAnimation animation = new RawAnimation();
                animation.name = source.text(1);
                animation.length = source.scalar(2) / 20;
                int loop = source.integer(3);
                if (loop > 3) throw new IOException("Unknown MXC animation loop");
                animation.loopMode = loop == 2 ? 0 : loop;
                if (source.has(4)) animation.blendWeight = expression(source.message(4), fields);
                for (MixelMessage channel : source.messages(5)) {
                    RawBoneAnimation bone = new RawBoneAnimation();
                    bone.boneName = channel.text(1);
                    keyframes(channel, 2, bone.rotation, fields);
                    keyframes(channel, 3, bone.position, fields);
                    keyframes(channel, 4, bone.scale, fields);
                    animation.boneAnimations.add(bone);
                }
                for (MixelMessage event : source.messages(6)) {
                    RawTimelineEvent value = new RawTimelineEvent();
                    value.timestamp = event.scalar(2) / 20;
                    for (MixelMessage program : event.messages(1))
                        value.events.add(PortableMolang.source(program, fields));
                    animation.timelineEvents.add(value);
                }
                animation.timelineEvents.sort(Comparator.comparingDouble(event -> event.timestamp));
                for (MixelMessage event : source.messages(7)) {
                    RawSoundEffect value = new RawSoundEffect();
                    value.timestamp = event.scalar(2) / 20;
                    value.effectName = event.text(1);
                    animation.soundEffects.add(value);
                }
                if (file.animations.put(animation.name, animation) != null)
                    throw new IOException("Duplicate MXC animation");
            }
            if (files.put(domain, file) != null) throw new IOException("Duplicate MXC animation domain");
        }
        for (MixelMessage entry : definition.messages(3)) {
            RawAnimationControllerFile file = new RawAnimationControllerFile();
            file.name = entry.text(1);
            for (MixelMessage source : entry.message(2)
                .messages(1)) {
                RawAnimationController controller = new RawAnimationController();
                controller.animationName = source.text(1);
                controller.initialState = source.text(2);
                for (MixelMessage item : source.messages(3)) {
                    RawControllerState state = new RawControllerState();
                    state.name = item.text(1);
                    for (MixelMessage reference : item.messages(2))
                        state.addAnimation(reference.text(1), PortableMolang.source(reference.message(2), main));
                    for (MixelMessage transition : item.messages(3))
                        state.addTransition(transition.text(1), PortableMolang.source(transition.message(2), main));
                    for (MixelMessage program : item.messages(4))
                        state.onEntry.add(PortableMolang.source(program, main));
                    for (MixelMessage program : item.messages(5))
                        state.onExit.add(PortableMolang.source(program, main));
                    MixelMessage blend = item.message(6);
                    state.blendTransitionValue = blend.scalar(1);
                    for (MixelMessage point : blend.messages(2))
                        state.blendTransitions.put(point.scalar(1), point.scalar(2));
                    state.soundEffects.addAll(item.texts(8));
                    controller.states.add(state);
                }
                if (file.controllers.put(controller.animationName, controller) != null)
                    throw new IOException("Duplicate MXC controller");
            }
            controllers.add(file);
        }
    }

    private static Object expression(MixelMessage value, Set<String> fields) throws IOException {
        return value.has(1) || !value.has(2) ? value.scalar(1) : PortableMolang.source(value.message(2), fields);
    }

    private static void keyframes(MixelMessage source, int field, List<RawKeyframe> values, Set<String> fields)
        throws IOException {
        for (MixelMessage item : source.messages(field)) {
            RawKeyframe frame = new RawKeyframe();
            frame.timestamp = item.scalar(1) / 20;
            int easing = item.integer(2);
            if (easing > 2) throw new IOException("Unknown MXC easing");
            frame.interpolationMode = easing == 2 ? 2 : 0;
            List<MixelMessage> pre = item.messages(3), post = item.messages(4);
            frame.preData = animationVector(pre, fields);
            frame.postData = post.isEmpty() ? frame.preData : animationVector(post, fields);
            frame.hasPreData = !post.isEmpty();
            values.add(frame);
        }
        // BakedAnimationMapper.java:79-115 uses stable numeric order even for unordered containers.
        values.sort(Comparator.comparingDouble(frame -> frame.timestamp));
    }

    // Vector3v.java:24-41 and AnimationBuilder.java:106-116 emit either one or three components per side.
    private static Object[] animationVector(List<MixelMessage> source, Set<String> fields) throws IOException {
        if (source.size() != 1 && source.size() != 3) throw new IOException("Invalid MXC keyframe vector");
        Object[] values = new Object[source.size()];
        for (int i = 0; i < values.length; i++) values[i] = expression(source.get(i), fields);
        return values;
    }

    private void textures(MixelMessage source, Map<String, RawTexture> textures) throws IOException {
        for (MixelMessage entry : source.messages(5)) {
            String name = entry.text(1);
            MixelMessage set = entry.message(2);
            RawTexture texture = texture(name, set.message(1));
            for (int role = 2; role <= 3; role++) if (set.has(role)) {
                RawTexture component = texture(name, set.message(role));
                RawTexture.SubTexture sub = new RawTexture.SubTexture();
                sub.specularType = role - 1;
                sub.width = component.width;
                sub.height = component.height;
                sub.imageFormat = component.imageFormat;
                sub.data = component.data;
                texture.subTextures.add(sub);
            }
            if (name.isEmpty() || textures.put(name, texture) != null)
                throw new IOException("Invalid MXC texture name");
        }
    }

    private RawTexture texture(String name, MixelMessage image) throws IOException {
        RawTexture value = new RawTexture();
        value.name = name;
        value.sourceFileName = name.endsWith(".png") ? name : name + ".png";
        value.width = image.integer(3);
        value.height = image.integer(4);
        if (image.integer(5) > 1 || value.width <= 0
            || value.height <= 0
            || (long) value.width * value.height > 64L * 1024 * 1024)
            throw new IOException("Unsupported MXC image dimensions/frames");
        int blobId = image.unsignedInteger(1);
        String chunkName = MxcContainer.blobName(blobId);
        String encoding = container.chunkInfo(chunkName)
            .encoding();
        String format = image.text(2)
            .toUpperCase(Locale.ROOT);
        // ChunkImageSource.java:143-149,177-190 permits a missing image encoding but rejects conflicts.
        if (!encoding.isEmpty() && !encoding.equalsIgnoreCase(format))
            throw new IOException("MXC image encoding does not match " + chunkName);
        value.imageFormat = switch (format) {
            case "RGBA", "ZTX" -> -1;
            case "PNG" -> 2;
            case "JPEG" -> 3;
            case "WEBP" -> 4;
            case "AVIF" -> 5;
            default -> throw new IOException("Unsupported MXC image format " + image.text(2));
        };
        value.data = blob(blobId, "image");
        if ("ZTX".equals(format)) value.data = container.ztxImage(chunkName, value.width, value.height)
            .rgba();
        if (value.imageFormat == -1 && value.data.length != (long) value.width * value.height * 4)
            throw new IOException("MXC RGBA size mismatch");
        return value;
    }

    private RawImage image(String name, MixelMessage descriptor) throws IOException {
        RawTexture texture = texture(name, descriptor);
        RawImage image = new RawImage();
        image.name = name;
        image.width = texture.width;
        image.height = texture.height;
        image.format = texture.imageFormat;
        image.data = texture.data;
        return image;
    }

    private void metadata(MixelMessage source) throws IOException {
        model.metadata.declared = true;
        model.metadata.name = source.text(1);
        model.metadata.tips = source.text(2);
        model.metadata.licenseType = source.message(3)
            .text(1);
        model.metadata.licenseDescription = source.message(3)
            .text(2);
        pairs(source, 5, model.metadata.links);
        for (MixelMessage entry : source.messages(4)) {
            RawMetadata.Author author = new RawMetadata.Author();
            author.name = entry.text(1);
            author.role = entry.text(2);
            author.comment = entry.text(4);
            pairs(entry, 3, author.contacts);
            if (entry.has(5)) author.avatarImage = image(author.name, entry.message(5));
            model.metadata.authors.add(author);
        }
    }

    private void settings(MixelMessage source, Set<String> shared) throws IOException {
        pairs(source, 1, model.properties.extraAnimations);
        if (source.has(4)) model.properties.defaultTexture = source.text(4);
        model.properties.previewAnimation = source.text(5);
        model.properties.disablePreviewRotation = source.number(6) != 0;
        if (source.has(7)) model.properties.backgroundImages.add(image("gui_foreground", source.message(7)));
        if (source.has(8)) model.properties.backgroundImages.add(image("gui_background", source.message(8)));
        for (MixelMessage entry : source.messages(3)) {
            ExtraAnimationClassify category = new ExtraAnimationClassify();
            category.id = entry.text(1);
            pairs(entry, 2, category.extras);
            model.properties.extraAnimationClassifies.add(category);
        }
        for (MixelMessage entry : source.messages(2)) {
            ExtraAnimationButton button = new ExtraAnimationButton();
            button.id = entry.text(1);
            button.name = entry.text(2);
            button.sound = entry.text(3);
            for (MixelMessage item : entry.messages(4)) {
                ConfigForm form = new ConfigForm();
                form.type = item.text(1);
                form.title = item.text(2);
                form.description = item.text(3);
                if (shared != null && !List.of("checkbox", "range", "radio")
                    .contains(form.type)) throw new IOException("Unknown config form type " + form.type);
                form.defaultValue = ungroup(PortableMolang.source(item.message(4), shared));
                form.step = item.scalar(5);
                form.min = item.scalar(6);
                form.max = item.scalar(7);
                for (MixelMessage label : item.messages(8))
                    form.labels.put(label.text(1), PortableMolang.source(label.message(2), shared));
                if (item.has(9) || shared != null) {
                    String write = ungroup(PortableMolang.source(item.message(9), shared)).replace(" ", "")
                        .replace(";", "");
                    // ModelInfoBuilder.java:161-175 represents a label-only radio as read 0 and write return.
                    if ("radio".equals(form.type) && !form.labels.isEmpty()
                        && ("0".equals(form.defaultValue) || "0.0".equals(form.defaultValue))
                        && "return".equals(write)) {
                        form.defaultValue = "";
                    } else if (!write.equals(form.defaultValue + "=t.value")) {
                        throw new IOException("MXC config write program cannot be represented by this port");
                    }
                }
                button.forms.add(form);
            }
            model.properties.extraAnimationButtons.add(button);
        }
    }

    private void modelSettings(MixelMessage settings) throws IOException {
        model.properties.heightScale = settings.scalar(1);
        model.properties.widthScale = settings.scalar(2);
        model.properties.renderLayersFirst = settings.number(3) != 0;
        model.properties.allCutout = settings.number(4) != 0;
        model.properties.guiNoLighting = settings.number(5) != 0;
        model.properties.mergeMultilineExpr = settings.number(6) != 0;
    }

    private void common(MixelMessage source, Set<String> shared) throws IOException {
        int strings = source.unsignedInteger(2);
        if (strings != 0) for (MixelMessage function : MixelMessage.read(blob(strings, "strings"))
            .messages(1)) {
                String name = function.text(1);
                String text = PortableMolang.function(function.message(2), shared, name);
                model.functionFiles.put(name, new RawDataFile("", text.getBytes(StandardCharsets.UTF_8)));
            }
        for (MixelMessage sound : source.messages(1)) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] first = sound.bytes(6);
            if (first.length != RawSoundFile.HEAD_SIZE) throw new IOException("Invalid MXC OpusHead size");
            data.write(first);
            List<RawSoundFile.Chunk> layout = new ArrayList<>();
            Set<Integer> soundChunks = new HashSet<>();
            for (int id : sound.unsignedIntegers(7)) {
                if (!soundChunks.add(id)) throw new IOException("Duplicate MXC sound chunk");
                MxcContainer.Chunk descriptor = container.chunkInfo(MxcContainer.blobName(id));
                if (!descriptor.encoding()
                    .isEmpty() || descriptor.decoded() != 0 || descriptor.flags() != 0)
                    throw new IOException("MXC sound chunk is not direct media storage");
                byte[] part = blob(id, "sound");
                if ((long) data.size() + part.length > 128L * 1024 * 1024)
                    throw new IOException("MXC sound size limit");
                layout.add(new RawSoundFile.Chunk(id, part.length));
                data.write(part);
            }
            // Upstream SoundMedia.create:43-90 admits the declared Opus representation and exact timeline.
            if (!"OGG_OPUS".equals(sound.text(2)) || soundChunks.isEmpty())
                throw new IOException("MXC sound is not chunked Opus");
            byte[] encoded = data.toByteArray();
            var admission = SupportedAudioProbe.admit(
                ByteBuffer.wrap(encoded),
                SupportedAudioProbe.Encoding.OGG_OPUS,
                sound.integer(3),
                sound.number(4),
                sound.number(5));
            if (!admission.playable() || admission.media()
                .frames() <= 0) throw new IOException("Invalid MXC sound: " + admission.diagnostic());
            if (sound.text(1)
                .isEmpty() || model.soundFiles.put(sound.text(1), new RawSoundFile("", encoded, layout)) != null)
                throw new IOException("Invalid MXC sound name");
        }
    }

    private byte[] blob(int id, String role) throws IOException {
        String old = blobRoles.putIfAbsent(id, role);
        if (old != null && !old.equals(role)) throw new IOException("MXC blob has conflicting roles");
        return container.blob(id);
    }

    static void requireThumbnail(MxcContainer.Chunk chunk) throws IOException {
        // ChunkImageSource.namedMetadata:132-148 + PreviewStore:48-50 require usable decoded media.
        int width = (chunk.decoded() >>> 16) & 65535, height = chunk.decoded() & 65535;
        if (chunk.size() <= 0 || chunk.size() > 16 * 1024 * 1024
            || width <= 0
            || height <= 0
            || width > 4096
            || height > 4096) throw new IOException("MXC preview dimensions/size limit");
    }

    private byte[] namedImage(String name) throws IOException {
        MxcContainer.Chunk chunk = container.chunkInfo(name);
        requireThumbnail(chunk);
        int width = (chunk.decoded() >>> 16) & 65535, height = chunk.decoded() & 65535;
        // Native image.cc:89-108 writes AVIF/WebP on desktop and ZTX on Android. These codecs
        // are not guaranteed to have ImageIO readers on a 1.7.10 host.
        if ("ZTX".equalsIgnoreCase(chunk.encoding())) {
            return container.ztxImage(name, width, height)
                .toPng();
        }
        byte[] data = container.payload(name);
        if ("PNG".equalsIgnoreCase(chunk.encoding()) || "JPEG".equalsIgnoreCase(chunk.encoding()))
            validateStaticImage(data, chunk.encoding(), width, height);
        return thumbnailImage(chunk, data);
    }

    // ServerAssetTransfers.java:896-905. PNG/JPEG payloads already passed admission and their chunk
    // digest is checked on each bounded read. Convert formats unsupported by the 1.7 preview transport.
    static byte[] thumbnailImage(MxcContainer.Chunk chunk, byte[] data) throws IOException {
        int width = (chunk.decoded() >>> 16) & 65535, height = chunk.decoded() & 65535;
        if ("ZTX".equalsIgnoreCase(chunk.encoding()))
            return ZtxImage.decode(data, width, height, ModelFileValidator.maxDecompressedBytes())
                .toPng();
        if ("WEBP".equalsIgnoreCase(chunk.encoding()) || "AVIF".equalsIgnoreCase(chunk.encoding())) {
            int format = "WEBP".equalsIgnoreCase(chunk.encoding()) ? 4 : 5;
            try {
                byte[] png = ModelImageConverter.validateHistoricalImage(data, width, height, format, 1);
                if (png == null) throw new IOException("MXC preview cannot be decoded");
                return png;
            } catch (IllegalArgumentException failure) {
                throw new IOException("MXC preview metadata mismatch", failure);
            }
        }
        if ("RGBA".equalsIgnoreCase(chunk.encoding())) {
            if (data.length != (long) width * height * 4) throw new IOException("MXC RGBA preview size mismatch");
            return ModelImageConverter.rgbaToPng(data, width, height);
        }
        if (!"PNG".equalsIgnoreCase(chunk.encoding()) && !"JPEG".equalsIgnoreCase(chunk.encoding()))
            throw new IOException("Unknown MXC preview format " + chunk.encoding());
        return data;
    }

    // RawModelAssembler.java:516-545 and ChunkImageSource.java:120-136. A PNG IHDR alone cannot
    // establish the image is readable. Validate the original bytes without re-encoding them.
    static void validateStaticImage(byte[] data, String encoding, int width, int height) throws IOException {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            if (input == null) throw new IOException("No MXC image input stream");
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("MXC image has no decoder");
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                String format = reader.getFormatName();
                if (!(format.equalsIgnoreCase(encoding)
                    || "JPEG".equalsIgnoreCase(encoding) && "JPG".equalsIgnoreCase(format))
                    || reader.getWidth(0) != width
                    || reader.getHeight(0) != height) throw new IOException("MXC image metadata mismatch");
                BufferedImage image = reader.read(0);
                if (image == null) throw new IOException("MXC image cannot be decoded");
                image.flush();
            } finally {
                reader.dispose();
            }
        } catch (RuntimeException failure) {
            throw new IOException("Invalid MXC image", failure);
        }
    }

    private static void pairs(MixelMessage source, int field, Map<String, String> target) throws IOException {
        for (MixelMessage item : source.messages(field))
            if (target.put(item.text(1), item.text(2)) != null) throw new IOException("Duplicate MXC map key");
    }

    private static float[] vector(float[] values) throws IOException {
        if (values.length == 0) return new float[3];
        if (values.length != 3) throw new IOException("Invalid MXC vector");
        return values;
    }

    private static String ungroup(String value) {
        while (value.startsWith("(") && value.endsWith(")")) value = value.substring(1, value.length() - 1);
        return value;
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte value : bytes) text.append(String.format(Locale.ROOT, "%02x", value & 255));
        return text.toString();
    }
}
