package com.fox.ysmu.client.audio;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

import com.fox.ysmu.api.client.audio.AudioBackend;
import com.fox.ysmu.api.client.audio.AudioBackend.CancelReason;
import com.fox.ysmu.api.client.audio.AudioBackend.Control;
import com.fox.ysmu.api.client.audio.AudioBackend.PlaybackRequest;
import com.fox.ysmu.api.client.audio.AudioBackend.Terminal;
import com.fox.ysmu.api.client.audio.AudioBackend.TerminalKind;
import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.ysmu;

/**
 * ClientAudioRuntime.java:63-118,293-386,435-544. Only the client owner calls third-party code. Completion
 * callbacks can originate on any thread and never retain the entity or the runtime through a completed stage.
 */
final class ExternalAudioRuntime implements AutoCloseable {

    // ClientAudioRuntime.java:30-34.
    private static final int COMPLETIONS_PER_TICK = 16;

    private final AudioBackend backend;
    private final Executor workers;
    private final Executor owner;
    private final Set<Playing> active = new HashSet<>();

    // A cancelled conversion may already be in the owner inbox. Drop its result as soon as its owner retires.
    private record Completion(Playing target, Runnable action) {}

    private final ConcurrentLinkedQueue<Completion> completions = new ConcurrentLinkedQueue<>();
    private boolean closed;

    ExternalAudioRuntime(AudioBackend backend, Executor workers, Executor owner) {
        this.backend = backend;
        this.workers = workers;
        this.owner = owner;
    }

    SoundInstanceRegistry.Instance play(ModelSoundAsset sound, Supplier<Control> control) {
        var instance = new Playing(control);
        synchronized (this) {
            if (closed || active.size() >= AudioRuntimeCapacity.DEFAULT_ACTIVE) return null;
            active.add(instance);
        }
        try {
            instance.prepare(sound);
        } catch (RuntimeException failure) {
            instance.fail(failure);
        } catch (Error error) {
            instance.seal(CancelReason.BACKEND_FAILURE);
            instance.finish();
            throw error;
        }
        return instance;
    }

    void maintain() {
        for (int i = 0; i < COMPLETIONS_PER_TICK; i++) {
            var task = completions.poll();
            if (task == null) break;
            task.action()
                .run();
        }
        for (var instance : snapshot()) instance.update();
    }

    private synchronized ArrayList<Playing> snapshot() {
        return new ArrayList<>(active);
    }

    void stopAll(CancelReason reason) {
        for (var instance : snapshot()) instance.stop(reason);
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        // shutdownMinecraftApplet runs on the client owner. A previously scheduled stop may never run again.
        // ClientAudioRuntime.java:115-124 finishes even an already sealed playback, preserving its original reason.
        for (var instance : snapshot()) {
            instance.seal(CancelReason.RUNTIME_CLOSED);
            instance.finish();
        }
        completions.clear();
    }

    private final class Playing implements SoundInstanceRegistry.Instance {

        private final TraceContext trace = ResourceTrace.client();
        private final Supplier<Control> control;
        private ModelSoundAsset sound;
        private AudioChunkCursor cursor;
        private AudioBackend.Playback handle;
        private boolean sealed;
        private CancelReason reason;

        Playing(Supplier<Control> control) {
            this.control = control;
        }

        void prepare(ModelSoundAsset asset) {
            if (isStopped()) return;
            var pending = asset.acquire(workers);
            boolean abandoned;
            synchronized (this) {
                abandoned = sealed;
                if (!abandoned) sound = asset;
            }
            if (abandoned) {
                asset.release();
                return;
            }
            var target = new WeakReference<>(this);
            var identity = asset.traceIdentity();
            pending.whenComplete((prepared, failure) -> {
                var value = target.get();
                if (value != null) value.enqueue(() -> value.start(prepared, failure, identity));
            });
        }

        void enqueue(Runnable task) {
            synchronized (ExternalAudioRuntime.this) {
                if (!closed && active.contains(this)) completions.add(new Completion(this, task));
            }
        }

        void start(ModelSoundAsset.Prepared prepared, Throwable failure, String identity) {
            if (isStopped()) return;
            if (failure != null) {
                var cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause()
                    : failure;
                AudioResourceTrace.Failure.INPUT.report(trace, identity, cause);
                fail(failure);
                return;
            }
            try {
                var initial = control.get();
                if (initial == null) {
                    stop(CancelReason.SCOPE_RETIRED);
                    return;
                }
                var access = prepared.open(trace);
                synchronized (this) {
                    if (sealed) {
                        access.close();
                        return;
                    }
                    cursor = access;
                }
                var result = backend.play(new PlaybackRequest(prepared.media(), access, initial));
                if (result instanceof AudioBackend.Rejected rejected) {
                    fail(new IllegalStateException(rejected.reason()));
                    return;
                }
                var playback = ((AudioBackend.Accepted) result).playback();
                CancelReason aborted;
                synchronized (this) {
                    aborted = reason;
                    if (!sealed) handle = playback;
                }
                // A backend may reenter the client and cancel this owner before play returns.
                if (aborted != null) {
                    cancel(playback, aborted);
                    return;
                }
                var target = new WeakReference<>(this);
                playback.terminal()
                    .whenComplete((outcome, error) -> {
                        var value = target.get();
                        if (value != null) value.enqueue(() -> value.terminal(outcome, error));
                    });
            } catch (Throwable problem) {
                fail(problem);
            }
        }

        void update() {
            if (isStopped()) return;
            try {
                var value = control.get();
                if (value == null) stop(CancelReason.SCOPE_RETIRED);
                else if (handle != null) handle.control(value);
            } catch (Throwable failure) {
                fail(failure);
            }
        }

        private void terminal(Terminal result, Throwable failure) {
            if (!seal(null)) return;
            if (failure != null || result == null || result.kind() == TerminalKind.FAILED)
                ysmu.LOG.warn("External model sound ended with an error: {}", result, failure);
            finish();
        }

        private void fail(Throwable failure) {
            if (!seal(CancelReason.BACKEND_FAILURE)) return;
            ysmu.LOG.warn("External model sound failed", failure);
            finish();
        }

        @Override
        public synchronized boolean isStopped() {
            return sealed;
        }

        @Override
        public void stop() {
            stop(CancelReason.AUTHOR_STOP);
        }

        @Override
        public void stop(CancelReason why) {
            if (!seal(why)) return;
            try {
                owner.execute(this::finish);
            } catch (RuntimeException rejected) {
                // ClientAudioRuntime.java:420-426. Never call backend.cancel from a worker or Netty thread.
                enqueue(this::finish);
            }
        }

        private synchronized boolean seal(CancelReason why) {
            if (sealed) return false;
            sealed = true;
            reason = why;
            if (cursor != null) cursor.close();
            return true;
        }

        private void finish() {
            synchronized (ExternalAudioRuntime.this) {
                if (!active.remove(this)) return;
                completions.removeIf(task -> task.target() == this);
            }
            if (handle != null && reason != null) cancel(handle, reason);
            handle = null;
            cursor = null;
            if (sound != null) sound.release();
            sound = null;
        }
    }

    private static void cancel(AudioBackend.Playback playback, CancelReason reason) {
        try {
            playback.cancel(reason);
        } catch (Throwable failure) {
            ysmu.LOG.debug("External model sound cancellation failed", failure);
        }
    }
}
