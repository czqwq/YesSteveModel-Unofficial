package com.fox.ysmu.client.audio;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.client.audio.SoundCategory;
import net.minecraft.client.audio.SoundEventAccessorComposite;
import net.minecraft.client.audio.SoundRegistry;
import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.api.client.audio.AudioBackend;
import com.fox.ysmu.api.client.audio.AudioBackend.CancelReason;
import com.fox.ysmu.api.client.audio.AudioBackend.Control;
import com.fox.ysmu.api.client.audio.AudioBackend.PlaybackRequest;
import com.fox.ysmu.api.client.audio.AudioBackend.Terminal;
import com.fox.ysmu.api.client.audio.AudioBackends;
import com.fox.ysmu.client.ClientModelAccess;
import com.fox.ysmu.expression.host.ModelSoundId;
import com.fox.ysmu.model.resource.RawSoundFile;
import com.fox.ysmu.model.resource.SyncPlayerUpdates;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.mxc.MxcModelReader;
import com.fox.ysmu.model.resource.mxc.PortReviewCheck;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;
import com.fox.ysmu.model.storage.RemoteUsageCheck;
import com.fox.ysmu.nativebridge.NativeCacheIndex;

public final class ExternalAudioCheck {

    private static int checks;
    private static final Control WORLD = new Control(0.7f, 0.6f, 1.2f, 1, 2, 3, false, false, false);
    private static final Control GUI = new Control(1f, 0.2f, 0.5f, 6, 5, 4, true, true, true);

    public static void main(String[] args) throws Exception {
        byte[] mono = Files.readAllBytes(Path.of("tmp/opus-fixtures/mono.ogg"));
        var model = MxcModelReader.read(PortReviewCheck.opusContainer(mono));
        var file = (RawSoundFile) model.soundFiles.get("probe");
        check(file.chunks.equals(List.of(new RawSoundFile.Chunk(5, mono.length - 47))), "original blob id and size");
        model.properties.individualExtraPlayerUpdate = false;
        model.properties.individualShadowPlayerUpdate = true;
        model.properties.hasRoamingDeclaration = true;
        model.properties.roamingFields = List.of("item");
        byte[] wire;
        try (var encoded = YSMBinarySerializer.serialize(model, 32, true)) {
            wire = encoded.toArray();
        }
        check(SyncPlayerUpdates.flags(wire) == (1 | 12 | 16 | 32 | 64),
            "independent flags and physics, sound and roaming sections");
        var asset = new ModelSoundAsset(file, 0);
        var prepared = asset.prepare(Runnable::run).join();
        try (var decoder = new YSMBinaryDeserializer(wire, 32)) {
            var synced = decoder.deserializeKeepOpen();
            check(synced.mainEntity.physics != null, "physics preserved");
            check(synced.properties.hasRoamingDeclaration && synced.properties.roamingFields.equals(List.of("item")),
                "roaming declaration preserved after sound");
            check(!synced.properties.individualExtraPlayerUpdate && synced.properties.individualShadowPlayerUpdate,
                "update overrides preserved");
            var downloaded = (RawSoundFile) synced.soundFiles.get("probe");
            check(downloaded.chunks.equals(file.chunks) && Arrays.equals(downloaded.data, mono), "sound preserved");
            var media = new ModelSoundAsset(downloaded, 0).prepare(Runnable::run).join().media();
            check(Arrays.equals(media.identity(), prepared.media().identity()), "media identity survives sync");
        }
        byte[] malformed = wire.clone();
        int soundEnd = SyncPlayerUpdates.payloadOffset(wire, SyncPlayerUpdates.flags(wire) & ~64);
        malformed[soundEnd - 1] = 127;
        var badModel = MxcModelReader.read(PortReviewCheck.opusContainer(mono));
        badModel.soundFiles.put("probe", new RawDataFile("", mono));
        expect(IllegalArgumentException.class, () -> SyncPlayerUpdates.apply(badModel, SyncPlayerUpdates.flags(malformed),
            malformed), "invalid wire chunk sizes rejected");
        verifyCursor(prepared, mono);
        verifyLifetime(asset);
        verifyFailures(asset);
        verifySoundIds(asset);
        verifySoundEvents();
        verifySoundAccess(mono);
        verifyCapacity(asset);
        verifyRetirement(asset);
        verifyPreparation(mono);
        for (String fixture : List.of("vorbis.ogg", "stereo.ogg")) {
            var raw = new RawDataFile("", Files.readAllBytes(Path.of("tmp/opus-fixtures", fixture)));
            var converted = new ModelSoundAsset(raw, 123).prepare(Runnable::run).join();
            check(converted.media().sampleRate() == 48000 && converted.media().frames() > 0
                && converted.media().firstPage().remaining() == 47 && !converted.media().chunkSizes().isEmpty(),
                "legacy conversion " + fixture);
        }
        System.out.println("EXTERNAL_AUDIO_RESULT pass=" + checks + " fail=0");
    }

