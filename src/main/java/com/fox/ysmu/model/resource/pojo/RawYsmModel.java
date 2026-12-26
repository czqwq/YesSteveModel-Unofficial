package com.fox.ysmu.model.resource.pojo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fox.ysmu.model.resource.mxc.PlayerPhysics;
import com.fox.ysmu.nativebridge.NativeModel;

public class RawYsmModel {

    public transient NativeModel nativeOwner;
    /** Source thumbnail for the server preview store, outside the legacy model payload. */
    public transient byte[] previewImage;
    /** RawModelAssembler.java:420-430 keeps the optional icon separate from the model button thumbnail. */
    public transient byte[] iconImage;

    public String modelId = "";
    public int formatVersion;
    public RawMetadata metadata = new RawMetadata();
    public RawProperties properties = new RawProperties();
    public RawMainEntity mainEntity = new RawMainEntity();
    public Map<String, RawSubEntity> vehicles = new LinkedHashMap<>();
    public Map<String, RawSubEntity> projectiles = new LinkedHashMap<>();
    public Map<String, RawDataFile> soundFiles = new LinkedHashMap<>();
    public Map<String, RawDataFile> functionFiles = new LinkedHashMap<>();
    public Map<String, RawLanguageFile> languageFiles = new LinkedHashMap<>();
    public RawFooter footer = new RawFooter();

    public static class RawMainEntity {

        public transient PlayerPhysics physics;

        public RawGeometry mainModel;
        public RawGeometry armModel;
        public Map<String, RawTexture> textures = new LinkedHashMap<>();
        public Map<String, RawAnimationFile> animationFiles = new LinkedHashMap<>();
        public List<RawAnimationControllerFile> animationControllerFiles = new ArrayList<>();
    }

    public static class RawAnimationControllerFile {

        public String name = "";
        public String hash = "";
        public int legacyUnknownInt;
        public byte[] sourceJson;
        public Map<String, RawAnimationController> controllers = new LinkedHashMap<>();
    }

    public static class RawSubEntity {

        public String identifier = "";
        public String[] matchIds;
        public RawGeometry model;
        public Map<String, RawTexture> textures = new LinkedHashMap<>();
        public Map<String, RawAnimationFile> animationFiles = new LinkedHashMap<>();
        public List<RawAnimationControllerFile> animationControllerFiles = new ArrayList<>();
    }

    public static class RawGeometry {

        public transient NativeModel.Resource nativeResource;

        // Historical decoder.cc:404-445,488-491: parsed container data, not global metadata.
        public RawMetadata extraInfo;
        public boolean extraInfoFree;
        public List<String> extraAnimationNames = new ArrayList<>();
        public Map<String, String> scriptVariables = new LinkedHashMap<>();
        public List<String> initialize = new ArrayList<>();
        public List<String> preAnimation = new ArrayList<>();
        public int v5GlobalCubeCount;
        public int modelType;
        public String identifier = "";
        public String sha256 = "";
        public float textureWidth = 64f;
        public float textureHeight = 64f;
        public float visibleBoundsWidth;
        public float visibleBoundsHeight;
        public float[] visibleBoundsOffset;
        public float unkFloat1;
        public float unkFloat2;
        public int footerPad1;
        public int footerPad2;
        public int footerPad3;
        public byte[] sourceJson;
        public List<RawBone> bones = new ArrayList<>();
    }

    public static class RawBone {

        public String name = "";
        public String parentName = "";
        public float[] pivot = new float[3];
        public float[] rotation = new float[3];
        public int unkPad1;
        public int unkPad2;
        public int unkPad3;
        public int unkPad4;
        public int unkPad5;
        public List<RawCube> cubes = new ArrayList<>();
    }

    public static class RawCube {

        public List<RawFace> faces = new ArrayList<>();
        public int unkInt1;
        public int unkInt2;
        public int unkInt3;
    }

    public static class RawFace {

