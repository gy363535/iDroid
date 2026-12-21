// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.media.AudioManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;

/**
 * Sends Android's ring/silent state to an iOS guest without opening a display connection.
 *
 * <p>The record is multiplexed on {@link BatteryLink}'s small telemetry socket. That link has
 * no framebuffer stream, so a background ringer transition never causes the guest's panel
 * renderer to scan or send a picture. Broadcast receivers only update a channel published by
 * a successful phone/pad boot; guest end and device switch retire it.
 */
final class RingerLink {
    private static final String TAG = "iDroidRinger";
    private static final int KEY = 0x594B4449;           // 'IDKY'
    private static final int HID_USAGE_PAGE = 0x0B;       // Consumer page
    private static final int RINGER_USAGE = 0x2E;        // Ring/silent switch usage

    private static RingerLink live;  // guarded by RingerLink.class

    private final Context app;
    private boolean currentRing;
    private boolean hasCurrent;

    private RingerLink(Context app) {
        this.app = app.getApplicationContext();
    }

    /** Publish the single channel and atomically seed the mode read after publication. */
    static synchronized void start(Context app) {
        if (app == null) return;
        if (live == null) live = new RingerLink(app);
        BatteryLink.start(live.app);

        // Reading after live publication closes the start/broadcast race: a broadcast that
        // arrives first marks its value current, and this stale initial read cannot overwrite it.
        if (!live.hasCurrent) {
            AudioManager audio =
                    (AudioManager) live.app.getSystemService(Context.AUDIO_SERVICE);
            live.currentRing = audio == null
                    || audio.getRingerMode() == AudioManager.RINGER_MODE_NORMAL;
            live.hasCurrent = true;
        }
        live.dispatch(true);
    }

    /** A ring-mode broadcast only updates a channel owned by a live iOS boot. */
    static synchronized void updateIfActive(boolean ring) {
        if (live == null) return;
        live.currentRing = ring;
        live.hasCurrent = true;
        live.dispatch(false);
    }

    /** The shared telemetry link reconnected: force the latest state to the new guest process. */
    static synchronized void refreshIfActive() {
        if (live != null && live.hasCurrent) live.dispatch(true);
    }

    /** The guest ended or changed device: retire the logical channel and its cached record. */
    static synchronized void stopLive() {
        if (live == null) return;
        live = null;
        BatteryLink.forget(KEY);
    }

    private void dispatch(boolean force) {
        if (!hasCurrent) return;
        byte[] packet = frame(currentRing);
        if (force) BatteryLink.postForced(app, packet);
        else BatteryLink.post(app, packet);
        Log.i(TAG, "ringer state queued ring=" + currentRing + " force=" + force);
    }

    private static byte[] frame(boolean ring) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(20);
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(Integer.reverseBytes(KEY));
            out.writeInt(Integer.reverseBytes(HID_USAGE_PAGE));
            out.writeInt(Integer.reverseBytes(RINGER_USAGE));
            out.writeInt(Integer.reverseBytes(ring ? 1 : 0));
            out.writeInt(0);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
