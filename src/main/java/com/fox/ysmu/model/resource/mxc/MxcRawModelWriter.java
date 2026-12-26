package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import javax.annotation.Nullable;

import com.fox.ysmu.expression.frontend.MolangFrontend.SourceMode;
import com.fox.ysmu.model.preview.PreviewStore;
import com.fox.ysmu.model.resource.ModelImageConverter;
import com.fox.ysmu.model.resource.RoamingFieldsClosure;
import com.fox.ysmu.model.resource.SoundMediaGeneration;
import com.fox.ysmu.model.resource.SoundMediaGeneration.Candidate;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.ZtxImage;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.ConfigForm;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawGeometry;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawImage;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawSubEntity;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawTexture;

/**
 * RawModelAssembler.java:124-175,200-377. Assemble the admitted folder representation into a
 * mixel/character manifest. Managed imports and exports both reconstruct the independent target
 * definitions from the same 1.7 raw representation.
 */
final class MxcRawModelWriter {

    private final RawYsmModel raw;
    private final MxcContainerWriter writer;
    private final MxcProgramWriter programs;
    @Nullable
    private final MxcManagedCompiler compiler;

    MxcRawModelWriter(RawYsmModel raw, MxcContainerWriter writer) {
        this(raw, writer, new MxcProgramWriter(raw), null);
    }

    MxcRawModelWriter(RawYsmModel raw, MxcContainerWriter writer, MxcProgramWriter programs,
        @Nullable MxcManagedCompiler compiler) {
        this.raw = raw;
        this.writer = writer;
        this.programs = programs;
        this.compiler = compiler;
    }

    // RawModelAssembler.java:420-430. A managed import carries only the supplied presentation images.
    byte[] assembleManaged() throws IOException {
        return assemble(raw.previewImage, null, false);
    }

    byte[] assemble(byte[] preview, byte[] exportInfo) throws IOException {
        return assemble(raw.previewImage == null ? preview : raw.previewImage, exportInfo, true);
    }

    private byte[] assemble(byte[] preview, byte[] exportInfo, boolean export) throws IOException {
        var player = raw.mainEntity;
        if (player.mainModel == null || player.armModel == null || player.textures.isEmpty())
            throw new IOException("Export source is missing player assets");

        // RawModelAssembler.java:420-430 and ModelExporter.java:81-103. The two named images are
        // independent of the GUI images in Settings. An embedded thumbnail always wins.
        if (raw.iconImage != null) namedImage("thumb-icon", raw.iconImage);
        if (export || preview != null) namedImage("thumb-button", preview);

        var shared = new TreeSet<String>();
        byte[] functions = programs.functions(raw.functionFiles);
        for (var entry : MixelMessage.read(functions)
            .messages(1)) PortableMolang.function(entry.message(2), shared, entry.text(1));

        var info = new MxcProto();
        for (var language : raw.languageFiles.entrySet()) {
            info.message(
                1,
                new MxcProto().text(1, language.getKey())
                    .strings(2, language.getValue().data));
        }
        info.message(2, properties())
            .message(3, settings(shared));
        if (raw.metadata.declared) info.message(4, metadata());
        if (export) info.bytes(5, exportInfo);
        if (preview != null) info.number(6, raw.previewImage == null ? 2 : 1);
        if (raw.iconImage != null) info.number(7, 1);

        var targets = new MxcProto();
        targets.message(1, target("player", 1, null, shared));
        int index = 0;
        for (var sub : raw.projectiles.values()) {
            targets.message(1, target(String.format(Locale.ROOT, "projectile/%04d", index++), 3, sub, shared));
        }
        index = 0;
        for (var sub : raw.vehicles.values()) {
            targets.message(1, target(String.format(Locale.ROOT, "vehicle/%04d", index++), 4, sub, shared));
        }
        int stringsId = writer.addProtoBlob(functions);
        return installSounds(targets, info, stringsId);
    }

    // ModelInfoBuilder.java:93-109. Preserve explicit false independently of the absent tri-state.
    private MxcProto properties() {
        var p = raw.properties;
        var properties = new MxcProto().text(1, p.stableModelId)
            .flag(2, p.isFree)
            .text(3, p.originVer);
        if (p.individualExtraPlayerUpdate != null) properties.flag(4, p.individualExtraPlayerUpdate);
        if (p.individualShadowPlayerUpdate != null) properties.flag(5, p.individualShadowPlayerUpdate);
        return properties;
    }

