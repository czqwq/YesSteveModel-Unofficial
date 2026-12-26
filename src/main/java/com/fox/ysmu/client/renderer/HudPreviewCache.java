package com.fox.ysmu.client.renderer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.entity.player.EntityPlayer;

import org.lwjgl.opengl.GL11;

import com.fox.ysmu.Config;
import com.fox.ysmu.client.render.AppliedModelRegistry;
import com.fox.ysmu.eep.ExtendedModelInfo;
import com.fox.ysmu.util.FboCache;
import com.fox.ysmu.util.RenderUtil;

/**
 * Caches the HUD player preview (selfie model, the Alt+P one) in an off-screen
 * framebuffer so the full GeckoLib animation + render pipeline runs at a bounded
 * rate instead of on every frame; intermediate frames just blit the cached texture.
 *
 * <p>
 * The cache uses a <b>screen-sized</b> FBO and delegates to
 * {@link RenderUtil#renderPlayerEntity} which expects GUI-scaled coordinates.
 * The projection matrix is left as-is (already set up by the HOTBAR overlay
 * event) — we only intercept the framebuffer target.
 *
 * <h3>When it re-renders</h3>
 * Two triggers only:
 * <ul>
 * <li><b>Discrete changes</b> — held item, armour, configured position/scale,
 * resolution, the model the player is drawn with, or an explicit {@link #invalidate()}.
 * Applied immediately; they are rare and a delayed one reads as a glitch.</li>
 * <li><b>The rate policy</b> (see the constants below) — everything else,
 * including angle tracking. It used to be that any body-yaw change over
 * 0.001 deg forced an immediate re-render, which meant the preview re-baked on
 * every frame while the player was turning, whatever the budget said.</li>
 * </ul>
 * A covering screen skips the preview entirely (see {@code ClientEventHandler}).
 *
 * <p>
 * In first person this pass is the <b>only</b> one advancing the self player's
 * animation (vanilla does not render the local player in the world there), so the
 * rate gets a second, hard bound — see {@link #HUD_SOLE_DRIVER_MAX_SKIP_FRAMES} and
 * {@link #HUD_MIN_HZ}.
 *
 * <p>
 * <b>Provenance.</b> Ported from the reference branch's
 * {@code client/renderer/HudPreviewCache.java} (its row 44). Upstream
 * ({@code tmp/YesSteveModel-dev-1.20}) has <b>no</b> HUD FBO cache at all — grep of that tree for
 * {@code HudPreviewCache}/{@code FboCache}/{@code GUI_HUD_PREVIEW_CACHE} finds nothing — so the whole feature
 * is the reference's own, and the reference is the only authority for its shape. There is therefore no upstream
 * behaviour to check the rate policy against; what <em>was</em> re-read against this port and against 1.7.10 is
 * every GL call ({@code FboCache} is byte-identical to the reference's, and 1.7.10's
 * {@code Framebuffer#bindFramebuffer(false)} really does leave the viewport alone —
 * {@code build/rfg/minecraft-src/java/net/minecraft/client/shader/Framebuffer.java:197-208} — which is why the
 * explicit {@code glViewport} below is needed rather than decorative), every divisor in the policy, and the
 * {@link #HUD_SOLE_DRIVER_MAX_SKIP_FRAMES} bound. See that constant and {@link #render}.
 */
public class HudPreviewCache {

    private final FboCache fboCache = new FboCache();
    private boolean needsUpdate = true;

    // Snapshot for change detection
    private double prevScale;
    private double prevYawOffset;
    private int prevItemHash;
    private int prevArmorHash;
    private Presentation prevPresentation;

    // ExtraPlayerScreen.java:14-34 draws every frame. In this port's FBO, the intrinsic default (no
    // applied model yet) and vanilla must still differ when CustomHumanoidEntity.java:152-164 denies display.
    record Presentation(boolean vanilla, AppliedModelRegistry.Applied applied) {

        Presentation {
            if (vanilla) applied = null;
        }
    }

    // Screen dimensions (pixels) when the FBO was last rendered
    private int prevScreenW;
    private int prevScreenH;

