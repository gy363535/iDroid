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
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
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
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final BackgroundStartState startState = new BackgroundStartState();
    private volatile boolean destroyed;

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

    /** Serialize an external settings change with in-flight service start reconciliation. */
    static void applyMasterSwitch(Context context, boolean enabled) {
        final Context app = context.getApplicationContext();
        if (enabled) {
            start(app);
            return;
        }
        BackgroundMediaQueue.execute(() -> retireBackgroundMedia(app));
    }

    /** Stop background-only media channels while preserving a visible panel's foreground audio. */
    static void retireBackgroundMedia(Context app) {
        synchronized (AudioLink.class) {
            PlaybackController.stopLive();
            NowPlayingLink.stopLive();
            if (AudioLink.hasStartedPanel()) {
                AudioLink.effectsChanged();
            } else {
                AudioLink.stopLive();
            }
        }
        MediaWidgetProvider.refresh(app);
    }

    /** The system has ended: the notification goes, and the process is no longer held. */
    static void stop() {
        requestStop(Kernel.generation(), true);
    }

    /** Stop only the start command owned by the specified guest generation. */
    static void stop(int generation) {
        requestStop(generation, false);
    }

    private static void requestStop(int generation, boolean terminal) {
        BackgroundService s = running;
        if (s == null) return;
        String deviceName;
        try {
            deviceName = Device.current(s).name();
        } catch (RuntimeException ignored) {
            deviceName = "";
        }
        BackgroundStartState.StopToken token = terminal
                ? s.startState.captureTerminalStop(generation, deviceName)
                : s.startState.captureStop(generation, deviceName);

        // Kernel.boot/restart/switchTo can hold Kernel.class while doing process and GPU work.
        // Validate guest/generation on the serial background queue; the main thread only runs
        // the final Android service transition and its start-id guard.
        BackgroundMediaQueue.execute(() -> {
            if (s.destroyed) return;
            boolean allowed;
            synchronized (Kernel.class) {
                allowed = !s.destroyed
                        && s.startState.canStop(token, Kernel.guestAlive(), Kernel.generation());
            }
            if (!allowed) return;
            s.mainHandler.post(() -> s.finishStop(token));
        });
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

        startState.noteStart(startId, requestedGeneration, requestedName);
        final Device targetDevice = requestedDevice;
        final String targetDeviceName = requestedName;
        final int targetGeneration = requestedGeneration;
        BackgroundMediaQueue.execute(() ->
                validateAndStart(targetDevice, targetDeviceName, currentDevice,
                        targetGeneration, startId));
        // Not restarted by the system: a new process has no system running until a boot.
        return START_NOT_STICKY;
    }

    private void validateAndStart(Device requestedDevice, String requestedDeviceName,
                                  Device currentDevice, int requestedGeneration, int startId) {
        if (destroyed) return;
        boolean valid;
        synchronized (Kernel.class) {
            if (destroyed) return;
            // startForegroundService is asynchronous. A guest switch/exit can finish before this
            // command is processed. Validate under the same Kernel lock used by switchTo() so a
            // stale request never reconnects sockets for a dead or replaced generation. This runs
            // off the main thread because boot/file preparation can hold Kernel.class for seconds.
            valid = requestedDevice != null
                    && requestedDevice == currentDevice
                    && requestedGeneration >= 0
                    && requestedGeneration == Kernel.generation()
                    && Kernel.guestAlive();
            if (valid) {
                ownedGeneration = requestedGeneration;
                ownedDevice = requestedDevice;
            }
        }

        if (!valid) {
            // stopForeground/stopSelfResult must run on the main thread. A newer start command may
            // already have placed this shared service back into foreground state; only the exact
            // newest command that Android agrees to stop may remove that state.
            mainHandler.post(() -> finishStaleStart(startId, requestedGeneration, requestedDeviceName));
            return;
        }

        final Context app = getApplicationContext();
        if (!currentDevice.ios() || !OneTouchAudio.backgroundEnabled(app)) {
            // Mac/watch and master-off commands must not retain background media channels. A
            // visible phone/tablet panel still owns its foreground reader and is preserved by
            // retireBackgroundMedia() through AudioLink.hasStartedPanel().
            retireBackgroundMedia(app);
            return;
        }

        synchronized (Kernel.class) {
            if (destroyed || requestedGeneration != Kernel.generation() || !Kernel.guestAlive()) {
                mainHandler.post(() -> finishStaleStart(startId, requestedGeneration, requestedDeviceName));
                return;
            }
            // The disable command is serialized on BackgroundMediaQueue. Re-read the preference
            // after the guest lock and generation recheck so a switch racing boot cannot leave
            // newly created channels enabled after the queued disable reconciliation.
            if (!OneTouchAudio.backgroundEnabled(app)) {
                retireBackgroundMedia(app);
                return;
            }
            // The boot worker can lose its Activity generation when HOME is pressed before
            // RUNNING. The service follows the guest, so it owns background media channels
            // once boot succeeds; starts are idempotent with the foreground path.
            AudioLink reader = AudioLink.obtain(app, AudioLink.socketPath(app));
            reader.start(app, AudioLink.socketPath(app));
            AudioLink.effectsChanged();
            RingerLink.start(app);
            PlaybackController.start(app);
            NowPlayingLink.start(app);
        }
    }

    private void finishStaleStart(int startId, int generation, String deviceName) {
        if (destroyed || !startState.isLatest(startId, generation, deviceName)) return;
        boolean stopped = stopSelfResult(startId);
        if (!BackgroundStartState.mayRemoveForeground(true, stopped)) return;
        if (running == this) running = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    private void finishStop(BackgroundStartState.StopToken token) {
        if (destroyed || running != this) return;
        // Re-check Android command ordering on the main thread. A newer onStartCommand updates
        // the token before this callback; stopSelfResult() is the final platform guard if the
        // system has a newer start id that has not updated our state yet. Do not acquire
        // Kernel.class here because replacement boots may hold it for seconds.
        if (!startState.matchesLatest(token)) return;
        boolean stopped = stopSelfResult(token.startId);
        if (!BackgroundStartState.mayRemoveForeground(true, stopped)) return;
        if (running == this) running = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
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
        destroyed = true;
        mainHandler.removeCallbacksAndMessages(null);
        if (ringerMode != null) {
            try { unregisterReceiver(ringerMode); }
            catch (IllegalArgumentException ignored) { }
            ringerMode = null;
        }
        final int destroyedGeneration = ownedGeneration;
        // Serialize destruction with queued boot/settings reconciliation. Otherwise a start
        // task that already passed its destroyed check could recreate a link after immediate
        // onDestroy cleanup.
        BackgroundMediaQueue.execute(() -> {
            if (destroyedGeneration != Kernel.generation() && Kernel.guestAlive()) return;
            PlaybackController.stopLive();
            NowPlayingLink.stopLive();
            // Kernel's terminal/switch paths normally retire these first. If this service owned
            // the current generation (or no replacement guest is alive), make destruction a final
            // cleanup too; never tear down links belonging to a newer generation.
            AudioLink.stopLive();
            RingerLink.stopLive();
        });
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
