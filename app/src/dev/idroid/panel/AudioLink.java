// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The client end of ikernel's audio link (kernel/hostlink.h): what the phone's speaker
 * plays, played on this device. The link is up once the phone's audio server is, and sends
 * samples only while something plays there. Reconnects for as long as it runs.
 *
 * The AudioTrack is stopped while silent so AudioFlinger does not starve
 * and accumulate idle underruns, uses low-latency mode with a compact jitter buffer, and
 * publishes its live output latency so HapticLink can align concurrent haptics with the
 * acoustic output.
 */
final class AudioLink {
    private static final String TAG = "iDroidAudio";
    private static final int FORMAT = 0x55414449;  // 'IDAU'
    /** Silence after the last received PCM chunk before stopping the track to avoid underruns. */
    private static final int IDLE_MS = 50;
    /** Target jitter cushion ahead of the playback head: absorbs a 21.3 ms guest IO cycle. */
    private static final int TARGET_MS = 25;
    /** Requested track capacity, subject to Android's minimum. */
    private static final int BUFFER_MS = 60;
    /** Discard oldest queued stream frames if total lag exceeds this threshold. */
    private static final int MAX_LAG_MS = 120;
    /** Upper bound on reported audio-to-haptic sync delay. */
    private static final int MAX_SYNC_MS = 250;
    /** Conservative initial HAL output latency estimate until AudioTrack.getTimestamp locks in. */
    private static final int DEFAULT_HAL_MS = 25;
    /** Retry cadence for a denied/delayed focus request that got no callback. */
    private static final long FOCUS_RETRY_MS = 1000;

    private volatile boolean running = true;

    // One speaker reader for the whole process, so it survives the panel Activity stopping
    // (Android Home / screen lock). The guest keeps running under BackgroundService; cutting
    // this link on Activity.onStop left it playing into a closed pipe = no sound in background.
    // It is retired when the guest system actually ends, never when the Activity stops.
    private static AudioLink live;  // guarded by AudioLink.class
    private File livePath;
    // Activities between onStart and onStop. In split screen and PiP the panel Activity can
    // stay started while Settings (its own task) is on top, so a settings toggle must know
    // whether a foreground panel still owns playback. Guarded by AudioLink.class.
    private static final java.util.WeakHashMap<Object, Boolean> startedPanels =
            new java.util.WeakHashMap<>();

    /** Records a panel Activity's onStart so shared-audio toggles know a visible owner exists. */
    static synchronized void panelStarted(Object panel) {
        if (panel != null) startedPanels.put(panel, Boolean.TRUE);
    }

    static synchronized void panelStopped(Object panel) {
        if (panel != null) startedPanels.remove(panel);
    }

    static synchronized boolean hasStartedPanel() {
        return !startedPanels.isEmpty();
    }

    /** The process-wide reader for this guest's audio socket. */
    static synchronized AudioLink obtain(android.content.Context app, File path) {
        if (live != null && live.running && path.equals(live.livePath)) return live;
        if (live != null) live.stop();
        live = new AudioLink();
        live.livePath = path;
        return live;
    }

    /** Retire the process-wide reader when the guest system ends or the device changes. */
    static synchronized void stopLive() {
        if (live == null) return;
        AudioLink a = live;
        live = null;  // forget first so a concurrent obtain() cannot get a dying reader
        a.stop();
    }

    /** Haptics read the live reader's latency; there is none on watchOS or after guest end. */
    static synchronized int currentOutputLatencyMs() {
        return live != null && live.running ? live.outputLatencyMs() : 0;
    }

    /** Input-device callbacks can arrive before the boot thread has published a reader. */
    static synchronized void devicesChanged(Context context) {
        if (live != null) live.onDevicesChanged(context);
    }

    /** A settings change rebuilds only the already-live reader, never a guest we no longer own. */
    static synchronized void effectsChanged() {
        if (live != null) live.onEffectsChanged();
    }

    private boolean started;
    private File path;
    private volatile HostSocket socket;
    private Thread thread;
    private android.content.Context app;
    private volatile int latencyMs;