    private static void verifySoundEvents() {
        var original = YSMSoundManager.parseSoundEvent("minecraft:random.click");
        var translated = new ResourceLocation("compat", "random.click");
        check(new ResourceLocation("a", "foo/bar").equals(YSMSoundManager.parseSoundEvent("a:foo/bar")),
            "single character namespace preserved");
        check(new ResourceLocation("minecraft", "foo").equals(YSMSoundManager.parseSoundEvent(":foo")),
            "default sound namespace");
        check(YSMSoundManager.parseSoundEvent("bad:event:extra") == null
            && YSMSoundManager.parseSoundEvent("Bad:event") == null
            && YSMSoundManager.parseSoundEvent("mod:event with spaces") == null, "reject malformed sound events");
        var registry = new SoundRegistry();
        check(YSMSoundManager.registeredSound(original, registry::getObject, name -> translated) == null,
            "unregistered translation falls through to local assets");
        registry.registerSound(new SoundEventAccessorComposite(translated, 1, 1, SoundCategory.PLAYERS));
        check(translated.equals(YSMSoundManager.registeredSound(original, registry::getObject, name -> translated)),
            "translated event found in the host registry");
        registry.registerSound(new SoundEventAccessorComposite(original, 1, 1, SoundCategory.PLAYERS));
        check(original.equals(YSMSoundManager.registeredSound(original, registry::getObject, name -> {
            throw new AssertionError("a registered sound must not be translated");
        })), "original event wins");
        double saved = Config.SOUND_VOLUME;
        try {
            Config.SOUND_VOLUME = 50;
            var sound = new MolangSoundPlayback.Vanilla(original, null, false, true, 0.75f, 1.25f);
            check(sound.getVolume() == 0.375f && sound.getPitch() == 1.25f && sound.canRepeat(),
                "event starts with author controls");
            Config.SOUND_VOLUME = 25;
            for (int i = 0; i < 30; i++) sound.update();
            check(sound.getVolume() == 0.1875f, "event volume follows setting without compounding");
            for (int i = 0; i < 19; i++) sound.tick(ignored -> false);
            check(!sound.isStopped(), "moving sound updates do not consume the host start grace");
            sound.tick(playing -> playing == sound);
            check(!sound.isStopped(), "host still owns the channel");
            sound.tick(ignored -> false);
            check(sound.isStopped(), "host released the channel");
            var slots = new SoundInstanceRegistry();
            var id = ModelSoundId.string("event");
            var rejected = new MolangSoundPlayback.Vanilla(original, null, false, false, 1f, 1f);
            check(slots.play(id, false, () -> rejected), "host submission occupies the named slot");
            for (int i = 0; i < 20; i++) rejected.tick(ignored -> false);
            slots.trim();
            check(slots.isEmpty() && rejected.isStopped(), "rejected event retires without moving sound callbacks");
        } finally {
            Config.SOUND_VOLUME = saved;
        }
    }

    private static void verifySoundAccess(byte[] mono) {
        var id = new ResourceLocation("ysmu", "audio_grant/main");
        var model = new RawYsmModel();
        model.modelId = "audio_grant";
        model.soundFiles.put("probe", new RawDataFile("", mono));
        String key = id + "::probe";
        try {
            YSMSoundManager.cacheModelSounds(id, model);
            ClientModelAccess.update(List.of(model.modelId), List.of(), false);
            check(YSMSoundManager.getSoundAsset(key) != null, "selection lock still permits runtime audio");
            ClientModelAccess.update(List.of(model.modelId), List.of(), true);
            check(YSMSoundManager.getSoundAsset(key) == null && !YSMSoundManager.getSoundFiles().containsKey(key),
                "strict publication retires cached sound access and listing");
            ClientModelAccess.update(List.of(model.modelId), List.of(model.modelId), true);
            check(YSMSoundManager.getSoundAsset(key) != null && YSMSoundManager.getSoundFiles().containsKey(key),
                "restored grant exposes the same sound");
        } finally {
            ClientModelAccess.clear();
            YSMSoundManager.retireModelSounds(id);
        }
    }

