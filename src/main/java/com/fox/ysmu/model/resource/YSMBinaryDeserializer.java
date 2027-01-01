package com.fox.ysmu.model.resource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import javax.annotation.Nullable;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.nativebridge.NativeModel;
import com.fox.ysmu.ysmu;

import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;

public class YSMBinaryDeserializer implements AutoCloseable {

    private static final AtomicReference<DeserializeProfileSnapshot> LAST_PROFILE = new AtomicReference<>();

    /**
     * Opt-in per-model phase timing. The per-model profile allocates a snapshot, builds its model name and emits an
     * INFO line, so on a normal client it must cost nothing. Enable with {@code YSMU_PERF_REGISTRATION=1},
     * {@code -Dysmu.perf.registration=true}, the dedicated {@code -Dysmu.perf.binaryPhases=true} or
     * {@code Config.DEBUG_MODEL_LOAD}. {@link #installProfileTraceForTest} is the deterministic seam for the offline
     * checks; the lightweight {@link #summary()} counters stay on either way.
     */
    private static final String PERF_TRACE_PROPERTY = "ysmu.perf.registration";
    private static final String BINARY_PHASES_PROPERTY = "ysmu.perf.binaryPhases";
    private static final boolean PERF_TRACE_ENV_ENABLED = "1".equals(System.getenv("YSMU_PERF_REGISTRATION"));
    private static final boolean PERF_TRACE_PROPERTY_ENABLED = Boolean
        .parseBoolean(System.getProperty(PERF_TRACE_PROPERTY, "false"))
        || Boolean.parseBoolean(System.getProperty(BINARY_PHASES_PROPERTY, "false"));
    private static volatile Boolean perfTraceOverride;

    private static final AtomicLong SUMMARY_DECODES = new AtomicLong();
    private static final AtomicLong SUMMARY_BYTES = new AtomicLong();
    private static final AtomicLong SUMMARY_NANOS = new AtomicLong();
    private static final AtomicLong SUMMARY_FAILURES = new AtomicLong();

    /** Whether the detailed (per-phase, per-model) deserialize profile is recorded. Off by default. */
    public static boolean detailedProfileEnabled() {
        Boolean override = perfTraceOverride;
        if (override != null) {
            return override;
        }
        return Config.DEBUG_MODEL_LOAD || PERF_TRACE_ENV_ENABLED || PERF_TRACE_PROPERTY_ENABLED;
    }

    /** Diagnostic seam for the offline check: force the detail switch; {@code null} restores it. */
    public static void installProfileTraceForTest(@Nullable Boolean enabled) {
        perfTraceOverride = enabled;
    }

    private final YSMByteBuf reader;
    private final int format;
    private final RawYsmModel model;
    /**
     * Whether this stream is one of this mod's own baked sync payloads rather than a real OpenYSM {@code .ysm} file.
     * <p>
     * The two are read by the two constructors, and the baked layout has two extra per-animation strings at the end
     * of each animation record ({@code anim_speed} / {@code anim_time_update}, see
     * {@link YSMBinarySerializer#writeAnimationFileContent}). Reading them from a real {@code .ysm} - which has no
     * such fields - would misparse every animation after the first, so the distinction is explicit here instead of
     * being inferred from {@code format}: a real file declares its format in its header, and a payload is read with
     * the format the baker used, which is the same number.
     */
    private final boolean bakedPayload;
    private final HistoricalYsmDecoder historical;
    private final boolean nativeBacked;
    /** Lightweight totals for every decode; the per-phase profile below is opt-in. */
    private final long startedNanos;
    private final int bytes;
    /** Detailed per-phase timing, or {@code null} while {@link #detailedProfileEnabled()} is off. */
    @Nullable
    private final DeserializeProfile profile;
    @Nullable
    private String failureStage;
    private boolean finished;

    public YSMBinaryDeserializer(byte[] decompressedData) {
        this.bytes = decompressedData == null ? 0 : decompressedData.length;
        this.startedNanos = System.nanoTime();
        this.profile = newProfile();
        long nativeStart = profile == null ? 0L : System.nanoTime();
        RawYsmModel nativeModel;
        try {
            nativeModel = NativeModel.decode(decompressedData, 0);
        } catch (RuntimeException | Error failure) {
            nativeDecode(nativeStart, NativeModel.takeDecodeProfile(), true);
            finish(null, 0, false);
            throw failure;
        }
        nativeDecode(nativeStart, NativeModel.takeDecodeProfile(), false);
        this.nativeBacked = nativeModel != null;
        if (nativeBacked) {
            this.historical = null;
            this.reader = new YSMByteBuf(Unpooled.buffer(0));
            this.format = nativeModel.formatVersion;
            this.model = nativeModel;
            this.bakedPayload = false;
            return;
        }
        long historicalStart = profile == null ? 0L : System.nanoTime();
        HistoricalYsmDecoder decoder;
        try {
            decoder = new HistoricalYsmDecoder(decompressedData);
        } catch (RuntimeException | Error failure) {
            if (profile != null) {
                profile.historical(historicalStart);
            }
            markFailure("historical");
            finish(null, 0, false);
            throw failure;
        }
        this.historical = decoder;
        if (profile != null) {
            profile.historical(historicalStart);
        }
        this.reader = historical.reader();
        this.format = historical.format();
        this.model = historical.model();
        this.bakedPayload = false;
    }

    public YSMBinaryDeserializer(byte[] decompressedData, int format) {
        this.bytes = decompressedData == null ? 0 : decompressedData.length;
        this.startedNanos = System.nanoTime();
        this.profile = newProfile();
        if (format < 27 || format > 32) {
            markFailure("format");
            finish(null, format, false);
            throw new UnsupportedOperationException("Unsupported YSMU sync format: " + format);
        }
        this.historical = null;
        long nativeStart = profile == null ? 0L : System.nanoTime();
        RawYsmModel nativeModel;
        try {
            nativeModel = NativeModel.decode(decompressedData, format);
        } catch (RuntimeException | Error failure) {
            nativeDecode(nativeStart, NativeModel.takeDecodeProfile(), true);
            finish(null, format, false);
            throw failure;
        }
        nativeDecode(nativeStart, NativeModel.takeDecodeProfile(), false);
        this.nativeBacked = nativeModel != null;
        if (nativeBacked) {
            this.reader = new YSMByteBuf(Unpooled.buffer(0));
            this.format = format;
            this.model = nativeModel;
            this.bakedPayload = true;
            return;
        }
        this.reader = new YSMByteBuf(Unpooled.wrappedBuffer(decompressedData));
        this.format = format;
        this.model = new RawYsmModel();
        this.model.formatVersion = this.format;
        int flags = SyncPlayerUpdates.flags(decompressedData);
        if (flags != 0) {
            reader.getRawBuf()
                .skipBytes(SyncPlayerUpdates.payloadOffset(decompressedData, flags));
            framedPayload = decompressedData;
        }
        this.model.properties.originVer = ModelOriginVersion.toModVersion(ModelOriginVersion.LEGACY);
        this.bakedPayload = true;
    }

