package com.fox.ysmu.model.resource;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import javax.imageio.ImageIO;

import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawMetadata.Author;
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
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawEntry;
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
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawTexture.SubTexture;

import io.netty.buffer.Unpooled;
import rip.ysm.imagestream.avif.AvifDecoder;
import rip.ysm.imagestream.jpeg.JpegDecoder;
import rip.ysm.imagestream.webp.WebpDecoder;
import rip.ysm.security.YSMByteBuf;

/**
 * Real .ysm plaintext reader. Authority: native modules/legacy/src/v3/container/decoder.cc,
 * reached by dev-1.20 NativeLegacyImporter.java:49-60. YSMU sync has its own layout.
 * Detailed references and port boundaries: docs/BINARY_DESERIALIZER_REVIEW.md.
 */
final class HistoricalYsmDecoder {

    private static final int COLLECTION_LIMIT = 1_048_576;
    private final HistoricalByteBuf reader;
    private final int format;
    private final RawYsmModel model = new RawYsmModel();
    private int collectionEntries;

    HistoricalYsmDecoder(byte[] data) {
        reader = new HistoricalByteBuf(data);
        try {
            format = (int) reader.readDword();
            // decoder.cc:1786-1795: unsupported versions have no known layout.
            if (format < 1 || format > 32) throw new UnsupportedOperationException(
                "Unsupported YSM binary format: " + Integer.toUnsignedString(format));
            model.formatVersion = format;
            model.properties.originVer = ModelOriginVersion.toModVersion(ModelOriginVersion.LEGACY);
            model.properties.defaultTexture = "";
        } catch (RuntimeException | Error failure) {
            reader.close();
            throw failure;
        }
    }

    YSMByteBuf reader() {
        return reader;
    }

    int format() {
        return format;
    }

    RawYsmModel model() {
        return model;
    }

    static String animationKey(int type) {
        // Native conversion/projector.cc:486-515 also assigns the historical SWEM domain (8).
        return type == 8 ? "swem" : YSMFolderDeserializer.getAnimKeyFromType(type);
    }

    void decode() {
        if (format < 19) legacy();
        else modern();
        // decoder.cc:1755-1781: model identity, unlike source hashes, is hexadecimal.
        String hash = model.properties.sha256;
        if (!hash.matches("[0-9a-fA-F]{32}")) throw invalid("Model hash is not 32 hexadecimal characters");
    }

    void finish(RawYsmModel target) {
        // decoder.cc:1567-1572,1266-1271: timestamp is INSIDE the optional export record.
        target.footer.unkInt1 = 0;
        if (format >= 6 && optional()) {
            target.footer.unkInt1 = 1;
            target.footer.rand = reader.readString();
            target.footer.time = reader.readVarLong();
            target.footer.extra = reader.readString();
        }
        if (format >= 19) target.footer.orderInfo = reader.readString();
        if (reader.getRawBuf()
            .isReadable()) throw invalid("Trailing plaintext bytes");
    }

