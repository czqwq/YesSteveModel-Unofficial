package com.fox.ysmu.nativebridge;

/** NativeRuntime.java:91-120. A missing probe in an older standalone bridge keeps conservative defaults. */
public enum DeviceQuality {

    UNKNOWN,
    LOW,
    HIGH;

    private static final class Holder {

        private static final DeviceQuality VALUE = query(
            Runtime.getRuntime()
                .maxMemory());
    }

    public static boolean highEnd() {
        return Holder.VALUE == HIGH;
    }

    static DeviceQuality query(long heapBytes) {
        try {
            if (!NativePhysics.available()) return UNKNOWN;
            return switch (nClassifyDevice(heapBytes)) {
                case 1 -> LOW;
                case 2 -> HIGH;
                default -> UNKNOWN;
            };
        } catch (UnsatisfiedLinkError | SecurityException unavailable) {
            return UNKNOWN;
        }
    }

    private static native int nClassifyDevice(long heapBytes);
}
