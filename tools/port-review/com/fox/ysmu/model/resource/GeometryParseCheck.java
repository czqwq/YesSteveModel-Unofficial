package com.fox.ysmu.model.resource;

import com.fox.ysmu.nativebridge.NativePhysics;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.resource.mxc.DefaultAnimationProfile;
import com.fox.ysmu.model.resource.mxc.RecordingCheck;
import com.fox.ysmu.client.render.PhysicsBonePose;
import com.fox.ysmu.client.render.PlayerPoses;
import net.minecraft.util.ResourceLocation;
import org.joml.Matrix4f;
import software.bernie.geckolib3.geo.RenderContext;
import software.bernie.geckolib3.geo.render.built.GeoBone;
import software.bernie.geckolib3.geo.render.built.GeoModel;
import com.fox.ysmu.nativebridge.NativePhysics.Root;
import com.fox.ysmu.nativebridge.NativePhysics.Action;
import com.fox.ysmu.nativebridge.NativePhysics.Result;
import com.fox.ysmu.model.resource.mxc.PlayerPhysics.Prepared;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import com.fox.ysmu.Config;
import com.eliotlash.mclib.math.IValue;
import software.bernie.geckolib3.core.molang.MolangActionPermission;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.imageio.ImageIO;

import com.fox.ysmu.model.resource.pojo.RawYsmModel;

import rip.ysm.security.YSMByteBuf;

import software.bernie.geckolib3.geo.raw.pojo.Converter;

/**
 * 冷 processing 优化：{@code YSMFolderDeserializer.parseGeometry} 以前先 {@code Converter.fromJsonString} 绑定整棵
 * Jackson POJO 再丢掉，随后又用 Gson 建同一份树。此夹具锁定替换后的结构门：
 * <ul>
 * <li>旧 Jackson 绑定拒绝的结构，新的 Gson 树校验也必须拒绝；</li>
 * <li>旧绑定接受的合法几何，解析出的 identifier / 骨骼 / 枢轴保持不变；</li>
 * <li>重复键、缺省 bones、空对象等旧行为保持（含“最后出现的键生效”）；</li>
 * <li>旧 Jackson 的 Boolean 接受范围保持：字符串 trim 后只认 {@code true/True/false/False}，{@code ""} 与
 * {@code "null"} 视为空值，整数 token 按“非 0”读，{@code "TRUE"} 与 {@code "1"} 仍被拒绝；<b>烘焙值仍按基线
 * Gson</b>：同一输入的面签名和同步载荷与 {@code 86c8923} 写出的缓存一致（{@code " true "}、{@code 1}、
 * {@code -1} 为 false），否则 bake 版本 16 的旧缓存会在哈希不变时被复用成另一种几何；</li>
 * <li>结构错误的异常来自新的结构校验，而不是 Jackson（HEAD 上这一条是红灯；它证明新门在跑，不单独证明
 * 被丢弃的 Jackson 调用已删——后者由生产代码 diff 与基准证明）。</li>
 * </ul>
 * 端到端部分用真实 {@code ysm.json} 走 main/arm、projectile、vehicle 三个调用点，并验证坏子实体只丢自己。
 */
public final class GeometryParseCheck {

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    public static void run() throws Exception {
        Path root = Files.createTempDirectory("ysmu-geometry-parse-check");
        try {
            checkEndToEnd(root);
            Path empty = root.resolve("empty");
            Files.createDirectories(empty);
            YSMFolderDeserializer reader = new YSMFolderDeserializer(empty);
            Method parseGeometry = YSMFolderDeserializer.class.getDeclaredMethod(
                "parseGeometry",
                byte[].class,
                int.class,
                String.class);
            parseGeometry.setAccessible(true);
            checkDifferentialCorpus(reader, parseGeometry);
            checkBooleanCoercion(reader, parseGeometry);
            checkTreeReadFailures(reader, parseGeometry);
            checkStrictDiagnostics(reader, parseGeometry);
            System.out.println("GEOMETRY_PARSE_RESULT pass=" + passed + " fail=0");
        } finally {
            try {
                deleteRecursively(root);
            } catch (IOException ignored) {
                // Best effort: a leftover temp directory must not turn a passing check red.
            }
        }
    }

    // ---------------------------------------------------------------- end to end

    // PlayerUpdatePropertiesTest.java:47-108, including absent vs explicit false across host sync.
    private static void checkPlayerUpdates(Path model) throws Exception {
        for (String key : List.of("individual_extra_player_update", "individual_shadow_player_update")) {
            for (String bad : List.of("null", "1", "0", "\"false\"", "\"true\"", "[]", "{}")) {
                String value = "{\"properties\":{\"" + key + "\":" + bad + "}," + ysmJson().substring(1);
                Files.write(model.resolve("ysm.json"), utf8(value));
                try (var loader = new YSMFolderDeserializer(model)) {
                    loader.deserialize();
                    check(false, "accepted " + key + " " + bad);
                } catch (IOException failure) {
                    check(failure.getMessage().contains("properties." + key), "diagnostic " + key + " " + bad);
                }
            }
        }
        Boolean[] values = { null, false, true };
        for (String version : List.of("2.6.5", "3.0.0", "3.0.0-rc.1", "4.0.0", "", "2..5")) {
            for (Boolean extra : values) {
                for (Boolean shadow : values) {
                    String properties = "\"origin_ver\":\"" + version + "\""
                        + (extra == null ? "" : ",\"individual_extra_player_update\":" + extra)
                        + (shadow == null ? "" : ",\"individual_shadow_player_update\":" + shadow);
                    Files.write(model.resolve("ysm.json"), utf8("{\"properties\":{" + properties + "}," + ysmJson().substring(1)));
                    boolean nativeEnabled = Config.ENABLE_RUST_NATIVE;
                    try (var loader = new YSMFolderDeserializer(model);
                        var payload = YSMBinarySerializer.serialize(loader.deserialize(), 32, true)) {
                        byte[] bytes = payload.toArray();
                        for (boolean nativeMode : new boolean[] { false, true }) {
                            Config.ENABLE_RUST_NATIVE = nativeMode;
                            try (var reader = new YSMBinaryDeserializer(bytes, 32)) {
                                var copy = reader.deserializeKeepOpen();
                                reader.parseYSMFooter(copy);
                                check(copy.properties.individualExtraPlayerUpdate == extra
                                    && copy.properties.individualShadowPlayerUpdate == shadow, "update presence " + properties);
                                boolean legacy = version.equals("2.6.5");
                                for (boolean direct : new boolean[] { true, false }) {
                                    var data = RawYsmModelAdapter.toLegacyModelData(copy, "display", direct);
                                    var geometry = direct ? data.getPreParsedGeometry().get("main")
                                        : Converter.fromJsonString(new String(data.getModel().get("main"), StandardCharsets.UTF_8));
                                    var props = geometry.getMinecraftGeometry()[0].getProperties();
                                    check(props.individualExtraPlayerUpdate() == (extra == null ? legacy : extra)
                                        && props.individualShadowPlayerUpdate() == (shadow == null ? legacy : shadow),
                                        "update defaults " + properties + " direct " + direct);
                                }
                                check(copy.footer.time == 0 && copy.footer.unkInt1 == 0, "footer alignment");
                            }
                        }
                    } finally {
                        Config.ENABLE_RUST_NATIVE = nativeEnabled;
                    }
                }
            }
        }
    }