    @Nullable
    private static DeserializeProfile newProfile() {
        return detailedProfileEnabled() ? new DeserializeProfile() : null;
    }

    /** Attributes one native decode; the detail fields are skipped when the profile is off. */
    private void nativeDecode(long startedAt, @Nullable NativeModel.DecodeProfile decodeProfile, boolean threw) {
        DeserializeProfile current = profile;
        if (current != null) {
            current.nativeNanos = System.nanoTime() - startedAt;
            current.takeNative(decodeProfile);
        }
        if (threw) {
            markFailure(
                decodeProfile != null && decodeProfile.failure != null ? "native:" + decodeProfile.failure : "native");
        }
    }

    private void markFailure(String stage) {
        if (failureStage == null) {
            failureStage = stage;
        }
    }

    /** Ends this decode once: the lightweight summary always, the per-model snapshot only with the detail switch on. */
    private void finish(@Nullable RawYsmModel model, int format, boolean nativeBacked) {
        if (finished) {
            return;
        }
        finished = true;
        long total = System.nanoTime() - startedNanos;
        SUMMARY_DECODES.incrementAndGet();
        SUMMARY_BYTES.addAndGet(bytes);
        SUMMARY_NANOS.addAndGet(total);
        if (failureStage != null) {
            SUMMARY_FAILURES.incrementAndGet();
        }
        if (profile != null) {
            profile.log(model, format, nativeBacked, total, bytes, failureStage);
        }
    }

    private byte[] framedPayload;

    private RawYsmModel deserializeInternal(boolean closeOnExit) {
        if (nativeBacked) {
            if (closeOnExit) reader.close();
            return model;
        }
        if (historical != null) {
            try {
                long decodeStart = profile == null ? 0L : System.nanoTime();
                try {
                    historical.decode();
                } catch (RuntimeException | Error failure) {
                    markFailure("historical");
                    throw failure;
                } finally {
                    if (profile != null) {
                        profile.historical(decodeStart);
                    }
                }
                if (closeOnExit) {
                    timed(Section.FOOTER, () -> historical.finish(model));
                }
                return model;
            } finally {
                if (closeOnExit) reader.close();
            }
        }
        try {
            deserializeModern();
            if (framedPayload != null) {
                SyncPlayerUpdates.apply(model, SyncPlayerUpdates.flags(framedPayload), framedPayload);
                framedPayload = null;
            }
            return model;
        } catch (RuntimeException | Error failure) {
            markFailure("modern");
            throw failure;
        } finally {
            if (closeOnExit) this.reader.close();
        }
    }

    public RawYsmModel deserialize() {
        try {
            return deserializeInternal(true);
        } catch (RuntimeException | Error failure) {
            markFailure("deserialize");
            throw failure;
        } finally {
            finish(model, format, nativeBacked);
        }
    }

    public RawYsmModel deserializeKeepOpen() {
        try {
            return deserializeInternal(false);
        } catch (RuntimeException | Error failure) {
            markFailure("deserialize");
            throw failure;
        }
    }

    public void parseYSMFooter(RawYsmModel footer) {
        try {
            if (nativeBacked) {
                return;
            }
            if (historical != null) {
                timed(Section.FOOTER, () -> historical.finish(footer));
                return;
            }
            timed(Section.FOOTER, () -> {
                try {
                    if (format < 9) { // 《9没有
                        return;
                    }
                    if (reader.getRawBuf()
                        .readableBytes() == 0) {
                        return;
                    }
                    model.footer.unkInt1 = reader.readVarInt(); // always 1

                    if (model.footer.unkInt1 != 0) {
                        model.footer.rand = reader.readString(); // 随机字符串
                    }

                    model.footer.time = reader.readVarLong(); // Unix 时间戳 如 1775738769

                    if (model.footer.unkInt1 != 0) {
                        model.footer.extra = reader.readString(); // 导出时的额外字符串

                        if (format >= 24) {
                            model.footer.unkInt2 = reader.readVarInt(); // always 0，暂时没看到过其他的情况，似乎是字符串
                        }
                    }
                } catch (RuntimeException t) {
                    throw new RuntimeException("Failed to parse YSM footer", t);
                }
            });
        } catch (RuntimeException | Error failure) {
            // The footer is parsed by a separate call on every keep-open reader. Its failure has to reach the
            // lightweight summary even when the detailed profile (whose timed() wrapper does the marking) is off;
            // finish() below stays the single, idempotent place that counts the decode.
            markFailure(Section.FOOTER.key);
            throw failure;
        } finally {
            finish(model, format, nativeBacked);
        }
    }

    /**
     * Gives one avatar of a modern payload to the author it belongs to.
     * <p>
     * The avatar's name is the pairing key when it names an author - that is how the format the name comes from
     * associates the two ({@code projector.cc:991-1002} for the legacy container) and what
     * {@link RawYsmModelAdapter}/{@code YSMFolderDeserializer} put there when they read a pack
     * ({@code YSMFolderDeserializer.parseMetadata:211-219} passes the author's name into {@code RawImage.name}).
     * The positional rule this used to apply alone is kept as the fallback, because a payload written by another
     * exporter may name its avatars after the files instead of after the authors; and it is applied only to an
     * author that has no avatar yet, so a list whose gaps survive {@code YSMBinarySerializer.writeMetadata}'s
     * skip-null-avatars rule no longer hands every avatar to the wrong author.
     */
    private void assignAvatar(RawYsmModel.RawImage avatar, int index) {
        RawYsmModel.RawMetadata.Author target = authorWithoutAvatarNamed(avatar.name);
        if (target == null && index < model.metadata.authors.size()
            && model.metadata.authors.get(index).avatarImage == null) {
            target = model.metadata.authors.get(index);
        }
        if (target == null) {
            model.metadata.extraAvatars.add(avatar);
            return;
        }
        target.avatar = avatar.name;
        target.avatarImage = avatar;
    }

    /** The author named {@code name} that has no avatar yet, or {@code null} when there is none. */
    private RawYsmModel.RawMetadata.Author authorWithoutAvatarNamed(String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        for (RawYsmModel.RawMetadata.Author author : model.metadata.authors) {
            if (author.avatarImage == null && name.equals(author.name)) {
                return author;
            }
        }
        return null;
    }

