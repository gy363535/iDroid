// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.OutputStream;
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
 * <p>A background action uses a short-lived input-only panel connection. The IDNP record asks
 * ikernel not to deliver display frames to this auxiliary client; the kernel's ordinary panel
 * input reader still accepts the same IDKY records used by the visible Activity.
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

    private MediaCommander() {}

    static void key(Context context, int usage) {
        if (!ALLOWED.contains(usage)) return;
        final Context app = context.getApplicationContext();
        if (!OneTouchAudio.controlsActive(app)) {
            Log.i(TAG, "media key ignored while background controls are disabled");
            return;
        }
        IO.execute(() -> sendBlocking(app, usage));
    }

    private static void sendBlocking(Context app, int usage) {
        // A click is a short down/up pair on the existing panel input protocol.
        try (HostSocket socket = HostSocket.connect(PanelLink.socketPath(app))) {
            OutputStream out = socket.getOutputStream();
            out.write(noPicturesFrame());
            out.write(keyFrame(usage, true));
            out.write(keyFrame(usage, false));
            out.flush();
        } catch (Exception e) {
            Log.i(TAG, "media HID unavailable: " + e.getMessage());
        }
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
}
