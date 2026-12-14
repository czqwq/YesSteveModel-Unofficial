package com.fox.ysmu.client;

import javax.annotation.Nullable;

import net.minecraft.util.ResourceLocation;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.sync.OpenYsmModelSyncClient;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.model.resource.YSMBinaryDeserializer;
import com.fox.ysmu.model.resource.YSMBinarySerializer;
import com.fox.ysmu.model.resource.pojo.RawYsmModel;
import com.fox.ysmu.network.message.SyncModelInfo;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import rip.ysm.security.YSMByteBuf;

/**
 * Offline regression fixture for the B3 client loading measurements.
 *
 * <p>
 * It drives the package-private time/GC/snapshot seams of {@link ClientPerfTimeline} and asserts the measurement
 * contract only; no Minecraft client, renderer or GL context is started. The scenarios pin the failures the old
 * implementation had:
 *
 * <ul>
 * <li>the default model and an applied model must not count as the target;</li>
 * <li>the target is accepted only after the render returned, with the requested model and matching skin;</li>
 * <li>a preview (GUI/HUD) draw is ignored even when it draws the requested model;</li>
 * <li>default and null requests wait without becoming the target or consuming the target budget;</li>
 * <li>a selection after the 600-frame waiting sample cap is still measured;</li>
 * <li>no selection reports NO_SELECTION at the waiting cap and keeps that result if the round ends, while a
 * non-default request that never draws is TIMEOUT;</li>
 * <li>a skin mismatch and a connection reset each produce an explicit outcome;</li>
 * <li>a new sync supersedes an unfinished round but not a round that already drew its target;</li>
 * <li>the sync-to-target window stops at 600 frames and marks truncation;</li>
 * <li>the 600 post-target frames include tail slow frames and adjacent frame-start intervals;</li>
 * <li>peak heap and GC count/time deltas are recorded per window;</li>
 * <li>publish and texture-upload statistics are recorded without changing the outcome;</li>
 * <li>a frame START overwrites a stale start, so a missing END cannot accumulate.</li>
 * </ul>
 */
public final class ClientPerfTimelineCheck {

    private static final int MS = 1_000_000;
    private static final long MB = 1024L * 1024L;
    private static final TestClock CLOCK = new TestClock();
    private static final TestGc GC = new TestGc();

    private static int passed;

