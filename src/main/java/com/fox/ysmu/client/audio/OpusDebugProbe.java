package com.fox.ysmu.client.audio;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityOtherPlayerMP;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.ysmu;
import com.mojang.authlib.GameProfile;

import paulscode.sound.Library;
import paulscode.sound.SoundSystem;
import paulscode.sound.SoundSystemConfig;
import paulscode.sound.Source;

/** Actual SoundSystem/OpenAL acceptance, inert outside explicitly requested Debug Capture. */
public final class OpusDebugProbe {

    private final Object a = new Object(), b = new Object(), ui = new Object();
    private EntityOtherPlayerMP remote;
    private int phase;
    private long since;
    private int passed;
    private boolean done;
    private String aSource, bSource, uiSource;
    private ResourceLocation model;
    private final Minecraft mc = Minecraft.getMinecraft();

    public static boolean enabled() {
        return "1".equals(System.getenv("YSMU_DEBUG_OPUS"));
    }

    /** Returns true when the normal model capture may continue. */
    public boolean tick(ResourceLocation modelId) {
        if (done) return true;
        model = modelId;
        try {
            switch (phase) {
                case 0 -> {
                    check(
                        YSMSoundManager.getSoundBytes(model + "::probe") != null,
                        "Opus bytes loaded from actual synced MXC cache");
                    remote = new EntityOtherPlayerMP(mc.theWorld, new GameProfile(UUID.randomUUID(), "OpusCapture"));
                    remote.setPosition(mc.thePlayer.posX + 5, mc.thePlayer.posY, mc.thePlayer.posZ);
                    // This isolated sound holder must not be rendered as a different default model: that would
                    // legitimately replace its resource context and stop its sounds before the playback check.
                    MolangSoundPlayback.bindOwner(mc.thePlayer, model);
                    MolangSoundPlayback.bindOwner(remote, model);
                    check(play(a, false, 4), "start local looping Opus");
                    check(play(b, false, 4), "start remote looping Opus with same id");
                    check(play(ui, true, 4), "start GUI looping Opus");
                    YSMSoundManager.playSound(mc.thePlayer, "probe", model, 0.2f, 1);
                    next();
                }
                case 1 -> {
                    if (!elapsed(500)) return false;
                    Map<String, Source> sources = sources();
                    for (var entry : sources.entrySet()) {
                        Source source = entry.getValue();
                        if (!entry.getKey()
                            .startsWith("ysm_molang_")) continue;
                        if (source.attModel == 0) uiSource = entry.getKey();
                        else if (Math.abs(source.position.x - remote.posX) < 0.1) bSource = entry.getKey();
                        else aSource = entry.getKey();
                    }
                    if (!(live(aSource) && live(bSource) && live(uiSource)) && !elapsed(5000)) return false;
                    for (var entry : sources.entrySet()) if (entry.getKey()
                        .startsWith("ysm_")) {
                            Source source = entry.getValue();
                            ysmu.LOG.info(
                                "[YSMU-DEBUG][OPUS] source={} type={} loop={} playing={} stopped={} paused={} pos={},{},{}",
                                entry.getKey(),
                                source.getClass()
                                    .getName(),
                                source.toLoop,
                                source.playing(),
                                source.stopped(),
                                source.paused(),
                                source.position.x,
                                source.position.y,
                                source.position.z);
                        }
                    check(live(aSource) && live(bSource) && live(uiSource), "three OpenAL sources actually playing");
                    Field codec = Source.class.getDeclaredField("codec");
                    codec.setAccessible(true);
                    check(
                        codec.get(sources.get(aSource)) instanceof CodecOpus
                            && ((CodecOpus) codec.get(sources.get(aSource))).initialized(),
                        "OpenAL streaming source initialized CodecOpus");
                    check(
                        sources.values()
                            .stream()
                            .anyMatch(
                                s -> s.sourcename.startsWith("ysm_") && !s.sourcename.startsWith("ysm_molang_")
                                    && s.playing()),
                        "legacy model sound entry actually playing");
                    next();
                }
                case 2 -> {
                    if (!elapsed(2500)) return false;
                    boolean rewound = looped(aSource) && looped(bSource) && looped(uiSource);
                    boolean retired = !YSMSoundManager.activeSoundNamesOf(YSMSoundManager.ownerKey(mc.thePlayer))
                        .contains("probe") && sources().keySet()
                            .stream()
                            .noneMatch(name -> name.startsWith("ysm_") && !name.startsWith("ysm_molang_"));
                    boolean reused = CodecOpus.retainedPcmBytes() >= 54576 * 2 && CodecOpus.modelCapacity()
                        .decodedBytes() >= 54576 * 2;
                    if ((!rewound || !retired || !reused) && !elapsed(5000)) return false;
                    diagnose(aSource);
                    diagnose(bSource);
                    diagnose(uiSource);
                    check(rewound, "three loop sources play at least three complete passes and stay active");
                    check(retired, "legacy one-shot retires both its registry entry and SoundSystem source");
                    check(reused, "current loop borrows retained model PCM");
                    check(!play(b, false, 4), "busy id rejected without replacement");
                    check(MolangSoundPlayback.stop(a, -71), "selective stop accepts local id");
                    check(play(b, false, 5), "replacement creates a new Opus instance");
                    MolangSoundPlayback.stopAll(ui);
                    remote.setPosition(remote.posX + 4, remote.posY, remote.posZ);
                    next();
                }
                case 3 -> {
                    if (!elapsed(400)) return false;
                    Map<String, Source> sources = sources();
                    boolean removed = !sources.containsKey(aSource) && !sources.containsKey(uiSource)
                        && !sources.containsKey(bSource);
                    long remoteCount = sources.values()
                        .stream()
                        .filter(
                            s -> s.sourcename.startsWith("ysm_molang_") && s.playing()
                                && Math.abs(s.position.x - remote.posX) < 0.1)
                        .count();
                    // SoundSystem commands are asynchronous. Await the actual source and position, rather than
                    // treating a single 400ms snapshot (possibly at a loop boundary) as terminal.
                    if ((!removed || remoteCount != 1) && !elapsed(5000)) return false;
                    for (String name : sources.keySet()) if (name.startsWith("ysm_molang_")) diagnose(name);
                    check(removed, "stop and replacement remove only their old sources");
                    check(remoteCount == 1, "remote replacement remains playing and follows its owner");
                    remote.setDead();
                    next();
                }
                case 4 -> {
                    if (!elapsed(400)) return false;
                    check(
                        sources().keySet()
                            .stream()
                            .noneMatch(s -> s.startsWith("ysm_molang_")),
                        "owner removal releases remaining loop source");
                    check(play(a, false, 0), "start one-shot Opus after cleanup");
                    next();
                }
                case 5 -> {
                    if (!elapsed(2500)) return false;
                    check(
                        sources().keySet()
                            .stream()
                            .noneMatch(s -> s.startsWith("ysm_molang_")),
                        "one-shot reaches EOF and source is removed");
                    check(play(a, false, 4), "start loop for host controls");
                    next();
                }
                case 6 -> {
                    aSource = sources().values()
                        .stream()
                        .filter(s -> s.sourcename.startsWith("ysm_molang_") && s.playing())
                        .map(s -> s.sourcename)
                        .findFirst()
                        .orElse(null);
                    if (aSource == null && !elapsed(5000)) return false;
                    check(aSource != null, "model source is playing before host pause");
                    mc.getSoundHandler()
                        .pauseSounds();
                    next();
                }
                case 7 -> {
                    Source source = sources().get(aSource);
                    boolean paused = source != null && source.paused();
                    if (!paused && !elapsed(5000)) return false;
                    check(paused, "host pause reaches the direct model stream");
                    mc.getSoundHandler()
                        .resumeSounds();
                    next();
                }
                case 8 -> {
                    if (!live(aSource) && !elapsed(5000)) return false;
                    check(live(aSource), "host resume continues the same model source");
                    mc.getSoundHandler()
                        .stopSounds();
                    next();
                }
                case 9 -> {
                    boolean removed = !sources().containsKey(aSource);
                    if (!removed && !elapsed(5000)) return false;
                    check(removed, "host stop removes the direct model source");
                    check(play(a, false, 4), "start loop before global clear");
                    next();
                }
                case 10 -> {
                    if (!elapsed(400)) return false;
                    MolangSoundPlayback.clear();
                    next();
                }
                case 11 -> {
                    if (!elapsed(400)) return false;
                    boolean removed = sources().keySet()
                        .stream()
                        .noneMatch(s -> s.startsWith("ysm_molang_"));
                    var usage = CodecOpus.modelCapacity();
                    boolean idle = usage.active() == 0 && usage.preparing() == 0
                        && usage.encodedBytes() == 0
                        && usage.decodedBytes() == 0;
                    if ((!removed || !idle) && !elapsed(5000)) return false;
                    check(removed, "reload/disconnect clear releases Opus sources");
                    check(idle, "all live model audio reservations released after clear " + usage);
                    cleanup();
                    done = true;
                    ysmu.LOG.info("[YSMU-DEBUG][OPUS] RESULT pass={} fail=0", passed);
                }
                default -> throw new IllegalStateException();
            }
        } catch (Exception | AssertionError failure) {
            cleanup();
            done = true;
            ysmu.LOG.error("[YSMU-DEBUG][OPUS] RESULT pass=" + passed + " fail=1", failure);
        }
        return done;
    }

