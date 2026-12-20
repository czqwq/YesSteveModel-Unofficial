package com.fox.ysmu.data;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.annotation.Nullable;

import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.resource.mxc.PlayerPhysics;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;

import software.bernie.geckolib3.geo.raw.pojo.RawGeoModel;

public final class ModelData {

    /**
     * The key prefix a payload carries when an entry belongs to one of the model's <b>sub-entities</b> - a
     * projectile or a vehicle - rather than to the player.
     * <p>
     * {@link com.fox.ysmu.model.resource.RawYsmModelAdapter} produces these keys for geometry
     * ({@code projectile_<matchId>}), animations ({@code projectile_<matchId>}) and textures
     * ({@code projectile_<matchId>_<file>.png}), because this port has no render-target kind to hang a target on -
     * the sub-model id is the whole carrier. Upstream keeps each target's data in its own structure instead: the
     * player's textures are {@code files.player.texture} ({@code format/parser/RawModelAssembler.java:189-200}) while
     * a projectile or vehicle target gets its own single {@code "default"} texture
     * ({@code RawModelAssembler.java:274-280}).
     * <p>
     * That difference matters for exactly one question, which is what these constants exist for: which textures the
     * player may pick as a skin ({@link #getPlayerTextureNames()}). A sub-entity's texture must not be offered there -
     * picking it would draw the whole player with an arrow's or a boat's art.
     */
    public static final String PROJECTILE_KEY_PREFIX = "projectile_";

    /** See {@link #PROJECTILE_KEY_PREFIX}. */
    public static final String VEHICLE_KEY_PREFIX = "vehicle_";

    /**
     * Whether a payload texture key belongs to a sub-entity rather than to the player, i.e. whether it is one of the
     * keys {@link com.fox.ysmu.model.resource.RawYsmModelAdapter} prefixes for a projectile or vehicle target.
     */
    public static boolean isSubEntityTextureKey(String name) {
        return name != null && (name.startsWith(PROJECTILE_KEY_PREFIX) || name.startsWith(VEHICLE_KEY_PREFIX));
    }

    private final String modelId;
    private final Map<String, byte[]> model;
    private final Map<String, byte[]> texture;
    private final Map<String, byte[]> animation;
    /**
     * The model's GUI presentation images - a pack's {@code gui_background} / {@code gui_foreground} - keyed by the
     * id the parser gives them ({@code RawYsmModel.RawImage.name}, i.e. {@code "gui_background"} /
     * {@code "gui_foreground"}).
     * <p>
     * They are neither model textures nor geometry, which is why they are not in the two maps beside this one:
     * {@link #texture} is the model's texture *list* ({@code ServerModelInfo} is built from its key set and the
     * selection screen lists it as selectable skins), and {@link #model} is a map of geometry files that
     * {@code ClientModelManager} parses as JSON one key at a time. Upstream carries the same two images as
     * presentation image blobs in the model's settings/manifest
     * ({@code format/parser/ModelInfoBuilder.java:57-64} reads them into {@code settings.setGuiForeground/Background},
     * and {@code model/resource/client/asset/ClientAssetRepository.java:193-208} serves them as
     * {@code GUI_FOREGROUND} / {@code GUI_BACKGROUND} assets), i.e. beside the model's data rather than among its
     * textures or its geometry - the same split this map makes.
     */
    private final Map<String, byte[]> guiImages;
    private final ServerModelInfo info;
    private final WheelDeclarations wheelDeclarations;
    /**
     * The model's declared metadata links - an <b>ordered</b> map of link <em>type</em> to URL, straight from the
     * pack's {@code ysm.json} {@code metadata.links}
     * ({@code YSMFolderDeserializer.java:163} parses it into
     * {@link com.fox.ysmu.model.resource.pojo.RawYsmModel.RawMetadata#links}, and the OpenYSM
     * binary payload already carries it both ways: {@code YSMBinarySerializer:486-490} /
     * {@code YSMBinaryDeserializer:605-608}).
     * <p>
     * It reaches the client on both sync channels: the OpenYSM channel hands the parsed raw model to
     * {@code RawYsmModelAdapter.toLegacyModelData}, and the legacy encrypted container carries it in its own
     * version-6 section ({@code EncryptTools.LINKS_MODEL_VERSION}). Upstream has the same field and draws its two
     * first entries as buttons on the information screen
     * ({@code tmp/YesSteveModel-dev-1.20/.../client/gui/ModelInfoScreen.java:111-124}:
     * {@code Math.min(links.size(), 2)},
     * label from a {@code home}/{@code donate} preset else the type itself, click opens the URL).
     * <p>
     * Declaration order is part of the value: "the first two links" is what the screen shows, and the folder parser
     * and the binary deserializer both read them into a {@link LinkedHashMap}.
     */
    private final Map<String, String> links;
    /** Explicit base key -> component role (1 normal, 2 specular) -> PNG. Never selectable skins. */
    private final Map<String, Map<Integer, byte[]>> pbrComponents;

