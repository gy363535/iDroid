// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sends media HID keys through the frame-free control socket. Unlike Activity key dispatch,
 * this path remains available after Android Home / lock because the guest HID sink is owned by
 * the long-running kernel process.
 */
final class MediaCommander {
    private static final String TAG = "iDroidMedia";
    private static final int KEY = 0x594b4449; // 'IDKY'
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
        File path = RingerLink.socketPath(app);
        // A click is a short down/up pair. The kernel accepts only whitelisted consumer records.
        try (HostSocket socket = HostSocket.connect(path)) {
            OutputStream out = socket.getOutputStream();
            out.write(frame(usage, true));
            out.write(frame(usage, false));
            out.flush();
        } catch (Exception e) {
            Log.i(TAG, "media HID unavailable: " + e.getMessage());
        }
    }

    private static byte[] frame(int usage, boolean down) {
        ByteBuffer buffer = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(KEY).putInt(CONSUMER_PAGE).putInt(usage).putInt(down ? 1 : 0).putInt(0);
        return buffer.array();
    }
}
