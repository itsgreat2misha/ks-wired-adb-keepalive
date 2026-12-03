// SPDX-License-Identifier: Apache-2.0
package wiredadbkeepalive;

/** Pure decision logic, kept free of Android types so it can be unit-tested on a plain JVM. */
public final class Decision {
    private Decision() {}

    /**
     * Write adb_enabled=1 only when the current value is not already 1.
     * A missing value (-1) counts as not 1. The caller checks device
     * ownership first and never calls this when Kiosk Satellite is not
     * the device owner.
     */
    public static boolean shouldWrite(int currentValue) {
        return currentValue != 1;
    }

    /**
     * How long to defer a restore so writes stay at least
     * minIntervalMs apart. lastWriteElapsedMs is the elapsed time of
     * the previous write on the same clock as nowElapsedMs, or a
     * negative value when nothing has been written yet. Returns 0
     * when the write may happen now.
     */
    public static long writeDelayMs(long lastWriteElapsedMs, long nowElapsedMs, long minIntervalMs) {
        if (lastWriteElapsedMs < 0) return 0;
        long remaining = minIntervalMs - (nowElapsedMs - lastWriteElapsedMs);
        return remaining > 0 ? remaining : 0;
    }
}
