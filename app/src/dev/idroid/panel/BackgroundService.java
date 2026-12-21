// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Keeps the app's process, and with it iOS, running while the app is not on the screen: a
 * foreground service with a quiet notification. Without it the system ended the process
 * soon after the user went elsewhere (seen on the Galaxy S24 Ultra), so iOS's timers and
 * notifications stopped, and the next visit booted iOS again. Started once a boot has the
 * system running, while the app is in the foreground (a background start is refused), and
 * stopped when the system ends: a failed boot, its end, a shut down or a device switch.
 */
public final class BackgroundService extends Service {
    static final String STOP_ON_REMOVE = "stopPhoneOnTaskRemoval";
    private static final String CHANNEL = "running";
    private static final int NOTIFICATION = 2;

    private static final String EXTRA_GENERATION = "guest_generation";
    private static final String EXTRA_DEVICE = "guest_device";

    private static volatile BackgroundService running;

    // Android's ring/silent switch is iOS's ring/silent toggle. Observe it from the service
    // so it keeps following the guest while the panel Activity is in the background.
    private android.content.BroadcastReceiver ringerMode;
    private int ownedGeneration = -1;
    private Device ownedDevice;
    // Kernel.boot can hold its lock while waiting for guest files. Never wait for that lock on
    // Android's main thread after startForeground(); serialize validation/link startup here.
    private final java.util.concurrent.ExecutorService guestStartQueue =
            java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "background-guest-start");
                thread.setDaemon(true);
                return thread;
            });

    static void start(Context c) {
        start(c, Device.current(c), Kernel.generation());
    }

    static void start(Context c, Device device, int generation) {
        Intent intent = new Intent(c.getApplicationContext(), BackgroundService.class)
                .putExtra(EXTRA_DEVICE, device == null ? "" : device.name())
                .putExtra(EXTRA_GENERATION, generation);
        try {
            c.startForegroundService(intent);
        } catch (RuntimeException e) {  // ForegroundServiceStartNotAllowedException, and the like
            Log.w("iDroid", "cannot keep iOS running in the background", e);
        }
    }

    /** The system has ended: the notification goes, and the process is no longer held. */
    static void stop() {
        BackgroundService s = running;
        if (s != null) s.stopSelf();
    }

    static boolean isRunning() {
        return running != null;
    }

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // startForegroundService is sent on every successful boot, so onStartCommand runs
        // many times for one service instance. The Android switch has to be watched once.
        startRingerWatch();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        running = this;
        Device currentDevice = Device.current(this);
        CharSequence title = currentDevice.words(getString(R.string.running_title));
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.running_channel),
                NotificationManager.IMPORTANCE_LOW));  // (MIN makes the system add a louder notice)
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(title)
                .setContentText(getString(R.string.running_text))
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            // watchOS has no guest speaker driver and starts no AudioLink; do not claim an
            // active media-playback FGS type for that guest. Phone/tablet guests use the type
            // while the boot service keeps their process and audio alive.
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            if (currentDevice != Device.WATCH)
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
            startForeground(NOTIFICATION, n, type);
        } else {
            startForeground(NOTIFICATION, n);
        }

        int requestedGeneration = intent == null ? -1 : intent.getIntExtra(EXTRA_GENERATION, -1);
        String requestedName = intent == null ? "" : intent.getStringExtra(EXTRA_DEVICE);
        Device requestedDevice = null;
        if (requestedName != null && !requestedName.isEmpty()) {
            try { requestedDevice = Device.valueOf(requestedName); }
            catch (IllegalArgumentException ignored) { }
        }

        final Device expectedDevice = currentDevice;
        final Device targetDevice = requestedDevice;
        final int targetGeneration = requestedGeneration;
        guestStartQueue.execute(() ->
                validateAndStart(targetDevice, expectedDevice, targetGeneration, startId));
        // Not restarted by the system: a new process has no system running until a boot.
        return START_NOT_STICKY;
    }

    private void validateAndStart(Device requestedDevice, Device currentDevice,
                                  int requestedGeneration, int startId) {
        // startForegroundService is asynchronous. A guest switch/exit can finish before this
        // command is processed. Validate under the same Kernel lock used by switchTo() so a
        // stale request never reconnects sockets for a dead or replaced generation. This runs
        // off the main thread because boot/file preparation can hold Kernel.class for seconds.
        synchronized (Kernel.class) {
            boolean valid = requestedDevice != null
                    && requestedDevice == currentDevice
                    && requestedGeneration >= 0
                    && requestedGeneration == Kernel.generation()
                    && Kernel.guestAlive();
            if (!valid) {
                if (running == this) running = null;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelfResult(startId);
                return;
            }
            ownedGeneration = requestedGeneration;
            ownedDevice = requestedDevice;
            if (OneTouchAudio.backgroundEnabled(this)) {
                // The boot worker can lose its Activity generation when HOME is pressed before
                // RUNNING. The service follows the guest, so it owns background media channels
                // once boot succeeds; starts are idempotent with the foreground path.
                if (currentDevice != Device.WATCH) {
                    AudioLink reader = AudioLink.obtain(this, AudioLink.socketPath(this));
                    reader.start(this, AudioLink.socketPath(this));
                    AudioLink.effectsChanged();
                }
                if (currentDevice.ios()) {
                    RingerLink.start(this);
                    PlaybackController.start(this);
                    NowPlayingLink.start(this);
                }
            }
        }
    }

    private void startRingerWatch() {
        if (ringerMode != null) return;
        ringerMode = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                boolean ring = ((android.media.AudioManager) c.getSystemService(Context.AUDIO_SERVICE))
                        .getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL;
                // A broadcast runs on Android's main thread. It only updates a channel that
                // a successful boot already started; it must not create one after guest end.
                RingerLink.updateIfActive(ring);
            }
        };
        android.content.IntentFilter f =
                new android.content.IntentFilter(android.media.AudioManager.RINGER_MODE_CHANGED_ACTION);
        try {
            if (Build.VERSION.SDK_INT >= 33)
                registerReceiver(ringerMode, f, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(ringerMode, f);
        } catch (RuntimeException e) {
            ringerMode = null;
            Log.w("iDroid", "cannot watch Android's ring/silent switch", e);
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Settings has its own task. Removing it must never end the guest.
        if (rootIntent == null || !new android.content.ComponentName(this, MainActivity.class)
                .equals(rootIntent.getComponent()) || Device.current(this) != Device.PHONE
                || !getSharedPreferences("panel", MODE_PRIVATE).getBoolean(STOP_ON_REMOVE, false)) return;
        int removed = Kernel.generation();
        Context app = getApplicationContext();
        new Thread(() -> {
            synchronized (Kernel.class) {
                if (running != this || Kernel.generation() != removed
                        || Device.current(app) != Device.PHONE || DownloadService.running() || Installer.busy()
                        || !app.getSharedPreferences("panel", MODE_PRIVATE).getBoolean(STOP_ON_REMOVE, false)) return;
                // The callback can arrive after the user already reopened the panel.
                try {
                    android.app.ActivityManager am = app.getSystemService(android.app.ActivityManager.class);
                    for (android.app.ActivityManager.AppTask task : am.getAppTasks()) {
                        Intent base = task.getTaskInfo().baseIntent;
                        if (base == null || rootIntent.getComponent().equals(base.getComponent())) return;
                    }
                } catch (RuntimeException e) {
                    return;  // Cannot verify that the panel is gone.
                }
                // A reattached guest has no BootStats. Verify its live panel under the boot lock.
                if (Kernel.stats == null && !Kernel.panelAnswers(app)) return;
                if (new InstallJobs(Device.PHONE.home(app)).guestBusy()) return;
                Kernel.restart(app);  // stops and waits for disconnect, the next launch boots
            }
        }, "removed-panel").start();
    }

    @Override
    public void onDestroy() {
        if (ringerMode != null) {
            try { unregisterReceiver(ringerMode); }
            catch (IllegalArgumentException ignored) { }
            ringerMode = null;
        }
        PlaybackController.stopLive();
        NowPlayingLink.stopLive();
        // Kernel's terminal/switch paths normally retire these first. If this service owned
        // the current generation (or no replacement guest is alive), make destruction a final
        // cleanup too; never tear down links belonging to a newer generation.
        if (ownedGeneration == Kernel.generation() || !Kernel.guestAlive()) {
            AudioLink.stopLive();
            RingerLink.stopLive();
        }
        guestStartQueue.shutdown();
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