        public float[] normal = new float[3];
        public float[][] positions = new float[4][3];
        public float[] u = new float[4];
        public float[] v = new float[4];
    }

    public static class RawAnimationFile {

        public transient NativeModel.Resource nativeResource;
        // RawModelAssembler.java:466-475 passes the relative file name to AnimationBuilder.
        // The 1.7 folder reader lowers clips after parsing. Keep the name out of synced payloads.
        public transient String sourceName;

        public int animType;
        public String fileHash = "";
        public byte[] sourceJson;
        public Map<String, RawAnimation> animations = new LinkedHashMap<>();
    }

    public static class RawAnimation {

        // Native projector.cc:274-310 does not activate these legacy fields; retain them as parsed data.
        public Object startDelay;
        public Object loopDelay;
        public Boolean overridePrevious;
        public String name = "";
        public float length;
        public int loopMode;
        public Object blendWeight;
        public int unkInt1;
        public int unkInt2;
        public int unkInt4;
        public List<RawBoneAnimation> boneAnimations = new ArrayList<>();
        public List<RawTimelineEvent> timelineEvents = new ArrayList<>();
        public List<RawSoundEffect> soundEffects = new ArrayList<>();
        /**
         * Bedrock's per-animation {@code anim_speed}: a number or a MoLang expression returning the playback rate.
         * Carried to the engine's {@link software.bernie.geckolib3.core.builder.Animation#animSpeed} by
         * {@code RawYsmModelAdapter.createAnimationJson} and read there by {@code ClientModelManager.attachAnimSpeed}.
         *
         * <p>
         * Before this field existed the value only survived the paths that keep the animation's original JSON
         * ({@code RawAnimationFile.sourceJson}, i.e. a flat folder model and a legacy bare-YSGP {@code .ysm}); the
         * OpenYSM binary payload is re-emitted from these structure fields, so without a field here the value was
         * dropped for every model on the binary channel - which is the default channel
         * ({@code Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL}). See {@code YSMBinarySerializer.writeAnimationFileContent}.
         */
        public String animSpeed;
        /**
         * Bedrock's per-animation {@code anim_time_update}: a MoLang expression returning the animation time in
         * seconds. Same chain and same reason as {@link #animSpeed}; consumed by the engine's
         * {@link software.bernie.geckolib3.core.builder.Animation#animTimeUpdate}, whose advance
         * {@code AnimationController} already implements.
         */
        public String animTimeUpdate;
        /** AnimationBuilder.java:57-83 has no particle channel. Keep its presence with the source clip only. */
        public transient boolean hasParticleEffects;
    }

    public static class RawBoneAnimation {

        public String boneName = "";
        public List<RawKeyframe> rotation = new ArrayList<>();
        public List<RawKeyframe> position = new ArrayList<>();
        public List<RawKeyframe> scale = new ArrayList<>();
    }

    public static class RawKeyframe {

        public float timestamp;
        public int interpolationMode;
        public Object[] postData;
        public Object[] preData;
        public boolean hasPreData;

        public RawKeyframe() {
            this(new Object[] { 0f, 0f, 0f }, new Object[] { 0f, 0f, 0f });
        }

        // AnimationBuilder.java:106-116. A fully decoded frame can adopt both vectors directly.
        public RawKeyframe(Object[] pre, Object[] post) {
            preData = pre;
            postData = post;
        }
    }

    public static class RawTimelineEvent {

        public float timestamp;
        public List<String> events = new ArrayList<>();
    }

    public static class RawSoundEffect {

        public String effectName = "";
        public float timestamp;
    }

    public static class RawTexture {

        public String name = "";
        public String sourceFileName = "";
        public String hash = "";
        public int width;
        public int height;
        public int imageFormat;
        public byte[] data;
        public int unknownFlag = 1;
        public List<SubTexture> subTextures = new ArrayList<>();
        /**
         * 本次解析对象上已经转成 PNG 的字节（评审 08）。只活在这个不可变解析结果里，不写回 wire；
         * {@code toServerModelInfo}、{@code toLegacyModelData} 与序列化器因此共用一次解码/编码。
         */
        public transient byte[] convertedPngData;

