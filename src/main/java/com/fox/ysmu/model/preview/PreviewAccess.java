package com.fox.ysmu.model.preview;

import com.fox.ysmu.network.message.PreviewPacket.Kind;
import com.fox.ysmu.network.message.PreviewPacket.Status;

/** ServerModelSession.java:191-214,295-342 and ServerAssetTransfers.java:476-504. No grants are changed. */
public final class PreviewAccess {

    private PreviewAccess() {}

    public static Status check(boolean activePublication, boolean administrator, Kind operation, PreviewKey requested,
        PreviewKey published) {
        if (!activePublication) return Status.STALE;
        if (operation != Kind.REQUEST && !administrator) return Status.UNAUTHORIZED;
        if (operation == Kind.QUERY) return requested == null ? Status.OK : Status.INVALID_REQUEST;
        if (operation != Kind.REQUEST && operation != Kind.OFFER && operation != Kind.MAIN_REQUEST)
            return Status.INVALID_REQUEST;
        if (requested == null) return Status.INVALID_REQUEST;
        if (published == null) return Status.NOT_FOUND;
        return requested.equals(published) ? Status.OK : Status.STALE;
    }
}
