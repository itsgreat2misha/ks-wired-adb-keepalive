// SPDX-License-Identifier: Apache-2.0
package wiredadbkeepalive;

/** Plain-main tests for the pure logic. Run with: java -ea -cp <classes> wiredadbkeepalive.WiredAdbKeepaliveTest */
public final class WiredAdbKeepaliveTest {
    public static void main(String[] args) throws Exception {
        check(!Decision.shouldWrite(1), "value 1 (already on) means no write");
        check(Decision.shouldWrite(0), "value 0 means write");
        check(Decision.shouldWrite(-1), "missing value (-1) counts as not 1, means write");

        check(Decision.parseValue(null) == -1, "unset setting (null) parses as -1");
        check(Decision.parseValue("1") == 1, "\"1\" parses as 1");
        check(Decision.parseValue("0") == 0, "\"0\" parses as 0");
        check(Decision.parseValue(" 1 ") == 1, "surrounding whitespace is trimmed");
        check(parseThrows("abc"), "a non-numeric stored value throws, so the caller can treat it as off");
        check(parseThrows(""), "an empty stored value throws");
        check(parseThrows("2147483648"), "an overflowing stored value throws");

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

        // An interrupt ends the wait promptly with InterruptedException,
        // so shutdownNow can retire a waiting worker at once.
        final Waiter interruptible = new Waiter();
        final boolean[] interrupted = new boolean[1];
        final long[] interruptElapsedMs = new long[1];
        Thread interruptThread = new Thread(new Runnable() {
            public void run() {
                long s = System.nanoTime();
                try {
                    interruptible.await(30000L);
                } catch (InterruptedException e) {
                    interrupted[0] = true;
                }
                interruptElapsedMs[0] = (System.nanoTime() - s) / 1000000L;
            }
        });
        interruptThread.start();
        Thread.sleep(200L);
        interruptThread.interrupt();
        interruptThread.join(5000L);
        check(interrupted[0], "interrupt ends the wait with InterruptedException");
        check(interruptElapsedMs[0] < 5000L, "interrupted wait returned promptly, took " + interruptElapsedMs[0] + " ms of a 30000 ms wait");

        // Rate limiting of restores: no previous write, no delay; a
        // recent write defers by the remainder of the interval; a
        // write at or past the interval allows the next one at once.
        check(Decision.writeDelayMs(-1L, 1000L, 5000L) == 0L, "no previous write means no rate-limit delay");
        check(Decision.writeDelayMs(1000L, 3000L, 5000L) == 3000L, "write 2 s ago defers by the remaining 3 s");
        check(Decision.writeDelayMs(1000L, 6000L, 5000L) == 0L, "write exactly one interval ago means no delay");
        check(Decision.writeDelayMs(1000L, 9000L, 5000L) == 0L, "write longer ago than the interval means no delay");

        System.out.println("WiredAdbKeepaliveTest: all checks passed");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError("FAILED: " + label);
        System.out.println("ok: " + label);
    }

    private static boolean parseThrows(String raw) {
        try {
            Decision.parseValue(raw);
            return false;
        } catch (NumberFormatException e) {
            return true;
        }
    }
}
