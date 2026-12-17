// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

/**
 * Optional power saving for background guest music. When the panel goes to the Android side
 * during sustained guest playback, we send HOME (backgrounding the foreground music app so
 * its UI stops animating) and IDSL (sleeping the guest display so the idle GPU host stops
 * presenting frames). The audio link is never touched, so playback carries on.
 *
 * Ownership of a sleep is persisted, not a process-local generation: the Android app process
 * can die while a dimmed guest survives, and the replacement process must still wake it on
 * reconnect. The stable key is the panel socket path, which identifies that guest across a
 * reattach even though Kernel.boot advances its generation. A wake is never gated by the
 * preference's current value, the away latch, or the generation — once we dimmed a guest we
 * owe it a wake, even if the option was switched off in between.
 *
 * Sleep and wake are decisions on one piece of state, so they share a lock and complete the
 * blocking screen-state read and the power write on the same worker: a sleep already in
 * flight can never land on a panel the user has returned to.
 */
final class BackgroundPowerSave {
    private static final String TAG = "iDroidPowerSave";
    /** Opt-in preference: sleep the guest's screen when the panel goes to the Android side. */
    static final String ENABLED = "backgroundPowerSave";
    /** Persisted owner: panel socket path of a guest this feature put to sleep. */
    private static final String DIMMED_PATH = "powerSaveDimmedPath";
    /** A track must play at least this long before HOME is allowed to background the app.
     *  Long enough that a one-off notification, ringtone or alarm sting cannot trigger it. */
    private static final long MIN_PLAYBACK_MS = 20000L;
    /** Keep re-checking for sustained playback this long after leaving, then give up. Covers
     *  a song that starts right as the user switches away (it is still a real session). */
    private static final long PLAYBACK_WAIT_MS = 60000L;
    /** Delay between re-checks while a track is still building up to MIN_PLAYBACK_MS. */
    private static final long PLAYBACK_RECHECK_MS = 2000L;

    private static final android.os.Handler MAIN =
            new android.os.Handler(android.os.Looper.getMainLooper());
    /** Serialises the screen-state read and the power write so sleep/wake cannot interleave. */
    private static final Object ACTION_LOCK = new Object();
    private static volatile Runnable pendingSleep;
    // Several "left the panel" callbacks fire for one Android switch. Collapse them into one
    // sleep and one wake; safe to call from onPause/onWindowFocusChanged/onStop together.
    private static volatile boolean backgroundRequested;
    /** When this stretch of "gone to Android" began, for the bounded playback wait. */
    private static volatile long backgroundSinceMs;

    private BackgroundPowerSave() {}

