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
    /** A track must play at least this long before HOME is allowed to background the app. */
    private static final long MIN_PLAYBACK_MS = 3000L;

    private static final android.os.Handler MAIN =
            new android.os.Handler(android.os.Looper.getMainLooper());
    /** Serialises the screen-state read and the power write so sleep/wake cannot interleave. */
    private static final Object ACTION_LOCK = new Object();
    private static volatile Runnable pendingSleep;
    // Several "left the panel" callbacks fire for one Android switch. Collapse them into one
    // sleep and one wake; safe to call from onPause/onWindowFocusChanged/onStop together.
    private static volatile boolean backgroundRequested;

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

    /** True only for sustained guest playback, so a one-off alert cannot trigger HOME. */
    private static boolean musicPlaying() {
        return AudioLink.liveContinuousPlaybackMs() >= MIN_PLAYBACK_MS;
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
        cancelPending();
        if (!enabled(c)) return;
        pendingSleep = () -> new Thread(() -> {
            synchronized (ACTION_LOCK) {
                // Re-check after any blocking work: the user may have returned while this
                // worker was queued, in which case there is nothing to dim.
                if (!backgroundRequested || !enabled(c)
                        || Device.current(c) != Device.PHONE) return;
                final String path = currentPath(c);
                if (path == null) return;
                // Sustained playback only: HOME backgrounds the guest's foreground app, so a
                // short alert or a notification sound must never move the user's app away.
                if (!musicPlaying()) {
                    Log.i(TAG, "no sustained guest playback; skip power save");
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
                // HOME first (foreground app backgrounds, ~120 -> ~12 frames/s), then IDSL,
                // in one synchronous control connection so the power write completes before
                // this lock is released. No wake can observe a stale display state now.
                PanelLink.panelPower(c, true);
                prefs(c).edit().putString(DIMMED_PATH, path).apply();
                Log.i(TAG, "guest dimmed for background, path=" + path);
            }
        }, "dim-guest").start();
        MAIN.postDelayed(pendingSleep, 1200);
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
                if (on != null && !on) {
                    PanelLink.panelPower(c, false);
                    Log.i(TAG, "guest woken for foreground");
                } else {
                    Log.i(TAG, "guest already on or unreachable; no wake tap");
                }
                // Discharge the obligation regardless of the read result: the guest is either
                // awake now or gone/unreachable, and a later guest on this path must not be
                // woken on account of a sleep we performed for a previous one.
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