    // ── Adaptive refresh rate ───────────────────────────────────────────────
    //
    // The preview is refreshed on a *rate* policy, not a frame-count policy: the
    // rate is expressed in Hz and integrated with a wall-clock accumulator.
    //
    // budgetMsPerSec : how much of every second the preview may cost (15 %)
    // budgetHz = budgetMsPerSec / renderCostMs (cost measured below)
    // frameHz = 1000 / frameDeltaMs
    // targetHz = clamp(min(budgetHz, frameHz, MAX_HZ), MIN_HZ, MAX_HZ)
    //
    // Why not a frame count: "refresh every N frames" silently couples the rate to the
    // frame rate — the same N was ~60 Hz at 400 fps and 3.75 Hz at 60 fps, so the
    // *low*-fps case (exactly where the preview is already the bottleneck) got the
    // choppiest preview. In Hz the policy means the same thing on every machine, and
    // MIN_HZ keeps the preview readable when the frame rate is low, at the cost of
    // exceeding the budget there. That trade is deliberate: a frozen preview is a
    // visible regression, overspending is not. The floor itself is 5 Hz rather than
    // the reference's 12 Hz: a 12 Hz floor is above the frame rate of a slow client,
    // so it forced a bake every frame and defeated this whole policy (see HUD_MIN_HZ).

    /** Share of wall-clock time the HUD preview may cost (15 % -> 150 ms per second). */
    private static final float HUD_BUDGET_MS_PER_SEC = 150.0F;
    /** Never refresh faster than this, however cheap the preview gets. */
    private static final float HUD_MAX_HZ = 120.0F;
    /**
     * Never refresh slower than this, however expensive the preview gets — this is the readability floor for the
     * "selfie" model, not a cost guard: it deliberately overspends the budget at low frame rates so the doll keeps
     * animating instead of freezing.
     *
     * <p>
     * <b>5 Hz, not the reference's 12 Hz (owner decision).</b> A spark profile of the stuttering ticks put this
     * bake at ~44 % of the analyzed window on a client running below 12 fps: with a 12 Hz floor the target interval
     * was shorter than the frame interval, so the FBO cache re-baked on every frame and could not throttle at all —
     * exactly where throttling matters most. 5 Hz keeps the doll visibly animating (a frame every 200 ms) while
     * letting the policy actually skip frames between ~5 and 12 fps; see {@link #render} for the sole-driver
     * starvation bound, which still caps the gap independently of this floor.
     */
    private static final float HUD_MIN_HZ = 5.0F;
    /** Floor for the measured cost, only to keep the division finite. */
    private static final float HUD_MIN_RENDER_COST_MS = 0.1F;
    /** Ignore frame deltas above this (pause menu, chunk load, alt-tab). */
    private static final float HUD_MAX_FRAME_DELTA_MS = 200.0F;

    // ── Second bound: "this pass is the only thing driving the animation" ────
    //
    // The rate policy above answers "how much may the preview cost". In first person
    // it is also the *only* pass that advances the self player's animation, so the
    // policy alone answers the wrong question: with no upper bound it would allow
    // 120 Hz, and before HUD_FRAME_RATIO existed the sole-driver branch baked on *every*
    // frame (at 1381 fps that is 1381 x 0.5 ms = 69 % of wall clock — measured in the
    // reference). Two things keep it sane:
    //
    // HUD_FRAME_RATIO — the target may never exceed 3/4 of the frame rate.
    // HUD_SOLE_DRIVER_... — the pass may not be *starved* either (see below).

    /**
     * Fraction of the frame rate the target refresh rate may use. 3/4 means "bake at
     * most 3 frames out of 4", so one frame in four reuses the cached texture:
     * 90 Hz when the frame rate is locked to 120, 120 Hz (the general ceiling) from
     * 160 fps up. Chosen from measurement in the reference, not taste.
     */
    private static final float HUD_FRAME_RATIO = 0.75F;

    /**
     * Hardest allowed pass interval, in render frames, while this pass is the only
     * animation pass.
     *
     * <p>
     * <b>Adapted from the reference, and the one place where the derivation could not be carried over.</b>
     * The reference writes this as {@code OpenYsmPlayerControllerRuntime.safePassWindowFrames()}
     * ({@code RE_ENTRY_FRAMES - 2} = {@code 10 - 2} = 8; reference
     * {@code OpenYsmPlayerControllerRuntime.java:1917}, {@code :1938-1952}), because in its tree a pass parked
     * longer than that window was read by {@code isReEntry} as "the model was switched away and back", which
     * re-armed {@code setAnimation} and restarted every animation from tick 0. <b>This port's controller runtime
     * has no re-entry detection at all</b> — {@code OpenYsmPlayerControllerRuntime} here holds no
     * {@code lastActiveFrame}/{@code RE_ENTRY_FRAMES} (grep of {@code src/main/java} finds neither), so there is
     * no live window to derive the number from and no re-entry hazard to avoid. The reference's own value is
     * kept as a fixed upper bound on the pass interval, which is still the property worth having in first
     * person: the doll's animation is sampled only by this pass there, so it must not be starved. If this port
     * ever grows a re-entry window, re-derive this from it instead of leaving it at 8.
     *
     * <p>
     * Package-private so a test can pin the relation, as the reference's {@code HudPreviewSoleDriverBoundTest}
     * does; this port has no such test (its write scope is production code).
     */
    static final int HUD_SOLE_DRIVER_MAX_SKIP_FRAMES = 8;

