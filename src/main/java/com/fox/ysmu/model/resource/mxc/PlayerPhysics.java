package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

import com.eliotlash.mclib.math.IValue;
import com.fox.ysmu.diagnostics.MolangTrace;
import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.expression.frontend.MolangFrontend;
import com.fox.ysmu.expression.frontend.MolangFrontendException;
import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.catalog.ModelScanReport.Kind;
import com.fox.ysmu.model.resource.mxc.PhysicsWire.PhysicsModelProto;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawGeometry;
import com.fox.ysmu.ysmu;

/**
 * Admitted player definition and its exact binding geometry. RawModelAssembler.java:208-238,
 * RenderTargetView.java:80-105. Keep the expanded messages private to the model loader.
 */
public final class PlayerPhysics {

    private final PhysicsModelProto definition;
    private final PhysicsBindPose pose;

    private PlayerPhysics(PhysicsDefinitionValidator.Result result, PhysicsBindPose pose) {
        this.definition = result.definition();
        this.pose = pose;
    }

    public static PlayerPhysics parse(String file, byte[] json, RawGeometry geometry) throws IOException {
        return parse(file, file, json, geometry);
    }

    public static PlayerPhysics parse(String model, String file, byte[] json, RawGeometry geometry) throws IOException {
        return parse(model, file, json, geometry, ignored -> {});
    }