    private static void checkEndToEnd(Path root) throws Exception {
        Path model = root.resolve("model");
        Files.createDirectories(model.resolve("models"));
        Files.createDirectories(model.resolve("textures"));
        Files.write(model.resolve("ysm.json"), utf8(ysmJson()));
        Files.write(model.resolve("models/main.json"), utf8(mainGeometry()));
        Files.write(model.resolve("models/arm.json"), utf8(armGeometry()));
        Files.write(model.resolve("models/arrow.json"), utf8(arrowGeometry()));
        Files.write(model.resolve("models/boat.json"), utf8(boatGeometry()));
        Files.write(model.resolve("models/bad_arrow.json"), utf8("{\"minecraft:geometry\":{}}"));
        Files.write(model.resolve("textures/skin.png"), pngBytes());

        RawYsmModel raw;
        try (YSMFolderDeserializer deserializer = new YSMFolderDeserializer(model)) {
            raw = deserializer.deserialize();
        }
        check(!raw.properties.allCutout, "no culling property");
        checkPlayerUpdates(model);
        checkPhysics(model);
        for (String properties : List.of("\"force_culling\":true", "\"all_cutout\":true",
            "\"force_culling\":false,\"all_cutout\":true", "\"all_cutout\":false,\"force_culling\":true")) {
            Files.write(model.resolve("ysm.json"), utf8("{\"properties\":{" + properties + "}," + ysmJson().substring(1)));
            try (YSMFolderDeserializer deserializer = new YSMFolderDeserializer(model)) {
                check(deserializer.deserialize().properties.allCutout, "culling aliases " + properties);
            }
        }
        Files.write(model.resolve("ysm.json"), utf8(ysmJson()));
        check(raw.mainEntity.mainModel != null, "main geometry parsed");
        check("geometry.main".equals(raw.mainEntity.mainModel.identifier), "main geometry identifier");
        check(raw.mainEntity.mainModel.bones.size() == 2, "main geometry bone count");
        check("root".equals(raw.mainEntity.mainModel.bones.get(0).name), "main geometry root bone");
        check(raw.mainEntity.mainModel.textureWidth == 64f, "main geometry texture width");
        check(raw.mainEntity.mainModel.bones.get(0).cubes.size() == 1, "main geometry root cube count");
        check(
            raw.mainEntity.mainModel.bones.get(0).cubes.get(0).faces.size() == 6,
            "main geometry root cube keeps all six faces");
        RawYsmModel.RawBone child = raw.mainEntity.mainModel.bones.get(1);
        check("child".equals(child.name), "main geometry child bone");
        check(
            child.pivot[0] == -1f && child.pivot[1] == 2f && child.pivot[2] == 3f,
            "main geometry child pivot keeps the X flip");
        check(raw.mainEntity.armModel != null, "arm geometry parsed");
        check("geometry.arm".equals(raw.mainEntity.armModel.identifier), "arm geometry identifier");
        check(raw.mainEntity.armModel.bones.size() == 1, "arm geometry bone count");
        check(raw.projectiles.containsKey("projectile_0"), "projectile geometry parsed");
        check(
            "geometry.arrow".equals(raw.projectiles.get("projectile_0").model.identifier),
            "projectile geometry identifier");
        check(!raw.projectiles.containsKey("projectile_1"), "malformed projectile dropped alone");
        check(raw.vehicles.containsKey("vehicle_0"), "vehicle geometry parsed");
        check(
            "geometry.boat".equals(raw.vehicles.get("vehicle_0").model.identifier),
            "vehicle geometry identifier");
        checkTargetMaterials(raw);
    }

    private static void checkTargetMaterials(RawYsmModel raw) throws Exception {
        var projectile = raw.projectiles.get("projectile_0");
        var vehicle = raw.vehicles.get("vehicle_0");
        projectile.model.sourceJson = null;
        vehicle.model.sourceJson = null;
        projectile.matchIds = new String[] { "arrow" };
        vehicle.matchIds = new String[] { "boat" };
        raw.properties.defaultTexture = "alternate";
        raw.properties.originVer = "2.6.0";
        raw.properties.allCutout = true;
        var variant = new RawYsmModel.RawTexture();
        variant.name = "alternate";
        variant.sourceFileName = "unrelated.png";
        variant.width = variant.height = 8;
        variant.imageFormat = 2;
        variant.data = pngBytes(0xffcc2200);
        for (int role : new int[] { 1, 2 }) {
            var component = new RawYsmModel.RawTexture.SubTexture();
            component.specularType = role;
            component.width = component.height = 8;
            component.imageFormat = 2;
            component.data = pngBytes(role == 1 ? 0xff8080ff : 0xff22bb44);
            variant.subTextures.add(component);
        }
        projectile.textures.put(variant.name, variant);
        for (boolean direct : new boolean[] { true, false }) {
            var model = RawYsmModelAdapter.toLegacyModelData(raw, "display", direct);
            for (String part : List.of("projectile_arrow", "vehicle_boat")) {
                var geometry = direct ? model.getPreParsedGeometry().get(part)
                    : Converter.fromJsonString(new String(model.getModel().get(part), StandardCharsets.UTF_8));
                var props = geometry.getMinecraftGeometry()[0].getProperties();
                var expected = part.equals("projectile_arrow") ? "alternate.png" : "skin.png";
                check(expected.equals(props.getDefaultTexture()), "target texture " + part + " direct=" + direct);
                check(model.getTexture().containsKey(part + "_" + expected), "published texture " + part);
                if (part.equals("projectile_arrow")) {
                    var key = part + "_" + expected;
                    check(Arrays.equals(model.getTexture().get(key), variant.data), "live projectile UV");
                    for (var component : variant.subTextures) {
                        check(Arrays.equals(model.getPbrComponents().get(key).get(component.specularType), component.data),
                            "live projectile component " + component.specularType);
                    }
                }
                check(Boolean.TRUE.equals(props.getForceCulling())
                    && props.getOriginVersion() == ModelOriginVersion.fromModVersion(raw.properties.originVer),
                    "target material settings " + part + " direct=" + direct);
            }
        }
        var firstProjectile = projectile.textures.values().iterator().next();
        var firstVehicle = vehicle.textures.values().iterator().next();
        check(!Arrays.equals(firstProjectile.data, variant.data) && !Arrays.equals(firstVehicle.data, variant.data),
            "replacement texture pixels differ from the first entries");
        checkReopenedMaterials(raw, variant, firstVehicle);
        vehicle.textures.put(variant.name, variant);
        checkReopenedMaterials(raw, variant, variant);
        raw.properties.defaultTexture = "missing";
        checkReopenedMaterials(raw, firstProjectile, firstVehicle);
        checkReplacementSelection(raw, projectile.model, vehicle.model, variant, firstVehicle);
    }

