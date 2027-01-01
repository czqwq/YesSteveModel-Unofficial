package com.fox.ysmu.model.resource.mxc;

import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.ArrayList;
import com.fox.ysmu.model.resource.SupportedAudioProbe;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;

import org.apache.commons.codec.digest.Blake3;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;

import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.format.FolderFormat;
import com.fox.ysmu.model.format.YsmFormat;
import com.fox.ysmu.model.format.ZipModelFormat;
import com.fox.ysmu.model.resource.GeometryParseCheck;
import com.fox.ysmu.client.compat.AngelicaPackedDrawCheck;
import com.fox.ysmu.client.render.PhysicsHistoryCheck;
import com.fox.ysmu.client.renderer.ModelQueryCheck;
import com.fox.ysmu.model.resource.LegacyArrow;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.YSMFolderDeserializer;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawGeometry;
import com.fox.ysmu.model.upload.ModelFileValidator;
import software.bernie.geckolib3.core.molang.MolangParser;
import com.fox.ysmu.client.input.ServerSwitchState;
import com.fox.ysmu.network.NetworkHandler;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.play.INetHandlerPlayClient;
import cpw.mods.fml.common.network.FMLNetworkEvent;
import cpw.mods.fml.relauncher.Side;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.AttributeKey;

/** Independent wire fixtures follow upstream CC0 src/main/proto and AssetContainerReader:43-210.
 * Geometry and pixels are taken from the bundled default-boy and wine-fox assets; no Gradle cache is copied. */
public final class PortReviewCheck {
    private static final Path OUT = Path.of("tmp/port-review-fixtures");
    private static int passed;

    public static void main(String[] args) throws Exception {
        Files.createDirectories(OUT);
        checkChannelRegistration();
        Path builtin = Path.of("src/main/resources/assets/ysmu/builtin");
        Path boy = builtin.resolve("misc/3_default_boy");
        Path fox = builtin.resolve("wine_fox/01_taisho_maid");
        Path flat = OUT.resolve("review_flat_arrow");
        Files.createDirectories(flat);
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("main.json", Files.readAllBytes(boy.resolve("models/main.json")));
        files.put("arm.json", Files.readAllBytes(boy.resolve("models/arm.json")));
        files.put("skin.png", Files.readAllBytes(boy.resolve("textures/blue.png")));
        files.put("arrow.json", Files.readAllBytes(fox.resolve("models/arrow.json")));
        files.put("arrow.png", Files.readAllBytes(fox.resolve("textures/arrow.png")));
        files.put("arrow.animation.json", "{\"animations\":{\"idle\":{\"loop\":true,\"animation_length\":1}}}".getBytes(StandardCharsets.UTF_8));
        for (String domain : List.of("main", "arm", "extra")) files.put(domain + ".animation.json", "{\"animations\":{}}".getBytes(StandardCharsets.UTF_8));
        for (var entry : files.entrySet()) Files.write(flat.resolve(entry.getKey()), entry.getValue());
        RawYsmModel raw;
        try (YSMFolderDeserializer reader = new YSMFolderDeserializer(flat)) { raw = reader.deserialize(); }
        check(raw.projectiles.containsKey("arrow"), "flat parser preserves the arrow target");
        ModelData folderData = FolderFormat.getModelData(OUT, "review_flat_arrow");
        checkArrow(folderData, "legacy folder");
        check(folderData.getAnimation().containsKey(LegacyArrow.TARGET), "legacy folder optional arrow animation");
        var legacyReader = YsmFormat.class.getDeclaredMethod("getModelData", Path.class, Map.class, String.class);
        legacyReader.setAccessible(true);
        ModelData legacyData = (ModelData) legacyReader.invoke(null, OUT, files, "review_legacy_arrow");
        checkArrow(legacyData, "encrypted legacy entry reader");
        check(legacyData.getAnimation().containsKey(LegacyArrow.TARGET), "legacy entry optional arrow animation");
        check(!folderData.getPlayerTextureNames().contains("projectile_arrow_arrow.png"), "arrow is not a player skin");
        expectFailure(() -> LegacyArrow.validatePair(files.get("arrow.json"), null), "missing arrow texture rejected");
        expectFailure(() -> LegacyArrow.validatePair(null, files.get("arrow.png")), "missing arrow geometry rejected");

        Path zip = OUT.resolve("review_zip_arrow.zip"), seven = OUT.resolve("review_7z_arrow.7z");
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (var entry : files.entrySet()) {
                output.putNextEntry(new ZipEntry("model/" + entry.getKey())); output.write(entry.getValue()); output.closeEntry();
            }
        }
        try (SevenZOutputFile output = new SevenZOutputFile(seven.toFile())) {
            for (var entry : files.entrySet()) {
                var item = output.createArchiveEntry(flat.resolve(entry.getKey()).toFile(), "model/" + entry.getKey());
                output.putArchiveEntry(item); output.write(entry.getValue()); output.closeArchiveEntry();
            }
        }
        for (Path archive : List.of(zip, seven)) {
            try (var staged = ZipModelFormat.materialize(archive)) {
                staged.validate();
                for (var entry : files.entrySet()) check(Arrays.equals(entry.getValue(), Files.readAllBytes(staged.root().resolve(entry.getKey()))), archive.getFileName() + " bytes " + entry.getKey());
            }
            check(ModelFileValidator.validate(Files.readAllBytes(archive)).isValid(), archive.getFileName() + " upload validation");
        }
        Path unsafe = OUT.resolve("unsafe.7z");
        try (SevenZOutputFile output = new SevenZOutputFile(unsafe.toFile())) {
            output.putArchiveEntry(output.createArchiveEntry(flat.resolve("skin.png").toFile(), "../escape.png"));
            output.write(files.get("skin.png")); output.closeArchiveEntry();
        }
        expectFailure(() -> { try (var ignored = ZipModelFormat.materialize(unsafe)) {} }, "7z traversal rejected");

