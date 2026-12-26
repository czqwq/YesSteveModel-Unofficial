package com.fox.ysmu.client.audio;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URL;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.SoundHandler;
import net.minecraft.client.audio.SoundManager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.client.audio.AudioBackend;
import com.fox.ysmu.api.client.audio.AudioBackend.CancelReason;
import com.fox.ysmu.api.client.audio.AudioBackends;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.client.ClientModelManager;
import com.fox.ysmu.client.audio.MolangSoundPlayback.Direct;
import com.fox.ysmu.client.audio.MolangSoundPlayback.Vanilla;
import com.fox.ysmu.compat.LocalAssetProvider;
import com.fox.ysmu.compat.SoundNamespaceCompat;
import com.fox.ysmu.model.resource.SoundMediaGeneration;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.util.ModelIdUtil;
import com.fox.ysmu.util.ThreadTools;
import com.fox.ysmu.ysmu;

import paulscode.sound.Library;
import paulscode.sound.SoundSystem;
import paulscode.sound.SoundSystemConfig;
import paulscode.sound.Source;

/**
 * YSM 模型自定义音效管理器。
 * 通过反射直接操作 paulscode SoundSystem 播放缓存的 OGG 文件，
 * 支持音源追踪和自动清理。
 */
public final class YSMSoundManager {

    private static Field soundLibraryField;
    private static Field sourceCodecField;

    /** Host Source/StreamThread lifecycle: a looping stream can underrun while waiting to preload its next pass. */
    static boolean directSourceAlive(SoundSystem system, String name) throws ReflectiveOperationException {
        if (soundLibraryField == null) {
            soundLibraryField = SoundSystem.class.getDeclaredField("soundLibrary");
            soundLibraryField.setAccessible(true);
            sourceCodecField = Source.class.getDeclaredField("codec");
            sourceCodecField.setAccessible(true);
        }
        synchronized (SoundSystemConfig.THREAD_SYNC) {
            Library library = (Library) soundLibraryField.get(system);
            Source source = library == null ? null
                : library.getSources()
                    .get(name);
            if (source != null && sourceCodecField.get(source) instanceof CodecOpus opus
                && opus.endOfStream()
                && !opus.initialized()) return false;
            return source != null && (source.toLoop && source.active() && !source.stopped() || system.playing(name));
        }
    }

    /** 模型自定义音效注册表：modelKey::name → 主模型 id（按需解密的来源）。 */
    private static final Map<String, ResourceLocation> SOUND_SOURCES = new ConcurrentHashMap<>();
    /** Explicit prefetch requests only. Target loading and ordinary playback do not depend on this set. */
    private static final Set<ResourceLocation> PREFETCHED = ConcurrentHashMap.newKeySet();
    /** 已按需解密的模型音效字节：modelKey::name → OGG bytes（内存驻留，不落盘明文）。 */
    private static final Map<String, ModelSoundAsset> SOUND_FILES = new ConcurrentHashMap<>();
    private static ExternalAudioRuntime external;

    public static void startAudioRuntime() {
        var backend = AudioBackends.freeze();
        if (external == null && backend.isPresent()) {
            external = new ExternalAudioRuntime(
                backend.get(),
                ThreadTools.THREAD_POOL,
                task -> Minecraft.getMinecraft()
                    .func_152344_a(task));
        }
    }

    public static void shutdownAudioRuntime() {
        if (external != null) external.close();
        clear();
        CodecOpus.shutdown();
    }

    static boolean hasExternalBackend() {
        return external != null;
    }

    // SoundControl.java:47-50,74-78. World, GUI and pause are part of each full control snapshot.
    static SoundInstanceRegistry.Instance playExternal(ModelSoundAsset sound, Entity owner, boolean ui, boolean loop,
        float volume, float pitch) {
        return external.play(sound, () -> {
            Minecraft mc = Minecraft.getMinecraft();
            if (owner == null || owner.isDead || !ui && owner.worldObj != mc.theWorld) return null;
            return new AudioBackend.Control(
                volume,
                volumeScale(),
                pitch,
                owner.posX,
                owner.posY,
                owner.posZ,
                ui,
                loop,
                mc.isGamePaused());
        });
    }

    private record ActiveSource(String name, SoundInstanceRegistry.Instance playback) {

        void stop(CancelReason reason) {
            playback.stop(reason);
        }

        boolean finished() {
            return MolangSoundPlayback.finished(playback);
        }
    }

    /**
     * 播放归属 → (soundName → SoundSystem source name)。
     *
     * <p>
     * **为什么必须按归属分层**：控制器名和音效名都会在不同玩家之间重名 —— 每个玩家都有
     * {@code cap_controller}、{@code main_controller}，两个玩家用同一个模型时音效名也相同。
     * 原先 {@code ACTIVE_SOURCES} 只按 soundName 索引、{@code CONTROLLER_SOUNDS} 只按
     * controllerName 索引，于是：A 的关键帧音效被 B 的同名播放"替换"掉（playSound 先停同名再播，
     * 停的其实是 A 的源），B 的控制器停止又会把 A 正在播的音效一起停掉。归属键由
     * {@link #ownerKey} 给出（模型持有者的 UUID；预览/无主调用用本地槽位），
     * 使"每个演员各自持有自己的控制器-音效映射"成立。
     * </p>
     */
    private static final Map<String, Map<String, ActiveSource>> ACTIVE_SOURCES = new ConcurrentHashMap<>();
    /** 播放归属 → (GeckoLib controller name → 该控制器最近触发的音效名)。 */
    private static final Map<String, Map<String, String>> CONTROLLER_SOUNDS = new ConcurrentHashMap<>();
    /** 无主/预览槽位：GUI 预览实体没有 player，刻意保持"本地一个槽位"的既有行为。 */
    static final String LOCAL_OWNER = "local";
    private static final AtomicInteger sourceCounter = new AtomicInteger(0);
    /** Lazily cached SoundSystem reflection handle */
    private static Object sndSystem = null;
    private static boolean sndSystemSearched = false;
    /**
     * Reflection handles for SoundHandler's SoundManager and SoundManager's
     * SoundSystem field, cached once so resolveSndSystem() can re-read the value
     * cheaply (vanilla swaps the SoundSystem instance on every resource reload).
     */
    private static Field sndManagerField = null;
    private static Field sndSystemField = null;
    /**
     * 防抖：同一 controller+sound 在短时间内的重复触发将被忽略。
     * 当动画子条件变化（如站立→奔跑导致 sword_attack_01 切换到 sword_attack_run1）
     * 时，GeckoLib 的 resetEventKeyFrames() 会清除已执行的关键帧记录，
     * 导致声音关键帧在动画重设后再次触发。此防抖防止同一声音在短时间内重复播放。
     */
    private static final Map<String, Long> SOUND_KEYFRAME_LAST_TIME = new ConcurrentHashMap<>();
    private static final long SOUND_KEYFRAME_COOLDOWN_MS = 100L;

