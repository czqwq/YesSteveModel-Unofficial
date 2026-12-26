package com.fox.ysmu.model.preview;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import com.fox.ysmu.data.EncryptTools;
import com.fox.ysmu.data.ModelData;
import com.fox.ysmu.model.ServerModelManager;
import com.fox.ysmu.model.catalog.ModelId;
import com.fox.ysmu.model.catalog.ModelIdentities;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.resource.RawYsmModelAdapter;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.network.message.PreviewPacket;
import com.fox.ysmu.util.UuidUtils;
import com.google.common.io.CountingInputStream;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import rip.ysm.security.YsmCrypt;

/**
 * RenderTargetChunkPlan.java:19-40 and ServerAssetTransfers.java:526-544. Legacy caches are monolithic,
 * so the server projects the primary target itself. There is no client-selected asset name or path.
 * Only inputs consumed by the fixed-function idle preview cross this boundary.
 */
public record PreviewSource(byte[] geometry, byte[] diffuse, Map<Integer, byte[]> components,
    Map<String, byte[]> animations, Map<String, byte[]> functions, boolean disableRotation, String identity) {

    private static final int MAX_EXPANDED = 128 * 1024 * 1024;

    public static PreviewSource read(PreviewKey expected, ServerModelInfo info, OpenYsmSyncInfo open, UUID player,
        ModelId catalogIdentity) throws Exception {
        if (info == null || !expected.equals(PreviewKey.of(expected.model(), info, open)))
            throw new IOException("Retired preview source");
        if (open != null) {
            String name = String.format(Locale.ROOT, "%016x%016x", open.getHash1(), open.getHash2());
            if (!name.equals(open.getCacheFileName()) || !expected.model()
                .equals(open.getModelId())) throw new IOException("Mismatched model cache");
        }
        // ServerAssetTransfers.java:476-504,526-544 binds the request to the catalog identity
        // and permits only the default player target. open() verifies both MXC identities and
        // readTarget checks the manifest. The 1.7 registration name is separate (OpenYsmFormat.java:390-400).
        var direct = info.getMxcSource();
        if (direct != null) {
            if (catalogIdentity == null || !direct.modelId()
                .equals(catalogIdentity.toString())) throw new IOException("Mismatched MXC preview identity");
            RawYsmModel raw;
            try (var opened = direct.open()) {
                raw = MxcModelReader.readTarget(opened.container(), "player", null);
            }
            raw.modelId = expected.model();
            return project(raw);
        }
        if (open != null) {
            byte[] cache = cache(open.getCacheFileName());
            if (!YsmCrypt.verifyServerCache(cache, open.getHash1(), open.getHash2()))
                throw new IOException("Model cache integrity failure");
            // The server representation has different framing from the client cache. Read through the
            // same validated conversion used by OpenYsmModelSyncClient, retaining no client cache here.
            byte[] transientKey = new byte[56];
            new SecureRandom().nextBytes(transientKey);
            byte[] plain = YsmCrypt
                .transcodeServerDataToClientCacheWithClear(
                    cache,
                    ServerModelManager.OPEN_YSM_SERVER_KEY,
                    transientKey,
                    open.getHash1(),
                    open.getHash2())
                .clearPayload();
            try (var reader = new YSMBinaryDeserializer(plain, open.getFormat())) {
                var raw = reader.deserializeKeepOpen();
                reader.parseYSMFooter(raw);
                raw.modelId = expected.model();
                if (catalogIdentity != null) raw.properties.stableModelId = catalogIdentity.toString();
                return project(raw);
            }
        }
        byte[] cache = cache(info.getMd5());
        if (!ServerModelInfo.matchesCacheContent(info.getMd5(), cache))
            throw new IOException("Model cache integrity failure");
        // Use the ordinary server cache reader contract locally. No cache payload or key is sent to the requester.
        byte[] uuid = UuidUtils.asBytes(player);
        byte[] password = EncryptTools.encryptPassword(uuid, Files.readAllBytes(ServerModelManager.PASSWORD_FILE));
        ModelData data = EncryptTools.decryptModel(uuid, password, cache);
        if (data == null || !expected.model()
            .equals(data.getModelId())) throw new IOException("Missing preview model");
        return project(data, info.getDeclaredDefaultTexture(), Map.of(), catalogIdentity);
    }

    private static byte[] cache(String name) throws IOException {
        if (!ServerModelInfo.hasWellFormedCacheFileName(name)) throw new IOException("Invalid cache file");
        Path file = ServerModelManager.CACHE_SERVER.resolve(name);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_EXPANDED)
            throw new IOException("Unavailable preview source");
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] value = input.readNBytes(MAX_EXPANDED + 1);
            if (value.length > MAX_EXPANDED) throw new IOException("Oversized preview cache");
            return value;
        }
    }

    /** The caller owns an exact source, as for ModelExportService.java:82-101,117-126. */
    public static PreviewSource project(RawYsmModel raw) throws IOException {
        if (raw == null || raw.mainEntity == null || raw.properties == null)
            throw new IOException("Missing preview model");
        // ModelManifestLookup.java:21-28 selects an existing default, then the first player texture.
        var textures = raw.mainEntity.textures;
        String name = raw.properties.defaultTexture;
        if (!textures.containsKey(name)) name = textures.keySet()
            .stream()
            .findFirst()
            .orElseThrow(() -> new IOException("Missing player texture"));
        var player = new RawYsmModel();
        player.modelId = raw.modelId;
        player.mainEntity.mainModel = raw.mainEntity.mainModel;
        player.mainEntity.armModel = raw.mainEntity.armModel;
        player.mainEntity.textures.put(name, textures.get(name));
        player.mainEntity.animationFiles.putAll(raw.mainEntity.animationFiles);
        player.mainEntity.animationControllerFiles.addAll(raw.mainEntity.animationControllerFiles);
        player.properties.defaultTexture = name;
        player.properties.heightScale = raw.properties.heightScale;
        player.properties.widthScale = raw.properties.widthScale;
        player.properties.allCutout = raw.properties.allCutout;
        player.properties.renderLayersFirst = raw.properties.renderLayersFirst;
        player.properties.disablePreviewRotation = raw.properties.disablePreviewRotation;
        player.properties.originVer = raw.properties.originVer;
        player.properties.stableModelId = raw.properties.stableModelId;
        var data = RawYsmModelAdapter.toLegacyModelData(player, raw.modelId);
        return project(
            data,
            data.getInfo()
                .getDeclaredDefaultTexture(),
            raw.functionFiles);
    }

    static PreviewSource project(ModelData data, String declared, Map<String, RawYsmModel.RawDataFile> scripts)
        throws IOException {
        return project(data, declared, scripts, null);
    }

    private static PreviewSource project(ModelData data, String declared, Map<String, RawYsmModel.RawDataFile> scripts,
        ModelId catalogIdentity) throws IOException {
        byte[] main = data.getModel()
            .get("main");
        if (main == null || main.length == 0) throw new IOException("Missing player geometry");
        var names = data.getPlayerTextureNames();
        String selected = names.contains(declared) ? declared
            : names.stream()
                .findFirst()
                .orElseThrow(() -> new IOException("Missing player texture"));
        byte[] texture = data.getTexture()
            .get(selected);
        if (texture == null || texture.length == 0) throw new IOException("Missing player texture bytes");
        var clips = new LinkedHashMap<String, byte[]>();
        for (var entry : data.getAnimation()
            .entrySet()) {
            if (playerChannel(entry.getKey()) && entry.getValue() != null && entry.getValue().length != 0)
                clips.put(entry.getKey(), entry.getValue());
        }
        var functions = new LinkedHashMap<String, byte[]>();
        for (var entry : scripts.entrySet()) {
            if (entry.getValue() != null && entry.getValue().data != null && entry.getValue().data.length != 0)
                functions.put(entry.getKey(), entry.getValue().data);
        }
        var components = new LinkedHashMap<Integer, byte[]>();
        var pbr = data.getPbrComponents()
            .get(selected);
        if (pbr != null) {
            for (int role = 1; role <= 2; role++) {
                byte[] pixels = pbr.get(role);
                if (pixels != null && pixels.length != 0) components.put(role, pixels);
            }
        }
        String identity = catalogIdentity != null ? catalogIdentity.toString()
            : ModelIdentities.catalogDeclarations(data)
                .values().stableModelId;
        return new PreviewSource(
            primaryGeometry(main),
            texture,
            components,
            clips,
            functions,
            data.isDisablePreviewRotation(),
            identity);
    }

    private static boolean playerChannel(String key) {
        // RawModelAssembler.java:66,256-265 includes fp_arm in the player definition. Its clips
        // live in the separate first-person store and never replace names in the body domain.
        return key != null && !key.isEmpty()
            && !key.startsWith(ModelData.VEHICLE_KEY_PREFIX)
            && !key.startsWith(ModelData.PROJECTILE_KEY_PREFIX);
    }

    private static byte[] primaryGeometry(byte[] bytes) throws IOException {
        try {
            var input = new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8))
                .getAsJsonObject();
            var first = input.getAsJsonArray("minecraft:geometry")
                .get(0)
                .getAsJsonObject();
            var geometry = new JsonObject();
            var description = first.getAsJsonObject("description");
            description.remove("ysm_extra_info");
            geometry.add("description", description);
            geometry.add("bones", first.getAsJsonArray("bones"));
            var list = new JsonArray();
            list.add(geometry);
            var output = new JsonObject();
            output.add("format_version", input.get("format_version"));
            output.add("minecraft:geometry", list);
            return output.toString()
                .getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid primary geometry", invalid);
        }
    }

    public byte[] encode(PreviewKey key) throws IOException {
        var encoded = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new DeflaterOutputStream(encoded))) {
            out.writeUTF(key.model());
            out.writeUTF(key.signature());
            out.writeBoolean(disableRotation);
            out.writeUTF(identity);
            write(out, geometry);
            write(out, diffuse);
            for (int role = 1; role <= 2; role++) {
                byte[] component = components.get(role);
                out.writeBoolean(component != null);
                if (component != null) write(out, component);
            }
            write(out, animations);
            write(out, functions);
            if (out.size() > MAX_EXPANDED) throw new IOException("Oversized preview definition");
        }
        if (encoded.size() > PreviewStore.MAX_BYTES) throw new IOException("Oversized preview transfer");
        return encoded.toByteArray();
    }

    public static PreviewSource decode(PreviewKey expected, byte[] encoded) throws IOException {
        if (encoded.length == 0 || encoded.length > PreviewStore.MAX_BYTES) throw new IOException("Invalid transfer");
        var stream = new ByteArrayInputStream(encoded);
        var inflater = new Inflater();
        // Consume one stream directly. Keeping the full inflated stream in addition to the individual
        // files would duplicate the largest allocation during a primary transfer.
        try (var count = new CountingInputStream(new InflaterInputStream(stream, inflater));
            var in = new DataInputStream(count)) {
            if (!expected.model()
                .equals(in.readUTF())
                || !expected.signature()
                    .equals(in.readUTF()))
                throw new IOException("Stale preview identity");
            boolean disabled = in.readBoolean();
            String identity = in.readUTF();
            if (!ModelId.isValid(identity)) throw new IOException("Invalid preview ModelId");
            byte[] main = bytes(in, count), uv = bytes(in, count);
            var components = new LinkedHashMap<Integer, byte[]>();
            for (int role = 1; role <= 2; role++) {
                if (in.readBoolean()) components.put(role, bytes(in, count));
            }
            var animations = files(in, count, true);
            var functions = files(in, count, false);
            if (count.getCount() > MAX_EXPANDED || in.read() != -1
                || !inflater.finished()
                || inflater.getRemaining() != 0
                || stream.available() != 0) throw new IOException("Invalid preview end");
            return new PreviewSource(
                main,
                uv,
                Collections.unmodifiableMap(components),
                animations,
                functions,
                disabled,
                identity);
        } finally {
            inflater.end();
        }
    }

    private static void write(DataOutputStream out, byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_EXPANDED - out.size() - 4)
            throw new IOException("Invalid preview component");
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static void write(DataOutputStream out, Map<String, byte[]> files) throws IOException {
        if (files.size() > PreviewPacket.MAX_MEMBERS) throw new IOException("Too many preview files");
        out.writeInt(files.size());
        for (var file : files.entrySet()) {
            out.writeUTF(file.getKey());
            write(out, file.getValue());
        }
    }

    private static byte[] bytes(DataInputStream in, CountingInputStream count) throws IOException {
        int length = in.readInt();
        if (length <= 0 || length > MAX_EXPANDED - count.getCount()) throw new IOException("Invalid preview component");
        byte[] data = in.readNBytes(length);
        if (data.length != length) throw new IOException("Incomplete preview component");
        return data;
    }

    private static Map<String, byte[]> files(DataInputStream in, CountingInputStream consumed, boolean animations)
        throws IOException {
        int count = in.readInt();
        if (count < 0 || count > PreviewPacket.MAX_MEMBERS) throw new IOException("Invalid preview file count");
        var files = new LinkedHashMap<String, byte[]>();
        for (int i = 0; i < count; i++) {
            String name = in.readUTF();
            if (name.isEmpty() || animations && !playerChannel(name) || files.put(name, bytes(in, consumed)) != null)
                throw new IOException("Invalid preview file");
        }
        return Collections.unmodifiableMap(files);
    }
}