        public static class SubTexture {

            public String hash = "";
            public int specularType;
            public int width;
            public int height;
            public int imageFormat;
            public byte[] data;
            public int unknownFlag = 1;
            public transient byte[] convertedPngData;
        }
    }

    public static class RawAnimationController {

        public String animationName = "";
        public String initialState = "";
        public List<RawControllerState> states = new ArrayList<>();
    }

    public static class RawControllerState {

        // AnimationControllerBuilder.java:77-93 preserves every array position, including repeated destinations.
        // Legacy lookups still use the last value by name, while serialization reads the ordered entries.
        public void addAnimation(String name, String condition) {
            animationEntries.add(new RawEntry(name, condition));
            animations.put(name, condition);
        }

        public void addTransition(String name, String condition) {
            transitionEntries.add(new RawEntry(name, condition));
            transitions.put(name, condition);
        }

        public List<RawEntry> animationEntries = new ArrayList<>();
        public List<RawEntry> transitionEntries = new ArrayList<>();
        public String name = "";
        public Map<String, String> animations = new LinkedHashMap<>();
        public Map<String, String> transitions = new LinkedHashMap<>();
        public List<String> onEntry = new ArrayList<>();
        public List<String> onExit = new ArrayList<>();
        public List<String> soundEffects = new ArrayList<>();
        public float blendTransitionValue;
        public boolean blendViaShortestPath;
        public Map<Float, Float> blendTransitions = new LinkedHashMap<>();
    }

    public static class RawMetadata {

        /** ModelManifest.java:19-20 permits absent metadata. The 1.7 legacy wire always needs a non-null object. */
        public transient boolean declared;
        public String name = "";
        public String tips = "";
        public String licenseType = "";
        public String licenseDescription = "";
        public List<Author> authors = new ArrayList<>();
        public Map<String, String> links = new LinkedHashMap<>();
        public List<RawImage> extraAvatars = new ArrayList<>();

        public static class Author {

            public String name = "";
            public String role = "";
            public String comment = "";
            public Map<String, String> contacts = new LinkedHashMap<>();
            public String avatar = "";
            public RawImage avatarImage;
        }
    }

    public static class RawImage {

        public String name = "";
        public byte[] data;
        public int width;
        public int height;
        public int format;
        public int unknownFlag = 1;
        public boolean isPng;
        public transient byte[] convertedPngData;
    }

    public static class RawProperties {

