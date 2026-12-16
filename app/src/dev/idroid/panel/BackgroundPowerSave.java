// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * Cuts the guest's rendering cost while the phone shows Android, without touching the
 * speaker link: a locked iOS stops presenting frames (the GPU host is the idle-heavy part)
 * but keeps playing music and keeps its timers, because those run in the guest, not its screen.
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
    /** Preference: the user has already been offered the widget/shortcut hint. */
    private static final String OFFERED = "backgroundPowerSaveOffered";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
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

    static boolean offered(Context c) {
        return prefs(c).getBoolean(OFFERED, false);
    }

    static void markOffered(Context c) {
        prefs(c).edit().putBoolean(OFFERED, true).apply();
    }

    /**
     * The panel is leaving for Android. Defer a little: a quick switch back (or a rotation)
     * should not flash the guest's screen, and the audio reader needs a moment to settle.
     * Reads the live screen state before tapping, so a guest already dark is left alone.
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
            if (!enabled(c) || Kernel.generation() != boot || !backgroundRequested) return;
            Boolean on = PanelLink.guestScreenOn(c);
            if (on == null) {
                Log.i(TAG, "guest not reachable; skip dim");
                return;  // guest gone or not answering; nothing to dim
            }
            if (!on) {
                Log.i(TAG, "guest already dark; nothing to dim");
                dimmedBoot = boot;
                return;
            }
            // Drive the guest's display power directly. A HID side-button tap does nothing in
            // iDroid's no-lock-screen design; IDSL makes iOS stop presenting frames so the
            // idle GPU host stops burning CPU while music keeps playing. panelPower first taps
            // HOME so a foreground music app backgrounds and stops its UI renders too.
            PanelLink.panelPower(c, true);
            dimmedBoot = boot;
            Log.i(TAG, "guest dimmed for background, boot=" + boot);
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
     * The panel is back. Wake only a guest we dimmed for this same boot, and only while it is
     * still dark (the user may have lit it from the lock screen in the meantime). Audio was
     * never stopped, so playback simply carries on through this.
     */
    static void onForeground(final Context c) {
        if (!backgroundRequested) return;  // never dimmed for this away-period; nothing to undo
        backgroundRequested = false;
        cancelPending();
        final int boot = dimmedBoot;
        if (boot != Kernel.generation()) return;
        new Thread(() -> {
            if (!enabled(c) || Kernel.generation() != boot) return;
            Boolean on = PanelLink.guestScreenOn(c);
            if (on != null && !on) {
                PanelLink.panelPower(c, false);
                Log.i(TAG, "guest woken for foreground");
            } else {
                Log.i(TAG, "guest already on or unreachable; no wake tap");
            }
            dimmedBoot = Integer.MIN_VALUE;
        }, "wake-guest").start();
    }

    /** A guest ended: forget any dim we owned for it. */
    static void onGuestEnd(int boot) {
        cancelPending();
        backgroundRequested = false;
        if (dimmedBoot == boot) dimmedBoot = Integer.MIN_VALUE;
    }
}
