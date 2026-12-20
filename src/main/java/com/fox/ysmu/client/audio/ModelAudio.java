package com.fox.ysmu.client.audio;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.ByteBuffer;
import java.nio.file.Path;

import com.fox.ysmu.diagnostics.ResourceTrace;
import com.fox.ysmu.diagnostics.TraceContext;
import com.fox.ysmu.model.resource.SupportedAudioProbe;
import com.fox.ysmu.model.storage.GlobalCache;

import paulscode.sound.SoundSystemConfig;
import paulscode.sound.SoundSystemException;

/** Codec routing for model/local bytes. Never changes Minecraft's global .ogg -> CodecJOrbis mapping. */
public final class ModelAudio {

    private static final int MAX_ENCODED_BYTES = 128 * 1024 * 1024;

    private ModelAudio() {}

    public record Source(URL url, String filename) {}

    public static boolean isSupported(byte[] bytes) {
        return bytes != null && bytes.length <= MAX_ENCODED_BYTES
            && SupportedAudioProbe.inspect(ByteBuffer.wrap(bytes))
                .playable();
    }

    private static String filename(byte[] data, ModelSoundAsset asset) throws IOException {
        if (data.length > MAX_ENCODED_BYTES) throw new IOException("Encoded audio exceeds model budget");
        var inspection = asset == null ? SupportedAudioProbe.inspect(ByteBuffer.wrap(data)) : asset.inspect();
        if (!inspection.playable()) throw new IOException("Unsupported model audio: " + inspection.diagnostic());
        if (inspection.media()
            .encoding() == SupportedAudioProbe.Encoding.OGG_OPUS) {
            try {
                SoundSystemConfig.setCodec("ysmuopus", CodecOpus.class);
            } catch (SoundSystemException failure) {
                throw new IOException("Could not register Opus codec", failure);
            }
            return "model.ysmuopus";
        }
        return "model.ogg";
    }

    public static Source source(byte[] data) throws IOException {
        return source(data, null);
    }

    static Source source(ModelSoundAsset asset) throws IOException {
        return source(asset.bytes(), asset);
    }

    private static Source source(byte[] data, ModelSoundAsset asset) throws IOException {
        String filename = filename(data, asset);
        // Codec initialization runs on Paulscode's owner after the original request has returned.
        TraceContext trace = asset == null ? null : ResourceTrace.client();
        URL url = new URL("file", "", -1, "/ysmu_sounds/" + filename, new URLStreamHandler() {

            @Override
            protected URLConnection openConnection(URL requested) {
                return new AudioConnection(requested, data, asset, trace);
            }
        });
        return new Source(url, filename);
    }

    /**
     * The URL is the only object flowing from a 1.7 SoundSystem source to its ICodec. Carry the exact
     * model sound with that source (SoundSource.java:13-49), never in a filename-indexed global table.
     */
    private static final class AudioConnection extends URLConnection {

        private final byte[] data;
        private final ModelSoundAsset asset;

        private final TraceContext trace;

        AudioConnection(URL requested, byte[] data, ModelSoundAsset asset, TraceContext trace) {
            super(requested);
            this.trace = trace;
            this.data = data;
            this.asset = asset;
        }

        @Override
        public void connect() {}

        @Override
        public int getContentLength() {
            return data.length;
        }

        @Override
        public InputStream getInputStream() {
            // VerifiedChunkAccess.java:235-248. The legacy Vorbis codec borrows its complete input in one call.
            if (asset != null && asset.remoteContainer() != null) GlobalCache.recordUsage(asset.remoteContainer());
            return new ByteArrayInputStream(data);
        }
    }

    record OpusInput(byte[] bytes, ModelSoundAsset asset, TraceContext trace) {}

    static OpusInput openOpus(URL url) throws IOException {
        URLConnection connection = url.openConnection();
        if (connection instanceof AudioConnection audio && audio.asset != null)
            return new OpusInput(audio.data, audio.asset, audio.trace);
        return new OpusInput(readEncoded(connection), null, null);
    }

    public static Source source(Path path) throws IOException {
        // SoundSystem selects the codec from filename, independently of URL. No renamed asset copy is necessary.
        URL url = path.toUri()
            .toURL();
        return new Source(url, filename(readEncoded(url), null));
    }

    static byte[] readEncoded(URL url) throws IOException {
        return readEncoded(url.openConnection());
    }

    private static byte[] readEncoded(URLConnection connection) throws IOException {
        try (InputStream input = connection.getInputStream();
            ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (count > MAX_ENCODED_BYTES - output.size())
                    throw new IOException("Encoded audio exceeds model budget");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }
}