        byte[] mxc = container(raw, files.get("skin.png"), files.get("arrow.png"), false, false);
        Files.write(OUT.resolve("review_mxc_arrow.mxc"), mxc);
        RawYsmModel decoded = MxcModelReader.read(mxc);
        byte[] skin = files.get("skin.png"), arrow = files.get("arrow.png");
        MxcFormatCheck.run(raw, OUT);
        MxcProgramsCheck.run(raw, skin, arrow);
        var current = MxcModelReader.read(container(raw, skin, arrow, false, false, null, List.of("motion")));
        check(current.properties.roamingFields.equals(List.of("motion")), "MXC 0.1.3 MAIN declaration");
        expectFailure(() -> MxcModelReader.read(container(raw, skin, arrow, false, false, null, List.of())),
            "MXC missing MAIN field rejected");
        expectFailure(() -> MxcModelReader.read(container(raw, skin, arrow, false, false, null, List.of("extra", "motion"))),
            "MXC surplus MAIN field rejected");
        var compiled = MixelMessage.read(decoded.mainEntity.physics.prepare(decoded.mainEntity.physics.pose()
            .preorder().stream().map(i -> decoded.mainEntity.physics.pose().bone(i).name()).toList()).specification());
        check(compiled.message(2).scalar(2) == -9.8f
            && compiled.messages(3).size() == decoded.mainEntity.mainModel.bones.size(), "compiled MXC gravity and bones");
        expectFailure(() -> PlayerPhysics.decode(field(5, field(1, field(2, new byte[] { 1 }))),
            decoded.mainEntity.mainModel), "invalid physics program rejected");
        check(decoded.mainEntity.physics != null && decoded.mainEntity.physics.pose().size()
            == decoded.mainEntity.mainModel.bones.size(), "MXC player physics binding");
        expectFailure(() -> PlayerPhysics.fromTarget(List.of(MixelMessage.read(text(1, "arm"))),
            decoded.mainEntity.mainModel), "MXC physics requires main key");
        check(sameGeometry(raw.mainEntity.mainModel, decoded.mainEntity.mainModel), "MXC main geometry equals source including faces");
        check(sameGeometry(raw.mainEntity.armModel, decoded.mainEntity.armModel), "MXC arm geometry equals source");
        check(sameGeometry(raw.projectiles.get("arrow").model, decoded.projectiles.get("arrow").model), "MXC arrow geometry equals source");
        check(Arrays.equals(files.get("skin.png"), decoded.mainEntity.textures.get("skin").data), "MXC exact texture bytes");
        var decodedAnimation = decoded.mainEntity.animationFiles.get("main").animations.get("review_motion");
        check(decodedAnimation.length == 2 && decodedAnimation.loopMode == 0, "MXC animation ticks and play-once semantics");
        check(decodedAnimation.boneAnimations.get(0).rotation.get(0).timestamp == 1, "MXC keyframe tick converts to seconds");
        ModelData mxcData = RawYsmModelAdapter.toLegacyModelData(decoded, "review_mxc_arrow");
        check(mxcData.getModel().containsKey(LegacyArrow.TARGET), "MXC adapter arrow geometry key");
        check(mxcData.getTexture().containsKey("projectile_arrow_default.png"), "MXC target uses its declared default texture key");
        check(ModelFileValidator.validate(mxc).isValid(), "MXC upload validation");
        try (var payload = YSMBinarySerializer.serialize(decoded, 32, true);
             var reader = new YSMBinaryDeserializer(payload.toArray(), 32)) {
            RawYsmModel synced = reader.deserialize();
            check(sameGeometry(decoded.mainEntity.mainModel, synced.mainEntity.mainModel), "MXC client-sync body round trip");
            check(sameGeometry(decoded.mainEntity.armModel, synced.mainEntity.armModel), "MXC client-sync arm round trip");
            check(synced.projectiles.containsKey("arrow"), "MXC client-sync arrow round trip");
            check(synced.mainEntity.animationFiles.get("main").animations.containsKey("review_motion"), "MXC client-sync animation domain round trip");
        }
        check(MxcModelReader.read(container(raw, files.get("skin.png"), files.get("arrow.png"), true, false)) != null, "MXC manifest alignment padding accepted");
        byte[] broken = mxc.clone(); broken[12] ^= 1;
        expectFailure(() -> MxcModelReader.read(broken), "MXC preamble corruption rejected");
        byte[] corruptPayload = mxc.clone(); corruptPayload[corruptPayload.length - 1] ^= 1;
        expectFailure(() -> MxcModelReader.read(corruptPayload), "MXC payload hash corruption rejected");
        expectFailure(() -> MxcModelReader.read(container(raw, files.get("skin.png"), files.get("arrow.png"), false, true)), "MXC corrupt preview rejected despite valid BLAKE3");
        expectFailure(() -> MxcModelReader.read(Arrays.copyOf(mxc, mxc.length - 1)), "MXC truncated chunk rejected");

