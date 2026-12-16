// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.util.Log;

/**
 * Offers the battery tip once: the first time the panel goes to Android while the guest is
 * playing. A notification is used because the Activity is no longer on screen at that point.
 * Accepting pins the music widget to the home screen (via the system's own confirm dialog) and
 * turns on background power saving; declining is remembered so it is only asked once.
 */
final class PowerSaveOffer {
    private static final String TAG = "iDroidPowerSave";
    private static final String CHANNEL = "powersave-tip";
    private static final int NOTIFICATION = 31;
    static final String ACTION_ACCEPT = "dev.idroid.panel.POWER_SAVE_ACCEPT";
    static final String ACTION_DECLINE = "dev.idroid.panel.POWER_SAVE_DECLINE";

    private PowerSaveOffer() {}

    /** Called from MainActivity.onStop, only when a guest is running and audio is live. */
    static void maybeShow(Context c) {
        if (BackgroundPowerSave.offered(c)) return;
        BackgroundPowerSave.markOffered(c);
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, c.getString(R.string.powersave_channel), NotificationManager.IMPORTANCE_HIGH));

        PendingIntent yes = PendingIntent.getBroadcast(c, 1,
                new Intent(c, OfferReceiver.class).setAction(ACTION_ACCEPT),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent no = PendingIntent.getBroadcast(c, 2,
                new Intent(c, OfferReceiver.class).setAction(ACTION_DECLINE),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification n = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(c.getString(R.string.powersave_offer_title))
                .setContentText(c.getString(R.string.powersave_offer_text))
                .setStyle(new Notification.BigTextStyle().bigText(c.getString(R.string.powersave_offer_text)))
                .setContentIntent(yes)
                .addAction(0, c.getString(R.string.powersave_offer_action), yes)
                .addAction(0, c.getString(R.string.powersave_offer_no), no)
                .setAutoCancel(true)
                .build();
        try {
            nm.notify(NOTIFICATION, n);
            Log.i(TAG, "power-save offer shown");
        } catch (Exception e) {
            Log.w(TAG, "cannot show power-save offer", e);
        }
    }

    /** Ask the system to place the live lyric widget; the launcher shows its own confirm. */
    static void pinWidget(Context c) {
        try {
            AppWidgetManager mgr = AppWidgetManager.getInstance(c);
            ComponentName provider = new ComponentName(c, MusicWidget.class);
            if (Build.VERSION.SDK_INT >= 26 && mgr.isRequestPinAppWidgetSupported()) {
                mgr.requestPinAppWidget(provider, null, null);
                Log.i(TAG, "pin widget requested");
            }
        } catch (Exception e) {
            Log.w(TAG, "cannot pin widget", e);
        }
    }

    /** Receiver for the notification's two actions. */
    public static final class OfferReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (ACTION_ACCEPT.equals(action)) {
                BackgroundPowerSave.setEnabled(c, true);
                pinWidget(c);
            } else if (ACTION_DECLINE.equals(action)) {
                BackgroundPowerSave.setEnabled(c, false);
                BackgroundPowerSave.markOffered(c);
            }
        }
    }
}