    private MxcProto modelSettings() {
        var p = raw.properties;
        return new MxcProto().scalar(1, p.heightScale)
            .scalar(2, p.widthScale)
            .flag(3, p.renderLayersFirst)
            .flag(4, p.allCutout)
            .flag(5, p.guiNoLighting)
            .flag(6, p.mergeMultilineExpr);
    }

    // ModelInfoBuilder.java:37-90. A missing wheel list still declares eight unnamed extra slots.
    private MxcProto settings(Set<String> shared) throws IOException {
        var p = raw.properties;
        var result = new MxcProto();
        if (p.extraAnimations.isEmpty()) {
            for (int i = 0; i < 8; i++) result.message(
                1,
                new MxcProto().text(1, "extra" + i)
                    .text(2, ""));
        } else {
            result.strings(1, p.extraAnimations);
        }
        for (var button : p.extraAnimationButtons) {
            var entry = new MxcProto().text(1, button.id)
                .text(2, button.name)
                .text(3, button.sound);
            for (var form : button.forms) entry.message(4, form(form, shared));
            result.message(2, entry);
        }
        for (var category : p.extraAnimationClassifies) {
            result.message(
                3,
                new MxcProto().text(1, category.id)
                    .strings(2, category.extras));
        }
        String choice = p.defaultTexture.isEmpty() ? raw.mainEntity.textures.keySet()
            .iterator()
            .next() : p.defaultTexture;
        result.text(4, choice)
            .text(5, p.previewAnimation)
            .flag(6, p.disablePreviewRotation);
        for (var image : p.backgroundImages) {
            int field = switch (image.name) {
                case "gui_foreground" -> 7;
                case "gui_background" -> 8;
                default -> throw new IOException("Unknown GUI image " + image.name);
            };
            result.message(field, image(image));
        }
        return result;
    }

    // ModelInfoBuilder.java:164-190. Label-only radio controls have no assignment target.
    private MxcProto form(ConfigForm form, Set<String> shared) throws IOException {
        String source = form.defaultValue;
        boolean action = source.isBlank() && "radio".equals(form.type) && !form.labels.isEmpty();
        if (source.isBlank() && !action) throw new IOException("Config expression is empty: " + form.title);
        var result = new MxcProto().text(1, form.type)
            .text(2, form.title)
            .text(3, form.description)
            .bytes(4, program(action ? "0" : source, SourceMode.EXPRESSION, shared))
            .scalar(5, form.step)
            .scalar(6, form.min)
            .scalar(7, form.max);
        for (var label : form.labels.entrySet()) {
            result.message(
                8,
                new MxcProto().text(1, label.getKey())
                    .bytes(2, program(label.getValue(), SourceMode.INSTRUCTION, shared)));
        }
        return result.bytes(9, program(action ? "return;" : source + "=t.value", SourceMode.CONFIG_WRITE, shared));
    }

    private byte[] program(String source, SourceMode mode, Set<String> shared) throws IOException {
        byte[] encoded = programs.program(source, mode)
            .encode();
        PortableMolang.source(MixelMessage.read(encoded), shared);
        return encoded;
    }

    // ModelInfoBuilder.java:112-145. Avatars are ordinary image blobs, unrelated to the model icon.
    private MxcProto metadata() throws IOException {
        var meta = raw.metadata;
        var result = new MxcProto().text(1, meta.name)
            .text(2, meta.tips)
            .message(
                3,
                new MxcProto().text(1, meta.licenseType)
                    .text(2, meta.licenseDescription));
        for (var author : meta.authors) {
            var entry = new MxcProto().text(1, author.name)
                .text(2, author.role)
                .strings(3, author.contacts)
                .text(4, author.comment);
            if (author.avatarImage != null) entry.message(5, image(author.avatarImage));
            result.message(4, entry);
        }
        return result.strings(5, meta.links);
    }

