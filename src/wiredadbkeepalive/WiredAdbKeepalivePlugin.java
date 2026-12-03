// SPDX-License-Identifier: Apache-2.0
package wiredadbkeepalive;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Wired ADB Keepalive: keep Settings.Global.ADB_ENABLED at 1.
 *
 * <p>Design, in one place:
 *
 * <ul>
 * <li>Callbacks return promptly and never throw. All real work runs on one
 * daemon worker thread, sequentially.
 * <li>The plugin runs inside the Kiosk Satellite process, so the application
 * Context (fetched reflectively, the host bridge exposes none) is Kiosk's own.
 * When Kiosk is the device owner, its DevicePolicyManager can set the global
 * adb_enabled setting through its admin component.
 * <li>Re-assert on start, then re-check every 30 s for 5 minutes (some devices
 * turn adb_enabled off around boot, and device-owner provisioning may only
 * complete during that window, so the owner check is retried inside it too),
 * and keep a ContentObserver for the life of the plugin. The observer does
 * not do device-policy work itself: it wakes the worker through a
 * {@link Waiter}, so an observed change is checked at once instead of
 * queuing behind the worker's wait between re-checks. Past the window the
 * observer is the trigger, with one safety-net check a day in case observer
 * delivery ever stops silently.
 * <li>Each start is a generation with its own {@link Session}: every piece
 * of mutable worker state (failure latches, last observed value, write
 * timestamps, the start clock) lives in the session, never in shared
 * fields. start() and stop() retire the previous generation (stopped
 * flag set, generation bumped) before any teardown waits, and the
 * observer fields are tagged with the generation that registered them.
 * A worker that outlives a stop() call in a slow system call therefore
 * mutates only its own dead session, publishes nothing (publishing is
 * generation-guarded), and can never kill or corrupt the new
 * generation; it exits as soon as it next checks its generation.
 * <li>Transient failures are not latched. Context and DevicePolicyManager
 * acquisition, the device-owner check, and setting reads and writes
 * that throw are retried on the re-check cadence: acquisition and
 * readiness throws retry until a clean answer arrives (a clean
 * not-device-owner answer is terminal once the start window ends, and
 * a SecurityException refusal is terminal at once, because those do
 * not fix themselves), and a write that keeps failing transiently is
 * latched only when a write attempt fails after the window with
 * failures spanning at least one full re-check interval. Restores are
 * rate limited to one write attempt every 5 seconds (the start restore
 * is exempt), so something that toggles the setting repeatedly cannot
 * drive the plugin at binder speed.
 * </ul>
 */
public final class WiredAdbKeepalivePlugin implements KioskPlugin {
    private static final String KIOSK_PACKAGE = "me.jxl.kiosk_satellite";
    private static final ComponentName KIOSK_ADMIN =
            new ComponentName(KIOSK_PACKAGE, KIOSK_PACKAGE + ".KioskAdminReceiver");
    private static final long POLL_MS = 30000L;
    private static final long POLL_WINDOW_MS = 5 * 60 * 1000L;
    private static final long MIN_WRITE_INTERVAL_MS = 5000L;

    private final Object lifecycleLock = new Object();

    private volatile PluginHost host;
    private volatile boolean stopped;
    private volatile int generation;
    private volatile boolean observerRegistered;
    private volatile ExecutorService worker;
    private volatile HandlerThread observerThread;
    private volatile ContentObserver observer;
    private volatile Context observerContext;
    private volatile int observerGen;

    /** All mutable state of one generation. Only its worker thread touches it, plus the start() that creates it. */
    private static final class Session {
        final int gen;
        final Waiter waiter;
        final long startedNanos = System.nanoTime();
        long deadlineNanos;
        boolean dpmFailed;
        int lastObserved = Integer.MIN_VALUE;
        boolean readbackFailed;
        long lastWriteElapsedMs = -1L;
        boolean throttleLogged;
        boolean readinessError;
        boolean readinessThrowLogged;
        boolean readFailureLogged;
        boolean acquireFailureLogged;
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
        // stop(), so a worker wedged in a slow system call is already
        // a dead generation when teardown returns.
        stopped = true;
        generation++;
        teardown();
        this.host = host;
        this.stopped = false;
        this.observerRegistered = false;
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

