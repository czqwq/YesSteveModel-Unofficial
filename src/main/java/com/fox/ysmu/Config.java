package com.fox.ysmu;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Locale;

import javax.annotation.Nullable;

import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

import com.fox.ysmu.model.catalog.RestrictedModelPolicy;
import com.fox.ysmu.nativebridge.DeviceQuality;
import com.fox.ysmu.util.ControllerUtils;

public class Config {

    private static Configuration configuration;
    private static File configFile;
    private static ModelAccess acceptedAccess;

    /** One candidate for both authorization settings. The scan publishes them with its catalog. */
    public record ModelAccess(RestrictedModelPolicy policy, boolean restrictedAuth) {}

    /** Upstream config/ClientConfig.java: network SessionMode AUTO/LOCAL (81509d78). */
    public enum SessionMode {
        AUTO,
        LOCAL
    }

    public static SessionMode SESSION_MODE = SessionMode.AUTO;

    // General Config
    public static boolean DISCLAIMER_SHOW = true;
    public static boolean PRINT_ANIMATION_ROULETTE_MSG = false;
    /**
     * 模型动画音效的音量百分比（0-100，默认 100）。上游 {@code ClientConfig.SOUND_VOLUME}
     * （{@code config/ClientConfig.java:16,61}，默认 100）在 {@code MinecraftSoundInstance.java:25} 把它乘进每条
     * 自定义音效的音量（{@code configuredVolume * SOUND_VOLUME / 100}）；本仓的落点是
     * {@code YSMSoundManager#volumeScale()}，由 {@code MolangSoundPlayback} 与
     * {@code YSMSoundManager} 的各条播放路径共同乘入，另有设置页滑条（{@code ConfigScreen}）写回它。
     */
    public static double SOUND_VOLUME = 100.0;
    public static boolean DISABLE_SELF_MODEL = false;
    public static boolean DISABLE_OTHER_MODEL = false;
    public static boolean DISABLE_SELF_HANDS = false;
    /**
     * Show Model ID First: model selection cards title with the model ID (the folder/file leaf) instead of the name
     * the model author declared in ysm.json. Port of upstream ClientConfig.SHOW_MODEL_ID_FIRST
     * (config/ClientConfig.java:63-64).
     */
    public static boolean SHOW_MODEL_ID_FIRST = false;
    /**
     * ClientConfig.DISABLE_PROJECTILE_MODEL. CustomProjectileEntity.java:54-57 controls presentation.
     * MixinRenderManager leaves the host renderer in charge when the replacement is disabled.
     */
    public static boolean DISABLE_PROJECTILE_MODEL = false;
    /**
     * Stops this client from drawing a pack's vehicle sub-entity, so a boat/minecart/horse keeps its vanilla renderer.
     *
     * <p>
     * Upstream's switch is {@code ClientConfig.DISABLE_VEHICLE_MODEL}
     * ({@code tmp/YesSteveModel-dev-1.20/.../config/ClientConfig.java:13,51-52}, config key
     * {@code DisableVehicleModel}),
     * consumed at the same dispatcher wrap ({@code mixin/client/EntityRenderDispatcherMixin.java:46}) and by the same
     * ticker ({@code client/animation/AnimationParallelTicker.java:64-66}). This port's vehicle replacement is entered
     * from {@code MixinRenderManager}, so its bypass point is {@link
     * com.fox.ysmu.client.renderer.VehicleRenderer#render}.
     * </p>
     */
    public static boolean DISABLE_VEHICLE_MODEL = false;
    /**
     * Whether the server withholds a restricted model's assets from players who are not authorized for it - the port
     * of upstream's {@code ServerConfig.RESTRICTED_AUTH} ({@code config/ServerConfig.java:13,56-57}, config key
     * {@code RestrictedAuth}, default {@code false}), consumed by
     * {@code model/session/server/ServerModelSession.canRequest:205-221} through
     * {@code network/dispatch/ServerAssetTransfers:234,299}.
     *
     * <p>
     * Selection always requires a grant for models matching RestrictedModelList and for models in
     * {@code config/ysmu/auth} ({@code api/ModelAuthorization.canSelect}); whether an unauthorized player may
     * still <em>receive</em> that model's bytes is a separate product decision, and the default is "yes", because the
     * normal way to see another player wearing a model is to have its assets (upstream's product decision
     * {@code docs/product-decisions/decisions/model-authorization.md}, "无权 | 关闭（默认）| ... | 按需允许，可用于呈现
     * RemotePlayer"). With it on, an unauthorized player cannot render that model at all and falls back to the
     * intrinsic default (or to vanilla rendering for arrows and vehicles).
     * </p>
     */
    public static volatile boolean RESTRICTED_AUTH = false;
    /**
     * Whether players may switch their own model - the port of upstream's {@code ServerConfig.CAN_SWITCH_MODEL}
     * ({@code config/ServerConfig.java:15,35-36}, config key {@code CanSwitchModel}, default {@code true}).
     *
     * <p>
     * The server refuses a model-selection request
     * ({@code network/forge/SessionProtocolHandler.java:563-565}: a null selection or a disabled switch answers
     * {@code INVALID_REQUEST} instead of reaching {@code session.select}, so the current selection is left alone), and
     * Client key handlers read the connection-scoped copy in {@code ServerSwitchState}, so a remote server's answer
     * cannot overwrite this configuration value. The port's authoritative request check is
     * {@code network/message/SetModelAndTexture.handleEEP}.
     * </p>
     *
     * <p>
     * <b>Why the client has this value at all.</b> Upstream registers this spec as
     * {@code ModConfig.Type.SERVER} ({@code YesSteveModel.java:54}), and Forge ships the server config file to the
     * client on login, which is what makes {@code ServerConfig.CAN_SWITCH_MODEL.get()} answer the <em>server's</em>
     * value in the client session. 1.7.10's {@code Configuration} has no such exchange, so the port carries
     * the one flag a client needs over its own login-time packet
     * ({@code network/message/S2CServerConfig}, sent in answer to {@code HandshakeMessage}). The client stores that
     * value in {@code ServerSwitchState}, scoped to the active connection. This field stays the local server's
     * authoritative setting, including when an integrated server shares the client JVM.
     * </p>
     */
    public static boolean CAN_SWITCH_MODEL = true;

    // ServerConfig.java:48-50. Exact published paths, independent of the authorization rules.
    public static String[] CLIENT_NOT_DISPLAY_MODEL_PATHS = new String[0];
    public static String DEFAULT_MODEL_ID = "default";
    public static String DEFAULT_MODEL_TEXTURE = "default.png";

    // Extra Player Screen Config
    public static boolean DISABLE_PLAYER_RENDER = false;
    public static int PLAYER_POS_X = 10;
    public static int PLAYER_POS_Y = 10;
    public static double PLAYER_SCALE = 40.0;
    public static double PLAYER_YAW_OFFSET = 5.0;

    /**
     * HUD paperdoll follow mode: 0 = vanilla (current), 1 = vanilla smooth, 2 = ysm (body locked, head follows view), 3
     * = ysm smooth (body locked, head references real body yaw, no auto-center, fast-turn immune without lock).
     */
    public static final int HUD_FOLLOW_VANILLA = 0;
    public static final int HUD_FOLLOW_VANILLA_SMOOTH = 1;
    public static final int HUD_FOLLOW_YSM = 2;
    public static final int HUD_FOLLOW_YSM_SMOOTH = 3;
    public static int HUD_FOLLOW_MODE = HUD_FOLLOW_YSM_SMOOTH;