    // The guest's speaker stream is a media playback like any other: it must join Android's
    // audio focus arbitration, otherwise guest sound and Android sound play over each other
    // (an incoming call, navigation or a local music app is not warned and cannot duck us).
    // Focus lives on this link for its whole life and is applied as a per-track gain only —
    // never by touching STREAM_MUSIC, which VolumeLink owns and keeps in sync with the guest.
    private android.media.AudioManager audioManager;
    // One request per playback burst. Android delivers OnAudioFocusChange on its main
    // looper, so a LOSS queued for burst A can otherwise run after the worker has drained A
    // and obtained focus for B. Each request carries its own generation and listener;
    // abandoning a burst retires that generation, and late callbacks are ignored.
    private static final class FocusClaim {
        final android.media.AudioFocusRequest request;
        final int generation;
        boolean abandoned;  // guarded by the owning AudioLink
        FocusClaim(android.media.AudioFocusRequest request, int generation) {
            this.request = request;
            this.generation = generation;
        }
    }
    private FocusClaim focus;       // current burst's request, guarded by this
    private int focusGeneration;    // monotonic, guarded by this
    // Start silent. Raise the gain only once focus is actually granted: a denied,
    // delayed or failed request must never let guest audio play over a live call.
    private volatile float focusGain = 0f;
    private float appliedGain = -1f;
    // Focus state is owned by the audio worker and guarded by this link, so a stop()
    // racing an in-flight request cannot leave a stopped activity holding focus.
    private boolean focusGranted;   // grant received, currently owns focus
    private boolean focusPending;   // DELAYED request awaiting a GAIN callback
    private boolean focusLostForBurst;  // permanent loss: no retry until the next burst
    private volatile boolean trackWantsFocus;  // a playback burst is active and needs focus
    private long nextFocusRetryMs;  // retry deadline for an outright FAILED request

    // Yield to EVERY Android-side sound owner, never play over it:
    //  - an incoming phone call (VOICE_COMMUNICATION) -> LOSS_TRANSIENT, mute at once, so the
    //    guest's music/ring/voice is never heard on top of the person talking;
    //  - the device ringtone / alarm / any other app's audio -> LOSS(_TRANSIENT), mute too;
    //  - navigation or a voice assistant -> CAN_DUCK, drop to a low level so the prompt wins;
    //  - the user listening to music on Android while the guest is idle -> we never claim
    //    focus at all (see requestFocus: only on the first PCM burst), so we cannot steal it.
    // In every mute case the socket keeps draining: stopping the reader would block the
    // guest's audio server and stall its own side of the call/music, which is worse.
    private void onFocusChange(int generation, int change) {
        synchronized (this) {
            // A callback queued for a drained/abandoned burst must not mutate the current
            // one. focus is cleared on abandon, and its generation is checked as well.
            FocusClaim claim = focus;
            if (claim == null || claim.abandoned || claim.generation != generation) {
                Log.i(TAG, "audio focus change=" + change + " ignored (retired generation=" + generation + ")");
                return;
            }
            switch (change) {
                case android.media.AudioManager.AUDIOFOCUS_GAIN:
                    // A delayed grant can arrive after stop() or after the burst drained.
                    // Never keep focus for playback that no longer wants it: release it.
                    if (!running || !trackWantsFocus) {
                        abandonFocus();
                        break;
                    }
                    // (Re)gained, possibly after a delayed request: restore full level.
                    focusGranted = true;
                    focusPending = false;
                    focusLostForBurst = false;
                    focusGain = 1f;
                    break;
                case android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                    // Navigation / notification may be delivered to a request that is still
                    // DELAYED and has never owned focus. It must stay silent until GAIN.
                    focusGain = focusGranted ? 0.25f : 0f;
                    break;
                case android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                    // Call / ringtone: silence now; Android restores focus when it ends.
                    focusGain = 0f;
                    break;
                case android.media.AudioManager.AUDIOFOCUS_LOSS:
                    // Permanent loss is NOT auto-restored. Unregister the request so a late
                    // GAIN cannot resurrect it, stay muted for the rest of the burst, and
                    // re-request only when a new burst starts.
                    focusLostForBurst = true;
                    releaseClaimLocked();
                    break;
            }
            Log.i(TAG, "audio focus change=" + change + " gain=" + focusGain
                    + " granted=" + focusGranted + " generation=" + generation);
        }
    }

    /**
     * Current end-to-end speaker output latency in milliseconds while audio is actively playing,
     * or 0 while silent. Used by HapticLink to keep concurrent haptics aligned with sound.
     */
    int outputLatencyMs() {
        return latencyMs;
    }

