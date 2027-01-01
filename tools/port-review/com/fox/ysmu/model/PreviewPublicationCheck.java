package com.fox.ysmu.model;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.fox.ysmu.Config;
import com.fox.ysmu.model.ServerModelManager.Catalog;
import com.fox.ysmu.model.ServerPreviews.PageJob;
import com.fox.ysmu.model.ServerPreviews.Session;
import com.fox.ysmu.model.catalog.CatalogLocation;
import com.fox.ysmu.model.format.OpenYsmSyncInfo;
import com.fox.ysmu.model.format.ServerModelInfo;
import com.fox.ysmu.model.format.ServerPackData;
import com.fox.ysmu.model.format.Type;
import com.fox.ysmu.model.preview.PreviewKey;
import com.fox.ysmu.model.preview.ServerPreviewWork;
import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.model.resource.mxc.MxcContainer.Chunk;
import com.fox.ysmu.model.resource.mxc.MxcPresentation;
import com.fox.ysmu.model.resource.mxc.MxcPresentation.Kind;
import com.fox.ysmu.model.resource.mxc.RenderTargetChunkPlan;
import com.fox.ysmu.network.message.MxcAssetPacket.Identity;
import com.fox.ysmu.network.message.PresentationPacket;
import com.fox.ysmu.network.message.PresentationPacket.Icon;
import com.fox.ysmu.network.message.PresentationPacket.Member;
import com.fox.ysmu.network.message.PresentationPacket.Page;
import com.fox.ysmu.network.message.PreviewPacket;
import com.fox.ysmu.network.message.PreviewPacket.Frame;
import com.fox.ysmu.network.message.PreviewPacket.Status;
import com.fox.ysmu.network.message.S2CPreviewCatalog;
import com.fox.ysmu.network.sync.ServerModelTransferExecutor.TransferJob;
import com.fox.ysmu.util.DeferredWork;

import io.netty.buffer.Unpooled;

/** Exercise both first-page arrival orders on the admitted catalog, without a Minecraft client. */
public final class PreviewPublicationCheck {

    private PreviewPublicationCheck() {}