    /**
     * The model's own {@code preview_animation}: the clip its selection tile plays. Empty means "this model declares
     * none" - the same sentinel upstream's {@code ModelProperties.previewAnimation} uses when the pack omits the key
     * ({@code format/parser/pojo/manifest/settings/ModelProperties.java:18,75}; the folder and binary parsers both
     * default it to {@code ""}, {@code YSMFolderDeserializer.java:171} / {@code YSMBinaryDeserializer.java:604}).
     * <p>
     * It travels with the payload for the same reason {@link #guiImages} does: it is what the selection tile draws
     * with, and it is not geometry, a texture or an animation clip. Before this field the client only learned it from
     * one sync channel's own side call, so a model that arrived any other way - the built-in default is read from
     * {@code builtin/} locally - lost its own declaration and fell back to {@code idle}.
     */
    private final String previewAnimation;

    /**
     * The model's {@code disable_preview_rotation} ({@code ModelProperties.java:30,99}): upstream frames such a model
     * without the default -10 degree pitch and lifts it instead ({@code client/renderer/
     * ModelPreviewRenderer.java:267,270}). Travels with {@link #previewAnimation}, which it is declared beside.
     */
    private final boolean disablePreviewRotation;

    /**
     * The model's own language tables, locale to key/value, straight from the pack's {@code lang/*.json}
     * ({@code YSMFolderDeserializer.parseGlobalResources:1004-1008} collects them; the OpenYSM binary payload already
     * carries them both ways: {@code YSMBinarySerializer:64,437-449} / {@code YSMBinaryDeserializer:980-989}).
     * <p>
     * Only the <b>table</b> travels, not the per-file {@code hash} the parsed form keeps
     * ({@code RawYsmModel.RawLanguageFile.hash}): upstream copies just the entry maps
     * ({@code format/schema/model/views/ModelInfoView.java:45-58}) and resolves a key against the requested locale
     * and then {@code en_us} ({@code :95-111}), never reading the hash. Carrying the plain nested map also keeps one
     * shape for the client display layer instead of two.
     * <p>
     * Locale keys are the pack's own file names ({@code zh_cn}, {@code en_us}). 1.7.10 reports the running locale as
     * {@code zh_CN}/{@code en_US}, so the caller normalizes before looking a key up.
     */
    private final Map<String, Map<String, String>> languageFiles;

    public ModelData(String modelId, Type type, Map<String, byte[]> geo, Map<String, byte[]> texture,
        Map<String, byte[]> animation) {
        this(modelId, type, geo, texture, animation, null);
    }

    /**
     * The same payload with its GUI presentation images. Kept as a second constructor rather than a sixth parameter
     * on the one above so every existing caller - the legacy cache reader ({@code EncryptTools.decryptModel}), the
     * three format bakers and the tests - keeps compiling unchanged; a payload built without images simply has none.
     *
     * @param guiImages image id to PNG bytes; {@code null} and an empty map both mean "this model declares none"
     */
    public ModelData(String modelId, Type type, Map<String, byte[]> geo, Map<String, byte[]> texture,
        Map<String, byte[]> animation, @Nullable Map<String, byte[]> guiImages) {
        this(modelId, type, geo, texture, animation, guiImages, WheelDeclarations.empty());
    }

