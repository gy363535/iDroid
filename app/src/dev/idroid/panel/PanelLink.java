// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.os.Process;
import android.os.SystemClock;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The client end of ikernel's panel link (kernel/hostlink.h): frames, the panel's power
 * state and the motion sensors iOS wants come in, touches, button changes and the sensors'
 * samples (MotionSensors) go out. Reconnects for as long as it runs.
 */
final class PanelLink {
    private static final int FRAME = 0x42464449;  // 'IDFB'
    static final int POWER = 0x57504449;  // 'IDPW': also the first thing a server sends
    private static final int TOUCH = 0x43544449;  // 'IDTC'
    private static final int TRACKPAD = 0x50544449;  // 'IDTP'
    private static final int POINTER = 0x54504449;  // 'IDPT'
    private static final int KEY = 0x594B4449;    // 'IDKY'
    private static final int WHEEL = 0x52434449;  // 'IDCR'
    private static final int TIME = 0x4D544449;   // 'IDTM'
    private static final int NO_PICTURES = 0x504E4449;  // 'IDNP'
    private static final int SENSOR_RATE = 0x52534449;  // 'IDSR'
    private static final int SENSOR = 0x4E534449;       // 'IDSN'
    private static final int DEVICE_MOTION = 0x4D444449;  // 'IDDM'
    private static final int CURSOR_OPT_IN = 0x55434449;  // 'IDCU'
    private static final int CURSOR_IMAGE = 0x42434449;   // 'IDCB'
    private static final int CURSOR_POS = 0x50434449;     // 'IDCP'
    private static final int STYLUS_ATTR = 0x41504449;    // 'IDPA'
    private static final int STYLUS = 0x4E504449;         // 'IDPN'

    static final int DOWN = 0, MOVE = 1, UP = 2, CANCEL = 3;
    static final int STYLUS_HOVER_ENTER = 0, STYLUS_HOVER_MOVE = 1, STYLUS_HOVER_EXIT = 2,
            STYLUS_DOWN = 3, STYLUS_MOVE = 4, STYLUS_UP = 5, STYLUS_CANCEL = 6;
    static final int STYLUS_FLAG_IN_RANGE = 1, STYLUS_FLAG_TOUCH = 2,
            STYLUS_FLAG_ERASER = 4, STYLUS_FLAG_BARREL = 8;
    static final int POINTER_ABSOLUTE = 1;
    /** HID usage pages. */
    static final int PAGE_KEYBOARD = 0x07, PAGE_CONSUMER = 0x0C;
    static final int USAGE_RETURN = 0x28;  // Keyboard Return (Enter)
    /** HID consumer page usages of the phone's buttons. */
    static final int USAGE_POWER = VolumeKeys.POWER;
    /** A watch's Digital Crown, pressed (a phone's Home button). */
    static final int USAGE_HOME = 0x40;
    // Media keys of the consumer page (HID Usage Tables, 15).
    static final int USAGE_PLAY = 0xB0, USAGE_PAUSE = 0xB1, USAGE_NEXT = 0xB5, USAGE_PREVIOUS = 0xB6,
            USAGE_PLAY_PAUSE = 0xCD, USAGE_MUTE = 0xE2;

    interface Listener {
        /** A frame: width * height RGBA pixels, valid until return. True if the bitmap path used it. */
        boolean onFrame(int width, int height, ByteBuffer pixels);
        /** Power and maximum refresh rate from the same display notification. */
        void onPower(PanelLink source, boolean on, int hz);
        void onBrightness(PanelLink source, int percent);
        void onConnection(PanelLink source, boolean connected);
        default void onCursorImage(int width, int height, ByteBuffer pixels) {}
        default void onCursorPos(int x, int y, int w, int h, int panelW, int panelH, boolean visible) {}
    }