    /** ClientAudioRuntimeIntegrationTest.java:734-788. Record use only when the receiver gets a chunk. */
    public static void checkRemoteDelivery(NativeCacheIndex probe) throws Exception {
        String identity = "o:deca:f";
        var cursor = new AudioChunkCursor(List.of(ByteBuffer.allocate(1)), null, null, identity);
        try {
            expect(IllegalArgumentException.class, () -> cursor.request(1), "invalid index refused");
            RemoteUsageCheck.awaitBatch(probe);
            check(probe.readUsage(identity) < 0, "opening a cursor and failing a request preserve usage");
            try (var chunk = cursor.request(0).join()) {
                check(chunk.data().remaining() == 1, "accepted chunk transferred");
            }
            RemoteUsageCheck.awaitBatch(probe);
            check(probe.readUsage(identity) > 0, "first accepted chunk records usage");
        } finally {
            cursor.close();
        }
    }

    private static void verifyCursor(ModelSoundAsset.Prepared prepared, byte[] mono) throws Exception {
        var media = prepared.media();
        check(media.frames() == 54576 && media.channels() == 1 && media.sampleRate() == 48000,
            "verified timeline");
        var identity = media.identity();
        identity[0] ^= 1;
        check(!Arrays.equals(identity, media.identity()) && media.firstPage().isReadOnly(), "defensive metadata");
        var cursor = prepared.open();
        expect(IllegalArgumentException.class, () -> cursor.request(1), "sequential access");
        expect(IllegalStateException.class, cursor::restart, "early restart");
        var part = cursor.request(0).join();
        check(part.index() == 0 && part.data().isReadOnly(), "read-only borrow");
        expect(IllegalStateException.class, cursor::restart, "pending borrow");
        var assembled = new ByteArrayOutputStream();
        for (var bytes : List.of(media.firstPage(), part.data())) {
            while (bytes.hasRemaining()) assembled.write(bytes.get());
        }
        check(Arrays.equals(mono, assembled.toByteArray()), "content preserved");
        part.close();
        part.close();
        expect(IllegalStateException.class, part::data, "closed token");
        var repeated = cursor.restart().request(0).toCompletableFuture().join();
        cursor.close();
        check(repeated.data().remaining() == mono.length - 47, "delivered chunk survives closure");
        repeated.close();
        expect(IllegalStateException.class, () -> cursor.request(0), "sealed cursor");
        var multi = new AudioChunkCursor(List.of(ByteBuffer.allocate(1), ByteBuffer.allocate(2), ByteBuffer.allocate(3)));
        var a = multi.request(0).join();
        var b = multi.request(1).join();
        expect(IllegalStateException.class, () -> multi.request(2), "two-token window");
        a.close();
        try (var c = multi.request(2).join()) {
            check(c.data().remaining() == 3, "held token releases its slot");
        }
        b.close();
        multi.restart().close();
    }