    // ClientCatalogProjection.java:79-91. The first matching textured target owns all its resources.
    // decoder.cc:1184-1197. A repeated single match in the v32 vector must survive both decoders.
    private static void checkReplacementSelection(RawYsmModel raw, RawYsmModel.RawGeometry arrow,
        RawYsmModel.RawGeometry boat, RawYsmModel.RawTexture variant, RawYsmModel.RawTexture skin) throws Exception {
        var first = replacement(arrow, variant, "first", "minecraft:arrow");
        var duplicate = replacement(boat, skin, "duplicate", "minecraft:arrow");
        var later = replacement(boat, skin, "later", "arrow", "minecraft:arrow", "egg", "other:arrow", "egg");
        var boatOnly = replacement(boat, skin, null, "boat", "#minecraft:boat");
        var cart = replacement(arrow, variant, "cart", "boat", "minecraft:boat", "minecart");
        var empty = replacement(boat, null, "empty", "minecraft:arrow");
        raw.projectiles.clear();
        raw.projectiles.put("empty", empty);
        raw.projectiles.put("first", first);
        raw.projectiles.put("duplicate", duplicate);
        raw.projectiles.put("later", later);
        raw.vehicles.clear();
        raw.vehicles.put("boat", boatOnly);
        raw.vehicles.put("cart", cart);
        for (boolean direct : new boolean[] { false, true }) {
            checkWinners(RawYsmModelAdapter.toLegacyModelData(raw, "display", direct), direct, first, later, boatOnly, cart);
        }
        raw.projectiles.remove("empty"); // The v32 replacement slot always contains a texture.
        boolean saved = Config.ENABLE_RUST_NATIVE;
        try (var payload = YSMBinarySerializer.serialize(raw, 32, true)) {
            byte[] bytes = payload.toArray();
            for (boolean nativeMode : new boolean[] { false, true }) {
                Config.ENABLE_RUST_NATIVE = nativeMode;
                try (var reader = new YSMBinaryDeserializer(bytes, 32)) {
                    var copy = reader.deserializeKeepOpen();
                    reader.parseYSMFooter(copy);
                    check(copy.projectiles.size() == 3 && copy.vehicles.size() == 2,
                        "preserve repeated v32 match native=" + nativeMode);
                    checkWinners(RawYsmModelAdapter.toLegacyModelData(copy, "display", true), true,
                        first, later, boatOnly, cart);
                }
            }
        } finally {
            Config.ENABLE_RUST_NATIVE = saved;
        }
        first.identifier = "minecraft:arrow";
        first.matchIds = null;
        var legacy = RawYsmModelAdapter.toLegacyFolderData(raw, "display");
        check(legacy.getModel().containsKey("projectile_minecraft:arrow")
            && !legacy.getReplacementDomains().containsKey("projectile_minecraft:arrow"),
            "legacy identifier wins without borrowing a shadowed domain");
    }

    private static RawYsmModel.RawSubEntity replacement(RawYsmModel.RawGeometry geometry,
        RawYsmModel.RawTexture texture, String clip, String... matches) {
        var target = new RawYsmModel.RawSubEntity();
        target.matchIds = matches;
        target.model = geometry;
        if (texture != null) target.textures.put(texture.name, texture);
        if (clip != null) {
            target.animationFiles.put("main", YSMFolderDeserializer.parseAnimations(
                utf8("{\"animations\":{\"" + clip + "\":{\"loop\":true}}}"), false));
            var file = new RawYsmModel.RawAnimationControllerFile();
            YSMFolderDeserializer.parseAnimationControllers(
                utf8("{\"animation_controllers\":{\"" + clip + "\":{\"states\":{\"default\":{}}}}}"), file.controllers);
            target.animationControllerFiles.add(file);
        }
        return target;
    }

    private static void checkWinners(ModelData data, boolean direct, RawYsmModel.RawSubEntity first,
        RawYsmModel.RawSubEntity later, RawYsmModel.RawSubEntity boat, RawYsmModel.RawSubEntity cart) throws Exception {
        var keys = (direct ? data.getPreParsedGeometry().keySet() : data.getModel().keySet()).stream()
            .filter(key -> key.startsWith("projectile_") || key.startsWith("vehicle_")).toList();
        check(keys.equals(List.of("projectile_minecraft:arrow", "projectile_egg", "projectile_other:arrow",
            "vehicle_boat", "vehicle_#minecraft:boat", "vehicle_minecart")), "winning replacement order " + keys);
        check(data.getTexture().size() == keys.size() + 1, "one skin and no textures from shadowed targets");
        var expected = List.of(first, later, later, boat, boat, cart);
        for (int i = 0; i < keys.size(); i++) {
            var key = keys.get(i);
            var owner = expected.get(i);
            var geometry = direct ? data.getPreParsedGeometry().get(key)
                : Converter.fromJsonString(new String(data.getModel().get(key), StandardCharsets.UTF_8));
            var properties = geometry.getMinecraftGeometry()[0].getProperties();
            check(owner.model.identifier.equals(properties.getIdentifier()), "geometry owner " + key);
            var kind = key.substring(0, key.indexOf('_'));
            var domain = DefaultAnimationProfile.replacementDomain(kind, Arrays.asList(owner.matchIds));
            check(domain.equals(data.getReplacementDomains().get(key)), "complete match domain " + key);
            var texture = owner.textures.values().iterator().next();
            var textureKey = key + "_" + properties.getDefaultTexture();
            check(Arrays.equals(texture.data, data.getTexture().get(textureKey)), "UV owner " + key);
            var components = data.getPbrComponents().get(textureKey);
            check(components.size() == texture.subTextures.size(), "PBR count " + key);
            for (var component : texture.subTextures) {
                check(Arrays.equals(components.get(component.specularType), component.data), "PBR owner " + key);
            }
            var controller = data.getAnimation().get(kind + "_ctrl_" + key.substring(kind.length() + 1));
            if (owner.animationFiles.isEmpty()) {
                check(controller == null && !data.getAnimation().containsKey(key)
                    && !data.getPreParsedAnimations().containsKey(key), "empty winner inherits no sibling files " + key);
            } else {
                var clips = direct ? data.getPreParsedAnimations().get(key)
                    : YSMFolderDeserializer.parseAnimations(data.getAnimation().get(key), false);
                var names = owner.animationFiles.get("main").animations.keySet();
                check(clips.animations.keySet().equals(names), "clip owner " + key);
                var file = new RawYsmModel.RawAnimationControllerFile();
                YSMFolderDeserializer.parseAnimationControllers(controller, file.controllers);
                check(file.controllers.keySet().equals(names), "controller owner " + key);
            }
        }
    }

    // The v32 replacement slot has no texture name. Check the actual UV and attached components after
    // decoding and rebuilding the renderer's lookup keys, including the native-backed path when available.
    private static void checkReopenedMaterials(RawYsmModel raw, RawYsmModel.RawTexture arrow,
        RawYsmModel.RawTexture boat) throws Exception {
        boolean saved = Config.ENABLE_RUST_NATIVE;
        try (var payload = YSMBinarySerializer.serialize(raw, 32, true)) {
            byte[] bytes = payload.toArray();
            for (boolean nativeMode : new boolean[] { false, true }) {
                Config.ENABLE_RUST_NATIVE = nativeMode;
                try (var reader = new YSMBinaryDeserializer(bytes, 32)) {
                    var copy = reader.deserializeKeepOpen();
                    reader.parseYSMFooter(copy);
                    var data = RawYsmModelAdapter.toLegacyModelData(copy, "display", true);
                    for (String part : List.of("projectile_arrow", "vehicle_boat")) {
                        var expected = part.equals("projectile_arrow") ? arrow : boat;
                        var properties = data.getPreParsedGeometry().get(part).getMinecraftGeometry()[0].getProperties();
                        var key = part + "_" + properties.getDefaultTexture();
                        var label = part + " default=" + raw.properties.defaultTexture + " native=" + nativeMode;
                        check(Arrays.equals(data.getTexture().get(key), expected.data), "reopened UV " + label);
                        var components = data.getPbrComponents().get(key);
                        check(components.size() == expected.subTextures.size(), "reopened PBR count " + label);
                        for (var component : expected.subTextures) {
                            check(Arrays.equals(components.get(component.specularType), component.data),
                                "reopened PBR " + component.specularType + " " + label);
                        }
                    }
                }
            }
        } finally {
            Config.ENABLE_RUST_NATIVE = saved;
        }
    }