    private void legacy() {
        // decoder.cc:1352-1573: versions 1..18 share the legacy family.
        for (int i = count(); i > 0; i--) range(1, 3, "feature");
        Map<Integer, RawGeometry> geos = map(() -> range(1, 3, "model type"), () -> optional() ? geometry() : null);
        Map<Integer, RawAnimationFile> animations = map(
            () -> range(1, 11, "animation type"),
            () -> optional() ? animations() : null);
        List<RawAnimationControllerFile> controllers = new ArrayList<>();
        if (format >= 10) {
            for (int i = count(); i > 0; i--) controllers.add(optional() ? controller() : null);
            Map<String, String> hashes = stringMap();
            if (hashes.size() != controllers.size()) throw invalid("Controller names do not match values");
            int index = 0;
            for (Map.Entry<String, String> hash : hashes.entrySet()) {
                RawAnimationControllerFile file = controllers.get(index++);
                if (file == null) continue;
                file.name = hash.getKey();
                file.hash = hash.getValue();
                model.mainEntity.animationControllerFiles.add(file);
            }
        }
        Map<String, RawTexture> textures = map(reader::readString, () -> {
            if (format < 3 && !optional()) throw invalid("Legacy texture is null");
            RawTexture texture = texture(false, true);
            if (format >= 3) pbr(texture, false, true);
            return texture;
        });
        if (format >= 11) {
            sounds(false);
            Map<String, String> hashes = stringMap();
            model.soundFiles.forEach((name, data) -> data.hash = hashes.getOrDefault(name, ""));
        }
        if (format >= 16) {
            Map<String, String> functions = stringMap(), hashes = stringMap();
            functions.forEach(
                (name, data) -> model.functionFiles
                    .put(name, new RawDataFile(hashes.getOrDefault(name, ""), data.getBytes(StandardCharsets.UTF_8))));
        }
        if (format >= 18) {
            Map<String, Map<String, String>> languages = map(reader::readString, this::stringMap);
            Map<String, String> hashes = stringMap();
            languages.forEach(
                (name, data) -> model.languageFiles
                    .put(name, new RawLanguageFile(hashes.getOrDefault(name, ""), data)));
        }
        Map<String, RawImage> avatars = format >= 4 ? map(reader::readString, () -> image(true)) : Map.of();
        Map<Integer, String> geoHashes = map(() -> range(1, 3, "model hash type"), reader::readString);
        Map<Integer, String> animationHashes = map(() -> range(1, 11, "animation hash type"), reader::readString);
        Map<String, RawTexture> textureHashes = map(reader::readString, () -> {
            RawTexture hash = new RawTexture();
            hash.hash = reader.readString();
            if (format >= 3) {
                Map<Integer, String> hashes = map(reader::readVarInt, reader::readString);
                hashes.forEach((type, value) -> {
                    RawTexture.SubTexture sub = new RawTexture.SubTexture();
                    sub.specularType = type;
                    sub.hash = value;
                    hash.subTextures.add(sub);
                });
            }
            return hash;
        });
        model.properties.sha256 = reader.readString();
        boolean hasInfo = format >= 2 && optional();
        if (hasInfo) {
            model.metadata = optional() ? metadata() : new RawMetadata();
            properties();
        }
        // decoder.cc:1585-1672: absent optional assets and absent hashes are valid.
        geos.forEach((type, geo) -> {
            if (geo != null) {
                geo.modelType = type;
                geo.sha256 = geoHashes.getOrDefault(type, "");
                assignGeometry(geo);
            } else if (type == 3) arrow();
        });
        animations.forEach((type, animation) -> {
            if (animation == null) return;
            animation.animType = type;
            animation.fileHash = animationHashes.getOrDefault(type, "");
            if (type == 5) arrow().animationFiles.put("arrow", animation);
            else model.mainEntity.animationFiles.put(animationKey(type), animation);
        });
        textures.forEach((rawName, texture) -> {
            String name = legacyTextureName(rawName);
            texture.name = name;
            RawTexture hashes = textureHashes.get(name);
            if (hashes == null && format == 1) {
                for (Map.Entry<String, RawTexture> entry : textureHashes.entrySet()) {
                    if (legacyTextureName(entry.getKey()).equals(name)) {
                        hashes = entry.getValue();
                        break;
                    }
                }
            }
            if (hashes != null) {
                texture.hash = hashes.hash;
                for (RawTexture.SubTexture sub : texture.subTextures) {
                    for (RawTexture.SubTexture hash : hashes.subTextures)
                        if (hash.specularType == sub.specularType) sub.hash = hash.hash;
                }
            }
            if (name.equals("/ARROW\\")) arrow().textures.put(name, texture);
            else unique(model.mainEntity.textures, name, texture);
        });
        if (!hasInfo) legacyInfo(model.mainEntity.mainModel);
        avatars(avatars);
    }