    private boolean play(Object manager, boolean gui, int mode) {
        return MolangSoundPlayback
            .play(manager, manager == b ? remote : mc.thePlayer, gui, -71, "probe", model, mode, 0.2f, 1);
    }

    private void next() {
        phase++;
        since = System.nanoTime();
    }

    private boolean elapsed(long ms) {
        return (System.nanoTime() - since) / 1_000_000 >= ms;
    }

    private boolean live(String name) {
        try {
            Source source = name == null ? null : sources().get(name);
            return source != null && source.playing();
        } catch (Exception failure) {
            return false;
        }
    }

    static void diagnose(String name) throws Exception {
        Source source = sources().get(name);
        if (source == null) {
            ysmu.LOG.info("[YSMU-DEBUG][OPUS] loop source={} removed", name);
            return;
        }
        Field field = Source.class.getDeclaredField("codec");
        field.setAccessible(true);
        if (!(field.get(source) instanceof CodecOpus codec)) return;
        ysmu.LOG.info(
            "[YSMU-DEBUG][OPUS] loop source={} active={} playing={} stopped={} paused={} preload={} loop={} initializes={} frames={} eof={}",
            name,
            source.active(),
            source.playing(),
            source.stopped(),
            source.paused(),
            source.preLoad,
            source.toLoop,
            codec.initializations(),
            codec.framesRead(),
            codec.endOfStream());
    }

