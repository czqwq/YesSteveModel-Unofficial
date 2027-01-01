package com.fox.ysmu.verification;

import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.fox.ysmu.expression.frontend.MolangFrontend;
import com.fox.ysmu.expression.host.ModuleExports;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceLocation;
import com.fox.ysmu.expression.frontend.MolangFrontend.SourceMode;
import com.fox.ysmu.shadow.dev.semaweave.BuiltinType;
import com.fox.ysmu.shadow.dev.semaweave.CompilationPolicy;
import com.fox.ysmu.shadow.dev.semaweave.ContextTypes;
import com.fox.ysmu.shadow.dev.semaweave.EntryResult;
import com.fox.ysmu.shadow.dev.semaweave.ExecutionFrame;
import com.fox.ysmu.shadow.dev.semaweave.HostAbi;
import com.fox.ysmu.shadow.dev.semaweave.LocalName;
import com.fox.ysmu.shadow.dev.semaweave.ProgramKey;
import com.fox.ysmu.shadow.dev.semaweave.ProgramShape;
import com.fox.ysmu.shadow.dev.semaweave.ProviderInstanceTable;
import com.fox.ysmu.shadow.dev.semaweave.RegistryRuntimeLinkage;
import com.fox.ysmu.shadow.dev.semaweave.RoamingRole;
import com.fox.ysmu.shadow.dev.semaweave.RuntimeDiagnostics;
import com.fox.ysmu.shadow.dev.semaweave.RuntimeLinkage;
import com.fox.ysmu.shadow.dev.semaweave.RuntimeSymbolTable;
import com.fox.ysmu.shadow.dev.semaweave.TopLevelEntrySignature;
import com.fox.ysmu.shadow.dev.semaweave.backend.janino.JaninoJavaCompilerBackend;
import com.fox.ysmu.shadow.dev.semaweave.compilation.ArtifactCodecs;
import com.fox.ysmu.shadow.dev.semaweave.compilation.CompilationUnit;
import com.fox.ysmu.shadow.dev.semaweave.compilation.CompilerOptions;
import com.fox.ysmu.shadow.dev.semaweave.compilation.DefaultExpressionAotCompiler;
import com.fox.ysmu.shadow.dev.semaweave.compilation.DiagnosticLocation;
import com.fox.ysmu.shadow.dev.semaweave.compilation.ExpectedArtifactIdentity;
import com.fox.ysmu.shadow.dev.semaweave.compilation.ModuleLoaders;
import com.fox.ysmu.shadow.dev.semaweave.compilation.ProgramSource;
import com.fox.ysmu.shadow.dev.semaweave.compilation.TaskContext;
import com.fox.ysmu.shadow.dev.semaweave.identity.Fingerprint;
import com.fox.ysmu.shadow.dev.semaweave.identity.Hash256;
import com.fox.ysmu.shadow.dev.semaweave.identity.HashAlgorithmDescriptor;
import com.fox.ysmu.shadow.dev.semaweave.identity.IdentityHashAlgorithm;
import com.fox.ysmu.shadow.dev.semaweave.program.PortableProgramCodecs;
import com.fox.ysmu.shadow.dev.semaweave.program.ReadOnlyBytes;
import com.fox.ysmu.shadow.dev.semaweave.registry.ExpressionRegistry;

/** Adapted from 9f11443 PackagedExpressionRuntimeSmoke.java:62-126,357-416. */
public final class PackagedExpressionCheck {
    private PackagedExpressionCheck() {}

    public static void main(String[] args) throws Throwable {
        if (!ModuleExports.isExported(String.class, "java.lang") || ModuleExports.isExported(String.class, "jdk.internal.misc"))
            throw new AssertionError("Java module export checks are not preserved");
        verifyRelocatedRuntime();
        System.out.println("PACKAGED_EXPRESSION_RESULT pass=2 fail=0");
    }