    private String legacyTextureName(String name) {
        if (format != 1) return name;
        if (name.equals("arrow.png")) return "/ARROW\\";
        return name.endsWith(".png") ? name.substring(0, name.length() - 4) : name;
    }

    private RawSubEntity arrow() {
        return model.projectiles.computeIfAbsent("minecraft:arrow", key -> {
            RawSubEntity arrow = new RawSubEntity();
            arrow.identifier = key;
            arrow.matchIds = new String[] { "arrow" };
            return arrow;
        });
    }

    private void modern() {
        sounds(true);
        model.functionFiles.putAll(
            map(
                reader::readString,
                () -> new RawDataFile(
                    reader.readString(),
                    reader.readString()
                        .getBytes(StandardCharsets.UTF_8))));
        model.languageFiles
            .putAll(map(reader::readString, () -> new RawLanguageFile(reader.readString(), stringMap())));
        if (format >= 27) {
            replacements(model.vehicles, "Vehicle");
            replacements(model.projectiles, "Projectile");
        } else {
            // decoder.cc:1225-1257: named projectiles precede the v21+ vehicle map.
            replacements(model.projectiles, "Projectile");
            if (format >= 21) replacements(model.vehicles, "Vehicle");
        }
        if (optional()) {
            Map<Integer, RawAnimationFile> animations = map(reader::readVarInt, () -> {
                String hash = reader.readString();
                RawAnimationFile file = animations();
                file.fileHash = hash;
                return file;
            });
            animations.forEach((type, file) -> {
                file.animType = type;
                if (!((type >= 1 && type <= 4) || (type >= 6 && type <= 13)))
                    throw invalid("Unknown player animation type: " + type);
                unique(model.mainEntity.animationFiles, animationKey(type), file);
            });
            Map<String, RawAnimationControllerFile> controllers = map(reader::readString, () -> {
                String hash = reader.readString();
                RawAnimationControllerFile file = controller();
                file.hash = hash;
                return file;
            });
            controllers.forEach((name, file) -> {
                file.name = name;
                model.mainEntity.animationControllerFiles.add(file);
            });
            Map<String, RawTexture> textures = map(reader::readString, () -> {
                RawTexture texture = texture(true, false);
                pbr(texture, true, false);
                return texture;
            });
            textures.forEach((name, texture) -> {
                texture.name = name;
                model.mainEntity.textures.put(name, texture);
            });
            Map<Integer, RawGeometry> geos = map(reader::readVarInt, () -> {
                String hash = reader.readString();
                RawGeometry geo = geometry();
                geo.sha256 = hash;
                return geo;
            });
            geos.forEach((type, geo) -> {
                geo.modelType = type;
                assignGeometry(geo);
            });
        }
        model.properties.sha256 = reader.readString();
        model.metadata = optional() ? metadata() : new RawMetadata();
        properties();
        avatars(map(reader::readString, () -> image(false)));
        if (format >= 20) {
            Map<String, RawImage> images = map(reader::readString, () -> image(false));
            images.forEach((name, image) -> {
                if (!Set.of("gui_foreground", "gui_background", "thumb-button", "thumb-icon")
                    .contains(name)) throw invalid("GUI image has no target role: " + name);
                image.name = name;
                model.properties.backgroundImages.add(image);
            });
        }
        if (format >= 27) {
            int origin = reader.readVarInt();
            model.properties.originVer = ModelOriginVersion.toModVersion(origin);
            model.footer.version = origin;
        }
    }