    private static void checkNativePhysics(Prepared plan, float[] initial, float[] sample) {
        if (!NativePhysics.available()) {
            check(!System.getProperty("os.name").startsWith("Windows") || !System.getProperty("os.arch").equals("amd64"),
                "bundled Windows physics library");
            return;
        }
        float[] pose = new float[28];
        for (int i : new int[] {6, 7, 8, 20, 21, 22}) pose[i] = 1;
        var root = new Root(0, 0, 0, 0, 0, 0, 1);
        float[] delta = new float[7];
        var binding = new NativePhysics(plan, initial, sample);
        try (binding) {
            var header = RecordingCheck.header(plan, binding);
            check(plan.dynamicCount == 1 && binding.boneIndex(0) == 1, "native sorted dynamic indices");
            check(binding.process(0, Action.HOLD, 0, root, pose, null, delta) == Result.SKIPPED, "validate hold");
            binding.setDebugContactCapture(0, true);
            if (initial != null) check(binding.resolve(initial), "native template resolution");
            check(binding.process(0, Action.RESET, 0, root, pose, sample, delta) == Result.RESET, "native reset");
            var resetSnapshot = binding.snapshot(0, true);
            check(binding.process(0, Action.REUSE, 0, root, pose, null, delta) == Result.SKIPPED, "native reuse");
            check(binding.process(1, Action.RESET, 0, root, pose, sample, delta) == Result.RESET, "inventory world");
            check(binding.process(0, Action.ADVANCE, 0.05, new Root(0.1, 0, 0, 0, 0, 0, 1), pose, sample, delta)
                == Result.OK, "native advance");
            for (float value : delta) check(Float.isFinite(value), "finite Jolt delta");
            check(Math.abs(delta[0]) + Math.abs(delta[3]) + Math.abs(delta[4]) + Math.abs(delta[5]) > 0.000001,
                "physical displacement " + Arrays.toString(delta));
            var diagnostic = binding.snapshot(0, true);
            check(diagnostic.contactsSampled() && diagnostic.hasGravityFactors() && diagnostic.bodyCount() == 3
                && diagnostic.jointCount() == 1 && diagnostic.distanceJointCount() == 0, "recording snapshot");
            check(diagnostic.body(0).shape() == 1 && diagnostic.joint(0).bodyA() != diagnostic.joint(0).bodyB()
                && diagnostic.gravity().y() == sample[1], "debug layout");
            RecordingCheck.run(header, pose, delta, resetSnapshot, diagnostic);
            binding.setDebugContactCapture(0, false);
            var model = new GeoModel();
            var parent = new GeoBone();
            var child = new GeoBone();
            parent.name = "root";
            child.name = "child";
            child.parent = parent;
            parent.childBones.add(child);
            model.topLevelBones.add(parent);
            var draw = new PhysicsBonePose(model, plan.bones, plan.dynamicCount);
            child.setRotationX(0.125f);
            child.setPositionX(3);
            float[] before = draw.capture().clone();
            draw.apply(binding, delta);
            check(child.getPositionX() == 3 - 16 * delta[0] && parent.getPositionX() == 0,
                "parent-local metre to pixel conversion");
            draw.restore();
            check(Arrays.equals(before, draw.capture()), "restore animation after Jolt draw");
            float half = (float) Math.sqrt(0.5);
            draw.apply(binding, new float[] {1, 2, 3, half, 0, 0, half});
            check(Math.abs(child.getRotationX() - Math.PI / 2 - 0.125) < 1e-5 && child.getPositionX() == -13
                && child.getPositionY() == 32 && child.getPositionZ() == 48, "compose rotation and translation");
            var poses = new PlayerPoses();
            var slots = poses.slots(null, model, new ResourceLocation("ysmu", "physics"));
            slots.complete(PlayerPoses.Source.WORLD, RenderContext.NONE);
            draw.restore();
            var completed = slots.previousModelState().getPose(1, new Matrix4f());
            check(completed.equals(new Matrix4f().translate(13f / 16, 2, 3).rotateX((float) Math.PI / 2 + 0.125f),
                1e-5f), "completed WORLD retains Jolt delta after shared skeleton restoration");
            poses.clear();
            check(Arrays.equals(before, draw.capture()), "no cross-draw contamination");
            pose[6] = -1;
            check(binding.process(0, Action.ADVANCE, 0.05, root, pose, sample, delta) == Result.INVALID_INPUT
                && binding.invalidInput().contains("root"), "invalid scale and diagnostic");
        }
        binding.close();
        try {
            binding.process(0, Action.RESET, 0, root, pose, sample, delta);
            check(false, "closed world");
        } catch (IllegalStateException expected) {
            check(true, "closed world");
        }
    }