    private final Listener listener;
    private final android.content.Context context;
    private MotionSensors sensors;
    private volatile int displayQuarterTurns;
    private final Object queueLock = new Object();
    private final PanelOutbox outbox = new PanelOutbox();
    private long macTextUntil;
    private volatile boolean running = true;
    private boolean started;
    private File path;
    private volatile HostSocket socket;
    private boolean firstTouch;
    // The phone has one ring/silent switch. Keep its position process-wide, not per link:
    // Android can change it while the panel is connecting or swiped away, with no live link.
    // Position and version are published as ONE immutable snapshot so a reader can never pair
    // a new version with an old position. The version travels in the KEY packet so the guest
    // can order packets that arrive on different control sockets (g_ringer_seq).
    private static final class RingerState {
        final boolean ring;
        final long seq;
        RingerState(boolean ring, long seq) { this.ring = ring; this.seq = seq; }
    }
    // Start from device uptime in SECONDS, not 1: a cold app start must not send seq=1 that a
    // surviving guest would drop as stale. Seconds keep the 32-bit version positive ~68 years.
    private static volatile RingerState ringerState = new RingerState(
            true, Math.max(1L, android.os.SystemClock.elapsedRealtime() / 1000L));
    private static volatile long ringerDeliveredSeq = 0;
    // Background ring changes arrive in bursts (SILENT -> VIBRATE -> NORMAL). Serialize on one
    // worker and coalesce to the newest position so an older packet can never be applied last.
    private static final ExecutorService RINGER_DELIVERY =
            Executors.newSingleThreadExecutor(r -> new Thread(r, "ringer-delivery"));
    // The one panel link with a live socket. Routing a ring change through its ordered outbox
    // avoids opening a second control connection that would drop the guest's display stream.
    private static volatile java.lang.ref.WeakReference<PanelLink> sConnectedPanel =
            new java.lang.ref.WeakReference<>(null);
    private Thread reader, writer;

    PanelLink(Listener listener, android.content.Context context) {
        this.listener = listener;
        this.context = context;
    }

    /** The socket a system serves the link on, beside the device's root (--panel-socket). */
    static File socketPath(android.content.Context c) {
        return new File(Kernel.home(c), "panel.sock");
    }

    synchronized void start(File path) {
        if (!running || started || path == null) return;
        this.path = path;
        started = true;
        sensors = new MotionSensors(context, this);
        sensors.setDisplayQuarterTurns(displayQuarterTurns);
        reader = new Thread(this::readLoop, "panel-link-in");
        writer = new Thread(this::writeLoop, "panel-link-out");
        reader.start();
        writer.start();
    }

    void refreshDisplayRotation() {
        MotionSensors ms;
        synchronized (this) { ms = sensors; }
        if (ms != null) ms.refreshDisplayRotation();
    }

    /** True once the activity has retired this link, not on a temporary disconnect. */
    boolean stopped() {
        return !running;
    }

    /** Whether this link currently has a socket to the guest. False in the background, where
     *  onStop closed it: input sent then would just be dropped. */
    boolean connected() {
        return running && socket != null;
    }