        // RawModelAssembler.java:82-85,119-125: source folders default to the current release.
        public String originVer = "3.0.0";
        public String sha256 = "";
        /** Upstream Properties.model_id, distinct from the source/container digest. */
        public String stableModelId = "";
        public float widthScale = 0.7f;
        public float heightScale = 0.7f;
        public String defaultTexture = "default";
        public String previewAnimation = "";
        public boolean isFree;
        public boolean renderLayersFirst;
        public boolean allCutout;
        public Boolean individualExtraPlayerUpdate;
        public Boolean individualShadowPlayerUpdate;
        public boolean disablePreviewRotation;
        /**
         * {@code gui_no_lighting} - parsed (YSMFolderDeserializer:176) and carried over the wire
         * (YSMBinarySerializer:552 / YSMBinaryDeserializer:672), and it has <b>no consumer in this repository</b> on
         * purpose, because no authority for its meaning was found:
         * <ul>
         * <li>upstream's only consumer copies the value into the native protobuf
         * ({@code tmp/YesSteveModel-dev-1.20/.../format/parser/ModelInfoBuilder.java:95}
         * {@code .setGuiNoLighting(properties.guiNoLighting)},
         * {@code src/main/proto/manifest/info/model_settings.proto:11} {@code bool gui_no_lighting = 5;}), i.e. the
         * behaviour lives in native code this repository does not build or read;</li>
         * <li>the available native source has no live reader either: the field is decoded from the legacy container
         * and projected into the protobuf ({@code tmp/YesSteveModel-Native-dev/modules/legacy/src/v3/container/
         * decoder.cc:1192}, {@code .../v3/conversion/projector.cc:525},
         * {@code .../proto/include/proto/manifest/info/model_settings.proto.h:13}) but the renderer's only mention is
         * a commented-out block, {@code modules/gfx/src/renderer/render_impl.inc:97-101}, guarding on a
         * {@code kGuiNoLighting} template parameter that is not declared anywhere in that module (the renderer's
         * template parameters are {@code kCulling}, {@code kIris}, {@code kHasPbr}, {@code kPosOnly}), so it is dead
         * text rather than a consumer;</li>
         * <li>the reference branch does consume it - {@code
         * tmp/YesSteveModel-Unofficial-perf-previewUI/.../client/ClientModelManager.java:112-113,2192} +
         * {@code util/RenderUtil.java:607-614}, which turns off {@code RenderHelper.enableStandardItemLighting} and
         * drives a full-bright lightmap for a model that opts in - but {@code AGENTS.md} says that branch is a
         * completed port, not a correct one, so its choice is not authority for inventing the semantics here.</li>
         * </ul>
         * Kept as a recorded gap: wiring it would mean inventing a brightness behaviour and a switch to control it.
         * See the task-9 decision briefing for the options and their costs.
         */
        public boolean guiNoLighting;
        public boolean mergeMultilineExpr = false;
        public String guiForeground = "";
        public String guiBackground = "";
        public List<RawImage> backgroundImages = new ArrayList<>();
        public Map<String, String> extraAnimations = new LinkedHashMap<>();
        public List<ExtraAnimationClassify> extraAnimationClassifies = new ArrayList<>();
        public List<ExtraAnimationButton> extraAnimationButtons = new ArrayList<>();
        /** Field presence distinguishes a checked empty MAIN declaration from a historical source with no list. */
        public boolean hasRoamingDeclaration;
        public List<String> roamingFields = new ArrayList<>();
    }

    public static class ExtraAnimationClassify {

        public String id = "";
        public Map<String, String> extras = new LinkedHashMap<>();
    }

    public static class ExtraAnimationButton {

        public String sound = "";
        public String id = "";
        public String name = "";
        public String description = "";
        public List<ConfigForm> forms = new ArrayList<>();
    }

    public static class ConfigForm {

        public String type = "";
        public String title = "";
        public String description = "";
        /**
         * The MoLang expression this form reads and writes, taken from the JSON key {@code "value"} - for example
         * {@code v.roaming.player_size}. The name is historic (upstream keeps the same expression as
         * {@code read_program} and builds {@code write_program} as {@code expression + "=t.value"}); it is not a
         * numeric default, so do not parse it as one.
         */
        public String defaultValue = "";
        public float step;
        public float min;
        public float max;
        public Map<String, String> labels = new LinkedHashMap<>();
    }

    public static class RawDataFile {

        public String hash = "";
        public byte[] data;

        public RawDataFile() {}

        public RawDataFile(String hash, byte[] data) {
            this.hash = hash;
            this.data = data;
        }
    }

    public static class RawLanguageFile {

        public String hash = "";
        public Map<String, String> data = new LinkedHashMap<>();

        public RawLanguageFile() {}

        public RawLanguageFile(String hash, Map<String, String> data) {
            this.hash = hash;
            this.data = data;
        }
    }

    public static class RawFooter {

        public String orderInfo = "";
        public int version = 65535;
        public int unkInt1 = 1;
        public String rand = "";
        public long time;
        public String extra = "";
        public int unkInt2;
    }

    /** Native ControllerState animations/transitions are ordered vectors, with repeatable names. */
    public static class RawEntry {

        public final String name;
        public final String value;

        public RawEntry(String name, String value) {
            this.name = name;
            this.value = value;
        }
    }
}
