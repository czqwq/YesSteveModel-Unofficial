package com.fox.ysmu.client.audio;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;

import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.ISound;
import net.minecraft.client.audio.MovingSound;
import net.minecraft.client.audio.SoundCategory;
import net.minecraft.entity.Entity;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.compat.LocalAssetProvider;
import com.fox.ysmu.expression.host.ModelSoundId;

import paulscode.sound.SoundSystem;
import software.bernie.geckolib3.core.molang.MolangStringPool;

/** SoundFunction:70-123 / SoundInstanceManager:23-108 adapted to the 1.7.10 audio backend. */
public final class MolangSoundPlayback {

    private static final Map<Object, SoundInstanceRegistry> MANAGERS = new HashMap<>();
    private static final Map<Object, ResourceLocation> OWNER_MODELS = new HashMap<>();
    private static final Map<Object, Set<Object>> OWNER_MANAGERS = new HashMap<>();

    /**
     * Upstream replaces the owner's resource contexts on model unload; the shared 1.7 renderer must do it explicitly.
     */
    static void bindOwner(Object owner, ResourceLocation model) {
        drainClear();
        if (owner == null) return;
        if (OWNER_MODELS.containsKey(owner) && !Objects.equals(OWNER_MODELS.get(owner), model)) {
            releaseOwner(owner);
        }
        OWNER_MODELS.put(owner, model);
    }

    public static void releaseOwner(Object owner) {
        Set<Object> managers = OWNER_MANAGERS.remove(owner);
        if (managers != null) new ArrayList<>(managers).forEach(MolangSoundPlayback::stopAll);
        stopAll(owner);
        OWNER_MODELS.remove(owner);
    }

    private static final List<SoundInstanceRegistry.Instance> SOURCES = new ArrayList<>();

    static void forEachDirect(Consumer<Direct> action) {
        for (var instance : SOURCES) {
            if (instance instanceof Direct direct) action.accept(direct);
        }
    }

    private MolangSoundPlayback() {}

    public static boolean play(Object manager, Entity owner, boolean ui, int id, String name, ResourceLocation model,
        int mode, float volume, float pitch) {
        return play(manager, owner, ui, legacyId(id), name, model, mode, volume, pitch);
    }

    public static boolean play(Object manager, Entity owner, boolean ui, ModelSoundId id, String name,
        ResourceLocation model, int mode, float volume, float pitch) {
        drainClear();
        if (manager == null || (!ui && owner == null) || !id.playable() || name == null || name.isBlank()) return false;
        // SoundInstanceManager.java:39-65 resolves the asset before force can retire an existing playback.
        boolean namespaced = name.contains(":");
        var event = namespaced ? YSMSoundManager.parseSoundEvent(name) : null;
        var asset = namespaced || model == null ? null : YSMSoundManager.getSoundAsset(model + "::" + name);
        if (event == null && asset == null) return false;
        var context = MolangSoundContext.current();
        // An on_exit/on_entry pair may stop and play in the very same scope. Bind the token at playback.
        Object soundOwner = context == null ? owner : context.owner();
        if (soundOwner != null && soundOwner != manager && OWNER_MODELS.containsKey(soundOwner))
            OWNER_MANAGERS.computeIfAbsent(soundOwner, key -> new HashSet<>())
                .add(manager);
        return MANAGERS.computeIfAbsent(manager, key -> new SoundInstanceRegistry())
            .play(id, (mode & 1) != 0, () -> create(owner, ui, event, asset, (mode & 4) != 0, volume, pitch));
    }

    private static ModelSoundId legacyId(int value) {
        // Old public overloads accept negative numeric IDs and positive string pool handles.
        var text = MolangStringPool.get(value);
        return text != null ? ModelSoundId.string(text) : new ModelSoundId.Numeric(Math.abs(value));
    }

    public static boolean stop(Object manager, int id) {
        return stop(manager, legacyId(id));
    }

    public static boolean stop(Object manager, ModelSoundId id) {
        SoundInstanceRegistry registry = MANAGERS.get(manager);
        return registry != null && registry.stop(id);
    }

    public static void stopAll(Object manager) {
        SoundInstanceRegistry registry = MANAGERS.remove(manager);
        if (registry == null) return;
        registry.stopAll();
        OWNER_MANAGERS.values()
            .forEach(tokens -> tokens.remove(manager));
    }

    private static final AtomicLong CLEAR_GENERATION = new AtomicLong();
    private static long appliedClearGeneration;

