package com.fox.ysmu.client.audio;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;

import javax.sound.sampled.AudioFormat;

import com.fox.ysmu.ysmu;

import paulscode.sound.ICodec;
import paulscode.sound.SoundBuffer;
import paulscode.sound.SoundSystemConfig;

/** Host adapter for upstream OpusAudioStream.java:16-117. SoundSystem owns initialize/rewind/cleanup. */
public final class CodecOpus implements ICodec {

    private static final AudioFormat FORMAT = new AudioFormat(48000, 16, 1, true, false);
    private static final AudioRuntimeCapacity MODEL_CAPACITY = new AudioRuntimeCapacity();
    private static final AudioRetentionCache MODEL_RETENTION = new AudioRetentionCache();

    private final AudioRuntimeCapacity capacity;
    private final AudioRetentionCache retention;
    private OpusPlayback stream;
    private boolean eof;
    private long initializations;
    private long framesRead;

    public CodecOpus() {
        this(MODEL_CAPACITY, MODEL_RETENTION);
    }

    CodecOpus(AudioRuntimeCapacity capacity, AudioRetentionCache retention) {
        this.capacity = capacity;
        this.retention = retention;
    }

    static void maintain() {
        MODEL_RETENTION.maintain();
    }

    static void shutdown() {
        MODEL_RETENTION.close();
    }

    static AudioRuntimeCapacity.Snapshot modelCapacity() {
        return MODEL_CAPACITY.snapshot();
    }

    static long retainedPcmBytes() {
        return MODEL_RETENTION.retainedBytes();
    }

    synchronized long initializations() {
        return initializations;
    }

    synchronized long framesRead() {
        return framesRead;
    }

    @Override
    public void reverseByteOrder(boolean reverse) { /* PCM is explicitly little endian, as is CodecJOrbis. */ }

    @Override
    public synchronized boolean initialize(URL url) {
        cleanup();
        try {
            stream = new OpusPlayback(ModelAudio.openOpus(url), capacity, retention);
            initializations++;
            return true;
        } catch (IOException | RuntimeException failure) {
            ysmu.LOG.warn("[YSMU-SOUND] Opus initialization failed: {}", failure.toString());
            eof = true;
            return false;
        }
    }

    @Override
    public synchronized boolean initialized() {
        return stream != null;
    }

    @Override
    public synchronized SoundBuffer read() {
        if (stream == null || eof) return null;
        try {
            byte[] data = new byte[Math.max(2, SoundSystemConfig.getStreamingBufferSize() & ~1)];
            int count = stream.read(data);
            if (count < 0) {
                eof = true;
                return null;
            }
            if (count != data.length) {
                byte[] tail = new byte[count];
                System.arraycopy(data, 0, tail, 0, count);
                data = tail;
                eof = true;
            }
            framesRead += data.length / 2;
            return new SoundBuffer(data, FORMAT);
        } catch (IOException | RuntimeException failure) {
            ysmu.LOG.warn("[YSMU-SOUND] Opus decoding failed: {}", failure.toString());
            cleanup();
            eof = true;
            return null;
        } catch (Error error) {
            cleanup();
            eof = true;
            throw error;
        }
    }

    @Override
    public synchronized SoundBuffer readAll() {
        if (stream == null || eof) return null;
        int limit = Math.max(0, SoundSystemConfig.getMaxFileSize()) & ~1;
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        while (result.size() < limit) {
            SoundBuffer buffer = read();
            if (buffer == null) break;
            result.write(buffer.audioData, 0, Math.min(buffer.audioData.length, limit - result.size()));
        }
        return result.size() == 0 ? null : new SoundBuffer(result.toByteArray(), FORMAT);
    }

    @Override
    public synchronized boolean endOfStream() {
        return eof;
    }

    @Override
    public synchronized void cleanup() {
        if (stream != null) stream.close();
        stream = null;
        eof = false;
    }

    @Override
    public AudioFormat getAudioFormat() {
        return FORMAT;
    }
}