    private MxcProto target(String id, int kind, RawSubEntity sub, Set<String> shared) throws IOException {
        MxcContainerWriter.checkInterrupted();
        var target = new MxcProto().text(1, id)
            .number(2, kind);
        var definition = new MxcProto();
        var animations = new MxcProto();
        var main = new TreeSet<>(shared);
        var arm = new TreeSet<String>();
        RawGeometry geometry;
        if (kind == 1) {
            var player = raw.mainEntity;
            geometry = player.mainModel;
            definition.entry(1, "main", MxcGeometryEncoder.encode(geometry))
                .entry(1, "arm", MxcGeometryEncoder.encode(player.armModel));
            programs.animations(animations, player.animationFiles, player.animationControllerFiles);
        } else {
            if (sub == null || sub.model == null
                || sub.matchIds == null
                || sub.matchIds.length == 0
                || sub.textures.isEmpty()) throw new IOException("Replacement target is incomplete: " + id);
            for (var match : sub.matchIds) target.text(3, match);
            geometry = sub.model;
            definition.entry(1, "main", MxcGeometryEncoder.encode(geometry));
            // RawModelAssembler.java:350-365 filters using all matches, including their namespaces and tags.
            String domain = DefaultAnimationProfile
                .replacementDomain(kind == 3 ? "projectile" : "vehicle", List.of(sub.matchIds));
            programs.subAnimations(animations, sub.animationFiles, sub.animationControllerFiles, domain);
        }
        // RawModelAssembler.java:157-162. Inspect the emitted programs, not a raw-source approximation.
        // This excludes fp_arm from MAIN and keeps recovered syntax and shared function bindings exact.
        byte[] encoded = animations.encode();
        MxcModelReader.animations(MixelMessage.read(encoded), new LinkedHashMap<>(), new ArrayList<>(), main, arm);
        definition.append(encoded);
        if (kind == 1 && raw.mainEntity.physics != null) {
            definition.entry(4, "main", raw.mainEntity.physics.encode());
            raw.mainEntity.physics.collectRoamingFields(main);
        }
        RoamingFieldsClosure.requireSelf(id, List.copyOf(main), main, arm);
        target.number(4, writer.addProtoBlob(definition.encode()));
        if (kind == 1) {
            for (var entry : raw.mainEntity.textures.entrySet())
                target.message(5, texture(entry.getKey(), entry.getValue()));
        } else {
            // RawModelAssembler.java:372-377 names each replacement's single texture "default".
            if (sub.textures.size() != 1) throw new IOException("Expected one replacement texture: " + id);
            target.message(
                5,
                texture(
                    "default",
                    sub.textures.values()
                        .iterator()
                        .next()));
        }
        target.message(6, modelSettings())
            .message(7, MxcGeometryEncoder.stats(geometry));
        for (var field : main) target.text(8, field);
        return target;
    }

    private MxcProto texture(String name, RawTexture texture) throws IOException {
        var set = new MxcProto().message(1, image(texture.data, texture.width, texture.height, texture.imageFormat));
        for (var sub : texture.subTextures) {
            if (sub.specularType != 1 && sub.specularType != 2)
                throw new IOException("Invalid PBR image role for " + name);
            set.message(sub.specularType + 1, image(sub.data, sub.width, sub.height, sub.imageFormat));
        }
        return new MxcProto().text(1, name)
            .message(2, set);
    }

    private MxcProto image(RawImage image) throws IOException {
        return image(image.data, image.width, image.height, image.format);
    }

    // AssetFileWriter.java:87-97,135-140. Folder textures have already been normalized by the 1.7
    // image loader. Preserve those encoded bytes, including independent normal/specular components.
    private MxcProto image(byte[] bytes, int width, int height, int format) throws IOException {
        MxcContainerWriter.checkInterrupted();
        if (bytes == null || bytes.length == 0
            || width < 1
            || height < 1
            || width > 65535
            || height > 65535
            || (long) width * height > 64L * 1024 * 1024
            || YSMFolderDeserializer.detectFormat(bytes) != format) throw new IOException("Invalid export image");
        String encoding = switch (format) {
            case 2 -> "PNG";
            case 3 -> "JPEG";
            case 4 -> "WEBP";
            case 5 -> "AVIF";
            default -> throw new IOException("Unsupported export image format " + format);
        };
        if (format == 2 || format == 3) {
            MxcModelReader.validateStaticImage(bytes, encoding, width, height);
        } else {
            var decoded = ModelImageConverter.toPng(bytes, encoding);
            if (!decoded.isPng() || decoded.width != width || decoded.height != height) {
                throw new IOException("Invalid export " + encoding + " dimensions");
            }
        }
        int id = writer.addImage(encoding, width << 16 | height, bytes);
        return new MxcProto().number(1, id)
            .text(2, encoding)
            .number(3, width)
            .number(4, height)
            .number(5, 1);
    }

