package com.fox.ysmu.network;

/** Counts vanilla login/respawn packets on one connection (9f11443 ServerPlayerBindingMixin.java:24-44). */
public interface PlayerBinding {

    long ysmu$playerInstanceId();

    static long current(Object listener) {
        return listener instanceof PlayerBinding binding ? binding.ysmu$playerInstanceId() : 0L;
    }

    static long respawn(long previous) {
        return previous <= 0L ? previous : previous == Long.MAX_VALUE ? -1L : previous + 1L;
    }
}
