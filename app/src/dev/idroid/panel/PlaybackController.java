// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.session.MediaSession;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

/**
 * Process-wide MediaSession for background guest transport keys.
 *
 * <p>This first upstream slice has no guest metadata reporter, so the Android session exposes
 * only transport actions and a generic notification. HID records are sent through the ordinary
 * panel input path; title/artwork synchronization can be added separately.
 */
final class PlaybackController {
    private static final String CHANNEL = "running";
    // Distinct from BackgroundService's foreground notification (2) and download notices.
    private static final int MEDIA_NOTIFICATION_ID = 4001;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static PlaybackController live;

    private final Context app;
    private final MediaSession session;
    private final NotificationManager notifications;

    private PlaybackController(Context context) {
        app = context.getApplicationContext();
        notifications = app.getSystemService(NotificationManager.class);
        session = new MediaSession(app, "iDroidGuestPlayback");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() {
                // Without guest state, Android 13 may derive this from the primary media button.
                // Use a consumer-page Play/Pause toggle rather than an unsafe explicit Play.
                sendTransport(PlaybackCommands.systemPlay(false, false));
            }

            @Override public void onPause() {
                sendTransport(PlaybackCommands.systemPause(false, false));
            }

            /**
             * Physical PLAY_PAUSE and headset hook are toggles. Android's default dispatcher
             * would otherwise route PLAY_PAUSE to onPlay() based on STATE_NONE.
             */
            @Override public boolean onMediaButtonEvent(Intent intent) {
                if (intent != null) {
                    KeyEvent event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                    if (event != null) {
                        int key = event.getKeyCode();
                        boolean toggle = key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                                || key == KeyEvent.KEYCODE_HEADSETHOOK;
                        boolean play = key == KeyEvent.KEYCODE_MEDIA_PLAY;
                        boolean pause = key == KeyEvent.KEYCODE_MEDIA_PAUSE;
                        if (toggle || play || pause) {
                            if (event.getAction() == KeyEvent.ACTION_DOWN
                                    && event.getRepeatCount() == 0) {
                                if (toggle) {
                                    sendTransport(PlaybackCommands.toggle(false, false));
                                } else if (play) {
                                    sendTransport(PlaybackCommands.play(false, false));
                                } else {
                                    sendTransport(PlaybackCommands.pause(false, false));
                                }
                            }
                            return true;
                        }
                    }
                }
                return super.onMediaButtonEvent(intent);
            }

            @Override public void onSkipToNext() {
                MediaCommander.key(app, PanelLink.USAGE_NEXT);
            }

            @Override public void onSkipToPrevious() {
                MediaCommander.key(app, PanelLink.USAGE_PREVIOUS);
            }
        }, MAIN);
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
    }

    static void start(Context context) {
        final Context app = context.getApplicationContext();
        MAIN.post(() -> {
            if (live != null || !OneTouchAudio.backgroundEnabled(app)) return;
            live = new PlaybackController(app);
            live.session.setActive(true);
            live.updateState();
            live.postNotification();
        });
    }

    static void stopLive() {
        MAIN.post(() -> {
            if (live == null) return;
            PlaybackController controller = live;
            live = null;
            controller.session.setActive(false);
            controller.session.release();
            MediaCommander.deactivate();
            if (controller.notifications != null) {
                controller.notifications.cancel(MEDIA_NOTIFICATION_ID);
            }
        });
    }

    private void updateState() {
        long actions = android.media.session.PlaybackState.ACTION_PLAY_PAUSE
                | android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT
                | android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        session.setPlaybackState(new android.media.session.PlaybackState.Builder()
                .setActions(actions)
                .setState(android.media.session.PlaybackState.STATE_NONE,
                        android.media.session.PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build());
    }

    private void postNotification() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return;
        Notification.Action previous = action(android.R.drawable.ic_media_previous,
                R.string.media_action_previous, PlaybackCommands.HID_PREVIOUS);
        int playPauseUsage = PlaybackCommands.displayedPlayPauseKey(false, false);
        Notification.Action playPause = action(android.R.drawable.ic_media_play,
                R.string.media_action_play_pause, playPauseUsage);
        Notification.Action next = action(android.R.drawable.ic_media_next,
                R.string.media_action_next, PlaybackCommands.HID_NEXT);

        Notification notification = new Notification.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(app.getString(R.string.settings_background_audio))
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

    private void sendTransport(PlaybackCommands.Transport transport) {
        int usage = PlaybackCommands.keyUsage(transport);
        if (usage != 0) MediaCommander.key(app, usage);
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