    /** May be called by Netty: publish a fence, then drain only on the client thread. */
    public static void clear() {
        CLEAR_GENERATION.incrementAndGet();
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null) mc.func_152344_a(MolangSoundPlayback::drainClear);
    }

    private static void drainClear() {
        long generation = CLEAR_GENERATION.get();
        if (generation == appliedClearGeneration) return;
        appliedClearGeneration = generation;
        var retired = new ArrayList<>(MANAGERS.values());
        MANAGERS.clear();
        retired.forEach(SoundInstanceRegistry::stopAll);
        OWNER_MANAGERS.clear();
        OWNER_MODELS.clear();
        SOURCES.clear();
    }

    public static void tick() {
        drainClear();
        for (Object owner : new ArrayList<>(OWNER_MODELS.keySet())) {
            if (owner instanceof Entity entity
                && (entity.isDead || entity.worldObj != Minecraft.getMinecraft().theWorld)) {
                releaseOwner(owner);
            }
        }
        SOURCES.removeIf(instance -> {
            if (finished(instance)) {
                instance.stop();
                return true;
            }
            return false;
        });
        MANAGERS.values()
            .forEach(SoundInstanceRegistry::trim);
        MANAGERS.values()
            .removeIf(SoundInstanceRegistry::isEmpty);
        OWNER_MANAGERS.values()
            .removeIf(tokens -> {
                tokens.retainAll(MANAGERS.keySet());
                return tokens.isEmpty();
            });
    }

    static boolean finished(SoundInstanceRegistry.Instance instance) {
        if (instance instanceof Direct direct) direct.tick();
        if (instance instanceof Vanilla vanilla) vanilla.tick(
            sound -> Minecraft.getMinecraft()
                .getSoundHandler()
                .isSoundPlaying(sound));
        return instance.isStopped();
    }

    private static SoundInstanceRegistry.Instance create(Entity owner, boolean ui, ResourceLocation event,
        ModelSoundAsset asset, boolean loop, float volume, float pitch) {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null) return null;
            if (event != null) {
                var handler = mc.getSoundHandler();
                var location = YSMSoundManager.registeredSound(handler, event);
                if (location == null) {
                    Path local = LocalAssetProvider.resolveSound(event.toString());
                    return local == null ? null
                        : direct(owner, ui, loop, volume, pitch, ModelAudio.source(Files.readAllBytes(local)));
                }
                Vanilla instance = new Vanilla(location, owner, ui, loop, volume, pitch);
                if (instance.isStopped()) return null;
                handler.playSound(instance);
                SOURCES.add(instance);
                return instance;
            }
            if (YSMSoundManager.hasExternalBackend())
                return YSMSoundManager.playExternal(asset, owner, ui, loop, volume, pitch);
            return direct(owner, ui, loop, volume, pitch, ModelAudio.source(asset));
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static Direct direct(Entity owner, boolean ui, boolean loop, float volume, float pitch,
        ModelAudio.Source audio) throws Exception {
        Object system = YSMSoundManager.resolveSndSystem();
        if (system == null) return null;
        String source = "ysm_molang_" + UUID.randomUUID();
        // 1.7.10 has no relative ISound flag; UI NONE attenuation follows the listener only for centering.
        Entity position = ui ? Minecraft.getMinecraft().thePlayer : owner;
        URL url = audio.url();
        Direct instance = new Direct(system, source, owner, ui, volume);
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
                    url,
                    audio.filename(),
                    loop,
                    position == null ? 0f : (float) position.posX,
                    position == null ? 0f : (float) position.posY,
                    position == null ? 0f : (float) position.posZ,
                    ui ? 0 : 2,
                    16f * Math.max(1f, volume));
            system.getClass()
                .getMethod("setVolume", String.class, float.class)
                .invoke(system, source, instance.effectiveVolume());
            system.getClass()
                .getMethod("setPitch", String.class, float.class)
                .invoke(system, source, pitch);
            system.getClass()
                .getMethod("play", String.class)
                .invoke(system, source);
        } catch (Exception failure) {
            instance.stop();
            throw failure;
        }
        SOURCES.add(instance);
        return instance;
    }

    /** Shared with legacy keyframe/command playback. SoundSystem owns a source until explicit removal. */
    static final class Direct implements SoundInstanceRegistry.Instance {

        final Object system;
        final String source;
        final Entity owner;
        final boolean ui;
        final float configuredVolume;
        volatile boolean stopped;
        // SoundSystem processes play asynchronously; vanilla SoundManager:397 grants 20 ticks too.
        int startupTicks = 20;

        Direct(Object system, String source, Entity owner, boolean ui, float configuredVolume) {
            this.system = system;
            this.source = source;
            this.owner = owner;
            this.ui = ui;
            this.configuredVolume = configuredVolume;
        }

        void setPaused(boolean paused) {
            if (stopped || !(system instanceof SoundSystem current) || current != YSMSoundManager.resolveSndSystem())
                return;
            // SoundManager.java:436-463 queues these in order, even when both arrive within one tick.
            if (paused) current.pause(source);
            else current.play(source);
        }

        float effectiveVolume() {
            // Master gain is already applied by SoundSystem (SoundManager:119,148-151).
            // Upstream MinecraftSoundInstance:16 uses PLAYERS; 1.7.10 also has that category. The configured
            // model-sound percentage multiplies on top, exactly as upstream MinecraftSoundInstance:25 does.
            return Math.max(
                0f,
                Math.min(
                    1f,
                    configuredVolume * YSMSoundManager.volumeScale()
                        * Minecraft.getMinecraft().gameSettings.getSoundLevel(SoundCategory.PLAYERS)));
        }

        void tick() {
            if (startupTicks > 0) startupTicks--;
            if (owner != null && (owner.isDead || (!ui && owner.worldObj != Minecraft.getMinecraft().theWorld))) {
                stop();
                return;
            }
            try {
                if (system != YSMSoundManager.resolveSndSystem()) {
                    stop();
                    return;
                }
                system.getClass()
                    .getMethod("setVolume", String.class, float.class)
                    .invoke(system, source, effectiveVolume());
                Entity position = ui ? Minecraft.getMinecraft().thePlayer : owner;
                if (position != null) system.getClass()
                    .getMethod("setPosition", String.class, float.class, float.class, float.class)
                    .invoke(system, source, (float) position.posX, (float) position.posY, (float) position.posZ);
            } catch (Exception ignored) {
                stop();
            }
        }

        @Override
        public boolean isStopped() {
            if (stopped) return true;
            if (startupTicks > 0) return false;
            // Host SoundManager.java:530-549 overrides playing in a non-public nested class.
            // Reflecting on getClass() makes that public override inaccessible and falsely stops every long clip.
            try {
                return !YSMSoundManager.directSourceAlive((SoundSystem) system, source);
            } catch (Exception ignored) {
                return true;
            }
        }

        @Override
        public void stop() {
            if (stopped) return;
            stopped = true;
            try {
                system.getClass()
                    .getMethod("stop", String.class)
                    .invoke(system, source);
                system.getClass()
                    .getMethod("removeSource", String.class)
                    .invoke(system, source);
            } catch (Exception ignored) {}
        }
    }

    static final class Vanilla extends MovingSound implements SoundInstanceRegistry.Instance {

        final Entity owner;
        final boolean ui;
        final float configuredVolume;
        int startupTicks = 20;

        Vanilla(ResourceLocation name, Entity owner, boolean ui, boolean loop, float volume, float pitch) {
            super(name);
            this.owner = owner;
            this.ui = ui;
            this.repeat = loop;
            this.configuredVolume = volume;
            this.field_147663_c = pitch;
            if (ui) this.field_147666_i = ISound.AttenuationType.NONE;
            update();
        }

        // MinecraftSoundInstance.java:92-107. In 1.7.10 a rejected sound never receives MovingSound.update().
        // Advance the host's 20-tick start grace from the client tick (SoundManager.java:245-250,397-408).
        void tick(Predicate<ISound> playing) {
            if (donePlaying) return;
            if (startupTicks > 0) startupTicks--;
            if (startupTicks == 0 && !playing.test(this)) donePlaying = true;
        }

        @Override
        public void update() {
            // MinecraftSoundInstance.java:35-48 applies the current setting to the original author volume.
            volume = configuredVolume * YSMSoundManager.volumeScale();
            if (owner != null && (owner.isDead || (!ui && owner.worldObj != Minecraft.getMinecraft().theWorld))) {
                stop();
                return;
            }
            Entity position = ui ? Minecraft.getMinecraft().thePlayer : owner;
            if (position != null) {
                xPosF = (float) position.posX;
                yPosF = (float) position.posY;
                zPosF = (float) position.posZ;
            }
        }

        @Override
        public boolean isStopped() {
            return donePlaying;
        }

        @Override
        public void stop() {
            if (donePlaying) return;
            // MinecraftSoundInstance.java:79-89. A legacy owner may be cleared from the network thread.
            Minecraft mc = Minecraft.getMinecraft();
            mc.func_152344_a(() -> {
                if (donePlaying) return;
                donePlaying = true;
                mc.getSoundHandler()
                    .stopSound(this);
            });
        }
    }
}