    /** Window over which the published {@link Stats} are averaged. */
    private static final long STAT_WINDOW_NANOS = 500_000_000L;

    private long lastFrameNanos;
    private float smoothFrameDeltaMs = 16.0F; // start at ~60fps
    /**
     * Render every frame instead of honouring the refresh-rate policy, for the HUD position config screen.
     * <p>
     * Port-specific (owner-defined): while {@code ExtraPlayerConfigScreen} is open the real HUD is what the player
     * drags, so it has to follow the drag immediately. The normal policy is capped at {@link #HUD_MIN_HZ} (5 Hz) for
     * cheap frames, which would make the doll trail the cursor by up to 200 ms. This is the same code path as
     * {@code Config.GUI_HUD_PREVIEW_CACHE = false} — render straight to the screen, no FBO — but driven by the screen
     * rather than by the user's cache switch, so the switch keeps its meaning. Cleared by the caller on the next HUD
     * frame after the screen closes.
     */
    private boolean forceLive;
    /**
     * Smoothed cost of one full preview re-render, in ms, measured around
     * {@link RenderUtil#renderPlayerEntity}. First sample seeds it directly.
     */
    private float smoothRenderCostMs = 0.0F;
    /**
     * Wall-clock credit towards the next periodic refresh. Owned here rather than
     * handed to {@link FboCache#checkAndResize}: that method resets its own
     * countdown whenever the interval <b>value</b> differs from the previous frame,
     * which is fine for a fixed step but fatal for a measured one — a drifting
     * estimate made the comparison differ every frame, so the countdown reset every
     * frame and the cache re-rendered on 100 % of frames instead of ~50 %. Measured
     * in the reference from a spark profile: re-renders per frame went 0.48 -> 1.01.
     * This port passes the constant 0 to {@code checkAndResize} for the same reason.
     */
    private double refreshAccumMs = 0.0D;

    /**
     * Render frames since the preview last actually re-baked. Only the sole-driver
     * branch reads it (as a hard bound, {@link #HUD_SOLE_DRIVER_MAX_SKIP_FRAMES}).
     */
    private int framesSinceBake;

    // ── Published stats ─────────────────────────────────────────────────────
    /**
     * Written on the client thread once per {@link #STAT_WINDOW_NANOS}; read by the
     * F3 debug lines.
     */
    private final Stats stats = new Stats();

    private long statWindowStartNanos;
    private int statWindowFrames;
    private int statWindowBakes;
    private double statWindowBakeMs;
    private double statWindowBlitMs;
    private int statWindowMaxGap;
    private boolean statWindowSoleDriver;
    private double statWindowTargetHzSum;

    /**
     * Snapshot of the preview's measured refresh behaviour. {@link #bakeHz} is the
     * FBO refresh rate — the rate the paperdoll animation is actually sampled at,
     * i.e. its "effective frame rate". Negative fields mean "no sample yet".
     *
     * <p>
     * Kept from the reference class. The consumer there is its F3 text readout
     * (reference {@code client/ClientEventHandler.java:391-432}), which this port does not carry: that
     * method also prints reference-only counters ({@code PreviewRefreshPolicy},
     * {@code MolangPhysicsRuntime.evaluationsPerFrame()}) this tree does not have, so porting it would mean
     * inventing a reduced version. {@link #stats()} is therefore published but currently unread.
     */
    public static final class Stats {