    private boolean looped(String name) throws Exception {
        Source source = sources().get(name);
        if (source == null || !source.toLoop || !source.active() || source.stopped()) return false;
        Field field = Source.class.getDeclaredField("codec");
        field.setAccessible(true);
        if (!(field.get(source) instanceof CodecOpus codec)) return false;
        return codec.initializations() >= 3 && codec.framesRead() >= 3 * 54576;
    }

    private static Map<String, Source> sources() throws Exception {
        SoundSystem system = (SoundSystem) YSMSoundManager.resolveSndSystem();
        Field field = SoundSystem.class.getDeclaredField("soundLibrary");
        field.setAccessible(true);
        synchronized (SoundSystemConfig.THREAD_SYNC) {
            Library library = (Library) field.get(system);
            return new HashMap<>(library.getSources());
        }
    }

    private void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        passed++;
        ysmu.LOG.info("[YSMU-DEBUG][OPUS] PASS {}", label);
    }

    private void cleanup() {
        if (phase == 7) mc.getSoundHandler()
            .resumeSounds();
        MolangSoundPlayback.stopAll(a);
        MolangSoundPlayback.stopAll(b);
        MolangSoundPlayback.stopAll(ui);
        YSMSoundManager.stopAll(YSMSoundManager.ownerKey(mc.thePlayer));
        if (remote != null) remote.setDead();
    }
}
