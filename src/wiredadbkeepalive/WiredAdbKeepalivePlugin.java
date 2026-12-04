// SPDX-License-Identifier: Apache-2.0
package wiredadbkeepalive;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Wired ADB Keepalive: keep the global adb_enabled setting at 1.
 *
 * <p>Design, in one place:
 *
 * <ul>
 * <li>Callbacks return promptly and never throw. All real work runs on one
 * daemon worker thread, sequentially.
 * <li>All device access goes through the PluginHost device.owner methods
 * (Kiosk Satellite 2026.12.2 and later): deviceOwnerState() for the
 * device-owner check, readDeviceSetting() to read adb_enabled and
 * writeDeviceSetting() to set it through Kiosk Satellite's own admin.
 * The plugin holds no Android Context, calls no DevicePolicyManager
 * itself and uses no reflection.
 * <li>Re-assert on start, then re-check every 30 s for the first
 * 5 minutes (some devices turn adb_enabled off around boot, and
 * device-owner provisioning may only complete during that window, so
 * the owner check is retried inside it too), then every 60 s for as
 * long as the plugin runs. The host API has no change event for
 * settings, so polling on the worker thread is the watch mechanism.
 * <li>Each start is a generation with its own {@link Session}: every piece
 * of mutable worker state (failure latches, last observed value, write
 * timestamps, the start clock) lives in the session, never in shared
 * fields. start() and stop() retire the previous generation (stopped
 * flag set, generation bumped) before any teardown waits. A worker
 * that outlives a stop() call in a slow host call therefore mutates
 * only its own dead session, publishes nothing (publishing is
 * generation-guarded), and can never kill or corrupt the new
 * generation; it exits as soon as it next checks its generation.
 * <li>Transient failures are not latched. The device-owner check, and
 * setting reads and writes that throw, are retried on the re-check
 * cadence: a check that throws retries until a clean answer arrives
 * (a clean not-device-owner answer is terminal once the start window
 * ends; an IllegalStateException or SecurityException refusal on
 * write, a SecurityException refusal on read, and an
 * UnsupportedOperationException from any of the three host calls,
 * which means the host has no device owner API at all, are terminal
 * at once, because those do not fix themselves),
 * and a write that keeps failing transiently is latched only when a
 * write attempt fails after the window with failures spanning at
 * least one full re-check interval. Restores are rate limited to one
 * write attempt every 5 seconds (the start restore is exempt), so
 * something that toggles the setting repeatedly cannot drive the
 * plugin at binder speed.
 * </ul>
 */
public final class WiredAdbKeepalivePlugin implements KioskPlugin {
    private static final String KIOSK_PACKAGE = "me.jxl.kiosk_satellite";
    private static final String NAMESPACE = "global";
    private static final String KEY = "adb_enabled";
    private static final long POLL_MS = 30000L;
    private static final long POST_WINDOW_POLL_MS = 60000L;
    private static final long POLL_WINDOW_MS = 5 * 60 * 1000L;
    private static final long MIN_WRITE_INTERVAL_MS = 5000L;

    private volatile PluginHost host;
    private volatile boolean stopped;
    private volatile int generation;
    private volatile ExecutorService worker;

    /** All mutable state of one generation. Only its worker thread touches it, plus the start() that creates it. */
    private static final class Session {
        final int gen;
        final Waiter waiter;
        final long startedNanos = System.nanoTime();
        long deadlineNanos;
        boolean writeFailed;
        int lastObserved = Integer.MIN_VALUE;
        boolean readbackFailed;
        long lastWriteElapsedMs = -1L;
        boolean throttleLogged;
        boolean readinessError;
        boolean readinessThrowLogged;
        boolean terminalReady;
        boolean readFailureLogged;
        boolean transientWriteFailed;
        long firstTransientWriteFailureNanos;
        String lastWriteError = "";

        Session(int gen, Waiter waiter) {
            this.gen = gen;
            this.waiter = waiter;
        }

        long elapsedMs() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        }