    private static void checkPhysics(Path model) throws Exception {
        String manifest = ysmJson().replace("\"player\":{", "\"player\":{\"physics\":\"physics.json\",");
        Files.write(model.resolve("ysm.json"), utf8(manifest));
        Path path = model.resolve("physics.json");
        for (String bad : List.of("", "{\"gravity\":[0,-101,0]}", "{\"unsupported\":true}",
            "{\"chains\":[{\"root_bone\":\"missing\",\"radius\":0.05}]}", "{\"rigid_bodies\":[{}]}", "{\"chains\":[{\"root_bone\":\"child\"}]}",
            "{\"distance_joints\":[{\"body_a\":0,\"body_b\":1}]}")) {
            if (!bad.isEmpty()) Files.write(path, utf8(bad));
            try (var loader = new YSMFolderDeserializer(model)) {
                loader.deserialize();
                check(false, "invalid physics accepted " + bad);
            } catch (IOException expected) {
                check(expected.getMessage().contains("physics"), "physics diagnostics " + bad);
            }
        }
        String collider = "{\"bone\":\"root\",\"shape\":{\"type\":\"sphere\",\"radius\":0.1}}";
        String chain = "{\"root_bone\":\"child\",\"radius\":0.05,\"endpoint_offset\":[0,-0.2,0]}";
        String source = "{\"gravity\":[0,\"-9.8 + query.health\",0],\"colliders\":[" + collider
            + "],\"chains\":[" + chain + "]}";
        Files.write(path, utf8(source));
        boolean saved = Config.ENABLE_RUST_NATIVE;
        try (var loader = new YSMFolderDeserializer(model)) {
            var raw = loader.deserialize();
            var physics = raw.mainEntity.physics;
            check(physics != null && physics.bodyCount() == 3 && physics.jointCount() == 1, "chain expansion");
            check(physics.pose().indexOf("child") == 1 && physics.pose().bone(1).parentIndex() == 0, "bind pose");
            check(physics.sourceCount() == 1, "compiled gravity program");
            var prepared = physics.prepare(List.of("root", "child"));
            check(prepared.specification().length > 0 && prepared.newInitial() == null, "compiled physics");
            check(prepared.programs().size() == 1 && prepared.programs().get(0).contains("health"), "source inventory");
            var values = prepared.newSample();
            check(prepared.sample(new IValue[] { () -> MolangActionPermission.isAllowed() ? 0 : -150 }, values)
                && values.length == 3 && values[1] == -100, "gravity limit and permission");
            check(prepared.sample(new IValue[] { () -> -10 }, values) && values[1] == -10, "sample reuse");
            checkNativePhysics(prepared, null, values);
            check(!prepared.sample(new IValue[] { () -> Double.NaN }, values), "reject invalid parameter");
            try {
                physics.prepare(List.of("child", "root"));
                check(false, "bad render order");
            } catch (IllegalArgumentException expected) {
                check(true, "render order rejected");
            }
            Files.write(path, utf8(source.replace("\"radius\":0.05", "\"radius\":\"query.health\"")));
            try (var another = new YSMFolderDeserializer(model)) {
                var plan = another.deserialize().mainEntity.physics.prepare(List.of("root", "child"));
                var initial = plan.newInitial();
                check(initial.length == 1 && plan.programs().size() == 2, "initial vs sample inventory");
                check(!plan.initialize(new IValue[] { () -> 1, () -> -1 }, initial), "negative radius rejected");
                check(plan.initialize(new IValue[] { () -> 1, () -> 0.125 }, initial) && initial[0] == 0.125f,
                    "radius bound in source order");
                check(plan.sample(new IValue[] { () -> -9, () -> Double.NaN }, values) && values[1] == -9,
                    "sample skips installation expression");
                checkNativePhysics(plan, initial, values);
            }
            raw.properties.individualExtraPlayerUpdate = false;
            try (var payload = YSMBinarySerializer.serialize(raw, 32, true)) {
                byte[] bytes = payload.toArray();
                byte[] truncated = Arrays.copyOf(bytes, SyncPlayerUpdates.SIZE + 3);
                try {
                    SyncPlayerUpdates.payloadOffset(truncated, SyncPlayerUpdates.flags(truncated));
                    check(false, "truncated physics frame");
                } catch (IllegalArgumentException expected) {
                    check(true, "truncated physics frame rejected");
                }
                for (boolean nativeMode : new boolean[] { false, true }) {
                    Config.ENABLE_RUST_NATIVE = nativeMode;
                    try (var reader = new YSMBinaryDeserializer(bytes, 32)) {
                        var copy = reader.deserializeKeepOpen();
                        reader.parseYSMFooter(copy);
                        check(Boolean.FALSE.equals(copy.properties.individualExtraPlayerUpdate), "physics and options");
                        check(Arrays.equals(copy.mainEntity.physics.encode(), physics.encode()), "physics round trip");
                        check(copy.mainEntity.physics.pose().size() == 2, "sync bind pose");
                        for (boolean structured : new boolean[] { false, true }) {
                            check(RawYsmModelAdapter.toLegacyModelData(copy, "display", structured).getPlayerPhysics()
                                == copy.mainEntity.physics, "retain definition in model payload");
                        }
                    }
                }
            }
        } finally {
            Config.ENABLE_RUST_NATIVE = saved;
        }
    }

    private static String ysmJson() {
        return "{\"metadata\":{\"name\":\"Geometry fixture\"},\"files\":{"
            + "\"player\":{\"model\":{\"main\":\"models/main.json\",\"arm\":\"models/arm.json\"},"
            + "\"texture\":[\"textures/skin.png\"]},"
            + "\"projectiles\":["
            + "{\"match\":[\"minecraft:arrow\"],\"model\":\"models/arrow.json\","
            + "\"texture\":\"textures/skin.png\"},"
            + "{\"match\":[\"minecraft:bad_arrow\"],\"model\":\"models/bad_arrow.json\","
            + "\"texture\":\"textures/skin.png\"}],"
            + "\"vehicles\":[{\"match\":[\"minecraft:boat\"],\"model\":\"models/boat.json\","
            + "\"texture\":\"textures/skin.png\"}]}}";
    }

    private static String mainGeometry() {
        return doc("{\"description\":{\"identifier\":\"geometry.main\",\"texture_width\":64,"
            + "\"texture_height\":64,\"visible_bounds_width\":2,\"visible_bounds_height\":3,"
            + "\"visible_bounds_offset\":[0,1,0]},\"bones\":["
            + "{\"name\":\"root\",\"pivot\":[0,0,0],\"cubes\":["
            + "{\"origin\":[-1,0,-1],\"size\":[2,2,2],\"uv\":[0,0]}]},"
            + "{\"name\":\"child\",\"parent\":\"root\",\"pivot\":[1,2,3],\"inflate\":0.5,"
            + "\"mirror\":true,\"cubes\":[{\"origin\":[-1,0,-1],\"size\":[2,2,2],"
            + "\"uv\":{\"north\":{\"uv\":[0,0],\"uv_size\":[2,2]}}}]}]}");
    }

    private static String armGeometry() {
        return doc("{\"description\":{\"identifier\":\"geometry.arm\",\"texture_width\":64,"
            + "\"texture_height\":64},\"bones\":[{\"name\":\"arm\",\"pivot\":[0,0,0],"
            + "\"cubes\":[{\"origin\":[-1,0,-1],\"size\":[2,2,2],\"uv\":[0,0]}]}]}");
    }

    private static String arrowGeometry() {
        return doc("{\"description\":{\"identifier\":\"geometry.arrow\"},"
            + "\"bones\":[{\"name\":\"arrow\",\"pivot\":[0,0,0]}]}");
    }

    private static String boatGeometry() {
        return doc("{\"description\":{\"identifier\":\"geometry.boat\"},"
            + "\"bones\":[{\"name\":\"boat\",\"pivot\":[0,0,0]}]}");
    }

    // ---------------------------------------------------------------- differential corpus

