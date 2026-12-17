// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

/**
 * Optional power saving for background guest playback. When the panel goes to the Android
 * side while the guest is playing, we sleep the guest's built-in display (IDSL) so iOS stops
 * presenting frames and the idle GPU host stops rendering. The speaker link is untouched, so
 * playback carries on, and the foreground app is left alone.
 *
 * We deliberately do NOT inject HOME. The speaker is a single mixed PCM stream with no
 * metadata about which app produced it; a game, a video or a long alert is indistinguishable
 * from background-capable music, and HOME would background an app whose playback cannot
 * continue in the background. Sleeping the display is lossless by contrast: the app stays in
 * the foreground, audio keeps flowing, and the panel wakes exactly where the user left it.
 *
 * Ownership of a sleep is persisted, not a process-local generation: the Android app process
 * can die while a dimmed guest survives, and the replacement process must still wake it on
 * reconnect. The stable key is the panel socket path, which identifies that guest across a
 * reattach even though Kernel.boot advances its generation. A wake is never gated by the
 * preference's current value, the away latch, or the generation — once we dimmed a guest we
 * owe it a wake, even if the option was switched off in between.
 *
 * Ownership is recorded BEFORE the sleep is written, and every power request carries an
 * ordered version. So a write that lands but whose confirmation read fails still owes a wake,
 * and a wake issued after the user returns always supersedes a delayed sleep applied later on
 * the guest's input thread. Sleep and wake share one lock for the same reason.
 */
final class BackgroundPowerSave {
    private static final String TAG = "iDroidPowerSave";
    /** Opt-in preference: sleep the guest's screen when the panel goes to the Android side. */
    static final String ENABLED = "backgroundPowerSave";
    /** Persisted owner: panel socket path of a guest this feature put to sleep. */
    private static final String DIMMED_PATH = "powerSaveDimmedPath";

    /** Playback must already be underway when the user leaves; audio starting afterwards
     *  (a game alerted, a video was opened) must not turn the display off behind their back.
     *  A few seconds is enough to discard a one-off notification sting. */
    private static final long MIN_PLAYBACK_MS = 3000L;
    /** A track that began right as the user left still counts: re-check within this window. */
    private static final long PLAYBACK_WAIT_MS = 30000L;
    /** Delay between re-checks while a track builds up to MIN_PLAYBACK_MS. */
    private static final long PLAYBACK_RECHECK_MS = 2000L;
    /** Bounded wake retry while the panel is visible but the guest was briefly unreachable. */
    private static final int WAKE_RETRY_MAX = 6;
    private static final long WAKE_RETRY_MS = 800L;

