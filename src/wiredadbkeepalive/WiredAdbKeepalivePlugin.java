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
 * queuing behind the worker's wait between re-checks.
 * <li>Each start is a generation. The worker captures its generation number
 * and its own Waiter, and exits as soon as a newer generation exists, so a
 * worker that outlives a stop() call in a slow system call can never loop
 * as a second, unowned generation.
 * <li>If Kiosk is still not the device owner at the end of the start
 * window, or the DPM call itself fails, that is logged distinctly and the
 * DPM call is never retried: neither condition fixes itself.
 * </ul>
 */
public final class WiredAdbKeepalivePlugin implements KioskPlugin {
    private static final String KIOSK_PACKAGE = "me.jxl.kiosk_satellite";
    private static final ComponentName KIOSK_ADMIN =
            new ComponentName(KIOSK_PACKAGE, KIOSK_PACKAGE + ".KioskAdminReceiver");
    private static final long POLL_MS = 30000L;
    private static final long POLL_WINDOW_MS = 5 * 60 * 1000L;

    private volatile PluginHost host;
    private volatile boolean stopped;
    private volatile boolean dpmFailed;
    private volatile int lastObserved = Integer.MIN_VALUE;
    private volatile int generation;
    private volatile boolean observerRegistered;
    private volatile boolean readbackFailed;
    private volatile ExecutorService worker;
    private volatile HandlerThread observerThread;
    private volatile ContentObserver observer;
    private volatile Context context;
    private long startedNanos;