    // GUI Config
    /**
     * 模型选择 GUI 增强:前景/背景贴图与 GUI 动画。
     * <p>
     * 本仓的消费者是 {@code ModelButton} 的三处:关闭时把该 tile 的刷新模式降级为静态
     * (参考 {@code ModelButton.java:264-266})、停掉该 tile 的 hover/focus 预览通道、以及**不画**模型自带的
     * GUI 前景/背景图。
     * <p>
     * 这两张图的链路现在是完整的:模型格式侧解析与同步在
     * ({@code YSMFolderDeserializer:178-179,202-203,240-250}、{@code YSMBinarySerializer:556-557,586-587}、
     * {@code YSMBinaryDeserializer:677-678,701-710},落在 {@code RawYsmModel:237-239} 的 {@code backgroundImages}),
     * {@code RawYsmModelAdapter} 把它们转发进 {@code ModelData#getGuiImages},客户端注册进
     * {@code ClientModelManager} 并画在 tile 上(实心底 → 背景 → 模型预览 → 前景 → 文字/边框/星,顺序照
     * upstream {@code CatalogModelButton:101-106})。参考的贴图页不受这个开关影响(其 {@code TextureButton.java:75}
     * 直接读刷新模式),本仓照做。
     * <p>
     * <b>这个门控是参考分支自己的选择,不是 upstream 的语义。</b>upstream 对这两张图**没有开关**:模型声明了就画
     * (它的 hover/focus 动画是另一条通道,在 {@code CatalogModelButton:99} 单独驱动)。本仓沿用参考的门控,因为
     * 这个开关自己的说明就是"前景/背景贴图与 GUI 动画" —— 一处 port-specific 的取舍,写在这里以免被当成 upstream
     * 行为。
     */
    public static boolean GUI_ENHANCEMENTS = true;
    // ClientConfig.java:38-43,73-78. Resolve the device rating at config load, outside static initialization.
    public static boolean MODEL_SCREEN_EAGER_LOADING = false;
    public static int MODEL_RETENTION_COUNT = 10;
    public static boolean SHOW_LOADING_PROGRESS = true;
    public static LoadingStatePosition LOADING_STATE_POSITION = LoadingStatePosition.TOP_CENTER;

    // LoadingStateScreenConfig.java:15-23 and PositionButton.java:33-43.
    public enum LoadingStatePosition {

        TOP_LEFT,
        TOP_CENTER,
        TOP_RIGHT,
        BOTTOM_LEFT,
        BOTTOM_CENTER,
        BOTTOM_RIGHT;

        public LoadingStatePosition next() {
            return switch (this) {
                case TOP_LEFT -> TOP_CENTER;
                case TOP_CENTER -> TOP_RIGHT;
                case TOP_RIGHT -> BOTTOM_RIGHT;
                case BOTTOM_RIGHT -> BOTTOM_CENTER;
                case BOTTOM_CENTER -> BOTTOM_LEFT;
                case BOTTOM_LEFT -> TOP_LEFT;
            };
        }

        public int x(int screenWidth, int width) {
            return switch (this) {
                case TOP_LEFT, BOTTOM_LEFT -> 10;
                case TOP_CENTER, BOTTOM_CENTER -> (screenWidth - width) / 2;
                case TOP_RIGHT, BOTTOM_RIGHT -> screenWidth - 10 - width;
            };
        }

        public int y(int screenHeight) {
            return switch (this) {
                case TOP_LEFT, TOP_CENTER, TOP_RIGHT -> 10;
                case BOTTOM_LEFT, BOTTOM_RIGHT -> screenHeight - 30;
                case BOTTOM_CENTER -> screenHeight - 85;
            };
        }
    }

    /**
     * Preview grid FBO refresh mode. -1 = auto (whole-page shared budget, see
     * {@link com.fox.ysmu.client.renderer.PreviewRefreshPolicy}); 0 = static (only on interaction);
     * 1-4 = refresh every N frames. default: -1
     * <p>
     * Consumed by {@code ModelButton} / {@code TextureButton}, which bake their tile into a
     * {@code FboCache} and blit it on the frames in between. {@code GUI_ENHANCEMENTS=false} forces the
     * model-selection tiles to 0 (static).
     */
    public static int GUI_MODEL_PREVIEW_REFRESH = -1;
    /**
     * HUD selfie model FBO cache. When true (default), renders to an off-screen
     * framebuffer at an adaptive rate and blits the cached texture between refreshes.
     * Set to false to force every-frame rendering (no performance gain).
     */
    public static boolean GUI_HUD_PREVIEW_CACHE = true;

    // OpenYSM model sync config (port-specific: the port's own sync channel switch)
    /**
     * The dedicated or integrated server chooses which channel offers each model. When disabled, every model
     * uses the legacy MD5/AES channel. A client connecting to another server chooses AUTO or LOCAL through
     * {@link #SESSION_MODE} (upstream ClientConfig.java:89-92).
     *
     * <p>
     * The reference branch spells the same decision {@code ENABLE_SYNC_PROTOCOL} ("EnableSyncProtocol" in the
     * {@code ysm_sync} section, its {@code Config.java:133}, 6 consumers). That field was carried into this port's
     * {@code Config} too, but nothing here ever read it - the port has two channels and this is the switch for the
     * OpenYSM one - so a user could set a switch that did nothing. It was deleted rather than wired: two names for
     * one decision is the defect {@code AGENTS.md} calls out, and "wire the legacy field" would have given the
     * second name its own meaning, which is how a rename lands in only one half and the other half stays silent.
     * An old {@code ysm_sync.cfg} keeps its orphan {@code EnableSyncProtocol} line; the loader ignores unknown keys.
     */
    public static boolean ENABLE_OPEN_YSM_SYNC_PROTOCOL = true;

    // Model upload config (phase55: the /ysm upload command is port-specific, upstream has no command-line upload)
    /**
     * Largest {@code .ysm} file {@code /ysm upload} accepts, in MiB (1-512, default 64).
     * <p>
     * A client checks its local file against this value before sending (so an oversized file is refused without
     * using bandwidth), and the server checks the declared upload length against it again before allocating the
     * receive buffer - the client-side value is never trusted. The model validator's decompression budget is derived
     * from this number, so raising it also raises the memory a single upload may consume while it is validated.
     * </p>
     */
    public static int MAX_MODEL_UPLOAD_MB = 64;

    // Local asset config
    /** Path to a high-version Minecraft game directory (e.g. C:/Users/x/AppData/Roaming/.minecraft) */
    public static String HIGH_VERSION_GAME_PATH = "";
    /** Asset version to use (e.g. "32"). Should match the game directory's assets/indexes/ */
    public static String HIGH_VERSION_ASSET_VERSION = "32";
    /**
     * Version directory name under {@code <gamePath>/versions/} whose client jar holds
     * textures/particles (e.g. "26.2"). Newer Minecraft versions keep textures inside the
     * version jar instead of assets/objects; leave empty if not needed (older versions).
     */
    public static String HIGH_VERSION_JAR_VERSION = "26.2";