    private static final android.os.Handler MAIN =
            new android.os.Handler(android.os.Looper.getMainLooper());
    /** Serialises the screen-state read and the power write so sleep/wake cannot interleave. */
    private static final Object ACTION_LOCK = new Object();
    private static volatile Runnable pendingSleep;
    private static volatile Runnable pendingWakeRetry;
    private static volatile int wakeAttempt;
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
     *
     * We capture whether the guest was already playing at the moment of leaving. Requiring
     * playback to predate the switch keeps a game or video opened after the user left from
     * darkening a panel they cannot see; with HOME gone, a lossless display sleep is safe for
     * any app that was genuinely producing sound when the user switched away.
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
        cancelWakeRetry();
        if (!enabled(c)) return;
        final boolean playingAtLeave = AudioLink.liveContinuousPlaybackMs() > 0;
        if (!playingAtLeave) {
            Log.i(TAG, "no playback when leaving; skip power save");
            return;
        }
        queueSleepCheck(c, 1200);
    }

    /**
     * Checks once whether playback that predates the switch has run long enough to justify
     * dimming. A track that has just begun is not a reason to give up the whole session: we
     * re-queue for a bounded window. But playback that was NOT already active on leaving never
     * enters this path at all (see onBackground), so audio that starts after the switch cannot
     * turn off the guest's display.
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
                    if (played <= 0) {
                        Log.i(TAG, "playback ended before threshold; skip power save");
                        return;
                    }
                    if (android.os.SystemClock.uptimeMillis() - backgroundSinceMs < PLAYBACK_WAIT_MS) {
                        Log.i(TAG, "playback building up (" + played + "ms); re-check power save");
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

                // Ownership FIRST, then the ordered power request. If the guest applies the
                // sleep but the confirmation read times out, the owner is still recorded, so a
                // later foreground/reconnect wakes it instead of leaving it dark. The ordered
                // version in the SLEEP frame makes any wake issued after this supersede a sleep
                // the guest's input thread applies late.
                prefs(c).edit().putString(DIMMED_PATH, path).apply();
                PanelLink.panelPower(c, true);
                Log.i(TAG, "guest display dimmed for background, path=" + path);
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

    private static void cancelWakeRetry() {
        if (pendingWakeRetry != null) {
            MAIN.removeCallbacks(pendingWakeRetry);
            pendingWakeRetry = null;
        }
        wakeAttempt = 0;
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
        wakeAttempt = 0;
        attemptWake(c, true);
    }

    /**
     * A panel link (re)connected or the guest reported its display off. If we still own a
     * sleep for this guest, this is the chance to discharge it even though the Activity's
     * foreground callbacks were missed while the guest was momentarily unreachable.
     * Safe to call unconditionally: a no-owner guest is ignored.
     */
    static void retryWake(final Context c) {
        new Thread(() -> {
            if (backgroundRequested) return;  // user is on the Android side; keep the sleep
            attemptWake(c, false);
        }, "wake-retry-link").start();
    }

    /** Performs the owned wake on the serialized worker; optionally schedules bounded retries
     *  while the panel is visible but the guest is transiently unreachable. */
    private static void attemptWake(final Context c, final boolean scheduleRetry) {
        new Thread(() -> {
            synchronized (ACTION_LOCK) {
                final String path = currentPath(c);
                String dimmed = prefs(c).getString(DIMMED_PATH, null);
                if (path == null || !path.equals(dimmed)) return;  // not a guest we dimmed
                Boolean on = PanelLink.guestScreenOn(c);
                if (on == null) {
                    Log.w(TAG, "guest unreachable on wake; keep owner for retry");
                    if (scheduleRetry) scheduleWakeRetry(c);
                    return;
                }
                if (!on) {
                    PanelLink.panelPower(c, false);
                    // Confirm the wake actually landed before discharging the owner. The
                    // ordered version in the frame guarantees this wake wins over any sleep
                    // applied late; read the state back to be sure before forgetting it.
                    Boolean after = PanelLink.guestScreenOn(c);
                    if (after == null || !after) {
                        Log.w(TAG, "wake not confirmed; keep owner for retry");
                        if (scheduleRetry) scheduleWakeRetry(c);
                        return;
                    }
                    Log.i(TAG, "guest woken for foreground");
                }
                // Discharge only once the guest is known awake (wake confirmed, or already on).
                cancelWakeRetry();
                prefs(c).edit().remove(DIMMED_PATH).apply();
            }
        }, "wake-guest").start();
    }

    private static void scheduleWakeRetry(final Context c) {
        if (wakeAttempt >= WAKE_RETRY_MAX) {
            Log.w(TAG, "wake retry budget exhausted; owner kept for next panel event");
            return;
        }
        final int attempt = ++wakeAttempt;
        pendingWakeRetry = () -> {
            pendingWakeRetry = null;
            attemptWake(c, true);
        };
        MAIN.postDelayed(pendingWakeRetry, WAKE_RETRY_MS * attempt / 2 + WAKE_RETRY_MS);
    }

    /** A guest ended: forget any sleep we owned for it, across process restarts too. */
    static void onGuestEnd(Context c, int boot) {
        cancelPending();
        cancelWakeRetry();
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
