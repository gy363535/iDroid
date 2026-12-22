// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;

/** Preference and policy for background guest audio and its media controls. */
final class OneTouchAudio {
    static final String PREFS = "panel";
    static final String BACKGROUND_AUDIO = "background_audio";

    private OneTouchAudio() {}

    /** Independent from the legacy mixer/OEM-effects preference. */
    static boolean backgroundEnabled(Context context) {
        return prefs(context).getBoolean(BACKGROUND_AUDIO, false);
    }

    static void setBackgroundEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(BACKGROUND_AUDIO, enabled).apply();
    }

    /** Background media retention exists only for iPhone/iPad guests. */
    static boolean retainAudioInBackground(Context context, Device device) {
        return BackgroundPlaybackPolicy.retainAfterStop(
                device != null && device.ios(), backgroundEnabled(context));
    }

    static boolean retainAudioInBackground(Context context) {
        return retainAudioInBackground(context, Device.current(context));
    }

    static boolean controlsActive(Context context) {
        return retainAudioInBackground(context) && Kernel.guestAlive();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