    public static void run() {
        boolean enabled = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL;
        boolean restricted = Config.RESTRICTED_AUTH;
        try {
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = true;
            Config.RESTRICTED_AUTH = true;
            var catalog = new Catalog();
            var file = new ServerModelInfo(Set.of("base"), Type.YSM);
            file.setMd5("A".repeat(32));
            catalog.models.put("legacy", file);
            catalog.models.put("open", file);
            var sync = new OpenYsmSyncInfo("open", "fixture", 1, 2, 32, false);
            catalog.syncModels.put("open", sync);
            byte[] png = Base64.getDecoder()
                .decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
            var pack = new ServerPackData("folder/", "", "", Map.of(), png, 1, 1, 2);
            catalog.packs.put(pack.hierarchy, pack);
            var preview = new Member(0, PreviewKey.of("open", file, sync));
            var legacy = new Member(1, PreviewKey.of("legacy", file, null));
            var fallback = new Member(2, PreviewKey.of("open", file, null));
            var cover = new Member(3, pack.cover);
            var missing = new Member(4, new PreviewKey("missing", "o:1:2"));
            var openFirst = new Session(null, catalog);
            var denied = Set.of("open", "legacy", "unknown");
            check(openFirst.displayOnly(denied, true).isEmpty()
                && openFirst.displayOnly(denied, false).isEmpty(), "no keys before publication");
            check(openFirst.validate(preview) == Status.STALE && openFirst.validate(cover) == Status.STALE,
                "packet 03 has not been published");
            openFirst.open = true;
            check(openFirst.displayOnly(denied, true).equals(List.of(preview.preview()))
                && openFirst.displayOnly(denied, false).isEmpty()
                && openFirst.displayOnly(Set.of("legacy"), true).isEmpty(),
                "packet 03 sends only denied open keys");
            check(openFirst.validate(cover) == Status.OK && openFirst.validate(preview) == Status.OK,
                "packet 03 permits display before feedback and before the legacy catalog");
            check(openFirst.validate(legacy) == Status.STALE && !openFirst.completeCatalog(),
                "management and legacy members still need the legacy catalog");
            check(openFirst.validate(missing) == Status.UNAUTHORIZED, "restricted missing member");
            var legacyFirst = new Session(null, catalog);
            legacyFirst.legacy = true;
            check(legacyFirst.displayOnly(denied, false).equals(List.of(legacy.preview()))
                && legacyFirst.displayOnly(denied, true).isEmpty(), "legacy channel sends only denied legacy keys");
            check(legacyFirst.validate(legacy) == Status.OK && !legacyFirst.completeCatalog(),
                "legacy preview available independently of packet 03");
            check(legacyFirst.validate(cover) == Status.STALE && legacyFirst.validate(preview) == Status.STALE
                && legacyFirst.validate(fallback) == Status.STALE,
                "legacy publication cannot authorize open model or cover by signature");
            legacyFirst.open = true;
            check(legacyFirst.completeCatalog() && legacyFirst.validate(cover) == Status.OK
                && legacyFirst.validate(preview) == Status.OK && legacyFirst.validate(legacy) == Status.OK
                && legacyFirst.validate(fallback) == Status.STALE, "mixed page validates each catalog identity");
            Config.RESTRICTED_AUTH = false;
            check(legacyFirst.validate(missing) == Status.NOT_FOUND, "ordinary missing member");
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = false;
            var legacyOnly = new Session(null, catalog);
            legacyOnly.legacy = true;
            check(Set.copyOf(legacyOnly.displayOnly(denied, false)).equals(Set.of(legacy.preview(), fallback.preview())),
                "legacy-only preview keys");
            previewPages();
            pageIdleTimeout();
            pageRetirement(preview);
            pageFrameSizes(preview, legacy);
            managementFrameSizes();
            check(legacyOnly.completeCatalog() && legacyOnly.validate(fallback) == Status.OK
                && legacyOnly.validate(preview) == Status.STALE && legacyOnly.validate(cover) == Status.STALE,
                "legacy-only publication");
        } finally {
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = enabled;
            Config.RESTRICTED_AUTH = restricted;
        }
    }

    // ResourceDispatchWorker.java:264-275,315-327. A prepared page still in the FIFO has
    // no submitted records. The producer's timeout and the in-flight timeout still apply.
    private static void pageIdleTimeout() {
        int timeout = Config.PLAYER_SYNC_TIMEOUT;
        try {
            Config.PLAYER_SYNC_TIMEOUT = 60;
            long idle = TimeUnit.SECONDS.toNanos(67);
            check(PageJob.timedOut(false, 0, idle), "stalled image preparation");
            check(!PageJob.timedOut(true, 0, idle), "queued behind a 40 MiB model at 625000 bytes per second");
            check(!PageJob.timedOut(true, 1, 0), "first successful submission restarts the guard");
            check(PageJob.timedOut(true, 1, idle), "stalled after first fragment");
            Config.PLAYER_SYNC_TIMEOUT = 0;
            check(!PageJob.timedOut(false, 0, idle) && !PageJob.timedOut(true, 1, idle), "disabled timeout");
        } finally {
            Config.PLAYER_SYNC_TIMEOUT = timeout;
        }
    }

    // ServerAssetTransfers.java:794-813,1207-1220. A detached job can report back after a
    // cancellation and the next request. Only its original page may be retired.
    private static void pageRetirement(Member preview) {
        var owner = new Session(null, new Catalog());
        var page = new Page(2, List.of(preview));
        owner.highWater = page.id();
        var old = new PageJob(owner, page);
        owner.presentation = old;
        owner.request(page);
        owner.request(new Page(1, List.of(preview)));
        check(owner.presentation == old, "replay and stale id cannot displace the active page");
        old.close();
        owner.receive(new Frame(PreviewPacket.Kind.CANCEL, page.id()));
        check(owner.presentation == null, "cancel before dispatch frees the page");
        var next = new PageJob(owner, new Page(3, List.of(preview)));
        owner.presentation = next;
        DeferredWork.drainServer();
        check(owner.presentation == next, "late dispatcher close cannot retire the next page");
        next.close();
        DeferredWork.drainServer();
        check(owner.presentation == null, "detachment before first submission releases the page");
        owner.presentation = new PageJob(owner, new Page(4, List.of(preview)));
        owner.close();
        check(owner.presentation == null, "catalog replacement retires a queued page");
    }