    public ModelData(String modelId, Type type, Map<String, byte[]> geo, Map<String, byte[]> texture,
        Map<String, byte[]> animation, @Nullable Map<String, byte[]> guiImages, WheelDeclarations wheelDeclarations) {
        this(modelId, type, geo, texture, animation, guiImages, wheelDeclarations, Collections.emptyMap());
    }

    public ModelData(String modelId, Type type, Map<String, byte[]> geo, Map<String, byte[]> texture,
        Map<String, byte[]> animation, @Nullable Map<String, byte[]> guiImages, WheelDeclarations wheelDeclarations,
        Map<String, Map<Integer, byte[]>> components) {
        this(modelId, type, geo, texture, animation, guiImages, wheelDeclarations, components, null);
    }

    /**
     * The full payload, with the model's metadata links (see {@link #links}).
     * <p>
     * Kept as one more overload rather than a tenth parameter on the constructor above so every existing caller - the
     * legacy cache reader, the three format bakers, the client bridge and the tests - keeps compiling unchanged; a
     * payload built without links simply has none, which is also what an older payload decodes to.
     *
     * @param links link type to URL, in declaration order; {@code null} and an empty map both mean "declares none"
     */
    public ModelData(String modelId, Type type, Map<String, byte[]> geo, Map<String, byte[]> texture,
        Map<String, byte[]> animation, @Nullable Map<String, byte[]> guiImages, WheelDeclarations wheelDeclarations,
        Map<String, Map<Integer, byte[]>> components, @Nullable Map<String, String> links) {
        this(modelId, type, geo, texture, animation, guiImages, wheelDeclarations, components, links, null, false);
    }

    /**
     * The full payload plus the model's GUI preview declaration (see {@link #previewAnimation} and
     * {@link #disablePreviewRotation}).
     * <p>
     * One more overload, for the same reason every other field got one: every existing caller - the legacy cache
     * reader, the three format bakers, the client bridge and the tests - keeps compiling unchanged, and a payload
     * built without the declaration simply has none, which is also what an older payload decodes to.
     *
     * @param previewAnimation       the clip the selection tile plays; {@code null} and {@code ""} both mean "declares
     *                               none", and the tile falls back to {@code idle} exactly as upstream does
     * @param disablePreviewRotation the model's {@code disable_preview_rotation}
     */
    public ModelData(String modelId, Type type, Map<String, byte[]> geo, Map<String, byte[]> texture,
        Map<String, byte[]> animation, @Nullable Map<String, byte[]> guiImages, WheelDeclarations wheelDeclarations,
        Map<String, Map<Integer, byte[]>> components, @Nullable Map<String, String> links,
        @Nullable String previewAnimation, boolean disablePreviewRotation) {
        this(
            modelId,
            type,
            geo,
            texture,
            animation,
            guiImages,
            wheelDeclarations,
            components,
            links,
            previewAnimation,
            disablePreviewRotation,
            null);
    }

    /**
     * The full payload plus the model's own language tables (see {@link #languageFiles}).
     * <p>
     * One more overload, for the same reason every other field got one: every existing caller - the legacy cache
     * reader, the three format bakers, the client bridge and the tests - keeps compiling unchanged, and a payload
     * built without language tables simply has none, which is also what an older payload decodes to.
     *
     * @param languageFiles locale to key/value, as the pack's {@code lang/*.json} files declare it; {@code null} and
     *                      an empty map both mean "this model declares none", and an empty per-locale table is
     *                      dropped rather than kept as an empty entry
     */
    public ModelData(String modelId, Type type, Map<String, byte[]> geo, Map<String, byte[]> texture,
        Map<String, byte[]> animation, @Nullable Map<String, byte[]> guiImages, WheelDeclarations wheelDeclarations,
        Map<String, Map<Integer, byte[]>> components, @Nullable Map<String, String> links,
        @Nullable String previewAnimation, boolean disablePreviewRotation,
        @Nullable Map<String, Map<String, String>> languageFiles) {
        this(
            modelId,
            type,
            geo,
            texture,
            animation,
            guiImages,
            wheelDeclarations,
            components,
            links,
            previewAnimation,
            disablePreviewRotation,
            languageFiles,
            "");
    }