    private AudioDeviceInfo headset;
    private AudioTrack active;
    /** The effect setting the current (or next) track was built for, guarded by this. */
    private Boolean effectsEnabled;
    // Routing observers live for the shared reader, not the Activity's foreground interval.
    private android.os.Handler routingHandler;
    private android.media.AudioDeviceCallback routingAudioCallback;
    private android.hardware.input.InputManager.InputDeviceListener routingInputListener;
    // A device enumeration started before a newer plug/unplug callback must not publish last.
    private long headsetGeneration;

    // Both input and audio device callbacks can be first on plug or unplug.
    // Hold the same lock when detaching a track, so callbacks never race release().
    void onDevicesChanged(Context context) {
        refreshHeadset(context);
    }

    private void refreshHeadset() {
        refreshHeadset(app);
    }

    private void refreshHeadset(Context context) {
        if (!running || context == null) return;
        final long generation;
        synchronized (this) {
            if (!running) return;
            generation = ++headsetGeneration;
        }
        AudioDeviceInfo device = GamepadAudio.headset(context);
        synchronized (this) {
            // A newer enumeration owns the field once this one is stale, even if it has not
            // published yet; its result is the only one allowed to land after its query.
            if (!running || generation != headsetGeneration) return;
            headset = device;
            if (active != null) route();
        }
    }

    private void registerRoutingObservers() {
        if (app == null || audioManager == null || routingAudioCallback != null
                || !Device.current(app).ios()) return;
        routingHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        routingAudioCallback = new android.media.AudioDeviceCallback() {
            @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { refreshHeadset(); }
            @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { refreshHeadset(); }
        };
        routingInputListener = new android.hardware.input.InputManager.InputDeviceListener() {
            @Override public void onInputDeviceAdded(int deviceId) { refreshHeadset(); }
            @Override public void onInputDeviceRemoved(int deviceId) { refreshHeadset(); }
            @Override public void onInputDeviceChanged(int deviceId) { refreshHeadset(); }
        };
        audioManager.registerAudioDeviceCallback(routingAudioCallback, routingHandler);
        android.hardware.input.InputManager input =
                app.getSystemService(android.hardware.input.InputManager.class);
        if (input != null) input.registerInputDeviceListener(routingInputListener, routingHandler);
        refreshHeadset();
    }

    private void unregisterRoutingObservers() {
        android.media.AudioDeviceCallback audioCallback = routingAudioCallback;
        android.hardware.input.InputManager.InputDeviceListener inputListener = routingInputListener;
        routingHandler = null;
        routingAudioCallback = null;
        routingInputListener = null;
        if (audioManager != null && audioCallback != null) {
            audioManager.unregisterAudioDeviceCallback(audioCallback);
        }
        if (app != null && inputListener != null) {
            android.hardware.input.InputManager input =
                    app.getSystemService(android.hardware.input.InputManager.class);
            if (input != null) input.unregisterInputDeviceListener(inputListener);
        }
    }

    private void route() {
        AudioDeviceInfo previous = active.getPreferredDevice();
        if (previous != null) {
            if (headset != null && previous.getId() == headset.getId()) return;
            if (!prefer(null)) {
                // A stale preference that cannot be cleared must not survive
                // unplug. Reconnect with a fresh track, as for a failed write.
                try { socket.close(); } catch (IOException ignored) { }
                return;
            }
        }
        // A disappearing or unsupported sink can reject the request. Leave the
        // default in effect in that case. Never change Android's global route.
        if (headset != null) prefer(headset);
    }

    private boolean prefer(AudioDeviceInfo device) {
        try {
            return active.setPreferredDevice(device);
        } catch (SecurityException | IllegalArgumentException | IllegalStateException | UnsupportedOperationException e) {
            return false;
        }
    }

    /** Whether the user opted in to system audio effects (normal mixer) for guest audio. */
    private boolean systemAudioEffects() {
        if (app == null || Device.current(app) != Device.PHONE) return false;
        android.content.SharedPreferences p = app.getSharedPreferences("panel", 0);
        // The new master switch owns background playback. An untouched legacy install may
        // still have only the old foreground mixer preference; preserve that path until the
        // user explicitly changes the master switch.
        return OneTouchAudio.backgroundEnabled(app)
                || p.getBoolean(MainActivity.AUDIO_EFFECTS, false);
    }