    private void replacements(Map<String, RawSubEntity> target, String category) {
        Set<String> sourceNames = new HashSet<>();
        for (int i = 0, size = count(); i < size; i++) {
            RawSubEntity sub = new RawSubEntity();
            String name = format <= 26 ? reader.readString() : category + "_" + i;
            if (!sourceNames.add(name)) throw invalid("Duplicate replacement name: " + name);
            if (optional()) {
                String hash = reader.readString();
                RawAnimationFile file = animations();
                file.fileHash = hash;
                sub.animationFiles.put(category, file);
            }
            if (format >= 22 && optional()) {
                String hash = reader.readString();
                RawAnimationControllerFile file = controller();
                file.hash = hash;
                sub.animationControllerFiles.add(file);
            }
            RawTexture texture = texture(true, false);
            texture.name = "base_texture_" + i;
            pbr(texture, true, false);
            sub.textures.put(texture.name, texture);
            String hash = reader.readString();
            sub.model = geometry();
            sub.model.sha256 = hash;
            sub.matchIds = format >= 27 ? strings().toArray(new String[0]) : new String[] { name };
            sub.identifier = name;
            target.put(name, sub);
        }
    }

    private RawGeometry geometry() {
        // decoder.cc:390-491: v5 stores quads directly, followed by a global cube count.
        RawGeometry geo = new RawGeometry();
        for (int i = count(65_536); i > 0; i--) {
            RawBone bone = new RawBone();
            bone.parentName = reader.readString();
            for (int j = count(); j > 0; j--) {
                RawCube cube = new RawCube();
                int faces = format == 5 ? 1 : count(6);
                for (int k = 0; k < faces; k++) {
                    RawFace face = new RawFace();
                    face.normal = vector();
                    for (int v = 0; v < 4; v++) {
                        face.positions[v] = vector();
                        face.u[v] = reader.readFloat();
                        face.v[v] = reader.readFloat();
                    }
                    cube.faces.add(face);
                }
                if (format != 5) {
                    cube.unkInt1 = bool() ? 1 : 0;
                    cube.unkInt2 = bool() ? 1 : 0;
                    cube.unkInt3 = bool() ? 1 : 0;
                }
                bone.cubes.add(cube);
            }
            bone.name = reader.readString();
            bone.unkPad1 = bool() ? 1 : 0;
            bone.unkPad2 = bool() ? 1 : 0;
            bone.unkPad3 = bool() ? 1 : 0;
            bone.unkPad4 = bool() ? 1 : 0;
            bone.unkPad5 = bool() ? 1 : 0;
            bone.pivot = vector();
            bone.rotation = vector();
            geo.bones.add(bone);
        }
        geo.identifier = reader.readString();
        geo.textureHeight = reader.readFloat();
        geo.textureWidth = reader.readFloat();
        geo.visibleBoundsHeight = reader.readFloat();
        geo.visibleBoundsWidth = reader.readFloat();
        int offsets = count();
        if (offsets > reader.getRawBuf()
            .readableBytes() / 4) throw invalid("Truncated visible bounds offset");
        geo.visibleBoundsOffset = new float[offsets];
        for (int i = 0; i < offsets; i++) geo.visibleBoundsOffset[i] = reader.readFloat();
        geo.unkFloat1 = reader.readFloat();
        geo.unkFloat2 = reader.readFloat();
        if (optional()) {
            geo.extraInfo = new RawMetadata();
            geo.extraInfo.name = reader.readString();
            geo.extraInfo.tips = reader.readString();
            geo.extraAnimationNames.addAll(strings());
            for (String name : strings()) {
                RawMetadata.Author author = new RawMetadata.Author();
                author.name = name;
                geo.extraInfo.authors.add(author);
            }
            geo.extraInfo.licenseType = reader.readString();
            geo.extraInfoFree = bool();
        }
        geo.scriptVariables.putAll(stringMap());
        geo.initialize.addAll(strings());
        geo.preAnimation.addAll(strings());
        if (format == 5) geo.v5GlobalCubeCount = reader.readVarInt();
        return geo;
    }

