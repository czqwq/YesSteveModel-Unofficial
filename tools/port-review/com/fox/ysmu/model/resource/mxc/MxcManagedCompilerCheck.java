package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.fox.ysmu.model.catalog.ModelScanReport.Diagnostic;
import com.fox.ysmu.model.catalog.ModelScanReport.Kind;
import com.fox.ysmu.model.format.LoadingPerf;
import com.fox.ysmu.model.resource.SoundMediaGeneration;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcManagedCompiler.Compiled;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawAnimation;

/** RawModelAssembler.java:256-272,420-430 and ConvertedContainerAdmission.java:36-50. */
final class MxcManagedCompilerCheck {

    private static final Path BUILTIN = Path.of("src/main/resources/assets/ysmu/builtin");
    private static final Path BOY = BUILTIN.resolve("misc/3_default_boy");
    private static int passed;

    private MxcManagedCompilerCheck() {}

    static int run() throws IOException {
        passed = 0;
        checkSharedAudio();
        RawYsmModel raw;
        try (var reader = new YSMFolderDeserializer(BOY)) {
            raw = reader.deserialize();
        }
        raw.properties.originVer = "3.0.0";
        raw.previewImage = null;
        raw.iconImage = null;
        var arm = YSMFolderDeserializer.parseAnimations(
            Files.readAllBytes(BUILTIN.resolve("default/animations/fp.arm.animation.json")), true);
        arm.sourceName = "motion/poses.json";
        arm.sourceJson = new byte[] { 0 }; // The managed compiler consumes parsed clips, never a second JSON pass.
        var custom = new RawAnimation();
        custom.name = "custom";
        custom.blendWeight = "4; math.sin(1)); 1";
        arm.animations.put(custom.name, custom);
        raw.mainEntity.animationFiles.clear();
        raw.mainEntity.animationFiles.put("fp_arm", arm);
        String revision = raw.properties.sha256;
        Path file = Files.createTempFile("managed-compile-", ".mxc");
        try {
            var first = compile(raw, file);
            var model = first.projection();
            var container = first.container();
            check(model.formatVersion == 32 && model.properties.sha256.equals(container.containerId())
                && model.properties.stableModelId.equals(raw.properties.stableModelId), "separate identity and revision");
            check(raw.formatVersion == 65535 && raw.properties.sha256.equals(revision)
                && arm.animations.containsKey("parallel0") && arm.animations.get("custom") == custom,
                "raw fallback unchanged");
            check(model.mainEntity.animationFiles.get("fp_arm").animations.keySet().equals(Set.of("custom")),
                "inherit the exact default clips only");
            check(model.mainEntity.textures.keySet().equals(raw.mainEntity.textures.keySet())
                && model.metadata.authors.get(0).avatarImage != null, "full presentation and skin projection");
            check(!container.has("thumb-button") && !container.has("thumb-icon")
                && !info(first).has(6) && !info(first).has(7) && model.previewImage == null && model.iconImage == null,
                "no generated thumbnails or manifest presence");
            try {
                MxcModelReader.read(container);
                throw new AssertionError("direct admission accepted an absent preview");
            } catch (IOException expected) {
                check(expected.getMessage().contains("preview"), "direct admission still needs a preview");
            }
            byte[] baseline = Files.readAllBytes(file);
            var second = compile(raw, file);
            check(container.containerId().equals(second.container().containerId())
                && Arrays.equals(baseline, Files.readAllBytes(file)), "repeatable managed revision and bytes");
            raw.iconImage = Files.readAllBytes(BOY.resolve("textures/red.png"));
            var icon = compile(raw, file);
            check(!info(icon).has(6) && info(icon).integer(7) == 1 && !icon.container().has("thumb-button")
                && Arrays.equals(icon.projection().iconImage, raw.iconImage), "independent icon");
            raw.previewImage = Files.readAllBytes(BOY.resolve("textures/blue.png"));
            var both = compile(raw, file);
            check(info(both).integer(6) == 1 && info(both).integer(7) == 1
                && Arrays.equals(both.projection().previewImage, raw.previewImage)
                && Arrays.equals(both.projection().iconImage, raw.iconImage), "embedded presentation images");
            checkChannel(raw, file);
            checkUnreferencedChunk(raw, file);
        } finally {
            Files.deleteIfExists(file);
        }
        return passed;
    }