    // Debug Config
    public static boolean DEBUG_CONTROLLER = false;
    public static boolean DEBUG_WHEEL = false;
    /**
     * The debug switches the model and animation paths gate their diagnostics on. All off by default, and every
     * site that uses one also rate-limits or deduplicates its output: without that, a single stuck projectile
     * prints a line per frame and the log becomes unreadable at exactly the moment it is needed.
     * <ul>
     * <li>{@link #DEBUG_MODEL_LOAD} - which model files were read and which sub-models they declared;</li>
     * <li>{@link #DEBUG_MODEL_RENDER} - geometry/texture lookup results on the render path;</li>
     * <li>{@link #DEBUG_ANIMATION} - which animations a frame selected and which timeline instructions ran;</li>
     * <li>{@link #DEBUG_CONTROLLER} - controller state-machine transitions and expression results.</li>
     * </ul>
     */
    public static boolean DEBUG_MODEL_LOAD = false;
    /**
     * 子开关：细分 DEBUG_MODEL_LOAD 的日志域，避免大型模型库初始化时刷爆日志。
     * 每个子开关只有在 DEBUG_MODEL_LOAD 为 true 时才生效。
     */
    public static boolean DEBUG_MODEL_SCAN = false;
    public static boolean DEBUG_MODEL_SYNC = false;
    public static boolean DEBUG_MODEL_PARSE = false;
    /**
     * 二进制 .ysm 解析细节（偏移地址/HEXDUMP/逐动画逐骨骼日志），默认关，避免刷屏。
     * 仅在 DEBUG_MODEL_LOAD 为 true 时生效，独立于 DEBUG_MODEL_PARSE。
     */
    public static boolean DEBUG_MODEL_BINARY = false;
    public static boolean DEBUG_MODEL_RENDER = false;
    public static boolean DEBUG_ANIMATION = false;
    /**
     * Per-frame diagnostics for model sound effects: which model registered which sound, which controller fired
     * which keyframe, and which source name a sound became. Off by default - the lines are per-keyframe.
     */
    public static boolean DEBUG_SOUND = false;
    public static boolean DEBUG_PARTICLE = false;
    /**
     * 调试/测试用：粒子生成时从 Y 偏移额外减去的值（格）。默认 0。
     * 用于临时校正模型粒子高度偏差（有的模型粒子偏高约 2 格）。
     */
    public static double PARTICLE_Y_ADJUST = 0.0;
    /** 调试/测试用：粒子 xyz 偏移全部置 0（直接生成在实体位置）。 */
    public static boolean PARTICLE_ZERO_OFFSET = false;
    // `DEBUG_MERGED_ANIMATIONS` (the reference branch's "Show __ysm_merged__ animations in the preview GUI for
    // debugging") was deleted with the mechanism it debugs: the reference *flattens* an overlay controller's
    // contributor animations into one synthesised `Animation` cached under `"__ysm_merged__" + primaryName`
    // (`OpenYsmPlayerControllerRuntime.java:846-864`), and that synthesised entry then shows up in the preview
    // screen's animation-name list (`client/gui/PlayerTextureScreen.java:122,169`), which is why it needs a filter.
    // This port has no such copy - `grep` for `merged`/`contributor`/`excludeRoot` over
    // `client/animation/controller/OpenYsmPlayerControllerRuntime.java` is 0 - because each contributor is handed to
    // its own controller instead of being flattened into one. So there is no name to filter, and a switch that
    // filters nothing is the dead-switch defect, not a feature. `grep` for `__ysm_merged__` over this tree is now 0.
    /**
     * Master switch for the Molang debug overlay: the full-screen {@code v.*}/{@code query.*}/{@code ctrl.*} table
     * (Ctrl+P, or {@code S2CSetDebugOverlay}), the {@code PacketQueryMolangVar} / {@code PacketEvalMolang} /
     * {@code PacketResetMolang} consumers, and the engine's per-frame variable snapshot. <b>Off by default</b>, even
     * though the reference branch has no such switch and always captures: with it off no snapshot is taken, no
     * overlay renders, and the four debug packets' client-side handlers do nothing (see
     * {@code MolangDebugCaptureTest}).
     * <p>
     * <b>It gates the debug cluster only.</b> The client command {@code /ysmclient} is registered for every player
     * regardless of this switch, and nothing else outside the debug overlay reads it.
     * <p>
     * It is a <b>client opt-out, not a wire switch</b>: the server-side senders ({@code /ysm debug query|eval|overlay}
     * and {@code /ysm reset}, {@code command/YsmCommand}) do <em>not</em> read it - neither do the reference's - so a
     * switched-off client receives the packets and quietly ignores them.
     * <p>
     * <b>Divergence from the reference branch.</b> Its {@code MolangPhysicsRuntime.end()}
     * ({@code tmp/YesSteveModel-Unofficial-perf-previewUI/.../client/animation/molang/MolangPhysicsRuntime.java:244-250})
     * copies the whole {@code v.*} scope into a new {@code HashMap} on every model pass - a per-frame allocation on
     * the render hot path, paid in normal play, purely so that this debug overlay and {@code /ysm query} can read the
     * values afterwards. The port instead captures only while something needs it: the overlay is open, or a
     * query/reset has asked for a capture ({@code MolangDebugSnapshot.refreshCaptureDemand}). The feature is off by
     * default, so a default install pays neither the copy nor the overlay.
     */
    public static boolean DEBUG_MOLANG_OVERLAY = false;

    // Chat message config
    /** 进世界时显示欢迎/提示消息。 */
    public static boolean SHOW_WELCOME_MESSAGE = true;
    /**
     * 在 chat 中显示服务端/客户端模型加载时间与模型加载数量。
     * 默认关：正常时不显示；仅当有模型加载失败时才显示加载数量。
     */
    public static boolean SHOW_MODEL_LOAD_CHAT = false;

    // External wearable rendering (AdventureBackpack2 backpacks/copter/jetpack etc.)
    public static boolean RENDER_WEARABLE = true;
    public static double WEARABLE_RENDER_SCALE = 0.8;

    // Texture VRAM config
    /**
     * Target texture dimension (px) uploaded to VRAM; 0 = disabled (full resolution).
     * Textures larger than the target are uniformly downscaled by a power of two
     * so the result lands in [target, 2*target) — e.g. target 1024 keeps 2048->1024,
     * and anything under 2048 passes through. Bound VRAM on large model libraries;
     * GeckoLib samples with normalized UVs, so an aspect-preserving resize never
     * shifts the mapped content. Default 0 (off): downscaling still has visual
     * artifacts on some models, so it is opt-in until a better
     * downscale strategy lands.
     */
    public static int TEXTURE_TARGET_SIZE = 0;

    /**
     * GPU VRAM budget for YSM model textures in MB; 0 = disabled.
     * When the total VRAM footprint of uploaded YSM textures exceeds this budget,
     * least-recently-used models' GPU textures are freed (raw bytes stay in RAM, so
     * re-upload is a cheap GPU upload — never a white model). Bounds the VRAM peak
     * on large model libraries instead of per-texture downscaling, which still has
     * visual artifacts. Roughly 24-36 typical models fit in
     * 128-256 MB; raise it if on-screen demand regularly exceeds the budget.
     */
    public static int TEXTURE_VRAM_BUDGET_MB = 256;

    // `TEXTURE_RELEASE_BYTES_ON_IDLE` (the reference branch's heap half of its 30 s idle texture policy) is
    // deliberately **not** carried, and this note replaces the field so the promise is not left standing while
    // nothing implements it. Two reasons, both checked:
    //
    // 1. The trigger does not exist here. The reference drives it from the last line of its `AssetManager.tick()`
    // (reference `client/asset/AssetManager.java:93` -> its `ClientModelManager.unloadIdleTextures`, reference
    // `:1845-1896`); this port's `client/asset/AssetManager` deliberately omits that line (`.agent/phase32`
    // member 3, `.agent/phase40` member 4) and the whole subsystem is off by default
    // (`ENABLE_IDLE_ASSET_EVICTION = false`). Adding a 30 s idle clock inside `client/texture` would be a
    // *second* eviction policy that neither upstream nor the reference has.
    // 2. The restore half does not exist either. Releasing the heap bytes without it is a white model, and the
    // reference's restore seam is `ensureTexturesLoaded` -> `restoreTextureData` (reference `:1671-1695`,
    // `:1706-1741`) plus `YSM_TEXTURE_OBJECTS` and `MODELS` - `grep` for all three over this tree is 0.
    //
    // What *is* ported is the GPU half of the same reference feature, `TEXTURE_VRAM_BUDGET_MB` above: freeing a
    // model's GPU copy while its registration, platform map entry and heap bytes stay put needs no restore seam
    // because the next bind re-uploads from the bytes already in memory.
    //
    // A future port of the heap half needs `client/ClientModelManager` (the restore seam) and the `AssetManager`
    // trigger line, and it must come with a default-off switch until it is validated in a client - the heap growth
    // it removes is real, but so is the white-model failure mode if the restore path is wrong.

    /**
     * GUI 关闭后的保护宽限期（秒）。在此期间，所有模型资源（几何/动画/纹理）
     * 不会被空闲超时回收。默认 120 秒（2 分钟），覆盖最常见的「关闭预览再打开」场景。
     * 设为 0 则禁用宽限期（恢复旧行为）。
     */
    public static int GUI_POST_CLOSE_GRACE_SECONDS = 120;

    /**
     * 是否启用「空闲资源回收 → 后台重加载」子系统（{@code client/asset/}）。
     *
     * <p>
     * <b>默认 false，与参考分支不同</b>：参考分支根本没有这个开关，它无条件运行
     * （参考 {@code AssetManager.java:73-94} 的 {@code tick()} 直接回收，没有前置判断）。
     * 本移植分支把它默认关闭，因为这条路径在本仓**从未运行过**，而且它依赖的状态本仓与参考
     * 分支并不一致 —— 一次错误的空闲判定会把正在显示的几何从 GeckoLibCache 里移走。
     * 开启它是一次需要真机对比参考分支的刻意实验，不是默认行为；见
     * {@code .agent/phase32-asset-eviction-subsystem.md}。
     *
     * <p>
     * 关闭时 {@link com.fox.ysmu.client.asset.AssetManager} 不登记任何条目、不回收、
     * 不清空，也因此不会调用引擎的释放钩子（{@code AnimatedGeoModel#onModelReleased} /
     * {@code AnimationProcessor#forgetModel}）。调用点统一判
     * {@link com.fox.ysmu.client.asset.AssetManager#isEnabled()}。
     */
    public static boolean ENABLE_IDLE_ASSET_EVICTION = false;