        /** False when {@code Config.GUI_HUD_PREVIEW_CACHE} is off (no FBO at all). */
        public boolean cacheEnabled = true;
        /** Bakes per second, averaged over the last window. */
        public float bakeHz = -1.0F;
        /** What the rate policy asked for over the same window. */
        public float targetHz = -1.0F;
        /** The frame rate the policy was working against. */
        public float frameHz = -1.0F;
        /** Bakes per rendered frame (1.0 = the cache never hits). */
        public float bakesPerFrame = -1.0F;
        /** Average cost of one bake (the full model pipeline). */
        public float bakeCostMs = -1.0F;
        /** Average cost of the cached-texture blit that runs every frame. */
        public float blitCostMs = -1.0F;
        /**
         * Largest gap, in render frames, between two bakes inside the window. This is
         * the number to compare against the controller's re-entry window.
         */
        public int maxGapFrames = -1;
        /** True while first person, where this pass is the only animation pass. */
        public boolean soleDriver;
    }

    /**
     * Fed once per frame, whether or not the model is re-rendered this frame.
     * Returns this frame's delta in ms (clamped), and updates the frame-rate EMA.
     *
     * <p>
     * Uses {@link System#nanoTime()} rather than {@code Minecraft.getSystemTime()}:
     * the latter is integer milliseconds, and at 300-500 fps a frame is 2-3 ms and a
     * preview re-render is under 1 ms, so millisecond quantisation would both bias
     * the cost estimate low (many samples round to 0) and make the frame delta
     * uselessly coarse.
     */
    private float trackFrameTime() {
        long now = System.nanoTime();
        float dtMs = lastFrameNanos == 0 ? 0.0F : (now - lastFrameNanos) / 1.0e6F;
        lastFrameNanos = now;
        if (dtMs > 0.0F && dtMs < HUD_MAX_FRAME_DELTA_MS) {
            smoothFrameDeltaMs = smoothFrameDeltaMs * 0.9F + dtMs * 0.1F;
        }
        return Math.min(dtMs, HUD_MAX_FRAME_DELTA_MS);
    }

    /** The frame rate the rate policy sizes itself against, in Hz. */
    private float currentFrameHz() {
        float frameMs = (smoothFrameDeltaMs > 0.0F && !Float.isInfinite(smoothFrameDeltaMs)) ? smoothFrameDeltaMs
            : 16.0F;
        return 1000.0F / Math.max(frameMs, 0.5F);
    }

    /**
     * The refresh rate this preview is allowed to run at, in Hz.
     *
     * @param soleDriver true in first person, where this pass is the only one
     *                   advancing the self player's animation: the rate then also gets
     *                   a *lower* bound (the re-entry window). That bound is expressed
     *                   in frames and re-checked every frame in {@link #render}; the
     *                   term here only keeps the displayed target honest.
     */
    private float targetRefreshHz(boolean soleDriver) {
        if (!(smoothRenderCostMs > 0.0F) || Float.isInfinite(smoothRenderCostMs)) {
            // Never measured (or a degenerate sample): assume the preview is
            // expensive rather than free, so a bad estimate cannot pin the rate high.
            return HUD_MIN_HZ;
        }
        float costMs = Math.max(smoothRenderCostMs, HUD_MIN_RENDER_COST_MS);
        float budgetHz = HUD_BUDGET_MS_PER_SEC / costMs;
        float frameHz = currentFrameHz();
        float hz = Math.min(budgetHz, Math.min(frameHz * HUD_FRAME_RATIO, HUD_MAX_HZ));
        if (soleDriver) {
            // Never target an interval wider than the controller's re-entry window (in the
            // reference; a plain starvation bound here — see the constant).
            hz = Math.max(hz, frameHz / HUD_SOLE_DRIVER_MAX_SKIP_FRAMES);
        }
        if (!(hz > 0.0F)) {
            return HUD_MIN_HZ;
        }
        return Math.max(hz, HUD_MIN_HZ);
    }

    /**
     * Advance the refresh clock by one frame; true when the periodic refresh is due.
     *
     * <p>
     * A time accumulator rather than a frame countdown, so the *average* rate is
     * exactly {@code targetHz} even when frame times jitter. Credit is dropped when a
     * single frame covers several intervals (pause menu, chunk load, the model screen
     * closing) instead of being paid back as a catch-up burst.
     */
    private boolean refreshDue(float dtMs, float targetHz) {
        refreshAccumMs += dtMs;
        double intervalMs = 1000.0D / targetHz;
        if (refreshAccumMs < intervalMs) {
            return false;
        }
        refreshAccumMs -= intervalMs;
        if (refreshAccumMs >= intervalMs) {
            refreshAccumMs %= intervalMs;
        }
        return true;
    }

