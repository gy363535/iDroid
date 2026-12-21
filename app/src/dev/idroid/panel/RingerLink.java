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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns the background ring/silent control channel for an iPhone/iPad guest.
 *
 * <p>The dedicated kernel socket accepts only the ringer HID record and never serves display
 * frames. Broadcasts merely update volatile state and enqueue a write on this link's writer
 * thread, so Android's main thread never performs socket I/O. A blocked read detects EOF and
 * triggers reconnect; an explicit panel reconnect wakes the reconnect backoff immediately.
 */
final class RingerLink {
    private static final String TAG = "iDroidRinger";
    private static final int KEY = 0x594b4449;      // 'IDKY'
    private static final int HID_USAGE_PAGE = 0x0B;
    private static final int RINGER_USAGE = 0x2E;
    private static final Object WRITE_DIRTY = new Object();

    private static RingerLink live;  // guarded by RingerLink.class

    private final Context app;
    private final File socketPath;
    private final Object writeLock = new Object();
    private final Object reconnectLock = new Object();
    private final LinkedBlockingQueue<Object> writeEvents = new LinkedBlockingQueue<>();
    private final AtomicBoolean writeQueued = new AtomicBoolean();

    private volatile boolean running = true;
    private volatile boolean currentRing;
    private volatile boolean hasCurrent;
    private volatile HostSocket socket;
    private volatile OutputStream output;
    private Thread connectorThread;
    private Thread writerThread;
    private boolean reconnectRequested;

    private RingerLink(Context app) {
        this.app = app.getApplicationContext();
        this.socketPath = socketPath(app);
    }

    static File socketPath(Context context) {
        return new File(Kernel.home(context), "ringer.sock");
    }

    /** Publish the single channel and atomically seed the mode before broadcasts can update it. */
    static synchronized void start(Context app) {
        if (app == null) return;
        if (live == null) {
            RingerLink link = new RingerLink(app);
            link.seedCurrentMode();
            live = link;
            link.startThreads();
        } else if (!live.hasCurrent) {
            live.seedCurrentMode();
        }
        live.scheduleWrite();
    }

    /** A ring-mode broadcast only updates state owned by a live iOS boot. */
    static void updateIfActive(boolean ring) {
        RingerLink link;
        synchronized (RingerLink.class) {
            link = live;
            if (link == null) return;
            link.currentRing = ring;
            link.hasCurrent = true;
        }
        link.scheduleWrite();
    }

    /** Panel reconnection asks the control channel to replay its latest state and reconnect now. */
    static void refreshIfActive() {
        RingerLink link;
        synchronized (RingerLink.class) {
            link = live;
            if (link == null || !link.hasCurrent) return;
        }
        link.scheduleWrite();
        link.wakeReconnect();
    }

    /** The guest ended or changed device: retire the logical channel and its socket. */
    static void stopLive() {
        RingerLink link;
        synchronized (RingerLink.class) {
            link = live;
            live = null;
        }
        if (link == null) return;
        link.running = false;
        link.wakeReconnect();
        link.closeSocket();
        if (link.writerThread != null) link.writerThread.interrupt();
        if (link.connectorThread != null) link.connectorThread.interrupt();
    }

    private void startThreads() {
        writerThread = new Thread(this::writeLoop, "ringer-write");
        writerThread.setDaemon(true);
        connectorThread = new Thread(this::connectLoop, "ringer-link");
        connectorThread.setDaemon(true);
        writerThread.start();
        connectorThread.start();
    }

    private void seedCurrentMode() {
        AudioManager audio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        currentRing = audio == null || audio.getRingerMode() == AudioManager.RINGER_MODE_NORMAL;
        hasCurrent = true;
    }

    private void connectLoop() {
        long backoffMs = 250;
        while (running) {
            HostSocket connected = null;
            try {
                connected = HostSocket.connect(socketPath);
                InputStream input = connected.getInputStream();
                synchronized (writeLock) {
                    socket = connected;
                    output = connected.getOutputStream();
                }
                scheduleWrite();
                backoffMs = 250;
                synchronized (reconnectLock) {
                    reconnectRequested = false;
                }
                Log.i(TAG, "ringer control connected ring=" + currentRing);

                // The dedicated server sends no protocol data. Blocking read returns at EOF/error.
                byte[] ignored = new byte[64];
                while (running && input.read(ignored) >= 0) {
                    // No server records are defined on this socket.
                }
            } catch (IOException e) {
                if (running) Log.i(TAG, "ringer control unavailable: " + e.getMessage());
            } finally {
                synchronized (writeLock) {
                    if (socket == connected) {
                        socket = null;
                        output = null;
                    }
                }
                closeQuietly(connected);
            }
            if (!running) break;

            final long delay = backoffMs;
            synchronized (reconnectLock) {
                // Check the request before waiting too: a refresh can arrive in the gap between
                // EOF cleanup and entering this block, and its flag must not be lost by wait().
                if (!reconnectRequested) {
                    try {
                        reconnectLock.wait(delay);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (!running) break;
                final boolean immediate = reconnectRequested || Thread.currentThread().isInterrupted();
                reconnectRequested = false;
                if (immediate) backoffMs = 250;
                else backoffMs = Math.min(5000, backoffMs * 2);
            }
        }
    }

    private void writeLoop() {
        while (running) {
            try {
                writeEvents.take();
            } catch (InterruptedException e) {
                if (!running) break;
                Thread.currentThread().interrupt();
                continue;
            }
            writeQueued.set(false);
            if (!hasCurrent) continue;

            final boolean ring = currentRing;
            final OutputStream out = output;
            if (out == null) continue;
            try {
                synchronized (writeLock) {
                    if (out == output) {
                        out.write(ringerFrame(ring));
                        out.flush();
                    }
                }
                // A broadcast can land while this frame is being written. Its schedule may have
                // been coalesced before the volatile value changed, so recheck after the write.
                if (running && currentRing != ring) scheduleWrite();
            } catch (IOException e) {
                Log.i(TAG, "ringer write failed, closing for reconnect: " + e.getMessage());
                closeSocket();
            }
        }
    }

    private void scheduleWrite() {
        if (!running || !hasCurrent) return;
        if (writeQueued.compareAndSet(false, true)) writeEvents.offer(WRITE_DIRTY);
    }

    private void wakeReconnect() {
        synchronized (reconnectLock) {
            reconnectRequested = true;
            reconnectLock.notifyAll();
        }
    }

    private void closeSocket() {
        HostSocket current = socket;
        output = null;
        socket = null;
        closeQuietly(current);
    }

    private static void closeQuietly(HostSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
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
