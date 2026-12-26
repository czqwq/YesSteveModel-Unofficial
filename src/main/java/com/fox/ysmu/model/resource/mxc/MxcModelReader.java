package com.fox.ysmu.model.resource.mxc;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import org.jetbrains.annotations.Nullable;

import com.fox.ysmu.client.audio.OpusPcmStream;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.RawSoundFile;
import com.fox.ysmu.model.resource.RoamingFieldsClosure;
import com.fox.ysmu.model.resource.SupportedAudioProbe;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.ZtxImage;
import com.fox.ysmu.model.resource.mxc.ModelManifestLookup.Image;
import com.fox.ysmu.model.resource.mxc.ModelManifestLookup.Parsed;
import com.fox.ysmu.model.resource.mxc.ModelManifestLookup.Sound;
import com.fox.ysmu.model.resource.mxc.ModelManifestLookup.Target;
import com.fox.ysmu.model.resource.mxc.ModelManifestLookup.Texture;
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
    private final Parsed parsed;
    private final ModelManifestLookup view;
    private final RawYsmModel model = new RawYsmModel();

    private MxcModelReader(MxcContainer container) throws IOException {
        this.container = container;
        // ModelFileView.java:80-117. Each full read must pay its own MixelMessage budget, including
        // the descriptor fields validated before the nested settings, languages and contacts.
        this.parsed = new Parsed(container);
        this.view = new ModelManifestLookup(container, parsed);
    }

    public static RawYsmModel read(byte[] bytes) throws IOException {
        return read(new MxcContainer(bytes));
    }

    /** DirectContainerAdmission.java:15-36. Direct files, uploads and completed exports require a preview. */
    public static RawYsmModel read(MxcContainer container) throws IOException {
        var reader = new MxcModelReader(container);
        if (!container.has("thumb-button")) throw new IOException("MXC has no embedded preview");
        return reader.read(null, null, true);
    }

    /**
     * RawModelAssembler.java:420-430 and ConvertedContainerAdmission.java:36-50. A managed conversion
     * may omit the thumbnail. Read all declared media and targets for the 1.7 publication, including
     * the complete sounds and any embedded preview.
     */
    public static RawYsmModel readManaged(MxcContainer container) throws IOException {
        return new MxcModelReader(container).read(null, null, true);
    }

    /**
     * RemoteCatalogActivation.java:104-118,156-169 and CatalogModelMetadata.java:21-32. The verified
     * prefix supplies the browser's declarations before any target or presentation asset is opened.
     * ModelInfoView.java:55-93,136-157 exposes the forms themselves. The port projects their inline
     * programs to declaration text without evaluating them or reading the shared function blob.
     */
    public static RawYsmModel readCatalog(MxcContainer metadata) throws IOException {
        var reader = new MxcModelReader(metadata);
        reader.readManifest(false);
        reader.languages();
        var player = reader.view.target("player");
        reader.playerSettings(player);
        reader.model.properties.defaultTexture = reader.view.chooseTexture(player, "");
        // ClientCatalogProjection.java:79-91 and RenderTargetView.java:56-65. An assigned projectile or
        // vehicle may be the first consumer. Match textured targets from the prefix without opening any blob.
        for (var target : reader.view.targets.values()) {
            if (!target.canMatchEntity()) continue;
            var sub = replacementDeclaration(target);
            (target.kind() == 3 ? reader.model.projectiles : reader.model.vehicles).put(target.id(), sub);
        }
        return reader.model;
    }

    private static RawSubEntity replacementDeclaration(Target target) {
        var sub = new RawSubEntity();
        sub.identifier = target.id();
        sub.matchIds = target.matches()
            .toArray(new String[0]);
        return sub;
    }

    /**
     * ClientAssetRepository.java:523-555 loads presentation images independently of render targets.
     * The 1.7 client publishes all player skins, selectable replacements and complete audio together.
     */
    public static RawYsmModel readRuntime(MxcContainer container) throws IOException {
        return new MxcModelReader(container).read(null, null, false);
    }

    /**
     * ModelRenderTargetLoader.java:140-149,178-184,426-444. Read only the chosen target and skin.
     * A sub-target populates only its own map. The caller retains the container for {@link #readSound},
     * since the 1.7 RawSoundFile representation only accepts complete media.
     */
    public static RawYsmModel readTarget(MxcContainer container, String targetId, String textureName)
        throws IOException {
        var reader = new MxcModelReader(container);
        var target = reader.view.target(targetId);
        return reader.read(target, reader.view.chooseTexture(target, textureName), false);
    }

    /**
     * AnimatableEntity.java:257-263 and RemoteModelContent.java:85-89. An undeclared sound has no
     * playback source. For a declared sound, acquire remaining chunks only when that sound is opened.
     */
    public static @Nullable RawSoundFile readSound(MxcContainer container, String name) throws IOException {
        var sound = container.manifestView().sounds.get(name);
        return sound == null ? null : completeSound(container, sound);
    }

    private Set<String> readManifest(boolean includePresentation) throws IOException {
        var properties = parsed.properties;
        model.properties.stableModelId = view.modelId;
        model.formatVersion = 32;
        model.properties.hasRoamingDeclaration = container.hasRoamingDeclaration();
        // ModelFileIdentityReader.java:56-58. Author identity may survive a change of content.
        model.properties.sha256 = container.containerId();
        model.properties.isFree = properties.number(2) != 0;
        model.properties.originVer = properties.text(3);
        // 9f11443 manifest/info/properties.proto:9-11 distinguishes absent, false, and true.
        if (container.supportsPlayerPhysics()) {
            model.properties.individualExtraPlayerUpdate = properties.has(4) ? properties.number(4) != 0 : null;
            model.properties.individualShadowPlayerUpdate = properties.has(5) ? properties.number(5) != 0 : null;
        }
        // ModelFileView.java:95-98,199-209,332-368. The manifest has already been checked against the
        // chunk table. A declared preview must still be readable, including on a managed conversion.
        if (includePresentation) {
            if (container.has("thumb-button")) model.previewImage = namedImage(container, "thumb-button");
            if (container.has("thumb-icon")) model.iconImage = container.payload("thumb-icon");
        }
        if (parsed.metadata != null) metadata(parsed.metadata, includePresentation);
        // RawModelAssembler.java:157-162. Settings and strings participate in every target's
        // MAIN inventory. A null collector denotes the source-compatible historical MXC schema.
        Set<String> shared = container.hasRoamingDeclaration() ? new HashSet<>() : null;
        settings(parsed.settings, shared, includePresentation);
        return shared;
    }

    private void languages() throws IOException {
        for (MixelMessage language : parsed.info.messages(1)) {
            RawLanguageFile file = new RawLanguageFile();
            pairs(language, 2, file.data);
            model.languageFiles.put(language.text(1), file);
        }
    }

    // ModelFileView.java:99-106 and RenderTargetView.java:33-37,52-54. The declaration is available
    // now. Checking it against MAIN programs still belongs to the later definition read.
    private void playerSettings(Target player) throws IOException {
        modelSettings(
            parsed.targets.get(player.id())
                .message(6));
        model.properties.roamingFields = new ArrayList<>(player.roamingFields());
    }

    private RawYsmModel read(Target selected, String textureName, boolean publication) throws IOException {
        boolean wholeModel = selected == null;
        Set<String> shared = readManifest(publication);
        common(shared, wholeModel);
        languages();
        for (Target target : wholeModel ? view.targets.values() : List.of(selected)) {
            var skins = target.textures();
            if (selected != null) {
                skins = Map.of(textureName, skins.get(textureName));
            } else if (!publication) {
                skins = view.runtimeTextures(target);
                if (skins.isEmpty()) continue;
            }
            String id = target.id();
            int kind = target.kind();
            List<String> declaredFields = target.roamingFields();
            Set<String> main = shared == null ? null : new HashSet<>(shared);
            Set<String> arm = shared == null ? null : new HashSet<>();
            MixelMessage definition = MixelMessage.read(container.blob(target.definition()));
            if (kind == 1) {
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
                textures(skins, model.mainEntity.textures);
                playerSettings(target);
                if (model.mainEntity.mainModel == null || model.mainEntity.armModel == null
                    || model.mainEntity.textures.isEmpty()) throw new IOException("MXC player assets missing");
            } else {
                if (container.supportsPlayerPhysics() && definition.has(4))
                    throw new IOException("Physics is only allowed on the player target: " + id);
                var sub = replacementDeclaration(target);
                Map<String, RawGeometry> geometries = new LinkedHashMap<>();
                geometryMap(definition, geometries);
                sub.model = geometries.get("main");
                if (sub.model == null) throw new IOException("MXC sub-target has no main geometry");
                animations(definition, sub.animationFiles, sub.animationControllerFiles, main, arm);
                textures(skins, sub.textures);
                (kind == 3 ? model.projectiles : model.vehicles).put(id, sub);
            }
            if (main != null) RoamingFieldsClosure.requireSelf(id, declaredFields, main, arm);
        }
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
        Map<String, Integer> boneIndices = new HashMap<>();
        MixelMessage properties = source.message(2);
        geometry.textureHeight = properties.scalar(1);
        geometry.textureWidth = properties.scalar(2);
        List<MixelMessage> cubes = MixelMessage.read(source.bytes(3))
            .messages(1);
        int cubeIndex = 0;
        for (MixelMessage item : source.messages(1)) {
            RawBone bone = new RawBone();
            bone.name = item.text(1);
            bone.parentName = item.text(2);
            if (bone.name.isEmpty() || boneIndices.putIfAbsent(bone.name, geometry.bones.size()) != null)
                throw new IOException("Invalid MXC bone name");
            bone.pivot = vector(item.floats(3));
            bone.rotation = vector(item.floats(4));
            int count = item.integer(6);
            if (count > cubes.size() - cubeIndex) throw new IOException("MXC bone cube range overflow");
            for (int i = 0; i < count; i++) bone.cubes.add(cube(cubes.get(cubeIndex++)));
            geometry.bones.add(bone);
        }
        if (cubeIndex != cubes.size()) throw new IOException("Unclaimed MXC cubes");
        validateBoneHierarchy(geometry.bones, boneIndices);
        return geometry;
    }

    // Native modules/gfx/src/bake/baked_model.cc:92-125,149-181 and PhysicsBindPose.java:44-99.
    // A bone has at most one parent, so walking from every root visits each reachable bone once.
    // The 1.7 reader needs only the count. Keep the original order of bones and their cube ranges.
    private static void validateBoneHierarchy(List<RawBone> bones, Map<String, Integer> indices) throws IOException {
        int size = bones.size();
        int[] firstChild = new int[size];
        int[] nextSibling = new int[size];
        int[] queue = new int[size];
        Arrays.fill(firstChild, -1);
        int reached = 0;
        for (int i = 0; i < size; i++) {
            String name = bones.get(i).parentName;
            if (name.isEmpty()) {
                queue[reached++] = i;
            } else {
                Integer parent = indices.get(name);
                if (parent == null) throw new IOException("MXC bone parent missing");
                nextSibling[i] = firstChild[parent];
                firstChild[parent] = i;
            }
        }
        for (int i = 0; i < reached; i++) {
            for (int child = firstChild[queue[i]]; child >= 0; child = nextSibling[child]) {
                queue[reached++] = child;
            }
        }
        if (reached != size) throw new IOException("MXC bone hierarchy cycle");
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
            float timestamp = item.scalar(1) / 20;
            int easing = item.integer(2);
            if (easing > 2) throw new IOException("Unknown MXC easing");
            Object[] pre = animationVector(item, 3, fields);
            boolean separatePost = item.has(4);
            RawKeyframe frame = new RawKeyframe(pre, separatePost ? animationVector(item, 4, fields) : pre);
            frame.timestamp = timestamp;
            frame.interpolationMode = easing == 2 ? 2 : 0;
            frame.hasPreData = separatePost;
            values.add(frame);
        }
        // BakedAnimationMapper.java:79-115 uses stable numeric order even for unordered containers.
        values.sort(Comparator.comparingDouble(frame -> frame.timestamp));
    }

    // Vector3v.java:24-41 and AnimationBuilder.java:106-116 emit either one or three components per side.
    private static Object[] animationVector(MixelMessage source, int id, Set<String> fields) throws IOException {
        Object[] values = source.expressionVector(id);
        for (int i = 0; i < values.length; i++) {
            if (values[i] instanceof MixelMessage value) values[i] = expression(value, fields);
        }
        return values;
    }

    // AssetFileView.java:109-124. A texture owns its optional normal and specular components.
    private void textures(Map<String, Texture> source, Map<String, RawTexture> textures) throws IOException {
        for (var entry : source.entrySet()) {
            String name = entry.getKey();
            var set = entry.getValue();
            RawTexture texture = texture(container, name, set.uv());
            if (set.normal() != null) component(texture, set.normal(), 1);
            if (set.specular() != null) component(texture, set.specular(), 2);
            textures.put(name, texture);
        }
    }

    private void component(RawTexture texture, Image image, int role) throws IOException {
        RawTexture component = texture(container, texture.name, image);
        RawTexture.SubTexture sub = new RawTexture.SubTexture();
        sub.specularType = role;
        sub.width = component.width;
        sub.height = component.height;
        sub.imageFormat = component.imageFormat;
        sub.data = component.data;
        texture.subTextures.add(sub);
    }

    private static RawTexture texture(MxcContainer container, String name, Image image) throws IOException {
        RawTexture value = new RawTexture();
        value.name = name;
        value.sourceFileName = name.endsWith(".png") ? name : name + ".png";
        value.width = image.width();
        value.height = image.height();
        if (image.frames() > 1 || value.width <= 0
            || value.height <= 0
            || (long) value.width * value.height > 64L * 1024 * 1024)
            throw new IOException("Unsupported MXC image dimensions/frames");
        int blobId = image.blobId();
        String chunkName = MxcContainer.blobName(blobId);
        String encoding = container.chunkInfo(chunkName)
            .encoding();
        String format = image.format()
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
            default -> throw new IOException("Unsupported MXC image format " + image.format());
        };
        value.data = "ZTX".equals(format) ? container.ztxImage(chunkName, value.width, value.height)
            .rgba() : container.blob(blobId);
        if (value.imageFormat == -1 && value.data.length != (long) value.width * value.height * 4)
            throw new IOException("MXC RGBA size mismatch");
        return value;
    }

    static RawImage image(MxcContainer container, String name, Image descriptor) throws IOException {
        RawTexture texture = texture(container, name, descriptor);
        RawImage image = new RawImage();
        image.name = name;
        image.width = texture.width;
        image.height = texture.height;
        image.format = texture.imageFormat;
        image.data = texture.data;
        return image;
    }

    private void metadata(MixelMessage source, boolean includePresentation) throws IOException {
        model.metadata.declared = true;
        model.metadata.name = source.text(1);
        model.metadata.tips = source.text(2);
        model.metadata.licenseType = source.message(3)
            .text(1);
        model.metadata.licenseDescription = source.message(3)
            .text(2);
        pairs(source, 5, model.metadata.links);
        for (int i = 0; i < view.authors.size(); i++) {
            var descriptor = view.authors.get(i);
            var entry = parsed.authors.get(i);
            RawMetadata.Author author = new RawMetadata.Author();
            author.name = descriptor.name();
            author.role = entry.text(2);
            author.comment = entry.text(4);
            pairs(entry, 3, author.contacts);
            if (includePresentation && descriptor.avatar() != null)
                author.avatarImage = image(container, author.name, descriptor.avatar());
            model.metadata.authors.add(author);
        }
    }

    private void settings(MixelMessage source, Set<String> shared, boolean includePresentation) throws IOException {
        pairs(source, 1, model.properties.extraAnimations);
        // ModelManifestLookup.java:21-28. An absent field means each target chooses its own first
        // texture. RawProperties' legacy initial value "default" is itself a valid explicit name.
        model.properties.defaultTexture = source.text(4);
        model.properties.previewAnimation = source.text(5);
        model.properties.disablePreviewRotation = source.number(6) != 0;
        if (includePresentation && view.foreground != null)
            model.properties.backgroundImages.add(image(container, "gui_foreground", view.foreground));
        if (includePresentation && view.background != null)
            model.properties.backgroundImages.add(image(container, "gui_background", view.background));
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

    private void common(Set<String> shared, boolean complete) throws IOException {
        if (view.strings != 0) for (MixelMessage function : MixelMessage.read(container.blob(view.strings))
            .messages(1)) {
                String name = function.text(1);
                String text = PortableMolang.function(function.message(2), shared, name);
                model.functionFiles.put(name, new RawDataFile("", text.getBytes(StandardCharsets.UTF_8)));
            }
        if (view.sounds.isEmpty()) return;
        if (complete) {
            // TargetSoundResources.java:61-84. ModelManifestLookup.readSounds interns matching media
            // descriptors in this manifest. Materialize and validate each complete 1.7 stream once.
            var files = new IdentityHashMap<Sound, RawSoundFile>();
            for (var entry : view.sounds.entrySet()) {
                var sound = entry.getValue();
                var file = files.get(sound);
                if (file == null) {
                    file = completeSound(container, sound);
                    files.put(sound, file);
                }
                model.soundFiles.put(entry.getKey(), file);
            }
            return;
        }
        // TargetSoundResources.java:55-86. The container retains verified first chunks. Aliases with
        // identical locators and descriptors share one validation, and no truncated file is published.
        for (var sound : new HashSet<>(view.sounds.values())) {
            byte[] first = container.blob(
                sound.chunkIds()
                    .get(0));
            OpusPcmStream.validatePrefix(sound.head(), first, sound.channels(), sound.frames());
        }
    }

    // SoundMedia.java:43-90,125-151. Only the complete 1.7 audio representation flattens the verified
    // direct chunks. Keep their original identifiers and validate the declared timeline before use.
    private static RawSoundFile completeSound(MxcContainer container, Sound sound) throws IOException {
        List<RawSoundFile.Chunk> layout = new ArrayList<>();
        byte[] head = sound.head();
        long length = head.length;
        for (int id : sound.chunkIds()) {
            int size = container.chunkInfo(MxcContainer.blobName(id))
                .size();
            length += size;
            if (length > 128L * 1024 * 1024) throw new IOException("MXC sound size limit");
            layout.add(new RawSoundFile.Chunk(id, size));
        }
        byte[] encoded = Arrays.copyOf(head, (int) length);
        int offset = head.length;
        for (int id : sound.chunkIds()) {
            byte[] part = container.blob(id);
            System.arraycopy(part, 0, encoded, offset, part.length);
            offset += part.length;
        }
        var admission = SupportedAudioProbe.admit(
            ByteBuffer.wrap(encoded),
            SupportedAudioProbe.Encoding.OGG_OPUS,
            sound.channels(),
            48_000,
            sound.frames());
        if (!admission.playable()) throw new IOException("Invalid MXC sound: " + admission.diagnostic());
        return new RawSoundFile("", encoded, layout);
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

    static byte[] namedImage(MxcContainer container, String name) throws IOException {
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
}