    private void namedImage(String name, byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > PreviewStore.MAX_BYTES)
            throw new IOException("Missing or oversized " + name);
        var image = ModelImageConverter.toPng(bytes, name);
        if (!image.isPng() || image.width <= 0 || image.height <= 0 || image.width > 4096 || image.height > 4096)
            throw new IOException("Invalid " + name);
        String encoding = ZtxImage.matches(bytes) ? "ZTX" : switch (YSMFolderDeserializer.detectFormat(bytes)) {
            case 3 -> "JPEG";
            case 4 -> "WEBP";
            case 5 -> "AVIF";
            default -> "PNG";
        };
        // A supplied thumb-button is decoded again when the staged container is opened.
        if ("thumb-icon".equals(name) && "PNG".equals(encoding)) {
            MxcModelReader.validateStaticImage(image.data, encoding, image.width, image.height);
        }
        writer.addDirect(name, encoding, image.width << 16 | image.height, "PNG".equals(encoding) ? image.data : bytes);
    }

    // RawModelAssembler.java:549-633. Aliases of identical content share a single sequence of
    // direct blobs. Decide whether to retain high-bitrate Opus using the complete candidate file size.
    private byte[] installSounds(MxcProto targets, MxcProto info, int stringsId) throws IOException {
        record Group(byte[] data, List<String> names) {}
        var groups = new LinkedHashMap<ByteBuffer, Group>();
        for (var sound : raw.soundFiles.entrySet()) {
            MxcContainerWriter.checkInterrupted();
            byte[] data = sound.getValue().data;
            var digest = ByteBuffer.wrap(MxcContainerWriter.hash(data));
            groups.computeIfAbsent(digest, ignored -> new Group(data, new ArrayList<>()))
                .names()
                .add(sound.getKey());
        }
        var selected = new TreeMap<String, MxcProto>();
        for (var entry : groups.entrySet()) {
            MxcContainerWriter.checkInterrupted();
            var identity = entry.getKey();
            var group = entry.getValue();
            int first = writer.nextBlobId();
            var candidates = compiler == null ? SoundMediaGeneration.prepare(group.data(), identity.getInt(0))
                : compiler.sounds(identity, group.data());
            var normalized = candidates.select(candidate -> {
                var proposed = new TreeMap<>(selected);
                addSounds(proposed, group.names(), candidate, first);
                int length = targets.size() + new MxcProto().message(2, common(stringsId, proposed))
                    .message(3, info)
                    .size();
                return writer.serializedLength(length, candidate.chunks());
            });
            for (var chunk : normalized.chunks()) writer.addDirectBlob(bytes(chunk));
            addSounds(selected, group.names(), normalized, first);
        }
        return targets.message(2, common(stringsId, selected))
            .message(3, info)
            .encode();
    }

    private static MxcProto common(int stringsId, Map<String, MxcProto> sounds) {
        var common = new MxcProto();
        for (var sound : sounds.values()) common.message(1, sound);
        return common.number(2, stringsId);
    }

    private static void addSounds(Map<String, MxcProto> selected, List<String> names, Candidate media, int first)
        throws IOException {
        int[] chunks = new int[media.chunks().length];
        if (chunks.length == 0) throw new IOException("Export sound has no audio chunks");
        for (int index = 0; index < chunks.length; index++) chunks[index] = first + index;
        byte[] head = bytes(media.firstPage());
        for (var name : names) {
            selected.put(
                name,
                new MxcProto().text(1, name)
                    .text(2, "OGG_OPUS")
                    .number(3, media.channels())
                    .number(4, media.sampleRate())
                    .number(5, media.frames())
                    .bytes(6, head)
                    .integers(7, chunks));
        }
    }

    private static byte[] bytes(ByteBuffer value) {
        var copy = value.duplicate();
        byte[] result = new byte[copy.remaining()];
        copy.get(result);
        return result;
    }
}
