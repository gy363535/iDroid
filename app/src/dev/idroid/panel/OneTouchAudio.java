// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

/** Preferences and gating for the one-touch audio / background playback experience. */
final class OneTouchAudio {
    static final String PREFS = "panel";
    static final String WIDGET_DECLINED = "media-widget-pin-declined";

    private OneTouchAudio() {}

    static boolean enabled(Context context) {
        return prefs(context).getBoolean(MainActivity.AUDIO_EFFECTS, false);
    }

    static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(MainActivity.AUDIO_EFFECTS, enabled).apply();
    }

    static boolean widgetDeclined(Context context) {
        return prefs(context).getBoolean(WIDGET_DECLINED, false);
    }

    static void setWidgetDeclined(Context context, boolean declined) {
        prefs(context).edit().putBoolean(WIDGET_DECLINED, declined).apply();
    }

    static boolean widgetAdded(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context.getApplicationContext());
        ComponentName provider = new ComponentName(context.getPackageName(), MediaWidgetProvider.class.getName());
        int[] ids = manager.getAppWidgetIds(provider);
        return ids != null && ids.length > 0;
    }

    static boolean shouldAskForWidget(Context context) {
        return enabled(context) && !widgetAdded(context) && !widgetDeclined(context)
                && AppWidgetManager.getInstance(context.getApplicationContext())
                        .isRequestPinAppWidgetSupported();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