    void stop() {
        HostSocket s;
        Thread r, w;
        MotionSensors ms;
        synchronized (this) {
            running = false;
            s = socket;
            r = reader;
            w = writer;
            ms = sensors;
        }
        synchronized (queueLock) {
            queueLock.notifyAll();
        }
        if (s != null && w != null && w.isAlive() && w != Thread.currentThread()) {
            try { w.join(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (r != null) r.interrupt();
        if (w != null) w.interrupt();
        synchronized (queueLock) {
            queueLock.notifyAll();
        }
        if (ms != null) ms.quit();
    }

    /**
     * A touch change that happened at `nanos` of the monotonic clock (a MotionEvent's time);
     * 0: now, as the server gets it.
     */
    void touch(long nanos, int finger, int phase, float x, float y, boolean trackpad) {
        // iOS can miss the first orientation during startup. Without a fresh sample,
        // AssistiveTouch can wait for the phone to turn before opening its menu.
        boolean refresh = false;
        if (!trackpad && phase == DOWN) {
            synchronized (queueLock) {
                if (firstTouch) {
                    firstTouch = false;
                    refresh = true;
                }
            }
        }
        if (refresh) sensors.refreshOrientation();
        synchronized (queueLock) {
            if (!running || socket == null) return;
            outbox.enqueueTouch(nanos, trackpad ? TRACKPAD : TOUCH, finger, phase, x, y);
            queueLock.notify();
        }
    }

    /** An Apple Pencil stylus pose and sample (hostlink.h), taken at `nanos` of the monotonic clock. */
    void stylus(long nanos, int phase, int flags, float x, float y,
                float pressure, float tiltRad, float azimuthRad) {
        // Pack STYLUS_ATTR + STYLUS into one input payload so PanelOutbox emits TIME, pose,
        // and report contiguously in wire order without splitting across batches or threads.
        ByteBuffer b = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(STYLUS_ATTR).putFloat(pressure).putFloat(tiltRad).putFloat(azimuthRad).putInt(flags)
                .putInt(STYLUS).putInt(phase).putInt(flags).putFloat(x).putFloat(y);
        sendInput(true, nanos, b);
    }

    /** Syncs iOS's device orientation sensor with Android's display rotation (0..3). */
    void setDisplayQuarterTurns(int quarterTurns) {
        displayQuarterTurns = quarterTurns & 3;
        MotionSensors ms;
        synchronized (this) { ms = sensors; }
        if (ms != null) ms.setDisplayQuarterTurns(displayQuarterTurns);
    }

    /** Re-emits the current display orientation once iOS's Home Screen is up. */
    void resyncOrientation() {
        MotionSensors ms;
        synchronized (this) { ms = sensors; }
        if (ms != null) ms.resyncOrientation();
    }
    /** Pointer movement (relative pixels, or normalized 0..1 with POINTER_ABSOLUTE) and button mask. */
    void pointer(long nanos, int buttons, int flags, float x, float y) {
        sendInput(true, nanos, packet(POINTER).putInt(buttons).putInt(flags).putFloat(x).putFloat(y));
    }

    /** A motion sensor's sample (MotionSensors), taken at `nanos` of the monotonic clock. */
    void sensor(long nanos, int sensor, float x, float y, float z) {
        // Drop frequent samples when the writer falls behind touches. Keep orientation
        // events since the next one may not arrive until the phone turns.
        ByteBuffer b = packet(SENSOR).putInt(sensor).putFloat(x).putFloat(y).putFloat(z);
        if (sensor == MotionSensors.ORIENTATION) sendInput(true, nanos, b);
        else sendSensor(nanos, b);
    }

    /** Device motion: attitude x, y, z, w, rotation rate, user acceleration (hostlink.h). */
    void deviceMotion(long nanos, float[] m) {
        ByteBuffer b = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).putInt(DEVICE_MOTION);
        for (float v : m) b.putFloat(v);
        sendSensor(nanos, b.putInt(0));
    }

    void key(int usage, boolean down) {
        hidKey(PAGE_CONSUMER, usage, down);
    }

    /** Sends a HID key press/release on any usage page (0x07 keyboard, 0x0C consumer). */
    void hidKey(int page, int usage, boolean down) {
        send(packet(KEY).putInt(page).putInt(usage).putInt(down ? 1 : 0).putInt(0));
    }

    // One outbox entry: a reconnect or batch boundary must not split the two key records.
    void keyPair(int page, int first, boolean firstDown, int second, boolean secondDown) {
        ByteBuffer pair = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
        pair.putInt(KEY).putInt(page).putInt(first).putInt(firstDown ? 1 : 0).putInt(0);
        pair.putInt(KEY).putInt(page).putInt(second).putInt(secondDown ? 1 : 0).putInt(0);
        send(pair);
    }

    void tapReturn() {
        keyPair(PAGE_KEYBOARD, USAGE_RETURN, true, USAGE_RETURN, false);
    }

    /** A complete IME commit or nothing. Never split the chord for a code point. */
    boolean macText(String text) {
        // CRLF is one line break. Check the queue limit after normalizing it.
        if (text.length() > 512 || !MacKeyMap.canTypeText(text)) return false;
        text = text.replace("\r\n", "\n");
        synchronized (queueLock) {
            if (!running || socket == null) return false;
            if (text.length() > 256 - outbox.textPending()) return false;
            for (int i = 0; i < text.length(); i++) {
                int[] keys = MacKeyMap.textKeys(text.charAt(i));
                ByteBuffer packet = ByteBuffer.allocate(keys.length * 20).order(ByteOrder.LITTLE_ENDIAN);
                for (int k : keys)
                    packet.putInt(KEY).putInt(PAGE_KEYBOARD).putInt(Math.abs(k)).putInt(k > 0 ? 1 : 0).putInt(0);
                outbox.enqueueText(packet.array(), keys[0] == MacKeyMap.HID_LALT);
            }
            queueLock.notify();
            return true;
        }
    }

    boolean macTextBusy() {
        synchronized (queueLock) {
            return outbox.textPending() != 0 || SystemClock.uptimeMillis() < macTextUntil;
        }
    }

    void cancelMacText() {
        synchronized (queueLock) { outbox.cancelText(); }
    }

    /**
     * Records the phone's ring/silent position for the whole process, even with no panel
     * link connected. Every new server is told the remembered value in its connect handshake,
     * so a change made during setup or while swiped away cannot be replayed as a stale default.
     */
    static void rememberRinger(boolean ring) {
        // Publish position+version atomically; advance the version only for a real change.
        // Monotonic across app restarts: elapsedRealtime keeps advancing, so a surviving guest
        // never drops every update from a fresh process that restarted at seq=1.
        synchronized (PanelLink.class) {
            RingerState s = ringerState;
            if (s.ring != ring) {
                long seq = Math.max(android.os.SystemClock.elapsedRealtime() / 1000L, s.seq + 1);
                ringerState = new RingerState(ring, seq);
            }
        }
    }

    /** Records the position and sends it on this live link (a no-op without a socket). */
    void ringer(boolean ring) {
        boolean changed;
        synchronized (PanelLink.class) { changed = ringerState.ring != ring; }
        rememberRinger(ring);
        if (changed && connected()) sendRinger();
    }

    /**
     * Android's ring/silent change, delivered for the whole guest session. The position is
     * remembered even while the panel is down; a short control-only connection carries it
     * to a guest still running in the background, without opening a display stream.
     */
    static void ringerChanged(android.content.Context app, boolean ring) {
        rememberRinger(ring);
        // Coalesce: one task per change, but each reads the LATEST cached position when it runs.
        // A burst collapses to the final value, and one worker guarantees guest-side order.
        RINGER_DELIVERY.execute(() -> {
            final RingerState s = ringerState;
            if (s.seq <= ringerDeliveredSeq) {
                android.util.Log.i("iDroidRinger", "version " + s.seq
                        + " already delivered (latest=" + ringerDeliveredSeq + "), skipping");
                return;  // a newer position already hit the guest
            }
            PanelLink live = connectedInstance();
            if (live != null) {
                // Queue on this link's ordered outbox (no competing socket). The WRITER advances
                // ringerDeliveredSeq only after the bytes are actually on the wire.
                if (live.ringerOnOutbox(s)) {
                    android.util.Log.i("iDroidRinger", "version " + s.seq + " ring=" + s.ring
                            + " queued on live panel outbox (awaiting socket write)");
                } else {
                    android.util.Log.w("iDroidRinger", "version " + s.seq + " not queued; will retry");
                }
            } else if (sendRingerToGuest(app, s)) {
                ringerDeliveredSeq = Math.max(ringerDeliveredSeq, s.seq);
            } else {
                android.util.Log.w("iDroidRinger", "version " + s.seq + " not delivered; will retry");
            }
        });
    }

    /** The panel link with a live socket, if any, to avoid a competing control connection. */
    private static PanelLink connectedInstance() {
        PanelLink p = sConnectedPanel.get();
        return p != null && p.connected() ? p : null;
    }

    /** Queues a ring position on this link's ordered outbox. Returns true only if queued on a
     *  live socket — NOT that it was written; the writer marks delivery after the write. */
    private boolean ringerOnOutbox(RingerState s) {
        synchronized (queueLock) {
            if (!running || socket == null) return false;
            // w[3] carries the version so the guest can discard an older packet arriving late.
            // Tag the event with the same seq so the writer advances delivered after the write.
            outbox.enqueueInput(false, 0, packet(KEY).putInt(0x0B).putInt(0x2E)
                    .putInt(s.ring ? 1 : 0).putInt((int) s.seq).array(), s.seq);
            queueLock.notify();
            return true;
        }
    }

    private void sendRinger() {  // the telephony page's Ringer key, down at ring
        RingerState s = ringerState;
        send(packet(KEY).putInt(0x0B).putInt(0x2E).putInt(s.ring ? 1 : 0).putInt((int) s.seq));
    }

    /**
     * Carries the ring/silent switch to a guest running in the background, where onStop has
     * closed this panel link. A short-lived, control-only connection sends the ringer key and
     * asks for no display frames; the guest holds it as global state so the change sticks.
     */
    static boolean sendRingerToGuest(android.content.Context c, RingerState state) {
        File path = socketPath(c);
        if (!path.exists()) return false;
        try (HostSocket s = HostSocket.connect(path)) {
            OutputStream out = s.getOutputStream();
            out.write(packet(NO_PICTURES).putInt(1).putInt(0).putInt(0).putInt(0).array());
            out.write(packet(KEY).putInt(0x0B).putInt(0x2E)
                    .putInt(state.ring ? 1 : 0).putInt((int) state.seq).array());
            out.flush();
            android.util.Log.i("iDroidRinger", "control frame delivered: ring=" + state.ring
                    + " seq=" + state.seq + " (NO_PICTURES + Ringer key, no display stream)");
            return true;
        } catch (IOException ignored) {
            android.util.Log.w("iDroidRinger", "control connect failed: " + ignored);
            return false;
        }
    }

    /** A wheel's turn (a watch's Digital Crown), in a scroll event's units. */
    void wheel(float turn) {
        wheel(turn, 0f);
    }

    void wheel(float dy, float dx) {
        send(packet(WHEEL).putFloat(dy).putFloat(dx).putInt(0).putInt(0));
    }

    private static ByteBuffer packet(int magic) {
        return ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).putInt(magic);
    }

    private void send(ByteBuffer packet) {
        sendInput(false, 0, packet);
    }

    private void sendInput(boolean hasTime, long nanos, ByteBuffer packet) {
        synchronized (queueLock) {
            if (!running || socket == null) return;
            outbox.enqueueInput(hasTime, nanos, packet.array());
            queueLock.notify();
        }
    }

    private void sendSensor(long nanos, ByteBuffer packet) {
        synchronized (queueLock) {
            if (!running || socket == null) return;
            if (outbox.enqueueSensor(nanos, packet.array())) {
                queueLock.notify();
            }
        }
    }

    // Keep the staging buffer across software frames. On GPU handoff it can go:
    // any late packets (including the first on reconnect) reuse it only until GC.
    private volatile ByteBuffer frameBuffer;
    private WeakReference<ByteBuffer> spare = new WeakReference<>(null);

    void releaseFrameBuffer() {
        frameBuffer = null;
    }

    private void readFrame(DataInputStream in, int width, int height) throws IOException {
        int size = width * height * 4;
        ByteBuffer pixels = frameBuffer;
        if (pixels == null) pixels = spare.get();
        if (pixels == null || pixels.capacity() != size) {
            pixels = ByteBuffer.allocate(size);
            spare = new WeakReference<>(pixels);
        }
        // Only the reader touches the bytes. Publish before the callback so a
        // concurrent handoff can drop the cache without interrupting this read.
        frameBuffer = pixels;
        in.readFully(pixels.array(), 0, size);
        if (!running) return;
        pixels.rewind();
        if (!listener.onFrame(width, height, pixels)) releaseFrameBuffer();
    }

    private void readLoop() {
        ByteBuffer cursorPixels = null;
        byte[] header = new byte[16];
        int attempt = 0;
        while (running) {
            boolean notified = false;
            try (HostSocket s = HostSocket.connect(path)) {
                attempt = 0;
                synchronized (this) {  // a new server has no time for the touches yet
                    if (!running) break;
                    synchronized (queueLock) {
                        outbox.reset();
                        firstTouch = true;
                        socket = s;
                    }
                }
                // The pictures the GPU's host shows come as its buffers (DisplayLink), not here.
                if (DisplayLink.LOADED) send(packet(NO_PICTURES).putInt(1).putInt(0).putInt(0).putInt(0));
                send(packet(CURSOR_OPT_IN).putInt(1).putInt(0).putInt(0).putInt(0));
                sendRinger();
                sensors.seedHostOrientation();
                // This link owns the live guest socket: route background ring changes through
                // its ordered outbox rather than opening a competing control connection.
                sConnectedPanel = new java.lang.ref.WeakReference<>(this);
                listener.onConnection(this, true);
                notified = true;
                DataInputStream in = new DataInputStream(s.getInputStream());
                int power = -1, rate = -1, percent = -1;
                while (running) {
                    in.readFully(header);
                    // stop() can retire this reader during a read. Don't allocate a
                    // picture for a retired link, or dispatch pixels it just finished.
                    if (!running) return;
                    ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                    int magic = h.getInt(), a = h.getInt(), b = h.getInt(), c = h.getInt();
                    if (magic == POWER) {
                        if (a != power || b != rate) {
                            power = a;
                            rate = b;
                            listener.onPower(this, a != 0, b);
                        }
                        int level = c > 0 && c <= 65537 ? ((c - 1) * 100 + 32768) / 65536 : -1;
                        if (level != percent) {
                            percent = level;
                            listener.onBrightness(this, level);
                        }
                    } else if (magic == SENSOR_RATE) {
                        sensors.rate(a, b);
                    } else if (magic == FRAME && a > 0 && b > 0 && a <= 8192 && b <= 8192) {
                        readFrame(in, a, b);
                    } else if (magic == CURSOR_IMAGE && a > 0 && b > 0 && a <= 1024 && b <= 1024) {
                        int size = a * b * 4;
                        if (cursorPixels == null || cursorPixels.capacity() != size) {
                            cursorPixels = ByteBuffer.allocate(size);
                        }
                        in.readFully(cursorPixels.array(), 0, size);
                        if (!running) return;
                        cursorPixels.rewind();
                        listener.onCursorImage(a, b, cursorPixels);
                    } else if (magic == CURSOR_POS) {
                        int x = (short) (a & 0xFFFF);
                        int y = (short) ((a >>> 16) & 0xFFFF);
                        int w = b & 0xFFFF;
                        int hPx = (b >>> 16) & 0xFFFF;
                        int panelW = c & 0xFFFF;
                        int panelH = (c >>> 16) & 0x7FFF;
                        boolean visible = (c & 0x80000000) != 0;
                        listener.onCursorPos(x, y, w, hPx, panelW, panelH, visible);
                    } else {
                        throw new IOException("unexpected message " + Integer.toHexString(magic));
                    }
                }
            } catch (IOException e) {
                // Not running yet, or gone: try again.
            } finally {
                releaseFrameBuffer();
                sensors.off();
                synchronized (this) {
                    synchronized (queueLock) {
                        socket = null;
                        outbox.reset();
                    }
                }
                if (sConnectedPanel.get() == this)
                    sConnectedPanel = new java.lang.ref.WeakReference<>(null);
                if (notified) listener.onConnection(this, false);
            }
            try {
                Thread.sleep(BootWait.retryDelayMs(attempt++, 500));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void writeLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        } catch (SecurityException | IllegalArgumentException ignored) {
        }
        byte[] batch = new byte[1024];
        long[] maxRingerSeq = new long[1];
        long lastInput = 0;
        PanelOutbox.Text previous = PanelOutbox.Text.NONE;
        while (true) {
            int len;
            maxRingerSeq[0] = 0;
            boolean input;
            PanelOutbox.Text text;
            HostSocket s;
            synchronized (queueLock) {
                while (running && (socket == null || outbox.isEmpty())) {
                    try {
                        queueLock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                s = socket;
                if (s == null || outbox.isEmpty()) {
                    if (!running) return;
                    continue;
                }
                // Wait before dequeue so focus loss can still cancel the text.
                input = outbox.hasInput();
                text = outbox.nextText();
                int gap = text.delayFrom(previous);
                if (input && gap != 0) {
                    long delay = lastInput + gap - SystemClock.uptimeMillis();
                    if (delay > 0) {
                        try { queueLock.wait(delay); }
                        catch (InterruptedException e) { return; }
                        continue;
                    }
                }
                len = outbox.drainBatch(batch, maxRingerSeq);
                // Don't switch the layout back while the final chord is in flight.
                if (text != PanelOutbox.Text.NONE) macTextUntil = Long.MAX_VALUE;
            }
            if (len == 0) continue;
            try {
                OutputStream out = s.getOutputStream();
                out.write(batch, 0, len);
                out.flush();
                // Only now, after the bytes reached the socket, mark the ringer version
                // delivered. A write failure leaves it pending for the next connect handshake.
                if (maxRingerSeq[0] > ringerDeliveredSeq) {
                    ringerDeliveredSeq = maxRingerSeq[0];
                    android.util.Log.i("iDroidRinger", "version " + ringerDeliveredSeq
                            + " written to panel socket (seq confirmed after write)");
                }
                if (input) {
                    previous = text;
                    lastInput = SystemClock.uptimeMillis();
                }
            } catch (IOException e) {
                if (!running) return;
                // The reader notices the broken connection and reconnects.
            } finally {
                if (text != PanelOutbox.Text.NONE) {
                    synchronized (queueLock) { macTextUntil = SystemClock.uptimeMillis() + 240; }
                }
            }
        }
    }
}
