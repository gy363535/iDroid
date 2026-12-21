// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;

/**
 * Client for the guest Now Playing relay ({@code nowplaying.sock}).
 *
 * <p>The wire record is length-framed little-endian bytes:
 * magic 'IDNM', total u32, flags u32, title/artist/album/art lengths u32, then the UTF-8
 * strings and encoded artwork. The guest source is the public system music-player API only.
 */
final class NowPlayingLink {
    private static final String TAG = "iDroidNowPlaying";

    private static NowPlayingLink live;

    private final Context app;
    private final File path;
    private volatile boolean running = true;
    private Thread thread;

    private NowPlayingLink(Context context) {
        app = context.getApplicationContext();
        path = socketPath(app);
    }

    static File socketPath(Context context) {
        return new File(Kernel.home(context), "nowplaying.sock");
    }

    static synchronized void start(Context context) {
        if (live != null) return;
        live = new NowPlayingLink(context);
        live.thread = new Thread(live::loop, "nowplaying-link");
        live.thread.setDaemon(true);
        live.thread.start();
    }

    static synchronized void stopLive() {
        if (live == null) return;
        NowPlayingLink link = live;
        live = null;
        link.running = false;
        if (link.thread != null) link.thread.interrupt();
    }

    private void loop() {
        long backoff = 500;
        while (running) {
            try (HostSocket socket = HostSocket.connect(path)) {
                backoff = 500;
                DataInputStream in = new DataInputStream(socket.getInputStream());
                while (running) {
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
                    PlaybackRepository.publish(new PlaybackState(frame.title, frame.artist,
                            frame.album, art, frame.playing, frame.known));
                }
            } catch (IOException e) {
                if (running) Log.i(TAG, "unavailable: " + e.getMessage());
            }
            if (!running) break;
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
