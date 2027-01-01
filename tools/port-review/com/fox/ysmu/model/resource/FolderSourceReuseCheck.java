package com.fox.ysmu.model.resource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;

import com.fox.ysmu.diagnostics.RuntimeTrace;
import com.fox.ysmu.diagnostics.StorageTrace;
import com.fox.ysmu.diagnostics.TraceCategory;
import com.fox.ysmu.model.catalog.ModelScanReport.RawSourceFailure;
import com.fox.ysmu.model.format.ZipModelFormat;
import com.fox.ysmu.model.resource.mxc.MxcManagedSupport;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.util.Md5Utils;
import com.google.gson.JsonParseException;

/** ModelHashCanonicalizer.java:16-34 and GeoBuilder.java:96-195,276-355, including 1.7 cache compatibility. */
public final class FolderSourceReuseCheck {

    private static final String MANIFEST = """
        {"properties":{"icon":"skin.png"},"files":{"player":{
          "model":{"main":"shape.json","arm":"shape.json"},"texture":["skin.png"]}}}
        """;
    private static final String SHAPE = """
        {"format_version":"1.12.0","minecraft:geometry":[{
          "description":{"identifier":"geometry.reuse","texture_width":32,"texture_height":16},
          "bones":[{"name":"root","mirror":true,"cubes":[
            {"origin":[1,2,3],"size":[2.5,4.25,1.5],"uv":[-8,3]},
            {"origin":[1,2,3],"size":[0,2,3],"mirror":true,"uv":{
              "east":{"uv":[-1,2],"uv_size":[3,-4]},"up":{"uv":[7,5],"uv_size":[-1,-3]}}},
            {"origin":[-1,3,7],"size":[3.25,4,9],"rotation":[13,-37,53],"pivot":[1.25,-2,7],"uv":[1,2]}
          ]}]
        }]}
        """;

    private FolderSourceReuseCheck() {}