    /** Fold one frame into the published statistics, and republish once per window. */
    private void publishStats(boolean baked, float bakeMs, double blitMs, int gapFrames, boolean soleDriver,
        float targetHz) {
        long now = System.nanoTime();
        if (statWindowStartNanos == 0L) {
            statWindowStartNanos = now;
        }
        statWindowFrames++;
        if (baked) {
            statWindowBakes++;
        }
        statWindowBakeMs += bakeMs;
        statWindowBlitMs += blitMs;
        statWindowMaxGap = Math.max(statWindowMaxGap, gapFrames);
        statWindowSoleDriver = soleDriver;
        statWindowTargetHzSum += targetHz;

        long elapsed = now - statWindowStartNanos;
        if (elapsed < STAT_WINDOW_NANOS) {
            return;
        }
        float seconds = elapsed / 1.0e9F;
        stats.cacheEnabled = true;
        stats.bakeHz = statWindowBakes / seconds;
        stats.targetHz = statWindowFrames > 0 ? (float) (statWindowTargetHzSum / statWindowFrames) : -1.0F;
        stats.frameHz = currentFrameHz();
        stats.bakesPerFrame = statWindowBakes / (float) statWindowFrames;
        // Per-bake cost, not per-frame: baking happens on a minority of frames, so
        // dividing by the frame count would report the bake cost scaled by the hit rate.
        stats.bakeCostMs = statWindowBakes > 0 ? (float) (statWindowBakeMs / statWindowBakes) : 0.0F;
        stats.blitCostMs = statWindowFrames > 0 ? (float) (statWindowBlitMs / statWindowFrames) : 0.0F;
        stats.maxGapFrames = statWindowMaxGap;
        stats.soleDriver = statWindowSoleDriver;

        statWindowStartNanos = now;
        statWindowFrames = 0;
        statWindowBakes = 0;
        statWindowBakeMs = 0.0D;
        statWindowBlitMs = 0.0D;
        statWindowMaxGap = 0;
        statWindowTargetHzSum = 0.0D;
    }

    /** Latest measured refresh behaviour — for the F3 debug lines (see {@link Stats}). */
    public Stats stats() {
        return stats;
    }

    public HudPreviewCache() {
        needsUpdate = true;
    }

    public void invalidate() {
        needsUpdate = true;
    }

    /**
     * Forces the every-frame path ({@link #forceLive}) on or off. Called once per HUD frame by
     * {@code ClientEventHandler#onRenderScreen}, which sets it from "is the HUD position config screen open".
     * See {@link #forceLive} for why the screen needs it.
     */
    public void setForceLive(boolean value) {
        this.forceLive = value;
    }

    /**
     * Release the off-screen FBO and forget what was baked into it.
     * <p>
     * Nothing else frees this cache's {@link FboCache}: the instance is a client-wide static
     * ({@code ClientEventHandler#hudPreviewCache}), so without this call its colour texture and depth renderbuffer -
     * one full-size framebuffer, {@code 2 * w * h * 4} bytes, i.e. ~16.6 MB at 1920x1080 and ~66 MB at 3840x2160 -
     * stayed allocated for the rest of the process after disconnecting, and while the cache was switched off.
     * <p>
     * <b>Client thread only</b> (it deletes GL objects); the connection-level caller
     * ({@code ClientEventHandler#clearClientRuntimeState}) runs on the Netty/server thread and therefore queues this
     * onto the client thread, the same way it handles the preview pose cache.
     * <p>
     * Resets the state that describes the deleted texture so the next bake re-derives all of it: {@code needsUpdate}
     * makes the next frame bake, and the measured cost is cleared so the rate policy re-seeds from a fresh sample
     * instead of sizing itself from a bake that no longer exists in the same form.
     */
    public void delete() {
        fboCache.delete();
        needsUpdate = true;
        framesSinceBake = 0;
        refreshAccumMs = 0.0D;
        prevPresentation = null;
        prevScreenW = 0;
        prevScreenH = 0;
        smoothRenderCostMs = 0.0F;
    }