    private static void verifyLifetime(ModelSoundAsset asset) throws Exception {
        var accepted = new ArrayList<Handle>();
        AudioBackend backend = request -> {
            var handle = new Handle(request);
            accepted.add(handle);
            return new AudioBackend.Accepted(handle);
        };
        AudioBackends.register(backend);
        expect(IllegalStateException.class, () -> AudioBackends.register(backend), "unique registration");
        check(AudioBackends.freeze().orElseThrow() == backend, "frozen selection");
        expect(IllegalStateException.class, () -> AudioBackends.register(backend), "late registration");
        var control = new AtomicReference<>(WORLD);
        var owner = new SoundInstanceRegistry();
        try (var runtime = new ExternalAudioRuntime(backend, Runnable::run, Runnable::run)) {
            check(owner.play(ModelSoundId.numeric(3), false, () -> runtime.play(asset, control::get)), "accepted");
            runtime.maintain();
            Handle first = accepted.get(0);
            check(first.request.initialControl().equals(WORLD), "initial controls");
            control.set(GUI);
            runtime.maintain();
            check(GUI.equals(first.latest), "relative, pause, volume and location");
            check(!owner.play(ModelSoundId.numeric(3), false, () -> { throw new AssertionError("unexpected duplicate"); }), "duplicate");
            check(owner.play(ModelSoundId.numeric(3), true, () -> runtime.play(asset, control::get)), "replacement");
            check(first.cancels.equals(List.of(CancelReason.FORCE_REPLACED)), "force cancellation");
            runtime.maintain();
            Handle next = accepted.get(1);
            check(owner.stop(ModelSoundId.numeric(3)) && !owner.stop(ModelSoundId.numeric(3)), "named stop once");
            check(next.cancels.equals(List.of(CancelReason.AUTHOR_STOP)), "author stop");
            var third = runtime.play(asset, control::get);
            runtime.maintain();
            var natural = accepted.get(2);
            Thread thread = new Thread(() -> natural.terminal.complete(Terminal.completed()));
            thread.start();
            thread.join();
            check(!third.isStopped(), "worker completion waits for owner");
            runtime.maintain();
            check(third.isStopped() && natural.cancels.isEmpty(), "natural terminal");
            expect(IllegalStateException.class, natural.request.chunks()::chunkCount, "terminal closes access");
            owner.play(ModelSoundId.numeric(0), false, () -> runtime.play(asset, control::get));
            owner.play(ModelSoundId.numeric(0), false, () -> runtime.play(asset, control::get));
            runtime.maintain();
            check(!owner.stop(ModelSoundId.numeric(0)), "anonymous id cannot be individually stopped");
            owner.stopAll();
            check(accepted.get(3).cancels.equals(List.of(CancelReason.SCOPE_RETIRED))
                && accepted.get(4).cancels.equals(List.of(CancelReason.SCOPE_RETIRED)), "retirement");
            runtime.play(asset, control::get);
            runtime.maintain();
        }
        check(accepted.get(5).cancels.equals(List.of(CancelReason.RUNTIME_CLOSED)), "runtime shutdown");
        check(accepted.stream().allMatch(h -> h.sealed), "access sealed before cancellation");
    }

    private static void verifySoundIds(ModelSoundAsset asset) {
        var owner = new SoundInstanceRegistry();
        var accepted = new ArrayList<Handle>();
        try (var runtime = new ExternalAudioRuntime(request -> {
            var handle = new Handle(request);
            accepted.add(handle);
            return new AudioBackend.Accepted(handle);
        }, Runnable::run, Runnable::run)) {
            for (var id : List.of(ModelSoundId.numeric(1), ModelSoundId.string("1"), ModelSoundId.string(""))) {
                check(owner.play(id, false, () -> runtime.play(asset, () -> WORLD)), "separate id " + id);
            }
            runtime.maintain();
            check(!owner.play(ModelSoundId.numeric(-1), false, () -> runtime.play(asset, () -> WORLD)), "negative id");
            check(owner.stop(ModelSoundId.string("1")) && owner.stop(ModelSoundId.string("")), "string id stops");
            check(!owner.play(ModelSoundId.numeric(1), true, () -> null)
                && accepted.get(0).cancels.equals(List.of(CancelReason.FORCE_REPLACED)),
                "failed replacement still retires a resolved previous owner");
            check(owner.isEmpty(), "empty after replacement failure");
        }
    }