    private static void verifyRelocatedRuntime() throws Throwable {
        var hash = Sha256.INSTANCE;
        var context = ContextTypes.create("ysm:packaged-smoke", 1, Object.class, hash);
        var registry = ExpressionRegistry.builder(context, hash).freeze();
        var host =
            new HostAbi("ysm:packaged-smoke", "1", Fingerprint.compute(hash, ReadOnlyBytes.copyOf(new byte[] {1})));
        var key = new ProgramKey(ReadOnlyBytes.copyOf(new byte[] {2}));
        var codec = PortableProgramCodecs.v1();
        var expression = new MolangFrontend().compile("1 / -0.0 + 3.25", SourceMode.EXPRESSION,
            new SourceLocation("packaged-smoke"));
        var source = new ProgramSource(key, expression.program(),
            new TopLevelEntrySignature(ProgramShape.F32, new EntryResult.Value(BuiltinType.F32), List.of(), List.of()),
            Optional.empty(), new DiagnosticLocation("packaged-smoke"));
        var unit = CompilationUnit.builder(CompilationPolicy.DEFAULT, codec, hash)
            .addRoamingInstanceSlot(new LocalName("flag"), "flag").addProgram(source).build();
        var backend = new JaninoJavaCompilerBackend();
        var expected = ExpectedArtifactIdentity.create(unit, host, registry, new CompilerOptions(true),
            backend.descriptor(), hash);
        var cold = new DefaultExpressionAotCompiler<Object>(backend).compile(TaskContext.NONE, unit, host, registry,
            new CompilerOptions(true), hash);
        var manifest = cold.manifest();
        if (!manifest.generatedPackage().startsWith("com.fox.ysmu.shadow.dev.semaweave.generated.")
            || !cold.classes().containsKey(manifest.rootBinaryName())
            || cold.classes().keySet().stream().anyMatch(name -> !name.startsWith(manifest.generatedPackage() + '.'))) {
            throw new AssertionError("generated classes do not follow the packaged runtime namespace: " + manifest);
        }
        var artifactBytes = ArtifactCodecs.v1().encode(cold, hash);
        var artifact = ArtifactCodecs.v1().decodeAndVerify(artifactBytes, expected, hash);
        try (var resource =
            ModuleLoaders.<Object>standard().load(artifact, expected, registry, registry.visibilityRoot(), hash)) {
            var providers = ProviderInstanceTable.create(registry, Map.of());
            var registryLinkage = RegistryRuntimeLinkage.create(providers, RuntimeSymbolTable.empty());
            RuntimeLinkage<Object> linkage = new RuntimeLinkage<>() {
                @Override
                public RegistryRuntimeLinkage<Object> registry() {
                    return registryLinkage;
                }

                @Override
                public RuntimeDiagnostics diagnostics() {
                    return RuntimeDiagnostics.none();
                }

            };
            if (!resource.roamingFieldNames().equals(List.of("flag")))
                throw new AssertionError("relocated roaming layout differs");
            var producer = resource.newRoamingState(RoamingRole.PRODUCER);
            producer.write((short)0, -0.0f);
            var changes = producer.popChanges();
            var consumer = resource.newRoamingState(RoamingRole.CONSUMER);
            consumer.applyFull(changes);
            if (changes.fields().length != 1 || changes.fields()[0] != 0 || producer.hasChanges()
                || Float.floatToRawIntBits(consumer.read((short)0)) != 0x80000000)
                throw new AssertionError("relocated roaming export or apply differs");
            try (var instance = resource.newInstance(linkage, producer)) {
                var value = instance.executeFloat(resource.bindProgram(key, ProgramShape.F32), new Object(),
                    instance.bindSubject(null), new Frame());
                if (Float.floatToRawIntBits(value) != Float.floatToRawIntBits(3.25f)) {
                    throw new AssertionError("relocated runtime returned " + value);
                }
            }
        }
    }

    private enum Sha256 implements IdentityHashAlgorithm {
        INSTANCE;

        private static final HashAlgorithmDescriptor DESCRIPTOR =
            new HashAlgorithmDescriptor("ysm:packaged-smoke-sha256", 1);

        @Override
        public HashAlgorithmDescriptor descriptor() {
            return DESCRIPTOR;
        }

        @Override
        public Hash256 hashCanonicalPreimage(ReadOnlyBytes canonicalPreimage) {
            try {
                return Hash256.copyOf(MessageDigest.getInstance("SHA-256").digest(canonicalPreimage.toByteArray()));
            } catch (Exception impossible) {
                throw new AssertionError(impossible);
            }
        }
    }

    private static final class Frame implements ExecutionFrame {
        private boolean active;
        private boolean allowAction;

        @Override
        public boolean actionAllowed() {
            if (!active)
                throw new IllegalStateException("frame is not active");
            return allowAction;
        }

        @Override
        public void beginTopLevel(boolean allowAction) {
            if (active) {
                throw new IllegalStateException("frame is already active");
            }
            active = true;
            this.allowAction = allowAction;
        }

        @Override
        public void endTopLevel() {
            if (!active) {
                throw new IllegalStateException("frame is not active");
            }
            active = false;
            allowAction = false;
        }

        @Override
        public void enterUserFunction() {}

        @Override
        public void exitUserFunction() {}

    }
}
