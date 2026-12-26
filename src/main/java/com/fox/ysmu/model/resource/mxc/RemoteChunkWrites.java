package com.fox.ysmu.model.resource.mxc;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.annotation.Nullable;

import com.fox.ysmu.model.resource.mxc.MxcContainer.Verified;
import com.fox.ysmu.model.storage.DerivedStorageWork;
import com.fox.ysmu.model.storage.GlobalCache;
import com.fox.ysmu.nativebridge.NativeCacheIndex;
import com.fox.ysmu.ysmu;

/**
 * RemoteChunkWrites.java:24-149. A reader can borrow verified chunks while the process-owned
 * writer is still staging them. Only the bounded handoff retains decompressed data. A queued
 * page owns just the encoded arrays and has no reference to a model, connection or fetch.
 */
final class RemoteChunkWrites {

    private static final int MAXIMUM_HANDOFFS = 128;

    private record Handoff(Page owner, Verified value) {}

    private final Map<String, Handoff> inFlight = new LinkedHashMap<>();

    @Nullable
    synchronized Verified find(String key) {
        var entry = inFlight.get(key);
        return entry == null ? null : entry.value();
    }

    void offerAll(Map<String, Verified> verified) {
        if (verified.isEmpty()) return;
        var queue = GlobalCache.derivedWork();
        if (queue == null) return;
        if (verified.size() <= NativeCacheIndex.MAXIMUM_ROWS) {
            submit(queue, verified);
            return;
        }
        var entries = verified.entrySet()
            .iterator();
        while (entries.hasNext()) {
            var members = new LinkedHashMap<String, Verified>();
            while (entries.hasNext() && members.size() < NativeCacheIndex.MAXIMUM_ROWS) {
                var item = entries.next();
                members.put(item.getKey(), item.getValue());
            }
            submit(queue, members);
        }
    }

    private void submit(DerivedStorageWork queue, Map<String, Verified> members) {
        var page = new Page(members);
        try {
            // The queue may discard under its own lock. Never submit while holding the handoff lock.
            if (queue.submit(page) == null) return;
            synchronized (this) {
                if (page.finished) return;
                for (var item : members.entrySet()) {
                    inFlight.put(item.getKey(), new Handoff(page, item.getValue()));
                    if (inFlight.size() > MAXIMUM_HANDOFFS) inFlight.remove(
                        inFlight.keySet()
                            .iterator()
                            .next());
                }
            }
        } catch (RuntimeException failure) {
            page.discarded();
            ysmu.LOG.warn("Cannot schedule remote chunk storage", failure);
        } catch (Error failure) {
            page.discarded();
            throw failure;
        }
    }

    private final class Page implements DerivedStorageWork.Work {

        private final Map<String, byte[]> encoded = new LinkedHashMap<>();
        private boolean finished;

        Page(Map<String, Verified> members) {
            members.forEach((key, value) -> encoded.put(key, value.stored()));
        }

        @Override
        public void discarded() {
            synchronized (RemoteChunkWrites.this) {
                finished = true;
                for (String key : encoded.keySet()) {
                    var current = inFlight.get(key);
                    if (current != null && current.owner() == this) inFlight.remove(key);
                }
            }
        }

        @Override
        public void run(DerivedStorageWork.CommitGate gate) throws IOException {
            try {
                GlobalCache.publishChunkPage(encoded, gate);
            } finally {
                discarded();
            }
        }
    }
}