    /**
     * Re-evaluate the effect opt-in. A real change closes the socket so the current connection
     * is rebuilt with a fresh AudioTrack; an ordinary foreground/background transition leaves
     * the track alone and playback stays continuous.
     */
    private void onEffectsChanged() {
        HostSocket s;
        synchronized (this) {
            if (!running || live != this) return;
            boolean enabled = systemAudioEffects();
            if (effectsEnabled != null && effectsEnabled == enabled) return;
            effectsEnabled = enabled;
            // After permanent focus loss this burst is intentionally silent. Rebuilding its
            // track now would make the next PCM chunk look like a fresh burst and request focus
            // back from the Android player that owns it. Leave the socket alone; the drain path
            // closes it at the real burst boundary, and the next burst builds with this value.
            if (focusLostForBurst && trackWantsFocus) return;
            s = socket;
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    /** The socket a system serves the speaker on, beside the device's root (--audio-socket). */
    static File socketPath(android.content.Context c) {
        return new File(Kernel.home(c), "audio.sock");
    }

    synchronized void start(android.content.Context app, File path) {
        if (!running || started || path == null) return;
        this.app = app == null ? null : app.getApplicationContext();
        this.path = path;
        if (this.app != null) {
            audioManager = (android.media.AudioManager) this.app.getSystemService(android.content.Context.AUDIO_SERVICE);
        }
        if (audioManager == null) {
            // No focus source (e.g. a null-context test): play normally, no arbitration.
            focusGain = 1f;
        }
        started = true;
        registerRoutingObservers();
        thread = new Thread(this::run, "audio-link");
        thread.start();
    }

    /** A fresh request and listener for this burst; the generation is captured in the callback. */
    private android.media.AudioFocusRequest buildFocusRequest(int generation) {
        android.media.AudioAttributes attrs = new android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        return new android.media.AudioFocusRequest.Builder(android.media.AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(change -> onFocusChange(generation, change))
                // Duck ourselves via the track's gain, not by letting the system
                // change STREAM_MUSIC (that would fight VolumeLink's two-way sync).
                .setWillPauseWhenDucked(true)
                // If another app holds locked focus, wait for GAIN instead of
                // starting muted forever. GAIN on a delayed request raises the gain.
                .setAcceptsDelayedFocusGain(true)
                .build();
    }

    /** Ask for focus right before the first PCM burst makes the track play. Never fatal. */
    private void requestFocus() {
        if (audioManager == null) return;
        synchronized (this) {
            if (!running || focus != null) return;
            // A new burst can request again even after a permanent loss in the previous one.
            focusLostForBurst = false;
            int generation = ++focusGeneration;
            FocusClaim claim = new FocusClaim(buildFocusRequest(generation), generation);
            focus = claim;
            int r;
            try {
                r = audioManager.requestAudioFocus(claim.request);
            } catch (RuntimeException e) {
                Log.w(TAG, "audio focus request failed", e);
                r = android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED;
            }
            boolean granted = r == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            boolean delayed = r == android.media.AudioManager.AUDIOFOCUS_REQUEST_DELAYED;
            // A failed or delayed request must stay silent. Only a synchronous grant
            // (or a later GAIN callback) may raise the track gain. This keeps guest audio
            // from playing over an already-locked call when no callback is guaranteed.
            focusGranted = granted;
            focusPending = delayed;  // DELAYED waits for a GAIN callback, does not retry
            focusGain = granted ? 1f : 0f;
            // Retry only an outright FAILED request, never a DELAYED one (it has a
            // callback) and never a permanent loss (wait for the next burst).
            long retryAt = (!granted && !delayed)
                    ? android.os.SystemClock.elapsedRealtime() + FOCUS_RETRY_MS : 0;
            if (!granted && !delayed) {
                // Android registered the listener before returning FAILED. Abandon the
                // rejected request to release that registration, while preserving the
                // retry deadline for a fresh request on the next slow-cadence attempt.
                releaseClaimLocked();
                nextFocusRetryMs = retryAt;
            } else {
                nextFocusRetryMs = 0;
            }
            Log.i(TAG, "audio focus request=" + r + " granted=" + granted
                    + " pending=" + delayed + " gain=" + focusGain + " generation=" + generation);
            // If stop() ran while the request was in flight, release the late grant now
            // instead of leaving a stopped activity holding focus.
            if ((granted || delayed) && !running) abandonFocus();
        }
    }

    /**
     * Retry an outright FAILED request on a slow cadence while this burst still plays.
     * A permanent loss or a DELAYED request must NOT be retried here: the former would
     * steal focus back from the app that just took it, the latter already has a callback.
     */
    private void retryFocusIfNeeded() {
        if (audioManager == null) return;
        synchronized (this) {
            if (!running || !trackWantsFocus || focus != null || focusLostForBurst) return;
            if (nextFocusRetryMs == 0 || android.os.SystemClock.elapsedRealtime() < nextFocusRetryMs) return;
        }
        requestFocus();
    }

    /**
     * Unregister the current request. Android registers its focus listener before a
     * request returns, so this is required for pending, granted, failed and permanently
     * lost claims alike. Callers hold the link lock.
     */
    private void releaseClaimLocked() {
        FocusClaim claim = focus;
        if (claim != null) {
            // Retire the generation before touching Android, so a queued callback from
            // this burst can no longer affect the next one.
            claim.abandoned = true;
            focus = null;
            try {
                audioManager.abandonAudioFocusRequest(claim.request);
            } catch (RuntimeException e) {
                Log.w(TAG, "audio focus abandon failed", e);
            }
        }
        focusGranted = false;
        focusPending = false;
        focusGain = 0f;
        appliedGain = -1f;
    }

    private void abandonFocus() {
        if (audioManager == null) return;
        synchronized (this) {
            // focusLostForBurst is deliberately kept: a permanent LOSS must last until a
            // new burst calls requestFocus(), not be cleared by its drain's abandon.
            releaseClaimLocked();
            nextFocusRetryMs = 0;
        }
    }

    void stop() {
        HostSocket s;
        Thread t;
        synchronized (this) {
            running = false;
            s = socket;
            t = thread;
        }
        latencyMs = 0;
        // Focus cleanup is the worker's job (see run()'s finally). Doing it here races
        // an in-flight request: stop() would see focusGranted=false and skip, then the
        // worker would receive a grant it never releases. Closing the socket and
        // interrupting below drive the worker to its finally where focus is abandoned.
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (t != null) t.interrupt();
        // The worker has been told to exit; no plug callback may resurrect routing state.
        unregisterRoutingObservers();
    }

    private static void raiseAudioPriority() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (SecurityException | IllegalArgumentException e) {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            } catch (SecurityException | IllegalArgumentException ignored) {
            }
        }
    }

    private void run() {
        raiseAudioPriority();
        byte[] header = new byte[16];
        AudioTimestamp ts = new AudioTimestamp();
        int attempt = 0;
        while (running) {
            AudioTrack track = null;
            try (HostSocket s = HostSocket.connect(path)) {
                synchronized (this) {
                    if (!running) break;
                    socket = s;
                }
                DataInputStream in = new DataInputStream(s.getInputStream());
                in.readFully(header);
                ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                int magic = h.getInt(), rate = h.getInt(), channels = h.getInt(), bits = h.getInt();
                if (magic != FORMAT || (bits != 16 && bits != 32) || channels < 1 || channels > 2 || rate < 8000 || rate > 192000)
                    throw new IOException("unexpected format");
                int encoding = bits == 32 ? AudioFormat.ENCODING_PCM_FLOAT : AudioFormat.ENCODING_PCM_16BIT;
                int frame = channels * (bits / 8);
                int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
                int minBytes = AudioTrack.getMinBufferSize(rate, mask, encoding);
                if (minBytes <= 0) throw new IOException("AudioTrack.getMinBufferSize: " + minBytes);
                int bufBytes = Math.max(minBytes, rate * BUFFER_MS / 1000 * frame);
                bufBytes += (frame - bufBytes % frame) % frame;
                // Record the configuration this track is being built for. A settings change
                // that lands during build() updates effectsEnabled and closes the socket; the
                // failed read then rebuilds the track from the newest preference.
                boolean effects;
                synchronized (this) {
                    if (!running) break;
                    effects = systemAudioEffects();
                    effectsEnabled = effects;
                }
                // Opt-in: normal mixer keeps OEM/system effects (Dolby, spatial audio)
                // applied to this track, as on v0.7.1. Default stays low latency so the
                // haptic-sync timing introduced in #1568/#741 is unchanged.
                AudioTrack.Builder builder = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(rate).setChannelMask(mask)
                                .setEncoding(encoding).build())
                        .setBufferSizeInBytes(bufBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM);
                if (!effects) {
                    builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
                }
                track = builder.build();
                appliedGain = -1f;  // a fresh track starts at full volume; reapply focus gain
                // Re-enumerate for every replacement track. The reader and its routing
                // observers survive HOME/lock, so a controller changed in the background must
                // replace or clear the cached device instead of being ignored when non-null.
                if (app != null && Device.current(app).ios()) refreshHeadset(app);
                synchronized (this) {
                    if (!running) break;
                    active = track;
                    route();
                }
                int bufFrames = Math.max(1, track.getBufferSizeInFrames());
                int target = Math.min(rate * TARGET_MS / 1000, Math.max(1, bufFrames / 2));
                int holdChunkFrames = Math.min(target, Math.max(1, rate * AudioIdlePolicy.HOLD_CHUNK_MS / 1000));
                int holdKeepFrames = Math.min(target, Math.max(holdChunkFrames, rate * AudioIdlePolicy.HOLD_KEEP_MS / 1000));
                // Start as soon as the cushion is queued. A short alert may never fill the
                // whole track, which is the default start threshold on streaming tracks.
                if (Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(target);
                // Reset retry backoff only after format validation and AudioTrack init succeed.
                attempt = 0;
                int maxLagBytes = Math.max(bufBytes, rate * MAX_LAG_MS / 1000 * frame);
                int keepBytes = (target + rate * 15 / 1000) * frame;
                byte[] buf = new byte[Math.max(frame, rate / 100 * frame)];  // up to 10 ms per read
                byte[] cushion = new byte[target * frame];
                // AudioTrack's byte[] overload rejects PCM_FLOAT. Reuse one native buffer for both formats.
                ByteBuffer pcm = ByteBuffer.allocateDirect(Math.max(buf.length, cushion.length));
                int carry = 0;
                float level = 0;
                long written = 0;
                long played = 0;
                long realEndFrame = 0;
                int lastHead = 0;
                int playing = rate;
                boolean rateAdjustable = true;
                boolean trackActive = false;
                long drainDeadline = 0;
                int halLatencyMs = DEFAULT_HAL_MS;
                AudioIdlePolicy idlePolicy = new AudioIdlePolicy();
                while (running) {
                    // A denied request has no callback: retry on a slow cadence, but only
                    // while there is real guest audio to play (never while idle).
                    if (trackActive) retryFocusIfNeeded();
                    // Apply focus gain once per cycle (only on change). Duck/silence never
                    // stops the reader: the socket keeps draining so the guest never stalls.
                    float gain = focusGain;
                    if (gain != appliedGain) {
                        try {
                            track.setVolume(gain);
                            appliedGain = gain;
                        } catch (IllegalStateException e) {
                            return;  // track released under us
                        }
                    }
                    if (trackActive && carry == 0) {
                        int avail = in.available();
                        int head = track.getPlaybackHeadPosition();
                        int delta = head - lastHead;
                        if (delta > 0) {
                            played += delta;
                            lastHead = head;
                        }
                        long aheadFrames = written - played;
                        long totalLagBytes = Math.max(0L, aheadFrames) * frame + avail;
                        if (totalLagBytes > maxLagBytes && avail >= frame) {
                            long skip = Math.min(avail, totalLagBytes - keepBytes);
                            skip -= skip % frame;
                            while (skip > 0) {
                                int drop = (int) Math.min(skip, buf.length);
                                in.readFully(buf, 0, drop);
                                skip -= drop;
                            }
                        }
                    }
                    int n;
                    try {
                        n = in.read(buf, carry, buf.length - carry);
                    } catch (SocketTimeoutException e) {
                        n = 0;
                    }
                    // A clean speaker close can follow the final PCM write immediately.
                    // Drain on EOF too, before release discards the queued frames.
                    if (n <= 0) {
                        if (trackActive && running) {
                            // Older releases wait for a full buffer before starting. Finish
                            // priming short clips with silence so their first frames play.
                            if (Build.VERSION.SDK_INT < 31 && written < bufFrames) {
                                while (written < bufFrames) {
                                    int pad = (int) Math.min(target, bufFrames - written);
                                    writeFully(track, pcm, cushion, pad * frame);
                                    written += pad;
                                }
                            }
                            // Keep the track running until the real audio tail has played, then
                            // hold briefly with bounded silence on transient socket timeouts so
                            // rapid inter-burst gaps do not trigger AudioTrack stop/start churn.
                            long now = android.os.SystemClock.uptimeMillis();
                            if (drainDeadline == 0) drainDeadline = now + MAX_SYNC_MS;
                            int delta = track.getPlaybackHeadPosition() - lastHead;
                            if (delta > 0) {
                                played += delta;
                                lastHead += delta;
                            }
                            long remainingReal = realEndFrame - played;
                            if (AudioIdlePolicy.isRealAudioRemaining(realEndFrame, played) && now < drainDeadline) {
                                int waitMs = (int) Math.min(IDLE_MS, (remainingReal * 1000 + rate - 1) / rate);
                                if (n < 0) {
                                    // EOF reads return immediately. Wait for the head instead.
                                    try {
                                        Thread.sleep(waitMs);
                                    } catch (InterruptedException stop) {
                                        return;
                                    }
                                } else {
                                    s.setSoTimeout(waitMs);
                                }
                                continue;
                            }
                            // Only silence remains (or drain timed out): zero reported haptic latency.
                            boolean realAudioTimedOut = AudioIdlePolicy.isRealAudioRemaining(realEndFrame, played);
                            latencyMs = 0;
                            if (n == 0 && running && !realAudioTimedOut) {
                                idlePolicy.beginHold(now);
                                if (idlePolicy.shouldKeepHolding(now)) {
                                    long aheadFrames = written - played;
                                    int pad = AudioIdlePolicy.silencePadFrames(aheadFrames, holdKeepFrames);
                                    if (pad > 0) {
                                        writeFully(track, pcm, cushion, pad * frame);
                                        written += pad;
                                    }
                                    s.setSoTimeout(idlePolicy.nextWaitMs(now, AudioIdlePolicy.HOLD_CHUNK_MS));
                                    continue;
                                }
                            }
                            track.stop();
                            if (rateAdjustable && playing != rate) {
                                track.setPlaybackRate(rate);
                                playing = rate;
                            }
                            idlePolicy.onStopped(now);
                            trackActive = false;
                            drainDeadline = 0;
                            latencyMs = 0;
                            written = 0;
                            played = 0;
                            realEndFrame = 0;
                            s.setSoTimeout(0);
                            // A drained short sound must not leave this activity holding
                            // media focus indefinitely. Mark no burst active first so a
                            // late GAIN for a pending request is released, then abandon
                            // both granted and pending focus. The next burst re-requests.
                            trackWantsFocus = false;
                            abandonFocus();
                            // An effects change deferred during a permanently lost burst can
                            // now rebuild at this real burst boundary. The following connection
                            // is a new playback burst and may request focus normally.
                            boolean rebuildForEffects;
                            synchronized (this) {
                                rebuildForEffects = running && effectsEnabled != null
                                        && effectsEnabled != effects;
                            }
                            if (rebuildForEffects) {
                                try { s.close(); } catch (IOException ignored) { }
                            }
                        }
                        if (n < 0) break;
                        continue;
                    }
                    int total = carry + n;
                    int usable = total - (total % frame);
                    int rem = total - usable;
                    if (usable == 0) {
                        carry = rem;
                        continue;
                    }
                    long realNow = android.os.SystemClock.uptimeMillis();
                    boolean wasHolding = idlePolicy.isHolding();
                    idlePolicy.onRealAudio(realNow);
                    if (drainDeadline != 0 || wasHolding) {
                        drainDeadline = 0;
                        if (trackActive) s.setSoTimeout(IDLE_MS);
                    }
                    if (!trackActive) {
                        // A fresh burst is starting: focus is wanted again. This must precede
                        // requestFocus()/retryFocusIfNeeded() and any GAIN callback.
                        trackWantsFocus = true;
                        // Claim focus the moment the guest actually has audio to play — not at
                        // boot, so an idle guest does not block Android's own music.
                        requestFocus();
                        // Apply the just-granted gain BEFORE play(), so a synchronous grant
                        // is never heard at full volume for one buffer. A denied request
                        // leaves gain at 0 and the frames are written but inaudible.
                        float startGain = focusGain;
                        try { track.setVolume(startGain); } catch (IllegalStateException e) { return; }
                        appliedGain = startGain;
                        lastHead = track.getPlaybackHeadPosition();
                        written = 0;
                        played = 0;
                        realEndFrame = 0;
                        // Prime <= half the track buffer before play() so start never blocks
                        // and AudioFlinger sees data on its first mixer cycle (zero startup underrun).
                        int cw = writeFully(track, pcm, cushion, cushion.length);
                        written += cw / frame;
                        latencyMs = clampSyncMs(halLatencyMs + target * 1000 / rate);
                        track.play();
                        trackActive = true;
                        int w = writeFully(track, pcm, buf, usable);
                        written += w / frame;
                        realEndFrame = written;
                        level = target;
                        latencyMs = clampSyncMs(halLatencyMs + (int) (written * 1000L / rate));
                        s.setSoTimeout(IDLE_MS);
                    } else {
                        int head = track.getPlaybackHeadPosition();
                        int delta = head - lastHead;
                        if (delta > 0) {
                            played += delta;
                            lastHead = head;
                        }
                        long ahead = written - played;
                        if (ahead <= 0) {
                            // Underrun after a host stall: re-prime a short jitter cushion.
                            int cw = writeFully(track, pcm, cushion, cushion.length);
                            written += cw / frame;
                            ahead = cw / frame;
                            level = target;
                        }
                        // Clock drift compensation when AudioTrack allows playback-rate adjustment.
                        // FastMixer tracks run at fixed native rate and reject setPlaybackRate().
                        if (rateAdjustable) {
                            level += (ahead - level) / 50f;
                            float off = Math.max(-1f, Math.min(1f, (level - target) / target));
                            int now = rate + Math.round(off * 10) * rate / 2000;
                            if (now != playing) {
                                if (track.setPlaybackRate(now) == AudioTrack.SUCCESS) {
                                    playing = now;
                                } else {
                                    rateAdjustable = false;
                                    playing = rate;
                                }
                            }
                        }
                        int w = writeFully(track, pcm, buf, usable);
                        written += w / frame;
                        realEndFrame = written;
                        long queuedFrames = Math.max(0L, written - played);
                        int queuedMs = (int) (queuedFrames * 1000L / rate);
                        int measured = measureLatencyMs(track, ts, written, rate, queuedMs);
                        if (measured >= 0) {
                            halLatencyMs = Math.max(0, Math.min(MAX_SYNC_MS, measured - queuedMs));
                            latencyMs = clampSyncMs(measured);
                        } else {
                            latencyMs = clampSyncMs(halLatencyMs + queuedMs);
                        }
                    }
                    if (rem > 0) System.arraycopy(buf, usable, buf, 0, rem);
                    carry = rem;
                }
            } catch (IOException | RuntimeException e) {
                if (running) Log.d(TAG, "audio link reconnect", e);
            } finally {
                latencyMs = 0;
                synchronized (this) {
                    socket = null;
                    active = null;
                }
                if (track != null) track.release();
                // The worker owns focus cleanup across its whole lifetime. stop() closes
                // the socket and interrupts, which lands here even if a request was in
                // flight, so a stopped activity can never keep audio focus. No burst is
                // active now, so a late GAIN for a pending request is released too.
                trackWantsFocus = false;
                abandonFocus();
                if (!running) unregisterRoutingObservers();
            }
            try {
                Thread.sleep(BootWait.retryDelayMs(attempt++, 500));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static int writeFully(AudioTrack track, ByteBuffer pcm, byte[] samples, int length) throws IOException {
        pcm.clear();
        pcm.put(samples, 0, length);
        pcm.flip();
        while (pcm.hasRemaining()) {
            int n = track.write(pcm, pcm.remaining(), AudioTrack.WRITE_BLOCKING);
            if (n <= 0) throw new IOException("AudioTrack write: " + n);
        }
        return length;
    }

    /**
     * Computes how long until the frame at `written` leaves the speaker, using AudioTrack's
     * presentation timestamp. Returns -1 when no valid timestamp is available yet.
     */
    private static int measureLatencyMs(AudioTrack track, AudioTimestamp ts, long written, int rate, int queuedMs) {
        if (!track.getTimestamp(ts)) return -1;
        if (ts.framePosition < 0 || ts.framePosition > written) return -1;
        long nowNs = System.nanoTime();
        long presentNs = ts.nanoTime + (written - ts.framePosition) * 1_000_000_000L / rate;
        long delayMs = (presentNs - nowNs) / 1_000_000L;
        if (delayMs < queuedMs - 20 || delayMs > MAX_SYNC_MS * 2L) return -1;
        return (int) Math.max(0L, delayMs);
    }

    private static int clampSyncMs(int ms) {
        return Math.max(0, Math.min(MAX_SYNC_MS, ms));
    }
}
