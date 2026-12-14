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

import com.fox.ysmu.model.resource.SupportedAudioProbe;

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

    private static String filename(byte[] data) throws IOException {
        if (data.length > MAX_ENCODED_BYTES) throw new IOException("Encoded audio exceeds model budget");
        var inspection = SupportedAudioProbe.inspect(ByteBuffer.wrap(data));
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
        String filename = filename(data);
        URL url = new URL("file", "", -1, "/ysmu_sounds/" + filename, new URLStreamHandler() {

            @Override
            protected URLConnection openConnection(URL requested) {
                return new URLConnection(requested) {

                    @Override
                    public void connect() {}

                    @Override
                    public int getContentLength() {
                        return data.length;
                    }

                    @Override
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream(data);
                    }
                };
            }
        });
        return new Source(url, filename);
    }

    public static Source source(Path path) throws IOException {
        // SoundSystem selects the codec from filename, independently of URL. No renamed asset copy is necessary.
        URL url = path.toUri()
            .toURL();
        return new Source(url, filename(readEncoded(url)));
    }

    static byte[] readEncoded(URL url) throws IOException {
        try (InputStream input = url.openStream(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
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
