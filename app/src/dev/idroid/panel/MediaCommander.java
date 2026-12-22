// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sends consumer-page keys over the existing panel HID socket.
 *
 * <p>While the visible panel is connected its ordered output queue is reused. Background actions
 * use one persistent input-only connection: IDNP asks ikernel not to deliver host-shown pictures,
 * and a drain thread reads any records the server still sends. Reconnecting for every tap would
 * make each key pay the new client's initial scan/conversion cost, so the connection is retained
 * while media controls are active and closed when background playback is retired.
 */
final class MediaCommander {
    private static final String TAG = "iDroidMedia";
    private static final int KEY = 0x594b4449;          // 'IDKY'
    private static final int NO_PICTURES = 0x504e4449;  // 'IDNP'
    private static final int CONSUMER_PAGE = 0x0C;
    private static final Set<Integer> ALLOWED = new HashSet<>(Arrays.asList(
            PanelLink.USAGE_PLAY, PanelLink.USAGE_PAUSE, PanelLink.USAGE_PLAY_PAUSE,
            PanelLink.USAGE_NEXT, PanelLink.USAGE_PREVIOUS));
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "media-hid");
        t.setDaemon(true);
        return t;
    });

    private static volatile WeakReference<PanelLink> foreground = new WeakReference<>(null);
    private static BackgroundConnection background;

    private MediaCommander() {}

    static void attachForeground(PanelLink link) {
        foreground = new WeakReference<>(link);
    }

    static void detachForeground(PanelLink link) {
        PanelLink current = foreground.get();
        if (current == null || current == link) foreground.clear();
    }

    static void deactivate() {
        IO.execute(MediaCommander::closeBackground);
    }

    static void key(Context context, int usage) {
        if (!ALLOWED.contains(usage)) return;
        final Context app = context.getApplicationContext();
        if (!OneTouchAudio.controlsActive(app)) {
            Log.i(TAG, "media key ignored while background controls are disabled");
            return;
        }

        // The visible Activity already owns an ordered panel connection and its writer thread.
        PanelLink visibleLink = foreground.get();
        if (visibleLink != null && visibleLink.mediaTapIfConnected(usage)) return;

        IO.execute(() -> sendBackground(app, usage));
    }

    private static void sendBackground(Context app, int usage) {
        if (!OneTouchAudio.controlsActive(app)) return;
        BackgroundConnection connection = background;
        try {
            if (connection == null || connection.closed) {
                closeBackground();
                connection = new BackgroundConnection(
                        HostSocket.connect(PanelLink.socketPath(app)));
                connection.startDrain();
                background = connection;
            }

            OutputStream out = connection.socket.getOutputStream();
            out.write(noPicturesFrame());
            out.write(keyFrame(usage, true));
            out.write(keyFrame(usage, false));
            out.flush();
        } catch (Exception e) {
            Log.i(TAG, "media HID unavailable: " + e.getMessage());
            // Do not retry after a failed write: a partial down/up pair could double-toggle.
            if (connection != null) connection.close();
            if (background == connection) background = null;
        }
    }

    private static void closeBackground() {
        BackgroundConnection connection = background;
        background = null;
        if (connection != null) connection.close();
    }

    private static byte[] noPicturesFrame() {
        return frame(NO_PICTURES, 1, 0, 0, 0);
    }

    private static byte[] keyFrame(int usage, boolean down) {
        return frame(KEY, CONSUMER_PAGE, usage, down ? 1 : 0, 0);
    }

    private static byte[] frame(int magic, int a, int b, int c, int d) {
        ByteBuffer buffer = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(magic).putInt(a).putInt(b).putInt(c).putInt(d);
        return buffer.array();
    }

    /** Reads and discards server records so a background client never blocks panel output. */
    private static final class BackgroundConnection {
        private final HostSocket socket;
        private volatile boolean closed;

        BackgroundConnection(HostSocket socket) {
            this.socket = socket;
        }

        void startDrain() {
            Thread reader = new Thread(() -> {
                byte[] buffer = new byte[4096];
                try (InputStream in = socket.getInputStream()) {
                    while (!closed && in.read(buffer) >= 0) {
                        // The input-only client does not render frames or handle server state.
                    }
                } catch (Exception ignored) {
                    // The writer reports the actionable disconnect; draining is best-effort.
                } finally {
                    close();
                }
            }, "media-panel-drain");
            reader.setDaemon(true);
            reader.start();
        }

        void close() {
            closed = true;
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }
}
