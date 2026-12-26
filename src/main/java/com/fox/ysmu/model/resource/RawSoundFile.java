package com.fox.ysmu.model.resource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.List;

import com.fox.ysmu.model.resource.pojo.RawYsmModel.RawDataFile;

/**
 * SoundMedia.java:43-90,234-251. Keep the manifest locators with the verified bytes. The legacy channel
 * flattens the pages for its built-in decoder, while the public audio API exposes the original chunk layout.
 */
public final class RawSoundFile extends RawDataFile {

    public static final int HEAD_SIZE = 47;
    public static final int REGULAR_CHUNK_LIMIT = 57_344;

    public record Chunk(int id, int size) {}

    public final List<Chunk> chunks;

    public RawSoundFile(String hash, byte[] encoded, List<Chunk> chunks) throws IOException {
        super(hash, encoded);
        this.chunks = List.copyOf(chunks);
        if (chunks.isEmpty() || encoded.length <= HEAD_SIZE) throw new IOException("Missing Opus pages");
        var page = ByteBuffer.wrap(encoded)
            .order(ByteOrder.LITTLE_ENDIAN);
        if (page.getInt(0) != 0x5367674f || page.get(4) != 0
            || page.get(5) != 2
            || page.getLong(6) != 0
            || page.getInt(18) != 0
            || page.get(26) != 1
            || page.get(27) != 19
            || page.getLong(28) != 0x646165487375704fL
            || page.get(36) != 1
            || page.get(46) != 0) throw new IOException("Invalid OpusHead page");
        var ids = new HashSet<Integer>();
        int remaining = encoded.length - HEAD_SIZE;
        for (int i = 0; i < chunks.size(); i++) {
            var chunk = chunks.get(i);
            if (chunk.id() == 0 || !ids.add(chunk.id())
                || chunk.size() <= 0
                || chunk.size() > remaining
                || i > 0 && chunk.size() > REGULAR_CHUNK_LIMIT) throw new IOException("Invalid Opus chunk " + i);
            remaining -= chunk.size();
        }
        if (remaining != 0) throw new IOException("Incomplete Opus chunk table");
    }
}
