// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.os.Build;

/**
 * Process-wide MediaSession for the guest's media keys. The session is not an Android music
 * player: it only exposes standard transport actions and publicly available metadata, while
 * key events are delivered to the guest over the dedicated HID control socket.
 */
final class PlaybackController implements PlaybackRepository.Listener {
    private static final String CHANNEL = "running";
    private static final int NOTIFICATION_ID = 2;
    private static PlaybackController live;

    private final Context app;
    private final MediaSession session;
    private final NotificationManager notifications;

    private PlaybackController(Context context) {
        app = context.getApplicationContext();
        notifications = app.getSystemService(NotificationManager.class);
        session = new MediaSession(app, "iDroidGuestPlayback");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { MediaCommander.key(app, PanelLink.USAGE_PLAY); }
            @Override public void onPause() { MediaCommander.key(app, PanelLink.USAGE_PAUSE); }
            @Override public void onSkipToNext() { MediaCommander.key(app, PanelLink.USAGE_NEXT); }
            @Override public void onSkipToPrevious() { MediaCommander.key(app, PanelLink.USAGE_PREVIOUS); }
        });
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        PlaybackRepository.add(app, this);
    }

    static synchronized void start(Context context) {
        if (live != null || !OneTouchAudio.enabled(context)) return;
        live = new PlaybackController(context);
        live.session.setActive(true);
        live.publish(live, PlaybackRepository.get());
    }

    static synchronized void stopLive() {
        if (live == null) return;
        PlaybackController controller = live;
        live = null;
        PlaybackRepository.remove(controller);
        controller.session.setActive(false);
        controller.session.release();
    }

    static synchronized void refreshWidgets() {
        if (live != null) MediaWidgetProvider.refresh(live.app);
    }

    @Override
    public void onPlaybackState(PlaybackState state) {
        publish(this, state);
        MediaWidgetProvider.refresh(app);
        postNotification(state);
    }

    private static void publish(PlaybackController c, PlaybackState state) {
        long actions = android.media.session.PlaybackState.ACTION_PLAY
                | android.media.session.PlaybackState.ACTION_PAUSE
                | android.media.session.PlaybackState.ACTION_PLAY_PAUSE
                | android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT
                | android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        int androidState = state != null && state.playing
                ? android.media.session.PlaybackState.STATE_PLAYING
                : android.media.session.PlaybackState.STATE_PAUSED;
        c.session.setPlaybackState(new android.media.session.PlaybackState.Builder()
                .setActions(actions)
                .setState(androidState,
                        android.media.session.PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build());

        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, state.displayTitle())
                .putString(MediaMetadata.METADATA_KEY_ARTIST, state.displaySubtitle());
        if (state != null && state.artwork != null) {
            metadata.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, state.artwork);
        }
        c.session.setMetadata(metadata.build());
    }

    private void postNotification(PlaybackState state) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        Notification.Action previous = action(android.R.drawable.ic_media_previous,
                R.string.media_action_previous, PanelLink.USAGE_PREVIOUS);
        Notification.Action playPause = action(state.playing
                        ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                R.string.media_action_play_pause, PanelLink.USAGE_PLAY_PAUSE);
        Notification.Action next = action(android.R.drawable.ic_media_next,
                R.string.media_action_next, PanelLink.USAGE_NEXT);

        Notification notification = new Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(state.displayTitle())
                .setContentText(state.displaySubtitle())
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .addAction(previous)
                .addAction(playPause)
                .addAction(next)
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .build();
        notifications.notify(NOTIFICATION_ID, notification);
    }

    private Notification.Action action(int icon, int label, int usage) {
        Intent intent = new Intent(app, MediaActionReceiver.class)
                .setAction(MediaActionReceiver.ACTION_MEDIA_KEY)
                .putExtra(MediaActionReceiver.EXTRA_USAGE, usage);
        PendingIntent pi = PendingIntent.getBroadcast(app, usage, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(icon, app.getString(label), pi).build();
    }
}