    @Override
    public void start(PluginHost host, Map<String, Object> settings) {
        // A start after (or even without) a stop retires the previous
        // generation first: its worker sees a stale generation number
        // and exits, and its executor is shut down here.
        teardown();
        this.host = host;
        this.stopped = false;
        this.dpmFailed = false;
        this.lastObserved = Integer.MIN_VALUE;
        this.observerRegistered = false;
        this.readbackFailed = false;
        this.startedNanos = System.nanoTime();
        final int gen = ++generation;
        final Waiter waiter = new Waiter();
        try {
            ExecutorService executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
                public Thread newThread(Runnable task) {
                    Thread thread = new Thread(task, "wired-adb-keepalive");
                    thread.setDaemon(true);
                    return thread;
                }
            });
            worker = executor;
            executor.submit(new Runnable() {
                public void run() { runLoop(gen, waiter); }
            });
        } catch (RuntimeException e) {
            logSafe("start failed: " + message(e));
        }
    }

    @Override
    public void configure(Map<String, Object> settings) {}

    @Override
    public void execute(String command, Map<String, Object> arguments) {}

    @Override
    public void onEvent(String event, Map<String, Object> payload) {}

    @Override
    public void stop() {
        stopped = true;
        generation++;
        teardown();
        host = null;
    }

    /** Retire the current generation's observer, observer thread and worker. Never throws. */
    private void teardown() {
        teardownObserver();
        ExecutorService executor = worker;
        worker = null;
        context = null;
        if (executor != null) {
            // shutdownNow interrupts the worker's wait, so this returns promptly.
            executor.shutdownNow();
            try { executor.awaitTermination(1, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private void teardownObserver() {
        ContentObserver obs = observer;
        observer = null;
        observerRegistered = false;
        if (obs != null && context != null) {
            try { context.getContentResolver().unregisterContentObserver(obs); }
            catch (RuntimeException ignored) {} catch (LinkageError ignored) {}
        }
        HandlerThread thread = observerThread;
        observerThread = null;
        if (thread != null) thread.quitSafely();
    }

    private boolean current(int gen) {
        return !stopped && gen == generation;
    }

    private void runLoop(int gen, Waiter waiter) {
        try {
            runLoopInner(gen, waiter);
        } catch (Throwable t) {
            // Nothing may kill the worker silently: the Future from
            // submit() is never read, so an uncaught failure here would
            // leave the plugin looking started while doing nothing.
            if (current(gen)) {
                logSafe("WORKER_FAILED: unexpected failure, plugin inactive: " + t);
                statusSafe("Wired ADB keepalive failed: unexpected error.", true);
            }
        } finally {
            // Terminal exit: drop this generation's observer and let the
            // executor's thread end instead of parking for the plugin's life.
            if (gen == generation) {
                teardownObserver();
                ExecutorService executor = worker;
                if (executor != null) executor.shutdown();
            }
        }
    }

    private void runLoopInner(int gen, Waiter waiter) {
        Context ctx = applicationContext();
        if (ctx == null) {
            logSafe("NO_CONTEXT: could not get the application Context reflectively; cannot reach DevicePolicyManager.");
            statusSafe("Wired ADB keepalive failed: no Context.", true);
            return;
        }
        context = ctx;
        DevicePolicyManager dpm;
        try {
            dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
        } catch (RuntimeException e) {
            logSafe("NO_DPM: getSystemService(DEVICE_POLICY_SERVICE) failed: " + message(e));
            statusSafe("Wired ADB keepalive failed: no DevicePolicyManager.", true);
            return;
        } catch (LinkageError e) {
            logSafe("NO_DPM: getSystemService(DEVICE_POLICY_SERVICE) failed: " + e);
            statusSafe("Wired ADB keepalive failed: no DevicePolicyManager.", true);
            return;
        }
        if (dpm == null) {
            logSafe("NO_DPM: DevicePolicyManager service is null.");
            statusSafe("Wired ADB keepalive failed: no DevicePolicyManager.", true);
            return;
        }
        // Device owner may only be granted during the start window (for
        // example while provisioning finishes), so the readiness check is
        // retried on the re-check cadence inside the window and only
        // becomes terminal when the window ends.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(POLL_WINDOW_MS);
        String notReady = readinessProblem(dpm);
        while (notReady != null && current(gen) && !dpmFailed) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remainingMs <= 0) break;
            try {
                waiter.await(Math.min(POLL_MS, remainingMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!current(gen) || dpmFailed) return;
            notReady = readinessProblem(dpm);
        }
        if (!current(gen) || dpmFailed) return;
        if (notReady != null) {
            logSafe(notReady);
            statusSafe("Wired ADB keepalive inactive: Kiosk Satellite is not the device owner.", true);
            publishSensor("not device owner");
            return;
        }
        logSafe("Device owner confirmed for " + KIOSK_PACKAGE + "; keeping adb_enabled=1.");
        registerObserver(gen, waiter, ctx);
        checkAndAssert(gen, ctx, dpm, "start");
        boolean windowLogged = false;
        while (current(gen) && !dpmFailed) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            boolean woken;
            try {
                if (remainingMs > 0) {
                    woken = waiter.await(Math.min(POLL_MS, remainingMs));
                } else {
                    // Past the start window only the observer triggers
                    // checks — unless the observer never registered or
                    // the last write did not read back, in which case
                    // the re-check cadence keeps running as the fallback.
                    if (!windowLogged) {
                        windowLogged = true;
                        logSafe("Poll window finished (" + (POLL_WINDOW_MS / 1000) + " s); ContentObserver still watching adb_enabled.");
                    }
                    if (observerRegistered && !readbackFailed) {
                        woken = waiter.await(TimeUnit.DAYS.toMillis(1));
                        if (!woken) continue;
                    } else {
                        woken = waiter.await(POLL_MS);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!current(gen) || dpmFailed) return;
            checkAndAssert(gen, ctx, dpm, woken ? "observer" : "poll");
        }
    }

    /** Null when the DPM write can be attempted, else the terminal log line for the readiness problem. */
    private String readinessProblem(DevicePolicyManager dpm) {
        boolean owner;
        boolean adminActive;
        try {
            owner = dpm.isDeviceOwnerApp(KIOSK_PACKAGE);
            adminActive = owner && dpm.isAdminActive(KIOSK_ADMIN);
        } catch (RuntimeException e) {
            logSafe("OWNER_CHECK_FAILED: device owner check threw: " + message(e));
            statusSafe("Wired ADB keepalive failed: device owner check failed.", true);
            dpmFailed = true;
            return "OWNER_CHECK_FAILED";
        } catch (LinkageError e) {
            logSafe("OWNER_CHECK_FAILED: device owner check threw: " + e);
            statusSafe("Wired ADB keepalive failed: device owner check failed.", true);
            dpmFailed = true;
            return "OWNER_CHECK_FAILED";
        }
        if (!owner) {
            return "NOT_DEVICE_OWNER: " + KIOSK_PACKAGE + " is not the device owner; setGlobalSetting would fail, not retrying.";
        }
        if (!adminActive) {
            return "ADMIN_NOT_ACTIVE: " + KIOSK_ADMIN.flattenToShortString() + " is not the active admin; setGlobalSetting would fail, not retrying.";
        }
        return null;
    }

    private void registerObserver(final int gen, final Waiter waiter, final Context ctx) {
        HandlerThread thread = null;
        try {
            thread = new HandlerThread("wired-adb-keepalive-observer");
            thread.setDaemon(true);
            thread.start();
            final HandlerThread startedThread = thread;
            ContentObserver obs = new ContentObserver(new Handler(thread.getLooper())) {
                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    // Signal only: all device-policy work stays on the worker thread.
                    waiter.wake();
                }
            };
            if (!current(gen)) {
                thread.quitSafely();
                return;
            }
            ctx.getContentResolver().registerContentObserver(
                    Settings.Global.getUriFor(Settings.Global.ADB_ENABLED), false, obs);
            if (!current(gen)) {
                try { ctx.getContentResolver().unregisterContentObserver(obs); }
                catch (RuntimeException ignored) {} catch (LinkageError ignored) {}
                thread.quitSafely();
                return;
            }
            observerThread = startedThread;
            observer = obs;
            observerRegistered = true;
            logSafe("ContentObserver registered on adb_enabled.");
        } catch (RuntimeException e) {
            if (thread != null) thread.quitSafely();
            observerThread = null;
            observer = null;
            observerRegistered = false;
            logSafe("OBSERVER_FAILED: could not register ContentObserver: " + message(e) + " (re-checks still cover adb_enabled)");
        }
    }

    /** One check: log any observed transition, write 1 if the decision says so, verify by reading back. */
    private void checkAndAssert(int gen, Context ctx, DevicePolicyManager dpm, String source) {
        if (!current(gen) || dpmFailed) return;
        ContentResolver resolver = ctx.getContentResolver();
        int value = Settings.Global.getInt(resolver, Settings.Global.ADB_ENABLED, -1);
        if (value != lastObserved) {
            logSafe("adb_enabled transition " + label(lastObserved) + " -> " + value
                    + " observed by " + source + " at +" + elapsedSeconds() + "s");
            lastObserved = value;
        }
        if (!Decision.shouldWrite(value)) {
            readbackFailed = false;
            if ("start".equals(source)) {
                statusSafe("Wired ADB keepalive on: adb_enabled is already 1.", false);
                publishSensor("adb_enabled=1");
            }
            return;
        }
        if (!current(gen) || dpmFailed) return;
        try {
            dpm.setGlobalSetting(KIOSK_ADMIN, Settings.Global.ADB_ENABLED, "1");
        } catch (RuntimeException e) {
            dpmFailed = true;
            if (e instanceof SecurityException && readinessProblemQuiet(dpm) != null) {
                logSafe("NOT_DEVICE_OWNER: setGlobalSetting refused at +" + elapsedSeconds()
                        + "s because Kiosk Satellite is not (or no longer) the device owner with an active admin; will not be retried: " + message(e));
                statusSafe("Wired ADB keepalive inactive: Kiosk Satellite is not the device owner.", true);
                publishSensor("not device owner");
                return;
            }
            logSafe("DPM_FAILED: setGlobalSetting(adb_enabled, 1) failed at +" + elapsedSeconds()
                    + "s and will not be retried: " + message(e));
            statusSafe("Wired ADB keepalive failed: setGlobalSetting was refused.", true);
            publishSensor("setGlobalSetting failed");
            return;
        }
        int after = Settings.Global.getInt(resolver, Settings.Global.ADB_ENABLED, -1);
        lastObserved = after;
        if (after == 1) {
            readbackFailed = false;
            logSafe("Re-asserted adb_enabled=1 via setGlobalSetting (" + source + ") at +" + elapsedSeconds()
                    + "s; read-back=" + after);
            statusSafe("Wired ADB keepalive on: re-asserted adb_enabled=1.", false);
            publishSensor("adb_enabled=" + after);
        } else {
            // The write did not stick. Say so honestly instead of
            // reporting success, and keep the re-check cadence running
            // (readbackFailed) so the write is retried.
            readbackFailed = true;
            logSafe("READBACK_FAILED: setGlobalSetting returned but adb_enabled reads " + after
                    + " at +" + elapsedSeconds() + "s; will retry on the re-check cadence.");
            statusSafe("Wired ADB keepalive: adb_enabled is " + after + " after a restore attempt.", true);
            publishSensor("adb_enabled=" + after);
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

    private String elapsedSeconds() {
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        return String.valueOf(ms / 1000) + "." + String.valueOf((ms % 1000) / 100);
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

    private void statusSafe(String message, boolean error) {
        PluginHost snapshot = safeHost();
        if (snapshot == null) return;
        try { snapshot.status(truncate(message, 1000), error); } catch (RuntimeException ignored) {} catch (LinkageError ignored) {}
    }

    private void publishSensor(String state) {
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