    public static PlayerPhysics parse(String model, String file, byte[] json, RawGeometry geometry,
        Consumer<Diagnostic> diagnostics) throws IOException {
        PhysicsBindPose pose = bind(geometry);
        try {
            var result = PhysicsRawParser
                .parse(file, MixelMessage.utf8(json), pose, geometry, new MolangFrontend(), failure -> {
                    // CatalogReconciler.java:295-322 preserves offsets for recovered expressions.
                    // MolangTrace.java:9-18 only exposes those details in a global animation trace.
                    MolangTrace.parseFailure(
                        RuntimeTrace.clientIfStarted(),
                        model,
                        failure.location()
                            .value(),
                        failure.segmentIndex(),
                        failure.sourceOffset(),
                        failure.detail());
                    diagnostics.accept(
                        new Diagnostic(
                            Kind.MOLANG_SYNTAX_DEGRADED,
                            failure.location()
                                .value(),
                            failure.detail(),
                            failure.segmentIndex(),
                            failure.sourceOffset()));
                });
            for (var missing : result.unanchoredMode2Bodies()) {
                var bone = result.definition()
                    .rigidBodies()
                    .get(missing.bodyIndex())
                    .boneUnsafe();
                // RawModelAssembler.java:222-230 and RawModelDiagnostic.java:35-45 retain one detail per body.
                var point = pose.bone(pose.indexOf(bone))
                    .positionMeters();
                String detail = "Unanchored Mode 2 bone " + bone
                    + ". Expected pivot ["
                    + (float) point.x()
                    + ", "
                    + (float) point.y()
                    + ", "
                    + (float) point.z()
                    + "] m. "
                    + (missing.ancestorBone() < 0 ? "No ancestor has a rigid body."
                        : "Nearest ancestor with a rigid body: " + pose.bone(missing.ancestorBone())
                            .name() + ".")
                    + " Connect directly to a body on that ancestor and lock translation to zero."
                    + (missing.mirroredX() ? " Check for an unmirrored X coordinate." : "")
                    + " Omit anchor_position or use anchor_bone = "
                    + bone
                    + ".";
                diagnostics.accept(new Diagnostic(Kind.MODE2, file, detail));
                ysmu.LOG.warn("Physics in {}: {}", file, detail);
            }
            return new PlayerPhysics(result, pose);
        } catch (IOException | RuntimeException failure) {
            // CatalogReconciler.java:157-169 includes LOWERING in the same import failure channel.
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof MolangFrontendException frontend) {
                    MolangTrace.parseFailure(
                        RuntimeTrace.clientIfStarted(),
                        model,
                        frontend.location()
                            .value(),
                        frontend.segmentIndex(),
                        frontend.sourceOffset(),
                        frontend.kind() + ": " + frontend.detail());
                    break;
                }
            }
            throw new IOException("Invalid physics file " + file + ": " + failure.getMessage(), failure);
        }
    }

    private static PhysicsBindPose bind(RawGeometry geometry) throws IOException {
        if (geometry == null) throw new IOException("Player physics requires main geometry");
        return PhysicsBindPose.from(geometry);
    }

    static PlayerPhysics fromTarget(List<MixelMessage> entries, RawGeometry geometry) throws IOException {
        if (entries.isEmpty()) return null;
        if (entries.size() != 1 || !"main".equals(
            entries.get(0)
                .text(1)))
            throw new IOException("Player physics only supports the main key");
        return read(
            entries.get(0)
                .message(2),
            geometry);
    }

    public static PlayerPhysics decode(byte[] data, RawGeometry geometry) throws IOException {
        return read(MixelMessage.read(data), geometry);
    }

    private static PlayerPhysics read(MixelMessage data, RawGeometry geometry) throws IOException {
        PhysicsBindPose pose = bind(geometry);
        var result = PhysicsDefinitionValidator.validate(PhysicsModelProto.read(data), pose);
        return new PlayerPhysics(result, pose);
    }

    /** ModelProgramInventory.java:362-370 visits the authored programs once, before target expansion. */
    public void collectRoamingFields(Collection<String> fields) throws IOException {
        for (var source : definition.sources()) PortableMolang.source(source.program(), fields);
    }

    public List<String> sourceExpressions() throws IOException {
        var expressions = new ArrayList<String>();
        for (var source : definition.sources()) {
            expressions.add(PortableMolang.source(source.program(), null));
        }
        return expressions;
    }

    /** PhysicsSpecCompiler.java:42-97. Slots must follow the baked tree, not author declaration order. */
    public Prepared prepare(List<String> renderBones) throws IOException {
        var programs = new ArrayList<String>();
        var binding = PhysicsParameterPlan.bind(definition, programs);
        var spec = PhysicsSpecCompiler.compileSpec(definition, pose, renderBones, binding);
        return new Prepared(definition, spec, binding, List.copyOf(programs), List.copyOf(renderBones));
    }

    public static final class Prepared {

        private final byte[] spec;
        private final PhysicsParameterPlan.Binding binding;
        private final List<String> programs;

        public final int dynamicCount, bodies, joints, distances;
        public final List<String> bones;

        final PhysicsModelProto definition;

        private Prepared(PhysicsModelProto definition, CompiledPhysics.CompiledPhysicsSpecProto spec,
            PhysicsParameterPlan.Binding binding, List<String> programs, List<String> bones) {
            this.definition = definition;
            this.spec = spec.encode();
            this.dynamicCount = spec.dynamicBoneCount();
            this.bodies = spec.bodies();
            this.joints = spec.joints();
            this.distances = spec.distances();
            this.bones = bones;
            this.binding = binding;
            this.programs = programs;
        }

        public byte[] specification() {
            return spec.clone();
        }

        public List<String> programs() {
            return programs;
        }

        public float[] newInitial() {
            return binding.initial() == null ? null
                : binding.initial()
                    .newSample();
        }

        public float[] newSample() {
            return binding.sample() == null ? null
                : binding.sample()
                    .newSample();
        }

        public boolean initialize(IValue[] expressions, float[] values) {
            return binding.initial() == null || binding.initial()
                .evaluate(expressions, values);
        }

        public boolean sample(IValue[] expressions, float[] values) {
            return binding.sample() == null || binding.sample()
                .evaluate(expressions, values);
        }
    }

    public byte[] encode() {
        return definition.encode();
    }

    public PhysicsBindPose pose() {
        return pose;
    }

    public int bodyCount() {
        return definition.rigidBodies()
            .size();
    }

    public int jointCount() {
        return definition.joints()
            .size()
            + definition.distanceJoints()
                .size();
    }

    public int sourceCount() {
        return definition.sources()
            .size();
    }
}
