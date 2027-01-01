package com.fox.ysmu.model.preview;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.animation.controller.OpenYsmAnimationControllerRegistry;
import com.fox.ysmu.client.animation.molang.MolangScriptRegistry;
import com.fox.ysmu.client.preview.DetachedPreviewTarget;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.data.WheelDeclarations;
import com.fox.ysmu.model.PreviewPublicationCheck;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.network.message.PreviewPacket;
import com.fox.ysmu.network.message.PreviewPacket.Assembly;
import com.fox.ysmu.network.message.PreviewPacket.Clientbound;
import com.fox.ysmu.network.message.PreviewPacket.Frame;
import com.fox.ysmu.network.message.PreviewPacket.Kind;
import com.fox.ysmu.network.message.PreviewPacket.Serverbound;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.util.ModelIdUtil;

import io.netty.buffer.Unpooled;
import software.bernie.geckolib3.core.molang.MolangParser;
import software.bernie.geckolib3.geo.render.built.GeoModel;

/** ServerAssetTransfers.java:385-424,476-544 and ClientModelRenderTargetManager.java:368-404. */
public final class PreviewAdminCheck {
    private static final PreviewKey KEY = new PreviewKey("fixture", "o:1:2");
    private static final PreviewKey OTHER = new PreviewKey("other", "o:1:2");
    private static final PreviewKey NEWER = new PreviewKey("fixture", "o:1:3");
    private static int checked;

    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        checked++;
    }

    private interface Operation {
        void run() throws IOException;
    }

    private static void rejected(Operation action, String name) {
        try {
            action.run();
            throw new AssertionError(name);
        } catch (IllegalArgumentException | IOException expected) {
            checked++;
        }
    }

    public static void main(String[] args) throws Exception {
        PreviewPublicationCheck.run();
        access();
        PreviewSource source = projection();
        detached(transfer(source));
        try (var reader = new YSMFolderDeserializer(Path.of("src/main/resources/assets/ysmu/builtin/default"))) {
            var raw = reader.deserialize();
            raw.modelId = KEY.model();
            raw.properties.stableModelId = "ysmu/fixture";
            var projected = PreviewSource.project(raw);
            check(projected.identity().equals("ysmu/fixture"), "stable model id from the export source");
            check(projected.geometry().length > 0 && projected.diffuse().length > 0, "real folder primary assets");
            check(!projected.animations().isEmpty(), "real folder animations");
            try (var payload = YSMBinarySerializer.serialize(raw, 32, true);
                var binary = new YSMBinaryDeserializer(payload.toArray(), 32)) {
                var baked = binary.deserializeKeepOpen();
                binary.parseYSMFooter(baked);
                baked.modelId = KEY.model();
                var result = PreviewSource.decode(KEY, PreviewSource.project(baked).encode(KEY));
                check(projected.identity().equals(result.identity()), "stable identity through the server format");
                check(result.geometry().length > 0 && result.diffuse().length > 0
                    && result.animations().containsKey("main"), "primary assets through the server format");
            }
        }
        System.out.println("PREVIEW_ADMIN_RESULT pass=" + checked + " fail=0");
    }

    private static void access() {
        check(PreviewAccess.check(true, true, Kind.QUERY, null, null) == Status.OK, "administrator list");
        check(PreviewAccess.check(true, false, Kind.QUERY, null, null) == Status.UNAUTHORIZED, "ordinary list");
        check(PreviewAccess.check(true, false, Kind.REQUEST, KEY, KEY) == Status.OK, "ordinary preview display");
        for (var kind : List.of(Kind.MAIN_REQUEST, Kind.OFFER)) {
            check(PreviewAccess.check(true, true, kind, KEY, KEY) == Status.OK, "administrator " + kind);
            check(PreviewAccess.check(true, false, kind, KEY, KEY) == Status.UNAUTHORIZED, "ordinary " + kind);
            check(PreviewAccess.check(false, true, kind, KEY, KEY) == Status.STALE, "retired " + kind);
            check(PreviewAccess.check(true, true, kind, KEY, null) == Status.NOT_FOUND, "absent " + kind);
            check(PreviewAccess.check(true, true, kind, KEY, OTHER) == Status.STALE, "other name " + kind);
            check(PreviewAccess.check(true, true, kind, KEY, NEWER) == Status.STALE, "newer revision " + kind);
        }
        check(PreviewAccess.check(true, true, Kind.MAIN, KEY, KEY) == Status.INVALID_REQUEST, "response as request");
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static PreviewSource projection() throws Exception {
        byte[] geometry = utf8("""
            {"format_version":"1.12.0","minecraft:geometry":[
             {"description":{"identifier":"geometry.primary","ysm_extra_info":{"name":"private"}},
              "bones":[{"name":"Root","pivot":[0,0,0]}]},
             {"description":{"identifier":"geometry.unused"}}]}
            """);
        String motion = """
            {"animations":{"idle":{"animation_length":1,"bones":{"Root":{"position":[1,2,3]}}}}}
            """;
        byte[] controller = utf8("""
            {"animation_controllers":{"player.main":{"initial_state":"default",
             "states":{"default":{"animations":["idle"]}}}}}
            """);
        byte[] pixels = new byte[PreviewPacket.FRAGMENT_BYTES * 2 + 99];
        new Random(463).nextBytes(pixels);
        var skins = new LinkedHashMap<String, byte[]>();
        skins.put("vehicle_cart", utf8("excluded"));
        skins.put("first", utf8("first"));
        skins.put("chosen", pixels);
        var data = new ModelData(KEY.model(), Type.FOLDER, Map.of("main", geometry, "arm", utf8("excluded")), skins,
            Map.of("main", utf8(motion), "fp_arm", utf8(motion.replace(":1,", ":2,")),
                "__ysm_controller__main", controller, "vehicle_cart", utf8("excluded"), "projectile_arrow", utf8("excluded")),
            Map.of("icon", utf8("excluded")), WheelDeclarations.empty(),
            Map.of("first", Map.of(1, utf8("excluded")), "chosen", Map.of(1, utf8("normal"), 2, utf8("specular"))),
            null, "preview_other", true);
        var scripts = Map.of("smile.molang", new RawDataFile("", utf8("return 1;")));
        var fallback = PreviewSource.project(data, "absent", scripts);
        check(Arrays.equals(fallback.diffuse(), skins.get("first")), "missing default chooses first player skin");
        var source = PreviewSource.project(data, "chosen", scripts);
        String json = new String(source.geometry(), StandardCharsets.UTF_8);
        check(json.contains("geometry.primary") && !json.contains("private") && !json.contains("unused"),
            "only the primary definition, without metadata");
        check(Arrays.equals(source.diffuse(), pixels) && source.disableRotation(), "declared default and rotation");
        check(Arrays.equals(source.components().get(1), utf8("normal"))
            && Arrays.equals(source.components().get(2), utf8("specular")), "selected PBR only");
        check(source.animations().keySet().equals(Set.of("main", "fp_arm", "__ysm_controller__main")), "player clips");
        check(source.functions().keySet().equals(scripts.keySet()), "common scripts");
        check(ModelId.isValid(source.identity()), "legacy payload identity");
        return source;
    }

    private static PreviewSource transfer(PreviewSource source) throws Exception {
        byte[] encoded = source.encode(KEY);
        var request = new Frame(Kind.MAIN_REQUEST, 8, KEY, Status.OK);
        check(KEY.equals(roundTrip(request, false).key()), "request identity");
        rejected(() -> new Clientbound(request), "request in wrong direction");
        rejected(() -> new Frame(Kind.MAIN_REQUEST, 8), "missing primary identity");
        rejected(() -> PreviewSource.decode(NEWER, encoded), "stale payload");
        rejected(() -> PreviewSource.decode(OTHER, encoded), "other model payload");
        rejected(() -> PreviewSource.decode(KEY, Arrays.copyOf(encoded, encoded.length - 1)), "short transfer");
        rejected(() -> PreviewSource.decode(KEY, Arrays.copyOf(encoded, encoded.length + 1)), "trailing transfer");
        var parts = new Assembly(encoded.length);
        for (int at = 0; at < encoded.length; at += PreviewPacket.FRAGMENT_BYTES) {
            var bytes = Arrays.copyOfRange(encoded, at, Math.min(at + PreviewPacket.FRAGMENT_BYTES, encoded.length));
            var frame = roundTrip(new Frame(Kind.MAIN, 8, null, Status.OK, encoded.length, at, bytes), true);
            check(parts.accept(frame) && parts.accept(frame), "primary ordered fragment and retransmission");
            if (at == 0) {
                bytes[0] ^= 1;
                check(!parts.accept(new Frame(Kind.MAIN, 8, null, Status.OK, encoded.length, 0, bytes)),
                    "changed primary retransmission");
                check(parts.completed() == null, "partial primary unavailable");
            }
        }
        var result = PreviewSource.decode(KEY, parts.completed());
        check(Arrays.equals(result.geometry(), source.geometry()) && Arrays.equals(result.diffuse(), source.diffuse()),
            "primary bytes");
        check(Arrays.equals(result.components().get(2), source.components().get(2)) && result.disableRotation()
            && result.identity().equals(source.identity()), "PBR and options");
        return result;
    }

    private static Frame roundTrip(Frame source, boolean response) {
        var buffer = Unpooled.buffer();
        try {
            PreviewPacket outbound = response ? new Clientbound(source) : new Serverbound(source);
            PreviewPacket incoming = response ? new Clientbound() : new Serverbound();
            PreviewPacket wrong = response ? new Serverbound() : new Clientbound();
            outbound.toBytes(buffer);
            check(buffer.readableBytes() < 32767, "legacy payload limit");
            wrong.fromBytes(buffer.duplicate());
            check(wrong.frame() == null, "direction");
            incoming.fromBytes(buffer);
            var frame = incoming.frame();
            check(frame != null && frame.kind() == source.kind() && frame.id() == source.id(), "frame");
            return frame;
        } finally {
            buffer.release();
        }
    }

    private static void detached(PreviewSource source) {
        var base = new ResourceLocation("ysmu", KEY.model());
        var main = ModelIdUtil.getMainId(base);
        var arm = ModelIdUtil.getArmId(base);
        var texture = new ResourceLocation("ysmu", "temporary");
        var parser = new MolangParser();
        var clips = DetachedPreviewTarget.Clips.read(source);
        check(clips.animations().size() == 2 && clips.controllers().size() == 1, "separate controller table");
        long generation = MolangScriptRegistry.generation();
        var target = DetachedPreviewTarget.open(base, source, new GeoModel(), texture, true, clips, parser);
        var body = target.animationStores().get(main);
        var hand = target.animationStores().get(arm);
        check(DetachedPreviewTarget.current(main) == null, "invisible until bound");
        try (target; var ignored = target.bind()) {
            check(DetachedPreviewTarget.current(base) == target && DetachedPreviewTarget.current(arm) == target,
                "target geometry and arm scope");
            check(ClientModelManager.animationStoreFor(main) == body && ClientModelManager.animationStoreFor(arm) == hand,
                "isolated animation stores");
            var first = body.get("idle");
            var second = hand.get("idle");
            check(first != null && second != null && second.animationLength == 2 * first.animationLength,
                "same name in two animation domains");
            check(OpenYsmAnimationControllerRegistry.hasController(main, "player.main"), "controller lookup");
            check(MolangScriptRegistry.hasScripts(main) && MolangScriptRegistry.functionScript(main, "smile") != null,
                "script lookup");
            try (var inner = DetachedPreviewTarget.open(base, source, new GeoModel(), texture, false,
                DetachedPreviewTarget.Clips.read(source), parser); var nested = inner.bind()) {
                check(DetachedPreviewTarget.current(main) == inner && ClientModelManager.animationStoreFor(main) != body,
                    "nested draw");
            }
            check(DetachedPreviewTarget.current(main) == target && ClientModelManager.animationStoreFor(main) == body,
                "restore outer draw");
        }
        check(body.isClosed() && hand.isClosed() && DetachedPreviewTarget.current(main) == null, "released");
        check(!ClientModelManager.MODELS.containsKey(base) && !ClientModelManager.isAnimationStoreInstalled(main)
            && ModelIdentities.identity(base) == null, "no model publication");
        check(!OpenYsmAnimationControllerRegistry.hasController(main, "player.main") && !MolangScriptRegistry.hasScripts(main)
            && MolangScriptRegistry.generation() == generation, "no global controller or script change");
    }
}