    private static android.content.SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return prefs(c).getBoolean(ENABLED, false);
    }

    static void setEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean(ENABLED, on).apply();
        Log.i(TAG, "enabled=" + on);
    }

    private static String currentPath(Context c) {
        java.io.File p = PanelLink.socketPath(c);
        return p == null ? null : p.getAbsolutePath();
    }

    /**
     * The panel is leaving for Android. Defer a little: a quick switch back (or a rotation)
     * should not flash the guest's screen, and the audio reader needs a moment to settle.
     *
     * Only the iPhone option exposes this switch, and it must not reach iPad/Mac guests that
     * have no way to disable it, so the device is checked both here and on the sleep worker.
     */
    static void onBackground(final Context c) {
        if (Device.current(c) != Device.PHONE) return;
        // Whichever "gone to Android" callback arrives first wins; the rest are no-ops until
        // the matching onForeground. Covers HOME key, gestures, shade, split screen and the
        // iOS-mis-touch case where the Activity moves through several callbacks in one switch.
        if (backgroundRequested) return;
        backgroundRequested = true;
        backgroundSinceMs = android.os.SystemClock.uptimeMillis();
        cancelPending();
        if (!enabled(c)) return;
        queueSleepCheck(c, 1200);
    }

    /**
     * Checks once whether a long-running guest track justifies dimming. A track that has just
     * begun (or not yet begun) is not a reason to give up on the whole session: we re-queue for
     * a bounded window so a song started right as the user left still gets power saving, while
     * a one-off alert (which drains well before MIN_PLAYBACK_MS) never backgrounds the app.
     */
    private static void queueSleepCheck(final Context c, final long delayMs) {
        pendingSleep = () -> new Thread(() -> {
            synchronized (ACTION_LOCK) {
                // Re-check after any blocking work: the user may have returned while this
                // worker was queued, in which case there is nothing to dim.
                if (!backgroundRequested || !enabled(c)
                        || Device.current(c) != Device.PHONE) return;
                final String path = currentPath(c);
                if (path == null) return;

                final long played = AudioLink.liveContinuousPlaybackMs();
                if (played < MIN_PLAYBACK_MS) {
                    // Not sustained yet. Retry within the window so a fresh track counts;
                    // silence (played == 0) for the whole window is just not music playback.
                    if (android.os.SystemClock.uptimeMillis() - backgroundSinceMs < PLAYBACK_WAIT_MS) {
                        Log.i(TAG, "playback building up (" + played
                                + "ms); re-check power save");
                        queueSleepCheck(c, PLAYBACK_RECHECK_MS);
                    } else {
                        Log.i(TAG, "no sustained guest playback; skip power save");
                    }
                    return;
                }

                Boolean on = PanelLink.guestScreenOn(c);
                if (on == null) {
                    Log.i(TAG, "guest not reachable; skip dim");
                    return;  // guest gone or not answering; nothing to dim
                }
                if (!on) {
                    Log.i(TAG, "guest already dark; nothing to dim");
                    return;  // not ours: do not promise a wake we did not earn
                }
                if (!backgroundRequested) return;
                // HOME first (foreground app backgrounds, ~120 -> ~12 frames/s), then IDSL.
                // Only take ownership once the guest confirms it actually went to sleep: a
                // failed/unconfirmed write means there is no sleep to owe a wake for, and
                // recording it here would later dim a guest we never really put down.
                if (!PanelLink.panelPower(c, true)) {
                    Log.w(TAG, "dim not confirmed; skip owner");
                    return;
                }
                prefs(c).edit().putString(DIMMED_PATH, path).apply();
                Log.i(TAG, "guest dimmed for background, path=" + path);
            }
        }, "dim-guest").start();
        MAIN.postDelayed(pendingSleep, delayMs);
    }

    static void cancelPending() {
        if (pendingSleep != null) {
            MAIN.removeCallbacks(pendingSleep);
            pendingSleep = null;
        }
    }

    /**
     * The panel is back. Wake the guest if this feature dimmed it, even when a different
     * Android process owns the panel now, the option was switched off while away, or the
     * guest's generation advanced on reattach. Ownership lives in SharedPreferences keyed by
     * socket path; the generation is deliberately not a gate. Audio was never stopped, so
     * playback simply carries on through the wake.
     */
    static void onForeground(final Context c) {
        backgroundRequested = false;  // abort any sleep still in flight
        cancelPending();
        new Thread(() -> {
            synchronized (ACTION_LOCK) {
                final String path = currentPath(c);
                String dimmed = prefs(c).getString(DIMMED_PATH, null);
                if (path == null || !path.equals(dimmed)) return;  // not a guest we dimmed
                if (backgroundRequested) return;  // user already left again; a new sleep is pending
                Boolean on = PanelLink.guestScreenOn(c);
                if (on == null) {
                    // Transient connect/read failure, not proof the guest is gone. Keep the
                    // owner so a later onForeground (or reconnect) still owes this guest a
                    // wake — dropping it here would strand a dimmed guest on a dark screen.
                    Log.w(TAG, "guest unreachable on wake; keep owner for retry");
                    return;
                }
                if (!on) {
                    // Keep the owner unless the guest confirms it is awake. A wake write that
                    // failed or was not applied must be retried on the next foreground event;
                    // discharging here would strand a dimmed guest on a black screen.
                    if (!PanelLink.panelPower(c, false)) {
                        Log.w(TAG, "wake not confirmed; keep owner for retry");
                        return;
                    }
                    Log.i(TAG, "guest woken for foreground");
                } else {
                    Log.i(TAG, "guest already on; no wake tap");
                }
                // Discharge the obligation only once the guest is known awake (wake confirmed,
                // or already on). A guest we could not reach or wake keeps its owner so a later
                // onForeground still owes it a wake instead of leaving it dark.
                prefs(c).edit().remove(DIMMED_PATH).apply();
            }
        }, "wake-guest").start();
    }

    /** A guest ended: forget any sleep we owned for it, across process restarts too. */
    static void onGuestEnd(Context c, int boot) {
        cancelPending();
        backgroundRequested = false;
        // Ownership is keyed by socket path, not generation, so it survives a reattach. Clear
        // it here for the guest that just ended; a later guest on the same path starts undimmed.
        clearOwner(c, currentPath(c));
    }

    /** Clear persisted ownership for the given socket path (called when that guest ends). */
    static void clearOwner(Context c, String path) {
        String dimmed = prefs(c).getString(DIMMED_PATH, null);
        if (path != null && dimmed != null && dimmed.equals(path))
            prefs(c).edit().remove(DIMMED_PATH).apply();
    }
}