    /**
     * 是否允许客户端复用磁盘上的内容寻址几何烘焙缓存（{@code client/model/BakedGeometryCache}）。
     * <p>
     * <b>默认关闭</b>，因为本移植实测它是负收益：OpenYSM 通道不再"结构→JSON→结构"之后（见
     * {@code RawYsmModelAdapter.toLegacyModelData(..., structured)}），一个 sub-model 的烘焙只要 0–7 ms，
     * 而从磁盘读回同一份几何要 1–52 ms，另加 0–20 ms 的输入摘要——引擎对象图的 Java 序列化往返比它替代掉的
     * {@code GeoBuilder} 一遍还慢。机制保留是因为它是内容寻址的、正确的，并且当烘焙重新变贵时（例如后续的
     * 动画产物缓存，或更大的几何路径）可能再次划算；打开后缓存写入/命中日志可在 {@code latest.log} 里看到
     * {@code YSM bake cache hit}。
     */
    public static boolean ENABLE_BAKED_GEOMETRY_CACHE = false;

    /**
     * 是否允许客户端复用磁盘上的内容寻址**动画**缓存（{@code client/model/BakedAnimationCache}）。
     * <p>
     * <b>默认关闭</b>，与几何缓存同因：实测（三个真实模型包）把整份动画集写成缓存再读回要 30–79 ms，
     * 而从结构直接构建只要 6–57 ms——引擎 AST 的 Java 反序列化比重新解析表达式更慢。机制保留以便
     * 将来烘焙重新变贵时可直接启用；打开后日志出现 {@code YSM animation cache hit}。
     */
    public static boolean ENABLE_BAKED_ANIMATION_CACHE = false;

    /**
     * 是否启用随 jar 分发的 Rust 原生加速层（{@code rust/ysmu_native}，经 JNI 载入，见
     * {@code com.fox.ysmu.nativebridge.NativeLoader}）。
     * <p>
     * 覆盖四个模块：标准 zstd 帧编解码、PNG 解码/编码、几何 JSON 解析 + 烘焙、逐帧顶点发射。
     * <b>默认开启</b>，因为每个模块都是"原生不可用/拒绝该输入就退回原 Java 实现"的逐调用回退，
     * 关闭只影响速度不影响行为。产物缺失（非 Windows 平台、构建机没装 cargo、只分发无 native 的包）、
     * 提取/加载失败、ABI 版本不一致、或某模块调用抛异常时，该模块在本会话内自动禁用并只留一条日志，
     * 所以关闭这个开关等价于"本机没有可用 native"。
     * <p>
     * 该开关只影响 {@code com.fox.ysmu.nativebridge} 的四个 facade；模型内容、协议与渲染语义都由
     * Java 侧决定（原生层只做 CPU 计算，不碰 GL，也不改协议）。
     */
    public static boolean ENABLE_RUST_NATIVE = true;
    public static boolean PHYSICS_ENABLED = true;
    public static double PHYSICS_MAX_DISTANCE = 32;
    public static double PHYSICS_REDUCED_RATE_DISTANCE = 16;
    public static int PHYSICS_MAX_ACTIVE_PLAYERS = 16;
    public static int PHYSICS_OFFSCREEN_GRACE_TICKS = 30;

    // Model sync config
    /**
     * 动画控制脚本（{@code @player_ctrl_<槽位>.molang}）是否每帧真正执行。
     * <p>
     * 关闭时只有解析期静态提取的状态→动画映射生效（旧行为）；开启后每帧求值脚本，
     * 于是 {@code set_animation} 的动画名可以是算出来的、{@code ctrl.state_bypass}
     * 会精确地交回内置逻辑。脚本报错或返回 bypass 时仍然回落到内置逻辑，所以开启
     * 本身不会让"本来能动的模型"不动。用于 A/B 对比模型表现。
     */
    public static boolean MOLANG_CONTROL_SCRIPTS = true;
    /** 每个并行族预留的控制器数。按当前模型增减超出预留的部分，0 仍表示禁用具名并行槽位。 */
    public static int NAMED_PARALLEL_EXTRA_SLOTS = ControllerUtils.DEFAULT_NAMED_PARALLEL_EXTRA_SLOTS;
    /** 八个动作族共享的预留控制器数。按当前模型增减超出预留的部分，0 仍表示禁用后缀槽。 */
    public static int SLOT_EXTRA_CONTROLLERS = ControllerUtils.DEFAULT_SLOT_EXTRA_CONTROLLERS;
    /** Maximum requested worker count for local model catalog scanning; CPU and heap limits still apply. */
    public static int MODEL_SCAN_WORKERS = 6;
    public static int THREAD_COUNT = 4;
    /** Runtime byte rate. New server_scheduler configurations express the limit in decimal Mbps. */
    public static int BANDWIDTH_LIMIT = 5 * 125_000;
    public static int DISPATCH_SOFT_LIMIT = 24;
    public static int DISPATCH_HARD_LIMIT = 48;
    public static int PLAYER_SYNC_TIMEOUT = 60;
    public static boolean LOW_BANDWIDTH_USAGE = false;
    public static boolean ACCEPT_SOUND_FX = true;
    /** 玩家手动 /ysm sync 重新同步的冷却秒数：-1 = 完全拒绝，0 = 不限。 */
    public static int RESYNC_COOLDOWN_SECONDS = 600;

    // Offhand item render hiding
    /** 隐藏副手物品渲染的总开关（第二页 GUI 开关，默认开启）。 */
    public static boolean HIDE_OFFHAND_DEFOLIAGE_AXE = true;
    /**
     * 在副手中时完全不渲染的物品（格式 modid:itemname，精确匹配不区分大小写）。
     * 影响第一人称手持渲染、第三人称模型手持物品层与 HUD 自拍模型。
     * 默认隐藏 Extra Utilities 的除叶子斧（defoliage axe）。
     */
    public static String[] HIDDEN_OFFHAND_ITEMS = new String[] { "ExtraUtilities:defoliageAxe" };

    // Animation config
    // `ANIMATION_TRANSITION_TICKS` (the reference branch's global "GeckoLib animation transition length in ticks",
    // its `Config.java:180`, used at its `AnimationManager.java:673` and as the constructor argument of every
    // controller in its `CustomPlayerEntity.java:75-118`) is deliberately **not** carried. This port passes
    // upstream's per-controller lengths instead, and that choice is documented at
    // `client/entity/CustomPlayerEntity.java:47-58` with the upstream source of each value
    // (`client/controller/collections/PlayerControllerCollection.java:31-71`: the parallel axes, the pre/post slots
    // and the armor slots are 0, `main`/`hold`/`use` are 0.1, `swing`/`cap`/the preview channels are 0). Wiring the
    // reference's single global value in would overwrite all of them with 4 ticks (0.2 s) - and the length is not
    // cosmetic: the engine pins a controller's clock at 0 while `AnimationState.Transitioning` until
    // `tick >= transitionLengthTicks`, so 0.2 s on a 0-length one-shot blends into its first frame and cuts the tail
    // off. A model's own `blend_transition` still overrides per state (`OpenYsmPlayerControllerRuntime`). The dead
    // switch was deleted rather than left declared-but-inert; see `tmp/dead-switches-audit.md`.

    /**
     * 移动动画防滑步（stride matching）总开关（默认关闭）：
     * 按真实水平速度缩放 walk/run/sneak 等移动类动画的播放倍速，
     * 使步态周期与位移匹配，减少脚在地面滑动的观感。
     * 默认关闭：该功能假设每个动画循环恰好是两步（一个完整步幅），
     * 但不少模型设计成 1 步或 3/4 步，强行匹配反而更怪，按需开启。
     */
    public static boolean ANIMATION_SPEED_MATCH = false;
    /**
     * 防滑步基础倍率：整体缩放防滑步播放倍速（1.0 = 各步态规范步幅）。
     * 唯一的外部调节旋钮——所有模型动画整体偏快/偏慢时在此微调；
     * 各步态的规范步幅是内部常量（walk/run 4.317、sneak 1.295、swim 1.727），
     * 最终的可视化逐模型校准页（方案 C）会覆盖此值。
     */
    public static double ANIMATION_SPEED_MATCH_BASE = 1.0;
    /**
     * 防滑步倍速平滑响应系数（配置允许 0.05~1.0，默认 0.5；每 tick 向目标倍速逼近的比例）。
     * 越小越平滑但反应越慢；越大反应越快但急起急停可能可见。
     */
    public static double ANIMATION_SPEED_MATCH_RESPONSE = 0.5;