    public static void main(String[] args) {
        try {
            run();
            System.out.println("CLIENT_PERF_TIMELINE_RESULT pass=" + passed + " fail=0");
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        defaultAppliedThenTarget();
        defaultRequestedThenTarget();
        sameIdSecondRoundAndSupersede();
        previewIsIgnored();
        renderSuccessGate();
        skinMismatch();
        noSelection();
        lateSelectionAfterWaitingCap();
        timeoutAt600Frames();
        connectionReset();
        fewerThan600PostTargetFrames();
        exactly600PostTargetFrames();
        tailSlowFramesAndPostTruncation();
        injectedHeapAndGc();
        publishAndUploadStatistics();
        startupProfileStages();
        startupProfileMissingAndTimeout();
        startupProfileConnectionReset();
        defaultDoesNotOwnTargetProfile();
        defaultUploadBeforeTargetDoesNotShiftDraw();
        missingEndDoesNotAccumulate();
        syncStartMidFrameDoesNotLeak();
        syncCompletionCountSemantics();
        perfTraceGatingAndStageFields();
        selectionSamplingTrace();
        selectionBoundaryTrace();
        selectionChangeDriven();
        selectionSnapshotClearedBySyncReset();
        footerFailureCountsWithoutDetail();
        sendTraceDoesNotCrossConnection();
        modelInfoRoundTrip();
    }

    /** default -> old applied -> requested target: only the third frame terminates the round. */
    private static void defaultAppliedThenTarget() {
        reset();
        ClientPerfTimeline.markSyncStart();

        frameWithDraw(5, report("target/main", "default/main", ClientPerfTimeline.DrawnKind.FALLBACK, false, true));
        ClientPerfTimeline.Snapshot afterDefault = require("default fallback");
        check(afterDefault.outcome() == null, "default fallback is not a terminal outcome");
        check(afterDefault.loadWindow().framesSeen() == 1, "default fallback frame is sampled");
        check(afterDefault.target() == null, "default fallback does not name a target");

        frameWithDraw(7, report("target/main", "old/main", ClientPerfTimeline.DrawnKind.APPLIED, false, true));
        ClientPerfTimeline.Snapshot afterApplied = require("applied fallback");
        check(afterApplied.outcome() == null, "applied model is not a terminal outcome");
        check(afterApplied.loadWindow().framesSeen() == 2, "applied frame is sampled");

        frameWithDraw(9, report("target/main", "target/main", ClientPerfTimeline.DrawnKind.REQUESTED, false, true));
        ClientPerfTimeline.Snapshot drawn = require("target draw");
        check(drawn.outcome() == ClientPerfTimeline.Outcome.TARGET_DRAWN, "target draw terminates the round");
        check("target/main".equals(drawn.target().getResourcePath()), "target draw records the requested model");
        check(drawn.loadWindow().framesSeen() == 3, "target frame is part of the sync-to-target window");
        check(drawn.loadWindow().complete(), "target draw completes the loading window");
        check(!drawn.loadWindow().truncated(), "target draw is not truncated");
        check(drawn.postWindow().framesSeen() == 0, "post-target window starts after the target frame");

        frame(3);
        frame(4);
        check(require("post frames").postWindow().framesSeen() == 2, "post-target frames are sampled");
    }

    /**
     * The real client sequence: the first frame asks for the built-in default (REQUESTED and drawn), then the local
     * selection arrives later, then the non-default target is drawn. Default/null frames are waiting samples, never
     * the target, and they do not consume the target phase's 600-frame budget.
     */
    private static void defaultRequestedThenTarget() {
        reset();
        ClientPerfTimeline.markSyncStart();

        frameWithDraw(5, defaultReport());
        ClientPerfTimeline.Snapshot afterDefault = require("default requested");
        check(afterDefault.outcome() == null, "requested default is not TARGET_DRAWN");
        check(afterDefault.target() == null, "requested default names no target");
        check(afterDefault.waitingWindow().framesSeen() == 1, "default request is sampled in the waiting window");
        check(afterDefault.loadWindow().framesSeen() == 0, "default request does not start the target window");
        check(afterDefault.postWindow().framesSeen() == 0, "default request does not start the post window");

        frameWithDraw(6, defaultReport());
        frameWithDraw(7, report(null, "default/main", ClientPerfTimeline.DrawnKind.FALLBACK, false, true));
        ClientPerfTimeline.Snapshot waiting = require("default and null waiting");
        check(waiting.outcome() == null, "null request does not end the round on the first frame");
        check(waiting.target() == null, "null request names no target");
        check(waiting.waitingWindow().framesSeen() == 3, "default and null frames are waiting samples");
        check(waiting.loadWindow().framesSeen() == 0, "waiting frames do not consume the target window");
        check(!waiting.waitingWindow().complete(), "the waiting window is still open before a selection");

        frameWithDraw(8, report("target/main", "target/main", ClientPerfTimeline.DrawnKind.REQUESTED, false, true));
        ClientPerfTimeline.Snapshot drawn = require("target after late selection");
        check(drawn.outcome() == ClientPerfTimeline.Outcome.TARGET_DRAWN, "late non-default request reaches its target");
        check("target/main".equals(drawn.target().getResourcePath()), "late target records the selected model");
        check(drawn.waitingWindow().framesSeen() == 3, "default/null samples stay in the waiting window");
        check(drawn.waitingWindow().complete(), "the waiting window completes when the selection is observed");
        check(drawn.loadWindow().framesSeen() == 1, "the target frame is the first target-phase sample");
        check(drawn.postWindow().framesSeen() == 0, "post window starts after the target frame");

        frame(3);
        frame(4);
        ClientPerfTimeline.Snapshot post = require("post after late selection");
        check(post.postWindow().framesSeen() == 2, "post window samples only frames after the target");
        check(post.waitingWindow().framesSeen() == 3, "later post frames do not mutate the waiting window");
    }

    /** A second sync for the same id measures its own round; only an unfinished round is SUPERSEDED. */
    private static void sameIdSecondRoundAndSupersede() {
        reset();
        ClientPerfTimeline.markSyncStart();
        drawTargetInFrame("target/main", 5);
        check(
            require("first target").outcome() == ClientPerfTimeline.Outcome.TARGET_DRAWN,
            "first same-id round reaches the target");

        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.Snapshot firstClosed = ClientPerfTimeline.lastClosedSnapshot();
        check(firstClosed != null, "closing the first round publishes a read-only snapshot");
        check(
            firstClosed.outcome() == ClientPerfTimeline.Outcome.TARGET_DRAWN,
            "a finished round is not SUPERSEDED by the next sync");
        check(firstClosed.postWindow().framesSeen() == 0, "closed target round reports its empty post window");
        check(!firstClosed.postWindow().complete(), "closed target round reports an incomplete post window");

        drawTargetInFrame("target/main", 6);
        ClientPerfTimeline.Snapshot second = require("second target");
        check(second.outcome() == ClientPerfTimeline.Outcome.TARGET_DRAWN, "same id draws again in the second round");
        check(second.roundId() > firstClosed.roundId(), "the second round has its own round id");
        check(ClientPerfTimeline.startupProfile().roundId() == second.roundId(),
            "the second round profile uses its own round id");

        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.Snapshot waitingClosed = ClientPerfTimeline.lastClosedSnapshot();
        check(waitingClosed != null, "superseding a waiting round publishes a snapshot");
        check(
            waitingClosed.outcome() == ClientPerfTimeline.Outcome.SUPERSEDED,
            "an unfinished round is explicitly SUPERSEDED");
        check(!waitingClosed.loadWindow().complete(), "superseded loading window is incomplete");
        check(!waitingClosed.loadWindow().truncated(), "supersede is not reported as the 600-frame truncation");
    }

    /** A preview that draws the requested model must not satisfy the world-pass target. */
    private static void previewIsIgnored() {
        reset();
        ClientPerfTimeline.markSyncStart();
        frameWithDraw(5, report("target/main", "target/main", ClientPerfTimeline.DrawnKind.REQUESTED, true, true));
        ClientPerfTimeline.Snapshot preview = require("preview");
        check(preview.outcome() == null, "preview draw is ignored");
        check(preview.target() == null, "preview draw does not name a target");
        check(preview.waitingWindow().framesSeen() == 1, "the frame around a preview is still sampled");
        check(preview.loadWindow().framesSeen() == 0, "a preview does not start the target window");

        frameWithDraw(6, report("target/main", "target/main", ClientPerfTimeline.DrawnKind.REQUESTED, false, true));
        ClientPerfTimeline.Snapshot drawn = require("world target after preview");
        check(drawn.outcome() == ClientPerfTimeline.Outcome.TARGET_DRAWN, "world draw after a preview still reaches the target");
        check(drawn.loadWindow().framesSeen() == 1, "the world target frame is the first target-phase sample");
    }

    /** A draw that did not return from the engine, or that drew another model under the requested kind, is ignored. */
    private static void renderSuccessGate() {
        reset();
        ClientPerfTimeline.markSyncStart();
        // The parent renderer returns normally for an invisible entity and catches a body exception, so the timeline
        // must receive rendered=false for both. The renderer's completed-body-draw counter supplies that flag.
        frameWithDraw(
            5,
            new ClientPerfTimeline.DrawReport(
                location("target/main"),
                location("target/main"),
                ClientPerfTimeline.DrawnKind.REQUESTED,
                false,
                true,
                false));
        frameWithDraw(
            5,
            new ClientPerfTimeline.DrawReport(
                location("target/main"),
                location("target/main"),
                ClientPerfTimeline.DrawnKind.REQUESTED,
                false,
                true,
                false));
        ClientPerfTimeline.Snapshot failed = require("failed render");
        check(failed.outcome() == null, "a render that did not return cannot be the target");
        check(failed.target() == null, "a failed render names no target");
        check(failed.loadWindow().framesSeen() == 2, "both invisible and throwing body passes stay in the load window");
        check(failed.postWindow().framesSeen() == 0, "a failed body pass does not start the post-target window");

        frameWithDraw(
            5,
            new ClientPerfTimeline.DrawReport(
                location("target/main"),
                location("other/main"),
                ClientPerfTimeline.DrawnKind.REQUESTED,
                false,
                true,
                true));
        ClientPerfTimeline.Snapshot mismatchedModel = require("mismatched drawn model");
        check(mismatchedModel.outcome() == null, "drawn model must equal the requested model");

        drawTargetInFrame("target/main", 5);
        check(
            require("target after gates").outcome() == ClientPerfTimeline.Outcome.TARGET_DRAWN,
            "the first eligible target after the gates terminates the round");
    }

    /** The requested model is drawn, but its selected skin was replaced by the model's own texture. */
    private static void skinMismatch() {
        reset();
        ClientPerfTimeline.markSyncStart();
        frameWithDraw(5, report("target/main", "target/main", ClientPerfTimeline.DrawnKind.REQUESTED, false, false));
        ClientPerfTimeline.Snapshot snapshot = require("skin mismatch");
        check(
            snapshot.outcome() == ClientPerfTimeline.Outcome.TARGET_TEXTURE_MISMATCH,
            "skin mismatch has its own outcome");
        check("target/main".equals(snapshot.target().getResourcePath()), "skin mismatch records the model it refused");
        check(snapshot.loadWindow().framesSeen() == 1, "skin mismatch frame is sampled");
        check(!snapshot.loadWindow().complete(), "skin mismatch does not complete the loading window");
        check(!snapshot.loadWindow().truncated(), "skin mismatch is not a timeout");
        check(snapshot.postWindow().framesSeen() == 0, "skin mismatch does not start the post window");
    }

    /**
     * No non-default request ever appears: null/default frames fill the waiting window. The sample cap marks the
     * window truncated but leaves the round open for a late selection; ending the round without any selection is
     * the explicit NO_SELECTION outcome - not TIMEOUT. The first frame alone must not conclude anything.
     */
    private static void noSelection() {
        reset();
        ClientPerfTimeline.markSyncStart();
        frameWithDraw(5, report(null, "default/main", ClientPerfTimeline.DrawnKind.FALLBACK, false, true));
        ClientPerfTimeline.Snapshot first = require("first null request");
        check(first.outcome() == null, "a null request does not end the round on the first frame");
        check(first.target() == null, "a null request names no target");
        check(first.waitingWindow().framesSeen() == 1, "a null request is a waiting sample");
        check(first.loadWindow().framesSeen() == 0, "a null request does not start the target window");

        for (int i = 1; i < 600; i++) {
            frameWithDraw(1, defaultReport());
        }
        ClientPerfTimeline.Snapshot atCap = require("waiting cap");
        check(
            atCap.outcome() == ClientPerfTimeline.Outcome.NO_SELECTION,
            "600 waiting frames report NO_SELECTION without a non-default request");
        check(atCap.target() == null, "the waiting cap names no target");
        check(atCap.waitingWindow().framesSeen() == 600, "the waiting cap keeps 600 samples");
        check(atCap.waitingWindow().truncated(), "the waiting cap marks the window truncated");
        check(!atCap.waitingWindow().complete(), "the waiting cap does not complete the waiting window");
        check(atCap.loadWindow().framesSeen() == 0, "the waiting cap never starts the target window");
        check(atCap.postWindow().framesSeen() == 0, "the waiting cap never starts the post window");

        // If the round ends here, the cap result stands as the final NO_SELECTION outcome.
        ClientPerfTimeline.resetForConnection();
        ClientPerfTimeline.Snapshot snapshot = ClientPerfTimeline.lastClosedSnapshot();
        check(snapshot != null, "the full waiting round publishes a closed snapshot");
        check(snapshot.outcome() == ClientPerfTimeline.Outcome.NO_SELECTION, "no selection ends as NO_SELECTION");
        check(snapshot.target() == null, "no selection names no target");
        check(snapshot.waitingWindow().framesSeen() == 600, "no selection keeps 600 waiting samples");
        check(snapshot.waitingWindow().truncated(), "no selection keeps the truncated waiting window");
        check(!snapshot.waitingWindow().complete(), "no selection does not complete the waiting window");
        check(snapshot.loadWindow().framesSeen() == 0, "no selection never starts the target window");
        check(snapshot.postWindow().framesSeen() == 0, "no selection never starts the post window");
    }

    /**
     * A late selection after the waiting sample cap must still start a fresh target window; this is the real-client
     * case where the selected model becomes selectable only after the first default frames.
     */
    private static void lateSelectionAfterWaitingCap() {
        reset();
        ClientPerfTimeline.markSyncStart();
        for (int i = 0; i < 600; i++) {
            frameWithDraw(1, defaultReport());
        }
        ClientPerfTimeline.Snapshot cap = require("late selection cap");
        check(
            cap.outcome() == ClientPerfTimeline.Outcome.NO_SELECTION,
            "the waiting cap reports NO_SELECTION before the late selection");
        check(cap.target() == null, "the late-selection cap names no target");
        check(cap.waitingWindow().truncated(), "the late-selection waiting window is truncated");

        frameWithDraw(5, report("target/main", "target/main", ClientPerfTimeline.DrawnKind.REQUESTED, false, true));
        ClientPerfTimeline.Snapshot drawn = require("late selection target");
        check(
            drawn.outcome() == ClientPerfTimeline.Outcome.TARGET_DRAWN,
            "a selection after the waiting cap is still measured");
        check("target/main".equals(drawn.target().getResourcePath()), "late selection records its target");
        check(drawn.waitingWindow().framesSeen() == 600, "late selection keeps the capped waiting samples");
        check(drawn.waitingWindow().truncated(), "late selection keeps the waiting truncation");
        check(drawn.waitingWindow().complete(), "late selection completes the waiting window on arrival");
        check(drawn.loadWindow().framesSeen() == 1, "late selection starts a fresh target window");
        check(drawn.postWindow().framesSeen() == 0, "late selection has no post frames before the next frame");
    }

    /** A non-default request that keeps falling back to the target cap is TIMEOUT, not NO_SELECTION. */
    private static void timeoutAt600Frames() {
        reset();
        ClientPerfTimeline.markSyncStart();
        for (int i = 0; i < 599; i++) {
            frameWithDraw(1, targetFallback());
        }
        ClientPerfTimeline.Snapshot waiting = require("before timeout");
        check(waiting.outcome() == null, "599 target-phase frames are still waiting");
        check(waiting.waitingWindow().framesSeen() == 0, "the target request starts no waiting frames");
        check(waiting.waitingWindow().complete(), "the waiting window completes at the first target request");
        check(waiting.loadWindow().framesSeen() == 599, "599 target frames are sampled before the cap");
        check(!waiting.loadWindow().truncated(), "the target window is not truncated before the cap");

        frameWithDraw(1, targetFallback());
        ClientPerfTimeline.Snapshot timeout = require("timeout");
        check(timeout.outcome() == ClientPerfTimeline.Outcome.TIMEOUT, "600 target frames without a draw time out");
        check(timeout.loadWindow().framesSeen() == 600, "timeout keeps exactly 600 target frame samples");
        check(timeout.loadWindow().truncated(), "timeout marks the target window as truncated");
        check(!timeout.loadWindow().complete(), "timeout does not complete the target window");
        check(timeout.postWindow().framesSeen() == 0, "timeout does not start the post window");

        frameWithDraw(1, targetFallback());
        check(
            require("after timeout").loadWindow().framesSeen() == 600,
            "frames after a timeout do not grow the target window");
    }

    /** A disconnect while waiting is an explicit CONNECTION_RESET and leaves the process-wide sync count alone. */
    private static void connectionReset() {
        reset();
        int completionsBefore = ClientPerfTimeline.syncCompletionCount();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.markSyncComplete(1, 2, 3);
        frame(5);
        frame(5);
        check(
            ClientPerfTimeline.syncCompletionCount() == completionsBefore + 1,
            "sync completion is counted once");
        ClientPerfTimeline.resetForConnection();
        ClientPerfTimeline.Snapshot closed = ClientPerfTimeline.lastClosedSnapshot();
        check(closed != null, "connection reset publishes the closed round");
        check(
            closed.outcome() == ClientPerfTimeline.Outcome.CONNECTION_RESET,
            "disconnect while waiting is CONNECTION_RESET");
        check(closed.waitingWindow().framesSeen() == 2, "connection reset keeps the waiting frames it saw");
        check(!closed.waitingWindow().complete(), "connection reset does not complete the waiting window");
        check(!closed.waitingWindow().truncated(), "connection reset is not the selection cap");
        check(closed.loadWindow().framesSeen() == 0, "connection reset never started the target window");
        check(closed.syncCompleted(), "connection reset snapshot remembers the sync had completed");
        check(ClientPerfTimeline.snapshot() == null, "connection reset clears the active round");
        check(
            ClientPerfTimeline.syncCompletionCount() == completionsBefore + 1,
            "connection reset does not reset the sync count");
    }

    /** A target followed by fewer than 600 frames is reported as an incomplete post-target window. */
    private static void fewerThan600PostTargetFrames() {
        reset();
        ClientPerfTimeline.markSyncStart();
        drawTargetInFrame("target/main", 5);
        for (int i = 0; i < 10; i++) {
            frame(1);
        }
        ClientPerfTimeline.resetForConnection();
        ClientPerfTimeline.Snapshot closed = ClientPerfTimeline.lastClosedSnapshot();
        check(closed != null, "short post window publishes a closed round");
        check(closed.outcome() == ClientPerfTimeline.Outcome.TARGET_DRAWN, "short post window keeps the target outcome");
        check(closed.postWindow().framesSeen() == 10, "short post window keeps its samples");
        check(!closed.postWindow().complete(), "short post window is not complete");
        check(!closed.postWindow().truncated(), "short post window is not the 600-frame truncation");
    }

    /** Closing a round exactly at 600 post-target frames reports a complete, untruncated window. */
    private static void exactly600PostTargetFrames() {
        reset();
        ClientPerfTimeline.markSyncStart();
        drawTargetInFrame("target/main", 5);
        for (int i = 0; i < 600; i++) {
            frame(1);
        }
        ClientPerfTimeline.resetForConnection();
        ClientPerfTimeline.Snapshot closed = ClientPerfTimeline.lastClosedSnapshot();
        check(closed != null, "exactly 600 post frames publishes a closed round");
        check(closed.postWindow().framesSeen() == 600, "exactly 600 post frames are kept");
        check(closed.postWindow().complete(), "exactly 600 post frames complete the window");
        check(!closed.postWindow().truncated(), "exactly 600 post frames are not truncated");
    }

    /** 600 post-target frames are complete; a 601st marks the window truncated. Tail slow frames stay in the data. */
    private static void tailSlowFramesAndPostTruncation() {
        reset();
        ClientPerfTimeline.markSyncStart();
        drawTargetInFrame("target/main", 5);
        for (int i = 0; i < 599; i++) {
            frame(1);
        }
        // A slow frame is both a long duration and a long gap between adjacent frame starts.
        CLOCK.advanceMillis(250);
        frame(250);
        ClientPerfTimeline.Snapshot complete = require("600 post frames");
        check(complete.postWindow().framesSeen() == 600, "600 post-target frames are sampled");
        check(complete.postWindow().complete(), "600 post-target frames complete the window");
        check(!complete.postWindow().truncated(), "exactly 600 frames are not truncated");
        check(complete.postWindow().maxNanos() == 250L * MS, "tail slow frame is the post-window maximum");
        check(
            complete.postWindow().intervalMaxNanos() >= 250L * MS,
            "tail slow frame is visible in start intervals");

        ClientPerfTimeline.beginFrame();
        ClientPerfTimeline.Snapshot truncated = require("601st post frame");
        check(truncated.postWindow().truncated(), "a 601st post-target frame marks the window truncated");
        check(truncated.postWindow().complete(), "the 600-frame window stays complete when truncated");
        check(truncated.postWindow().framesSeen() == 600, "truncation does not add a 601st sample");
        ClientPerfTimeline.endFrame();
    }

    /** Injected heap/GC observations must land in the right window and in the round total. */
    private static void injectedHeapAndGc() {
        reset();
        GC.set(100L * MB, 5L, 20L);
        ClientPerfTimeline.markSyncStart();

        ClientPerfTimeline.beginFrame();
        GC.set(150L * MB, 6L, 25L);
        CLOCK.advanceMillis(5);
        ClientPerfTimeline.endFrame();
        ClientPerfTimeline.Snapshot first = require("gc first frame");
        check(first.waitingWindow().framesSeen() == 1, "the no-request frame is a waiting frame");
        check(first.waitingWindow().peakHeapBytes() == 150L * MB, "waiting window records injected peak heap");
        check(first.waitingWindow().gcCountDelta() == 1L, "waiting window records injected GC count delta");
        check(first.waitingWindow().gcTimeDeltaMillis() == 5L, "waiting window records injected GC time delta");
        check(first.loadWindow().framesSeen() == 0, "the waiting frame does not enter the target window");

        ClientPerfTimeline.beginFrame();
        CLOCK.advanceMillis(2);
        GC.set(180L * MB, 7L, 30L);
        ClientPerfTimeline.markDrawnModel(
            report("target/main", "target/main", ClientPerfTimeline.DrawnKind.REQUESTED, false, true));
        CLOCK.advanceMillis(2);
        ClientPerfTimeline.endFrame();
        ClientPerfTimeline.Snapshot target = require("gc target");
        check(target.loadWindow().framesSeen() == 1, "the target frame is the first target-phase sample");
        check(target.loadWindow().peakHeapBytes() == 180L * MB, "target frame peak heap is included");
        check(target.loadWindow().gcCountDelta() == 0L, "target window GC baseline starts at the selection");
        check(target.loadWindow().gcTimeDeltaMillis() == 0L, "target window GC time baseline starts at the selection");
        check(target.gcCountDelta() == 2L, "round total keeps the waiting and target GC deltas");
        check(target.gcTimeDeltaMillis() == 10L, "round total keeps the waiting and target GC time");

        ClientPerfTimeline.beginFrame();
        GC.set(200L * MB, 8L, 40L);
        CLOCK.advanceMillis(3);
        ClientPerfTimeline.endFrame();
        ClientPerfTimeline.Snapshot post = require("gc post");
        check(post.postWindow().peakHeapBytes() == 200L * MB, "post window records its own peak heap");
        check(post.postWindow().gcCountDelta() == 1L, "post window counts GCs after the target");
        check(post.postWindow().gcTimeDeltaMillis() == 10L, "post window counts GC time after the target");
        check(post.peakHeapBytes() == 200L * MB, "round total keeps the overall peak heap");
        check(post.gcCountDelta() == 3L, "round total keeps the overall GC count delta");
        check(post.gcTimeDeltaMillis() == 20L, "round total keeps the overall GC time delta");
    }

    /** Publish/upload records are statistics only and must not terminate or otherwise steer the round. */
    private static void publishAndUploadStatistics() {
        reset();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.markPublish(2L * MS, 1);
        ClientPerfTimeline.markPublish(5L * MS, 3);
        ClientPerfTimeline.markTextureUploads(10L * MS, 4, 2);
        ClientPerfTimeline.markTextureUploads(20L * MS, 6, 7);
        ClientPerfTimeline.Snapshot snapshot = require("publish stats");
        check(snapshot.outcome() == null, "publish/upload records do not decide the outcome");
        check(snapshot.publishCalls() == 2L, "publish calls are counted");
        check(snapshot.publishedTotal() == 4L, "published models are summed");
        check(snapshot.publishNanosTotal() == 7L * MS, "publish time is summed");
        check(snapshot.publishNanosMax() == 5L * MS, "publish time maximum is kept");
        check(snapshot.uploadCalls() == 2L, "upload batches are counted");
        check(snapshot.uploadsTotal() == 10L, "uploaded textures are summed");
        check(snapshot.uploadNanosTotal() == 30L * MS, "upload time is summed");
        check(snapshot.uploadNanosMax() == 20L * MS, "upload time maximum is kept");
        check(snapshot.pendingModelsMax() == 7, "pending upload models maximum is kept");
    }

    /** Stage attribution from sync through selection/request/build/publish/upload/draw, with exact clock deltas. */
    private static void startupProfileStages() {
        reset();
        ClientPerfTimeline.markSyncStart();
        CLOCK.advanceMillis(2);
        ClientPerfTimeline.markSelection(location("target"));
        CLOCK.advanceMillis(3);
        ClientPerfTimeline.markBuildQueued(location("target"), 1, 2);
        CLOCK.advanceMillis(4);
        ClientPerfTimeline.markBuildStarted(location("target"));
        CLOCK.advanceMillis(50);
        ClientPerfTimeline.markBuildFinished(location("target"));
        CLOCK.advanceMillis(6);
        ClientPerfTimeline.markGeometryPublished(location("target"));
        CLOCK.advanceMillis(7);
        ClientPerfTimeline.markUploadQueued(location("target"));
        CLOCK.advanceMillis(8);
        ClientPerfTimeline.markUploadComplete(location("target"));
        CLOCK.advanceMillis(9);
        ClientPerfTimeline.markDrawnModel(
            report("target/main", "target/main", ClientPerfTimeline.DrawnKind.REQUESTED, false, true));

        ClientPerfTimeline.StartupProfile profile = ClientPerfTimeline.startupProfile();
        check(profile.outcome() == ClientPerfTimeline.Outcome.TARGET_DRAWN, "profile keeps the target outcome");
        check(profile.syncToSelectionNanos() == 2L * MS, "profile sync-to-selection delta");
        check(profile.selectionToRequestNanos() == 3L * MS, "profile selection-to-request delta");
        check(profile.requestToBuildStartNanos() == 4L * MS, "profile request-to-build-start delta");
        check(profile.buildNanos() == 50L * MS, "profile build delta");
        check(profile.publishQueueNanos() == 6L * MS, "profile build-finish-to-publish delta");
        check(profile.requestToPublishNanos() == 60L * MS, "profile request-to-publish delta");
        check(profile.publishToUploadNanos() == 15L * MS, "profile publish-to-upload-complete delta");
        check(profile.uploadQueueNanos() == 7L * MS, "profile publish-to-upload-queue delta");
        check(profile.uploadNanos() == 8L * MS, "profile upload delta");
        check(profile.uploadToDrawNanos() == 9L * MS, "profile upload-to-draw delta");
        check(profile.syncToDrawNanos() == 89L * MS, "profile sync-to-draw delta");
        check(profile.geometryCount() == 1 && profile.textureCount() == 2, "profile records build and texture counts");
        check("target".equals(profile.model().getResourcePath()), "profile records the selected model");
    }

    /** Missing stages stay -1 and a timeout still reports the stages that did happen. */
    private static void startupProfileMissingAndTimeout() {
        reset();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.markSyncComplete(1, 0, 2);
        ClientPerfTimeline.StartupProfile missing = ClientPerfTimeline.startupProfile();
        check(missing.syncToSelectionNanos() == -1L, "missing selection is -1");
        check(missing.selectionToRequestNanos() == -1L, "missing request is -1");
        check(missing.requestToPublishNanos() == -1L, "missing publish is -1");
        check(missing.publishToUploadNanos() == -1L, "missing upload is -1");
        check(missing.uploadToDrawNanos() == -1L, "missing draw is -1");
        check(missing.syncToDrawNanos() == -1L, "missing sync-to-draw is -1");
        check(missing.cacheHit() && missing.cacheHits() == 2 && missing.downloaded() == 0,
            "profile reports a cache-hit round");

        reset();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.markSelection(location("target"));
        ClientPerfTimeline.markBuildQueued(location("target"), 1, 1);
        CLOCK.advanceMillis(5);
        ClientPerfTimeline.markBuildStarted(location("target"));
        CLOCK.advanceMillis(10);
        ClientPerfTimeline.markBuildFinished(location("target"));
        for (int i = 0; i < 600; i++) {
            frameWithDraw(1, targetFallback());
        }
        ClientPerfTimeline.StartupProfile timeout = ClientPerfTimeline.startupProfile();
        check(timeout.outcome() == ClientPerfTimeline.Outcome.TIMEOUT, "profile reports a timeout outcome");
        check(timeout.buildNanos() == 10L * MS, "timeout keeps the completed build stage");
        check(timeout.publishToUploadNanos() == -1L && timeout.uploadToDrawNanos() == -1L,
            "timeout leaves unreached upload/draw stages as -1");
    }

    /** A connection boundary reports the last closed profile with the stages it actually reached. */
    private static void startupProfileConnectionReset() {
        reset();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.markSelection(location("target"));
        ClientPerfTimeline.markBuildQueued(location("target"), 1, 1);
        CLOCK.advanceMillis(5);
        ClientPerfTimeline.markBuildStarted(location("target"));
        CLOCK.advanceMillis(10);
        ClientPerfTimeline.markBuildFinished(location("target"));
        CLOCK.advanceMillis(5);
        ClientPerfTimeline.markGeometryPublished(location("target"));
        ClientPerfTimeline.resetForConnection();

        ClientPerfTimeline.StartupProfile closed = ClientPerfTimeline.startupProfile();
        check(closed.outcome() == ClientPerfTimeline.Outcome.CONNECTION_RESET,
            "connection reset keeps its profile outcome");
        check(closed.requestToPublishNanos() == 20L * MS, "connection reset keeps the reached publish stage");
        check(closed.publishToUploadNanos() == -1L && closed.uploadToDrawNanos() == -1L,
            "connection reset leaves unreached upload/draw stages as -1");
    }

    /** Default selection/build/upload before the real target must not populate the target profile. */
    private static void defaultDoesNotOwnTargetProfile() {
        reset();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.markSelection(location("default"));
        ClientPerfTimeline.markBuildQueued(location("default"), 9, 9);
        ClientPerfTimeline.markBuildStarted(location("default"));
        CLOCK.advanceMillis(20);
        ClientPerfTimeline.markBuildFinished(location("default"));
        ClientPerfTimeline.markGeometryPublished(location("default"));
        ClientPerfTimeline.markUploadComplete(location("default"));
        ClientPerfTimeline.StartupProfile waiting = ClientPerfTimeline.startupProfile();
        check(waiting.model() == null, "default selection is not the target model");
        check(waiting.syncToSelectionNanos() == -1L, "default selection does not set target selection");
        check(waiting.requestToBuildStartNanos() == -1L && waiting.buildNanos() == -1L,
            "default build does not fill target build stages");
        check(waiting.publishToUploadNanos() == -1L && waiting.uploadToDrawNanos() == -1L,
            "default upload/draw does not fill target upload/draw stages");
        check(waiting.geometryCount() == 0 && waiting.textureCount() == 0,
            "default request does not fill target geometry/texture counts");

        CLOCK.advanceMillis(3);
        ClientPerfTimeline.markSelection(location("target"));
        CLOCK.advanceMillis(4);
        ClientPerfTimeline.markBuildQueued(location("target"), 2, 3);
        CLOCK.advanceMillis(5);
        ClientPerfTimeline.markBuildStarted(location("target"));
        CLOCK.advanceMillis(30);
        ClientPerfTimeline.markBuildFinished(location("target"));
        CLOCK.advanceMillis(6);
        ClientPerfTimeline.markGeometryPublished(location("target"));
        CLOCK.advanceMillis(7);
        ClientPerfTimeline.markUploadComplete(location("target"));
        CLOCK.advanceMillis(8);
        ClientPerfTimeline.markDrawnModel(
            report("target/main", "target/main", ClientPerfTimeline.DrawnKind.REQUESTED, false, true));

        ClientPerfTimeline.StartupProfile target = ClientPerfTimeline.startupProfile();
        check("target".equals(target.model().getResourcePath()), "profile switches to the real target after default");
        check(target.selectionToRequestNanos() == 4L * MS, "target selection-to-request is measured from target");
        check(target.buildNanos() == 30L * MS, "target build delta is used");
        check(target.uploadToDrawNanos() == 8L * MS, "target upload-to-draw starts at target upload completion");
        check(target.geometryCount() == 2 && target.textureCount() == 3,
            "target geometry/texture counts are used");
    }

    /** The target's own uploadComplete is the uploadToDraw origin, not the earlier default upload. */
    private static void defaultUploadBeforeTargetDoesNotShiftDraw() {
        reset();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.markSelection(location("default"));
        ClientPerfTimeline.markBuildQueued(location("default"), 1, 1);
        ClientPerfTimeline.markGeometryPublished(location("default"));
        ClientPerfTimeline.markUploadComplete(location("default"));
        CLOCK.advanceMillis(100);

        ClientPerfTimeline.markSelection(location("target"));
        ClientPerfTimeline.markBuildQueued(location("target"), 1, 1);
        ClientPerfTimeline.markBuildStarted(location("target"));
        CLOCK.advanceMillis(10);
        ClientPerfTimeline.markBuildFinished(location("target"));
        ClientPerfTimeline.markGeometryPublished(location("target"));
        CLOCK.advanceMillis(2);
        ClientPerfTimeline.markUploadComplete(location("target"));
        CLOCK.advanceMillis(3);
        ClientPerfTimeline.markDrawnModel(
            report("target/main", "target/main", ClientPerfTimeline.DrawnKind.REQUESTED, false, true));

        ClientPerfTimeline.StartupProfile profile = ClientPerfTimeline.startupProfile();
        check(profile.publishToUploadNanos() == 2L * MS, "publish-to-upload uses the target upload completion");
        check(profile.uploadToDrawNanos() == 3L * MS, "upload-to-draw does not use the default upload time");
    }

    /** Without a non-default selection, default events leave the whole target profile at -1. */
    private static void noTargetProfileStaysMissing() {
        reset();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.markSelection(location("default"));
        ClientPerfTimeline.markBuildQueued(location("default"), 9, 9);
        ClientPerfTimeline.markBuildStarted(location("default"));
        ClientPerfTimeline.markBuildFinished(location("default"));
        ClientPerfTimeline.markGeometryPublished(location("default"));
        ClientPerfTimeline.markUploadQueued(location("default"));
        ClientPerfTimeline.markUploadComplete(location("default"));
        ClientPerfTimeline.StartupProfile profile = ClientPerfTimeline.startupProfile();
        check(profile.model() == null, "no target model without a non-default selection");
        check(profile.syncToSelectionNanos() == -1L && profile.selectionToRequestNanos() == -1L,
            "no target selection/request remains -1");
        check(profile.requestToBuildStartNanos() == -1L && profile.buildNanos() == -1L,
            "no target build remains -1");
        check(profile.publishToUploadNanos() == -1L && profile.uploadToDrawNanos() == -1L,
            "no target upload/draw remains -1");
        check(profile.syncToDrawNanos() == -1L, "no target draw remains -1");
    }

    /** START always replaces the previous start; a missing END must not become a 1005 ms frame. */
    private static void missingEndDoesNotAccumulate() {
        reset();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.beginFrame();
        CLOCK.advanceMillis(1000);
        ClientPerfTimeline.beginFrame();
        CLOCK.advanceMillis(5);
        ClientPerfTimeline.endFrame();
        ClientPerfTimeline.Snapshot snapshot = require("missing end");
        check(snapshot.waitingWindow().framesSeen() == 1, "only the frame with an END is counted");
        check(snapshot.waitingWindow().maxNanos() == 5L * MS, "missing END does not accumulate into the next frame");
        check(snapshot.waitingWindow().intervalMaxNanos() == 1000L * MS, "adjacent frame starts still see the gap");
        check(snapshot.loadWindow().framesSeen() == 0, "a no-request frame stays out of the target window");
    }

    /** A sync start in the middle of a frame closes that frame into the old round instead of leaking it forward. */
    private static void syncStartMidFrameDoesNotLeak() {
        reset();
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.beginFrame();
        CLOCK.advanceMillis(100);
        ClientPerfTimeline.markSyncStart();
        CLOCK.advanceMillis(50);
        ClientPerfTimeline.endFrame();
        ClientPerfTimeline.Snapshot active = require("mid-frame sync");
        check(active.waitingWindow().framesSeen() == 0, "the new round does not inherit the open frame");
        check(active.loadWindow().framesSeen() == 0, "the new round starts no target window");
        ClientPerfTimeline.Snapshot closed = ClientPerfTimeline.lastClosedSnapshot();
        check(closed != null, "mid-frame sync closes the old round");
        check(closed.outcome() == ClientPerfTimeline.Outcome.SUPERSEDED, "mid-frame sync supersedes the old round");
        check(closed.waitingWindow().framesSeen() == 1, "the old round keeps the waiting frame it had started");
        check(closed.waitingWindow().maxNanos() == 100L * MS, "the closed frame keeps its partial duration");
        check(closed.loadWindow().framesSeen() == 0, "the old round never started a target window");
    }

    /** syncCompletionCount keeps its old meaning: successful syncs only, never reset by a connection boundary. */
    private static void syncCompletionCountSemantics() {
        reset();
        int baseline = ClientPerfTimeline.syncCompletionCount();
        ClientPerfTimeline.markSyncComplete(1, 0, 0);
        check(ClientPerfTimeline.syncCompletionCount() == baseline + 1, "sync completion increments once");
        ClientPerfTimeline.markSyncComplete(1, 0, 0);
        check(ClientPerfTimeline.syncCompletionCount() == baseline + 2, "every completion increments");
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.resetForConnection();
        check(ClientPerfTimeline.syncCompletionCount() == baseline + 2, "connection reset keeps the sync count");
        check(ClientPerfTimeline.snapshot() == null, "completion without a draw keeps no active round after reset");
    }

    /**
     * The opt-in stage trace allocates and records nothing while it is off - every emission point takes a nullable
     * trace and returns before formatting, so "off" is exactly the old behaviour - and every stage that ran is
     * recorded as a non-negative duration while it is on.
     */
    private static void perfTraceGatingAndStageFields() {
        reset();
        ClientPerfTimeline.installPerfTraceForTest(false);
        check(!ClientPerfTimeline.perfTraceEnabled(), "stage trace is off when the switch is off");
        check(ClientPerfTimeline.beginRegistrationTrace("gated") == null, "no trace object is allocated while off");
        ClientPerfTimeline.clearRegistrationTracesForTest();
        ClientPerfTimeline.noteSelectionSample(1L * MS, location("target"));
        check(ClientPerfTimeline.selectionSampleCountForTest() == 0L, "selection sampling records nothing while off");

        ClientPerfTimeline.installPerfTraceForTest(true);
        check(ClientPerfTimeline.perfTraceEnabled(), "stage trace can be forced on for the check");
        ClientPerfTimeline.RegistrationTrace trace = ClientPerfTimeline.beginRegistrationTrace("traced");
        check(trace != null, "tracing on creates one trace");
        check(trace.totalNanos == -1L, "a fresh trace has no total yet");
        trace.path = "cache";
        trace.outcome = "queued-cache";
        trace.generation = 7L;
        trace.publishGeneration = 7L;
        trace.cacheVerifyNanos = 2L * MS;
        trace.decryptNanos = 3L * MS;
        // Synthetic value must stay below the wall clock elapsed since beginRegistrationTrace; the production
        // trace's total covers its real parse. Using 5 ms here made the assertion compare against a fabricated value
        // larger than the test's own elapsed time.
        trace.deserializeNanos = 1L;
        trace.footerNanos = 1L * MS;
        trace.bridgeNanos = 1L * MS;
        trace.sidecarNanos = 2L * MS;
        trace.queueWaitNanos = 4L * MS;
        trace.publishNanos = 6L * MS;
        trace.registerAllNanos = 5L * MS;
        ClientPerfTimeline.logRegistrationTrace(trace);
        ClientPerfTimeline.logRegistrationPublish(trace);
        check(trace.totalNanos >= 0L, "registration total is recorded");
        check(trace.totalNanos >= trace.deserializeNanos, "registration total covers the parse");
        check(trace.registerAllNanos >= 0L && trace.registerAllNanos <= trace.publishNanos,
            "the registerAll stage is inside the publish stage");
        check(ClientPerfTimeline.registrationTraceForTest("traced") == trace, "the trace is recorded by model id");
        check(!trace.generationStale && !trace.connectionOverridden,
            "a matched publish is neither stale nor overridden");
        ClientPerfTimeline.installPerfTraceForTest(null);
    }

    /** Tick-END selection sampling is counted without touching the round's outcome or frame windows. */
    private static void selectionSamplingTrace() {
        reset();
        ClientPerfTimeline.installPerfTraceForTest(true);
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.markSelection(location("target"));
        ClientPerfTimeline.noteSelectionSample(2L * MS, location("target"));
        check(ClientPerfTimeline.selectionSampleCountForTest() == 1L, "one tick sample is counted");
        ClientPerfTimeline.markBuildQueued(location("target"), 1, 1);
        ClientPerfTimeline.Snapshot snapshot = require("selection sampling");
        check(snapshot.outcome() == null, "selection sampling does not conclude the round");
        check(snapshot.waitingWindow().framesSeen() == 0, "selection sampling adds no frame samples");
        check(snapshot.loadWindow().framesSeen() == 0, "selection sampling starts no target window");
        ClientPerfTimeline.installPerfTraceForTest(null);
    }

    /**
     * The opt-in selection boundary trace: while off it allocates no receipt and emits no boundary; while on it
     * reports the integrated-server send-to-receive half, the receive-to-tick half, the tick-read cost and the
     * round-relative sync deltas. It also keeps a "packet applied but the tick still reads the old model" line
     * without losing the receipt, so the later tick that finally shows the new model still reports its full delta.
     */
    private static void selectionBoundaryTrace() {
        reset();
        ClientPerfTimeline.installPerfTraceForTest(false);
        ClientPerfTimeline.noteSelectionPacketReceived(7, 1L, "ysmu:target", 6_000_000_000L, 1_000L, -1L);
        check(
            ClientPerfTimeline.selectionReceiptCountForTest() == 0,
            "selection boundary keeps no receipt while the trace is off");
        ClientPerfTimeline.noteSelectionTickBoundary(7, location("target"), MS);
        check(
            ClientPerfTimeline.lastSelectionBoundaryForTest() == null,
            "selection boundary emits nothing while the trace is off");

        reset();
        ClientPerfTimeline.installPerfTraceForTest(true);
        ClientPerfTimeline.markSyncStart();
        CLOCK.advanceMillis(10);
        ClientPerfTimeline.markSyncComplete(1, 0, 1);
        CLOCK.advanceMillis(2);
        long sentAt = CLOCK.nanoTime();
        CLOCK.advanceMillis(28);
        long receivedAt = CLOCK.nanoTime();
        ClientPerfTimeline.noteSelectionPacketReceived(7, 1L, "ysmu:target", receivedAt, 1_000L, sentAt);
        check(ClientPerfTimeline.selectionReceiptCountForTest() == 1, "one traced packet leaves one receipt");
        ClientPerfTimeline.noteSelectionApplyOutcome(7, 1L, "applied-model-changed");
        CLOCK.advanceMillis(5);
        ClientPerfTimeline.markSelection(location("target"));
        ClientPerfTimeline.noteSelectionTickBoundary(7, location("target"), 2L * MS);
        ClientPerfTimeline.SelectionBoundary boundary = ClientPerfTimeline.lastSelectionBoundaryForTest();
        check(boundary != null, "an observed packet and tick produce a boundary");
        check("packet-then-tick".equals(boundary.outcome()), "matching packet and tick name the boundary");
        check(boundary.sendToReceiveNanos() == 28L * MS, "same-JVM send-to-receive delta");
        check(boundary.receiveToTickNanos() == 5L * MS, "receive-to-tick delta");
        check(boundary.tickSampleNanos() == 2L * MS, "tick-read cost is carried into the boundary");
        check(boundary.syncCompleteToSendNanos() == 2L * MS, "sync-complete-to-enqueue delta");
        check(boundary.syncToSelectionNanos() == 45L * MS, "sync-to-selection delta");
        check(boundary.syncToReceiveNanos() == 40L * MS, "sync-to-receive delta");
        check(boundary.syncCompleteToReceiveNanos() == 30L * MS, "sync-complete-to-receive delta");
        check(
            "applied-model-changed".equals(boundary.applyOutcome()),
            "the receipt carries the client-task apply outcome");
        check(ClientPerfTimeline.selectionReceiptCountForTest() == 0, "a reported boundary drops its receipt");

        reset();
        ClientPerfTimeline.installPerfTraceForTest(true);
        ClientPerfTimeline.markSyncStart();
        CLOCK.advanceMillis(5);
        ClientPerfTimeline.markSelection(location("target"));
        ClientPerfTimeline.noteSelectionTickBoundary(7, location("target"), MS);
        ClientPerfTimeline.SelectionBoundary unprompted = ClientPerfTimeline.lastSelectionBoundaryForTest();
        check(unprompted != null, "a selection without a traced packet still reports a boundary");
        check(
            "tick-without-packet".equals(unprompted.outcome()),
            "a local selection without a traced packet has its own outcome");
        check(
            unprompted.sendToReceiveNanos() == -1L && unprompted.receiveToTickNanos() == -1L,
            "a packetless boundary leaves the packet halves at -1");
        check(
            unprompted.syncCompleteToSendNanos() == -1L && unprompted.syncCompleteToReceiveNanos() == -1L,
            "a packetless boundary leaves the sync-complete deltas at -1");
        check(unprompted.syncToSelectionNanos() == 5L * MS, "a packetless boundary still reports sync-to-selection");

        reset();
        ClientPerfTimeline.installPerfTraceForTest(true);
        ClientPerfTimeline.markSyncStart();
        CLOCK.advanceMillis(10);
        ClientPerfTimeline.markSyncComplete(1, 0, 1);
        ClientPerfTimeline.markSelection(location("target"));
        ClientPerfTimeline.noteSelectionTickBoundary(7, location("target"), MS);
        check(
            "tick-without-packet".equals(ClientPerfTimeline.lastSelectionBoundaryForTest().outcome()),
            "the first tick establishes the locally read model");

        CLOCK.advanceMillis(3);
        long otherReceivedAt = CLOCK.nanoTime();
        long otherSentAt = otherReceivedAt - 5L * MS;
        ClientPerfTimeline.noteSelectionPacketReceived(7, 2L, "ysmu:other", otherReceivedAt, 2_000L, otherSentAt);
        ClientPerfTimeline.noteSelectionApplyOutcome(7, 2L, "applied-model-changed");
        CLOCK.advanceMillis(4);
        ClientPerfTimeline.noteSelectionTickBoundary(7, location("target"), MS);
        ClientPerfTimeline.SelectionBoundary notYet = ClientPerfTimeline.lastSelectionBoundaryForTest();
        check(notYet != null, "an applied packet the tick has not observed still reports a boundary");
        check(
            "packet-arrived-tick-not-yet".equals(notYet.outcome()),
            "an applied packet the tick has not observed has its own outcome");
        check(notYet.receiveToTickNanos() == 4L * MS, "the not-yet line reports how long the tick has waited");
        check(notYet.syncCompleteToSendNanos() == -2L * MS, "a pre-sync-complete enqueue keeps its negative sign");
        check(
            ClientPerfTimeline.selectionReceiptCountForTest() == 1,
            "the not-yet line keeps the receipt for the later tick");

        CLOCK.advanceMillis(2);
        ClientPerfTimeline.noteSelectionTickBoundary(7, location("target"), MS);
        check(
            ClientPerfTimeline.lastSelectionBoundaryForTest() == notYet,
            "a repeated not-yet tick emits no second line");
        CLOCK.advanceMillis(4);
        ClientPerfTimeline.noteSelectionTickBoundary(7, location("other"), MS);
        ClientPerfTimeline.SelectionBoundary later = ClientPerfTimeline.lastSelectionBoundaryForTest();
        check(later != notYet, "the tick that finally sees the packet reports its own boundary");
        check("packet-then-tick".equals(later.outcome()), "the retained receipt still resolves packet-then-tick");
        check(later.receiveToTickNanos() == 10L * MS, "the retained receipt reports the full receive-to-tick wait");
        check(ClientPerfTimeline.selectionReceiptCountForTest() == 0, "the resolved receipt is dropped");

        ClientPerfTimeline.noteSelectionPacketReceived(7, 3L, "ysmu:fourth", CLOCK.nanoTime(), 3_000L, -1L);
        ClientPerfTimeline.noteSelectionApplyOutcome(7, 3L, "applied");
        ClientPerfTimeline.noteSelectionTickBoundary(7, location("fifth"), MS);
        check(
            "tick-other-model".equals(ClientPerfTimeline.lastSelectionBoundaryForTest().outcome()),
            "a tick that changed to another model reports tick-other-model");
        ClientPerfTimeline.installPerfTraceForTest(null);
    }

    /**
     * The selection snapshot is change-driven and clears on an empty/default selection: A → null → new round → B must
     * prefill nothing from A, a default selection must not survive into the next round, and repeating A must not read
     * the clock again (the per-tick caller only reaches this method on a real change).
     */
    private static void selectionChangeDriven() {
        reset();
        ClientPerfTimeline.markSyncStart();
        CLOCK.advanceMillis(5);
        ClientPerfTimeline.markSelection(location("a"));
        ClientPerfTimeline.markSelection(null);
        CLOCK.advanceMillis(5);
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.StartupProfile empty = ClientPerfTimeline.startupProfile();
        check(empty.model() == null, "an empty selection does not prefill the next round");
        check(empty.syncToSelectionNanos() == -1L, "an empty selection leaves the next round's selection time unset");
        CLOCK.advanceMillis(3);
        ClientPerfTimeline.markSelection(location("b"));
        ClientPerfTimeline.StartupProfile next = ClientPerfTimeline.startupProfile();
        check(next.model() != null && "b".equals(next.model().getResourcePath()),
            "the next round records its own selection");
        check(next.syncToSelectionNanos() == 3L * MS, "the next round times B from its own arrival, not a stale A");

        reset();
        ClientPerfTimeline.markSyncStart();
        CLOCK.advanceMillis(2);
        ClientPerfTimeline.markSelection(location("a"));
        CLOCK.advanceMillis(1);
        ClientPerfTimeline.markSelection(location("default"));
        CLOCK.advanceMillis(1);
        ClientPerfTimeline.markSyncStart();
        ClientPerfTimeline.StartupProfile afterDefault = ClientPerfTimeline.startupProfile();
        check(afterDefault.model() == null && afterDefault.syncToSelectionNanos() == -1L,
            "a default selection clears the cached model");

        reset();
        ClientPerfTimeline.markSyncStart();
        CLOCK.advanceMillis(4);
        ClientPerfTimeline.markSelection(location("a"));
        int reads = CLOCK.reads();
        CLOCK.advanceMillis(3);
        ClientPerfTimeline.markSelection(location("a"));
        check(CLOCK.reads() == reads, "a repeated selection reads no clock");
        check(ClientPerfTimeline.startupProfile().syncToSelectionNanos() == 4L * MS,
            "a repeated selection keeps the first observation's timestamp");
        ClientPerfTimeline.markSelection(null);
        check(CLOCK.reads() == reads, "clearing the selection reads no clock");
    }

    /**
     * P2-07: A → sync/connection reset → null → new round → B. {@code resetConnectionState()} clears the path cache
     * and the timeline snapshot in one step, because a path-only clear makes the following
     * {@code updateLocalPlayerSelection(null)} a no-op ({@code null == null}) and the next {@code markSyncStart()}
     * would prefill A, making B look like an already-recorded selection. The new round must start with no selection
     * and time B from B's own arrival, with the optional trace both off and on.
     */
    private static void selectionSnapshotClearedBySyncReset() {
        for (boolean trace : new boolean[] { false, true }) {
            reset();
            ClientPerfTimeline.installPerfTraceForTest(trace);
            try {
                OpenYsmModelSyncClient.resetLocalPlayerSelection();
                ClientPerfTimeline.markSyncStart();
                CLOCK.advanceMillis(5);
                OpenYsmModelSyncClient.updateLocalPlayerSelection(location("a"));
                OpenYsmModelSyncClient.resetConnectionState();
                OpenYsmModelSyncClient.updateLocalPlayerSelection(null);
                CLOCK.advanceMillis(5);
                ClientPerfTimeline.markSyncStart();
                ClientPerfTimeline.StartupProfile empty = ClientPerfTimeline.startupProfile();
                check(empty.model() == null,
                    "P2-07 trace=" + trace + ": a sync reset does not prefill the previous round's selection");
                check(empty.syncToSelectionNanos() == -1L,
                    "P2-07 trace=" + trace + ": the new round starts without a selection timestamp");
                CLOCK.advanceMillis(3);
                OpenYsmModelSyncClient.updateLocalPlayerSelection(location("b"));
                ClientPerfTimeline.StartupProfile next = ClientPerfTimeline.startupProfile();
                check(next.model() != null && "b".equals(next.model().getResourcePath()),
                    "P2-07 trace=" + trace + ": the new round records B, not the previous A");
                check(next.syncToSelectionNanos() == 3L * MS,
                    "P2-07 trace=" + trace + ": B is timed from its own arrival");
            } finally {
                ClientPerfTimeline.installPerfTraceForTest(null);
                OpenYsmModelSyncClient.resetLocalPlayerSelection();
            }
        }
    }

    /**
     * P2-08: the Java fallback's footer is parsed by a separate call, so its failure has to reach the lightweight
     * summary with the detailed profile off. The payload is the production serializer's own stream (empty model,
     * footer disabled) followed by a truncated footer: the body still parses and only {@code parseYSMFooter} fails.
     */
    private static void footerFailureCountsWithoutDetail() throws Exception {
        boolean nativeBefore = Config.ENABLE_RUST_NATIVE;
        Config.ENABLE_RUST_NATIVE = false;
        try {
            byte[] truncatedFooter;
            try (YSMByteBuf payload = YSMBinarySerializer.serialize(new RawYsmModel(), 32, false)) {
                // unkInt1 != 0 means a random string follows, but the stream ends here, exactly like a truncated
                // export footer. The modern body before it is intact.
                payload.writeVarInt(1);
                truncatedFooter = payload.toArray();
            }
            for (boolean detail : new boolean[] { false, true }) {
                YSMBinaryDeserializer.installProfileTraceForTest(detail);
                YSMBinaryDeserializer.DeserializeSummary before = YSMBinaryDeserializer.summary();
                boolean threw = false;
                try (YSMBinaryDeserializer deserializer = new YSMBinaryDeserializer(truncatedFooter, 32)) {
                    RawYsmModel footer = deserializer.deserializeKeepOpen();
                    try {
                        deserializer.parseYSMFooter(footer);
                    } catch (RuntimeException expected) {
                        threw = true;
                    }
                }
                YSMBinaryDeserializer.DeserializeSummary after = YSMBinaryDeserializer.summary();
                check(threw, "P2-08 detail=" + detail + ": the truncated footer still fails");
                check(after.failures() - before.failures() == 1L,
                    "P2-08 detail=" + detail + ": the footer failure reaches the light summary");
                check(after.decodes() - before.decodes() == 1L,
                    "P2-08 detail=" + detail + ": the failed decode is counted exactly once");
                if (detail) {
                    YSMBinaryDeserializer.DeserializeProfileSnapshot profile = YSMBinaryDeserializer
                        .lastProfileForTest();
                    check(profile != null && "footer".equals(profile.failure),
                        "P2-08 detail on: the footer failure is still profiled");
                    check(profile.footerNanos >= 0L, "P2-08 detail on: the footer phase is still timed");
                }
            }
        } finally {
            YSMBinaryDeserializer.installProfileTraceForTest(null);
            Config.ENABLE_RUST_NATIVE = nativeBefore;
        }
    }

    /**
     * P3-01: the integrated-server enqueue table is per connection. A send recorded before a connection boundary must
     * not pair with a receive for the same entity id and intent afterwards, while a send from the new connection still
     * does. Intent matching stays exact.
     */
    private static void sendTraceDoesNotCrossConnection() {
        SyncModelInfo.installPerfTraceForTest(true);
        try {
            SyncModelInfo.resetSendTracesForConnection();
            sendSelectionPacket(456);
            long first = SyncModelInfo.sendTraceEnqueuedAtForTest(456, 0L);
            check(first >= 0L, "P3-01: a same-jvm send is available to its own connection");

            ClientPerfTimeline.resetForConnection();
            OpenYsmModelSyncClient.clearConnectionState();
            check(SyncModelInfo.sendTraceEnqueuedAtForTest(456, 0L) == -1L,
                "P3-01: a connection boundary drops the previous send record");

            sendSelectionPacket(456);
            long second = SyncModelInfo.sendTraceEnqueuedAtForTest(456, 0L);
            check(second >= 0L, "P3-01: the new connection records its own send for the same entity and intent");
            check(SyncModelInfo.sendTraceEnqueuedAtForTest(456, 1L) == -1L,
                "P3-01: an intent mismatch still reports unavailable");
        } finally {
            SyncModelInfo.installPerfTraceForTest(null);
            SyncModelInfo.resetSendTracesForConnection();
        }
    }

    private static void sendSelectionPacket(int entityId) {
        ByteBuf buffer = Unpooled.buffer();
        try {
            new SyncModelInfo(entityId, null).toBytes(buffer);
        } finally {
            buffer.release();
        }
    }

    /**
     * P2-03: the diagnostic model id must come from the EEP sub-tag. A real {@link ExtendedModelInfo} written through
     * {@link SyncModelInfo#toBytes} and read back through {@link SyncModelInfo#fromBytes} has to keep {@code ysmu:probe};
     * reading the root tag (the old shape) always yielded an empty string. The wire layout itself is unchanged: the
     * round trip consumes exactly int + NBT + long and parses.
     */
    private static void modelInfoRoundTrip() {
        ExtendedModelInfo info = new ExtendedModelInfo(null);
        info.setModelAndTexture(location("probe"), location("probe_skin"));
        ByteBuf buffer = Unpooled.buffer();
        try {
            // Force the switch off for the send half so an ambient developer switch cannot call the server-side
            // enqueue diagnostics from this offline fixture; only the receive half needs the trace.
            SyncModelInfo.installPerfTraceForTest(false);
            try {
                new SyncModelInfo(42, info).toBytes(buffer);
            } finally {
                SyncModelInfo.installPerfTraceForTest(null);
            }
            SyncModelInfo inbound = new SyncModelInfo();
            SyncModelInfo.installPerfTraceForTest(true);
            try {
                inbound.fromBytes(buffer);
            } finally {
                SyncModelInfo.installPerfTraceForTest(null);
            }
            check("ysmu:probe".equals(inbound.traceModelIdForTest()),
                "model info round trip keeps the diagnostic model id from the EEP sub-tag");
            check(!buffer.isReadable(), "model info round trip consumes the whole packet");
        } finally {
            buffer.release();
            SyncModelInfo.installPerfTraceForTest(null);
        }
    }

    private static void reset() {
        CLOCK.reset();
        GC.reset();
        ClientPerfTimeline.resetTestState();
        ClientPerfTimeline.installTestClock(CLOCK);
        ClientPerfTimeline.installTestGcSource(GC);
    }

    private static void frame(long durationMillis) {
        ClientPerfTimeline.beginFrame();
        CLOCK.advanceMillis(durationMillis);
        ClientPerfTimeline.endFrame();
    }

    private static void frameWithDraw(long durationMillis, ClientPerfTimeline.DrawReport report) {
        ClientPerfTimeline.beginFrame();
        CLOCK.advanceMillis(durationMillis / 2L);
        ClientPerfTimeline.markDrawnModel(report);
        CLOCK.advanceMillis(durationMillis - durationMillis / 2L);
        ClientPerfTimeline.endFrame();
    }

    private static void drawTargetInFrame(String model, long durationMillis) {
        frameWithDraw(
            durationMillis,
            report(model, model, ClientPerfTimeline.DrawnKind.REQUESTED, false, true));
    }

    /** The built-in fallback reported as a requested model, exactly as the real client's first frames do. */
    private static ClientPerfTimeline.DrawReport defaultReport() {
        return new ClientPerfTimeline.DrawReport(
            ClientPerfTimeline.DEFAULT_MAIN_MODEL,
            ClientPerfTimeline.DEFAULT_MAIN_MODEL,
            ClientPerfTimeline.DrawnKind.REQUESTED,
            false,
            true,
            true);
    }

    /** A non-default request that keeps drawing the fallback model; it must end as TIMEOUT, not NO_SELECTION. */
    private static ClientPerfTimeline.DrawReport targetFallback() {
        return report("target/main", "default/main", ClientPerfTimeline.DrawnKind.FALLBACK, false, true);
    }

    private static ClientPerfTimeline.DrawReport report(@Nullable String requestedModel, @Nullable String drawnModel,
        ClientPerfTimeline.DrawnKind kind, boolean preview, boolean textureMatched) {
        return new ClientPerfTimeline.DrawReport(
            location(requestedModel),
            location(drawnModel),
            kind,
            preview,
            textureMatched,
            true);
    }

    @Nullable
    private static ResourceLocation location(@Nullable String path) {
        return path == null ? null : new ResourceLocation("ysmu", path);
    }

    private static ClientPerfTimeline.Snapshot require(String label) {
        ClientPerfTimeline.Snapshot snapshot = ClientPerfTimeline.snapshot();
        if (snapshot == null) {
            throw new AssertionError(label + ": no active round");
        }
        return snapshot;
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
        passed++;
        System.out.println("PASS " + label);
    }

    private static final class TestClock implements ClientPerfTimeline.NanoClock {

        private long now = 5_000_000_000L;
        private int reads;

        @Override
        public long nanoTime() {
            reads++;
            return now;
        }

        private void advanceMillis(long millis) {
            now += millis * MS;
        }

        private int reads() {
            return reads;
        }

        private void reset() {
            now = 5_000_000_000L;
            reads = 0;
        }
    }

    private static final class TestGc implements ClientPerfTimeline.GcSource {

        private long heap;
        private long count;
        private long time;

        @Override
        public ClientPerfTimeline.GcSnapshot snapshot() {
            return new ClientPerfTimeline.GcSnapshot(heap, count, time);
        }

        private void set(long usedHeapBytes, long collectionCount, long collectionTimeMillis) {
            heap = usedHeapBytes;
            count = collectionCount;
            time = collectionTimeMillis;
        }

        private void reset() {
            set(64L * MB, 0L, 0L);
        }
    }
}