    private void legacyInfo(RawGeometry main) {
        // decoder.cc:1706-1743: only MAIN extra_info supplies metadata, never arm/arrow.
        if (main != null) {
            model.properties.heightScale = main.unkFloat1;
            model.properties.widthScale = main.unkFloat2;
        }
        if (!model.mainEntity.textures.isEmpty()) model.properties.defaultTexture = model.mainEntity.textures.keySet()
            .iterator()
            .next();
        if (main != null && main.extraInfo != null) {
            model.metadata = main.extraInfo;
            model.properties.isFree = main.extraInfoFree;
            for (int i = 0; i < main.extraAnimationNames.size(); i++)
                model.properties.extraAnimations.put("extra" + i, main.extraAnimationNames.get(i));
        } else for (int i = 0; i < 8; i++) model.properties.extraAnimations.put("extra" + i, "");
    }

    private RawMetadata metadata() {
        RawMetadata meta = new RawMetadata();
        meta.name = reader.readString();
        meta.tips = reader.readString();
        meta.licenseType = reader.readString();
        meta.licenseDescription = reader.readString();
        for (int i = count(); i > 0; i--) {
            RawMetadata.Author author = new RawMetadata.Author();
            author.name = reader.readString();
            author.role = reader.readString();
            author.contacts.putAll(stringMap());
            author.comment = reader.readString();
            meta.authors.add(author);
        }
        meta.links.putAll(stringMap());
        return meta;
    }

    private void properties() {
        // decoder.cc:961-1002: actual property order is HEIGHT, WIDTH.
        model.properties.heightScale = reader.readFloat();
        model.properties.widthScale = reader.readFloat();
        model.properties.extraAnimations.putAll(stringMap());
        if (format >= 12) {
            for (int i = count(); i > 0; i--) {
                ExtraAnimationButton button = new ExtraAnimationButton();
                button.id = reader.readString();
                button.name = reader.readString();
                button.sound = reader.readString();
                for (int j = count(); j > 0; j--) {
                    ConfigForm form = new ConfigForm();
                    form.type = reader.readString();
                    form.title = reader.readString();
                    form.description = reader.readString();
                    form.defaultValue = reader.readString();
                    form.step = reader.readFloat();
                    form.min = reader.readFloat();
                    form.max = reader.readFloat();
                    form.labels.putAll(stringMap());
                    button.forms.add(form);
                }
                model.properties.extraAnimationButtons.add(button);
            }
            for (int i = count(); i > 0; i--) {
                ExtraAnimationClassify classify = new ExtraAnimationClassify();
                classify.id = reader.readString();
                classify.extras.putAll(stringMap());
                model.properties.extraAnimationClassifies.add(classify);
            }
        }
        model.properties.defaultTexture = reader.readString();
        model.properties.previewAnimation = reader.readString();
        model.properties.isFree = bool();
        if (format >= 8) model.properties.renderLayersFirst = bool();
        if (format >= 13) model.properties.allCutout = bool();
        if (format >= 14) model.properties.disablePreviewRotation = bool();
        if (format >= 17) model.properties.guiNoLighting = bool();
        if (format >= 32) model.properties.mergeMultilineExpr = bool();
        if (format >= 20) {
            model.properties.guiForeground = reader.readString();
            model.properties.guiBackground = reader.readString();
        }
    }

    private void avatars(Map<String, RawImage> avatars) {
        // conversion/projector.cc:997-1017: exact author name; unmatched avatars are rejected.
        Set<String> used = new HashSet<>();
        for (RawMetadata.Author author : model.metadata.authors) {
            RawImage image = avatars.get(author.name);
            if (image != null) {
                image.name = author.name;
                author.avatar = image.name;
                author.avatarImage = image;
                used.add(author.name);
            }
        }
        if (used.size() != avatars.size()) throw invalid("Author avatar has no matching author");
    }

