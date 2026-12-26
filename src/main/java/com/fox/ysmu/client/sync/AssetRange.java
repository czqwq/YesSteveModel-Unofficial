package com.fox.ysmu.client.sync;

import java.io.IOException;
import java.util.Arrays;
import java.util.TreeMap;

/** ClientAssetTransfer.java:512-546,1132-1166. Distinct non-overlapping ranges plus one terminal boundary. */
public final class AssetRange {

    private record Piece(byte[] bytes, boolean last) {}

    private final int limit;
    private final boolean exact;
    private final TreeMap<Integer, Piece> pieces = new TreeMap<>();
    private int received;
    private int end = -1;

    public AssetRange(int limit, boolean exact) {
        if (limit <= 0) throw new IllegalArgumentException("Invalid asset limit");
        this.limit = limit;
        this.exact = exact;
    }

    /** Returns the number of new bytes. The ordered channel can also replay already accepted data. */
    public int accept(int offset, boolean last, byte[] bytes) throws IOException {
        if (offset < 0 || bytes.length == 0 || offset > limit - bytes.length)
            throw new IOException("Asset fragment exceeds member bounds");
        int next = offset + bytes.length;
        if (last && exact && next != limit || end >= 0 && (next > end || last && next != end))
            throw new IOException("Invalid asset terminal range");
        var existing = pieces.get(offset);
        if (existing != null) {
            if (existing.last != last || !Arrays.equals(existing.bytes, bytes))
                throw new IOException("Conflicting duplicate fragment");
            return 0;
        }
        var lower = pieces.lowerEntry(offset);
        var higher = pieces.ceilingKey(offset);
        if (lower != null && lower.getKey() + lower.getValue().bytes.length > offset
            || higher != null && (last || next > higher))
            throw new IOException("Overlapping or inconsistent asset range");
        pieces.put(offset, new Piece(bytes, last));
        received += bytes.length;
        if (last) end = next;
        return bytes.length;
    }

    public boolean empty() {
        return received == 0;
    }

    public boolean complete() {
        return end == received;
    }

    public byte[] assemble() throws IOException {
        if (!complete()) throw new IOException("Incomplete asset");
        if (pieces.size() == 1) return pieces.firstEntry()
            .getValue().bytes;
        byte[] bytes = new byte[end];
        for (var entry : pieces.entrySet()) {
            var data = entry.getValue().bytes;
            System.arraycopy(data, 0, bytes, entry.getKey(), data.length);
        }
        return bytes;
    }
}