    /**
     * Render the HUD player preview — either re-renders the model to the
     * off-screen FBO (cache miss) or draws the cached FBO texture (cache hit).
     * <p>
     * <b>Must be called from the HOTBAR overlay event</b> so that the GUI
     * projection matrix is already active.
     */
    public void render(EntityPlayer player, double posX, double posY, double scale, double yawOffset,
        float partialTicks) {
        Minecraft mc = Minecraft.getMinecraft();

        // ── Cache disabled: render directly every frame (no optimisation) ──
        // This is the reference's own semantics for GUI_HUD_PREVIEW_CACHE=false, and it is what makes the switch
        // a real switch rather than a lie. Note that the smoother is still advanced exactly once per frame on this
        // path: renderPlayerEntity consumes lastPolledFollow when someone polled and otherwise calls
        // HudFollowState.update itself (RenderUtil#consumePolledFollowOrUpdate), so pollHudDisplayBodyYaw is not
        // needed here — and calling it as well would be the double advance that method's own HUD_SMOOTH_DUP_DT
        // guard exists to tolerate.
        //
        // The FBO is released here rather than kept warm for a later re-enable: while the cache is off nothing binds
        // it, so holding it is holding a full-size framebuffer for a texture no frame reads. It is idempotent
        // (delete() null-checks), and the switch going back on re-creates it through checkAndResize, which returns
        // true for a null FBO and therefore bakes the frame it comes back on.
        //
        // forceLive rides the same branch for the HUD position config screen (see the field's javadoc): the player
        // is dragging the real HUD there, so it must be re-rendered every frame rather than served from the FBO.
        if (!Config.GUI_HUD_PREVIEW_CACHE || forceLive) {
            stats.cacheEnabled = false;
            delete();
            RenderUtil.renderPlayerEntity(player, posX, posY, (float) scale, (float) yawOffset, -500, partialTicks);
            return;
        }
        stats.cacheEnabled = true;

        // ── Poll the follow-mode smoother ──
        // This MUST run once per frame whatever we decide below: it advances the
        // time-based low-pass that renderPlayerEntity consumes via lastPolledFollow
        // (see RenderUtil.pollHudDisplayBodyYaw). Its *value* is no longer used for
        // invalidation — angle tracking goes through the rate policy like everything
        // else, so that turning cannot pin the preview at the full frame rate.
        RenderUtil.pollHudDisplayBodyYaw(player, partialTicks);

        int itemHash = heldItemHash(player);
        int armorHash = armorHash(player);
        ScaledResolution res = new ScaledResolution(mc, mc.displayWidth, mc.displayHeight);
        int screenW = mc.displayWidth;
        int screenH = mc.displayHeight;

        // Discrete changes: applied immediately. They happen rarely and a delayed
        // held-item / armour / scale update reads as a glitch rather than as lag.
        // The model the player is drawn with belongs in that list as well, and this is the port-specific half: the
        // reference has no applied-model record, because its binding lives per entity and a model swap is a single
        // target switch there. Here a swap can be anything from a selection that just finished loading to a refusal
        // that made the renderer keep the model already on screen (AppliedModelRegistry), and the paper doll is baked
        // into an FBO - without this it would keep the previous model's bake until the next periodic refresh, while
        // the world already shows the new one.
        var info = ExtendedModelInfo.get(player);
        boolean vanilla = Config.DISABLE_SELF_MODEL || info != null && info.isDisabled();
        var presentation = new Presentation(vanilla, AppliedModelRegistry.applied(player));
        boolean discreteDirty = screenW != prevScreenW || screenH != prevScreenH
            || itemHash != prevItemHash
            || armorHash != prevArmorHash
            || scale != prevScale
            || yawOffset != prevYawOffset
            || !presentation.equals(prevPresentation);

        // ── Where the rate policy gets a second bound ──
        // In first person vanilla does not render the local player in the world at all
        // (`RenderGlobal.renderEntities` skips `entity == renderViewEntity` unless
        // `thirdPersonView != 0` and the player is not sleeping). So this render is the
        // ONLY pass that advances the self player's animation and controller state
        // machine, which cuts both ways:
        //
        // * Throttling it saves nothing on a *visible* model — the model is drawn here
        // and nowhere else, so a lower rate is a lower animation sampling rate, not
        // a removed duplicate. Hence HUD_MIN_HZ and the lower bound in
        // targetRefreshHz(soleDriver=true).
        // * In the reference this also collided with its controller runtime's re-entry
        // detection (parked for more than RE_ENTRY_FRAMES render frames meant the
        // model was switched away and back, so `setAnimation` re-armed and every
        // animation restarted from tick 0). THIS PORT HAS NO re-entry detection — see
        // HUD_SOLE_DRIVER_MAX_SKIP_FRAMES — so only the first point applies here; the
        // hard frame bound is carried as a starvation bound, not as a re-entry fix.
        //
        // A pass that is NOT the sole driver (third person: the world render; the HUD
        // config screen: its own preview) refreshes the animation state for us, so there
        // the plain rate policy applies. Note this is tested on thirdPersonView alone,
        // not on `currentScreen == null`: an inventory or the roulette screen does not
        // render the self model either, and that is precisely when the paperdoll is the
        // one thing still animating.
        boolean soleAnimationDriver = mc.gameSettings.thirdPersonView == 0;

        float dtMs = trackFrameTime();
        float targetHz = targetRefreshHz(soleAnimationDriver);
        boolean rateDue = refreshDue(dtMs, targetHz);

        // Hard bound: never let the pass interval reach the controller's re-entry window.
        // A frame count, not a rate — the window is counted in render frames, so this
        // holds regardless of what the frame time does inside the interval.
        framesSinceBake++;
        boolean reEntryDeadline = soleAnimationDriver && framesSinceBake >= HUD_SOLE_DRIVER_MAX_SKIP_FRAMES;
        boolean periodicDue = rateDue || reEntryDeadline;

        // Interval 0 => FboCache never forces a refresh on its own; the periodic
        // refresh is driven by refreshDue() above. (That argument is exactly why the
        // measured refresh clock has to live in this class: any non-constant interval
        // value would make checkAndResize reset its own countdown every frame.)
        boolean doRender = fboCache.checkAndResize(screenW, screenH, 0) || needsUpdate || discreteDirty || periodicDue;

        int gapFrames = framesSinceBake;
        float bakeCostMs = 0.0F;
        if (doRender) {
            framesSinceBake = 0;
            needsUpdate = false;

            fboCache.bind();
            // Set viewport to full FBO size: 1.7.10's Framebuffer#bindFramebuffer(false) sets no viewport
            // (build/rfg/minecraft-src/java/net/minecraft/client/shader/Framebuffer.java:197-208 — only the
            // `true` branch does), so the caller owns it.
            GL11.glViewport(0, 0, screenW, screenH);
            // Clear with transparent black — the model is rendered on top. FboCache#bind saved the caller's clear
            // colour and #unbind puts it back, so this does not outlive the bake.
            GL11.glClearColor(0.0F, 0.0F, 0.0F, 0.0F);
            // The bake owns the depth state it needs instead of inheriting the HUD's. The model drawn into this FBO
            // has to depth-test and depth-write, or its near/far faces composite in submission order; and the depth
            // clear below obeys GL_DEPTH_WRITEMASK, so a host pipeline that leaves the mask off (Iris's
            // FinalPassRenderer.renderFinalPass sets glDepthMask(false); its own mixin puts it back, but the bake must
            // not depend on that) would silently make both wrong. Read the real values and put them back in the
            // finally, exactly as the blit below does for its own four flags. See
            // .agent/phase62-hud-firstperson-hud-face-review.md.
            boolean depthWasOn = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
            boolean depthMaskWasOn = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthMask(true);
            // The measured cost of one bake starts here, at the clear: a full-size colour+depth clear is part of what
            // a refresh costs, and the catalog tile path measures the same span (its clear is the callback that runs
            // inside RenderUtil#renderEntityInInventory). Timing from after the clear - as this did before - told
            // targetRefreshHz that a bake is cheaper than it is, so the 150 ms/s budget was overspent every second.
            long renderStart = System.nanoTime();
            try {
                GL11.glClear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);

                // Delegate to the EXACT same rendering code that was used before —
                // RenderUtil.renderPlayerEntity sets up its own transforms (push/pop),
                // calls withGuiEntityLighting, and uses the existing GUI projection.
                // The only difference is that output goes to our FBO instead of the screen.
                RenderUtil.renderPlayerEntity(player, posX, posY, (float) scale, (float) yawOffset, -500, partialTicks);
                bakeCostMs = (System.nanoTime() - renderStart) / 1.0e6F;
            } finally {
                // Whatever happened above, the frame has to end on the screen framebuffer in the GUI matrix mode.
                // The model pipeline runs host events and can throw; without this bracket a throw left this FBO bound
                // and its viewport current, so the rest of the HUD was drawn off-screen and never reached the player.
                // The bracket is the same one the catalog tile uses (ModelButton#bakePreviewIfDue).
                GL11.glMatrixMode(GL11.GL_MODELVIEW);
                fboCache.unbind(mc);
                GL11.glDepthMask(depthMaskWasOn);
                if (depthWasOn) {
                    GL11.glEnable(GL11.GL_DEPTH_TEST);
                } else {
                    GL11.glDisable(GL11.GL_DEPTH_TEST);
                }
            }
            // First sample seeds the estimate; afterwards a 0.7/0.3 EMA.
            smoothRenderCostMs = smoothRenderCostMs <= 0.0F ? bakeCostMs
                : smoothRenderCostMs * 0.7F + bakeCostMs * 0.3F;

            // Update snapshot
            prevScale = scale;
            prevYawOffset = yawOffset;
            prevItemHash = itemHash;
            prevArmorHash = armorHash;
            prevPresentation = presentation;
            prevScreenW = screenW;
            prevScreenH = screenH;
        }