    private RawAnimationFile animations() {
        // decoder.cc:495-599: every optional Molang value has its own tag and payload.
        RawAnimationFile file = new RawAnimationFile();
        for (int i = count(); i > 0; i--) {
            RawAnimation anim = new RawAnimation();
            anim.name = reader.readString();
            anim.length = reader.readFloat() / 20f;
            anim.loopMode = reader.readVarInt();
            if (format >= 10) {
                anim.startDelay = optionalMolang();
                anim.loopDelay = optionalMolang();
                anim.blendWeight = optional() ? activeMolang() : null;
                if (optional()) anim.overridePrevious = bool();
            }
            for (int j = count(); j > 0; j--) {
                RawBoneAnimation bone = new RawBoneAnimation();
                bone.boneName = reader.readString();
                channel(bone.rotation);
                channel(bone.position);
                channel(bone.scale);
                anim.boneAnimations.add(bone);
            }
            for (int j = count(); j > 0; j--) {
                RawTimelineEvent event = new RawTimelineEvent();
                event.events.addAll(strings());
                event.timestamp = reader.readFloat() / 20f;
                anim.timelineEvents.add(event);
            }
            if (format >= 11) {
                for (int j = count(); j > 0; j--) {
                    RawSoundEffect sound = new RawSoundEffect();
                    sound.effectName = reader.readString();
                    sound.timestamp = reader.readFloat() / 20f;
                    anim.soundEffects.add(sound);
                }
            }
            unique(file.animations, anim.name, anim);
        }
        return file;
    }

    private void channel(List<RawKeyframe> channel) {
        for (int i = count(); i > 0; i--) {
            RawKeyframe frame = new RawKeyframe();
            frame.timestamp = reader.readFloat() / 20f;
            frame.interpolationMode = reader.readVarInt();
            Object[] first = { activeMolang(), activeMolang(), activeMolang() };
            frame.hasPreData = optional();
            if (frame.hasPreData) {
                frame.preData = first;
                frame.postData = new Object[] { activeMolang(), activeMolang(), activeMolang() };
            } else frame.postData = first;
            channel.add(frame);
        }
    }

    private Object optionalMolang() {
        return optional() ? molang() : null;
    }

    private Object activeMolang() {
        Object value = molang();
        // conversion/projector.cc:206-234: none cannot be projected into an active pose expression.
        if (value == null) throw invalid("Legacy Molang value has no active variant");
        return value;
    }

    private Object molang() {
        return switch (reader.readVarInt()) {
            case 0 -> null;
            case 1 -> reader.readFloat();
            case 2 -> reader.readString();
            default -> throw invalid("Unknown Molang value type");
        };
    }

    private RawAnimationControllerFile controller() {
        // decoder.cc:614-695: v10..14 have an untagged float; sound_effects starts at v28.
        RawAnimationControllerFile file = new RawAnimationControllerFile();
        Map<String, RawAnimationController> controllers = map(reader::readString, () -> {
            RawAnimationController controller = new RawAnimationController();
            controller.initialState = reader.readString();
            Map<String, RawControllerState> states = map(reader::readString, () -> {
                RawControllerState state = new RawControllerState();
                for (int i = count(); i > 0; i--)
                    state.animationEntries.add(new RawEntry(reader.readString(), reader.readString()));
                for (RawEntry entry : state.animationEntries) state.animations.put(entry.name, entry.value);
                for (int i = count(); i > 0; i--)
                    state.transitionEntries.add(new RawEntry(reader.readString(), reader.readString()));
                for (RawEntry entry : state.transitionEntries) state.transitions.put(entry.name, entry.value);
                state.onEntry.addAll(strings());
                state.onExit.addAll(strings());
                if (format < 15 || optional()) state.blendTransitionValue = reader.readFloat();
                else state.blendTransitions.putAll(map(reader::readFloat, reader::readFloat));
                state.blendViaShortestPath = bool();
                if (format >= 28) state.soundEffects.addAll(strings());
                return state;
            });
            states.forEach((name, state) -> {
                state.name = name;
                controller.states.add(state);
            });
            return controller;
        });
        controllers.forEach((name, controller) -> {
            controller.animationName = name;
            file.controllers.put(name, controller);
        });
        return file;
    }