        String elapsedSeconds() {
            long ms = elapsedMs();
            return String.valueOf(ms / 1000) + "." + String.valueOf((ms % 1000) / 100);
        }
    }

    @Override
    public void start(PluginHost host, Map<String, Object> settings) {
        try {
            startInner(host);
        } catch (Throwable t) {
            // Callbacks never throw, whatever teardown or submit does.
            try { logSafe("start failed: " + t); } catch (Throwable ignored) {}
        }
    }

    private void startInner(PluginHost host) {
        // Retire the previous generation before teardown waits on it:
        // flag it stopped and bump the generation first, mirroring
        // stop(), so a worker wedged in a slow host call is already
        // a dead generation when teardown returns.
        stopped = true;
        generation++;
        teardown();
        this.host = host;
        this.stopped = false;
        final Session session = new Session(++generation, new Waiter());
        ExecutorService executor = null;
        try {
            executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
                public Thread newThread(Runnable task) {
                    Thread thread = new Thread(task, "wired-adb-keepalive");
                    thread.setDaemon(true);
                    return thread;
                }
            });
            worker = executor;
            final ExecutorService submitted = executor;
            executor.submit(new Runnable() {
                public void run() { runLoop(session, submitted); }
            });
        } catch (RuntimeException e) {
            logSafe("start failed: " + message(e));
            statusSafe("Wired ADB keepalive failed: could not start.", true);
            shutdownFailedStart(executor);
        } catch (LinkageError e) {
            logSafe("start failed: " + e);
            statusSafe("Wired ADB keepalive failed: could not start.", true);
            shutdownFailedStart(executor);
        }
    }

    private void shutdownFailedStart(ExecutorService executor) {
        if (executor == null) return;
        executor.shutdownNow();
        if (worker == executor) worker = null;
    }

    @Override
    public void configure(Map<String, Object> settings) {}

    @Override
    public void execute(String command, Map<String, Object> arguments) {}

    @Override
    public void onEvent(String event, Map<String, Object> payload) {}

    @Override
    public void stop() {
        try {
            stopped = true;
            generation++;
            teardown();
        } catch (Throwable t) {
            // Callbacks never throw, whatever teardown does.
            try { logSafe("stop failed: " + t); } catch (Throwable ignored) {}
        } finally {
            host = null;
        }
    }

    /** Retire the current generation's worker. */
    private void teardown() {
        ExecutorService executor = worker;
        worker = null;
        if (executor != null) {
            // shutdownNow interrupts the worker's wait, so this returns promptly.
            executor.shutdownNow();
            try { executor.awaitTermination(1, TimeUnit.SECONDS); }
            catch (InterruptedException e) {
                // Do not restore the interrupt flag: this runs on the
                // host's borrowed callback thread, and handing the host
                // back a thread with the flag set can break its own
                // subsequent waits.
            }
        }
    }

    private boolean current(int gen) {
        return !stopped && gen == generation;
    }

    private void runLoop(Session session, ExecutorService executor) {
        try {
            runLoopInner(session);
        } catch (Throwable t) {
            // Nothing may kill the worker silently: the Future from
            // submit() is never read, so an uncaught failure here would
            // leave the plugin looking started while doing nothing.
            if (current(session.gen)) {
                logSafe("WORKER_FAILED: unexpected failure, plugin inactive: " + t);
                statusSafe(session, "Wired ADB keepalive failed: unexpected error.", true);
            }
        } finally {
            // Terminal exit: shut down this generation's own executor,
            // never a newer generation's.
            executor.shutdown();
        }
    }

    private void runLoopInner(Session session) {
        session.deadlineNanos = session.startedNanos + TimeUnit.MILLISECONDS.toNanos(POLL_WINDOW_MS);
        // Device owner may only be granted during the start window (for
        // example while provisioning finishes), so the readiness check
        // is retried on the re-check cadence inside the window. A clean
        // not-owner answer is terminal once the window ends. A check
        // that throws is not a clean answer: it keeps being retried on
        // the cadence, past the window if needed, until a clean answer
        // arrives.
        String notReady = readinessProblem(session);
        while (notReady != null && !session.terminalReady && current(session.gen)) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(session.deadlineNanos - System.nanoTime());
            if (remainingMs <= 0 && !session.readinessError) break;
            long waitMs = remainingMs > 0 ? Math.min(POLL_MS, remainingMs) : POLL_MS;
            if (!awaitCadence(session, waitMs)) return;
            if (!current(session.gen)) return;
            notReady = readinessProblem(session);
        }
        if (!current(session.gen)) return;
        if (session.terminalReady) {
            // The host has no device owner API at all (a Kiosk
            // Satellite older than 2026.12.2, which minAppVersion
            // should already exclude): a clean, permanent answer, so
            // report it in the status and stop instead of retrying.
            logSafe(session, notReady);
            statusSafe(session, "Wired ADB keepalive failed: this Kiosk Satellite version has no device owner access.", true);
            return;
        }
        if (notReady != null) {
            logSafe(session, notReady);
            statusSafe(session, "Wired ADB keepalive inactive: Kiosk Satellite is not the device owner.", true);
            publishSensor(session, "not device owner");
            return;
        }
        logSafe(session, "Device owner confirmed for " + KIOSK_PACKAGE + " (host.deviceOwnerState); keeping adb_enabled=1.");
        checkAndAssert(session, "start");
        boolean windowLogged = false;
        while (current(session.gen) && !session.writeFailed) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(session.deadlineNanos - System.nanoTime());
            long waitMs;
            if (remainingMs > 0) {
                waitMs = Math.min(POLL_MS, remainingMs);
            } else {
                if (!windowLogged) {
                    windowLogged = true;
                    logSafe(session, "Start window finished (" + (POLL_WINDOW_MS / 1000)
                            + " s); re-checking adb_enabled every " + (POST_WINDOW_POLL_MS / 1000) + " s.");
                }
                waitMs = POST_WINDOW_POLL_MS;
            }
            if (!awaitCadence(session, waitMs)) return;
            if (!current(session.gen) || session.writeFailed) return;
            checkAndAssert(session, "poll");
        }
    }

    /** Wait on the session Waiter; false when interrupted (the caller returns). */
    private boolean awaitCadence(Session session, long waitMs) {
        try {
            session.waiter.await(waitMs);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Null when Kiosk Satellite is the device owner and writes can be
     * attempted, else a log line for the readiness problem. A clean
     * false from the owner check is a real answer; a throw is not, and
     * only marks the session's readinessError until a clean answer
     * arrives.
     */
    private String readinessProblem(Session session) {
        PluginHost snapshot = safeHost();
        if (snapshot == null) return "STOPPED";
        boolean owner;
        try {
            Map<String, Object> state = snapshot.deviceOwnerState();
            owner = state != null && Boolean.TRUE.equals(state.get("owner"));
        } catch (UnsupportedOperationException e) {
            // Caught before RuntimeException on purpose: this is the
            // documented old-host failure, not a transient.
            session.readinessError = false;
            session.terminalReady = true;
            return "OWNER_API_UNAVAILABLE: deviceOwnerState is unavailable on this Kiosk Satellite version; will not be retried: " + message(e);
        } catch (RuntimeException e) {
            return readinessThrow(session, message(e));
        } catch (LinkageError e) {
            return readinessThrow(session, String.valueOf(e));
        }
        session.readinessError = false;
        if (!owner) {
            return "NOT_DEVICE_OWNER: " + KIOSK_PACKAGE + " is not the device owner; writeDeviceSetting would fail, not retrying.";
        }
        return null;
    }

    private String readinessThrow(Session session, String detail) {
        session.readinessError = true;
        if (!session.readinessThrowLogged) {
            session.readinessThrowLogged = true;
            logSafe(session, "OWNER_CHECK_FAILED: deviceOwnerState threw (transient; will retry until a clean answer): " + detail);
        }
        return "OWNER_CHECK_FAILED";
    }

    /**
     * The setting's current value, or null when the host read throws
     * (logged once per failure stretch). An unset setting reads as
     * -1, and a stored value that is not a number reads as 0, so the
     * normal write path restores it. A failed read is a failed check,
     * never a dead worker. Two refusals are terminal instead, because
     * they do not fix themselves: UnsupportedOperationException (the
     * host has no device owner API) and SecurityException (Android
     * refuses to show this key, which says nothing about whether a
     * write would be refused, but retrying the read forever in
     * silence would hide it). Both stop the generation through the
     * writeFailed latch and report through the status.
     */
    private Integer readSetting(Session session) {
        PluginHost snapshot = safeHost();
        if (snapshot == null) return null;
        String raw;
        try {
            raw = snapshot.readDeviceSetting(NAMESPACE, KEY);
        } catch (UnsupportedOperationException e) {
            session.writeFailed = true;
            logSafe(session, "READ_API_UNAVAILABLE: readDeviceSetting is unavailable on this Kiosk Satellite version; will not be retried: " + message(e));
            statusSafe(session, "Wired ADB keepalive failed: this Kiosk Satellite version has no device owner access.", true);
            return null;
        } catch (SecurityException e) {
            session.writeFailed = true;
            logSafe(session, "READ_REFUSED: readDeviceSetting(adb_enabled) was refused by Android; will not be retried: " + message(e));
            statusSafe(session, "Wired ADB keepalive failed: the setting could not be read.", true);
            return null;
        } catch (RuntimeException e) {
            return readFailed(session, message(e));
        } catch (LinkageError e) {
            return readFailed(session, String.valueOf(e));
        }
        try {
            int value = Decision.parseValue(raw);
            session.readFailureLogged = false;
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            if (!session.readFailureLogged) {
                session.readFailureLogged = true;
                logSafe(session, "READ_UNPARSEABLE: adb_enabled reads \"" + raw + "\", not a number; treating it as off so the write restores it.");
            }
            return Integer.valueOf(0);
        }
    }

    private Integer readFailed(Session session, String detail) {
        if (!session.readFailureLogged) {
            session.readFailureLogged = true;
            logSafe(session, "READ_FAILED: reading adb_enabled threw (transient; checks continue): " + detail);
        }
        return null;
    }

    /** One check: log any observed transition, write 1 if the decision says so, verify by reading back. */
    private void checkAndAssert(Session session, String source) {
        if (!current(session.gen) || session.writeFailed) return;
        // Rate limit restores after the start restore: at most one
        // write attempt per MIN_WRITE_INTERVAL_MS. The wait loops on
        // the clock, so a wake during the wait does not shorten the
        // interval; the check then proceeds normally, so a restore is
        // deferred by seconds, never dropped.
        if (!"start".equals(source)) {
            try {
                long delayMs;
                while ((delayMs = Decision.writeDelayMs(session.lastWriteElapsedMs, session.elapsedMs(), MIN_WRITE_INTERVAL_MS)) > 0) {
                    if (!session.throttleLogged) {
                        session.throttleLogged = true;
                        logSafe(session, "RATE_LIMITED: restores are limited to one write attempt every "
                                + (MIN_WRITE_INTERVAL_MS / 1000) + " s; deferring this check.");
                    }
                    session.waiter.await(delayMs);
                    if (!current(session.gen) || session.writeFailed) return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        Integer valueBox = readSetting(session);
        if (valueBox == null) {
            session.readbackFailed = true;
            // No write was attempted in this check, so it must not
            // extend a transient write-failure streak: the latch in
            // the write path is about write attempts that keep
            // failing across a re-check interval, and a stretch of
            // failed reads contains no write attempts at all.
            session.transientWriteFailed = false;
            session.firstTransientWriteFailureNanos = 0;
            return;
        }
        int value = valueBox.intValue();
        boolean transitioned = value != session.lastObserved;
        if (transitioned) {
            logSafe(session, "adb_enabled transition " + label(session.lastObserved) + " -> " + value
                    + " observed by " + source + " at +" + session.elapsedSeconds() + "s");
            session.lastObserved = value;
        }
        if (!Decision.shouldWrite(value)) {
            // Publish on the start check, and on any later check that
            // first sees the setting back on after a state the plugin
            // had published as off or failed, so the status and sensor
            // cannot sit stale at the old state.
            boolean needsPublish = "start".equals(source) || transitioned || session.readbackFailed;
            session.readbackFailed = false;
            // The goal state is in place, so any earlier transient
            // write failure is moot.
            session.transientWriteFailed = false;
            session.firstTransientWriteFailureNanos = 0;
            if (needsPublish) {
                statusSafe(session, "Wired ADB keepalive on: adb_enabled is already 1.", false);
                publishSensor(session, "adb_enabled=1");
            }
            return;
        }
        if (!current(session.gen) || session.writeFailed) return;
        PluginHost snapshot = safeHost();
        if (snapshot == null) return;
        // Stamp the attempt before the call, so failed attempts count
        // against the rate limit too.
        session.lastWriteElapsedMs = session.elapsedMs();
        session.throttleLogged = false;
        try {
            snapshot.writeDeviceSetting(NAMESPACE, KEY, "1");
        } catch (IllegalStateException e) {
            // The guide: a write throws IllegalStateException when
            // Kiosk Satellite is not the device owner. That does not
            // fix itself, so this generation stops here; the owner
            // check at the next start decides again.
            if (!current(session.gen)) return;
            session.writeFailed = true;
            logSafe(session, "NOT_DEVICE_OWNER: writeDeviceSetting refused at +" + session.elapsedSeconds()
                    + "s because Kiosk Satellite is not (or no longer) the device owner; will not be retried: " + message(e));
            statusSafe(session, "Wired ADB keepalive inactive: Kiosk Satellite is not the device owner.", true);
            publishSensor(session, "not device owner");
            return;
        } catch (SecurityException e) {
            if (!current(session.gen)) return;
            session.writeFailed = true;
            logSafe(session, "WRITE_FAILED: writeDeviceSetting(adb_enabled, 1) was refused by Android at +"
                    + session.elapsedSeconds() + "s and will not be retried: " + message(e));
            statusSafe(session, "Wired ADB keepalive failed: the setting write was refused.", true);
            publishSensor(session, "write failed");
            return;
        } catch (UnsupportedOperationException e) {
            // A Kiosk Satellite older than 2026.12.2 has no device
            // owner host API at all (minAppVersion should already keep
            // this plugin off such a release, so this is a guard, not
            // an expected path).
            if (!current(session.gen)) return;
            session.writeFailed = true;
            logSafe(session, "WRITE_FAILED: writeDeviceSetting is unavailable on this Kiosk Satellite version at +"
                    + session.elapsedSeconds() + "s and will not be retried: " + message(e));
            statusSafe(session, "Wired ADB keepalive failed: this Kiosk Satellite version has no device owner access.", true);
            publishSensor(session, "write failed");
            return;
        } catch (RuntimeException e) {
            if (!current(session.gen)) return;
            // Any other throw (a binder transient, most likely at
            // early boot) is not proof the call can never work. It is
            // latched only when a write attempt fails after the start
            // window and the failures span at least one full re-check
            // interval, so at least one cadence retry has happened.
            long now = System.nanoTime();
            if (!session.transientWriteFailed) {
                session.transientWriteFailed = true;
                session.firstTransientWriteFailureNanos = now;
            }
            session.lastWriteError = message(e);
            session.readbackFailed = true;
            if (now > session.deadlineNanos
                    && now - session.firstTransientWriteFailureNanos >= TimeUnit.MILLISECONDS.toNanos(POLL_MS)) {
                session.writeFailed = true;
                logSafe(session, "WRITE_FAILED: writeDeviceSetting(adb_enabled, 1) was still failing at +"
                        + session.elapsedSeconds() + "s, after the start window; will not be retried: " + session.lastWriteError);
                statusSafe(session, "Wired ADB keepalive failed: the setting write was refused.", true);
                publishSensor(session, "write failed");
                return;
            }
            logSafe(session, "WRITE_FAILED (transient; will retry on the re-check cadence): writeDeviceSetting(adb_enabled, 1) threw at +"
                    + session.elapsedSeconds() + "s: " + message(e));
            return;
        } catch (LinkageError e) {
            if (!current(session.gen)) return;
            session.writeFailed = true;
            logSafe(session, "WRITE_FAILED: writeDeviceSetting(adb_enabled, 1) failed at +" + session.elapsedSeconds()
                    + "s and will not be retried: " + e);
            statusSafe(session, "Wired ADB keepalive failed: the setting write was refused.", true);
            publishSensor(session, "write failed");
            return;
        }
        if (!current(session.gen)) return;
        session.transientWriteFailed = false;
        session.firstTransientWriteFailureNanos = 0;
        Integer afterBox = readSetting(session);
        if (afterBox == null) {
            // The write happened but cannot be confirmed: the next
            // scheduled check re-reads (and re-writes if it is still
            // off), so nothing special is needed here.
            session.readbackFailed = true;
            logSafe(session, "READ_FAILED: writeDeviceSetting returned but the read-back threw at +"
                    + session.elapsedSeconds() + "s; will re-check on the cadence.");
            return;
        }
        int after = afterBox.intValue();
        session.lastObserved = after;
        if (after == 1) {
            session.readbackFailed = false;
            logSafe(session, "Re-asserted adb_enabled=1 via writeDeviceSetting (" + source + ") at +" + session.elapsedSeconds()
                    + "s; read-back=" + after);
            statusSafe(session, "Wired ADB keepalive on: re-asserted adb_enabled=1.", false);
            publishSensor(session, "adb_enabled=" + after);
        } else {
            // The write did not stick. Say so honestly instead of
            // reporting success; the next scheduled check retries.
            session.readbackFailed = true;
            logSafe(session, "READBACK_FAILED: writeDeviceSetting returned but adb_enabled reads " + after
                    + " at +" + session.elapsedSeconds() + "s; will retry on the re-check cadence.");
            statusSafe(session, "Wired ADB keepalive: adb_enabled is " + after + " after a restore attempt.", true);
            publishSensor(session, "adb_enabled=" + after);
        }
    }

    private static String label(int value) {
        return value == Integer.MIN_VALUE ? "unknown" : String.valueOf(value);
    }

    private PluginHost safeHost() {
        return stopped ? null : host;
    }

    private void logSafe(String message) {
        PluginHost snapshot = safeHost();
        if (snapshot == null) return;
        try { snapshot.log(truncate(message, 1000)); } catch (RuntimeException ignored) {} catch (LinkageError ignored) {}
    }

    /** Worker-path logging: a superseded generation stays silent. */
    private void logSafe(Session session, String message) {
        if (!current(session.gen)) return;
        logSafe(message);
    }

    private void statusSafe(String message, boolean error) {
        PluginHost snapshot = safeHost();
        if (snapshot == null) return;
        try { snapshot.status(truncate(message, 1000), error); } catch (RuntimeException ignored) {} catch (LinkageError ignored) {}
    }

    private void statusSafe(Session session, String message, boolean error) {
        if (!current(session.gen)) return;
        statusSafe(message, error);
    }

    private void publishSensor(Session session, String state) {
        if (!current(session.gen)) return;
        PluginHost snapshot = safeHost();
        if (snapshot == null) return;
        try { snapshot.publishTextSensor("status", "Wired ADB keepalive status", truncate(state, 512)); }
        catch (RuntimeException ignored) {} catch (LinkageError ignored) {}
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static String message(Exception e) {
        String text = e.getMessage();
        return text == null ? e.toString() : text;
    }
}
