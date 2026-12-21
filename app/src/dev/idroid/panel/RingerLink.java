// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.media.AudioManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Owns the background ring/silent control channel for an iPhone/iPad guest.
 *
 * <p>The connection uses the panel Unix socket in explicit control-only mode. The guest's
 * panel server classifies the first record and never scans or sends a framebuffer to this
 * client; input records still reach the HID owner. A blocked read detects EOF and triggers a
 * reconnect, so there is no periodic timeout wakeup.
 */
final class RingerLink {
    private static final String TAG = "iDroidRinger";
    private static final int CONTROL = 0x4c434449;  // 'IDCL'
    private static final int KEY = 0x594b4449;      // 'IDKY'
    private static final int HID_USAGE_PAGE = 0x0B;
    private static final int RINGER_USAGE = 0x2E;

    private static RingerLink live;  // guarded by RingerLink.class

    private final Context app;
    private final File socketPath;
    private final Object writeLock = new Object();
    private volatile boolean running = true;
    private volatile boolean currentRing;
    private volatile boolean hasCurrent;
    private Thread worker;
    private HostSocket socket;
    private OutputStream output;

    private RingerLink(Context app) {
        this.app = app.getApplicationContext();
        this.socketPath = PanelLink.socketPath(this.app);
    }

    /** Publish the single channel and atomically seed the mode read after publication. */
    static synchronized void start(Context app) {
        if (app == null) return;
        if (live == null) {
            live = new RingerLink(app);
            live.worker = new Thread(live::run, "ringer-link");
            live.worker.setDaemon(true);
            live.worker.start();
        }

        // Reading after live publication closes the start/broadcast race: a broadcast that
        // arrives first marks its value current, and this stale initial read cannot overwrite it.
        if (!live.hasCurrent) {
            AudioManager audio =
                    (AudioManager) live.app.getSystemService(Context.AUDIO_SERVICE);
            live.currentRing = audio == null
                    || audio.getRingerMode() == AudioManager.RINGER_MODE_NORMAL;
            live.hasCurrent = true;
        }
        live.sendLatest();
    }

    /** A ring-mode broadcast only updates a channel owned by a live iOS boot. */
    static synchronized void updateIfActive(boolean ring) {
        if (live == null) return;
        live.currentRing = ring;
        live.hasCurrent = true;
        live.sendLatest();
    }

    /** Panel reconnection asks the control socket to replay its latest state if connected. */
    static synchronized void refreshIfActive() {
        if (live != null && live.hasCurrent) live.sendLatest();
    }

    /** The guest ended or changed device: retire the logical channel and its socket. */
    static synchronized void stopLive() {
        RingerLink link = live;
        live = null;
        if (link == null) return;
        link.running = false;
        HostSocket s = link.socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (link.worker != null) link.worker.interrupt();
    }

    private void run() {
        long backoffMs = 250;
        while (running) {
            HostSocket s = null;
            try {
                s = HostSocket.connect(socketPath);
                socket = s;
                output = s.getOutputStream();
                synchronized (writeLock) {
                    writeFrameLocked(controlFrame());
                    if (hasCurrent) writeFrameLocked(ringerFrame(currentRing));
                }
                backoffMs = 250;
                Log.i(TAG, "ringer control connected ring=" + currentRing);

                // Control mode sends no server data; blocked read returns only at EOF/error/stop.
                InputStream input = s.getInputStream();
                byte[] discard = new byte[64];
                while (running && input.read(discard) >= 0) {
                    // No display protocol is expected. Ignore any future non-frame control ACK.
                }
            } catch (IOException e) {
                if (running) Log.i(TAG, "ringer control unavailable: " + e.getMessage());
            } finally {
                output = null;
                socket = null;
                if (s != null) {
                    try { s.close(); } catch (IOException ignored) { }
                }
            }
            if (!running) break;
            try {
                Thread.sleep(backoffMs);
                backoffMs = Math.min(5000, backoffMs * 2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private void sendLatest() {
        if (!hasCurrent || output == null) return;
        try {
            synchronized (writeLock) {
                writeFrameLocked(ringerFrame(currentRing));
            }
        } catch (IOException e) {
            Log.i(TAG, "ringer write failed, closing for reconnect: " + e.getMessage());
            HostSocket s = socket;
            if (s != null) {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
    }

    private void writeFrameLocked(byte[] frame) throws IOException {
        OutputStream out = output;
        if (out == null) throw new IOException("not connected");
        out.write(frame);
        out.flush();
    }

    private static byte[] controlFrame() {
        return frame(CONTROL, 1, 0, 0, 0);
    }

    private static byte[] ringerFrame(boolean ring) {
        return frame(KEY, HID_USAGE_PAGE, RINGER_USAGE, ring ? 1 : 0, 0);
    }

    private static byte[] frame(int magic, int a, int b, int c, int d) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(20);
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(Integer.reverseBytes(magic));
            out.writeInt(Integer.reverseBytes(a));
            out.writeInt(Integer.reverseBytes(b));
            out.writeInt(Integer.reverseBytes(c));
            out.writeInt(Integer.reverseBytes(d));
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