    private void sounds(boolean hashed) {
        // decoder.cc:775-844: unknown audio is omitted; damaged supported Ogg rejects the model.
        for (int i = count(); i > 0; i--) {
            String name = reader.readString(), hash = hashed ? reader.readString() : "";
            byte[] data = reader.bytes(4 * 1024 * 1024);
            SupportedAudioProbe.Inspection inspection = SupportedAudioProbe.inspect(ByteBuffer.wrap(data));
            if (inspection.disposition() == SupportedAudioProbe.Disposition.CORRUPT_SUPPORTED)
                throw invalid("Corrupt supported Ogg: " + inspection.diagnostic());
            if (inspection.playable()) unique(model.soundFiles, name, new RawDataFile(hash, data));
        }
    }

    private RawTexture texture(boolean hashed, boolean legacy) {
        RawTexture texture = new RawTexture();
        if (hashed) texture.hash = reader.readString();
        texture.data = reader.readByteArray();
        texture.width = reader.readVarInt();
        texture.height = reader.readVarInt();
        texture.imageFormat = !legacy && format >= 23 ? range(1, 5, "image encoding") : -1;
        texture.unknownFlag = !legacy && format >= 23 ? reader.readVarInt() : 1;
        validateImage(texture.data, texture.width, texture.height, texture.imageFormat, texture.unknownFlag);
        if (texture.imageFormat == 1) texture.imageFormat = -1;
        return texture;
    }

    private void pbr(RawTexture texture, boolean hashed, boolean legacy) {
        Map<Integer, RawTexture> pbr = map(reader::readVarInt, () -> texture(hashed, legacy));
        pbr.forEach((type, image) -> {
            RawTexture.SubTexture sub = new RawTexture.SubTexture();
            sub.specularType = type;
            sub.hash = image.hash;
            sub.data = image.data;
            sub.width = image.width;
            sub.height = image.height;
            sub.imageFormat = image.imageFormat;
            sub.unknownFlag = image.unknownFlag;
            texture.subTextures.add(sub);
        });
    }

    private RawImage image(boolean legacy) {
        RawImage image = new RawImage();
        image.data = reader.readByteArray();
        image.width = reader.readVarInt();
        image.height = reader.readVarInt();
        image.format = !legacy && format >= 23 ? range(1, 5, "image encoding") : -1;
        image.unknownFlag = !legacy && format >= 23 ? reader.readVarInt() : 1;
        validateImage(image.data, image.width, image.height, image.format, image.unknownFlag);
        if (image.format == 1) image.format = -1;
        return image;
    }

    private void validateImage(byte[] data, int width, int height, int encoding, int frames) {
        // native v3/container/image.cc:59-98. Codec implementations are the existing Java port's.
        if (width <= 0 || height <= 0 || width > 4096 || height > 4096 || frames != 1)
            throw invalid("Invalid historical image dimensions or frame count");
        if (encoding == -1 || encoding == 1) {
            if ((long) width * height * 4 != data.length) throw invalid("Inconsistent RGBA image length");
            return;
        }
        if (YSMFolderDeserializer.detectFormat(data) != encoding) throw invalid("Inconsistent image encoding");
        try {
            BufferedImage image = switch (encoding) {
                case 2 -> ImageIO.read(new ByteArrayInputStream(data));
                case 3 -> new JpegDecoder().read(data);
                case 4 -> new WebpDecoder().read(data);
                case 5 -> new AvifDecoder().read(data);
                default -> null;
            };
            if (image == null || image.getWidth() != width || image.getHeight() != height)
                throw invalid("Inconsistent encoded image dimensions");
        } catch (Exception failure) {
            throw new IllegalArgumentException("Historical image cannot be decoded", failure);
        }
    }

