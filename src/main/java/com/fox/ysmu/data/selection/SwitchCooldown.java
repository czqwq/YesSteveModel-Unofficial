package com.fox.ysmu.data.selection;

/** Upstream model/selection/SwitchCooldown.java:4-37 (81509d78). Owner-thread only. */
public final class SwitchCooldown {

    private boolean hasLast;
    private long lastAt;

    public Base request(long now) {
        Base base = new Base(hasLast, lastAt);
        admit(now);
        return base;
    }

    public void admit(long now) {
        hasLast = true;
        lastAt = now;
    }

    public void reset() {
        hasLast = false;
    }

    public record Base(boolean present, long at) {

        public boolean waiting(long now, boolean localContent) {
            return present && now - (at + (localContent ? 300L : 700L)) < 0L;
        }
    }
}
