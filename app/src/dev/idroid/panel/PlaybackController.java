// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.os.Handler;
import android.os.Looper;

/** Process-wide MediaSession; transport keys are delivered over the HID control socket. */
final class PlaybackController implements PlaybackRepository.Listener {
    private static final String CHANNEL = "running";
    private static final int MEDIA_NOTIFICATION_ID = 3;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static PlaybackController live;

    private final Context app;
    private final MediaSession session;
    private final NotificationManager notifications;
    private PlaybackState current = PlaybackState.EMPTY;

    private PlaybackController(Context context) {
        app = context.getApplicationContext();
        notifications = app.getSystemService(NotificationManager.class);
        session = new MediaSession(app, "iDroidGuestPlayback");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() {
                // For an unknown third-party source, PLAY_PAUSE is the only safe transport key:
                // an explicit Play key cannot pause an app that is already producing audio.
                if (current.known && !current.playing) {
                    MediaCommander.key(app, PanelLink.USAGE_PLAY);
                } else {
                    MediaCommander.key(app, PanelLink.USAGE_PLAY_PAUSE);
                }
            }
            @Override public void onPause() {
                if (current.known && current.playing) {
                    MediaCommander.key(app, PanelLink.USAGE_PAUSE);
                } else {
                    MediaCommander.key(app, PanelLink.USAGE_PLAY_PAUSE);
                }
            }
            @Override public void onSkipToNext() { MediaCommander.key(app, PanelLink.USAGE_NEXT); }
            @Override public void onSkipToPrevious() { MediaCommander.key(app, PanelLink.USAGE_PREVIOUS); }
        }, MAIN);
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        PlaybackRepository.add(app, this);
    }

    static void start(Context context) {
        final Context app = context.getApplicationContext();
        MAIN.post(() -> {
            if (live != null || !OneTouchAudio.backgroundEnabled(app)) return;
            live = new PlaybackController(app);
            live.session.setActive(true);
            live.onPlaybackState(PlaybackRepository.get());
        });
    }

    static void stopLive() {
        MAIN.post(() -> {
            if (live == null) return;
            PlaybackController controller = live;
            live = null;
            PlaybackRepository.remove(controller);
            controller.session.setActive(false);
            controller.session.release();
            if (controller.notifications != null) {
                controller.notifications.cancel(MEDIA_NOTIFICATION_ID);
            }
            PlaybackRepository.publish(PlaybackState.EMPTY);
            MediaWidgetProvider.refresh(controller.app);
        });
    }

    @Override
    public void onPlaybackState(PlaybackState state) {
        current = state == null ? PlaybackState.EMPTY : state;
        long actions = android.media.session.PlaybackState.ACTION_PLAY
                | android.media.session.PlaybackState.ACTION_PAUSE
                | android.media.session.PlaybackState.ACTION_PLAY_PAUSE
                | android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT
                | android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        int androidState;
        if (!current.known) {
            androidState = android.media.session.PlaybackState.STATE_NONE;
        } else if (current.playing) {
            androidState = android.media.session.PlaybackState.STATE_PLAYING;
        } else {
            androidState = android.media.session.PlaybackState.STATE_PAUSED;
        }
        session.setPlaybackState(new android.media.session.PlaybackState.Builder()
                .setActions(actions)
                .setState(androidState,
                        android.media.session.PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build());

        MediaMetadata.Builder metadata = new MediaMetadata.Builder();
        if (current.known) {
            metadata.putString(MediaMetadata.METADATA_KEY_TITLE, current.displayTitle())
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, current.displaySubtitle());
            if (current.artwork != null) {
                metadata.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, current.artwork);
            }
        }
        session.setMetadata(metadata.build());
        MediaWidgetProvider.refresh(app);
        postNotification();
    }

    private void postNotification() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return;
        Notification.Action previous = action(android.R.drawable.ic_media_previous,
                R.string.media_action_previous, PanelLink.USAGE_PREVIOUS);
        Notification.Action playPause = action(current.playing
                        ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                R.string.media_action_play_pause, PanelLink.USAGE_PLAY_PAUSE);
        Notification.Action next = action(android.R.drawable.ic_media_next,
                R.string.media_action_next, PanelLink.USAGE_NEXT);

        String title = current.known ? current.displayTitle() : app.getString(R.string.media_widget_empty);
        String text = current.known ? current.displaySubtitle()
                : app.getString(R.string.media_widget_empty_detail);
        Notification notification = new Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(title)
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .addAction(previous)
                .addAction(playPause)
                .addAction(next)
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .build();
        notifications.notify(MEDIA_NOTIFICATION_ID, notification);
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