    private static void verifyFailures(ModelSoundAsset asset) {
        var requestRef = new AtomicReference<PlaybackRequest>();
        try (var rejected = new ExternalAudioRuntime(request -> {
            requestRef.set(request);
            return new AudioBackend.Rejected("test rejection");
        }, Runnable::run, Runnable::run)) {
            var instance = rejected.play(asset, () -> WORLD);
            rejected.maintain();
            check(instance.isStopped(), "rejection ends playback");
            expect(IllegalStateException.class, requestRef.get().chunks()::chunkCount, "rejected cursor");
        }
        var active = new AtomicReference<SoundInstanceRegistry.Instance>();
        var accepted = new AtomicReference<Handle>();
        try (var reentrant = new ExternalAudioRuntime(request -> {
            var handle = new Handle(request);
            accepted.set(handle);
            active.get().stop();
            return new AudioBackend.Accepted(handle);
        }, Runnable::run, Runnable::run)) {
            active.set(reentrant.play(asset, () -> WORLD));
            reentrant.maintain();
            check(accepted.get().cancels.equals(List.of(CancelReason.AUTHOR_STOP)), "stop inside acceptance");
        }
        try (var failed = new ExternalAudioRuntime(request -> {
            var handle = new Handle(request);
            handle.failControl = true;
            accepted.set(handle);
            return new AudioBackend.Accepted(handle);
        }, Runnable::run, Runnable::run)) {
            var instance = failed.play(asset, () -> WORLD);
            failed.maintain();
            check(instance.isStopped() && accepted.get().cancels.equals(List.of(CancelReason.BACKEND_FAILURE)),
                "failed control ends playback");
        }
    }

    private static void verifyCapacity(ModelSoundAsset asset) {
        var accepted = new ArrayList<Handle>();
        try (var runtime = new ExternalAudioRuntime(request -> {
            var handle = new Handle(request);
            accepted.add(handle);
            return new AudioBackend.Accepted(handle);
        }, Runnable::run, Runnable::run)) {
            for (int i = 0; i < 32; ++i) {
                if (runtime.play(asset, () -> WORLD) == null) throw new AssertionError("capacity");
            }
            check(runtime.play(asset, () -> WORLD) == null, "active limit");
            runtime.maintain();
            check(accepted.size() == 16, "owner completion budget");
            runtime.stopAll(CancelReason.SCOPE_RETIRED);
            runtime.maintain();
            check(accepted.size() == 16 && runtime.play(asset, () -> WORLD) != null, "no late start");
        }
    }

    private static void verifyPreparation(byte[] mono) {
        var tasks = new ArrayList<Runnable>();
        var legacy = new ModelSoundAsset(new RawDataFile("", mono), 42);
        var first = legacy.prepare(tasks::add);
        check(legacy.prepare(tasks::add) == first && tasks.size() == 1, "overlapping legacy preparations coalesce");
        tasks.remove(0).run();
        var prepared = first.join();
        var cursor = prepared.open();
        var second = legacy.prepare(tasks::add);
        check(second != first && tasks.size() == 1, "connection does not retain a second completed legacy stream");
        tasks.remove(0).run();
        check(Arrays.equals(second.join().media().identity(), prepared.media().identity()),
            "repeated normalization has stable media identity");
        try (var borrow = cursor.request(0).join()) {
            check(borrow.data().remaining() == prepared.media().chunkSizes().get(0), "earlier independent borrow");
        }
        cursor.close();
        var broken = new ModelSoundAsset(new RawDataFile("", new byte[5]), 0);
        var failure = broken.prepare(Runnable::run);
        check(failure.isCompletedExceptionally() && broken.prepare(tasks::add) != failure && tasks.size() == 1,
            "a rejected preparation is not stored for the lifetime of the model");
        tasks.remove(0).run();
    }