    private static void checkSharedAudio() throws IOException {
        byte[] car = Files.readAllBytes(BUILTIN.resolve("wine_fox/01_taisho_maid/sounds/car_idle.ogg"));
        ByteBuffer carKey = ByteBuffer.wrap(MxcContainerWriter.hash(car));
        var startCounts = LoadingPerf.snapshot();
        var supplied = new MxcManagedCompiler().sounds(carKey, car).select(c -> 0);
        var endCounts = LoadingPerf.snapshot();
        check(endCounts.audioBundled == startCounts.audioBundled + 1
            && endCounts.audioTranscodes == startCounts.audioTranscodes, "builtin Vorbis skips the runtime encoder");
        var encoded = SoundMediaGeneration.normalize(car, carKey.getInt(0), c -> 0);
        check(supplied.firstPage().equals(encoded.firstPage()) && Arrays.equals(supplied.chunks(), encoded.chunks())
            && supplied.frames() == encoded.frames() && supplied.serialNumber() == encoded.serialNumber()
            && supplied.preSkip() == encoded.preSkip(), "shipped candidate agrees with live conversion");
        var compiler = new MxcManagedCompiler();
        byte[] source = Files.readAllBytes(BUILTIN.resolve("wine_fox/18_wedding/sounds/motor.ogg"));
        var foreign = SoundMediaGeneration.prepareManaged(source, carKey).select(c -> 0);
        check(!foreign.firstPage().equals(supplied.firstPage()) || !Arrays.equals(foreign.chunks(), supplied.chunks()),
            "different source cannot borrow a bundled encode even if passed its lookup key");
        var digest = ByteBuffer.wrap(MxcContainerWriter.hash(source));
        var workers = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        var before = LoadingPerf.snapshot();
        try {
            var first = workers.submit(() -> {
                start.await();
                return compiler.sounds(digest, source);
            });
            var second = workers.submit(() -> {
                start.await();
                return compiler.sounds(ByteBuffer.wrap(MxcContainerWriter.hash(source)), source.clone());
            });
            start.countDown();
            var media = first.get(60, TimeUnit.SECONDS);
            check(media == second.get(60, TimeUnit.SECONDS), "one conversion across concurrent source aliases");
            check(media == compiler.sounds(digest, source), "same-scan alias reuses the candidates");
            var counts = LoadingPerf.snapshot();
            check(counts.audioRequests - before.audioRequests == 3 && counts.audioPreparations - before.audioPreparations == 1
                && counts.audioTranscodes - before.audioTranscodes == 1, "three managed requests, one Vorbis encode");
            check(media != new MxcManagedCompiler().sounds(digest, source), "no retention across scans");
            var candidate = media.select(c -> { throw new AssertionError("Vorbis has no size election"); });
            var direct = SoundMediaGeneration.normalize(source, digest.getInt(0), c -> 0);
            check(candidate.firstPage().equals(direct.firstPage())
                && Arrays.equals(candidate.chunks(), direct.chunks()), "managed and standalone bytes agree");
            check(candidate.firstPage().isReadOnly() && Arrays.stream(candidate.chunks()).allMatch(ByteBuffer::isReadOnly),
                "read-only audio views");
            candidate.firstPage().get();
            candidate.chunks()[0].get();
            check(candidate.firstPage().position() == 0 && candidate.chunks()[0].position() == 0,
                "alias reads do not share positions");
            int size = candidate.firstPage().remaining()
                + Arrays.stream(candidate.chunks()).mapToInt(ByteBuffer::remaining).sum();
            check(media.encodedBytes() == size, "charged for all audio bytes");
            byte[] alternate = Files.readAllBytes(BUILTIN.resolve("wine_fox/15_kluonoa/sounds/horn.ogg"));
            check(media != compiler.sounds(ByteBuffer.wrap(MxcContainerWriter.hash(alternate)), alternate),
                "a different recording is converted independently");
            byte[] corrupt = source.clone();
            corrupt[0] = 0;
            try {
                compiler.sounds(ByteBuffer.wrap(MxcContainerWriter.hash(corrupt)), corrupt);
                throw new AssertionError("Damaged input reused an unrelated sound");
            } catch (IOException expected) {
                check(compiler.sounds(digest, source) == media, "invalid source did not retire valid audio");
            }
            Thread.currentThread().interrupt();
            try {
                compiler.sounds(digest, source);
                throw new AssertionError("Cancelled call took a cache hit");
            } catch (InterruptedIOException expected) {
                check(Thread.currentThread().isInterrupted(), "cancelled hit preserves interruption");
            } finally {
                Thread.interrupted();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IOException(failure);
        } finally {
            workers.shutdownNow();
        }
    }

    private static MixelMessage info(Compiled compiled) throws IOException {
        return MixelMessage.read(compiled.container().payload("manifest")).message(3);
    }

    private static Compiled compile(RawYsmModel raw, Path file) throws IOException {
        var diagnostics = new ArrayList<Diagnostic>();
        try (var staging = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
            var result = new MxcManagedCompiler().compile(raw, "managed/fixture", diagnostics::add, staging);
            check(staging.isOpen() && staging.size() == result.container().expectedInlineFileSize(),
                "borrowed channel retains the verified inline file");
            check(!info(result).has(5), "no export metadata");
            check(diagnostics.equals(List.of(new Diagnostic(Kind.MOLANG_SYNTAX_DEGRADED,
                "motion/poses.json#animation/custom/blend-weight", "expected ';' or end of source", 0, 14))),
                "one recovered diagnostic per authored expression " + diagnostics);
            return result;
        }
    }

    private static void checkChannel(RawYsmModel raw, Path file) throws IOException {
        var compiler = new MxcManagedCompiler();
        byte[] before = Files.readAllBytes(file);
        try (var staging = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            try {
                compiler.compile(raw, "nonempty", ignored -> {}, staging);
                throw new AssertionError("managed compile overwrote existing content");
            } catch (IOException expected) {
                check(staging.isOpen() && Arrays.equals(before, Files.readAllBytes(file)), "nonempty file intact");
            }
            staging.truncate(0);
            Thread.currentThread().interrupt();
            try {
                compiler.compile(raw, "cancel", ignored -> {}, staging);
                throw new AssertionError("interrupted import wrote a file");
            } catch (InterruptedIOException expected) {
                check(Thread.currentThread().isInterrupted() && staging.isOpen(), "interrupt and channel retained");
            } finally {
                Thread.interrupted();
            }
            check(staging.size() == 0, "pre-cancelled compilation did not stage data");
            try {
                compiler.compile(raw, "cancel-during-lowering", ignored -> Thread.currentThread().interrupt(),
                    staging);
                throw new AssertionError("interrupted lowering completed");
            } catch (InterruptedIOException expected) {
                check(Thread.currentThread().isInterrupted() && staging.isOpen(), "cancel while compiling a clip");
            } finally {
                Thread.interrupted();
            }
            check(staging.size() == 0, "interrupted lowering leaves the channel empty");
        }
    }

    private static void checkUnreferencedChunk(RawYsmModel raw, Path file) throws IOException {
        var writer = new MxcContainerWriter(raw.properties.stableModelId, raw.metadata.name);
        byte[] manifest = new MxcRawModelWriter(raw, writer).assembleManaged();
        writer.addDirect("unused", "", 0, new byte[] { 1 });
        try (var staging = FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            writer.write(staging, manifest);
        }
        byte[] bytes = Files.readAllBytes(file);
        var original = new MxcContainer(bytes);
        writer.verifyChunks(original, manifest);
        bytes[original.chunkInfo("unused").offset()] ^= 1;
        var corrupted = new MxcContainer(bytes);
        try {
            writer.verifyChunks(corrupted, manifest);
            throw new AssertionError("corruption in an unused chunk went undetected");
        } catch (IOException expected) {
            check(expected.getMessage().contains("verification failed"),
                "all staged chunks verified independently of manifest references");
        }
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError("Managed MXC " + detail);
        passed++;
    }
}
