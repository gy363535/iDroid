// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

/** Preferences for background playback, media controls and widget prompting. */
final class OneTouchAudio {
    static final String PREFS = "panel";
    static final String BACKGROUND_AUDIO = "background_audio";
    static final String WIDGET_AUTO_ASKED = "media-widget-auto-asked";

    private OneTouchAudio() {}

    /** Independent from the legacy mixer/OEM-effects preference. */
    static boolean backgroundEnabled(Context context) {
        return prefs(context).getBoolean(BACKGROUND_AUDIO, false);
    }

    static void setBackgroundEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(BACKGROUND_AUDIO, enabled).apply();
    }

    static boolean autoPromptAsked(Context context) {
        return prefs(context).getBoolean(WIDGET_AUTO_ASKED, false);
    }

    static void setAutoPromptAsked(Context context, boolean asked) {
        prefs(context).edit().putBoolean(WIDGET_AUTO_ASKED, asked).apply();
    }

    static boolean widgetAdded(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context.getApplicationContext());
        ComponentName provider = new ComponentName(context.getPackageName(), MediaWidgetProvider.class.getName());
        int[] ids = manager.getAppWidgetIds(provider);
        return ids != null && ids.length > 0;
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

    static boolean shouldAskForWidget(Context context) {
        return Device.current(context).ios() && backgroundEnabled(context)
                && !widgetAdded(context) && !autoPromptAsked(context)
                && AppWidgetManager.getInstance(context.getApplicationContext())
                        .isRequestPinAppWidgetSupported();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
