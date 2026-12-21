// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Sends Android's ring/silent state to the guest over the panel's ringer control socket.
 *
 * <p>The guest's backboardd owns this protocol and can restart while Android keeps running.
 * The worker consumes protocol input in bounded reads, detects EOF/socket failure, reconnects
 * and re-sends the latest requested state. Broadcast receivers never create a guest channel:
 * only a successful boot starts one, and guest end/device switch stops it.
 */
final class RingerLink {
    private static final String TAG = "iDroidRinger";
    private static final int KEY = 0x594B4449;           // 'IDKY'
    private static final int NO_PICTURES = 0x504E4449;   // 'IDNP'
    private static final int HID_USAGE_PAGE = 0x0B;       // Consumer page
    private static final int RINGER_USAGE = 0x2E;        // Ring/silent switch usage
    private static final long MAX_RETRY_MS = 500;
    private static final int DRAIN_BUFFER_BYTES = 4096;

    private static volatile RingerLink live;  // guarded by RingerLink.class

    private final Object lock = new Object();
    private final File path;
    private final Thread worker;
    private final ParcelFileDescriptor wakeRead;
    private final ParcelFileDescriptor wakeWrite;
    private final InputStream wakeIn;
    private final OutputStream wakeOut;

    private volatile HostSocket socket;
    private boolean wanted;
    private boolean haveWanted;
    private boolean currentRing;
    private boolean hasCurrent;
    private volatile boolean stopped;

    private RingerLink(Context app) {
        path = PanelLink.socketPath(app.getApplicationContext());
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            wakeRead = pipe[0];
            wakeWrite = pipe[1];
            wakeIn = new FileInputStream(wakeRead.getFileDescriptor());
            wakeOut = new FileOutputStream(wakeWrite.getFileDescriptor());
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("cannot create ringer wake pipe", e);
        }
        worker = new Thread(this::run, "ringer-link");
        worker.setDaemon(true);
        worker.start();
    }

    /** Start the single channel for a successfully booted guest and seed its current state. */
    static synchronized RingerLink start(Context app, boolean ring) {
        if (live == null || live.stopped) live = new RingerLink(app);
        live.set(ring);
        return live;
    }

    /** A ring-mode broadcast only updates a channel owned by a live boot. */
    static void updateIfActive(boolean ring) {
        RingerLink current = live;
        if (current != null && !current.stopped) current.set(ring);
    }

    /** The panel connection has re-established: ask the control channel to refresh, too. */
    static void refreshIfActive() {
        RingerLink current = live;
        if (current != null && !current.stopped) current.requestResend();
    }

    /** The guest ended: retire the channel so it cannot retry against a dead guest. */
    static synchronized void stopLive() {
        if (live == null) return;
        RingerLink ended = live;
        live = null;
        ended.stop();
    }

    void set(boolean ring) {
        synchronized (lock) {
            currentRing = ring;
            hasCurrent = true;
            wanted = ring;
            haveWanted = true;
            lock.notifyAll();
            wakeWorker();
        }
    }

    private void requestResend() {
        synchronized (lock) {
            // Always use the newest requested value. A refresh during an in-flight write may
            // queue one duplicate, but must never roll a newer switch state back to an old one.
            if (hasCurrent) {
                wanted = currentRing;
                haveWanted = true;
                lock.notifyAll();
                wakeWorker();
            }
        }
    }

    private void stop() {
        stopped = true;
        synchronized (lock) {
            lock.notifyAll();
        }
        wakeWorker();
        close(socket);
    }

    private void wakeWorker() {
        try {
            wakeOut.write(0);
            wakeOut.flush();
        } catch (IOException ignored) {
            // The worker has retired and closed the pipe.
        }
    }

    private void drainWake() {
        try {
            while (wakeIn.available() > 0 && wakeIn.read(new byte[64]) > 0) {
                // Coalesce repeated wake requests; state itself remains under lock.
            }
        } catch (IOException ignored) {
            // A closed pipe is handled by the main reconnect/retire path.
        }
    }

    private void run() {
        byte[] drain = new byte[DRAIN_BUFFER_BYTES];
        int attempt = 0;
        long retryMs = 0;
        while (!stopped) {
            boolean writeNow = false;
            boolean ring = false;
            synchronized (lock) {
                while (!stopped && socket == null && !haveWanted) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (stopped) break;
                if (haveWanted) {
                    ring = wanted;
                    haveWanted = false;
                    writeNow = true;
                }
            }
            if (stopped) break;

            HostSocket current = socket;
            try {
                if (current == null) {
                    current = HostSocket.connect(path);
                    // The first parameter is host_shown=1: do not subscribe this control-only
                    // connection to GPU-presented frames. Other initial protocol messages are
                    // still consumed by the read below.
                    write(current, frame(NO_PICTURES, 1, 0, 0, 0));
                    socket = current;
                }

                if (writeNow) {
                    // hostlink parses: magic, HID usage page, HID usage, pressed state, reserved.
                    write(current, frame(KEY, HID_USAGE_PAGE, RINGER_USAGE, ring ? 1 : 0, 0));
                    Log.i(TAG, "ringer state sent ring=" + ring);
                }

                // Wait event-driven for guest input or a local state-change wake. After one
                // read we return to the loop, so continuous guest traffic cannot starve a
                // pending ring-state write and an idle link does not wake on a timeout.
                InputStream in = current.getInputStream();
                boolean socketReady =
                        current.awaitInputOrWake(wakeRead.getFileDescriptor());
                if (!socketReady) {
                    drainWake();
                    continue;
                }
                int n = in.read(drain);
                if (n < 0) throw new IOException("ringer control socket reached EOF");
                attempt = 0;
                retryMs = 0;
            } catch (IOException | RuntimeException e) {
                if (stopped) break;
                Log.d(TAG, "ringer link reconnect: " + e.getMessage());
                socket = null;
                close(current);
                synchronized (lock) {
                    // Preserve the newest requested state for reconnect. If set() raced with
                    // the failed write, haveWanted already holds that newer value.
                    if (!haveWanted && hasCurrent) {
                        wanted = currentRing;
                        haveWanted = true;
                    }
                    lock.notifyAll();
                }
                retryMs = BootWait.retryDelayMs(attempt++, MAX_RETRY_MS);
                if (!sleep(retryMs)) break;
            }
        }
        close(socket);
        closeQuietly(wakeIn);
        closeQuietly(wakeOut);
        closeQuietly(wakeRead);
        closeQuietly(wakeWrite);
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }

    private static byte[] frame(int magic, int a, int b, int c, int d) throws IOException {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(20);
        java.io.DataOutputStream out = new java.io.DataOutputStream(bytes);
        out.writeInt(Integer.reverseBytes(magic));
        out.writeInt(Integer.reverseBytes(a));
        out.writeInt(Integer.reverseBytes(b));
        out.writeInt(Integer.reverseBytes(c));
        out.writeInt(Integer.reverseBytes(d));
        out.flush();
        return bytes.toByteArray();
    }

    private static void write(HostSocket socket, byte[] packet) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(packet);
        out.flush();
    }

    private static void close(HostSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private boolean sleep(long ms) {
        try {
            Thread.sleep(ms);
            return !stopped;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