        byte[] literal = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).put((byte) 1).put((byte) 1).putFloat(1e-7f).array();
        String source = PortableMolang.source(MixelMessage.read(join(integer(1, 1), field(2, literal))));
        check(source.equals("0.00000010") || source.equals("0.0000001"), "portable float emits plain decimal");
        check(Math.abs(new MolangParser().parseExpression(source).get() - 1e-7) < 1e-12, "portable float evaluates in the production interpreter");
        expectFailure(() -> PortableMolang.source(MixelMessage.read(join(integer(1, 1), field(2, new byte[]{1, 127})))), "unknown portable node rejected");
        expectFailure(() -> MixelMessage.utf8(new byte[]{(byte) 0xc0}), "invalid protobuf UTF-8 rejected");
        GeometryParseCheck.run();
        PhysicsHistoryCheck.run();
        AngelicaPackedDrawCheck.run();
        ModelQueryCheck.run();
        var argsWithSpaces = PhysicsDebug.arguments(new String[] {"physics", "select", "pair", "\"one", "two\"", "'0'"});
        check(argsWithSpaces.length == 5 && argsWithSpaces[3].equals("\"one two\"") && argsWithSpaces[4].equals("'0'"),
            "quoted physics names");
        System.out.println("PORT_REVIEW_RESULT pass=" + passed + " fail=0 fixtures=" + OUT.toAbsolutePath());
    }

    @SuppressWarnings("unchecked")
    private static void checkChannelRegistration() throws Exception {
        var attributeField = ServerSwitchState.class.getDeclaredField("REMOTE_CHANNEL"); attributeField.setAccessible(true);
        AttributeKey<Boolean> key = (AttributeKey<Boolean>) attributeField.get(null);
        var managerField = NetworkManager.class.getDeclaredField("channel"); managerField.setAccessible(true);
        NetworkManager first = new NetworkManager(true), second = new NetworkManager(true);
        EmbeddedChannel channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        EmbeddedChannel nextChannel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        managerField.set(first, channel); managerField.set(second, nextChannel);
        check(channel.attr(key).get() == null, "fresh connection has no inherited channel fact");
        ServerSwitchState.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(first,
            Set.of(NetworkHandler.CHANNEL_NAME), "REGISTER", Side.CLIENT, INetHandlerPlayClient.class));
        check(Boolean.TRUE.equals(channel.attr(key).get()), "FML REGISTER establishes presence before config reply");
        check(nextChannel.attr(key).get() == null, "registration does not leak to another connection");
        ServerSwitchState.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(first,
            Set.of("other_mod"), "UNREGISTER", Side.CLIENT, INetHandlerPlayClient.class));
        check(Boolean.TRUE.equals(channel.attr(key).get()), "unrelated channel does not revoke presence");
        ServerSwitchState.onChannelRegistration(new FMLNetworkEvent.CustomPacketRegistrationEvent<>(first,
            Set.of(NetworkHandler.CHANNEL_NAME), "UNREGISTER", Side.CLIENT, INetHandlerPlayClient.class));
        check(Boolean.FALSE.equals(channel.attr(key).get()), "FML UNREGISTER revokes presence");
        channel.finish(); nextChannel.finish();
    }

    private static void checkArrow(ModelData data, String route) {
        check(data.getModel().containsKey(LegacyArrow.TARGET), route + " arrow geometry key");
        check(data.getTexture().containsKey("projectile_arrow_arrow.png"), route + " arrow texture key");
        var domain = data.getReplacementDomains().get(LegacyArrow.TARGET);
        check(DefaultAnimationProfile.replacementDomain("projectile", List.of("arrow")).equals(domain)
            && !DefaultAnimationProfile.replacementDomain("projectile", List.of("minecraft:arrow")).equals(domain),
            route + " literal match remains separate from the namespaced builtin target");
    }
    private static boolean sameGeometry(RawGeometry a, RawGeometry b) throws IOException { return Arrays.equals(geometry(a), geometry(b)); }
    static byte[] geometry(RawGeometry source) throws IOException {
        ByteArrayOutputStream bones = new ByteArrayOutputStream(), cubes = new ByteArrayOutputStream();
        for (var bone : source.bones) {
            bones.write(field(1, join(text(1, bone.name), text(2, bone.parentName), floats(3, bone.pivot), floats(4, bone.rotation), integer(6, bone.cubes.size()))));
            for (var cube : bone.cubes) {
                int count = cube.faces.size();
                float[] positions = new float[count * 12], uv = new float[count * 8], normals = new float[count * 3];
                ByteArrayOutputStream indices = new ByteArrayOutputStream();
                for (int f = 0; f < count; f++) {
                    var face = cube.faces.get(f);
                    System.arraycopy(face.normal, 0, normals, f * 3, 3);
                    for (int v = 0; v < 4; v++) {
                        System.arraycopy(face.positions[v], 0, positions, f * 12 + v * 3, 3);
                        uv[f * 8 + v * 2] = face.u[v]; uv[f * 8 + v * 2 + 1] = face.v[v];
                        indices.write(varint(f * 4 + v));
                    }
                }
                cubes.write(field(1, join(integer(1, count), floats(2, positions), field(3, indices.toByteArray()), floats(4, uv), field(5, indices.toByteArray()), floats(6, normals))));
            }
        }
        return join(bones.toByteArray(), field(2, join(scalar(1, source.textureHeight), scalar(2, source.textureWidth))), field(3, cubes.toByteArray()));
    }
    private static byte[] target(String id, int kind, int definitionId, int textureId, byte[] image, String textureName) throws IOException {
        var decoded = ImageIO.read(new ByteArrayInputStream(image));
        byte[] descriptor = join(integer(1, textureId), text(2, "PNG"), integer(3, decoded.getWidth()), integer(4, decoded.getHeight()), integer(5, 1));
        return join(text(1, id), integer(2, kind), kind == 3 ? text(3, "arrow") : new byte[0], integer(4, definitionId),
            field(5, join(text(1, textureName), field(2, field(1, descriptor)))), field(6, join(scalar(1, 1), scalar(2, 1))));
    }
    private record Chunk(String name, String encoding, byte[] data, int decoded, int shift) {}
    private static byte[] container(RawYsmModel raw, byte[] skin, byte[] arrow, boolean alignManifest, boolean badPreview) throws IOException {
        return container(raw, skin, arrow, alignManifest, badPreview, null);
    }
    public static byte[] opusContainer(byte[] audio) throws Exception {
        Path root = Path.of("src/main/resources/assets/ysmu/builtin");
        RawYsmModel raw;
        try (var reader = new YSMFolderDeserializer(root.resolve("misc/3_default_boy"))) { raw = reader.deserialize(); }
        try (var reader = new YSMFolderDeserializer(root.resolve("wine_fox/01_taisho_maid"))) { raw.projectiles.put("arrow", reader.deserialize().projectiles.values().iterator().next()); }
        return container(raw, Files.readAllBytes(root.resolve("misc/3_default_boy/textures/blue.png")),
            Files.readAllBytes(root.resolve("wine_fox/01_taisho_maid/textures/arrow.png")), false, false, audio);
    }
    private static byte[] container(RawYsmModel raw, byte[] skin, byte[] arrow, boolean alignManifest, boolean badPreview, byte[] audio) throws IOException {
        return container(raw, skin, arrow, alignManifest, badPreview, audio, null);
    }

    private static byte[] container(RawYsmModel raw, byte[] skin, byte[] arrow, boolean alignManifest,
        boolean badPreview, byte[] audio, List<String> declaration) throws IOException {
        return container(raw, skin, arrow, alignManifest, badPreview, audio, declaration, null);
    }

    static byte[] programs(RawYsmModel raw, byte[] skin, byte[] arrow, List<String> declaration,
        MxcProgramsCheck.Programs programs) throws IOException {
        return container(raw, skin, arrow, false, false, null, declaration, programs);
    }

    private static byte[] container(RawYsmModel raw, byte[] skin, byte[] arrow, boolean alignManifest,
        boolean badPreview, byte[] audio, List<String> declaration, MxcProgramsCheck.Programs programs) throws IOException {
        byte[] modelId = new byte[32]; Arrays.fill(modelId, (byte) 0x42);
        if (audio != null) modelId = hash(audio);
        StringBuilder identity = new StringBuilder();
        for (byte value : modelId) identity.append(String.format("%02x", value & 255));
        byte[] keyframe = join(scalar(1, 20), integer(2, 1), field(3, scalar(1, 10)), field(3, scalar(1, 20)), field(3, scalar(1, 30)));
        byte[] animation = join(text(1, "review_motion"), scalar(2, 40), integer(3, 2),
            field(5, join(text(1, raw.mainEntity.mainModel.bones.get(0).name), field(2, keyframe))));
        identity.insert(0, "hash:");
        modelId = identity.toString().getBytes(StandardCharsets.US_ASCII);
        if (declaration != null && programs == null) {
            // One portable symbol read in the animation blend weight.
            byte[] symbol = "__ysm_roaming_motion".getBytes(StandardCharsets.UTF_8);
            byte[] program = join(new byte[] { 1, 5, 1 }, varint(symbol.length), symbol, new byte[] { 0 });
            animation = join(animation, field(4, field(2, join(integer(1, 1), field(2, program)))));
        }
        byte[] player = join(field(1, join(text(1, "main"), field(2, geometry(raw.mainEntity.mainModel)))), field(1, join(text(1, "arm"), field(2, geometry(raw.mainEntity.armModel)))),
            field(2, join(text(1, "main"), field(2, field(1, animation)))));
        byte[] physics = programs == null ? field(1, join(scalar(1, 0), scalar(2, -9.8f), scalar(3, 0)))
            : programs.physics();
        if (physics.length > 0) player = join(player, field(4, join(text(1, "main"), field(2, physics))));
        byte[] projectile = field(1, join(text(1, "main"), field(2, geometry(raw.projectiles.get("arrow").model))));
        byte[] settings = text(4, "skin");
        if (programs != null) {
            player = join(player, programs.player());
            projectile = join(projectile, programs.projectile());
            settings = join(settings, programs.settings());
        }
        byte[] info = join(field(2, join(field(1, modelId), integer(2, 1), text(3, "2.4.2-snapshot-21"))), field(3, settings), integer(6, 1));
        byte[] common = new byte[0]; int headEnd = 0;
        if (audio != null) {
            headEnd = 27 + (audio[26] & 255);
            for (int i = 27; i < 27 + (audio[26] & 255); i++) headEnd += audio[i] & 255;
            var media = SupportedAudioProbe.inspect(ByteBuffer.wrap(audio)).media();
            byte[] sound = join(text(1, "probe"), text(2, "OGG_OPUS"), integer(3, media.channels()), integer(4, 48000),
                integer(5, (int) media.frames()), field(6, Arrays.copyOf(audio, headEnd)), integer(7, 5));
            common = field(2, field(1, sound));
        }
        byte[] target = target("player", 1, 1, 2, skin, "skin");
        if (declaration != null) for (String name : declaration) target = join(target, text(8, name));
        byte[] shot = target("arrow", 3, 3, 4, arrow, "default");
        if (programs != null) {
            for (String name : programs.projectileFields()) shot = join(shot, text(8, name));
            if (programs.strings().length > 0) common = field(2, integer(2, 5));
        }
        byte[] manifest = join(field(1, target), field(1, shot), field(3, info), common);
        var preview = ImageIO.read(new ByteArrayInputStream(skin));
        List<Chunk> chunks = new ArrayList<>(List.of(new Chunk("verification", "BLAKE3", new byte[34], 0, 0),
            new Chunk("manifest", "", manifest, 0, alignManifest ? 8 : 0),
            new Chunk("thumb-button", "PNG", badPreview ? new byte[10] : skin, preview.getWidth() << 16 | preview.getHeight(), 0),
            new Chunk("blob-1", "", player, 0, 0), new Chunk("blob-2", "", skin, 0, 0),
            new Chunk("blob-3", "", projectile, 0, 0), new Chunk("blob-4", "", arrow, 0, 0)));
        if (audio != null) chunks.add(new Chunk("blob-5", "", Arrays.copyOfRange(audio, headEnd, audio.length), 0, 0));
        if (programs != null && programs.strings().length > 0)
            chunks.add(new Chunk("blob-5", "", programs.strings(), 0, 0));
        ByteArrayOutputStream props = new ByteArrayOutputStream(), table = new ByteArrayOutputStream();
        for (var entry : Map.of(0, "0.1.3-unstable", 1, "ysmu-review", 2, identity.toString()).entrySet()) { props.write(le(entry.getKey(), 2)); props.write(shortString(entry.getValue())); }
        for (Chunk chunk : chunks) {
            table.write(shortString(chunk.name)); table.write(shortString(chunk.encoding));
            table.write(le(chunk.data.length, 4)); table.write(le(chunk.decoded, 4)); table.write(le(0, 4)); table.write(chunk.shift);
            table.write(chunk.name.equals("verification") ? new byte[32] : hash(chunk.data));
        }
        ByteArrayOutputStream preamble = new ByteArrayOutputStream();
        preamble.write(new byte[]{(byte) 239, (byte) 187, (byte) 191, 'Y', 'S', 'G', 'P', '2', 10, 10, 0});
        preamble.write(le(64, 2)); preamble.write(0); preamble.write(le(1, 2)); preamble.write(le(2, 2));
        preamble.write(fixed("unstable", 13)); preamble.write(fixed("mixel/character", 32));
        preamble.write(le(3, 2)); preamble.write(le(chunks.size(), 2)); preamble.write(le(props.size(), 4)); preamble.write(le(table.size(), 4));
        preamble.write(props.toByteArray()); preamble.write(table.toByteArray());
        ByteArrayOutputStream output = new ByteArrayOutputStream(); output.write(preamble.toByteArray());
        for (Chunk chunk : chunks) {
            int alignment = 1 << chunk.shift;
            output.write(new byte[(alignment - output.size() % alignment) % alignment]);
            if (chunk.name.equals("verification")) output.write(join(hash(preamble.toByteArray()), new byte[2])); else output.write(chunk.data);
        }
        return output.toByteArray();
    }
    private static byte[] hash(byte[] bytes) { return Blake3.initHash().update(bytes).doFinalize(32); }
    private static byte[] fixed(String text, int length) { return Arrays.copyOf(text.getBytes(StandardCharsets.UTF_8), length); }
    private static byte[] shortString(String text) throws IOException { byte[] data = text.getBytes(StandardCharsets.US_ASCII); return join(le(data.length, 1), data); }
    private static byte[] le(int n, int length) { return Arrays.copyOf(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array(), length); }
    private static byte[] varint(long n) { ByteArrayOutputStream out = new ByteArrayOutputStream(); do { int b = (int) (n & 127); n >>>= 7; out.write(n == 0 ? b : b | 128); } while (n != 0); return out.toByteArray(); }
    static byte[] integer(int id, int n) throws IOException { return join(varint(id << 3), varint(n)); }
    static byte[] field(int id, byte[] data) throws IOException { return join(varint(id << 3 | 2), varint(data.length), data); }
    static byte[] text(int id, String text) throws IOException { return field(id, text.getBytes(StandardCharsets.UTF_8)); }
    static byte[] scalar(int id, float value) throws IOException { return join(varint(id << 3 | 5), le(Float.floatToIntBits(value), 4)); }
    private static byte[] floats(int id, float[] values) throws IOException { ByteBuffer b = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN); for (float f : values) b.putFloat(f); return field(id, b.array()); }
    static byte[] join(byte[]... parts) throws IOException { ByteArrayOutputStream out = new ByteArrayOutputStream(); for (byte[] part : parts) out.write(part); return out.toByteArray(); }
    private static void check(boolean result, String label) { if (!result) throw new AssertionError(label); passed++; System.out.println("PASS " + label); }
    private interface Throwing { void run() throws Exception; }
    private static void expectFailure(Throwing action, String label) throws Exception { try { action.run(); } catch (IOException expected) { check(true, label); return; } throw new AssertionError(label); }
}