        // ── Draw the cached FBO texture (full-screen blit) ──
        // The model was rendered at its original screen position inside the
        // FBO. Draw the full FBO as a textured quad covering the entire
        // screen — only the model area is non-transparent (clear colour was
        // (0,0,0,0)). All subsequent HUD elements render on top.
        //
        // Use GUI-scaled coordinates (the HOTBAR projection is in scaled units).
        // Save/restore GL state around the draw so fboCache.draw()'s state
        // changes (disables depth, lighting, etc.) don't bleed into subsequent
        // rendering (alt-Y preview panel, hotbar items).
        int guiW = res.getScaledWidth();
        int guiH = res.getScaledHeight();

        // FboCache.draw() disables depth/lighting/colour-material, enables blend,
        // resets the texture matrix and binds the FBO texture. Save the pre-draw
        // state and restore it EXACTLY afterwards: an unconditional "enable" left
        // GL_LIGHTING on, which darkens the vanilla hotbar background (GUI quads
        // get lighting-modulated by the fixed pipeline), and GL_BLEND on for the
        // rest of the HUD frame (observed in the reference as "hotbar stays darker
        // whenever YSMU is loaded").
        boolean depthWasOn = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean lightWasOn = GL11.glIsEnabled(GL11.GL_LIGHTING);
        boolean colorMatWasOn = GL11.glIsEnabled(GL11.GL_COLOR_MATERIAL);
        boolean blendWasOn = GL11.glIsEnabled(GL11.GL_BLEND);
        // Depth writes are masked off around the blit and used to be turned back on unconditionally, which is only
        // correct when they were on before. Read the real state instead, the way the four flags above are read.
        boolean depthMaskWasOn = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);

        GL11.glDepthMask(false);
        long blitStart = System.nanoTime();
        fboCache.draw(0, 0, guiW, guiH);
        double blitCostMs = (System.nanoTime() - blitStart) / 1.0e6D;

        // Restore GL state exactly as it was before the draw
        if (depthWasOn) GL11.glEnable(GL11.GL_DEPTH_TEST);
        else GL11.glDisable(GL11.GL_DEPTH_TEST);
        if (lightWasOn) GL11.glEnable(GL11.GL_LIGHTING);
        else GL11.glDisable(GL11.GL_LIGHTING);
        if (colorMatWasOn) GL11.glEnable(GL11.GL_COLOR_MATERIAL);
        else GL11.glDisable(GL11.GL_COLOR_MATERIAL);
        if (!blendWasOn) GL11.glDisable(GL11.GL_BLEND);
        GL11.glDepthMask(depthMaskWasOn);

        publishStats(doRender, bakeCostMs, blitCostMs, gapFrames, soleAnimationDriver, targetHz);
    }

    // ── helpers ──

    private static int heldItemHash(EntityPlayer player) {
        int h = 0;
        if (player.getHeldItem() != null) {
            h = player.getHeldItem()
                .getItem()
                .hashCode();
            h = 31 * h + player.getHeldItem()
                .getItemDamage();
        }
        return h;
    }

    private static int armorHash(EntityPlayer player) {
        int h = 0;
        for (int i = 0; i < 4; i++) {
            if (player.inventory.armorInventory[i] != null) {
                h = 31 * h + player.inventory.armorInventory[i].getItem()
                    .hashCode();
                h = 31 * h + player.inventory.armorInventory[i].getItemDamage();
            } else {
                h = 31 * h;
            }
        }
        return h;
    }
}