    private void assignGeometry(RawGeometry geo) {
        switch (geo.modelType) {
            case 1 -> model.mainEntity.mainModel = geo;
            case 2 -> model.mainEntity.armModel = geo;
            case 3 -> {
                if (format >= 19) throw invalid("Unknown player model type: 3");
                arrow().model = geo;
            }
            default -> throw invalid("Unknown model type: " + geo.modelType);
        }
    }

    private float[] vector() {
        return new float[] { reader.readFloat(), reader.readFloat(), reader.readFloat() };
    }

    private int range(int min, int max, String field) {
        int value = reader.readVarInt();
        if (value < min || value > max) throw invalid("Unknown " + field + ": " + value);
        return value;
    }

    private boolean optional() {
        return range(0, 1, "optional tag") != 0;
    }

    private boolean bool() {
        int value = reader.readByte() & 255;
        if (value > 1) throw invalid("Invalid boolean");
        return value != 0;
    }

    private int count() {
        return count(COLLECTION_LIMIT);
    }

    private int count(int limit) {
        int count = reader.readVarInt();
        if (count < 0 || count > limit || count > COLLECTION_LIMIT - collectionEntries)
            throw invalid("Collection exceeds limit");
        collectionEntries += count;
        return count;
    }

    private List<String> strings() {
        List<String> values = new ArrayList<>();
        for (int i = count(); i > 0; i--) values.add(reader.readString());
        return values;
    }

    private Map<String, String> stringMap() {
        return map(reader::readString, reader::readString);
    }

    private <K, V> Map<K, V> map(Supplier<K> keyReader, Supplier<V> valueReader) {
        Map<K, V> values = new LinkedHashMap<>();
        for (int i = count(); i > 0; i--) {
            K key = keyReader.get();
            if (values.containsKey(key)) throw invalid("Duplicate map key: " + key);
            values.put(key, valueReader.get());
        }
        return values;
    }

    private <K, V> void unique(Map<K, V> values, K key, V value) {
        if (values.containsKey(key)) throw invalid("Duplicate target key: " + key);
        values.put(key, value);
    }

    private IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message + " (format " + format + ", offset " + reader.getOffset() + ")");
    }

    /** decoder.cc:88-125,216-263: canonical bounded primitives, restricted to real files. */
    private static final class HistoricalByteBuf extends YSMByteBuf {

        HistoricalByteBuf(byte[] data) {
            super(Unpooled.wrappedBuffer(data));
        }

        @Override
        public int readVarInt() {
            return (int) varint(5, 0xF0);
        }

        @Override
        public long readVarLong() {
            return varint(10, 0xFE);
        }

        private long varint(int size, int mask) {
            long value = 0;
            for (int i = 0; i < size; i++) {
                int b = readByte() & 255;
                if (i == size - 1 && (b & mask) != 0) throw new IllegalArgumentException("Historical varint overflows");
                value |= (long) (b & 127) << (i * 7);
                if ((b & 128) == 0) {
                    if (i != 0 && b == 0) throw new IllegalArgumentException("Historical varint is not canonical");
                    return value;
                }
            }
            throw new IllegalArgumentException("Historical varint is unterminated");
        }

        byte[] bytes(int limit) {
            int length = readVarInt();
            if (length < 0 || length > limit || length > getRawBuf().readableBytes())
                throw new IllegalArgumentException("Historical byte length exceeds limit or remaining input");
            byte[] bytes = new byte[length];
            getRawBuf().readBytes(bytes);
            return bytes;
        }

        @Override
        public byte[] readByteArray() {
            return bytes(66 * 1024 * 1024);
        }

        @Override
        public String readString() {
            try {
                return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes(16 * 1024 * 1024)))
                    .toString();
            } catch (CharacterCodingException failure) {
                throw new IllegalArgumentException("Historical string is not UTF-8", failure);
            }
        }
    }
}
