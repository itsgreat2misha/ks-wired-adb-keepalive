// SPDX-License-Identifier: Apache-2.0
package wiredadbkeepalive;

import java.util.concurrent.TimeUnit;

/**
 * An interruptible wait between re-checks, kept free of Android types
 * so it can be unit-tested on a plain JVM. The worker thread waits on
 * this instead of sleeping: an interrupt ends the wait at once, so
 * shutdownNow can retire a waiting worker immediately, and wake() can
 * end a wait early if a check ever needs to run ahead of the cadence.
 */
public final class Waiter {
    private boolean woken;

    /** Signal that a check is due now. Any current or next wait returns at once. */
    public synchronized void wake() {
        woken = true;
        notifyAll();
    }

    /**
     * Wait up to timeoutMs for a wake signal. Returns true when woken
     * (including a signal that arrived before the wait started),
     * false when the timeout elapsed. Spurious wakeups of the
     * underlying wait are absorbed: the wait only ends early on a
     * real signal.
     */
    public synchronized boolean await(long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!woken) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0) return false;
            wait(remainingMs);
        }
        woken = false;
        return true;
    }
}