    /** The server needs the same player texture key as the geometry, even when it only writes a legacy cache. */
    public ModelData(String modelId, Type type, Map<String, byte[]> geo, Map<String, byte[]> texture,
        Map<String, byte[]> animation, @Nullable Map<String, byte[]> guiImages, WheelDeclarations wheelDeclarations,
        Map<String, Map<Integer, byte[]>> components, @Nullable Map<String, String> links,
        @Nullable String previewAnimation, boolean disablePreviewRotation,
        @Nullable Map<String, Map<String, String>> languageFiles, String declaredDefaultTexture) {
        Map<String, Map<Integer, byte[]>> copied = new LinkedHashMap<>();
        for (Map.Entry<String, Map<Integer, byte[]>> base : components.entrySet()) {
            if (!texture.containsKey(base.getKey())) throw new IllegalArgumentException("PBR base is not a texture");
            Map<Integer, byte[]> roles = new LinkedHashMap<>();
            for (Map.Entry<Integer, byte[]> role : base.getValue()
                .entrySet()) {
                if (role.getKey() != 1 && role.getKey() != 2) throw new IllegalArgumentException("Unknown PBR role");
                roles.put(
                    role.getKey(),
                    role.getValue()
                        .clone());
            }
            copied.put(base.getKey(), Collections.unmodifiableMap(roles));
        }
        this.pbrComponents = Collections.unmodifiableMap(copied);
        this.wheelDeclarations = wheelDeclarations;
        this.links = links == null || links.isEmpty() ? Collections.emptyMap()
            : Collections.unmodifiableMap(new LinkedHashMap<>(links));
        this.previewAnimation = previewAnimation == null ? "" : previewAnimation;
        this.disablePreviewRotation = disablePreviewRotation;
        Map<String, Map<String, String>> copiedLanguages = new LinkedHashMap<>();
        if (languageFiles != null) {
            for (Map.Entry<String, Map<String, String>> entry : languageFiles.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null
                    || entry.getValue()
                        .isEmpty()) {
                    continue;
                }
                copiedLanguages.put(entry.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(entry.getValue())));
            }
        }
        this.languageFiles = Collections.unmodifiableMap(copiedLanguages);
        this.modelId = modelId;
        this.model = geo;
        this.texture = texture;
        this.animation = animation;
        this.guiImages = guiImages == null || guiImages.isEmpty() ? Collections.emptyMap()
            : Collections.unmodifiableMap(new LinkedHashMap<>(guiImages));
        this.info = new ServerModelInfo(playerTextureNames(), type, declaredDefaultTexture);
    }

    /**
     * {@link #texture}'s keys without the sub-entity entries, in the same order (see
     * {@link #isSubEntityTextureKey}). A payload whose textures are all sub-entity ones - which a real pack never
     * produces, because a player model must declare at least one texture of its own
     * ({@code RawYsmModelAdapter.validateMainPlayerModel}) - answers with an empty set, i.e. "no skins", rather than
     * with them.
     */
    private Set<String> playerTextureNames() {
        Set<String> names = new LinkedHashSet<>();
        for (String name : texture.keySet()) {
            if (!isSubEntityTextureKey(name)) {
                names.add(name);
            }
        }
        return names;
    }

    public String getModelId() {
        return modelId;
    }

    /**
     * 同一份不可变内容换一个模型 ID。评审 16 的跨轮内容投影用：载荷 map 原样共享（只读），
     * 只重建带 ID 的包装和 PBR/语言表的防御性副本。
     */
    public ModelData withModelId(String otherModelId) {
        if (otherModelId == null || otherModelId.equals(modelId)) {
            return this;
        }
        return new ModelData(
            otherModelId,
            info.getType(),
            model,
            texture,
            animation,
            guiImages,
            wheelDeclarations,
            pbrComponents,
            links,
            previewAnimation,
            disablePreviewRotation,
            languageFiles,
            info.getDeclaredDefaultTexture());
    }

    public Map<String, byte[]> getModel() {
        return model;
    }

    /**
     * Every texture this payload carries, player and sub-entity alike, keyed by the name the client builds a texture
     * id from. This is the map the upload path and the renderers consume; for "which textures may the player pick as
     * a skin" ask {@link #getPlayerTextureNames()} instead (see {@link #isSubEntityTextureKey}).
     */
    public Map<String, byte[]> getTexture() {
        return texture;
    }

    public Map<String, byte[]> getAnimation() {
        return animation;
    }

    /**
     * The names of this model's own textures, in declaration order - the list the player picks a skin from.
     * <p>
     * It is {@link #texture} minus the sub-entity entries (see {@link #isSubEntityTextureKey}). Upstream's player
     * render target holds only {@code files.player.texture}
     * ({@code format/parser/RawModelAssembler.java:189-200}), and every consumer of "the model's texture list"
     * resolves against exactly that: the selection screen's tiles, the texture count, the texture the renderer binds
     * ({@code containsTexture}, {@code format/schema/model/ModelManifestLookup.java:10-29}) and the server's
     * {@code /ysm model set <texture>} validation ({@code command/sub/ModelCommand.java:66-74}, which reads
     * {@code getPlayer().getTextureNames()}).
     */
    public Set<String> getPlayerTextureNames() {
        return info.getTextures();
    }

    /**
     * Animation files this payload already carries as structures instead of JSON text, keyed like
     * {@link #getAnimation()} ({@code main}, {@code arm}, {@code extra}, {@code projectile_<matchId>}, ...), or empty
     * when the payload only carries JSON bytes.
     * <p>
     * Same split as {@link #getPreParsedGeometry()}: the OpenYSM binary channel has bones/channels/keyframes by
     * construction, and the client's {@code RawAnimationBuilder} turns them into engine {@code Animation} objects
     * directly. A payload that really is JSON (folder model, built-in default, legacy container) keeps its bytes.
     * <p>
     * Deliberately not part of any container or cache encoding: serialising the payload still writes exactly the
     * animation JSON it always wrote.
     */
    private Map<String, RawYsmModel.RawAnimationFile> preParsedAnimations = Collections.emptyMap();

    public Map<String, RawYsmModel.RawAnimationFile> getPreParsedAnimations() {
        return preParsedAnimations;
    }

    public void setPreParsedAnimations(Map<String, RawYsmModel.RawAnimationFile> preParsedAnimations) {
        this.preParsedAnimations = preParsedAnimations == null ? Collections.emptyMap() : preParsedAnimations;
    }

    /** The model's GUI presentation images (see the field); empty when it declares none. */
    public Map<String, byte[]> getGuiImages() {
        return guiImages;
    }

    public Map<String, Map<Integer, byte[]>> getPbrComponents() {
        return pbrComponents;
    }

    public WheelDeclarations getWheelDeclarations() {
        return wheelDeclarations;
    }

    // DefaultAnimationRuntime.java:108-132. The 1.7 bridge drops original function names, so keep the
    // validated intrinsic source's borrowable subset here, separate from the serialized self declaration.
    private transient List<String> borrowedMainRoamingFields = List.of();

    public List<String> getBorrowedMainRoamingFields() {
        return borrowedMainRoamingFields;
    }

    public void setBorrowedMainRoamingFields(List<String> fields) {
        borrowedMainRoamingFields = List.copyOf(fields);
    }

    /** Sub-model key to the original target's animation domain. Legacy payloads may lack this declaration. */
    public Map<String, String> getReplacementDomains() {
        return wheelDeclarations.replacementDomains();
    }

    /**
     * The model's metadata links, link type to URL, in declaration order (see the field); empty when the model
     * declares none or arrived over a channel that predates the field.
     */
    public Map<String, String> getLinks() {
        return links;
    }

    /**
     * The model's declared {@code preview_animation} (see the field); {@code ""} when it declares none, which is the
     * sentinel upstream's {@code ModelProperties} uses too. Never {@code null}.
     */
    public String getPreviewAnimation() {
        return previewAnimation;
    }

    /** The model's declared {@code disable_preview_rotation} (see the field); false when it declares none. */
    public boolean isDisablePreviewRotation() {
        return disablePreviewRotation;
    }

    /**
     * The model's own language tables, locale to key/value (see the field); empty when it declares none or arrived
     * over a channel that predates the field. Never {@code null}.
     */
    public Map<String, Map<String, String>> getLanguageFiles() {
        return languageFiles;
    }

    public void setMd5(String md5) {
        this.info.setMd5(md5);
    }

    /**
     * The content identity of this payload, as the channel that delivered it knows it, or {@code null} when the
     * channel has none.
     * <p>
     * It exists for two consumers that both need "is this the same bytes as last time" without hashing the payload:
     * the duplicate check in {@code ClientModelManager.registerAll} (which used to MD5 every byte on the client
     * thread, 11-38 ms per model) and the client's baked-geometry cache key. The channels fill it as follows: the
     * OpenYSM binary channel uses the server-derived {@code hash1/hash2} pair (already a content hash of the model
     * plus the bake version), the legacy encrypted-cache channel uses the cache file's MD5 name, and the built-in
     * default model uses a constant because its content is the jar's own.
     * <p>
     * It is deliberately <b>not</b> part of any encrypted container: it identifies a payload that already arrived, and
     * a receiving client computes its own from the transport it used.
     */
    private String bakeIdentity;

    public String getBakeIdentity() {
        return bakeIdentity;
    }

    public void setBakeIdentity(String bakeIdentity) {
        this.bakeIdentity = bakeIdentity;
    }

    private transient PlayerPhysics playerPhysics;

    public PlayerPhysics getPlayerPhysics() {
        return playerPhysics;
    }

    public void setPlayerPhysics(PlayerPhysics physics) {
        playerPhysics = physics;
    }

    /**
     * Geometry this payload already parsed into engine POJOs, keyed like {@link #getModel()} ({@code main},
     * {@code arm}, {@code projectile_<matchId>}, {@code vehicle_<matchId>}), or empty when the payload only carries
     * JSON bytes.
     * <p>
     * The OpenYSM binary channel has structured geometry (bones/cubes/faces) by construction, and this port used to
     * re-emit it as pretty-printed JSON and immediately parse it back with Gson. When the client asks the adapter for
     * a structured payload ({@code toLegacyModelData(..., true)}), the sub-models that have no {@code sourceJson} come
     * back here instead of as bytes, and {@code ClientModelManager} builds the engine model from them directly. A
     * payload read from a folder (or from the legacy encrypted container, which is JSON by design) keeps its bytes in
     * {@link #getModel()} and leaves this map empty.
     * <p>
     * Deliberately not part of any container or cache encoding: it is a process-local shortcut, so serialising the
     * payload still writes exactly the JSON bytes it always wrote.
     */
    private Map<String, RawGeoModel> preParsedGeometry = Collections.emptyMap();

    public Map<String, RawGeoModel> getPreParsedGeometry() {
        return preParsedGeometry;
    }

    public void setPreParsedGeometry(Map<String, RawGeoModel> preParsedGeometry) {
        this.preParsedGeometry = preParsedGeometry == null ? Collections.emptyMap() : preParsedGeometry;
    }

    public ServerModelInfo getInfo() {
        return info;
    }
}