    private void deserializeModern() {
        timed(Section.SOUND, this::parseSoundFiles);
        timed(Section.FUNCTION, this::parseFunctionFiles);
        timed(Section.LANGUAGE, this::parseLanguageFiles);

        if (format < 26) {
            int subEntityTotalCount = reader.readVarInt();
            for (int i = 0; i < subEntityTotalCount; ++i) {
                parseSubEntity(model.vehicles, "SubEntity", i);
            }
            int footerFlag = reader.readVarInt(); // always 00
        } else {
            int vehiclesTotalCount = reader.readVarInt();
            for (int i = 0; i < vehiclesTotalCount; ++i) parseSubEntity(model.vehicles, "Vehicle", i);

            int projectilesTotalCount = reader.readVarInt();
            for (int i = 0; i < projectilesTotalCount; ++i) parseSubEntity(model.projectiles, "Projectile", i);
        }

        int unknownEntityFlag = reader.readVarInt();
        if (unknownEntityFlag != 1) throw new RuntimeException("Expected 1 after SubEntities");

        int animationCount = reader.readVarInt();
        for (int i = 0; i < animationCount; ++i) {
            int type = reader.readVarInt();
            String hash = reader.readString();

            RawYsmModel.RawAnimationFile animRef = timed(Section.ANIMATION, this::parseAnimations);
            model.mainEntity.animationFiles.put(HistoricalYsmDecoder.animationKey(type), animRef);
            animRef.animType = type;
            animRef.fileHash = hash;
        }

        timed(Section.ANIMATION, () -> parseAnimationControllers(model.mainEntity.animationControllerFiles, true));

        timed(Section.TEXTURE, () -> parseTextureFiles(model.mainEntity.textures));

        int modelTotalCount = reader.readVarInt();
        List<RawYsmModel.RawGeometry> tempMainModels = new ArrayList<>();
        for (int i = 0; i < modelTotalCount; ++i) {
            int modelType = reader.readVarInt();
            String hash = reader.readString();

            RawYsmModel.RawGeometry geoRef = timed(Section.GEOMETRY, this::parseModels);
            geoRef.sha256 = hash;
            geoRef.modelType = modelType;
            tempMainModels.add(geoRef);
        }
        assignMainModels(tempMainModels);

        parseYSMJson();
        if (reader.getRawBuf()
            .readableBytes() >= 4
            && reader.getRawBuf()
                .getInt(
                    reader.getRawBuf()
                        .readerIndex())
                == 0x32554d59) {
            reader.getRawBuf()
                .skipBytes(4);
            model.properties.originVer = reader.readString();
            model.properties.stableModelId = reader.readString();
        }
    }