    /**
     * 在 Mod preInit 阶段调用，用于初始化配置文件并进行首次加载。
     *
     * @param configFile a suggested configuration file from the FMLPreInitializationEvent.
     */
    public static synchronized void init(File file) {
        if (configFile != null) return;
        configFile = file;
        if (reloadModelAccess() != null) sync(true);
    }

    /**
     * 9f11443 config/ServerConfigSpec.java:47-71 and model/service/ServerModelService.java:121-135.
     * Forge 1.7 has no server config watcher. A model reload reads a fresh candidate on the scan worker.
     * Keep the last accepted rules on failure, or publish only builtins until the first valid configuration.
     */
    @Nullable
    public static synchronized ModelAccess reloadModelAccess() {
        if (configFile == null) return new ModelAccess(RestrictedModelPolicy.parse(List.of()), RESTRICTED_AUTH);
        if (configuration != null && configuration.isChild) return acceptedAccess;
        try {
            var candidate = new ModelPolicyConfiguration(configFile);
            var access = candidate.validateAccess();
            configuration = candidate;
            loadDispatchSettings();
            acceptedAccess = access;
        } catch (IOException | RuntimeException invalid) {
            configuration = null;
            ysmu.LOG.error(
                "Rejected YSM model configuration. {}",
                acceptedAccess == null ? "Only built-in models will be published." : "Previous policy remains active.",
                invalid);
        }
        return acceptedAccess;
    }

    /**
     * ServerConfig.java:55-67, ServerModelService.java:733-737. The old 1.7 key is in bytes/second.
     * Keep reading its original units until the owner sets an explicit server_scheduler value.
     * Reload publishes the pair together, under the same lock used by the dispatcher snapshot.
     */
    private static void loadDispatchSettings() {
        String group = "server_scheduler";
        int soft = syncInt(
            "DispatchSoftLimit",
            group,
            24,
            "Per-player queue size that enables one-fragment round-robin visits",
            1,
            255,
            true);
        int hard = syncInt(
            "DispatchHardLimit",
            group,
            48,
            "Atomic per-player logical-packet admission cap, greater than DispatchSoftLimit",
            2,
            256,
            true);
        boolean legacy = configuration.hasKey("ysm_sync", "BandwidthLimit")
            && !configuration.hasKey(group, "BandwidthLimit");
        int rate = legacy
            ? syncInt(
                "BandwidthLimit",
                "ysm_sync",
                0,
                "Legacy byte/s limit. Use server_scheduler.BandwidthLimit for Mbps",
                0,
                Integer.MAX_VALUE,
                true)
            : syncInt(
                "BandwidthLimit",
                group,
                5,
                "Global model distribution limit in Mbps. 0 means unlimited",
                0,
                999,
                true) * 125_000;
        if (soft >= hard || (rate > 0 && rate < 32 * 1024)) {
            ysmu.LOG.warn(
                "Rejected YSM dispatch settings (soft={}, hard={}, byte/s={}), keeping previous limits",
                soft,
                hard,
                rate);
            return;
        }
        DISPATCH_SOFT_LIMIT = soft;
        DISPATCH_HARD_LIMIT = hard;
        BANDWIDTH_LIMIT = rate;
    }

    /**
     * 在需要保存配置时（如关闭GUI）调用。
     */
    public static synchronized void save() {
        // A GUI save must not overwrite an invalid server policy while its owner is repairing the file.
        if (configuration != null) sync(false);
    }

