// SPDX-License-Identifier: Apache-2.0
package wiredadbkeepalive;

/** Plain-main tests for the pure logic. Run with: java -ea -cp <classes> wiredadbkeepalive.WiredAdbKeepaliveTest */
public final class WiredAdbKeepaliveTest {
    public static void main(String[] args) throws Exception {
        check(!Decision.shouldWrite(1), "value 1 (already on) means no write");
        check(Decision.shouldWrite(0), "value 0 means write");
        check(Decision.shouldWrite(-1), "missing value (-1) counts as not 1, means write");

        // Regression: a wake signal must end the worker's wait at once,
        // not queue behind the full poll interval.
        final Waiter waiter = new Waiter();
        final boolean[] woken = new boolean[1];
        final long[] elapsedMs = new long[1];
        Thread thread = new Thread(new Runnable() {
            public void run() {
                long start = System.nanoTime();
                try {
                    woken[0] = waiter.await(30000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                elapsedMs[0] = (System.nanoTime() - start) / 1000000L;
            }
        });
        thread.start();
        Thread.sleep(200L);
        waiter.wake();
        thread.join(5000L);
        check(woken[0], "wake() ends the wait with a wake result");
        check(elapsedMs[0] < 5000L, "woken wait returned promptly, took " + elapsedMs[0] + " ms of a 30000 ms wait");

        // A signal that arrives before the wait starts is not lost.
        Waiter early = new Waiter();
        early.wake();
        check(early.await(30000L), "wake() before await is latched");

        // No signal means the wait runs to its timeout.
        Waiter silent = new Waiter();
        long start = System.nanoTime();
        boolean result = silent.await(300L);
        long took = (System.nanoTime() - start) / 1000000L;
        check(!result, "no signal means the wait times out");
        check(took >= 250L, "timed-out wait actually waited, took " + took + " ms");

        System.out.println("WiredAdbKeepaliveTest: all checks passed");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError("FAILED: " + label);
        System.out.println("ok: " + label);
    }
}