    private void logOffset(String label) {
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY) {
            ysmu.LOG.info("[YSMU-MODEL] {} @ 0x{}", label, Integer.toHexString(reader.getOffset()));
        }
    }

    private void parseSubEntity(Map<String, RawYsmModel.RawSubEntity> targetMap, String categoryName, int index) {
        logOffset("parseSubEntity ENTER " + categoryName + "[" + index + "]");
        RawYsmModel.RawSubEntity subEntity = new RawYsmModel.RawSubEntity();
        String subModuleName = "";
        if (format <= 26) {
            subModuleName = reader.readString();
            subEntity.identifier = subModuleName;
        } else {
            subEntity.identifier = categoryName + "_" + index; // >=26沒有Header Name
        }
        logOffset("parseSubEntity hasSubAnim FLAG");
        int animationCount = reader.readVarInt();
        for (int i = 0; i < animationCount; ++i) {
            logOffset("parseSubEntity anim HASH start");
            String hash = reader.readString();
            logOffset("parseSubEntity anim HASH done -> call parseAnimations");
            RawYsmModel.RawAnimationFile rawAnimationFile = timed(Section.ANIMATION, this::parseAnimations);
            logOffset("parseSubEntity parseAnimations DONE");
            subEntity.animationFiles.put(categoryName, rawAnimationFile);
            rawAnimationFile.fileHash = hash;
        }

        logOffset("parseSubEntity hasSubController FLAG");
        // Hex dump the raw bytes at transition boundary to compare with C++ offsets
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY) {
            int pos = reader.getOffset();
            int dumpLen = Math.min(
                200,
                reader.getRawBuf()
                    .readableBytes());
            byte[] raw = new byte[dumpLen];
            reader.getRawBuf()
                .getBytes(pos, raw);
            StringBuilder sb = new StringBuilder("[YSMU-MODEL] HEXDUMP @ 0x");
            sb.append(Integer.toHexString(pos))
                .append(" (")
                .append(dumpLen)
                .append(" bytes):");
            for (int bi = 0; bi < raw.length; bi++) {
                if (bi % 32 == 0) sb.append('\n');
                sb.append(String.format("%02X ", raw[bi] & 0xFF));
            }
            ysmu.LOG.info(sb.toString());
        }
        timed(Section.ANIMATION, () -> parseAnimationControllers(subEntity.animationControllerFiles, false));

        logOffset("parseSubEntity texture start");
        RawYsmModel.RawTexture baseTex = timed(Section.TEXTURE, () -> parseSubEntityTexture(index));
        subEntity.textures.put(baseTex.name, baseTex);

        logOffset("parseSubEntity modelHash start");
        String modelHash = reader.readString();
        logOffset("parseSubEntity call parseModels");
        subEntity.model = timed(Section.GEOMETRY, this::parseModels);
        logOffset("parseSubEntity parseModels DONE");
        subEntity.model.sha256 = modelHash;

        if (format > 26) {
            logOffset("parseSubEntity footer names start");
            int matchCount = reader.readVarInt();
            if (matchCount < 0 || matchCount > reader.getRawBuf()
                .readableBytes()) throw new IllegalArgumentException("Invalid replacement match count");
            subEntity.matchIds = new String[matchCount];
            for (int i = 0; i < matchCount; i++) subEntity.matchIds[i] = reader.readString();
            if (matchCount == 1) subEntity.identifier = subEntity.matchIds[0];
            // decoder.cc:1184-1197 and projector.cc:892-911. v27+ stores an ordered vector with
            // potentially repeated matches. Preserve the sync lookup for unique names and retain
            // collisions under their slots, even if a literal match already used that slot's name.
            if (targetMap.containsKey(subEntity.identifier)) {
                String slot = categoryName + "_" + index;
                subEntity.identifier = slot;
                for (int suffix = 1; targetMap.containsKey(subEntity.identifier); suffix++) {
                    subEntity.identifier = slot + "_" + suffix;
                }
            }
            logOffset("parseSubEntity footer names DONE");
        }

        targetMap.put(subEntity.identifier, subEntity);
    }

    /** One sub-entity's base texture and its PBR sub-textures, kept separate so the texture timer wraps one block. */
    private RawYsmModel.RawTexture parseSubEntityTexture(int index) {
        RawYsmModel.RawTexture baseTex = new RawYsmModel.RawTexture();
        SpecialImageResult imgRes = parseSpecialImage();
        baseTex.hash = imgRes.hash;
        baseTex.data = imgRes.data;
        baseTex.width = reader.readVarInt();
        baseTex.height = reader.readVarInt();
        baseTex.imageFormat = reader.readVarInt();
        baseTex.unknownFlag = reader.readVarInt();
        baseTex.name = "base_texture_" + index;

        // Sub Textures
        logOffset("parseSubEntity subTexture count");
        int subTextureSize = reader.readVarInt();
        for (int i = 0; i < subTextureSize; ++i) {
            RawYsmModel.RawTexture.SubTexture subTex = new RawYsmModel.RawTexture.SubTexture();
            subTex.specularType = reader.readVarInt();
            SpecialImageResult specRes = parseSpecialImage();
            subTex.hash = specRes.hash;
            subTex.data = specRes.data;
            subTex.width = reader.readVarInt();
            subTex.height = reader.readVarInt();
            subTex.imageFormat = reader.readVarInt();
            subTex.unknownFlag = reader.readVarInt();
            baseTex.subTextures.add(subTex);
        }
        return baseTex;
    }

    private RawYsmModel.RawGeometry parseModels() {
        RawYsmModel.RawGeometry geo = new RawYsmModel.RawGeometry();

        int boneCount = reader.readVarInt();
        for (int i = 0; i < boneCount; i++) {
            RawYsmModel.RawBone bone = new RawYsmModel.RawBone();
            bone.parentName = reader.readString();
            int cubeCount = reader.readVarInt();

            for (int j = 0; j < cubeCount; j++) {
                RawYsmModel.RawCube cube = new RawYsmModel.RawCube();
                int faceCount = reader.readVarInt();
                for (int k = 0; k < faceCount; k++) {
                    RawYsmModel.RawFace face = new RawYsmModel.RawFace();
                    face.normal = readVector3D(); // normal
                    for (int v = 0; v < 4; v++) {
                        face.positions[v] = readVector3D(); // position
                        face.u[v] = reader.readFloat(); // u
                        face.v[v] = reader.readFloat(); // v
                    }
                    cube.faces.add(face);
                }
                cube.unkInt1 = reader.readVarInt();
                cube.unkInt2 = reader.readVarInt();
                cube.unkInt3 = reader.readVarInt();
                bone.cubes.add(cube);
            }

            bone.name = reader.readString();
            bone.unkPad1 = reader.readVarInt();
            bone.unkPad2 = reader.readVarInt();
            bone.unkPad3 = reader.readVarInt();
            bone.unkPad4 = reader.readVarInt();
            bone.unkPad5 = reader.readVarInt();

            bone.pivot = readVector3D();
            bone.rotation = readVector3D();
            geo.bones.add(bone);
        }

        geo.identifier = reader.readString();
        geo.textureHeight = reader.readFloat();
        geo.textureWidth = reader.readFloat();
        geo.visibleBoundsHeight = reader.readFloat();
        geo.visibleBoundsWidth = reader.readFloat();

        int visibleBoundsOffsetSize = reader.readVarInt();
        // phase55：这个 varint 来自（解压后的）字节流。旧实现直接分配 new float[声明值]，于是负值抛
        // NegativeArraySizeException、超大值（如 2^30）会在读到任何数据之前就申请数 GB 内存。每个元素固定
        // 4 字节，声明数量超过剩余字节数在任何合法流里都不可能成立，先比较再分配。
        int remainingBytes = reader.getRawBuf()
            .readableBytes();
        if (visibleBoundsOffsetSize < 0 || (long) visibleBoundsOffsetSize * 4L > remainingBytes) {
            throw new RuntimeException(
                "Invalid visible bounds offset count " + visibleBoundsOffsetSize
                    + " ("
                    + remainingBytes
                    + " byte(s) left)");
        }
        geo.visibleBoundsOffset = new float[visibleBoundsOffsetSize];
        for (int i = 0; i < visibleBoundsOffsetSize; i++) {
            geo.visibleBoundsOffset[i] = reader.readFloat();
        }

        geo.unkFloat1 = reader.readFloat();
        geo.unkFloat2 = reader.readFloat();

        int hasInfoJsonFlag = reader.readVarInt();
        if (hasInfoJsonFlag > 0) {
            parseLegacyYSMInfo();
        }

        geo.footerPad1 = reader.readVarInt();
        geo.footerPad2 = reader.readVarInt();
        geo.footerPad3 = reader.readVarInt();

        return geo;
    }

    private void parseYSMJson() {
        model.properties.sha256 = reader.readString();
        int isNewVersionYsm = reader.readVarInt();

        if (isNewVersionYsm != 0) {
            if (format <= 15) {
                reader.readVarInt(); // unknown
            }

            model.metadata.name = reader.readString();
            model.metadata.tips = reader.readString();
            model.metadata.licenseType = reader.readString();
            model.metadata.licenseDescription = reader.readString();

            int authorsCount = reader.readVarInt();
            for (int i = 0; i < authorsCount; i++) {
                RawYsmModel.RawMetadata.Author author = new RawYsmModel.RawMetadata.Author();
                author.name = reader.readString();
                author.role = reader.readString();
                int contactsCount = reader.readVarInt();
                for (int j = 0; j < contactsCount; j++) {
                    author.contacts.put(reader.readString(), reader.readString());
                }
                author.comment = reader.readString();
                model.metadata.authors.add(author);
            }

            int linksCount = reader.readVarInt();
            for (int i = 0; i < linksCount; i++) {
                model.metadata.links.put(reader.readString(), reader.readString());
            }
        }

        model.properties.widthScale = reader.readFloat();
        model.properties.heightScale = reader.readFloat();

        int extraAnimationsCount = reader.readVarInt();
        for (int i = 0; i < extraAnimationsCount; i++) {
            model.properties.extraAnimations.put(reader.readString(), reader.readString());
        }

        if (format > 9) {
            int extraAnimationButtonsCount = reader.readVarInt();
            for (int i = 0; i < extraAnimationButtonsCount; i++) {
                RawYsmModel.ExtraAnimationButton btn = new RawYsmModel.ExtraAnimationButton();
                btn.id = reader.readString();
                btn.name = reader.readString();
                btn.sound = reader.readString();

                int configurationFormsCount = reader.readVarInt();
                for (int j = 0; j < configurationFormsCount; j++) {
                    RawYsmModel.ConfigForm form = new RawYsmModel.ConfigForm();
                    form.type = reader.readString();
                    form.title = reader.readString();
                    form.description = reader.readString();
                    form.defaultValue = reader.readString();
                    form.step = reader.readFloat();
                    form.min = reader.readFloat();
                    form.max = reader.readFloat();
                    int labelsSize = reader.readVarInt();
                    for (int l = 0; l < labelsSize; l++) {
                        form.labels.put(reader.readString(), reader.readString());
                    }
                    btn.forms.add(form);
                }
                model.properties.extraAnimationButtons.add(btn);
            }

            int extraAnimationClassifyCount = reader.readVarInt();
            for (int i = 0; i < extraAnimationClassifyCount; i++) {
                RawYsmModel.ExtraAnimationClassify classify = new RawYsmModel.ExtraAnimationClassify();
                classify.id = reader.readString();
                int classificationExtrasCount = reader.readVarInt();
                for (int j = 0; j < classificationExtrasCount; j++) {
                    classify.extras.put(reader.readString(), reader.readString());
                }
                model.properties.extraAnimationClassifies.add(classify);
            }
        }

        model.properties.defaultTexture = reader.readString();
        model.properties.previewAnimation = reader.readString();
        model.properties.isFree = reader.readVarInt() != 0;

        if (format > 4) {
            model.properties.renderLayersFirst = reader.readVarInt() != 0;
        }

        if (format >= 15) {
            model.properties.allCutout = reader.readVarInt() != 0;
            model.properties.disablePreviewRotation = reader.readVarInt() != 0;
        }

        if (format > 15) {
            model.properties.guiNoLighting = reader.readVarInt() != 0;
            if (format >= 32) {
                model.properties.mergeMultilineExpr = reader.readVarInt() != 0;
            }

            model.properties.guiForeground = reader.readString();
            model.properties.guiBackground = reader.readString();

            int avatarsCount = reader.readVarInt();
            if (avatarsCount > 0) {
                timed(Section.TEXTURE, () -> {
                    for (int i = 0; i < avatarsCount; i++) {
                        RawYsmModel.RawImage avatar = new RawYsmModel.RawImage();
                        avatar.name = reader.readString();
                        avatar.data = reader.readByteArray();
                        avatar.width = reader.readVarInt();
                        avatar.height = reader.readVarInt();
                        avatar.format = reader.readVarInt();
                        avatar.unknownFlag = reader.readVarInt();
                        avatar.isPng = false;
                        assignAvatar(avatar, i);
                    }
                });
            }
        }

        if (format <= 15) return;

        int backgroundImagesCount = reader.readVarInt();
        if (backgroundImagesCount > 0) {
            timed(Section.TEXTURE, () -> {
                for (int i = 0; i < backgroundImagesCount; i++) {
                    RawYsmModel.RawImage bg = new RawYsmModel.RawImage();
                    bg.name = reader.readString();
                    bg.data = reader.readByteArray();
                    bg.width = reader.readVarInt();
                    bg.height = reader.readVarInt();
                    bg.format = reader.readVarInt();
                    bg.unknownFlag = reader.readVarInt();
                    model.properties.backgroundImages.add(bg);
                }
            });
        }
        // Native legacy v3/container/decoder.cc:1205-1207; LegacyFormalModelMapper.java:41-43.
        // Earlier layouts have no origin field and upstream leaves their historical index at zero.
        if (format >= 27) {
            int origin = reader.readVarInt();
            model.properties.originVer = ModelOriginVersion.toModVersion(origin);
            // Preserve the public legacy alias: this was previously misnamed as a footer version.
            model.footer.version = origin;
        }
    }

    private void parseLegacyYSMInfo() {
        model.metadata.name = reader.readString();
        model.metadata.tips = reader.readString();
        int extraAnimationsCount = reader.readVarInt();
        for (int i = 0; i < extraAnimationsCount; i++) {
            reader.readString(); // extra animation name
        }
        int authorsCount = reader.readVarInt();
        for (int i = 0; i < authorsCount; i++) {
            RawYsmModel.RawMetadata.Author author = new RawYsmModel.RawMetadata.Author();
            author.name = reader.readString();
            model.metadata.authors.add(author);
        }
        model.metadata.licenseType = reader.readString();
        model.properties.isFree = reader.readVarInt() != 0;
    }

    private RawYsmModel.RawAnimationFile parseAnimations() {
        RawYsmModel.RawAnimationFile animFile = new RawYsmModel.RawAnimationFile();

        logOffset("parseAnimations ENTER (before animCount)");
        int animationCount = reader.readVarInt();
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY)
            ysmu.LOG.info("[YSMU-MODEL] parseAnimations animCount={}", animationCount);
        for (int animIndex = 0; animIndex < animationCount; ++animIndex) {
            logOffset("parseAnimations anim[" + animIndex + "] name start");
            RawYsmModel.RawAnimation anim = new RawYsmModel.RawAnimation();
            anim.name = reader.readString();
            anim.length = reader.readFloat() / 20.0f;
            anim.loopMode = reader.readVarInt();

            if (format > 9) {
                anim.unkInt1 = reader.readVarInt();
                anim.unkInt2 = reader.readVarInt();
                logOffset("parseAnimations anim[" + animIndex + "] blendWeight");
                int blendWeightMolangCount = reader.readVarInt();
                for (int i = 0; i < blendWeightMolangCount; i++) {
                    // 1 = float
                    // 2 = string
                    byte datatype = reader.readByte();

                    if (datatype == 0x01) {
                        anim.blendWeight = reader.readFloat();
                    } else if (datatype == 0x02) {
                        anim.blendWeight = reader.readString();
                    }
                }
                anim.unkInt4 = reader.readVarInt();
            }

            logOffset("parseAnimations anim[" + animIndex + "] bones");
            int boneCount = reader.readVarInt();
            if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY && boneCount > 3) {
                ysmu.LOG.info("[YSMU-MODEL]   bones={}", boneCount);
            }
            for (int i = 0; i < boneCount; ++i) {
                RawYsmModel.RawBoneAnimation ba = new RawYsmModel.RawBoneAnimation();
                ba.boneName = reader.readString();
                if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY && boneCount > 4 && i == 0) {
                    logOffset("    first bone '" + ba.boneName + "'");
                }
                parseChannel(ba.rotation);
                parseChannel(ba.position);
                parseChannel(ba.scale);
                anim.boneAnimations.add(ba);
            }

            // Timeline
            logOffset("parseAnimations anim[" + animIndex + "] timeline");
            int timelineEventGroupsCount = reader.readVarInt();
            if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY && timelineEventGroupsCount > 10) {
                ysmu.LOG.info("[YSMU-MODEL]   timeline groups={}", timelineEventGroupsCount);
            }
            for (int i = 0; i < timelineEventGroupsCount; ++i) {
                RawYsmModel.RawTimelineEvent event = new RawYsmModel.RawTimelineEvent();
                if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY && timelineEventGroupsCount > 10 && i == 0) {
                    logOffset("  first timeline group");
                }
                int timelineEventsCount = reader.readVarInt();
                if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY && timelineEventsCount > 15) {
                    ysmu.LOG.info("[YSMU-MODEL]   timeline group[{}] events={}", i, timelineEventsCount);
                }
                for (int j = 0; j < timelineEventsCount; ++j) {
                    event.events.add(reader.readString());
                }
                event.timestamp = reader.readFloat() / 20.0f;
                anim.timelineEvents.add(event);
            }

            // Effects
            if (format > 9) {
                logOffset("parseAnimations anim[" + animIndex + "] effects");
                int soundEffectsCount = reader.readVarInt();
                if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY && soundEffectsCount > 0) {
                    ysmu.LOG.info("[YSMU-MODEL]   soundEffects={}", soundEffectsCount);
                }
                for (int i = 0; i < soundEffectsCount; i++) {
                    RawYsmModel.RawSoundEffect sfx = new RawYsmModel.RawSoundEffect();
                    if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY && i < 3) {
                        logOffset("    sfx[" + i + "] name");
                    }
                    sfx.effectName = reader.readString();
                    sfx.timestamp = reader.readFloat() / 20.0f;
                    anim.soundEffects.add(sfx);
                }
            }
            // Baked payloads carry Bedrock's `anim_speed` / `anim_time_update` after the effects block; a real
            // `.ysm` does not have them at all, which is what `bakedPayload` decides. See the field's javadoc.
            if (bakedPayload) {
                anim.animSpeed = readOptionalString();
                anim.animTimeUpdate = readOptionalString();
            }
            logOffset("parseAnimations anim[" + animIndex + "] DONE (" + anim.name + ")");
            animFile.animations.put(anim.name, anim);
        }

        logOffset("parseAnimations EXIT");
        return animFile;
    }

    /** Reads the {@code 0}/{@code 1}+string pair {@code YSMBinarySerializer.writeOptionalString} writes. */
    private String readOptionalString() {
        return reader.readVarInt() != 0 ? reader.readString() : null;
    }

    private void parseChannel(List<RawYsmModel.RawKeyframe> channel) {
        int keyframeCount = reader.readVarInt();
        if (keyframeCount == 0) return;

        for (int i = 0; i < keyframeCount; i++) {
            RawYsmModel.RawKeyframe kf = new RawYsmModel.RawKeyframe();
            kf.timestamp = reader.readFloat() / 20.0f;
            kf.interpolationMode = reader.readVarInt();

            Object[] firstData = new Object[3];
            for (int j = 0; j < 3; j++) {
                byte datatype = reader.readByte();
                if (datatype == 0x01) {
                    firstData[j] = reader.readFloat();
                } else if (datatype == 0x02) {
                    firstData[j] = reader.readString();
                }
            }

            kf.hasPreData = reader.readVarInt() > 0;
            if (kf.hasPreData) {
                for (int j = 0; j < 3; j++) {
                    byte datatype = reader.readByte();
                    if (datatype == 0x01) {
                        kf.postData[j] = reader.readFloat();
                    } else if (datatype == 0x02) {
                        kf.postData[j] = reader.readString();
                    }
                }

                kf.preData = firstData;
                kf.hasPreData = true;
            } else {

                kf.postData = firstData;
                kf.hasPreData = false;
            }
            channel.add(kf);
        }
    }

    private void parseAnimationControllers(List<RawYsmModel.RawAnimationControllerFile> targetList, boolean readName) {
        logOffset("parseAnimationControllers ENTER count");
        int controllerCount = reader.readVarInt();
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY)
            ysmu.LOG.info("[YSMU-MODEL] parseAnimationControllers count={}, readName={}", controllerCount, readName);
        for (int i = 0; i < controllerCount; i++) {
            RawYsmModel.RawAnimationControllerFile file = new RawYsmModel.RawAnimationControllerFile();

            if (format <= 15) {
                file.legacyUnknownInt = reader.readVarInt();
                file.name = "legacy_controller_" + i;
            } else {
                if (readName) file.name = reader.readString();
                file.hash = reader.readString();
            }

            parseAnimationControllerBody(file.controllers);
            targetList.add(file);
        }
    }

    private void parseAnimationControllerBody(Map<String, RawYsmModel.RawAnimationController> targetMap) {
        logOffset("parseAnimationControllerBody ENTER");
        int animationCount = reader.readVarInt();
        if (Config.DEBUG_MODEL_LOAD && Config.DEBUG_MODEL_BINARY)
            ysmu.LOG.info("[YSMU-MODEL] parseAnimationControllerBody animationCount={}", animationCount);
        for (int animIndex = 0; animIndex < animationCount; ++animIndex) {
            RawYsmModel.RawAnimationController entry = new RawYsmModel.RawAnimationController();
            entry.animationName = reader.readString();
            entry.initialState = reader.readString();

            int statesCount = reader.readVarInt();
            for (int s = 0; s < statesCount; s++) {
                RawYsmModel.RawControllerState state = new RawYsmModel.RawControllerState();
                state.name = reader.readString();

                // animations
                int animationsSize = reader.readVarInt();
                for (int j = 0; j < animationsSize; j++) {
                    RawYsmModel.RawEntry value = new RawYsmModel.RawEntry(reader.readString(), reader.readString());
                    state.animationEntries.add(value);
                    state.animations.put(value.name, value.value);
                }
                // transitions
                int transitionsSize = reader.readVarInt();
                for (int j = 0; j < transitionsSize; j++) {
                    RawYsmModel.RawEntry value = new RawYsmModel.RawEntry(reader.readString(), reader.readString());
                    state.transitionEntries.add(value);
                    state.transitions.put(value.name, value.value);
                }
                // on_entry
                int onEntryCount = reader.readVarInt();
                for (int j = 0; j < onEntryCount; j++) {
                    state.onEntry.add(reader.readString());
                }
                // on_exit
                int onExitCount = reader.readVarInt();
                for (int j = 0; j < onExitCount; j++) {
                    state.onExit.add(reader.readString());
                }
                // blend_transition
                if (reader.readVarInt() != 0) {
                    state.blendTransitionValue = reader.readFloat();
                } else {
                    int blendTransitionsCount = reader.readVarInt();
                    for (int j = 0; j < blendTransitionsCount; j++) {
                        state.blendTransitions.put(reader.readFloat(), reader.readFloat());
                    }
                }
                state.blendViaShortestPath = reader.readVarInt() != 0;
                // sound_effects (format > 26)
                if (format > 26) {
                    int soundEffectsCount = reader.readVarInt();
                    for (int j = 0; j < soundEffectsCount; j++) {
                        state.soundEffects.add(reader.readString());
                    }
                }
                entry.states.add(state);
            }
            targetMap.put(entry.animationName, entry);
        }
    }

    private void parseSoundFiles() {
        int soundCount = reader.readVarInt();
        for (int i = 0; i < soundCount; i++) {
            String soundName = reader.readString();
            String hash = "";
            if (format > 15) {
                hash = reader.readString(); // soundHash
            }
            byte[] data = reader.readByteArray();
            model.soundFiles.put(soundName, new RawYsmModel.RawDataFile(hash, data));
        }
    }

    private void parseFunctionFiles() {
        int functionCount = reader.readVarInt();
        for (int i = 0; i < functionCount; i++) {
            String functionName = reader.readString();
            String hash = reader.readString();
            byte[] data = reader.readByteArray();
            model.functionFiles.put(functionName, new RawYsmModel.RawDataFile(hash, data));
        }
    }

    private void parseLanguageFiles() {
        int languageCount = reader.readVarInt();
        for (int i = 0; i < languageCount; i++) {
            String languageName = reader.readString();
            String hash = reader.readString();
            int nodesCount = reader.readVarInt();
            Map<String, String> langMap = new LinkedHashMap<>();
            for (int j = 0; j < nodesCount; j++) {
                langMap.put(reader.readString(), reader.readString());
            }
            model.languageFiles.put(languageName, new RawYsmModel.RawLanguageFile(hash, langMap));
        }
    }

    private void parseTextureFiles(Map<String, RawYsmModel.RawTexture> targetMap) {
        int textureCount = reader.readVarInt();
        for (int i = 0; i < textureCount; i++) {
            RawYsmModel.RawTexture tex = new RawYsmModel.RawTexture();
            tex.name = reader.readString();
            tex.hash = reader.readString();
            tex.data = reader.readByteArray();
            tex.width = reader.readVarInt();
            tex.height = reader.readVarInt();
            tex.imageFormat = reader.readVarInt();
            tex.unknownFlag = reader.readVarInt();

            int subTextureSize = reader.readVarInt();
            for (int j = 0; j < subTextureSize; j++) {
                RawYsmModel.RawTexture.SubTexture subTex = new RawYsmModel.RawTexture.SubTexture();
                subTex.specularType = reader.readVarInt();
                SpecialImageResult specRes = parseSpecialImage();
                subTex.hash = specRes.hash;
                subTex.data = specRes.data;
                subTex.width = reader.readVarInt();
                subTex.height = reader.readVarInt();
                subTex.imageFormat = reader.readVarInt();
                subTex.unknownFlag = reader.readVarInt();
                tex.subTextures.add(subTex);
            }
            targetMap.put(tex.name, tex);
        }
    }

    private SpecialImageResult parseSpecialImage() {
        String imageHash = reader.readString();
        byte[] imageData = reader.readByteArray();
        return new SpecialImageResult(imageHash, imageData);
    }

    private float[] readVector3D() {
        return new float[] { reader.readFloat(), reader.readFloat(), reader.readFloat() };
    }

    private void assignMainModels(List<RawYsmModel.RawGeometry> tempMainModels) {
        for (RawYsmModel.RawGeometry tempMainModel : tempMainModels) {
            switch (tempMainModel.modelType) {
                case 1:
                    model.mainEntity.mainModel = tempMainModel;
                    break;
                case 2:
                    model.mainEntity.armModel = tempMainModel;
                    break;
                case 3:
                    RawYsmModel.RawSubEntity subEntity = new RawYsmModel.RawSubEntity();
                    subEntity.model = tempMainModel;
                    subEntity.identifier = "minecraft:arrow";
                    model.projectiles.put(subEntity.identifier, subEntity);
                    break;
                default:
                    throw new RuntimeException("Unknown model type: " + tempMainModel.modelType);
            }
        }
    }

    private void timed(Section section, Runnable action) {
        DeserializeProfile current = profile;
        if (current == null) {
            action.run();
            return;
        }
        long started = System.nanoTime();
        try {
            action.run();
        } catch (RuntimeException | Error failure) {
            markFailure(section.key);
            throw failure;
        } finally {
            current.section(section, System.nanoTime() - started);
        }
    }

    private <T> T timed(Section section, Supplier<T> action) {
        DeserializeProfile current = profile;
        if (current == null) {
            return action.get();
        }
        long started = System.nanoTime();
        try {
            return action.get();
        } catch (RuntimeException | Error failure) {
            markFailure(section.key);
            throw failure;
        } finally {
            current.section(section, System.nanoTime() - started);
        }
    }

    /** Top-level sections the binary format reports separately; nested reads are attributed to their caller. */
    private enum Section {

        SOUND("sound"),
        FUNCTION("function"),
        LANGUAGE("language"),
        GEOMETRY("geometry"),
        ANIMATION("animation"),
        TEXTURE("texture"),
        FOOTER("footer");

        final String key;

        Section(String key) {
            this.key = key;
        }
    }

    /** Latest binary deserialize profile. A single slot: concurrent loads overwrite it; diagnostics only. */
    public static DeserializeProfileSnapshot lastProfileForTest() {
        return LAST_PROFILE.get();
    }

    /** Immutable read-only snapshot of one binary deserialize; {@code -1} marks a phase that did not run. */
    public static final class DeserializeProfileSnapshot {

        public final String model;
        public final int format;
        public final boolean nativeBacked;
        public final long totalNanos;
        public final long nativeNanos;
        public final long historicalNanos;
        public final long soundNanos;
        public final long functionNanos;
        public final long languageNanos;
        public final long geometryNanos;
        public final long animationNanos;
        public final long textureNanos;
        public final long footerNanos;
        public final long otherNanos;
        public final long nativeDecodeNanos;
        public final long nativeProjectNanos;
        public final long nativeValidateNanos;
        public final long nativeImageNanos;
        public final long nativeAudioNanos;
        public final int bytes;
        public final String failure;

        private DeserializeProfileSnapshot(String model, int format, boolean nativeBacked, long totalNanos,
            long nativeNanos, long historicalNanos, long soundNanos, long functionNanos, long languageNanos,
            long geometryNanos, long animationNanos, long textureNanos, long footerNanos, long otherNanos,
            long nativeDecodeNanos, long nativeProjectNanos, long nativeValidateNanos, long nativeImageNanos,
            long nativeAudioNanos, int bytes, String failure) {
            this.model = model;
            this.format = format;
            this.nativeBacked = nativeBacked;
            this.totalNanos = totalNanos;
            this.nativeNanos = nativeNanos;
            this.historicalNanos = historicalNanos;
            this.soundNanos = soundNanos;
            this.functionNanos = functionNanos;
            this.languageNanos = languageNanos;
            this.geometryNanos = geometryNanos;
            this.animationNanos = animationNanos;
            this.textureNanos = textureNanos;
            this.footerNanos = footerNanos;
            this.otherNanos = otherNanos;
            this.nativeDecodeNanos = nativeDecodeNanos;
            this.nativeProjectNanos = nativeProjectNanos;
            this.nativeValidateNanos = nativeValidateNanos;
            this.nativeImageNanos = nativeImageNanos;
            this.nativeAudioNanos = nativeAudioNanos;
            this.bytes = bytes;
            this.failure = failure;
        }

        /** Sum of the reported phases; the profile sets {@code other} so this equals {@link #totalNanos}. */
        public long stageSumNanos() {
            return sum(
                nativeNanos,
                historicalNanos,
                soundNanos,
                functionNanos,
                languageNanos,
                geometryNanos,
                animationNanos,
                textureNanos,
                footerNanos,
                otherNanos);
        }
    }

    /** One constructor+deserialize timing record; the enclosing decode end stores its single snapshot. */
    private static final class DeserializeProfile {

        long nativeNanos = -1L;
        long historicalNanos = -1L;
        long soundNanos = -1L;
        long functionNanos = -1L;
        long languageNanos = -1L;
        long geometryNanos = -1L;
        long animationNanos = -1L;
        long textureNanos = -1L;
        long footerNanos = -1L;
        long nativeDecodeNanos = -1L;
        long nativeProjectNanos = -1L;
        long nativeValidateNanos = -1L;
        long nativeImageNanos = -1L;
        long nativeAudioNanos = -1L;

        DeserializeProfile() {}

        /** Copies the phases of the native decoder's own profile, when it produced one. */
        void takeNative(@Nullable NativeModel.DecodeProfile decodeProfile) {
            if (decodeProfile != null) {
                nativeDecodeNanos = decodeProfile.decodeNanos;
                nativeProjectNanos = decodeProfile.projectNanos;
                nativeValidateNanos = decodeProfile.validateNanos;
                nativeImageNanos = decodeProfile.imageValidateNanos;
                nativeAudioNanos = decodeProfile.audioValidateNanos;
            }
        }

        void historical(long startedAt) {
            historicalNanos = add(historicalNanos, System.nanoTime() - startedAt);
        }

        void section(Section section, long nanos) {
            switch (section) {
                case SOUND:
                    soundNanos = add(soundNanos, nanos);
                    break;
                case FUNCTION:
                    functionNanos = add(functionNanos, nanos);
                    break;
                case LANGUAGE:
                    languageNanos = add(languageNanos, nanos);
                    break;
                case GEOMETRY:
                    geometryNanos = add(geometryNanos, nanos);
                    break;
                case ANIMATION:
                    animationNanos = add(animationNanos, nanos);
                    break;
                case TEXTURE:
                    textureNanos = add(textureNanos, nanos);
                    break;
                case FOOTER:
                    footerNanos = add(footerNanos, nanos);
                    break;
                default:
                    break;
            }
        }

        void log(RawYsmModel model, int format, boolean nativeBacked, long total, int bytes, @Nullable String failure) {
            try {
                long measured = sum(
                    nativeNanos,
                    historicalNanos,
                    soundNanos,
                    functionNanos,
                    languageNanos,
                    geometryNanos,
                    animationNanos,
                    textureNanos,
                    footerNanos);
                long other = total - measured;
                String modelName = model == null ? null : model.modelId;
                if ((modelName == null || modelName.isEmpty()) && model != null && model.properties != null) {
                    modelName = model.properties.stableModelId;
                }
                if ((modelName == null || modelName.isEmpty()) && model != null && model.metadata != null) {
                    modelName = model.metadata.name;
                }
                if (modelName == null || modelName.isEmpty()) {
                    modelName = "-";
                }
                modelName = modelName.replaceAll("\\s+", "_");
                DeserializeProfileSnapshot snapshot = new DeserializeProfileSnapshot(
                    modelName,
                    format,
                    nativeBacked,
                    total,
                    nativeNanos,
                    historicalNanos,
                    soundNanos,
                    functionNanos,
                    languageNanos,
                    geometryNanos,
                    animationNanos,
                    textureNanos,
                    footerNanos,
                    other,
                    nativeDecodeNanos,
                    nativeProjectNanos,
                    nativeValidateNanos,
                    nativeImageNanos,
                    nativeAudioNanos,
                    bytes,
                    failure);
                LAST_PROFILE.set(snapshot);
                ysmu.LOG.info(
                    "[YSMU-PERF] binary deserialize phases model={} format={} native={} totalMs={} nativeMs={}"
                        + " historicalMs={} soundMs={} functionMs={} languageMs={} geometryMs={} animationMs={}"
                        + " textureMs={} footerMs={} otherMs={} bytes={} nativeDecodeMs={} nativeProjectMs={}"
                        + " nativeValidateMs={} nativeImageMs={} nativeAudioMs={} failure={}",
                    modelName,
                    format,
                    nativeBacked ? "yes" : "no",
                    ms(total),
                    ms(nativeNanos),
                    ms(historicalNanos),
                    ms(soundNanos),
                    ms(functionNanos),
                    ms(languageNanos),
                    ms(geometryNanos),
                    ms(animationNanos),
                    ms(textureNanos),
                    ms(footerNanos),
                    ms(other),
                    bytes,
                    ms(nativeDecodeNanos),
                    ms(nativeProjectNanos),
                    ms(nativeValidateNanos),
                    ms(nativeImageNanos),
                    ms(nativeAudioNanos),
                    failure == null ? "-" : failure);
            } catch (Throwable ignored) {
                // Diagnostics must never mask the deserialization result or its exception.
            }
        }

        private static long add(long current, long nanos) {
            return current < 0L ? nanos : current + nanos;
        }
    }

    /**
     * Lightweight, always-on decode totals; {@code decodes} counts constructor+deserialize attempts (including the
     * failed ones), so no per-model string, snapshot or log line is built while the detail switch is off.
     */
    public record DeserializeSummary(long decodes, long bytes, long totalNanos, long failures) {}

    public static DeserializeSummary summary() {
        return new DeserializeSummary(
            SUMMARY_DECODES.get(),
            SUMMARY_BYTES.get(),
            SUMMARY_NANOS.get(),
            SUMMARY_FAILURES.get());
    }

    private static long sum(long... values) {
        long total = 0L;
        for (long value : values) {
            if (value > 0L) {
                total += value;
            }
        }
        return total;
    }

    private static String ms(long nanos) {
        return nanos < 0L ? "-1" : String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0d);
    }

    @Override
    public void close() throws Exception {
        finish(model, format, nativeBacked);
        if (reader != null) {
            reader.close();
        }
    }

    private static class SpecialImageResult {

        public String hash;
        public byte[] data;

        public SpecialImageResult(String hash, byte[] data) {
            this.hash = hash;
            this.data = data;
        }
    }

    public YSMByteBuf getReader() {
        return reader;
    }
}
