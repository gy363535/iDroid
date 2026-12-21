// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

/** Home-screen media controls. Metadata is optional; transport buttons always send HID keys. */
public final class MediaWidgetProvider extends AppWidgetProvider {
    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        PlaybackState state = PlaybackRepository.get();
        for (int id : ids) manager.updateAppWidget(id, views(context, state));
    }

    static void refresh(Context context) {
        AppWidgetManager manager = AppWidgetManager.getInstance(context.getApplicationContext());
        int[] ids = manager.getAppWidgetIds(new ComponentName(context, MediaWidgetProvider.class));
        if (ids != null && ids.length > 0) {
            for (int id : ids) manager.updateAppWidget(id, views(context, PlaybackRepository.get()));
        }
    }

    private static RemoteViews views(Context context, PlaybackState state) {
        RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.media_widget);
        boolean active = OneTouchAudio.controlsActive(context);
        if (!active) {
            views.setTextViewText(R.id.media_title, context.getString(R.string.media_widget_disabled));
            views.setTextViewText(R.id.media_artist,
                    context.getString(R.string.settings_background_audio_off));
        } else if (state != null && state.hasText()) {
            views.setTextViewText(R.id.media_title, state.displayTitle());
            views.setTextViewText(R.id.media_artist, state.displaySubtitle());
        } else {
            views.setTextViewText(R.id.media_title, context.getString(R.string.media_widget_empty));
            views.setTextViewText(R.id.media_artist, context.getString(R.string.media_widget_empty_detail));
        }
        views.setBoolean(R.id.media_previous, "setEnabled", active);
        views.setBoolean(R.id.media_play_pause, "setEnabled", active);
        views.setBoolean(R.id.media_next, "setEnabled", active);
        if (state != null && state.artwork != null) {
            views.setImageViewBitmap(R.id.media_art, state.artwork);
        } else {
            views.setImageViewResource(R.id.media_art, R.drawable.ic_launcher_monochrome);
        }
        views.setImageViewResource(R.id.media_play_pause,
                state != null && state.playing
                        ? android.R.drawable.ic_media_pause
                        : android.R.drawable.ic_media_play);
        views.setOnClickPendingIntent(R.id.media_previous, keyIntent(context, PanelLink.USAGE_PREVIOUS));
        views.setOnClickPendingIntent(R.id.media_play_pause,
                keyIntent(context, PanelLink.USAGE_PLAY_PAUSE));
        views.setOnClickPendingIntent(R.id.media_next, keyIntent(context, PanelLink.USAGE_NEXT));
        return views;
    }

    private static PendingIntent keyIntent(Context context, int usage) {
        Intent intent = new Intent(context, MediaActionReceiver.class)
                .setAction(MediaActionReceiver.ACTION_MEDIA_KEY)
                .putExtra(MediaActionReceiver.EXTRA_USAGE, usage);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(context, usage, intent, flags);
    }
}