    /** Retire the current generation's observer, observer thread and worker. */
    private void teardown() {
        teardownObserver();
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

    /** Unregister whoever owns the observer fields now (a retiring generation). */
    private void teardownObserver() {
        teardownObserverInternal(-1);
    }

    /** Unregister the observer only if it still belongs to the given generation. */
    private void teardownObserverIfOwned(int gen) {
        teardownObserverInternal(gen);
    }

    private void teardownObserverInternal(int gen) {
        ContentObserver obs;
        HandlerThread thread;
        Context ctx;
        synchronized (lifecycleLock) {
            if (gen >= 0 && observerGen != gen) return;
            obs = observer;
            thread = observerThread;
            ctx = observerContext;
            observer = null;
            observerThread = null;
            observerContext = null;
            observerGen = 0;
            observerRegistered = false;
        }
        if (obs != null && ctx != null) {
            try { ctx.getContentResolver().unregisterContentObserver(obs); }
            catch (RuntimeException ignored) {} catch (LinkageError ignored) {}
        }
        if (thread != null) {
            try { thread.quitSafely(); }
            catch (RuntimeException ignored) {} catch (LinkageError ignored) {}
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
            // Terminal exit: drop this generation's observer (only if
            // the fields still hold this generation's instances) and
            // shut down this generation's own executor, never a newer
            // generation's.
            teardownObserverIfOwned(session.gen);
            executor.shutdown();
        }
    }

    private void runLoopInner(Session session) {
        session.deadlineNanos = session.startedNanos + TimeUnit.MILLISECONDS.toNanos(POLL_WINDOW_MS);
        // Acquisition is retried on the cadence inside the start
        // window: at early boot the application object or the device
        // policy service may not be reachable on the first try, and a
        // single failure must not end the generation.
        Context ctx = null;
        DevicePolicyManager dpm = null;
        String acquireProblem = null;
        while (current(session.gen)) {
            ctx = applicationContext();
            if (ctx != null) {
                try {
                    dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
                } catch (RuntimeException e) {
                    dpm = null;
                } catch (LinkageError e) {
                    dpm = null;
                }
            }
            if (ctx != null && dpm != null) break;
            acquireProblem = ctx == null ? "NO_CONTEXT" : "NO_DPM";
            if (!session.acquireFailureLogged) {
                session.acquireFailureLogged = true;
                logSafe(session, acquireProblem + ": not reachable yet; will retry inside the start window.");
            }
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(session.deadlineNanos - System.nanoTime());
            if (remainingMs <= 0) break;
            if (!awaitCadence(session, Math.min(POLL_MS, remainingMs))) return;
        }
        if (!current(session.gen)) return;
        if (ctx == null) {
            logSafe(session, "NO_CONTEXT: could not get the application Context reflectively; cannot reach DevicePolicyManager.");
            statusSafe(session, "Wired ADB keepalive failed: no Context.", true);
            return;
        }
        if (dpm == null) {
            logSafe(session, "NO_DPM: DevicePolicyManager service is not reachable.");
            statusSafe(session, "Wired ADB keepalive failed: no DevicePolicyManager.", true);
            return;
        }
        // Device owner may only be granted during the start window (for
        // example while provisioning finishes), so the readiness check
        // is retried on the re-check cadence inside the window. A clean
        // not-owner answer is terminal once the window ends. A check
        // that throws is not a clean answer: it keeps being retried on
        // the cadence, past the window if needed, until a clean answer
        // arrives.
        String notReady = readinessProblem(session, dpm);
        while (notReady != null && current(session.gen)) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(session.deadlineNanos - System.nanoTime());
            if (remainingMs <= 0 && !session.readinessError) break;
            long waitMs = remainingMs > 0 ? Math.min(POLL_MS, remainingMs) : POLL_MS;
            if (!awaitCadence(session, waitMs)) return;
            if (!current(session.gen)) return;
            notReady = readinessProblem(session, dpm);
        }
        if (!current(session.gen)) return;
        if (notReady != null) {
            logSafe(session, notReady);
            statusSafe(session, "Wired ADB keepalive inactive: Kiosk Satellite is not the device owner.", true);
            publishSensor(session, "not device owner");
            return;
        }
        logSafe(session, "Device owner confirmed for " + KIOSK_PACKAGE + "; keeping adb_enabled=1.");
        registerObserver(session, ctx);
        checkAndAssert(session, ctx, dpm, "start");
        boolean windowLogged = false;
        while (current(session.gen) && !session.dpmFailed) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(session.deadlineNanos - System.nanoTime());
            boolean woken;
            try {
                if (remainingMs > 0) {
                    woken = session.waiter.await(Math.min(POLL_MS, remainingMs));
                } else {
                    // Past the start window only the observer triggers
                    // checks — unless the observer never registered or
                    // the last check could not confirm the state, in
                    // which case the re-check cadence keeps running as
                    // the fallback. The long observer wait still ends
                    // in a check once a day, as a safety net in case
                    // observer delivery ever stops silently.
                    if (!windowLogged) {
                        windowLogged = true;
                        logSafe(session, "Poll window finished (" + (POLL_WINDOW_MS / 1000) + " s); ContentObserver still watching adb_enabled.");
                    }
                    if (observerRegistered && !session.readbackFailed) {
                        woken = session.waiter.await(TimeUnit.DAYS.toMillis(1));
                    } else {
                        woken = session.waiter.await(POLL_MS);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!current(session.gen) || session.dpmFailed) return;
            checkAndAssert(session, ctx, dpm, woken ? "observer" : "poll");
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
     * Null when the DPM write can be attempted, else a log line for the
     * readiness problem. A clean false from the owner/admin checks is a
     * real answer; a throw is not, and only marks the session's
     * readinessError until a clean answer arrives.
     */
    private String readinessProblem(Session session, DevicePolicyManager dpm) {
        boolean owner;
        boolean adminActive;
        try {
            owner = dpm.isDeviceOwnerApp(KIOSK_PACKAGE);
            adminActive = owner && dpm.isAdminActive(KIOSK_ADMIN);
        } catch (RuntimeException e) {
            return readinessThrow(session, message(e));
        } catch (LinkageError e) {
            return readinessThrow(session, String.valueOf(e));
        }
        session.readinessError = false;
        if (!owner) {
            return "NOT_DEVICE_OWNER: " + KIOSK_PACKAGE + " is not the device owner; setGlobalSetting would fail, not retrying.";
        }
        if (!adminActive) {
            return "ADMIN_NOT_ACTIVE: " + KIOSK_ADMIN.flattenToShortString() + " is not the active admin; setGlobalSetting would fail, not retrying.";
        }
        return null;
    }

    private String readinessThrow(Session session, String detail) {
        session.readinessError = true;
        if (!session.readinessThrowLogged) {
            session.readinessThrowLogged = true;
            logSafe(session, "OWNER_CHECK_FAILED: device owner check threw (transient; will retry until a clean answer): " + detail);
        }
        return "OWNER_CHECK_FAILED";
    }

    private void registerObserver(final Session session, final Context ctx) {
        HandlerThread thread = null;
        boolean published = false;
        try {
            thread = new HandlerThread("wired-adb-keepalive-observer");
            thread.setDaemon(true);
            thread.start();
            final HandlerThread startedThread = thread;
            ContentObserver obs = new ContentObserver(new Handler(thread.getLooper())) {
                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    // Signal only: all device-policy work stays on the worker thread.
                    session.waiter.wake();
                }
            };
            if (!current(session.gen)) return;
            ctx.getContentResolver().registerContentObserver(
                    Settings.Global.getUriFor(Settings.Global.ADB_ENABLED), false, obs);
            // Publish the fields under the lock, re-checking the
            // generation inside it: a stop or restart that landed while
            // registration was in flight must not leave this generation's
            // observer installed under a newer generation's ownership.
            synchronized (lifecycleLock) {
                if (!current(session.gen)) {
                    try { ctx.getContentResolver().unregisterContentObserver(obs); }
                    catch (RuntimeException ignored) {} catch (LinkageError ignored) {}
                    return;
                }
                observerThread = startedThread;
                observer = obs;
                observerContext = ctx;
                observerGen = session.gen;
                observerRegistered = true;
                published = true;
            }
            logSafe(session, "ContentObserver registered on adb_enabled.");
        } catch (RuntimeException e) {
            observerFailed(session, e);
        } catch (LinkageError e) {
            observerFailed(session, e);
        } finally {
            // If this generation's thread was started but its observer
            // was never published, no teardown can reach the thread
            // through the fields: quit it here.
            if (!published) quitQuietly(thread);
        }
    }

    private void observerFailed(Session session, Throwable t) {
        // This generation never published observer fields (publication
        // happens only after a successful registration), so only clear
        // the fields if they somehow hold this generation's instances;
        // never clear a newer generation's.
        synchronized (lifecycleLock) {
            if (observerGen == session.gen) {
                observerThread = null;
                observer = null;
                observerContext = null;
                observerGen = 0;
                observerRegistered = false;
            }
        }
        logSafe(session, "OBSERVER_FAILED: could not register ContentObserver: " + t + " (re-checks still cover adb_enabled)");
    }

    private static void quitQuietly(HandlerThread thread) {
        if (thread == null) return;
        try { thread.quitSafely(); }
        catch (RuntimeException ignored) {} catch (LinkageError ignored) {}
    }

    /**
     * The setting's current value, or null when obtaining the resolver
     * or reading throws (logged once per failure stretch). A failed
     * read is a failed check, never a dead worker.
     */
    private Integer readSetting(Session session, Context ctx) {
        try {
            ContentResolver resolver = ctx.getContentResolver();
            int value = Settings.Global.getInt(resolver, Settings.Global.ADB_ENABLED, -1);
            session.readFailureLogged = false;
            return Integer.valueOf(value);
        } catch (RuntimeException e) {
            return readFailed(session, message(e));
        } catch (LinkageError e) {
            return readFailed(session, String.valueOf(e));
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
    private void checkAndAssert(Session session, Context ctx, DevicePolicyManager dpm, String source) {
        if (!current(session.gen) || session.dpmFailed) return;
        // Rate limit restores after the start restore: at most one
        // write attempt per MIN_WRITE_INTERVAL_MS. The wait loops on
        // the clock, so a wake during the wait (another change) does
        // not shorten the interval; the check then proceeds normally,
        // so a restore is deferred by seconds, never dropped.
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
                    if (!current(session.gen) || session.dpmFailed) return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        Integer valueBox = readSetting(session, ctx);
        if (valueBox == null) {
            // A failed read confirms nothing: keep the re-check
            // cadence running past the window instead of parking on
            // the observer, which may never fire again.
            session.readbackFailed = true;
            return;
        }
        int value = valueBox.intValue();
        if (value != session.lastObserved) {
            logSafe(session, "adb_enabled transition " + label(session.lastObserved) + " -> " + value
                    + " observed by " + source + " at +" + session.elapsedSeconds() + "s");
            session.lastObserved = value;
        }
        if (!Decision.shouldWrite(value)) {
            session.readbackFailed = false;
            // The goal state is in place, so any earlier transient
            // write failure is moot.
            session.transientWriteFailed = false;
            session.firstTransientWriteFailureNanos = 0;
            if ("start".equals(source)) {
                statusSafe(session, "Wired ADB keepalive on: adb_enabled is already 1.", false);
                publishSensor(session, "adb_enabled=1");
            }
            return;
        }
        if (!current(session.gen) || session.dpmFailed) return;
        // Stamp the attempt before the call, so failed attempts count
        // against the rate limit too.
        session.lastWriteElapsedMs = session.elapsedMs();
        session.throttleLogged = false;
        try {
            dpm.setGlobalSetting(KIOSK_ADMIN, Settings.Global.ADB_ENABLED, "1");
        } catch (RuntimeException e) {
            if (!current(session.gen)) return;
            if (e instanceof SecurityException) {
                session.dpmFailed = true;
                if (readinessProblemQuiet(dpm) != null) {
                    logSafe(session, "NOT_DEVICE_OWNER: setGlobalSetting refused at +" + session.elapsedSeconds()
                            + "s because Kiosk Satellite is not (or no longer) the device owner with an active admin; will not be retried: " + message(e));
                    statusSafe(session, "Wired ADB keepalive inactive: Kiosk Satellite is not the device owner.", true);
                    publishSensor(session, "not device owner");
                    return;
                }
                logSafe(session, "DPM_FAILED: setGlobalSetting(adb_enabled, 1) failed at +" + session.elapsedSeconds()
                        + "s and will not be retried: " + message(e));
                statusSafe(session, "Wired ADB keepalive failed: setGlobalSetting was refused.", true);
                publishSensor(session, "setGlobalSetting failed");
                return;
            }
            // A non-Security throw (a binder transient, most likely at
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
                session.dpmFailed = true;
                logSafe(session, "DPM_FAILED: setGlobalSetting(adb_enabled, 1) was still failing at +"
                        + session.elapsedSeconds() + "s, after the start window; will not be retried: " + session.lastWriteError);
                statusSafe(session, "Wired ADB keepalive failed: setGlobalSetting was refused.", true);
                publishSensor(session, "setGlobalSetting failed");
                return;
            }
            logSafe(session, "DPM_FAILED (transient; will retry on the re-check cadence): setGlobalSetting(adb_enabled, 1) threw at +"
                    + session.elapsedSeconds() + "s: " + message(e));
            return;
        } catch (LinkageError e) {
            if (!current(session.gen)) return;
            session.dpmFailed = true;
            logSafe(session, "DPM_FAILED: setGlobalSetting(adb_enabled, 1) failed at +" + session.elapsedSeconds()
                    + "s and will not be retried: " + e);
            statusSafe(session, "Wired ADB keepalive failed: setGlobalSetting was refused.", true);
            publishSensor(session, "setGlobalSetting failed");
            return;
        }
        if (!current(session.gen)) return;
        session.transientWriteFailed = false;
        session.firstTransientWriteFailureNanos = 0;
        Integer afterBox = readSetting(session, ctx);
        if (afterBox == null) {
            // The write happened but cannot be confirmed: keep the
            // re-check cadence running so the state is re-read (and
            // re-written if it is still off) on the next check.
            session.readbackFailed = true;
            logSafe(session, "READ_FAILED: setGlobalSetting returned but the read-back threw at +"
                    + session.elapsedSeconds() + "s; will re-check on the cadence.");
            return;
        }
        int after = afterBox.intValue();
        session.lastObserved = after;
        if (after == 1) {
            session.readbackFailed = false;
            logSafe(session, "Re-asserted adb_enabled=1 via setGlobalSetting (" + source + ") at +" + session.elapsedSeconds()
                    + "s; read-back=" + after);
            statusSafe(session, "Wired ADB keepalive on: re-asserted adb_enabled=1.", false);
            publishSensor(session, "adb_enabled=" + after);
        } else {
            // The write did not stick. Say so honestly instead of
            // reporting success, and keep the re-check cadence running
            // (readbackFailed) so the write is retried.
            session.readbackFailed = true;
            logSafe(session, "READBACK_FAILED: setGlobalSetting returned but adb_enabled reads " + after
                    + " at +" + session.elapsedSeconds() + "s; will retry on the re-check cadence.");
            statusSafe(session, "Wired ADB keepalive: adb_enabled is " + after + " after a restore attempt.", true);
            publishSensor(session, "adb_enabled=" + after);
        }
    }

    /** Readiness re-check for labelling a refused write; never logs, never latches. */
    private String readinessProblemQuiet(DevicePolicyManager dpm) {
        try {
            if (!dpm.isDeviceOwnerApp(KIOSK_PACKAGE)) return "not owner";
            if (!dpm.isAdminActive(KIOSK_ADMIN)) return "admin not active";
            return null;
        } catch (RuntimeException e) {
            return null;
        } catch (LinkageError e) {
            return null;
        }
    }

    /** PluginHost exposes no Context; the plugin runs in the Kiosk process, so the current application is Kiosk's. */
    private static Context applicationContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThread.getMethod("currentApplication");
            Object app = currentApplication.invoke(null);
            return app instanceof Context ? (Context) app : null;
        } catch (Exception e) {
            return null;
        } catch (LinkageError e) {
            return null;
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
