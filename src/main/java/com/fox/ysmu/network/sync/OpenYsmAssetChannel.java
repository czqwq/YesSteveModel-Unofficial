package com.fox.ysmu.network.sync;

import java.io.IOException;

import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YsmCrypt;

/**
 * SessionProtocolHandler.java:419-445 and ServerAssetTransfers.java:234-260 scope transfers to a published
 * session. The 1.7.10 transport keeps packet 04/05's existing OpenYSM envelope on the new asset messages.
 * Keep the negotiated key with this catalog even after the initial index feedback retires the handshake.
 */
public final class OpenYsmAssetChannel {

    public static final int MAX_OVERHEAD = 2 + 63 + 8;
    private final byte[] key;

    public OpenYsmAssetChannel(byte[] key) {
        if (key == null || key.length != 56) throw new IllegalArgumentException("Invalid OpenYSM channel");
        this.key = key.clone();
    }

    public byte[] encrypt(byte[] data) throws Exception {
        byte[] garbage = OpenYsmModelSyncServer.randomGarbage();
        try (var out = new YSMByteBuf(Unpooled.buffer(data.length + garbage.length + 2))) {
            out.writeGarbageHeader(garbage.length, garbage);
            out.getRawBuf()
                .writeBytes(data);
            return YsmCrypt.encrypt(out.toArray(), key, false)
                .data();
        }
    }

    public byte[] decrypt(byte[] data) throws Exception {
        byte[] clear = YsmCrypt.decrypt(data, key);
        if (clear == null || clear.length < 2 || (clear[0] & 0x80) == 0 || clear[1] != 0)
            throw new IOException("Invalid OpenYSM asset envelope");
        try (var in = new YSMByteBuf(Unpooled.wrappedBuffer(clear))) {
            int length = in.skipGarbageHeader();
            if (length < 16 || length > 63) throw new IOException("Invalid OpenYSM asset header length");
            return in.toArray();
        }
    }
}
