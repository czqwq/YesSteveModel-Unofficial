package com.fox.ysmu;

/** Deliberately isolated from the real mod. The test can toggle availability without starting Minecraft. */
public final class ysmu {
    public static boolean available = true;
    public static boolean isAvailable() {
        return available;
    }
}
