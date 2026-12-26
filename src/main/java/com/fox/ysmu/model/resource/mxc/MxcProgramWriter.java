package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;

import com.fox.ysmu.diagnostics.MolangTrace;
import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.expression.frontend.MolangFrontend;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceFailure;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceLocation;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceMode;
import com.fox.ysmu.expression.frontend.MolangFrontendException;
import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.catalog.ModelScanReport.Kind;
import com.fox.ysmu.model.resource.ModelOriginVersion;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimation;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationControllerFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimationFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawControllerState;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawKeyframe;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawProperties;

/**
 * RawModelAssembler.java:125-131,256-285,332-367,655-665. Raw folder animation times are in seconds,
 * the upstream builders and the MXC wire format use ticks. Controller blend curves stay in seconds.
 */
final class MxcProgramWriter {

    // AnimationBuilder.java:119-127 and MolangFrontend.java:95-117. ExpressionValue payloads
    // depend on the exact source, not its diagnostic path. The 1.7 default-clip comparison
    // re-encodes raw channels. Reuse only successful EXPRESSION bytes within this model writer.
    // Bound both the entry count and retained source/payload sizes for large custom animations.
    private static final int MAX_EXPRESSIONS = 256;
    private static final int MAX_EXPRESSION_BYTES = 4096;
    private final Map<String, byte[]> expressions = new LinkedHashMap<>(16, 0.75f, true) {

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > MAX_EXPRESSIONS;
        }
    };

    private final MolangFrontend frontend = new MolangFrontend();
    private final boolean historical;
    private final boolean mergeLines;
    private final Consumer<SourceFailure> diagnostics;

    // CatalogReconciler.java:312-320 and MolangTrace.java:9-18. Source details belong to the
    // global animation trace, even when re-lowering a raw model to compare default clip bytes.
    MxcProgramWriter(RawYsmModel model) {
        this(model.properties, model.modelId, ignored -> {});
    }

    MxcProgramWriter(RawProperties properties, String source, Consumer<Diagnostic> sink) {
        this(properties, failure -> {
            // RawModelDiagnostic.java:25-28 preserves the coordinates even with tracing disabled.
            var location = failure.location()
                .value();
            MolangTrace.parseFailure(
                RuntimeTrace.clientIfStarted(),
                source,
                location,
                failure.segmentIndex(),
                failure.sourceOffset(),
                failure.detail());
            sink.accept(
                new Diagnostic(
                    Kind.MOLANG_SYNTAX_DEGRADED,
                    location,
                    failure.detail(),
                    failure.segmentIndex(),
                    failure.sourceOffset()));
        });
    }

    // AnimationBuilder.java:38-40 does not report standalone builds without a model source.
    MxcProgramWriter(RawProperties properties) {
        this(properties, ignored -> {});
    }

    MxcProgramWriter(RawProperties properties, Consumer<SourceFailure> diagnostics) {
        historical = ModelOriginVersion.hasMajorVersionBelow3(properties.originVer);
        mergeLines = properties.mergeMultilineExpr;
        this.diagnostics = diagnostics;
    }

    // EncodedProgramMapper.java:19-23. Both Program and EncodedProgram use the same two binary fields.
    private static MxcProto encoded(MolangFrontend.Result result) {
        var program = result.program();
        return new MxcProto().number(1, program.formatId())
            .bytes(
                2,
                program.payload()
                    .toByteArray());
    }

    MxcProto program(String source, SourceMode mode) throws IOException {
        return program(source, mode, "config/" + mode);
    }

    private MxcProto program(String source, SourceMode mode, String path) throws IOException {
        return program(source, mode, path, diagnostics);
    }

    private MxcProto program(String source, SourceMode mode, String path, Consumer<SourceFailure> report)
        throws IOException {
        try {
            return encoded(frontend.compileModelSource(source, mode, new SourceLocation(path), report));
        } catch (MolangFrontendException failure) {
            throw new IOException("Cannot lower Molang source: " + failure.getMessage(), failure);
        }
    }

    // FrontendPrograms.java:23-45. Current instructions share a return boundary, historical ones do not.
    private void instructions(MxcProto target, int tag, List<String> lines, String path) throws IOException {
        if (lines.isEmpty()) return;
        var location = new SourceLocation(path);
        try {
            if (historical) {
                for (int i = 0; i < lines.size(); i++) {
                    target.message(
                        tag,
                        encoded(frontend.compileHistoricalInstruction(lines.get(i), location, i, diagnostics)));
                }
            } else {
                target.message(tag, encoded(frontend.compileModelInstructions(lines, location, diagnostics)));
            }
        } catch (MolangFrontendException failure) {
            throw new IOException("Cannot lower Molang instructions: " + failure.getMessage(), failure);
        }
    }

    byte[] functions(Map<String, RawDataFile> files) throws IOException {
        var strings = new MxcProto();
        for (var entry : files.entrySet()) {
            MxcContainerWriter.checkInterrupted();
            String name = entry.getKey();
            var body = new String(entry.getValue().data, StandardCharsets.UTF_8);
            strings.entry(1, name, program(body, SourceMode.USER_FUNCTION, "functions/" + name).encode());
        }
        return strings.encode();
    }

    void animations(MxcProto definition, Map<String, RawAnimationFile> animations,
        List<RawAnimationControllerFile> controllers) throws IOException {
        for (var entry : animations.entrySet()) {
            animationFile(
                definition,
                entry.getKey(),
                entry.getValue(),
                DefaultAnimationProfile.playerDomain(entry.getKey()));
        }
        // The raw manifest may refer to a controller more than once. Its key is the file stem.
        var byName = new LinkedHashMap<String, RawAnimationControllerFile>();
        for (var file : controllers) byName.put(file.name, file);
        for (var file : byName.values()) controllerFile(definition, file.name, file);
    }

    void subAnimations(MxcProto definition, Map<String, RawAnimationFile> animations,
        List<RawAnimationControllerFile> controllers, String domain) throws IOException {
        if (animations.size() > 1 || controllers.size() > 1)
            throw new IOException("A replacement target can only declare one animation and one controller file");
        // RawModelAssembler.java:357-365. Only matching clips are inherited. Keep the target and controllers.
        for (var file : animations.values()) animationFile(definition, "main", file, domain);
        for (var file : controllers) controllerFile(definition, "main", file);
    }

    // AnimationBuilder.java:49-52,63-67 and ProgramSourcePath.java:15-21,64-66. Keep the
    // relative source verbatim and encode user-controlled names within the diagnostic path.
    static String animationPath(RawAnimationFile file, String set, String name) {
        return Objects.requireNonNullElse(file.sourceName, set) + "#animation/" + segment(name);
    }

    private static String segment(String name) {
        return name.replace("%", "%25")
            .replace("/", "%2F");
    }

    // AnimationBuilder.java:43-138. Sort named records only. Keyframe and instruction order is authored data.
    private void animationFile(MxcProto definition, String name, RawAnimationFile file, String domain)
        throws IOException {
        if (file.animations.isEmpty()) return;
        var animations = new MxcProto();
        for (var animation : new TreeMap<>(file.animations).values()) {
            MxcContainerWriter.checkInterrupted();
            byte[] payload = animation(animation, animationPath(file, name, animation.name)).encode();
            MxcContainerWriter.checkInterrupted();
            // RawModelAssembler.java:264-271. Only the exact accepted payload in this domain may be inherited.
            if (!DefaultAnimationProfile.builtin()
                .accepts(domain, animation.name, payload)) {
                animations.bytes(1, payload);
            }
        }
        if (animations.size() != 0) definition.entry(2, name, animations.encode());
    }

    // BuiltinModelMaterializer.java:143-145 hashes the exact Quickbuf serialization. In
    // asset/model/data/animation.proto:12-51 the name and tick fields have implicit proto3 presence.
    // Keep -0.0 and leave ExpressionValue.num alone, since a oneof preserves even an explicit +0.0.
    private static MxcProto named(String name) {
        var target = new MxcProto();
        if (name != null && !name.isEmpty()) target.text(1, name);
        return target;
    }

    private static void ticks(MxcProto target, int field, float seconds) {
        float ticks = seconds * 20f;
        if (Float.floatToRawIntBits(ticks) != 0) target.scalar(field, ticks);
    }

    MxcProto animation(RawAnimation source, String path) throws IOException {
        int loop = switch (source.loopMode) {
            case 1 -> 1;
            case 3 -> 3;
            default -> 2;
        };
        var animation = named(source.name);
        ticks(animation, 2, source.length);
        animation.number(3, loop);
        if (source.blendWeight != null) expression(animation, 4, source.blendWeight, path + "/blend-weight");
        var bones = new ArrayList<>(source.boneAnimations);
        bones.sort(Comparator.comparing(bone -> bone.boneName));
        for (var bone : bones) {
            var channel = named(bone.boneName);
            var bonePath = path + "/bone/" + segment(bone.boneName);
            keyframes(channel, 2, bone.rotation, bonePath + "/rotation");
            keyframes(channel, 3, bone.position, bonePath + "/position");
            keyframes(channel, 4, bone.scale, bonePath + "/scale");
            animation.message(5, channel);
        }
        for (int index = 0; index < source.timelineEvents.size(); index++) {
            var event = source.timelineEvents.get(index);
            if (event.events.isEmpty()) continue;
            var key = new MxcProto();
            instructions(key, 1, event.events, path + "/timeline/" + index);
            ticks(key, 2, event.timestamp);
            animation.message(6, key);
        }
        for (var sound : source.soundEffects) {
            var key = named(sound.effectName);
            ticks(key, 2, sound.timestamp);
            animation.message(7, key);
        }
        return animation;
    }

    private void keyframes(MxcProto channel, int field, List<RawKeyframe> frames, String path) throws IOException {
        if (frames.isEmpty()) return;
        var key = new MxcProto();
        for (int index = 0; index < frames.size(); index++) {
            var frame = frames.get(index);
            ticks(key, 1, frame.timestamp);
            key.number(2, frame.interpolationMode == 2 ? 2 : 1);
            // BoneKeyFrameList.java:69-90. The port keeps single-sided values in postData. MXC uses pre.
            vector(key, 3, frame.hasPreData ? frame.preData : frame.postData, path, index, "/pre/");
            if (frame.hasPreData) vector(key, 4, frame.postData, path, index, "/post/");
            channel.message(field, key);
            key.reset();
        }
    }

    private void vector(MxcProto key, int tag, Object[] values, String path, int frame, String side)
        throws IOException {
        if (values.length != 1 && values.length != 3)
            throw new IOException("Invalid animation vector at " + path + "/" + frame + side);
        for (int i = 0; i < values.length; i++) {
            // Literal keyframes need neither a source location nor a temporary ExpressionValue builder.
            if (values[i] instanceof Number number) key.numericExpression(tag, number.floatValue());
            else expression(key, tag, values[i], path + "/" + frame + side + i);
        }
    }

    private void expression(MxcProto target, int tag, Object value, String path) throws IOException {
        if (value instanceof Number number) {
            target.numericExpression(tag, number.floatValue());
            return;
        }
        if (!(value instanceof String text)) throw new IOException("Invalid expression value at " + path);
        byte[] payload = expressions.get(text);
        if (payload == null) {
            var failures = new ArrayList<SourceFailure>();
            payload = new MxcProto().message(2, program(text, SourceMode.EXPRESSION, path, failures::add))
                .encode();
            if (!failures.isEmpty()) {
                // A recovered statement must be reported for every authored occurrence with its own path.
                failures.forEach(diagnostics);
            } else if ((long) text.length() * Character.BYTES + payload.length <= MAX_EXPRESSION_BYTES) {
                expressions.put(text, payload);
            }
        }
        target.bytes(tag, payload);
    }

    // AnimationControllerBuilder.java:45-123. Controller files are maps, animation and transition lists
    // can contain repeated names and must not be reduced to maps.
    private void controllerFile(MxcProto definition, String name, RawAnimationControllerFile file) throws IOException {
        var controllers = new MxcProto();
        for (var entry : new TreeMap<>(file.controllers).entrySet()) {
            MxcContainerWriter.checkInterrupted();
            var source = entry.getValue();
            var controller = new MxcProto().text(1, entry.getKey())
                .text(2, Objects.requireNonNullElse(source.initialState, "default"));
            var states = new ArrayList<>(source.states);
            states.sort(Comparator.comparing(state -> state.name));
            for (var state : states) {
                var path = name + "#controller/" + entry.getKey() + "/state/" + state.name;
                controller.message(3, state(state, path));
            }
            controllers.message(1, controller);
        }
        definition.entry(3, name, controllers.encode());
    }

    private MxcProto state(RawControllerState source, String path) throws IOException {
        var state = new MxcProto().text(1, source.name);
        int index = 0;
        for (var entry : YSMBinarySerializer.orderedEntries(source.animationEntries, source.animations)) {
            var condition = Objects.requireNonNullElse(entry.value, "");
            var program = program(
                condition.isBlank() ? "true" : condition,
                SourceMode.EXPRESSION,
                path + "/animation/" + index++);
            state.entry(2, entry.name, program.encode());
        }
        index = 0;
        for (var entry : YSMBinarySerializer.orderedEntries(source.transitionEntries, source.transitions)) {
            var program = program(entry.value, SourceMode.EXPRESSION, path + "/transition/" + index++);
            state.entry(3, entry.name, program.encode());
        }
        instructions(state, 4, controllerLines(source.onEntry), path + "/on_entry");
        instructions(state, 5, controllerLines(source.onExit), path + "/on_exit");
        var blend = new MxcProto();
        if (source.blendTransitions.isEmpty()) {
            if (source.blendTransitionValue != 0) blend.scalar(1, source.blendTransitionValue);
        } else {
            for (var point : source.blendTransitions.entrySet()) {
                blend.message(
                    2,
                    new MxcProto().scalar(1, point.getKey())
                        .scalar(2, point.getValue()));
            }
        }
        state.message(6, blend);
        for (var sound : source.soundEffects) state.text(8, sound);
        return state;
    }

    private List<String> controllerLines(List<String> lines) {
        if (lines.stream()
            .anyMatch(Objects::isNull)) {
            lines = lines.stream()
                .map(line -> Objects.requireNonNullElse(line, ""))
                .toList();
        }
        return mergeLines && lines.size() > 1 ? List.of(String.join("\n", lines)) : lines;
    }
}
