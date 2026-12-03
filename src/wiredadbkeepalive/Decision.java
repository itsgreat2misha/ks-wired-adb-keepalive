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
}
