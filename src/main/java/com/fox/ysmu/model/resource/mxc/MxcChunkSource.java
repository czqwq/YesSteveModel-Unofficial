package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;

/**
 * Stored bytes for an ordinary MXC chunk. Mirrors ChunkDataSource.java:111-121 and
 * RemoteChunkWrites.java:24-31. The 1.7 heap reader verifies the returned bytes before using them.
 */
@FunctionalInterface
public interface MxcChunkSource {

    /** Return the encoded bytes without alignment padding, or null if the chunk is unavailable. */
    byte[] read(MxcContainer.Chunk chunk) throws IOException;
}
