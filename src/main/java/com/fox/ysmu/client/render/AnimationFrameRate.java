package com.fox.ysmu.client.render;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;

import org.lwjgl.opengl.Display;

import com.fox.ysmu.client.compat.AngelicaCompat;

/**
 * EntityAnimation.java:125-157,318-349. Animation time is local to an installation. A draw, a
 * pending update and a consumed tick are distinct, even if several render passes share that time.
 */
public final class AnimationFrameRate {

    private static int refreshRate = 60;

    private final RateLimiter limiter = new RateLimiter();
    private float lastFrameTime = -1;
    private float modelAge;
    private boolean lastFrameRendered = true;
    private boolean currentFrameRendered;
    private boolean currentFrameShouldTick;
    private boolean currentFrameTicked;

    /** ClientTickEvent.java:17-33. LWJGL 2 may report zero for a window without a known frequency. */
    public static void updateRefreshRate() {
        // Minecraft 1.7 constructs a width/height-only DisplayMode for a window. The desktop
        // mode carries the monitor frequency in that case, just as getWindow() does upstream.
        int frequency = AngelicaCompat.refreshRate();
        if (frequency <= 0) {
            var mode = Display.isFullscreen() ? Display.getDisplayMode() : Display.getDesktopDisplayMode();
            frequency = mode.getFrequency();
        }
        refreshRate = frequency > 0 ? frequency : 60;
    }

    static int limit(boolean positionedRemote, boolean rendered, float distance, int refresh) {
        if (positionedRemote) {
            if (!rendered) return 10;
            if (distance > 64) return 30;
            if (distance > 40) return 60;
        }
        return refresh;
    }

    void countRender() {
        currentFrameRendered = true;
    }

    boolean request(EntityPlayer player, float partialTick) {
        var mc = Minecraft.getMinecraft();
        var local = mc.thePlayer;
        boolean remote = local != null && local != player && (local.posX != 0 || local.posY != 0 || local.posZ != 0);
        float partial = partialTick == 1F ? mc.timer.renderPartialTicks : partialTick;
        return request(
            player.ticksExisted + partial,
            remote,
            remote ? local.getDistanceToEntity(player) : 0,
            refreshRate);
    }

    boolean request(float frameTime, boolean remote, float distance, int refresh) {
        if (frameTime > lastFrameTime) {
            boolean initial = lastFrameTime < 0;
            if (!initial) {
                modelAge += frameTime - lastFrameTime;
                lastFrameRendered = currentFrameRendered;
            }
            currentFrameTicked = currentFrameShouldTick = false;
            lastFrameTime = frameTime;
            limiter.setLimit(limit(remote, lastFrameRendered, distance, refresh));
            currentFrameRendered = false;
            if (initial) limiter.reset();
        }
        currentFrameShouldTick |= limiter.request(modelAge / 20);
        return currentFrameShouldTick && !currentFrameTicked;
    }

    boolean initial() {
        return modelAge == 0;
    }

    void ticked() {
        if (currentFrameShouldTick) currentFrameTicked = true;
    }

    /** geckolib3/core/util/RateLimiter.java:3-37. Changing limits preserves the fractional remainder. */
    private static final class RateLimiter {

        private float interval = 1F / 120;
        private float aggregate = 1;
        private float lastRequestTime;

        void setLimit(int perSecond) {
            interval = 1F / perSecond;
        }

        boolean request(float time) {
            aggregate += time - lastRequestTime;
            lastRequestTime = time;
            if (aggregate < interval) return false;
            aggregate %= interval;
            return true;
        }

        void reset() {
            aggregate = interval;
            lastRequestTime = 0;
        }
    }
}