    /*
     * Known differences that are deliberately outside this corpus, because they are not type errors in the tree:
     * 1) Gson's lenient reader accepts single-quoted names/values, unquoted names, trailing commas in arrays and NaN
     *    literals; the old Jackson reader rejected them. These are not valid JSON, and the upload validator/client
     *    still run Jackson, so they are recorded in the round report rather than asserted here.
     * 2) A duplicate key whose first occurrence has the wrong type is rejected by Jackson's streamed bind, but the
     *    Gson tree keeps only the last occurrence; the last value is what the tree parser uses. The duplicate cases
     *    below are the valid-last-wins form.
     */
    private static void checkDifferentialCorpus(YSMFolderDeserializer reader, Method parseGeometry) {
        List<GeometryCase> accepted = new ArrayList<>();
        accepted.add(new GeometryCase(
            "valid main",
            mainGeometry(),
            2,
            "geometry.main",
            "root"));
        accepted.add(new GeometryCase("valid arm", armGeometry(), 1, "geometry.arm", "arm"));
        accepted.add(new GeometryCase(
            "missing bones",
            doc("{\"description\":{\"identifier\":\"geometry.nobones\"}}"),
            0,
            "geometry.nobones",
            null));
        accepted.add(new GeometryCase("empty object", "{}", 0, "", null));
        accepted.add(new GeometryCase(
            "null geometry element",
            "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[null,"
                + "{\"description\":{\"identifier\":\"geometry.nullfirst\"},"
                + "\"bones\":[{\"name\":\"b\"}]}]}",
            1,
            "geometry.nullfirst",
            "b"));
        accepted.add(new GeometryCase(
            "null bone element",
            doc("{\"bones\":[null,{\"name\":\"b\"}]}"),
            1,
            "",
            "b"));
        accepted.add(new GeometryCase(
            "format version 1.8.0",
            "{\"format_version\":\"1.8.0\",\"minecraft:geometry\":[{\"bones\":[{\"name\":\"b\"}]}]}",
            1,
            "",
            "b"));
        accepted.add(new GeometryCase(
            "format version 1.21.0",
            "{\"format_version\":\"1.21.0\",\"minecraft:geometry\":[{\"bones\":[{\"name\":\"b\"}]}]}",
            1,
            "",
            "b"));
        accepted.add(new GeometryCase(
            "duplicate geometry keys keep the last",
            "{\"format_version\":\"1.12.0\","
                + "\"minecraft:geometry\":[{\"description\":{\"identifier\":\"geometry.first\"},"
                + "\"bones\":[{\"name\":\"first\"}]}],"
                + "\"minecraft:geometry\":[{\"description\":{\"identifier\":\"geometry.last\"},"
                + "\"bones\":[{\"name\":\"last\"}]}]}",
            1,
            "geometry.last",
            "last"));
        accepted.add(new GeometryCase(
            "duplicate bones keep the last",
            doc("{\"bones\":[{\"name\":\"first\"}],\"bones\":[{\"name\":\"last\"}]}"),
            1,
            "",
            "last"));
        accepted.add(new GeometryCase(
            "comments",
            "{\"format_version\":\"1.12.0\",/* keep */\"minecraft:geometry\":["
                + "{\"bones\":[{\"name\":\"b\"}]}]}",
            1,
            "",
            "b"));
        accepted.add(new GeometryCase(
            "numeric strings",
            doc("{\"bones\":[{\"name\":\"b\",\"pivot\":[\"1\",2,3]}]}"),
            1,
            "",
            "b"));
        accepted.add(new GeometryCase(
            "locators",
            doc("{\"bones\":[{\"name\":\"b\",\"locators\":{\"a\":[1,2,3],"
                + "\"b\":{\"offset\":[1,2,3],\"ignore_inherited_scale\":true}}}]}"),
            1,
            "",
            "b"));
        accepted.add(new GeometryCase(
            "poly mesh",
            doc("{\"bones\":[{\"name\":\"b\",\"poly_mesh\":{\"normalized_uvs\":true,"
                + "\"positions\":[0,0,0],\"normals\":[0,1,0],\"uvs\":[0,0],"
                + "\"polys\":[[[0,1,2]]]}}]}"),
            1,
            "",
            "b"));
        accepted.add(new GeometryCase(
            "texture meshes",
            doc("{\"bones\":[{\"name\":\"b\",\"texture_meshes\":[{\"texture\":\"skin\","
                + "\"local_pivot\":[0,0,0],\"position\":[0,0,0],\"rotation\":[0,0,0],"
                + "\"scale\":[1,1,1]}]}]}"),
            1,
            "",
            "b"));
        accepted.add(new GeometryCase(
            "all description fields",
            doc("{\"description\":{\"identifier\":\"geometry.all\",\"texture_width\":64,"
                + "\"texture_height\":32,\"visible_bounds_width\":1,\"visible_bounds_height\":1,"
                + "\"visible_bounds_offset\":[0,1,0],\"ysm_origin_version\":18,"
                + "\"ysm_origin_release\":\"1.20\",\"ysm_model_id\":\"a/b@1\","
                + "\"ysm_default_texture\":\"default\",\"ysm_all_cutout\":true,"
                + "\"ysm_render_layers_first\":false,\"ysm_height_scale\":0.7,"
                + "\"ysm_width_scale\":0.7,\"animationArmsDown\":true,"
                + "\"preserve_model_pose\":false,\"ysm_extra_info\":{\"name\":\"n\","
                + "\"tips\":\"t\",\"license\":\"l\",\"authors\":[\"a\"],"
                + "\"extra_animation_names\":[\"x\"]}},\"bones\":[{\"name\":\"b\"}]}"),
            1,
            "geometry.all",
            "b"));
        accepted.add(new GeometryCase(
            "unknown fields",
            doc("{\"bones\":[{\"name\":\"b\",\"bogus\":{\"deep\":[1,2,{\"x\":true}]}}]}"),
            1,
            "",
            "b"));

        for (GeometryCase geometryCase : accepted) {
            check(jacksonAccepts(geometryCase.json), "old Jackson accepted: " + geometryCase.name);
            checkCase(reader, parseGeometry, geometryCase);
        }
        Outcome numeric = parse(
            reader,
            parseGeometry,
            doc("{\"bones\":[{\"name\":\"b\",\"pivot\":[\"1\",2,3]}]}"));
        check(numeric.ok(), "numeric strings parse");
        check(
            numeric.geometry.bones.get(0).pivot[0] == -1f
                && numeric.geometry.bones.get(0).pivot[1] == 2f
                && numeric.geometry.bones.get(0).pivot[2] == 3f,
            "numeric strings keep the same pivot values");

        List<GeometryCase> rejected = new ArrayList<>();
        rejected.add(new GeometryCase("root array", "[{\"bones\":[]}]", -1, null, null));
        rejected.add(new GeometryCase("root string", "\"x\"", -1, null, null));
        rejected.add(new GeometryCase(
            "geometry is an object",
            "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":{}}",
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "geometry is a string",
            "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":\"x\"}",
            -1,
            null,
            null));
        rejected.add(new GeometryCase("geometry element is a number", doc("1"), -1, null, null));
        rejected.add(new GeometryCase("bones is an object", doc("{\"bones\":{}}"), -1, null, null));
        rejected.add(new GeometryCase("bones is a string", doc("{\"bones\":\"x\"}"), -1, null, null));
        rejected.add(new GeometryCase("bone is a string", doc("{\"bones\":[\"x\"]}"), -1, null, null));
        rejected.add(new GeometryCase("name is an object", doc("{\"bones\":[{\"name\":{}}]}"), -1, null, null));
        rejected.add(new GeometryCase(
            "pivot is a string",
            doc("{\"bones\":[{\"name\":\"b\",\"pivot\":\"x\"}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "pivot element is an object",
            doc("{\"bones\":[{\"name\":\"b\",\"pivot\":[1,{}]}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "pivot element is an array",
            doc("{\"bones\":[{\"name\":\"b\",\"pivot\":[[1]]}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "pivot element is not numeric",
            doc("{\"bones\":[{\"name\":\"b\",\"pivot\":[\"x\"]}]}"),
            -1,
            null,
            null));
        rejected.add(
            new GeometryCase(
                "cubes is an object",
                doc("{\"bones\":[{\"name\":\"b\",\"cubes\":{}}]}"),
                -1,
                null,
                null));
        rejected.add(
            new GeometryCase(
                "cube is a string",
                doc("{\"bones\":[{\"name\":\"b\",\"cubes\":[\"x\"]}]}"),
                -1,
                null,
                null));
        rejected.add(new GeometryCase(
            "uv is a string",
            doc("{\"bones\":[{\"name\":\"b\",\"cubes\":[{\"uv\":\"x\"}]}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "uv face is a number",
            doc("{\"bones\":[{\"name\":\"b\",\"cubes\":[{\"uv\":{\"north\":1}}]}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "uv rotation is fractional string",
            doc("{\"bones\":[{\"name\":\"b\",\"cubes\":[{\"uv\":{\"north\":"
                + "{\"uv_rotation\":\"1.5\"}}}]}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "mirror is a fractional number",
            doc("{\"bones\":[{\"name\":\"b\",\"mirror\":1.5}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "mirror is not boolean text",
            doc("{\"bones\":[{\"name\":\"b\",\"mirror\":\"yes\"}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "inflate is a boolean",
            doc("{\"bones\":[{\"name\":\"b\",\"inflate\":true}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "locators is an array",
            doc("{\"bones\":[{\"name\":\"b\",\"locators\":[]}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "locator value is a string",
            doc("{\"bones\":[{\"name\":\"b\",\"locators\":{\"a\":\"x\"}}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "description is a string",
            doc("{\"description\":\"x\"}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "description number is a boolean",
            doc("{\"description\":{\"texture_width\":true}}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "extra info is an array",
            doc("{\"description\":{\"ysm_extra_info\":[]}}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "authors is a string",
            doc("{\"description\":{\"ysm_extra_info\":{\"authors\":\"x\"}}}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "author entry is an object",
            doc("{\"description\":{\"ysm_extra_info\":{\"authors\":[{}]}}}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "texture meshes is an object",
            doc("{\"bones\":[{\"name\":\"b\",\"texture_meshes\":{}}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "render group id overflows long",
            doc("{\"bones\":[{\"name\":\"b\",\"render_group_id\":999999999999999999999}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "polys element is a number",
            doc("{\"bones\":[{\"name\":\"b\",\"poly_mesh\":{\"polys\":[1]}}]}"),
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "unsupported format version",
            "{\"format_version\":\"1.13.0\",\"minecraft:geometry\":[{\"bones\":[]}]}",
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "numeric format version",
            "{\"format_version\":1.12,\"minecraft:geometry\":[{\"bones\":[]}]}",
            -1,
            null,
            null));
        rejected.add(new GeometryCase(
            "boolean format version",
            "{\"format_version\":true,\"minecraft:geometry\":[{\"bones\":[]}]}",
            -1,
            null,
            null));

        for (GeometryCase geometryCase : rejected) {
            check(!jacksonAccepts(geometryCase.json), "old Jackson rejected: " + geometryCase.name);
            checkCase(reader, parseGeometry, geometryCase);
        }
    }

    // ---------------------------------------------------------------- boolean coercion

    /**
     * The old bind accepted Jackson's Boolean coercions but discarded the bound POJO; the bake then read the tree with
     * Gson's {@code getAsBoolean} (baseline {@code 86c8923}). The acceptance range stays Jackson's, the baked value
     * stays Gson's: {@code " true "}, {@code 1} and {@code -1} are accepted but bake as false, exactly as they did
     * before the discarded bind was removed. Both the face signature and the serialized sync payload are pinned
     * against the native {@code true}/{@code false} result, because a cache written under
     * {@code OPEN_YSM_BAKE_VERSION} 16 is only safe to reuse if the same source still bakes the same bytes.
     * {@code mirror} is the only Boolean the geometry path consumes (bone = layout switch, cube = uv order and normal
     * x).
     */
    private static void checkBooleanCoercion(YSMFolderDeserializer reader, Method parseGeometry) throws Exception {
        checkBooleanCoercion(reader, parseGeometry, false);
        checkBooleanCoercion(reader, parseGeometry, true);
    }

    private static void checkBooleanCoercion(YSMFolderDeserializer reader, Method parseGeometry, boolean onCube)
        throws Exception {
        String where = onCube ? "cube" : "bone";
        Outcome nativeTrue = parse(reader, parseGeometry, mirrorGeometry(onCube, "true"));
        Outcome nativeFalse = parse(reader, parseGeometry, mirrorGeometry(onCube, "false"));
        check(nativeTrue.ok() && nativeFalse.ok(), "boolean fixture parses with native tokens: " + where);
        String trueSignature = signature(nativeTrue.geometry);
        String falseSignature = signature(nativeFalse.geometry);
        check(
            !trueSignature.equals(falseSignature),
            "mirror changes the baked " + where + ", so the value comparison can fail");
        byte[] truePayload = syncPayload(nativeTrue.geometry);
        byte[] falsePayload = syncPayload(nativeFalse.geometry);
        check(!Arrays.equals(truePayload, falsePayload), "mirror changes the serialized " + where + " payload");

        // Within the Jackson-accepted spellings, Gson reads "true"/"True" as true (Boolean.parseBoolean folds
        // case, but the gate has already rejected "TRUE"). " true " keeps its spaces and the integer tokens go
        // through parseBoolean("1") -> false, so those all bake as false. That is what the baseline cache holds.
        String[] trueSpellings = { "true", "\"true\"", "\"True\"" };
        for (String token : trueSpellings) {
            expectBooleanValue(reader, parseGeometry, onCube, token, trueSignature, truePayload);
        }
        String[] falseSpellings = { "false", "\"false\"", "\"False\"", "\" true \"", "\" false \"",
            "\"\\tTrue\\n\"", "\"\\tFalse\\n\"", "1", "-1", "0", "null", "\"null\"", "\"  \"" };
        for (String token : falseSpellings) {
            expectBooleanValue(reader, parseGeometry, onCube, token, falseSignature, falsePayload);
        }

        String[] rejected = { "\"TRUE\"", "\"FALSE\"", "\"yes\"", "\"1\"", "\"0\"", "1.5", "[]", "{}" };
        for (String token : rejected) {
            String json = mirrorGeometry(onCube, token);
            check(!jacksonAccepts(json), "old Jackson rejected " + where + " mirror token " + token);
            check(!parse(reader, parseGeometry, json).ok(), "new gate rejected " + where + " mirror token " + token);
        }
    }

    private static void expectBooleanValue(YSMFolderDeserializer reader, Method parseGeometry, boolean onCube,
        String token, String expectedSignature, byte[] expectedPayload) throws Exception {
        String where = onCube ? "cube" : "bone";
        String json = mirrorGeometry(onCube, token);
        check(jacksonAccepts(json), "old Jackson accepted " + where + " mirror token " + token);
        Outcome outcome = parse(reader, parseGeometry, json);
        check(outcome.ok(), "new gate accepted " + where + " mirror token " + token);
        check(
            signature(outcome.geometry).equals(expectedSignature),
            where + " mirror token " + token + " keeps the Gson value the baseline baked");
        check(
            Arrays.equals(syncPayload(outcome.geometry), expectedPayload),
            where + " mirror token " + token + " keeps the baseline cache payload bytes");
    }

    /**
     * The serialized sync payload for a fixture, with the source digest normalized to one constant. The token
     * fixtures are different JSON texts, so their own sha256 - and therefore their cache file name - differs by
     * design; what must not change between the baseline build and this one is the baked content the serializer emits
     * after that digest. A baseline cache for the same real source bytes is exactly this payload with its original
     * digest, so equality here is what lets {@code ModelCacheWriter} keep reusing version-16 files.
     */
    private static byte[] syncPayload(RawYsmModel.RawGeometry geometry) {
        RawYsmModel model = new RawYsmModel();
        model.modelId = "mirror_fixture";
        model.properties.sha256 = "mirror-fixture";
        geometry.sha256 = "mirror-fixture";
        model.mainEntity.mainModel = geometry;
        try (YSMByteBuf buffer = YSMBinarySerializer.serialize(model, 32, true)) {
            return buffer.toArray();
        }
    }

    private static String mirrorGeometry(boolean onCube, String token) {
        String cubeMirror = onCube ? ",\"mirror\":" + token : "";
        String boneMirror = onCube ? "" : ",\"mirror\":" + token;
        return doc(
            "{\"bones\":[{\"name\":\"b\"" + boneMirror + ",\"cubes\":[{\"origin\":[0,0,0],\"size\":[2,3,4],"
                + "\"uv\":[0,0]"
                + cubeMirror
                + "}]}]}");
    }

    /** Everything the geometry tree carries that a mirror flag can change, in a stable textual form. */
    private static String signature(RawYsmModel.RawGeometry geometry) {
        StringBuilder out = new StringBuilder();
        for (RawYsmModel.RawBone bone : geometry.bones) {
            out.append(bone.name)
                .append('|');
            for (RawYsmModel.RawCube cube : bone.cubes) {
                for (RawYsmModel.RawFace face : cube.faces) {
                    out.append(Arrays.toString(face.normal))
                        .append(Arrays.toString(face.u))
                        .append(Arrays.toString(face.v));
                    for (float[] position : face.positions) {
                        out.append(Arrays.toString(position));
                    }
                    out.append(';');
                }
                out.append('#');
            }
            out.append('\n');
        }
        return out.toString();
    }

    private static void checkCase(YSMFolderDeserializer reader, Method parseGeometry, GeometryCase geometryCase) {
        boolean oldAccepts = jacksonAccepts(geometryCase.json);
        Outcome outcome = parse(reader, parseGeometry, geometryCase.json);
        check(
            oldAccepts == outcome.ok(),
            "accept/reject parity: " + geometryCase.name + " (old=" + oldAccepts + ", new=" + outcome.ok() + ")"
                + (outcome.failure == null ? "" : " " + outcome.failure));
        if (!outcome.ok()) {
            return;
        }
        if (geometryCase.expectedBones >= 0) {
            check(
                outcome.geometry.bones.size() == geometryCase.expectedBones,
                "bone count: " + geometryCase.name + " expected " + geometryCase.expectedBones + " got "
                    + outcome.geometry.bones.size());
        }
        if (geometryCase.expectedIdentifier != null) {
            check(
                geometryCase.expectedIdentifier.equals(outcome.geometry.identifier),
                "identifier: " + geometryCase.name + " expected " + geometryCase.expectedIdentifier + " got "
                    + outcome.geometry.identifier);
        }
        if (geometryCase.expectedFirstBone != null) {
            check(
                !outcome.geometry.bones.isEmpty()
                    && geometryCase.expectedFirstBone.equals(
                        outcome.geometry.bones.get(0).name),
                "first bone: " + geometryCase.name);
        }
    }

    // ---------------------------------------------------------------- tree read failures

    /**
     * The old bind accepted these and the old tree read rejected them at the same Gson accessor. They are listed
     * separately so the differential corpus does not claim the structural gate is the thing rejecting them.
     */
    private static void checkTreeReadFailures(YSMFolderDeserializer reader, Method parseGeometry) {
        String[] cases = { doc("{\"bones\":[{\"name\":\"b\",\"pivot\":[1,null]}]}"),
            doc("{\"bones\":[{\"name\":\"b\",\"cubes\":[{\"uv\":[1,null]}]}]}"),
            doc("{\"description\":{\"texture_width\":\"\"}}") };
        String[] labels = { "null pivot element", "null uv element", "empty numeric string" };
        for (int i = 0; i < cases.length; i++) {
            check(jacksonAccepts(cases[i]), labels[i] + " was accepted by the old Jackson bind");
            check(!parse(reader, parseGeometry, cases[i]).ok(), labels[i] + " still fails in the tree read");
        }
    }

    // ---------------------------------------------------------------- diagnostics

    /**
     * HEAD fails this block: the exception came from Jackson and carried no structural path. After the change the
     * rejection is produced by {@code validateGeometryDocument} and names the offending path.
     */
    private static void checkStrictDiagnostics(YSMFolderDeserializer reader, Method parseGeometry) {
        expectDiagnostic(
            reader,
            parseGeometry,
            "geometry array",
            "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":{}}",
            "minecraft:geometry must be an array");
        expectDiagnostic(
            reader,
            parseGeometry,
            "bones array",
            doc("{\"bones\":{}}"),
            "bones must be an array");
        expectDiagnostic(
            reader,
            parseGeometry,
            "bone pivot",
            doc("{\"bones\":[{\"name\":\"b\",\"pivot\":\"x\"}]}"),
            "bones[0].pivot must be an array of numbers");
        expectDiagnostic(
            reader,
            parseGeometry,
            "cube uv face",
            doc("{\"bones\":[{\"name\":\"b\",\"cubes\":[{\"uv\":{\"north\":1}}]}]}"),
            "bones[0].cubes[0].uv.north must be an object");
    }

    private static void expectDiagnostic(YSMFolderDeserializer reader, Method parseGeometry, String label,
        String json, String expected) {
        Outcome outcome = parse(reader, parseGeometry, json);
        check(!outcome.ok(), label + " rejected");
        check(outcome.failure instanceof IOException, label + " rejected as IOException");
        String message = String.valueOf(outcome.failure.getMessage());
        check(message.contains(expected), label + " diagnostic mentions '" + expected + "' (was: " + message + ")");
        check(message.contains("fixture.json"), label + " diagnostic names the source file");
    }

    // ---------------------------------------------------------------- helpers

    private static boolean jacksonAccepts(String json) {
        try {
            Converter.fromJsonString(json);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Outcome parse(YSMFolderDeserializer reader, Method parseGeometry, String json) {
        try {
            RawYsmModel.RawGeometry geometry = (RawYsmModel.RawGeometry) parseGeometry.invoke(
                reader,
                json.getBytes(StandardCharsets.UTF_8),
                1,
                "fixture.json");
            return new Outcome(geometry, null);
        } catch (InvocationTargetException failure) {
            return new Outcome(null, failure.getCause());
        } catch (Throwable failure) {
            return new Outcome(null, failure);
        }
    }

    private static String doc(String geometry) {
        return "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[" + geometry + "]}";
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] pngBytes() throws IOException {
        return pngBytes(0);
    }

    private static byte[] pngBytes(int pixel) throws IOException {
        BufferedImage image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, pixel);
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            return out.toByteArray();
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        passed++;
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            List<Path> paths = stream.sorted((left, right) -> right.getNameCount() - left.getNameCount())
                .toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static final class GeometryCase {

        final String name;
        final String json;
        final int expectedBones;
        final String expectedIdentifier;
        final String expectedFirstBone;

        GeometryCase(String name, String json, int expectedBones, String expectedIdentifier,
            String expectedFirstBone) {
            this.name = name;
            this.json = json;
            this.expectedBones = expectedBones;
            this.expectedIdentifier = expectedIdentifier;
            this.expectedFirstBone = expectedFirstBone;
        }
    }

    private static final class Outcome {

        final RawYsmModel.RawGeometry geometry;
        final Throwable failure;

        Outcome(RawYsmModel.RawGeometry geometry, Throwable failure) {
            this.geometry = geometry;
            this.failure = failure;
        }

        boolean ok() {
            return failure == null;
        }
    }
}
