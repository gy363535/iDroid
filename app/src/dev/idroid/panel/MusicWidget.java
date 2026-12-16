// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.widget.RemoteViews;

import java.util.List;

/**
 * Live home-screen now-playing widget that mirrors Kugou's iOS "concept" card: a large rounded
 * card tinted to the album art, a vinyl record with the round cover, track title/artist, three
 * fading lyric lines, and transport controls. It follows the guest by polling Kugou's own
 * play-queue plist each second and decrypting the cached .krc; buttons send HID media keys over a
 * control-only link, so they work with the panel closed and the phone locked.
 */
public final class MusicWidget extends AppWidgetProvider {
    static final String ACTION_PLAY = "dev.idroid.panel.WIDGET_PLAY";
    static final String ACTION_PREV = "dev.idroid.panel.WIDGET_PREV";
    static final String ACTION_NEXT = "dev.idroid.panel.WIDGET_NEXT";
    static final String ACTION_LIKE = "dev.idroid.panel.WIDGET_LIKE";
    static final String ACTION_REFRESH = "dev.idroid.panel.WIDGET_REFRESH";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static boolean ticking;
    private static Context appCtx;
    private static boolean liked;

    // Cache the generated card so the 1 s tick doesn't redraw a gradient every time.
    private static Bitmap cachedCard;
    private static int cachedColor, cachedW, cachedH;

    private static final Runnable TICK = new Runnable() {
        @Override public void run() {
            Context c = appCtx;
            if (c != null) refreshAll(c);
            MAIN.postDelayed(this, 1000);
        }
    };

    static void startTicking(Context c) {
        if (c != null) appCtx = c.getApplicationContext();
        if (ticking) return;
        ticking = true;
        MAIN.post(TICK);
    }

    @Override public void onEnabled(Context c) { startTicking(c); }

    @Override
    public void onUpdate(Context c, AppWidgetManager mgr, int[] appWidgetIds) {
        startTicking(c);
        for (int id : appWidgetIds) update(c, mgr, id, null);
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        super.onReceive(c, intent);
        String a = intent == null ? null : intent.getAction();
        if (ACTION_REFRESH.equals(a)) { refreshAll(c); return; }
        android.util.Log.i("iDroidControl", "widget action=" + a);
        if (ACTION_PLAY.equals(a)) {
            PanelLink.controlTap(c, PanelLink.PAGE_CONSUMER, PanelLink.USAGE_PLAY_PAUSE);
        } else if (ACTION_NEXT.equals(a)) {
            PanelLink.controlTap(c, PanelLink.PAGE_CONSUMER, PanelLink.USAGE_NEXT);
        } else if (ACTION_PREV.equals(a)) {
            PanelLink.controlTap(c, PanelLink.PAGE_CONSUMER, PanelLink.USAGE_PREVIOUS);
        } else if (ACTION_LIKE.equals(a)) {
            liked = !liked;  // visual toggle only; Kugou has no HID "favorite" key
        } else return;
        refreshAll(c);
    }

    private static PendingIntent action(Context c, String a) {
        return PendingIntent.getBroadcast(c, a.hashCode(),
                new Intent(c, MusicWidget.class).setAction(a),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static void refreshAll(Context c) {
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(c);
            ComponentName provider = new ComponentName(c, MusicWidget.class);
            for (int id : mgr.getAppWidgetIds(provider)) update(c, mgr, id, null);
        } catch (Throwable ignored) {
        }
    }

    private static void update(Context c, AppWidgetManager mgr, int id, Bundle opts) {
        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.music_widget);
        KugouNowPlaying.Track t = KugouNowPlaying.current(c);

        String title = t == null ? null : t.name;
        v.setTextViewText(R.id.widget_title,
                title == null ? c.getString(R.string.widget_empty) : title);
        v.setTextViewText(R.id.widget_artist,
                t == null || t.singer == null ? "" : t.singer);

        // Three lyric lines: current + the two that follow, with a fading trail in the layout.
        String l1 = "", l2 = "", l3 = "";
        if (t != null) {
            long progress = PlaybackClock.progress(c, t);
            List<KugouNowPlaying.Line> lines = KugouNowPlaying.lyrics(c, t);
            int idx = KugouNowPlaying.lineIndex(lines, progress);
            if (idx >= 0) {
                l1 = lines.get(idx).text;
                if (idx + 1 < lines.size()) l2 = lines.get(idx + 1).text;
                if (idx + 2 < lines.size()) l3 = lines.get(idx + 2).text;
            }
        }
        v.setTextViewText(R.id.widget_lyric,
                l1.isEmpty() ? c.getString(R.string.widget_lyric_hint) : l1);
        v.setTextViewText(R.id.widget_lyric_2, l2);
        v.setTextViewText(R.id.widget_lyric_3, l3);

        // Album art (cover preferred) drives both the circular vinyl label and the mood colour.
        String artUrl = t == null ? null : (t.coverUrl != null ? t.coverUrl : t.avatarUrl);
        final Bitmap raw = ArtLoader.get(artUrl, () -> refreshAll(appCtx != null ? appCtx : c));
        Bitmap round = WidgetArt.circle(raw);
        if (round != null) v.setImageViewBitmap(R.id.widget_cover, round);
        else v.setImageViewResource(R.id.widget_cover, R.drawable.ic_launcher_foreground);

        // Card background, tinted to the cover and sized to the actual widget bounds.
        int color = WidgetArt.moodColor(raw);
        int[] size = widgetSize(c, mgr, id, opts);
        if (cachedCard == null || cachedColor != color || cachedW != size[0] || cachedH != size[1]) {
            DisplayMetrics dm = c.getResources().getDisplayMetrics();
            cachedCard = WidgetArt.card(size[0], size[1], dm.density, color);
            cachedColor = color; cachedW = size[0]; cachedH = size[1];
        }
        v.setImageViewBitmap(R.id.widget_card_bg, cachedCard);

        v.setImageViewResource(R.id.widget_like,
                liked ? R.drawable.ic_widget_like_on : R.drawable.ic_widget_like);
        v.setOnClickPendingIntent(R.id.widget_like, action(c, ACTION_LIKE));
        v.setOnClickPendingIntent(R.id.widget_play, action(c, ACTION_PLAY));
        v.setOnClickPendingIntent(R.id.widget_next, action(c, ACTION_NEXT));
        v.setOnClickPendingIntent(R.id.widget_prev, action(c, ACTION_PREV));
        mgr.updateAppWidget(id, v);
    }

    private static int[] widgetSize(Context c, AppWidgetManager mgr, int id, Bundle opts) {
        int w = 320, h = 180;
        try {
            Bundle o = opts != null ? opts : mgr.getAppWidgetOptions(id);
            if (o != null) {
                DisplayMetrics dm = c.getResources().getDisplayMetrics();
                int fw = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0);
                int fh = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0);
                if (fw <= 0) fw = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0);
                if (fh <= 0) fh = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0);
                if (fw > 0) w = (int) (fw * dm.density);
                if (fh > 0) h = (int) (fh * dm.density);
            }
        } catch (Throwable ignored) {
        }
        return new int[]{w, h};
    }

    @Override
    public void onAppWidgetOptionsChanged(Context c, AppWidgetManager mgr, int id, Bundle opts) {
        cachedCard = null;  // force repaint at the new size
        update(c, mgr, id, opts);
    }
}
