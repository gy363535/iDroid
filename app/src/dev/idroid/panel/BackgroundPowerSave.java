// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * Cuts the guest's rendering cost while the phone shows Android, without touching the
 * speaker link: a sleeping iOS stops presenting frames and a backgrounded foreground app
 * stops animating, but the guest keeps playing music and keeps its timers, because those
 * run in the guest, not its screen.
 *
 * The guest's side button is a toggle, so this never sends it blind. It reads the guest's
 * current screen state first and only taps when the state differs from the one wanted. All of
 * it travels over short, control-only panel connections, the same way the ring/silent switch
 * reaches a background guest: no panel Activity and no display stream are needed.
 *
 * State is process-wide and bound to the boot generation so a guest that ended and rebooted
 * cannot be woken or dimmed on behalf of a previous session.
 */
final class BackgroundPowerSave {
    private static final String TAG = "iDroidPowerSave";
    /** Opt-in preference: dim the guest's screen when the panel goes to the Android side. */
    static final String ENABLED = "backgroundPowerSave";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /**
     * Sleep and wake are decisions on the same piece of state, so they must not overlap:
     * a sleep already in flight (its screen-state read is a blocking socket call) could
     * otherwise land after the user came back and leave a returned panel looking at a dark
     * guest. Serialising them makes the "should I still sleep / do I owe a wake" checks and
     * the control frames they send one indivisible action.
     */
    private static final Object ACTION_LOCK = new Object();
    private static volatile int dimmedBoot = Integer.MIN_VALUE;  // boot we sent to sleep
    private static volatile Runnable pendingSleep;
    // Several "left the panel" callbacks fire for one Android switch (onPause, loss of window
    // focus, then onStop). They must collapse into one dim, and one wake on return. This latch
    // makes onBackground/onForeground safe to call from every such path.
    private static volatile boolean backgroundRequested;

    private BackgroundPowerSave() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return prefs(c).getBoolean(ENABLED, false);
    }

    static void setEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean(ENABLED, on).apply();
        Log.i(TAG, "enabled=" + on);
    }

    /** True only while the guest is actually sending PCM to the speaker (track active). */
    private static boolean musicPlaying() {
        return AudioLink.liveLatencyMs() > 0;
    }

    /**
     * The panel is leaving for Android. Defer a little: a quick switch back (or a rotation)
     * should not flash the guest's screen, and the audio reader needs a moment to settle.
     * Reads the live screen state before tapping, so a guest already dark is left alone.
     * HOME is only sent while music is actually playing: backgrounding a foreground app the
     * user was using, when nothing is playing, gains no power and loses their place.
     */
    static void onBackground(final Context c) {
        // Idempotent: whichever "gone to Android" callback arrives first wins; the rest are
        // no-ops until the matching onForeground. This covers HOME key, gesture navigation,
        // notification shade, split screen, and the iOS-mis-touch case where the panel's
        // Activity state moves through several callbacks in one switch.
        if (backgroundRequested) return;
        backgroundRequested = true;
        cancelPending();
        if (!enabled(c)) return;
        final int boot = Kernel.generation();
        pendingSleep = () -> new Thread(() -> {
            synchronized (ACTION_LOCK) {
                // backgroundRequested is cleared the moment the user returns; re-check it
                // after the blocking screen-state read so a sleep in flight cannot land on
                // a panel the user is already looking at again.
                if (!backgroundRequested || !enabled(c) || Kernel.generation() != boot) return;
                if (!musicPlaying()) {
                    Log.i(TAG, "no guest music playing; skip power save");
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
                if (!backgroundRequested || Kernel.generation() != boot) return;
                // Drive the guest's display power directly. A HID side-button tap does nothing in
                // iDroid's no-lock-screen design; IDSL makes iOS stop presenting frames so the
                // idle GPU host stops burning CPU while music keeps playing. panelPower first taps
                // HOME so a foreground music app backgrounds and stops its UI renders too.
                PanelLink.panelPower(c, true);
                dimmedBoot = boot;  // we own a wake for this guest now
                Log.i(TAG, "guest dimmed for background, boot=" + boot);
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
     * The panel is back. Wake the guest if we dimmed it for this boot and it is still dark
     * (the user may have lit it from the lock screen in the meantime). Neither the toggle's
     * current value nor the away-latch gates the wake: once we have put a guest to sleep we
     * owe it a wake even if the user turned the option off while away, or the panel was
     * recreated and the latch was never set on this instance. Audio was never stopped, so
     * playback simply carries on through this.
     */
    static void onForeground(final Context c) {
        backgroundRequested = false;  // abort any sleep still in flight
        cancelPending();
        // Reconnect case: a guest dimmed by a previous panel instance is still dark even
        // though this instance never saw an onBackground. dimmedBoot (process-wide) is the
        // authority, so wake straight from it rather than requiring the away-latch.
        new Thread(() -> {
            synchronized (ACTION_LOCK) {
                final int boot = dimmedBoot;
                if (boot != Kernel.generation()) return;
                if (backgroundRequested) return;  // user already left again; a new sleep is pending
                Boolean on = PanelLink.guestScreenOn(c);
                if (on != null && !on) {
                    PanelLink.panelPower(c, false);
                    Log.i(TAG, "guest woken for foreground");
                } else {
                    Log.i(TAG, "guest already on or unreachable; no wake tap");
                }
                dimmedBoot = Integer.MIN_VALUE;
            }
        }, "wake-guest").start();
    }

    /** A guest ended: forget any dim we owned for it. */
    static void onGuestEnd(int boot) {
        cancelPending();
        backgroundRequested = false;
        if (dimmedBoot == boot) dimmedBoot = Integer.MIN_VALUE;
    }
}
