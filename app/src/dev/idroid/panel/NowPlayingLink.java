// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/** Client for the length-framed guest Now Playing relay ({@code nowplaying.sock}). */
final class NowPlayingLink {
    private static final String TAG = "iDroidNowPlaying";
    private static final AtomicLong GENERATION = new AtomicLong();

    private static NowPlayingLink live;

    private final Context app;
    private final java.io.File path;
    private final long generation;
    private volatile boolean running = true;
    private volatile HostSocket socket;
    private Thread thread;

    private NowPlayingLink(Context context) {
        app = context.getApplicationContext();
        path = socketPath(app);
        generation = GENERATION.incrementAndGet();
    }

    static java.io.File socketPath(Context context) {
        return new java.io.File(Kernel.home(context), "nowplaying.sock");
    }

    static synchronized void start(Context context) {
        if (live != null) return;
        NowPlayingLink link = new NowPlayingLink(context);
        live = link;
        link.thread = new Thread(link::loop, "nowplaying-link");
        link.thread.setDaemon(true);
        link.thread.start();
    }

    static synchronized void stopLive() {
        NowPlayingLink link = live;
        live = null;
        if (link == null) return;
        link.running = false;
        GENERATION.incrementAndGet();
        HostSocket s = link.socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (link.thread != null) link.thread.interrupt();
        PlaybackRepository.publish(PlaybackState.EMPTY);
    }

    private boolean current() {
        return NowPlayingConnectionState.isCurrent(running, live == this,
                GENERATION.get() == generation);
    }

    private static synchronized boolean publishIfCurrent(NowPlayingLink link, PlaybackState state) {
        if (!link.current()) return false;
        PlaybackRepository.publish(state);
        return true;
    }

    private static synchronized boolean clearIfCurrent(NowPlayingLink link, boolean wasConnected) {
        if (!NowPlayingConnectionState.shouldClearOnDisconnect(wasConnected, link.running,
                live == link, GENERATION.get() == link.generation)) {
            return false;
        }
        PlaybackRepository.publish(PlaybackState.EMPTY);
        return true;
    }

    private void loop() {
        long backoff = 500;
        while (running) {
            boolean connectedOnce = false;
            try (HostSocket connected = HostSocket.connect(path)) {
                socket = connected;
                connectedOnce = true;
                backoff = 500;
                DataInputStream in = new DataInputStream(connected.getInputStream());
                while (current()) {
                    byte[] header = readExact(in, NowPlayingFrame.HEADER_BYTES);
                    if (header == null) break;
                    int total = NowPlayingFrame.totalLength(header);
                    if (total < 0) {
                        Log.i(TAG, "bad Now Playing header, reconnecting");
                        break;
                    }
                    byte[] body = readExact(in, total - NowPlayingFrame.HEADER_BYTES);
                    if (body == null) break;
                    NowPlayingFrame frame = NowPlayingFrame.parse(header, body);
                    if (frame == null) {
                        Log.i(TAG, "bad Now Playing frame, reconnecting");
                        break;
                    }
                    android.graphics.Bitmap art = frame.artwork.length == 0 ? null
                            : BitmapFactory.decodeByteArray(frame.artwork, 0, frame.artwork.length);
                    publishIfCurrent(this, new PlaybackState(frame.title, frame.artist,
                            frame.album, art, frame.playing, frame.known));
                }
            } catch (IOException e) {
                if (current()) Log.i(TAG, "unavailable: " + e.getMessage());
            } finally {
                socket = null;
                clearIfCurrent(this, connectedOnce);
            }
            if (!current()) break;
            try {
                Thread.sleep(backoff);
                backoff = Math.min(5000, backoff * 2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static byte[] readExact(DataInputStream in, int count) throws IOException {
        byte[] out = new byte[count];
        int read = 0;
        while (read < count) {
            int n = in.read(out, read, count - read);
            if (n < 0) {
                if (read == 0) return null;
                throw new EOFException("short Now Playing frame");
            }
            read += n;
        }
        return out;
    }
}