    private static void verifyRetirement(ModelSoundAsset asset) {
        var handles = new ArrayList<Handle>();
        AudioBackend backend = request -> {
            var handle = new Handle(request);
            handles.add(handle);
            return new AudioBackend.Accepted(handle);
        };
        try (var runtime = new ExternalAudioRuntime(backend, Runnable::run, ignored -> {
            throw new RejectedExecutionException("client shutting down");
        })) {
            var active = runtime.play(asset, () -> WORLD);
            runtime.maintain();
            Handle handle = handles.get(0);
            try (var delivered = handle.request.chunks().request(0).toCompletableFuture().join()) {
                active.stop(CancelReason.FORCE_REPLACED);
                check(active.isStopped() && handle.cancels.isEmpty(), "owner rejection defers cancellation");
                expect(IllegalStateException.class, handle.request.chunks()::chunkCount, "stop seals before dispatch");
                runtime.maintain();
                check(handle.cancels.equals(List.of(CancelReason.FORCE_REPLACED)),
                    "rejected finish reaches the owner inbox once");
                check(delivered.data().hasRemaining(), "delivered chunk remains valid after deferred cancellation");
            }
        }
        var pending = new ArrayList<Runnable>();
        var closing = new ExternalAudioRuntime(backend, Runnable::run, pending::add);
        var earlier = closing.play(asset, () -> WORLD);
        closing.maintain();
        earlier.stop(CancelReason.AUTHOR_STOP);
        check(pending.size() == 1 && handles.get(1).cancels.isEmpty(), "stop waiting for client owner");
        closing.close();
        check(handles.get(1).cancels.equals(List.of(CancelReason.AUTHOR_STOP)),
            "shutdown finishes a sealed playback with its first reason");
        pending.forEach(Runnable::run);
        closing.close();
        check(handles.get(1).cancels.size() == 1, "a delayed owner task cannot cancel twice");
        try (var runtime = new ExternalAudioRuntime(backend, Runnable::run, Runnable::run)) {
            for (int i = 0; i < 40; ++i) runtime.play(asset, () -> WORLD).stop();
            runtime.play(asset, () -> WORLD);
            runtime.maintain();
            check(handles.size() == 3, "cancelled preparation results do not consume the next tick budget");
        }
        var workers = new ArrayList<Runnable>();
        var late = new ExternalAudioRuntime(backend, workers::add, Runnable::run);
        late.play(new ModelSoundAsset(new RawDataFile("", asset.bytes()), 99), () -> WORLD);
        late.close();
        workers.forEach(Runnable::run);
        late.maintain();
        check(handles.size() == 3, "late worker result after close cannot start a backend");
        workers.clear();
        try (var runtime = new ExternalAudioRuntime(backend, workers::add, Runnable::run)) {
            var legacy = new ModelSoundAsset(new RawDataFile("", asset.bytes()), 99);
            var first = runtime.play(legacy, () -> WORLD);
            var second = runtime.play(legacy, () -> WORLD);
            var queued = legacy.prepare(workers::add);
            first.stop();
            check(!queued.isCancelled() && workers.size() == 1, "another playback still owns the pending conversion");
            second.stop();
            check(queued.isCancelled(), "last retirement cancels queued conversion");
            workers.remove(0).run();
            var third = runtime.play(legacy, () -> WORLD);
            workers.remove(0).run();
            runtime.maintain();
            var fourth = runtime.play(legacy, () -> WORLD);
            runtime.maintain();
            check(workers.isEmpty() && handles.size() == 5, "overlapping live players share a completed conversion");
            third.stop();
            fourth.stop();
            runtime.play(legacy, () -> WORLD);
            check(workers.size() == 1, "last release detaches the completed legacy conversion");
        }
        workers.clear();
        var reference = new AtomicReference<ExternalAudioRuntime>();
        var legacy = new ModelSoundAsset(new RawDataFile("", asset.bytes()), 99);
        var reentrant = new ExternalAudioRuntime(backend, task -> {
            workers.add(task);
            reference.get().close();
        }, Runnable::run);
        reference.set(reentrant);
        var retired = reentrant.play(legacy, () -> WORLD);
        legacy.prepare(workers::add);
        check(retired.isStopped() && workers.size() == 2, "reentrant shutdown during scheduling releases its interest");
        workers.forEach(Runnable::run);
    }

    private static final class Handle implements AudioBackend.Playback {
        final PlaybackRequest request;
        final CompletableFuture<Terminal> terminal = new CompletableFuture<>();
        final List<CancelReason> cancels = new ArrayList<>();
        boolean sealed = true;
        boolean failControl;
        Control latest;

        Handle(PlaybackRequest request) {
            this.request = request;
        }

        public void control(Control control) {
            if (failControl) throw new IllegalStateException("simulated control failure");
            latest = control;
        }

        public void cancel(CancelReason reason) {
            try {
                request.chunks().chunkCount();
                sealed = false;
            } catch (IllegalStateException expected) {}
            cancels.add(reason);
            terminal.complete(Terminal.cancelled(reason));
        }

        public CompletableFuture<Terminal> terminal() {
            return terminal;
        }
    }

    private static void expect(Class<? extends RuntimeException> expected, Runnable action, String label) {
        try {
            action.run();
            throw new AssertionError(label);
        } catch (RuntimeException error) {
            if (!expected.isInstance(error)) throw error;
            checks++;
        }
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }
}