    /**
     * When true, onSoundKeyframe / playSound will skip actual playback.
     * Set by RenderUtil before rendering GUI previews (ModelButton, TextureButton)
     * to prevent GeckoLib animation keyframes from playing sounds during off-screen
     * model preview rendering.
     */
    private static boolean previewRendering = false;

    public static void setPreviewRendering(boolean value) {
        previewRendering = value;
    }

    /**
     * The configured model-sound volume multiplier: {@link Config#SOUND_VOLUME} percent / 100, clamped to 0..1.
     * <p>
     * Upstream applies the same multiplier inside every custom sound instance
     * ({@code MinecraftSoundInstance.java:25}: {@code configuredVolume * ClientConfig.SOUND_VOLUME / 100}), i.e. on top
     * of the vanilla sound category; this is the port's single source for it, because 1.7.10 plays model sounds
     * through several backends (vanilla {@code PositionedSoundRecord}, {@code MovingSound} and the direct paulscode
     * sources) and all of them have to agree. A broken/NaN config value degrades to silence rather than to a NaN
     * volume (a NaN volume makes OpenAL drop the source silently, which would be indistinguishable from a bug).
     */
    static float volumeScale() {
        double percent = Config.SOUND_VOLUME;
        if (Double.isNaN(percent) || percent <= 0.0d) {
            return 0.0f;
        }
        if (percent >= 100.0d) {
            return 1.0f;
        }
        return (float) (percent / 100.0d);
    }

    private YSMSoundManager() {}

    // ── Public API ────────────────────────────────────────

    public static void registerModelSounds(ResourceLocation modelId, RawYsmModel raw) {
        if (raw.soundFiles == null || raw.soundFiles.isEmpty()) return;
        String modelKey = modelId.toString(); // modelId 为 main id
        for (Map.Entry<String, RawYsmModel.RawDataFile> e : raw.soundFiles.entrySet()) {
            String name = e.getKey();
            RawYsmModel.RawDataFile sf = e.getValue();
            if (sf == null || sf.data == null || sf.data.length == 0) continue;
            // 不再写明文 .ogg 到磁盘（防私有模型音效泄漏）：只记录「音效名 → 主模型」，
            // 首次播放时从加密客户端缓存按需解密（getSoundBytes → loadRawModelFromCache），
            // 之后字节驻留内存。磁盘上只保留加密缓存。
            SOUND_SOURCES.put(modelKey + "::" + name, modelId);
            if (Config.DEBUG_SOUND) {
                ysmu.LOG.info("[YSMU-SOUND] registered '{}'::'{}' (lazy, {} bytes)", modelKey, name, sf.data.length);
            }
        }
    }

    /**
     * Registers only sound names captured for a client-thread model publication, without retaining the parsed model.
     */
    public static void registerModelSoundNames(ResourceLocation modelId, Map<String, Integer> soundNamesAndSizes) {
        if (modelId == null || soundNamesAndSizes == null || soundNamesAndSizes.isEmpty()) return;
        String modelKey = modelId.toString();
        for (Map.Entry<String, Integer> sound : soundNamesAndSizes.entrySet()) {
            Integer size = sound.getValue();
            if (sound.getKey() == null || size == null || size <= 0) continue;
            SOUND_SOURCES.put(modelKey + "::" + sound.getKey(), modelId);
            if (Config.DEBUG_SOUND) {
                ysmu.LOG.info("[YSMU-SOUND] registered '{}'::'{}' (lazy, {} bytes)", modelKey, sound.getKey(), size);
            }
        }
    }

    // SoundInstanceManager.java:39-46 validates the identifier before a force replacement. The 1.7.10
    // single-argument ResourceLocation constructor accepts malformed paths and loses one-letter namespaces.
    private static final Pattern SOUND_EVENT = Pattern.compile("[a-z0-9._-]*:[a-z0-9._/-]*");

    static ResourceLocation parseSoundEvent(String name) {
        if (!SOUND_EVENT.matcher(name)
            .matches()) return null;
        int split = name.indexOf(':');
        return new ResourceLocation(name.substring(0, split), name.substring(split + 1));
    }

    static ResourceLocation registeredSound(SoundHandler handler, ResourceLocation event) {
        // 1.7.10 SoundHandler.java:178-181 owns the registry. SoundManager only tracks submitted channels.
        return registeredSound(event, handler::getSound, SoundNamespaceCompat::resolve);
    }

    static ResourceLocation registeredSound(ResourceLocation event, Function<ResourceLocation, ?> lookup,
        Function<String, ResourceLocation> translate) {
        if (lookup.apply(event) != null) return event;
        var translated = translate.apply(event.toString());
        return translated != null && lookup.apply(translated) != null ? translated : null;
    }

    /** Unqualified names belong to the model. Namespaced events use the host, a translation or local assets. */
    public static void playSound(EntityPlayer player, String soundName, ResourceLocation modelId, float volume,
        float pitch) {
        // 直接播放（命令 / ysm.play_sound / 调试）里"触发者"就是传入的玩家。
        playSound(ownerKey(player), player, soundName, modelId, volume, pitch);
    }

    /** 播放归属键：模型持有者（触发者）的 UUID；null → 本地槽位（GUI 预览等无主场景）。 */
    public static String ownerKey(EntityPlayer owner) {
        return owner == null ? LOCAL_OWNER
            : owner.getUniqueID()
                .toString();
    }