    // Install a prepared page without a live server. Building can repeat at the same cursor and
    // must not advance, copy or release the prepared member before successful submission.
    private static void pageFrameSizes(Member preview, Member legacy) {
        var owner = new Session(null, new Catalog());
        var job = new PageJob(owner, new Page(5, List.of(preview, legacy)));
        int header = PresentationPacket.REPLY_OVERHEAD;
        int limit = PreviewPacket.FRAGMENT_BYTES;
        byte[] image = new byte[limit + 11];
        byte[][] prepared = {image, null};
        try {
            var images = PageJob.class.getDeclaredField("images");
            var offset = PageJob.class.getDeclaredField("offset");
            var index = PageJob.class.getDeclaredField("index");
            images.setAccessible(true);
            offset.setAccessible(true);
            index.setAccessible(true);
            images.set(job, prepared);
            var first = job.buildFragment(2 * limit);
            check(job.estimateFrameBytes(2 * limit) == header + limit && first.bytes() == header + limit
                && !first.last(), "presentation frame cap and first member");
            var smaller = job.buildFragment(header + 7);
            check(job.estimateFrameBytes(header + 7) == header + 7 && smaller.bytes() == header + 7
                && !smaller.last() && offset.getInt(job) == 0 && index.getInt(job) == 0 && prepared[0] == image,
                "resizing before submission keeps the same prepared image and cursor");
            offset.setInt(job, limit);
            var tail = job.buildFragment(2 * limit);
            check(job.estimateFrameBytes(2 * limit) == header + 11 && tail.bytes() == header + 11 && !tail.last(),
                "last image slice still precedes the absent member");
            index.setInt(job, 1);
            offset.setInt(job, 0);
            var absent = job.buildFragment(header);
            check(job.estimateFrameBytes(header) == header && absent.bytes() == header && absent.last(),
                "absent image uses exactly one header and terminates the page");
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    // MissingPreviewPacket.java:78-95 and RangePacket.java:98-115. Exercise the private management
    // reply without registering a server connection or submitting any prepared packets.
    private static void managementFrameSizes() {
        var wire = Unpooled.buffer();
        try {
            var jobType = Class.forName(ServerPreviews.class.getName() + "$Job");
            var jobConstructor = jobType.getDeclaredConstructor(Session.class, Frame.class, ServerPreviewWork.Lease.class);
            jobConstructor.setAccessible(true);
            var owner = new Session(null, new Catalog());
            var job = jobConstructor.newInstance(owner, new Frame(PreviewPacket.Kind.QUERY, 1), null);
            var replyType = Class.forName(ServerPreviews.class.getName() + "$Reply");
            var reply = replyType.getDeclaredConstructor(jobType, List.class, byte[].class);
            reply.setAccessible(true);
            var offset = replyType.getDeclaredField("offset");
            offset.setAccessible(true);
            var key = new PreviewKey("管理目录/模型🌸", "o:5:123abc");
            var missing = new Frame(PreviewPacket.Kind.MISSING, 1, key, Status.OK);
            var end = new Frame(PreviewPacket.Kind.END, 1);
            var rows = (TransferJob) reply.newInstance(job, List.of(missing, end), null);
            new PreviewPacket.Clientbound(missing).toBytes(wire);
            int rowSize = wire.readableBytes() + 1;
            var first = rows.buildFragment(rowSize);
            check(rows.estimateFrameBytes(rowSize - 1) == rowSize && first.bytes() == rowSize && !first.last()
                && offset.getInt(rows) == 0, "management row keeps both UTF-8 lengths and its key on retry");
            offset.setInt(rows, 1);
            new PreviewPacket.Clientbound(end).toBytes(wire.clear());
            int header = wire.readableBytes() + 1;
            var last = rows.buildFragment(header);
            check(rows.estimateFrameBytes(header) == header && last.bytes() == header && last.last(),
                "management END has a discriminator and no key");
            offset.setInt(rows, 2);
            check(rows.estimateFrameBytes(header) == 0 && rows.buildFragment(header) == null, "exhausted query");

            int cap = PreviewPacket.FRAGMENT_BYTES;
            var main = (TransferJob) reply.newInstance(job, List.of(), new byte[cap + 7]);
            check(main.estimateFrameBytes(2 * cap) == cap + header && main.buildFragment(header + 5).bytes() == header + 5
                && offset.getInt(main) == 0 && !main.buildFragment(2 * cap).last(), "MAIN waits for submission");
            offset.setInt(main, cap);
            var tail = main.buildFragment(2 * cap);
            check(main.estimateFrameBytes(2 * cap) == header + 7 && tail.bytes() == header + 7 && tail.last(),
                "MAIN final partial image ends the management reply");
        } catch (Exception failure) {
            throw new AssertionError(failure);
        } finally {
            wire.release();
        }
    }

    /** ServerAssetTransfers.java:877-933,1469-1478. Exercise the real prefix and worker without a live handler. */
    private static void previewPages() {
        var keys = new ArrayList<S2CPreviewCatalog.Entry>();
        for (int i = 0; i < 260; i++) keys.add(new S2CPreviewCatalog.Entry(new PreviewKey("catalog_" + i, "o:1:2"),
            CatalogLocation.parse("local:catalog_" + i + ".mxc")));
        for (int i = 0; i < 10; i++) keys.add(new S2CPreviewCatalog.Entry(
            new PreviewKey("大".repeat(1365) + i, "l:" + "B".repeat(32)),
            CatalogLocation.parse("global:锁定/" + i + ".ysm")));
        var pages = S2CPreviewCatalog.pages(keys);
        check(pages.size() >= 3 && pages.get(0).entries().size() == 256, "count and UTF-8 byte limit");
        var decoded = new ArrayList<S2CPreviewCatalog.Entry>();
        var wire = Unpooled.buffer();
        try {
            for (var page : pages) {
                wire.clear();
                page.toBytes(wire);
                check(wire.readableBytes() <= PreviewPacket.FRAGMENT_BYTES, "display catalog frame");
                var parsed = new S2CPreviewCatalog();
                parsed.fromBytes(wire.duplicate());
                decoded.addAll(parsed.entries());
                parsed.fromBytes(wire.slice(0, wire.readableBytes() - 1));
                check(parsed.entries() == null, "truncated display catalog");
                parsed.fromBytes(wire.writeByte(0).duplicate());
                check(parsed.entries() == null, "trailing display data");
            }
            check(decoded.equals(keys), "lossless display-only order and content");
            wire.clear();
            S2CPreviewCatalog.pages(List.of(keys.get(0), keys.get(0))).get(0).toBytes(wire);
            var duplicate = new S2CPreviewCatalog();
            duplicate.fromBytes(wire);
            check(duplicate.entries() == null, "duplicate display row");
        } finally {
            wire.release();
        }
    }

    public static void icons(ServerModelInfo info, OpenYsmSyncInfo open, MxcContainer container) throws IOException {
        boolean enabled = Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL;
        boolean restricted = Config.RESTRICTED_AUTH;
        try {
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = true;
            Config.RESTRICTED_AUTH = true;
            var catalog = new Catalog();
            var id = open.getModelId();
            catalog.models.put(id, info);
            catalog.syncModels.put(id, open);
            var owner = new Session(null, catalog);
            var key = PreviewKey.of(id, info, open);
            var identity = new Identity(container.modelId(), container.containerId(), container.metadataPrefix().length);
            var icon = container.chunkInfo("thumb-icon");
            var member = new Member(0, new Icon(key, identity, icon));
            check(owner.validate(member) == Status.STALE, "icon before publication");
            owner.open = true;
            check(owner.validate(member) == Status.OK, "restricted icon without runtime or administrator grant");
            var missing = new Member(0, new Icon(new PreviewKey("missing", key.signature()), identity, icon));
            check(owner.validate(missing) == Status.UNAUTHORIZED, "restricted unknown icon");
            Config.RESTRICTED_AUTH = false;
            check(owner.validate(missing) == Status.NOT_FOUND, "ordinary unknown icon");
            Config.RESTRICTED_AUTH = true;
            check(owner.validate(new Member(0, new Icon(new PreviewKey(id, "o:1:3"), identity, icon)))
                == Status.INVALID_REQUEST, "wrong bake identity");
            for (var other : List.of(new Identity("Review/Other", identity.containerId(), identity.prefixLength()),
                new Identity(identity.modelId(), "0".repeat(64), identity.prefixLength()),
                new Identity(identity.modelId(), identity.containerId(), identity.prefixLength() + 1))) {
                check(owner.validate(new Member(0, new Icon(key, other, icon))) == Status.INVALID_REQUEST,
                    "wrong direct source");
            }
            var images = List.of(icon, MxcPresentation.find(container, Kind.GUI_FOREGROUND, 0),
                MxcPresentation.find(container, Kind.GUI_BACKGROUND, 0),
                MxcPresentation.find(container, Kind.AUTHOR_AVATAR, 0),
                new Chunk(icon.name(), icon.encoding(), 0, icon.size(), icon.decoded(), 0, 0, icon.hash()));
            var slots = new Member[images.size()];
            for (int i = 0; i < slots.length; i++) slots[i] = new Member(i, new Icon(key, identity, images.get(i)));
            var prepared = new byte[slots.length][];
            var page = new PageJob(owner, new Page(1, List.of(slots)));
            check(page.prepareImages(prepared) == Status.OK, "mixed presentation image page");
            for (int i = 0; i < slots.length; i++)
                check(Arrays.equals(prepared[i], container.storedVerified(images.get(i))), "exact stored bytes " + i);
            check(prepared[0] == prepared[4], "repeated icon uses server offset and shares prepared bytes");

            var skin = RenderTargetChunkPlan.chunks(container, "player", null).stream()
                .filter(chunk -> "PNG".equals(chunk.encoding())).findFirst().orElseThrow();
            var hash = icon.hash();
            hash[0] ^= 1;
            for (var bad : List.of(skin, container.chunkInfo("thumb-button"),
                new Chunk("missing", icon.encoding(), 0, icon.size(), icon.decoded(), 0, 0, icon.hash()),
                new Chunk(icon.name(), "JPEG", 0, icon.size(), icon.decoded(), 0, 0, icon.hash()),
                new Chunk(icon.name(), icon.encoding(), 0, icon.size() + 1, icon.decoded(), 0, 0, icon.hash()),
                new Chunk(icon.name(), icon.encoding(), 0, icon.size(), icon.decoded() + 1, 0, 0, icon.hash()),
                new Chunk(icon.name(), icon.encoding(), 0, icon.size(), icon.decoded(), 0, 0, hash))) {
                var invalid = new Page(2, List.of(member, new Member(1, new Icon(key, identity, bad))));
                var data = new byte[2][];
                check(new PageJob(owner, invalid).prepareImages(data) == Status.INVALID_REQUEST
                    && data[0] == null && data[1] == null, "whole page rejects non-presentation or mismatched chunk");
            }
            catalog.syncModels.remove(id);
            check(owner.validate(member) == Status.INVALID_REQUEST, "icon source missing from packet 03");
        } finally {
            Config.ENABLE_OPEN_YSM_SYNC_PROTOCOL = enabled;
            Config.RESTRICTED_AUTH = restricted;
        }
    }

    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
    }
}