    /**
     * 根据参数决定加载或保存。
     *
     * @param load 如果为 true，则从配置文件加载到静态变量；如果为 false，则从静态变量保存到配置文件。
     */
    private static void sync(boolean load) {
        // General config values
        DISCLAIMER_SHOW = syncBoolean(
            "DisclaimerShow",
            Configuration.CATEGORY_GENERAL,
            DISCLAIMER_SHOW,
            "Whether to display disclaimer GUI",
            load);
        PRINT_ANIMATION_ROULETTE_MSG = syncBoolean(
            "PrintAnimationRouletteMsg",
            Configuration.CATEGORY_GENERAL,
            PRINT_ANIMATION_ROULETTE_MSG,
            "Whether to print animation roulette play message",
            load);
        // Upstream ClientConfig.SOUND_VOLUME (config/ClientConfig.java:16,61); applied in client/audio.
        SOUND_VOLUME = syncDouble(
            "SoundVolume",
            "gui",
            SOUND_VOLUME,
            "Volume of the models' animation sounds in percent (0-100, 100 = full). Applied on top of the vanilla PLAYERS sound category, like upstream's ClientConfig.SoundVolume.",
            0.0,
            100.0,
            load);
        DISABLE_SELF_MODEL = syncBoolean(
            "DisableSelfModel",
            Configuration.CATEGORY_GENERAL,
            DISABLE_SELF_MODEL,
            "Prevents rendering of self player's model",
            load);
        DISABLE_OTHER_MODEL = syncBoolean(
            "DisableOtherModel",
            Configuration.CATEGORY_GENERAL,
            DISABLE_OTHER_MODEL,
            "Prevents rendering of other player's model",
            load);
        DISABLE_SELF_HANDS = syncBoolean(
            "DisableSelfHands",
            Configuration.CATEGORY_GENERAL,
            DISABLE_SELF_HANDS,
            "Prevents rendering of self player's hand",
            load);
        // Upstream's two sub-entity switches, same names and same default (ClientConfig.java:48-52); see the field
        // declarations for the bypass points they are read at.
        DISABLE_PROJECTILE_MODEL = syncBoolean(
            "DisableProjectileModel",
            Configuration.CATEGORY_GENERAL,
            DISABLE_PROJECTILE_MODEL,
            "Prevents rendering of projectile model",
            load);
        DISABLE_VEHICLE_MODEL = syncBoolean(
            "DisableVehicleModel",
            Configuration.CATEGORY_GENERAL,
            DISABLE_VEHICLE_MODEL,
            "Prevents rendering of vehicle model",
            load);
        // Model authorization: the restricted set is named by the config/ysmu/auth scan root, not by a switch (see
        // api/ModelAuthorization). RestrictedAuth is upstream's asset gate and defaults to off.
        RESTRICTED_AUTH = syncBoolean(
            "RestrictedAuth",
            "ysm_sync",
            RESTRICTED_AUTH,
            "Withhold restricted models' assets from players without a grant. Off by default. Selection of a restricted model always needs a grant.",
            load);
        // Upstream ServerConfig.CanSwitchModel (config/ServerConfig.java:35-36), same name and same default. The
        // server sends its value at login (S2CServerConfig), while client policy remains connection-scoped.
        CAN_SWITCH_MODEL = syncBoolean(
            "CanSwitchModel",
            "ysm_sync",
            CAN_SWITCH_MODEL,
            "Whether players are allowed to switch their own model. Off means the server refuses every model-selection request and the client's model-screen key opens the settings screen instead (upstream's ServerConfig.CanSwitchModel, default true).",
            load);
        CLIENT_NOT_DISPLAY_MODEL_PATHS = syncStringList(
            "ClientNotDisplayModelPaths",
            "ysm_sync",
            CLIENT_NOT_DISPLAY_MODEL_PATHS,
            "Full model paths to hide in the model picker. Copy a path with Ctrl + right-click, e.g. wine_fox/01_taisho_maid. This does not restrict access.",
            load);
        String sessionMode = syncString(
            "SessionMode",
            "network",
            SESSION_MODE.name(),
            "AUTO uses the server model session when available; LOCAL keeps model appearance and preferences on this client.",
            load);
        try {
            SESSION_MODE = SessionMode.valueOf(sessionMode.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            SESSION_MODE = SessionMode.AUTO;
        }
        DEFAULT_MODEL_ID = syncString(
            "DefaultModelId",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_MODEL_ID,
            "The default model ID when a player first enters the game",
            load);
        DEFAULT_MODEL_TEXTURE = syncString(
            "DefaultModelTexture",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_MODEL_TEXTURE,
            "The default model texture when a player first enters the game",
            load);

        // Extra player render config values
        DISABLE_PLAYER_RENDER = syncBoolean(
            "DisablePlayerRender",
            "extra_player_render",
            DISABLE_PLAYER_RENDER,
            "Whether to display player",
            load);
        PLAYER_POS_X = syncInt(
            "PlayerPosX",
            "extra_player_render",
            PLAYER_POS_X,
            "Player position x in screen",
            0,
            Integer.MAX_VALUE,
            load);
        PLAYER_POS_Y = syncInt(
            "PlayerPosY",
            "extra_player_render",
            PLAYER_POS_Y,
            "Player position y in screen",
            0,
            Integer.MAX_VALUE,
            load);
        PLAYER_SCALE = syncDouble(
            "PlayerScale",
            "extra_player_render",
            PLAYER_SCALE,
            "Player scale in screen",
            8.0,
            360.0,
            load);
        PLAYER_YAW_OFFSET = syncDouble(
            "PlayerYawOffset",
            "extra_player_render",
            PLAYER_YAW_OFFSET,
            "Player yaw offset in screen",
            load);
        HUD_FOLLOW_MODE = syncInt(
            "HudFollowMode",
            "extra_player_render",
            HUD_FOLLOW_MODE,
            "HUD paperdoll follow mode: 0 = vanilla, 1 = vanilla smooth (smoothed offset, no abrupt snap), 2 = ysm (body locked, head follows view), 3 = ysm smooth (body locked, head references real body yaw, no auto-center, fast-turn immune without lock, default)",
            HUD_FOLLOW_VANILLA,
            HUD_FOLLOW_YSM_SMOOTH,
            load);

        boolean highEnd = load
            && (!configuration.hasKey("gui", "ModelScreenEagerLoading")
                || !configuration.hasKey(Configuration.CATEGORY_GENERAL, "ModelRetentionCount"))
            && DeviceQuality.highEnd();
        MODEL_RETENTION_COUNT = syncInt(
            "ModelRetentionCount",
            Configuration.CATEGORY_GENERAL,
            load ? (highEnd ? 30 : 10) : MODEL_RETENTION_COUNT,
            "Maximum number of unused model render targets retained in memory. Zero disables retention.",
            0,
            Integer.MAX_VALUE,
            load);

        // GUI config values
        MODEL_SCREEN_EAGER_LOADING = syncBoolean(
            "ModelScreenEagerLoading",
            "gui",
            load ? highEnd : MODEL_SCREEN_EAGER_LOADING,
            "Automatically prepare locally available models for the model selection screen.",
            load);
        GUI_ENHANCEMENTS = syncBoolean(
            "GuiEnhancements",
            "gui",
            GUI_ENHANCEMENTS,
            "Enable model selection GUI enhancements (foreground/background textures and GUI animations)",
            load);
        SHOW_MODEL_ID_FIRST = syncBoolean(
            "ShowModelIdFirst",
            "gui",
            SHOW_MODEL_ID_FIRST,
            "Whether to display model ID first in the model selection screen, instead of the model name filled in by the model author.",
            load);
        SHOW_LOADING_PROGRESS = syncBoolean(
            "ShowLoadingProgress",
            "gui",
            SHOW_LOADING_PROGRESS,
            "Show model sync progress bar overlay",
            load);
        String loadingPosition = syncString(
            "LoadingStatePosition",
            "gui",
            LOADING_STATE_POSITION.name(),
            "TOP_LEFT, TOP_CENTER, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_CENTER or BOTTOM_RIGHT",
            load);
        try {
            LOADING_STATE_POSITION = LoadingStatePosition.valueOf(loadingPosition.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            LOADING_STATE_POSITION = LoadingStatePosition.TOP_CENTER;
        }
        GUI_MODEL_PREVIEW_REFRESH = syncInt(
            "GuiModelPreviewRefresh",
            "gui",
            GUI_MODEL_PREVIEW_REFRESH,
            "Preview grid FBO refresh. -1 = auto (whole-page shared budget), 0 = static (only on interaction), 1-4 = refresh every N frames. Higher = smoother animation but more GPU load.",
            -1,
            4,
            load);
        GUI_HUD_PREVIEW_CACHE = syncBoolean(
            "GuiHudPreviewCache",
            "gui",
            GUI_HUD_PREVIEW_CACHE,
            "HUD selfie model FBO cache. Disable for every-frame rendering (no performance gain).",
            load);

        // OpenYSM model sync config values (port-specific: the port's own sync channel switch)
        ENABLE_OPEN_YSM_SYNC_PROTOCOL = syncBoolean(
            "EnableOpenYsmSyncProtocol",
            "openysm_sync",
            ENABLE_OPEN_YSM_SYNC_PROTOCOL,
            "Server setting (including single-player). Use OpenYSM for supported models. Off sends all models "
                + "through legacy sync. When joining another server, use SessionMode to choose AUTO or LOCAL.",
            load);
        MAX_MODEL_UPLOAD_MB = syncInt(
            "MaxModelUploadMb",
            "openysm_sync",
            MAX_MODEL_UPLOAD_MB,
            "Largest .ysm file /ysm upload accepts, in MiB (1-512). The client checks its local file against this value and the server re-checks the declared upload length before allocating the receive buffer; the validator's decompression budget is derived from it.",
            1,
            512,
            load);

        // Local asset config values
        HIGH_VERSION_GAME_PATH = syncString(
            "HighVersionGamePath",
            "local_assets",
            HIGH_VERSION_GAME_PATH,
            "Path to a high-version Minecraft game directory (e.g. C:/Users/x/AppData/Roaming/.minecraft). YSMU reads sounds.json and OGG files from here to play high-version sounds that Et-Futurum doesn't cover.",
            load);
        HIGH_VERSION_ASSET_VERSION = syncString(
            "HighVersionAssetVersion",
            "local_assets",
            HIGH_VERSION_ASSET_VERSION,
            "Asset version to use (e.g. '32'). Must match the version subfolder under assets/indexes/ in the game directory.",
            load);
        HIGH_VERSION_JAR_VERSION = syncString(
            "HighVersionJarVersion",
            "local_assets",
            HIGH_VERSION_JAR_VERSION,
            "Version directory under <gamePath>/versions/ whose client jar holds textures/particles (e.g. '26.2'). Newer Minecraft versions keep textures inside the version jar; leave empty if not needed.",
            load);

        // Debug config values
        DEBUG_CONTROLLER = syncBoolean(
            "DebugController",
            "debug",
            DEBUG_CONTROLLER,
            "Enable controller transition/roaming debug logging ([YSMU-CTRL])",
            load);
        DEBUG_WHEEL = syncBoolean(
            "DebugWheel",
            "debug",
            DEBUG_WHEEL,
            "Enable wheel GUI debug logging ([YSMU-WHEEL], [YSMU-ROAM])",
            load);
        DEBUG_MODEL_LOAD = syncBoolean(
            "DebugModelLoad",
            "debug",
            DEBUG_MODEL_LOAD,
            "Enable model loading/debug logging ([YSMU-MODEL]). Master switch; sub-areas are gated by DebugModelScan/Sync/Parse/Render",
            load);
        DEBUG_MODEL_SCAN = syncBoolean(
            "DebugModelScan",
            "debug",
            DEBUG_MODEL_SCAN,
            "Server-side model discovery/cache build logging (needs DebugModelLoad)",
            load);
        DEBUG_MODEL_SYNC = syncBoolean(
            "DebugModelSync",
            "debug",
            DEBUG_MODEL_SYNC,
            "Client model sync protocol logging (needs DebugModelLoad)",
            load);
        DEBUG_MODEL_PARSE = syncBoolean(
            "DebugModelParse",
            "debug",
            DEBUG_MODEL_PARSE,
            "Model JSON parse & registration logging (needs DebugModelLoad)",
            load);
        DEBUG_MODEL_BINARY = syncBoolean(
            "DebugModelBinary",
            "debug",
            DEBUG_MODEL_BINARY,
            "Binary .ysm parse detail logging: offsets/HEXDUMP/per-anim/per-bone (needs DebugModelLoad). Default off to avoid log spam on large libraries.",
            load);
        DEBUG_MODEL_RENDER = syncBoolean(
            "DebugModelRender",
            "debug",
            DEBUG_MODEL_RENDER,
            "Model render/arrow/bone-dump logging + geometry/animTick statistics ([YSMU-GEO-PROBE]; needs DebugModelLoad)",
            load);
        DEBUG_ANIMATION = syncBoolean(
            "DebugAnimation",
            "debug",
            DEBUG_ANIMATION,
            "Enable animation playback debug logging ([YSMU-ANIM])",
            load);
        DEBUG_SOUND = syncBoolean(
            "DebugSound",
            "debug",
            DEBUG_SOUND,
            "Enable sound cache/playback debug logging ([YSM Sound])",
            load);
        DEBUG_PARTICLE = syncBoolean(
            "DebugParticle",
            "debug",
            DEBUG_PARTICLE,
            "Enable particle()/abs_particle() debug logging ([YSMU-PARTICLE])",
            load);
        PARTICLE_Y_ADJUST = syncDouble(
            "ParticleYAdjust",
            "debug",
            PARTICLE_Y_ADJUST,
            "Extra Y offset subtracted from particle()/abs_particle() spawn position, in blocks (debug/testing; default 0)",
            -10.0,
            10.0,
            load);
        PARTICLE_ZERO_OFFSET = syncBoolean(
            "ParticleZeroOffset",
            "debug",
            PARTICLE_ZERO_OFFSET,
            "Force particle()/abs_particle() xyz offsets to 0 (spawn at entity position; debug/testing)",
            load);
        // `DebugMergedAnimations` (the reference branch's name) is deliberately absent: the `__ysm_merged__`
        // synthesised animation it filters does not exist in this port. See the note beside PARTICLE_ZERO_OFFSET.
        DEBUG_MOLANG_OVERLAY = syncBoolean(
            "DebugMolangOverlay",
            "debug",
            DEBUG_MOLANG_OVERLAY,
            "Enable the Molang debug overlay and its four debug packets. Off by default: while off, no per-frame variable snapshot is taken, no overlay renders, and this client ignores the /ysm debug|reset packets it is sent (the senders do not read this switch). It gates the debug cluster only - /ysmclient is registered for every player regardless of it",
            load);

        // The engine's geometry-submission counters (`GeoStats`: cubes/vertices/flushes/animation ticks) are gated on
        // an engine-owned switch, because the engine must not read this mod's config - the dependency direction is
        // host to engine (Geckolib's AGENTS.md, "Host Contract"). The host is therefore the one that translates its
        // own debug switches into that flag, which is what the reference branch did by hard-coding the read.
        software.bernie.geckolib3.GeckoLib.geoStatsEnabled = DEBUG_MODEL_LOAD && DEBUG_MODEL_RENDER;

        // Chat message config values
        SHOW_WELCOME_MESSAGE = syncBoolean(
            "ShowWelcomeMessage",
            "chat",
            SHOW_WELCOME_MESSAGE,
            "Show the welcome/info message when joining a world",
            load);
        SHOW_MODEL_LOAD_CHAT = syncBoolean(
            "ShowModelLoadChat",
            "chat",
            SHOW_MODEL_LOAD_CHAT,
            "Show server/client model load time and model counts in chat. Off by default: hidden unless some models failed to load",
            load);

        // Model sync config values
        RENDER_WEARABLE = syncBoolean(
            "RenderWearable",
            "compatibility",
            RENDER_WEARABLE,
            "Whether to render external wearable models (e.g. AdventureBackpack2 backpack/copter/jetpack) on YSM model's back",
            load);
        WEARABLE_RENDER_SCALE = syncDouble(
            "WearableRenderScale",
            "compatibility",
            WEARABLE_RENDER_SCALE,
            "Scale factor for wearable model rendering (1.0 = default)",
            0.1,
            5.0,
            load);
        // `EnableSyncProtocol` (the reference branch's name for the OpenYSM channel switch) is deliberately absent:
        // see `ENABLE_OPEN_YSM_SYNC_PROTOCOL`'s javadoc.
        MOLANG_CONTROL_SCRIPTS = syncBoolean(
            "MolangControlScripts",
            "animation",
            MOLANG_CONTROL_SCRIPTS,
            "Execute @player_ctrl_<slot>.molang animation-control scripts every frame (wiki: molang/script). When disabled only the statically extracted state->animation mapping is used",
            load);
        NAMED_PARALLEL_EXTRA_SLOTS = syncInt(
            "NamedParallelExtraSlots",
            "animation",
            NAMED_PARALLEL_EXTRA_SLOTS,
            "Preallocate this many named controllers per parallel family. Each model can use more. Set 0 to disable named parallel slots.",
            0,
            ControllerUtils.MAX_NAMED_PARALLEL_EXTRA_SLOTS,
            load);
        SLOT_EXTRA_CONTROLLERS = syncInt(
            "SlotExtraControllers",
            "animation",
            SLOT_EXTRA_CONTROLLERS,
            "Preallocate this many suffix controllers across the eight player action families. Each model can use more. Set 0 to disable suffix slots.",
            0,
            ControllerUtils.MAX_SLOT_EXTRA_CONTROLLERS,
            load);
        MODEL_SCAN_WORKERS = syncInt(
            "ModelScanWorkers",
            "performance",
            MODEL_SCAN_WORKERS,
            "Maximum worker count requested for local model catalog scanning. CPU and heap safeguards may lower the effective count.",
            1,
            32,
            load);
        THREAD_COUNT = syncInt(
            "ThreadCount",
            "ysm_sync",
            THREAD_COUNT,
            "Target worker count for YSM model sync tasks",
            1,
            32,
            load);
        PLAYER_SYNC_TIMEOUT = syncInt(
            "PlayerSyncTimeout",
            "ysm_sync",
            PLAYER_SYNC_TIMEOUT,
            "model sync timeout in seconds",
            5,
            Integer.MAX_VALUE,
            load);
        RESYNC_COOLDOWN_SECONDS = syncInt(
            "ResyncCooldownSeconds",
            "ysm_sync",
            RESYNC_COOLDOWN_SECONDS,
            "Cooldown in seconds between player-triggered /ysm sync resyncs. -1 rejects the resync command entirely; 0 = no cooldown",
            -1,
            Integer.MAX_VALUE,
            load);
        LOW_BANDWIDTH_USAGE = syncBoolean(
            "LowBandwidthUsage",
            "ysm_sync",
            LOW_BANDWIDTH_USAGE,
            "Whether sync should use smaller chunks and conservative throttling",
            load);
        ACCEPT_SOUND_FX = syncBoolean(
            "AcceptSoundFX",
            "ysm_sync",
            ACCEPT_SOUND_FX,
            "Whether sync should accept model sound effect resources",
            load);
        TEXTURE_TARGET_SIZE = syncInt(
            "TextureTargetSize",
            "ysm_sync",
            TEXTURE_TARGET_SIZE,
            "Target texture dimension (px) uploaded to VRAM. 0 = full resolution. Larger textures are downscaled by a power of two (result in [target, 2*target)).",
            0,
            8192,
            load);
        TEXTURE_VRAM_BUDGET_MB = syncInt(
            "TextureVramBudget",
            "ysm_sync",
            TEXTURE_VRAM_BUDGET_MB,
            "YSM model texture VRAM budget in MB. 0 = unlimited. When uploaded texture VRAM exceeds this, least-recently-used models' GPU textures are freed (raw bytes stay in RAM, so re-upload is cheap and never white).",
            0,
            8192,
            load);
        // `TextureReleaseBytesOnIdle` (the reference branch's name) is deliberately absent: the heap half of its idle
        // texture policy is not ported. See the note in the "Texture VRAM config" block for what a future port needs.
        GUI_POST_CLOSE_GRACE_SECONDS = syncInt(
            "GuiPostCloseGraceSeconds",
            "ysm_sync",
            GUI_POST_CLOSE_GRACE_SECONDS,
            "Grace period (seconds) after closing the model preview GUI during which idle resource eviction is suppressed. Prevents full re-load when reopening the preview shortly after closing. 0 = disabled.",
            0,
            600,
            load);
        // Port-specific switch, default OFF: the reference branch has no such switch and always runs the
        // eviction (reference AssetManager.java:73-94). See Config#ENABLE_IDLE_ASSET_EVICTION.
        ENABLE_IDLE_ASSET_EVICTION = syncBoolean(
            "EnableIdleAssetEviction",
            "ysm_sync",
            ENABLE_IDLE_ASSET_EVICTION,
            "Release idle model geometry from GeckoLibCache and reload it from the encrypted client cache on next use (reference branch behaviour). DEFAULT OFF AND NOT YET VALIDATED IN THIS PORT: enabling it can evict geometry the port cannot rebuild (see .agent/phase32-asset-eviction-subsystem.md). Off = the AssetManager subsystem does nothing at all.",
            load);
        // Port-specific switch, default OFF: the cache is correct but measured slower than rebuilding (see
        // Config#ENABLE_BAKED_GEOMETRY_CACHE).
        ENABLE_BAKED_GEOMETRY_CACHE = syncBoolean(
            "EnableBakedGeometryCache",
            "model_cache",
            ENABLE_BAKED_GEOMETRY_CACHE,
            "Reuse baked geometry from the content-addressed disk cache instead of rebuilding it. DEFAULT OFF: measured slower than rebuilding in this port (build 0-7 ms vs cache read 1-52 ms plus 0-20 ms digest), so it only pays off for a future, more expensive bake.",
            load);
        ENABLE_BAKED_ANIMATION_CACHE = syncBoolean(
            "EnableBakedAnimationCache",
            "model_cache",
            ENABLE_BAKED_ANIMATION_CACHE,
            "Reuse parsed animation sets from the content-addressed disk cache instead of rebuilding them. DEFAULT OFF: measured slower than rebuilding in this port (build 6-57 ms vs cache read 30-79 ms), so it only pays off for a future, more expensive bake.",
            load);
        PHYSICS_ENABLED = syncBoolean(
            "Enabled",
            "physics",
            PHYSICS_ENABLED,
            "Enable visual physics for player models.",
            load);
        PHYSICS_MAX_DISTANCE = syncDouble(
            "MaxDistance",
            "physics",
            PHYSICS_MAX_DISTANCE,
            "Maximum simulation distance for other players in blocks.",
            0,
            256,
            load);
        PHYSICS_REDUCED_RATE_DISTANCE = syncDouble(
            "ReducedRateDistance",
            "physics",
            PHYSICS_REDUCED_RATE_DISTANCE,
            "Other players beyond this distance step at half frame rate.",
            0,
            256,
            load);
        PHYSICS_MAX_ACTIVE_PLAYERS = syncInt(
            "MaxActivePlayers",
            "physics",
            PHYSICS_MAX_ACTIVE_PLAYERS,
            "Maximum number of simulated remote players, closest first.",
            0,
            256,
            load);
        PHYSICS_OFFSCREEN_GRACE_TICKS = syncInt(
            "OffscreenGraceTicks",
            "physics",
            PHYSICS_OFFSCREEN_GRACE_TICKS,
            "Ticks before suspending players behind the camera.",
            0,
            200,
            load);
        ENABLE_RUST_NATIVE = syncBoolean(
            "EnableRustNative",
            "performance",
            ENABLE_RUST_NATIVE,
            "Use the Rust acceleration library shipped in this jar (zstd frames, PNG decode/encode, geometry bake, per-frame vertex emission). Each module falls back to its Java implementation when the library is missing for this platform, fails to load, has a different ABI, or fails at runtime, so turning this off only costs speed and changes no behaviour.",
            load);
        HIDE_OFFHAND_DEFOLIAGE_AXE = syncBoolean(
            "HideOffhandDefoliageAxe",
            Configuration.CATEGORY_GENERAL,
            HIDE_OFFHAND_DEFOLIAGE_AXE,
            "Hide the Extra Utilities defoliage axe while held in the offhand (first-person hand, model in-hand layer, HUD selfie).",
            load);
        HIDDEN_OFFHAND_ITEMS = syncStringList(
            "HiddenOffhandItems",
            Configuration.CATEGORY_GENERAL,
            HIDDEN_OFFHAND_ITEMS,
            "Offhand items (format modid:itemname) that are never rendered while held in the offhand (first-person hand, model in-hand layer, HUD selfie). Default: Extra Utilities defoliage axe.",
            load);
        // `AnimationTransitionTicks` (the reference branch's name) is deliberately absent: this port keeps
        // upstream's per-controller transition lengths. See the note in the "Animation config" block.
        ANIMATION_SPEED_MATCH = syncBoolean(
            "AnimationSpeedMatch",
            "animation",
            ANIMATION_SPEED_MATCH,
            "Scale locomotion animation playback rate to actual movement speed to reduce foot sliding (stride matching).",
            load);
        ANIMATION_SPEED_MATCH_BASE = syncDouble(
            "AnimationSpeedMatchBase",
            "animation",
            ANIMATION_SPEED_MATCH_BASE,
            "Baseline rate for stride matching playback speed (1.0 = canonical per-gait strides). Playback = base x actualSpeed x cycleTime / gaitStride. Player speed is read live each frame so potion buffs/debuffs adapt automatically. Increase if animations play too slow, decrease if too fast.",
            0.25,
            4.0,
            load);
        ANIMATION_SPEED_MATCH_RESPONSE = syncDouble(
            "AnimationSpeedMatchResponse",
            "animation",
            ANIMATION_SPEED_MATCH_RESPONSE,
            "Smoothing response per tick for the stride-match speed multiplier (0.05-1.0). Lower = smoother but slower reaction.",
            0.05,
            1.0,
            load);

        // 检查配置是否已更改，如果已更改，则保存
        if (configuration.hasChanged()) {
            configuration.save();
        }
    }

    private static String[] syncStringList(String name, String category, String[] currentValue, String comment,
        boolean load) {
        Property prop = configuration.get(category, name, currentValue, comment);
        if (load) {
            return prop.getStringList();
        } else {
            prop.set(currentValue);
            return currentValue;
        }
    }

    private static boolean syncBoolean(String name, String category, boolean currentValue, String comment,
        boolean load) {
        Property prop = configuration.get(category, name, currentValue, comment);
        if (load) {
            return prop.getBoolean(currentValue);
        } else {
            prop.set(currentValue);
            return currentValue;
        }
    }

    private static String syncString(String name, String category, String currentValue, String comment, boolean load) {
        Property prop = configuration.get(category, name, currentValue, comment);
        if (load) {
            return prop.getString();
        } else {
            prop.set(currentValue);
            return currentValue;
        }
    }

    private static int syncInt(String name, String category, int currentValue, String comment, int min, int max,
        boolean load) {
        Property prop = configuration.get(category, name, currentValue, comment, min, max);
        if (load) {
            // CU-09: Forge 1.7.10 的 Property.getInt(int)/getDouble(double) 不做 clamp（min/max 只写进注释，
            // 见 Property.java:691-701/792-820），手改配置文件即可得到越界值；这里自行钳制。
            return clamp(prop.getInt(currentValue), min, max);
        } else {
            prop.set(clamp(currentValue, min, max));
            return clamp(currentValue, min, max);
        }
    }

    private static double syncDouble(String name, String category, double currentValue, String comment, double min,
        double max, boolean load) {
        Property prop = configuration.get(category, name, currentValue, comment, min, max);
        if (load) {
            // CU-09: 同上，越界的 PlayerScale（例如手改成 1000）必须被钳制回 8..360。
            return clamp(prop.getDouble(currentValue), min, max);
        } else {
            prop.set(clamp(currentValue, min, max));
            return clamp(currentValue, min, max);
        }
    }

    private static double syncDouble(String name, String category, double currentValue, String comment, boolean load) {
        Property prop = configuration.get(category, name, currentValue, comment);
        if (load) {
            return prop.getDouble(currentValue);
        } else {
            prop.set(currentValue);
            return currentValue;
        }
    }

    /** CU-09: 通用钳制，避免配置/GUI 写入越界值。 */
    private static int clamp(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        return value > max ? max : value;
    }

    /** CU-09: 通用钳制，避免配置/GUI 写入越界值。 */
    private static double clamp(double value, double min, double max) {
        if (value < min) {
            return min;
        }
        return value > max ? max : value;
    }
}