    /** Resolve the owner through the world that owns it, never through the listener position. */
    private static Entity sourceOwner(String ownerSlot) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null) return null;
        if (LOCAL_OWNER.equals(ownerSlot)) return null;
        if (mc.theWorld == null) return null;
        for (Object value : mc.theWorld.loadedEntityList) {
            Entity entity = (Entity) value;
            if (entity.getUniqueID()
                .toString()
                .equals(ownerSlot)) return entity;
        }
        return null;
    }

    /**
     * 带归属的播放：{@code owner} 是"谁触发了这条音效"（决定归属槽位、供
     * {@link #stopController}/{@link #stopSound} 定位）。实际源坐标按 owner 槽位解析实体，
     * 不使用 hearer 代替 owner；GUI 走显式 MolangSoundContext。
     */
    static void playSound(String owner, EntityPlayer hearer, String soundName, ResourceLocation modelId, float volume,
        float pitch) {
        if (soundName == null || soundName.isEmpty()) return;

        if (Config.DEBUG_SOUND) {
            ysmu.LOG.info(
                "[YSMU-SOUND] playSound: '{}' vol={} pitch={} model={} owner={}",
                soundName,
                volume,
                pitch,
                modelId,
                owner);
        }

        // The 1.7.10 debug command also accepts the exact model::name cache keys printed by listSounds.
        if (soundName.contains(":") && !(modelId == null && soundName.contains("::"))) {
            playSoundEvent(owner, soundName, volume, pitch);
            return;
        }

        String modelKey = modelId != null ? modelId.toString() : null;
        ModelSoundAsset sound = null;
        if (modelKey != null) {
            sound = getSoundAsset(modelKey + "::" + soundName);
            if (sound == null) {
                for (Map.Entry<String, ResourceLocation> e : SOUND_SOURCES.entrySet()) {
                    String key = e.getKey();
                    // Only match sounds belonging to this model
                    if (key.startsWith(modelKey + "::")) {
                        String snd = namePartOf(key);
                        if (snd.equals(soundName) || snd.equalsIgnoreCase(soundName)) {
                            sound = getSoundAsset(key);
                            break;
                        }
                    }
                }
            }
        } else {
            // Legacy path (no modelId, e.g. debug command)
            sound = getSoundAsset(soundName);
            if (sound == null) {
                for (String key : SOUND_SOURCES.keySet()) {
                    String snd = namePartOf(key);
                    if (snd.equals(soundName) || snd.equalsIgnoreCase(soundName)) {
                        sound = getSoundAsset(key);
                        if (sound != null) break;
                    }
                }
            }
        }
        if (sound != null) {
            stopSound(owner, soundName, CancelReason.FORCE_REPLACED);
            playOggDirect(owner, sound, soundName, volume, pitch);
            return;
        }

        if (Config.DEBUG_SOUND) {
            ysmu.LOG.info(
                "[YSMU-SOUND] no model sound for '{}::{}' (registered model sounds: {})",
                modelKey,
                soundName,
                SOUND_SOURCES.size());
        }
    }

    private static void playSoundEvent(String owner, String soundName, float volume, float pitch) {
        var event = parseSoundEvent(soundName);
        if (event == null) return;
        var handler = Minecraft.getMinecraft()
            .getSoundHandler();
        var location = registeredSound(handler, event);
        if (location != null) {
            Entity source = sourceOwner(owner);
            if (source == null || source.isDead) return;
            stopSound(owner, soundName, CancelReason.FORCE_REPLACED);
            var playback = new Vanilla(location, source, false, false, volume, pitch);
            handler.playSound(playback);
            activeSourcesOf(owner).put(soundName, new ActiveSource(location.toString(), playback));
            return;
        }

        Path localOgg = LocalAssetProvider.resolveSound(event.toString());
        if (localOgg != null) {
            if (Config.DEBUG_SOUND) {
                ysmu.LOG.info("[YSMU-SOUND] local asset: '{}' → {}", soundName, localOgg);
            }
            playOggDirect(owner, localOgg, soundName, volume, pitch);
            return;
        }

        ysmu.LOG.warn("[YSMU-SOUND] Unable to play unknown soundEvent: {} (not found in any provider)", soundName);
    }

    public static void playSound(EntityPlayer player, String soundName, float volume, float pitch) {
        playSound(player, soundName, null, volume, pitch);
    }

    public static void playSoundAtPlayer(String soundName) {
        playSoundAtPlayer(soundName, null);
    }

    public static void playSoundAtPlayer(String soundName, ResourceLocation modelId) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.thePlayer != null) playSound(mc.thePlayer, soundName, modelId, 1.0f, 1.0f);
    }

    /**
     * 服务端转发的 {@code /ysm playsound} 的客户端执行体:{@code soundName} 为空表示列出本客户端已解密的音效。
     *
     * <p>
     * 它之所以在这里而不是在 {@code S2CPlaySound.Handler} 里:那个类在**专用服务器**注册数据包时会被
     * FML 反射实例化({@code SimpleNetworkWrapper.instantiate} → {@code Class.newInstance}),验证器于是要解析
     * 该类里出现的客户端类型。1.7.10 的 {@code Minecraft.thePlayer} 类型是
     * {@code net.minecraft.client.entity.EntityClientPlayerMP},FML 的 {@code SideTransformer} 在服务端拒绝它,
     * 整个 {@code init} 阶段因此抛 {@code NoClassDefFoundError} 并崩服。把动作放在只会在客户端加载的这里,
     * 数据包类就只剩纯数据 + 一次委托(与 {@code S2CRoamingState}/{@code PacketQueryMolangVar} 同一形态)。
     */
    public static void handlePlaySoundRequest(final String soundName) {
        Minecraft.getMinecraft()
            .func_152344_a(() -> {
                Minecraft mc = Minecraft.getMinecraft();
                if (mc.thePlayer == null) {
                    return;
                }
                if (soundName == null || soundName.isEmpty()) {
                    listSounds(mc);
                    return;
                }
                // modelId 传 null:`playSound` 的无模型上下文分支会按名字在全部已注册模型音效里找,
                // 找不到再走命名空间音效(SoundHandler / 本地高版本资产)——这正是命令语义
                // ("播放这个名字的音效"),不需要知道当前模型。
                playSound(mc.thePlayer, soundName, null, 1.0f, 1.0f);
                mc.thePlayer.addChatMessage(new ChatComponentText("§6§l[§aYSM§6§l]§r Playing sound: " + soundName));
            });
    }

    /** 列出本客户端内存里已解密的模型音效(键形如 {@code model::name})。 */
    private static void listSounds(Minecraft mc) {
        // This command only lists lengths. Do not copy every connected model's encoded audio onto the client thread.
        var sounds = new HashMap<String, Integer>();
        SOUND_FILES.forEach(
            (name, sound) -> { if (permittedSoundOwner(name) != null) sounds.put(name, sound.bytes().length); });
        if (sounds.isEmpty()) {
            mc.thePlayer.addChatMessage(new ChatComponentText("§6§l[§aYSM§6§l]§r No cached sounds."));
            return;
        }
        mc.thePlayer.addChatMessage(new ChatComponentText("§6§l[§aYSM§6§l]§r Cached sounds (in-memory):"));
        for (var e : sounds.entrySet()) {
            mc.thePlayer
                .addChatMessage(new ChatComponentText("  §e" + e.getKey() + "§r → §7" + e.getValue() + " bytes"));
        }
        mc.thePlayer.addChatMessage(new ChatComponentText("§6Use §e/ysm playsound <name>§6 to play one."));
    }

    /**
     * 由关键帧音效监听器调用。记录该音效来自哪个 GeckoLib 控制器，
     * 以便当该控制器/动画停止时能清理对应音效。
     */
    public static void onSoundKeyframe(String controllerName, String soundName) {
        // 无归属调用 → 本地槽位（与 GUI 预览一致）。显式写类型，避免与
        // (String ownerSlot, String controllerName, String soundName, ?) 形式产生歧义。
        onSoundKeyframe((EntityPlayer) null, controllerName, soundName, null);
    }

    /**
     * 由关键帧音效监听器调用。记录该音效来自**哪个持有者的哪个控制器**，以及模型上下文。
     *
     * @param owner          触发这条音效的模型持有者（即被渲染的玩家）。同一时刻可能有多个玩家各自
     *                       的 {@code cap_controller} 在播不同的音效，只有带上持有者才能把它们分开；
     *                       预览实体没有 player，此时用本地槽位（刻意保持"预览音效只占本机一格"的既有行为）。
     * @param controllerName GeckoLib 控制器名称
     * @param soundName      音效名称（动画 keyframe 中定义的名称）
     * @param modelId        当前模型的 ResourceLocation，用于隔离同名音效
     */
    public static void onSoundKeyframe(EntityPlayer owner, String controllerName, String soundName,
        ResourceLocation modelId) {
        onSoundKeyframe(ownerKey(owner), controllerName, soundName, modelId);
    }

    /**
     * 按归属槽位记录一次关键帧音效（内部/测试用的规范形式；{@link #ownerKey} 给出槽位键）。
     *
     * <p>
     * 归属槽位与控制器名共同构成播放身份：不同玩家可以有同名控制器（{@code cap_controller}）、
     * 同一模型的两个玩家可以有同名音效，只有槽位参与键才能把两者分开。
     * </p>
     */
    public static void onSoundKeyframe(String ownerSlot, String controllerName, String soundName,
        ResourceLocation modelId) {
        if (controllerName == null || soundName == null) return;
        MolangSoundContext context = MolangSoundContext.current();
        if (context != null) {
            // Upstream keyframes are anonymous instances owned by their playback context, not by asset name.
            if (context.allowsEmitting()) MolangSoundPlayback
                .play(context.manager(false), context.entity(), context.isUI(), 0, soundName, modelId, 0, 1f, 1f);
            return;
        }
        if (previewRendering) {
            // During GUI preview rendering, suppress sounds from parallel controllers
            // (which would otherwise spam keyframe sounds every animation loop cycle).
            // Cap controller (focus/hover) and main controller (idle/preview) sounds
            // are still allowed — users expect to hear focus animation sound effects
            // when clicking a model button.
            if (controllerName.startsWith("parallel_") || controllerName.startsWith("pre_parallel_")) {
                return;
            }
        }
        if (Config.DEBUG_SOUND) {
            ysmu.LOG.info(
                "[YSMU-SOUND] onSoundKeyframe: owner={} ctrl='{}' sound='{}' model={}",
                ownerSlot,
                controllerName,
                soundName,
                modelId);
        }
        // 防抖：同一「持有者 + controller + sound」在短时间内重复触发则忽略。
        // 这解决了动画子条件变化（如站立攻击→奔跑攻击）时
        // GeckoLib 重置关键帧导致声音重复播放的问题。
        // 归属必须进 key：否则同一模型的两个玩家会互相把对方的关键帧音效防抖掉。
        String debounceKey = ownerSlot + "::" + controllerName + "::" + soundName;
        if (modelId != null) debounceKey = modelId + "::" + debounceKey;
        long now = System.currentTimeMillis();
        Long last = SOUND_KEYFRAME_LAST_TIME.get(debounceKey);
        if (last != null && now - last < SOUND_KEYFRAME_COOLDOWN_MS) {
            if (Config.DEBUG_SOUND) {
                ysmu.LOG.info(
                    "[YSMU-SOUND] debounced: owner={} ctrl='{}' sound='{}' ({}ms since last)",
                    ownerSlot,
                    controllerName,
                    soundName,
                    now - last);
            }
            return;
        }
        SOUND_KEYFRAME_LAST_TIME.put(debounceKey, now);
        // If this (owner, controller) was playing a different sound, stop the old one
        Map<String, String> controllers = mutableControllerSoundsOf(ownerSlot);
        String oldSound = controllers.get(controllerName);
        if (oldSound != null && !oldSound.equals(soundName)) {
            stopSound(ownerSlot, oldSound);
        }
        controllers.put(controllerName, soundName);
        // 源位置由持有者决定；UI 源通过显式求值上下文进入新 backend。
        playOwnerSound(ownerSlot, soundName, modelId);
    }

    /**
     * 关键帧音效的实际播放（source = 模型持有者，GUI = 显式 UI scope）。
     *
     * <p>
     * 这一步是**副作用**，它跑在 GeckoLib 动画 tick 的监听器里：任何失败（客户端还没起来、
     * 类解析不了）都只允许退化成"这次没声音"，绝不允许把动画 tick 或渲染帧带崩。
     * 记账（控制器 → 音效、音效 → 音源）在调用它之前就已经完成，所以播放失败也不会留下
     * 悬空引用。
     * </p>
     */
    private static void playOwnerSound(String ownerSlot, String soundName, ResourceLocation modelId) {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.thePlayer != null) {
                playSound(ownerSlot, mc.thePlayer, soundName, modelId, 1.0f, 1.0f);
            }
        } catch (Throwable t) {
            if (playbackFailureLogged.compareAndSet(false, true)) {
                ysmu.LOG.warn(
                    "[YSMU-SOUND] keyframe playback unavailable ({}); sounds are skipped: {}",
                    t.getClass()
                        .getSimpleName(),
                    String.valueOf(t.getMessage()));
            }
        }
    }

    private static final AtomicBoolean playbackFailureLogged = new AtomicBoolean(false);

    /** 停止指定控制器触发的音效（动画停止时调用）。{@code owner} 见 {@link #ownerKey}。 */
    public static void stopController(String controllerName) {
        stopController(null, controllerName);
    }

    /** 停止「该持有者的该控制器」触发的音效（动画停止时调用）。 */
    public static void stopController(EntityPlayer owner, String controllerName) {
        stopControllerByOwnerSlot(ownerKey(owner), controllerName);
    }

    /** 按归属槽位停止控制器音效（调用方已持有槽位键，避免重复计算 UUID）。 */
    public static void stopControllerByOwnerSlot(String ownerSlot, String controllerName) {
        if (controllerName == null) return;
        Map<String, String> controllers = CONTROLLER_SOUNDS.get(ownerSlot);
        String soundName = controllers == null ? null : controllers.remove(controllerName);
        if (soundName != null) {
            if (Config.DEBUG_SOUND) {
                ysmu.LOG.info(
                    "[YSMU-SOUND-PROBE] {} stopController owner={} '{}' -> '{}'",
                    probeStamp(),
                    ownerSlot,
                    controllerName,
                    soundName);
            }
            stopSound(ownerSlot, soundName);
        }
        // 清除该控制器的防抖记录，确保下次重新触发时能正常播放。
        // 防抖 key 形如 [modelId::]owner::controller::sound，按 "::owner::controller::" 或
        // "owner::controller::" 前缀匹配（用户可能用 owner 槽位而非 EntityPlayer 调用，
        // 两种写法都要覆盖）。
        String prefix = ownerSlot + "::" + controllerName + "::";
        final String midfix = "::" + prefix;
        SOUND_KEYFRAME_LAST_TIME.keySet()
            .removeIf(k -> k.startsWith(prefix) || k.contains(midfix));
    }

    /** 停止指定名称的音效（不区分归属）。 */
    public static void stopSound(String soundName) {
        for (Map<String, ActiveSource> bySound : ACTIVE_SOURCES.values()) {
            var src = bySound.remove(soundName);
            if (src != null) {
                if (Config.DEBUG_SOUND) {
                    ysmu.LOG.info("[YSMU-SOUND-PROBE] {} stopSound '{}' (src={})", probeStamp(), soundName, src);
                }
                src.stop(CancelReason.AUTHOR_STOP);
            }
        }
    }

    /** 停止「该持有者」播出的指定名称音效；其他持有者的同名音效不受影响。 */
    public static void stopSound(String ownerSlot, String soundName) {
        stopSound(ownerSlot, soundName, CancelReason.AUTHOR_STOP);
    }

    private static void stopSound(String ownerSlot, String soundName, CancelReason reason) {
        Map<String, ActiveSource> bySound = ACTIVE_SOURCES.get(ownerSlot);
        if (bySound == null) return;
        var src = bySound.remove(soundName);
        if (src != null) {
            if (Config.DEBUG_SOUND) {
                ysmu.LOG.info(
                    "[YSMU-SOUND-PROBE] {} stopSound owner={} '{}' (src={})",
                    probeStamp(),
                    ownerSlot,
                    soundName,
                    src);
            }
            src.stop(reason);
        }
    }

    /** 停止 legacy 归属槽位的全部音效；MoLang 由独立的 playback-context manager 管理。 */
    public static void stopAll(String ownerSlot) {
        Map<String, ActiveSource> bySound = ACTIVE_SOURCES.remove(ownerSlot);
        if (bySound != null) {
            if (Config.DEBUG_SOUND) {
                ysmu.LOG.info(
                    "[YSMU-SOUND-PROBE] {} stopAll owner={} ({} active)",
                    probeStamp(),
                    ownerSlot,
                    bySound.size());
            }
            for (var src : bySound.values()) {
                src.stop(CancelReason.SCOPE_RETIRED);
            }
        }
        CONTROLLER_SOUNDS.remove(ownerSlot);
    }

    // The host handles registered MovingSounds itself. External backends receive their own Control snapshots.
    private static void forEachDirect(Consumer<Direct> action) {
        MolangSoundPlayback.forEachDirect(action);
        for (var slots : ACTIVE_SOURCES.values()) {
            for (var slot : slots.values()) {
                if (slot.playback() instanceof Direct direct) action.accept(direct);
            }
        }
    }

    public static void setDirectSoundsPaused(boolean paused) {
        forEachDirect(direct -> direct.setPaused(paused));
    }

    public static void stopDirectSounds() {
        forEachDirect(Direct::stop);
    }

    /** 宿主生命周期清理所有 YSM 音效；MoLang global 参数只选择当前 owner 的 global manager。 */
    public static void stopAll() {
        if (external != null) external.stopAll(CancelReason.SCOPE_RETIRED);
        MolangSoundPlayback.clear();
        if (Config.DEBUG_SOUND && activeSourceCount() > 0) {
            ysmu.LOG.info(
                "[YSMU-SOUND-PROBE] {} stopAll ({} owner(s), {} active)",
                probeStamp(),
                ACTIVE_SOURCES.size(),
                activeSourceCount());
        }
        for (Map<String, ActiveSource> bySound : ACTIVE_SOURCES.values()) {
            for (var src : bySound.values()) {
                src.stop(CancelReason.SCOPE_RETIRED);
            }
        }
        ACTIVE_SOURCES.clear();
        CONTROLLER_SOUNDS.clear();
    }

    /** 清掉某个持有者的全部音效状态（玩家登出/模型切换时用），不影响其他持有者。 */
    public static void clearOwner(EntityPlayer owner) {
        if (owner != null) Minecraft.getMinecraft()
            .func_152344_a(() -> MolangSoundPlayback.releaseOwner(owner));
        clearOwnerSlot(ownerKey(owner));
    }

    /** 按归属槽位清理（见 {@link #ownerKey}）。 */
    public static void clearOwnerSlot(String ownerSlot) {
        Map<String, ActiveSource> bySound = ACTIVE_SOURCES.remove(ownerSlot);
        if (bySound != null && !bySound.isEmpty()) {
            if (Config.DEBUG_SOUND) {
                ysmu.LOG
                    .info("[YSMU-SOUND-PROBE] {} clearOwner {} ({} active)", probeStamp(), ownerSlot, bySound.size());
            }
            for (var src : bySound.values()) {
                src.stop(CancelReason.SCOPE_RETIRED);
            }
        }
        CONTROLLER_SOUNDS.remove(ownerSlot);
        SOUND_KEYFRAME_LAST_TIME.keySet()
            .removeIf(k -> k.startsWith(ownerSlot + "::") || k.contains("::" + ownerSlot + "::"));
    }

    /**
     * 诊断：某归属当前登记的「控制器 → 音效名」。测试与 DebugSound 用来确认归属隔离
     * （一个玩家/预览槽位的登记不会出现在另一个槽位里）。
     */
    public static Map<String, String> controllerSoundsOf(String ownerSlot) {
        Map<String, String> m = CONTROLLER_SOUNDS.get(ownerSlot);
        return m == null ? Collections.emptyMap() : Collections.unmodifiableMap(m);
    }

    /** 诊断：某归属当前活跃的音效名（音源仍在追踪中的）。 */
    public static Set<String> activeSoundNamesOf(String ownerSlot) {
        Map<String, ActiveSource> m = ACTIVE_SOURCES.get(ownerSlot);
        return m == null ? Collections.emptySet() : new HashSet<>(m.keySet());
    }

    /** 该归属下的「控制器 → 音效」映射（不存在时创建）。 */
    private static Map<String, String> mutableControllerSoundsOf(String ownerSlot) {
        return CONTROLLER_SOUNDS.computeIfAbsent(ownerSlot, k -> new ConcurrentHashMap<>());
    }

    /** 该归属下的「音效名 → 音源名」映射（不存在时创建）。 */
    private static Map<String, ActiveSource> activeSourcesOf(String ownerSlot) {
        return ACTIVE_SOURCES.computeIfAbsent(ownerSlot, k -> new ConcurrentHashMap<>());
    }

    /**
     * 每 tick 跟随模型持有者，而不是本地听者。上游 MinecraftSoundInstance:24-32
     * 在 owner 移除后停止源；1.7.10 的 legacy 槽位通过 owning world 查找实体。
     * GUI/无主播放应使用显式 MolangSoundContext，而不借用本地玩家的位置。
     */
    public static void updateSourcePositions() {
        // ClientModelService.java:635 and ClientAudioRuntime.java:63-79,347-369. Expire idle PCM even when
        // there are no active sources. Retirement also applies to the command/legacy keyframe playback path.
        CodecOpus.maintain();
        if (external != null) external.maintain();
        MolangSoundPlayback.tick();
        if (activeSourceCount() == 0) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.thePlayer == null) return;
        probeActiveSources();
        for (var entry : ACTIVE_SOURCES.entrySet()) {
            Entity owner = sourceOwner(entry.getKey());
            if (owner == null || owner.isDead) {
                clearOwnerSlot(entry.getKey());
                continue;
            }
            var sources = entry.getValue();
            for (var slot : sources.entrySet()) {
                var source = slot.getValue();
                if (source.finished() && sources.remove(slot.getKey(), source))
                    source.stop(CancelReason.HOST_TERMINATED);
            }
            if (sources.isEmpty()) ACTIVE_SOURCES.remove(entry.getKey(), sources);
        }
    }

    /** 所有归属下仍在播放的音源总数（诊断与开销判断用）。 */
    private static int activeSourceCount() {
        int n = 0;
        for (Map<String, ActiveSource> bySound : ACTIVE_SOURCES.values()) {
            n += bySound.size();
        }
        return n;
    }

    /** Returns the current catalog's permitted model sounds as defensive copies. */
    public static Map<String, byte[]> getSoundFiles() {
        var result = new HashMap<String, byte[]>();
        SOUND_FILES.forEach(
            (key, asset) -> {
                if (permittedSoundOwner(key) != null) result.put(
                    key,
                    asset.bytes()
                        .clone());
            });
        return Collections.unmodifiableMap(result);
    }

    // ClientCatalogSnapshot.java:40-54 and AnimatableEntity.java:257-264. The 1.7.10 registry is separate
    // from the render target, so even a cache hit must resolve through its owner's current runtime permission.
    private static ResourceLocation permittedSoundOwner(String key) {
        ResourceLocation mainId = SOUND_SOURCES.get(key);
        return mainId != null && ClientModelAccess.permitsRuntimeContent(mainId) ? mainId : null;
    }

    /** 从 "modelKey::name" 键中取音效名（无 "::" 时返回整串）。 */
    private static String namePartOf(String key) {
        int idx = key.indexOf("::");
        return idx >= 0 ? key.substring(idx + 2) : key;
    }

    /**
     * Explicit prefetch for callers that need a sound before its model is drawn. Normal render requests
     * populate the same assets from the target read, as in ModelRenderTargetLoader.java:435-446.
     * TargetSoundResources.java:54-69 only accesses declared sounds. Do not mark an absent declaration
     * as prefetched: its owner may still be publishing the catalog.
     */
    public static void prefetchModelSounds(ResourceLocation mainId) {
        if (mainId == null || !ClientModelAccess.permitsRuntimeContent(mainId)
            || !ClientModelManager.hasReloadableClientCache(mainId)
            || SOUND_SOURCES.entrySet()
                .stream()
                .noneMatch(entry -> mainId.equals(entry.getValue()) && !SOUND_FILES.containsKey(entry.getKey()))
            || !PREFETCHED.add(mainId)) {
            return;
        }
        ThreadTools.THREAD_POOL.submit(() -> {
            try {
                RawYsmModel raw = ClientModelManager.loadRawModelFromCache(mainId);
                if (raw == null) {
                    PREFETCHED.remove(mainId);
                }
            } catch (Throwable failure) {
                PREFETCHED.remove(mainId);
                ysmu.LOG.warn("Failed to prefetch model sounds for {}", mainId, failure);
            }
        });
    }

    /**
     * TargetSoundResources.java:95-135 binds new playback to a single representation. A playing instance can
     * finish with its own asset after replacement. New lookups must only see the replacement's declarations.
     * Called under ClientModelManager's registration lock, also held when publishing a completed cache read.
     */
    public static void retireModelSounds(ResourceLocation mainId) {
        String prefix = mainId + "::";
        PREFETCHED.remove(mainId);
        SOUND_SOURCES.entrySet()
            .removeIf(entry -> mainId.equals(entry.getValue()));
        SOUND_FILES.keySet()
            .removeIf(key -> key.startsWith(prefix));
    }

    public static void cacheModelSounds(ResourceLocation mainId, RawYsmModel raw) {
        if (raw == null || raw.soundFiles == null || raw.soundFiles.isEmpty()) return;
        new TargetSounds(raw).install(mainId);
    }

    /**
     * ModelRenderTargetLoader.java:442-446,561-564 and TargetSoundResources.java:54-69. The 1.7 cache
     * supplies whole encoded files. Carry only those references with a pending target, never the full
     * model or a copy of the media in the reusable catalog projection.
     */
    public static final class TargetSounds {

        private final String identity;
        private final Map<String, RawYsmModel.RawDataFile> files;

        public TargetSounds(RawYsmModel raw) {
            String stable = raw.properties.stableModelId;
            identity = stable == null || stable.isEmpty() ? raw.modelId : stable;
            files = raw.soundFiles;
        }

        public void install(ResourceLocation mainId) {
            // VerifiedChunkAccess.java:74-80. Bind the container while this verified registration still
            // owns the sound. A later playback must not re-resolve it through a same-id replacement.
            var remote = ClientModelManager.remoteContainer(ModelIdUtil.getParentModelId(mainId));
            // Native projector.cc:1125-1154 seeds Vorbis conversion by sorted sound ordinal.
            int ordinal = 0;
            for (String name : new TreeSet<>(files.keySet())) {
                var sf = files.get(name);
                if (sf == null || sf.data == null || sf.data.length == 0) continue;
                String key = mainId + "::" + name;
                int serial = SoundMediaGeneration.serial(identity, ++ordinal);
                SOUND_FILES.put(key, new ModelSoundAsset(identity, sf, serial, remote));
                SOUND_SOURCES.put(key, mainId);
            }
        }
    }

    /**
     * 取音效字节：先查内存缓存；未加载则从加密客户端缓存按需解密该模型并提取
     * 全部音效（一次解密，多音效共用）。正常路径下该模型首次使用时 geo/anim 懒加载
     * 已预暖（cacheModelSounds），此处仅在边缘场景（如 /ysm playsound 直接播放
     * 从未使用过的模型）触发。
     */
    static byte[] getSoundBytes(String key) {
        var sound = getSoundAsset(key);
        return sound == null ? null : sound.bytes();
    }

    static ModelSoundAsset getSoundAsset(String key) {
        ResourceLocation mainId = permittedSoundOwner(key);
        if (mainId == null) return null;
        var cached = SOUND_FILES.get(key);
        if (cached != null) return cached;
        // loadRawModelFromCache already publishes under its connection and registration checks.
        // Reinstalling the returned object here could undo a later disconnect or catalog replacement.
        ClientModelManager.loadRawModelFromCache(mainId);
        return SOUND_FILES.get(key);
    }

    /**
     * 世界边界（换维度 / 退出世界）：停掉正在播的声音并丢掉与实体绑定的播放记账，**保留**按模型登记的音效表
     * （{@link #SOUND_SOURCES} / {@link #SOUND_FILES}）。
     *
     * <p>
     * <b>为什么这里不能清登记表。</b>1.7.10 的换维度在客户端就是一次世界卸载：
     * {@code NetHandlerPlayClient.handleRespawn:988-1000} 建新 {@code WorldClient} 并调
     * {@code Minecraft.loadWorld}，后者给旧世界 post {@code WorldEvent.Unload}（{@code Minecraft.java:2249-2253}），
     * 于是 {@code CommonEventHandler#onWorldUnload} 在<em>每次换维度</em>都会跑。而登记表的生命周期是
     * <b>连接</b>而不是世界，它只在模型同步时写入（{@code OpenYsmModelSyncClient:480} 的
     * {@code registerModelSounds}，以及懒解密预暖 {@code ClientModelManager:3374} 的 {@code cacheModelSounds}），
     * 换维度之后不会再有下一次同步把它填回来：清掉即本会话永久静音，只有重新登录（新同步）才恢复。
     * 上游同样把模型音效资源挂在渲染目标上，世界卸载只退役这个世界里的 animatable
     * （{@code client/event/EntityLoadEvent.java:63-74}），资源本身不动。
     *
     * <p>
     * <b>播放记账必须清</b>：音源属于旧世界的实体，{@code SOUND_KEYFRAME_LAST_TIME} 记的是
     * 「这个持有者的这个控制器已经放过这条音效」，两者都随旧世界一起作废。
     */
    public static void stopLevelPlayback() {
        stopAll();
        // 防抖表以 model::owner::controller::sound 为键，平时只由 stopController/clearOwnerSlot 按 owner 清理；
        // 不在这里清空的话，本会话播放过的每个模型都会按「控制器 + 音效」留下一批条目直到进程结束。
        SOUND_KEYFRAME_LAST_TIME.clear();
    }

    /**
     * 清理注册的音效并停止播放。这是<b>连接边界</b>出口（断线、模型列表被同步整体替换）——按模型登记的
     * 音效表属于那些正在被丢掉的模型，所以一并作废。世界边界用 {@link #stopLevelPlayback}。
     */
    public static void clear() {
        stopLevelPlayback();
        SOUND_SOURCES.clear();
        SOUND_FILES.clear();
        PREFETCHED.clear();
        sndSystem = null;
        sndSystemSearched = false;
        sndManagerField = null;
        sndSystemField = null;
    }

    // ── Internal ──────────────────────────────────────────

    private static String sanitize(String n) {
        return n.replaceAll("[^a-zA-Z0-9._-]", "_")
            .toLowerCase(Locale.ROOT);
    }

    /**
     * Returns the SoundSystem to drive, re-reading the field vanilla owns on every
     * call.
     * <p>
     * This must not be cached blindly: {@code SoundManager.loadSoundSystem()}
     * assigns a brand new {@code SoundSystemStarterThread} on every resource reload
     * while {@code unloadSoundSystem()} only calls {@code cleanup()} and leaves the
     * field pointing at the old object. A handle cached before a reload (F3+T, a
     * resource-pack change, anything that triggers a resource reload) therefore
     * keeps accepting {@code newSource}/{@code play} into a cleaned-up library:
     * both calls succeed, nothing is logged, and no sound is ever heard again — it
     * cannot heal itself either. Re-reading the field is cheap (one reflective
     * get per call) and rebinds as soon as vanilla swaps the instance.
     */
    static Object resolveSndSystem() {
        Object current = readVanillaSndSystem();
        if (current != null) {
            if (sndSystem != null && current != sndSystem) {
                ysmu.LOG.info("[YSMU-SOUND] SoundSystem was replaced (resource reload) — rebinding");
            }
            sndSystem = current;
            return sndSystem;
        }
        // Field not readable (unexpected mapping) or temporarily null: keep using
        // whatever was resolved before rather than going silent.
        return sndSystem;
    }

    /**
     * Reads the SoundSystem instance vanilla's SoundManager currently holds, or
     * {@code null} when the reflecting fields cannot be located/read. The two
     * fields are cached on first success.
     */
    private static Object readVanillaSndSystem() {
        try {
            if (sndManagerField == null) {
                if (sndSystemSearched) return null;
                sndSystemSearched = true;
                Minecraft mc = Minecraft.getMinecraft();
                if (mc == null) return null;
                SoundHandler sh = mc.getSoundHandler();
                for (Field f : SoundHandler.class.getDeclaredFields()) {
                    if (SoundManager.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        sndManagerField = f;
                        break;
                    }
                }
                if (sndManagerField == null) return null;
            }
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null) return null;
            Object sndMgr = sndManagerField.get(mc.getSoundHandler());
            if (sndMgr == null) return null;
            if (sndSystemField == null) {
                sndSystemField = findSoundSystemField(sndMgr.getClass());
                if (sndSystemField == null) {
                    // Give up on discovery instead of rescanning on every call:
                    // this runs once per tick while any source is active.
                    sndManagerField = null;
                    return null;
                }
                sndSystemField.setAccessible(true);
            }
            return sndSystemField.get(sndMgr);
        } catch (Exception e) {
            ysmu.LOG.warn("[YSMU-SOUND] Failed to resolve SoundSystem: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Locates SoundManager's SoundSystem field: known MCP/SRG names first, then any
     * field whose declared type is a SoundSystem (class names are not obfuscated in
     * 1.7.10, so this works under either naming scheme).
     */
    private static Field findSoundSystemField(Class<?> soundManagerClass) {
        String[] names = { "field_148620_e", "sndSystem", "field_148617_c", "field_148614_b", "sndManager" };
        for (String name : names) {
            try {
                return soundManagerClass.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {}
        }
        for (Field f : soundManagerClass.getDeclaredFields()) {
            if (f.getType()
                .getName()
                .contains("SoundSystem")) {
                return f;
            }
        }
        return null;
    }

    // ---- DebugSound diagnostics ---------------------------------------------
    // Kept (unlike the temporary animation probes): paulscode's SoundSystem is the
    // only place in 1.7.10 that can answer "is this source actually playing?", and
    // the lookup chain in docs/analysis/sound-playback.md is exactly the one that
    // needed it. Both gates must be on to produce output: DebugSound (off by
    // default) and, for the active-source dump, once per 20 ticks.
    private static int probeTickCounter;
    private static final long PROBE_T0 = System.currentTimeMillis();

    /**
     * Minecraft log lines only carry second resolution, so probe lines carry
     * elapsed milliseconds and the client tick to keep intra-second ordering readable.
     */
    private static String probeStamp() {
        Minecraft mc = Minecraft.getMinecraft();
        int tick = mc != null && mc.thePlayer != null ? mc.thePlayer.ticksExisted : -1;
        return "+" + (System.currentTimeMillis() - PROBE_T0) + "ms t=" + tick;
    }

    /** Rate-limited dump of the sources still tracked as active. */
    private static void probeActiveSources() {
        if (!Config.DEBUG_SOUND) return;
        if (++probeTickCounter % 20 != 0) return;
        StringBuilder sb = new StringBuilder();
        for (var owner : ACTIVE_SOURCES.entrySet()) {
            for (var e : owner.getValue()
                .entrySet()) {
                String state = "?";
                var source = e.getValue();
                try {
                    state = String.valueOf(!source.playback.isStopped());
                } catch (Exception ignored) {}
                sb.append(owner.getKey())
                    .append('/')
                    .append(e.getKey())
                    .append("->")
                    .append(e.getValue())
                    .append('(')
                    .append(state)
                    .append(") ");
            }
        }
        ysmu.LOG.info(
            "[YSMU-SOUND-PROBE] {} owners={} active={} {}",
            probeStamp(),
            ACTIVE_SOURCES.size(),
            activeSourceCount(),
            sb.toString()
                .trim());
    }
    // ---- end DebugSound diagnostics -----------------------------------------

    /** Local assets and in-memory model audio share the same explicit codec routing. */
    private static void playOggDirect(String ownerSlot, Path path, String soundName, float volume, float pitch) {
        try {
            playAudioDirect(ownerSlot, ModelAudio.source(path), soundName, volume, pitch);
        } catch (IOException failure) {
            ysmu.LOG.warn("[YSMU-SOUND] rejected local audio {}: {}", path, failure.getMessage());
        }
    }

    private static void playOggDirect(String ownerSlot, ModelSoundAsset sound, String soundName, float volume,
        float pitch) {
        if (hasExternalBackend()) {
            var owner = sourceOwner(ownerSlot);
            if (owner == null || owner.isDead) return;
            var instance = playExternal(sound, owner, false, false, volume, pitch);
            if (instance != null && !instance.isStopped())
                activeSourcesOf(ownerSlot).put(soundName, new ActiveSource(soundName, instance));
            return;
        }
        try {
            playAudioDirect(ownerSlot, ModelAudio.source(sound), soundName, volume, pitch);
        } catch (IOException failure) {
            ysmu.LOG.warn("[YSMU-SOUND] rejected model audio '{}': {}", soundName, failure.getMessage());
        }
    }

    /** Upstream CustomSoundInstance uses the selected decoder stream; ICodec is the 1.7.10 host equivalent. */
    private static void playAudioDirect(String ownerSlot, ModelAudio.Source audio, String soundName, float volume,
        float pitch) {
        Object system = resolveSndSystem();
        Entity owner = sourceOwner(ownerSlot);
        if (system == null || owner == null || owner.isDead) return;
        if (soundName != null) stopSound(ownerSlot, soundName);
        String source = "ysm_" + sourceCounter.incrementAndGet();
        var playback = new Direct(system, source, owner, false, volume);
        try {
            system.getClass()
                .getMethod(
                    "newStreamingSource",
                    boolean.class,
                    String.class,
                    URL.class,
                    String.class,
                    boolean.class,
                    float.class,
                    float.class,
                    float.class,
                    int.class,
                    float.class)
                .invoke(
                    system,
                    false,
                    source,
                    audio.url(),
                    audio.filename(),
                    false,
                    (float) owner.posX,
                    (float) owner.posY,
                    (float) owner.posZ,
                    2,
                    16f);
            system.getClass()
                .getMethod("setPitch", String.class, float.class)
                .invoke(system, source, pitch);
            system.getClass()
                .getMethod("setVolume", String.class, float.class)
                .invoke(system, source, playback.effectiveVolume());
            system.getClass()
                .getMethod("play", String.class)
                .invoke(system, source);
            if (soundName != null) activeSourcesOf(ownerSlot).put(soundName, new ActiveSource(source, playback));
            if (Config.DEBUG_SOUND)
                ysmu.LOG.info("[YSMU-SOUND] playing '{}' as {} codec={}", soundName, source, audio.filename());
        } catch (Exception failure) {
            playback.stop();
            ysmu.LOG.warn("[YSMU-SOUND] Failed to play '{}': {}", soundName, failure.getMessage());
        }
    }
}