    public static void main(String[] args) throws Exception {
        checkOwnership();
        checkAnimationSource();
        checkKeyframeVectors();
        Path root = Files.createTempDirectory(Path.of("."), "ysmu-folder-reuse-");
        try (var input = FolderSourceReuseCheck.class.getResourceAsStream("/assets/ysmu/builtin/default/textures/default.png")) {
            check(input != null, "bundled skin missing from the test classpath");
            byte[] skin = input.readAllBytes();
            byte[] manifest = MANIFEST.getBytes(StandardCharsets.UTF_8);
            byte[] shape = SHAPE.getBytes(StandardCharsets.UTF_8);
            Files.write(root.resolve("ysm.json"), manifest);
            Files.write(root.resolve("shape.json"), shape);
            Files.write(root.resolve("skin.png"), skin);

            var expected = new ModelHashCanonicalizer();
            expected.add("manifest", "ysm.json", manifest);
            expected.add("model", "shape.json", shape);
            expected.add("texture", "skin.png", skin);
            expected.add("icon", "skin.png", skin);
            // The wire cache counts each path once, while canonical identity also distinguishes roles.
            String table = "shape.json" + Md5Utils.md5Hex(shape) + "skin.png" + Md5Utils.md5Hex(skin)
                + "ysm.json" + Md5Utils.md5Hex(manifest);
            try (var parser = new YSMFolderDeserializer(root)) {
                var raw = parser.deserialize();
                check(expected.modelId().equals(raw.properties.stableModelId), "role and path identity");
                check(Md5Utils.md5Hex(table.getBytes(StandardCharsets.UTF_8)).equals(raw.properties.sha256),
                    "legacy cache table");
                checkGeometry(raw.mainEntity.mainModel);
                checkGeometry(raw.mainEntity.armModel);
                checkArchiveReads(root, raw);
                checkManagedSupport(raw);
            }
            Files.writeString(root.resolve("shape.json"), SHAPE + "\n");
            try (var parser = new YSMFolderDeserializer(root)) {
                check(!expected.modelId().equals(parser.deserialize().properties.stableModelId), "fresh source on reload");
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println(
            "FOLDER_SOURCE_REUSE_RESULT identity=pass cache=pass bake=pass animation=pass zip=pass managed=pass");
    }

    private static void checkManagedSupport(RawYsmModel raw) {
        var player = raw.mainEntity;
        check(MxcManagedSupport.canCompile(raw), "ordinary folder with icon and no thumbnail");
        var button = new RawYsmModel.ExtraAnimationButton();
        raw.properties.extraAnimationButtons.add(button);
        var form = new RawYsmModel.ConfigForm();
        button.forms.add(form);
        form.type = "radio";
        check(!MxcManagedSupport.canCompile(raw), "missing radio assignment and labels");
        form.labels.put("action", "v.mode=1;");
        check(MxcManagedSupport.canCompile(raw), "action-only radio");
        form.type = "range";
        check(!MxcManagedSupport.canCompile(raw), "missing range assignment");
        form.defaultValue = "v.mode";
        form.type = "unknown";
        check(!MxcManagedSupport.canCompile(raw), "unprojectable control");
        form.type = "range";

        var files = player.animationControllerFiles;
        var first = new RawYsmModel.RawAnimationControllerFile();
        first.name = "Actions";
        var second = new RawYsmModel.RawAnimationControllerFile();
        second.name = "Actions";
        files.add(first);
        files.add(second);
        check(!MxcManagedSupport.canCompile(raw), "repeated file stem");
        second.name = "actions";
        check(MxcManagedSupport.canCompile(raw), "case-sensitive controller file names");
        YSMFolderDeserializer.parseAnimationControllers("""
            {"animation_controllers":{"walk":{"states":{"idle":{"blend_via_shortest_path":true}}}}}
            """.getBytes(StandardCharsets.UTF_8), second.controllers);
        check(!MxcManagedSupport.canCompile(raw), "shortest path flag");
        files.remove(second);

        // Check the structured clip alone. Its source bytes need not be retained or parsed again.
        var animations = player.animationFiles;
        var extensions = List.of("\"anim_speed\":0", "\"anim_time_update\":\"q.anim_time\"", "\"particle_effects\":{}");
        for (String extension : extensions) {
            String json = "{\"animations\":{\"ordinary\":{},\"clip\":{" + extension + "}}}";
            var file = YSMFolderDeserializer.parseAnimations(json.getBytes(StandardCharsets.UTF_8), false);
            animations.put("fp_arm", file);
            check(!MxcManagedSupport.canCompile(raw), extension);
            check(file.animations.size() == 2, "eligibility must not filter clips");
        }
        var particles = animations.remove("fp_arm");
        var audio = YSMFolderDeserializer.parseAnimations("""
            {"animations":{" particle_effects ":{"sound_effects":{"0":{"effect":"particle_effects"}}}}}
            """.getBytes(StandardCharsets.UTF_8), false);
        animations.put("main", audio);
        check(MxcManagedSupport.canCompile(raw), "authored clip names and sound events");

        var replacement = new RawYsmModel.RawSubEntity();
        replacement.model = player.mainModel;
        replacement.matchIds = new String[] { "minecraft:arrow" };
        replacement.textures.putAll(player.textures);
        replacement.animationFiles.put("arrow", audio);
        raw.projectiles.put("arrow", replacement);
        check(MxcManagedSupport.canCompile(raw), "single named replacement file");
        replacement.textures.put("second", player.textures.get("skin"));
        check(!MxcManagedSupport.canCompile(raw), "multiple replacement texture sets");
        replacement.textures.remove("second");
        replacement.animationFiles.put("other", audio);
        check(!MxcManagedSupport.canCompile(raw), "multiple replacement animation files");
        replacement.animationFiles.remove("other");
        replacement.animationFiles.put("arrow", particles);
        check(!MxcManagedSupport.canCompile(raw), "projectile particle clip");
        raw.projectiles.clear();
        replacement.matchIds = new String[] { "minecraft:horse" };
        replacement.animationFiles.clear();
        replacement.animationControllerFiles.add(second);
        raw.vehicles.put("horse", replacement);
        check(!MxcManagedSupport.canCompile(raw), "vehicle shortest path flag");
        replacement.animationControllerFiles.clear();
        check(MxcManagedSupport.canCompile(raw), "vehicle without programs");
        replacement.textures.clear();
        check(!MxcManagedSupport.canCompile(raw), "missing replacement texture");
    }

    // CaptureData.java:86-106. The ZIP root is private. Passing its path through the ordinary
    // directory entry point still performs every read, even when the path looks like staging.
    private static void checkArchiveReads(Path root, RawYsmModel expected) throws Exception {
        Path file = root.resolve("model.zip");
        var members = List.of("ysm.json", "skin.png", "shape.json");
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            for (var name : members) {
                zip.putNextEntry(new ZipEntry("wrapped/" + name));
                Files.copy(root.resolve(name), zip);
                zip.closeEntry();
            }
        }
        // A renamed 7z is still read by the 7z decoder.
        Path seven = root.resolve("renamed.zip");
        try (var output = new SevenZOutputFile(seven.toFile())) {
            for (var name : members) {
                var member = root.resolve(name);
                output.putArchiveEntry(output.createArchiveEntry(member.toFile(), name));
                output.write(Files.readAllBytes(member));
                output.closeArchiveEntry();
            }
        }
        var trace = RuntimeTrace.client();
        boolean enabled = trace.setting(TraceCategory.STORAGE);
        trace.set(TraceCategory.STORAGE, true);
        var reads = new AtomicInteger();
        trace.setDisplay((time, level, category, line) -> {
            if (line.contains("file_read operation=file target=MODEL")) reads.incrementAndGet();
        });
        try (var staged = ZipModelFormat.materialize(file); var binding = StorageTrace.use(trace.context())) {
            try (var other = ZipModelFormat.materialize(seven);
                var parser = YSMFolderDeserializer.forStagedArchive(other)) {
                parser.deserialize();
                check(reads.getAndSet(0) == 5, "7z keeps its existing directory reads");
            }
            try (var parser = new YSMFolderDeserializer(staged.root())) {
                parser.deserialize();
                check(reads.getAndSet(0) == 5, "plain directory reads every occurrence");
            }
            try (var parser = YSMFolderDeserializer.forStagedArchive(staged)) {
                var raw = parser.deserialize();
                check(reads.get() == 3, "one ZIP read per distinct path");
                check(expected.properties.stableModelId.equals(raw.properties.stableModelId), "ZIP role identity");
                check(expected.properties.sha256.equals(raw.properties.sha256), "ZIP legacy cache table");
                check(raw.previewImage == null && parser.diagnostics().isEmpty(), "ZIP optional preview and warnings");
                raw.iconImage[0] ^= 1;
                raw.mainEntity.mainModel.sourceJson[0] ^= 1;
                check(Arrays.equals(raw.mainEntity.textures.get("skin").data, expected.iconImage), "independent skin");
                check(Arrays.equals(raw.mainEntity.armModel.sourceJson, expected.mainEntity.armModel.sourceJson),
                    "independent arm source");
            }

            // Simulate a missing optional icon becoming available before the required texture read.
            Path skin = staged.root().resolve("skin.png");
            Files.delete(skin);
            try (var parser = YSMFolderDeserializer.forStagedArchive(staged)) {
                var raw = readWithEdit(parser, 2, skin, expected.iconImage);
                check(raw.iconImage == null && Arrays.equals(raw.mainEntity.textures.get("skin").data, expected.iconImage),
                    "failed lookups are retried and no capture crosses imports");
            }
            // Change the ordinary directory between the two occurrences of the same model member.
            try (var parser = new YSMFolderDeserializer(staged.root())) {
                readWithEdit(parser, 3, staged.root().resolve("shape.json"), (SHAPE + "\n").getBytes(StandardCharsets.UTF_8));
                throw new AssertionError("ordinary directory hid changed source");
            } catch (RawSourceFailure changed) {
                check(changed.getMessage().contains("Canonical source changed for model:shape.json"), "change diagnostic");
            }
        } finally {
            trace.setDisplay(null);
            trace.set(TraceCategory.STORAGE, enabled);
        }
    }

    private static RawYsmModel readWithEdit(YSMFolderDeserializer parser, int after, Path path, byte[] bytes)
        throws IOException {
        var remaining = new AtomicInteger(after);
        var failure = new AtomicReference<IOException>();
        RuntimeTrace.client().setDisplay((time, level, category, line) -> {
            if (line.contains("file_read operation=file target=MODEL") && remaining.decrementAndGet() == 0) {
                try {
                    Files.write(path, bytes);
                } catch (IOException error) {
                    failure.set(error);
                }
            }
        });
        try {
            return parser.deserialize();
        } finally {
            if (failure.get() != null) throw failure.get();
        }
    }

    private static void checkAnimationSource() {
        // Put a multibyte character across the UTF-8 reader's 8 KiB buffer boundary.
        String prefix = "{\"animations\":{\"";
        String name = "a".repeat(8191 - prefix.length()) + "\u52a8\u753b\ud83d\udc31";
        String json = prefix + name + """
            ":{"bones":{"root":{"rotation":{
              "2":"last","1":"first","0":"positive","-0":"negative",
              "invalid":{},"-1":{},"1.0":"second"
            }}}}}}
            """;
        var parsed = YSMFolderDeserializer.parseAnimations(json.getBytes(StandardCharsets.UTF_8), false);
        var animation = parsed.animations.get(name);
        check(animation != null && animation.length == 2f, "UTF-8 clip name and inferred duration");
        var frames = animation.boneAnimations.get(0).rotation;
        String[] order = { "negative", "positive", "first", "second", "last" };
        check(frames.size() == order.length, "invalid and negative keys are skipped");
        for (int i = 0; i < order.length; i++) {
            check(order[i].equals(frames.get(i).postData[0]), "stable timestamp order " + i);
        }
        try {
            YSMFolderDeserializer.parseAnimations((json + "{}").getBytes(StandardCharsets.UTF_8), false);
            throw new AssertionError("trailing document accepted");
        } catch (JsonParseException expected) {
            // JsonParser.parse(Reader) checks the remainder after the first value.
        }
    }

    // BoneKeyFrameList.java:33-38,57-90. The 1.7 raw model exposes both mutable arrays even for a scalar.
    private static void checkKeyframeVectors() {
        var parsed = YSMFolderDeserializer.parseAnimations("""
            {"animations":{"clip":{"bones":{"root":{
              "position":"v.height","scale":[1,2,3],"rotation":{
                "0":7, "1":{"vector":[4,5,6],"easing":"catmullrom"},
                "2":{"pre":"v.before"}, "3":{"post":[9],"pre":null},
                "4":{"pre":[1,"v.x",3],"post":"v.after","lerp_mode":"catmullrom"}
              }
            }}}}}
            """.getBytes(StandardCharsets.UTF_8), false);
        var bone = parsed.animations.get("clip").boneAnimations.get(0);
        var position = bone.position.get(0);
        var scale = bone.scale.get(0);
        var frames = bone.rotation;
        check(position.timestamp == 0f && position.interpolationMode == 0, "direct scalar defaults");
        check(Arrays.equals(position.postData, new Object[] { "v.height" }), "direct scalar");
        check(Arrays.equals(scale.postData, new Object[] { 1f, 2f, 3f }), "direct vector");
        check(frames.size() == 5 && Arrays.equals(frames.get(0).postData, new Object[] { 7f }), "timed scalar");
        check(frames.get(1).interpolationMode == 2 && Arrays.equals(frames.get(1).postData, new Object[] { 4f, 5f, 6f }),
            "vector easing");
        check(Arrays.equals(frames.get(2).postData, new Object[] { "v.before" }), "pre only");
        check(Arrays.equals(frames.get(3).postData, new Object[] { 9f }), "post only");
        var both = frames.get(4);
        check(both.hasPreData && both.interpolationMode == 2 && both.timestamp == 4f, "pre/post easing");
        check(Arrays.equals(both.preData, new Object[] { 1f, "v.x", 3f })
            && Arrays.equals(both.postData, new Object[] { "v.after" }), "distinct authored values");
        for (var frame : List.of(position, scale, frames.get(0), frames.get(1), frames.get(2), frames.get(3))) {
            check(!frame.hasPreData && frame.preData != frame.postData
                && Arrays.equals(frame.preData, new Object[] { 0f, 0f, 0f }), "independent default vector");
            frame.preData[0] = 8f;
        }
        try {
            YSMFolderDeserializer.parseAnimations("""
                {"animations":{"clip":{"bones":{"root":{"rotation":{"4":{"vector":[]},"2":{}}}}}}}
                """.getBytes(StandardCharsets.UTF_8), false);
            throw new AssertionError("malformed timed values accepted");
        } catch (IllegalArgumentException expected) {
            check("Expected pre or post at 2".equals(expected.getMessage()), "chronological validation order");
        }
    }

    private static void checkOwnership() {
        var copied = new ModelHashCanonicalizer();
        byte[] mutable = { 1, 2 };
        copied.add("model", "a.json", mutable);
        mutable[0] = 9;
        var owned = new ModelHashCanonicalizer();
        owned.addOwned("model", "a.json", new byte[] { 1, 2 });
        owned.addOwned("model", "a.json", new byte[] { 1, 2 });
        check(copied.modelId().equals(owned.modelId()), "public snapshot and duplicate owned reads");
        reject(owned, "a.json");
        reject(owned, "../a.json");
    }

    private static void reject(ModelHashCanonicalizer sources, String path) {
        try {
            sources.addOwned("model", path, new byte[] { 3 });
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("accepted changed or invalid source " + path);
    }

    private static void checkGeometry(RawYsmModel.RawGeometry geometry) {
        var cubes = geometry.bones.get(0).cubes;
        var box = cubes.get(0).faces;
        check(box.size() == 6, "box faces");
        exact(box.get(0).u, -5f / 32, -7f / 32, -7f / 32, -5f / 32);
        exact(box.get(0).v, 4f / 16, 4f / 16, 8f / 16, 8f / 16);
        exact(box.get(2).normal, 1, 0, 0);
        exact(box.get(2).positions[0], -3.5f / 16, 6.25f / 16, 4.5f / 16);
        exact(box.get(4).positions[0], -3.5f / 16, 6.25f / 16, 4.5f / 16);
        check(box.get(2).positions[0] != box.get(4).positions[0], "independent mutable corners");
        var flat = cubes.get(1).faces;
        check(flat.size() == 2, "sparse per-face UV");
        exact(flat.get(0).u, -1f / 32, 2f / 32, 2f / 32, -1f / 32);
        exact(flat.get(0).v, 2f / 16, 2f / 16, -2f / 16, -2f / 16);
        exact(flat.get(1).normal, -0f, 1, 0);
        exact(flat.get(1).positions[0], -1f / 16, 2f / 16, 3f / 16);
        // Same raw floats as the 0c6d058 folder bake with non-zero pivot and all three axes rotated.
        var north = cubes.get(2).faces.get(0);
        exact(north.normal, -0.17324476f, -0.6036912f, -0.77816653f);
        exact(north.positions[0], -0.59171176f, 0.10416444f, 0.37405813f);
    }

    private static void exact(float[] actual, float... expected) {
        check(Arrays.equals(actual, expected), Arrays.toString(actual) + " != " + Arrays.toString(expected));
    }

    private static void check(boolean valid, String detail) {
        if (!valid) throw new AssertionError(detail);
    }
}
