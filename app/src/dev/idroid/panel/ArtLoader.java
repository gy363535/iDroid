// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * In-memory cache for Kugou cover/avatar images. Downloads run OFF the UI thread (the widget's
 * 1 s tick calls get() on the main thread): a cache hit returns immediately; a miss schedules a
 * one-shot background fetch and returns null, then asks the widget to repaint once decoded.
 */
final class ArtLoader {
    private static final int MAX = 24;
    private static final LinkedHashMap<String, Bitmap> CACHE =
            new LinkedHashMap<String, Bitmap>(MAX, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> e) {
                    return size() > MAX;
                }
            };
    private static final Set<String> INFLIGHT = new HashSet<>();

    /** Non-blocking: returns a cached bitmap, or null and kicks off a background fetch. */
    static Bitmap get(String url, Runnable onLoaded) {
        if (url == null || url.isEmpty()) return null;
        synchronized (CACHE) {
            Bitmap b = CACHE.get(url);
            if (b != null) return b;
        }
        synchronized (INFLIGHT) {
            if (!INFLIGHT.add(url)) return null;  // already downloading
        }
        final String u = url;
        new Thread(() -> {
            Bitmap b = download(u);
            if (b != null) {
                synchronized (CACHE) { CACHE.put(u, b); }
                if (onLoaded != null) onLoaded.run();
            }
            synchronized (INFLIGHT) { INFLIGHT.remove(u); }
        }, "art-" + u.hashCode()).start();
        return null;
    }

    private static Bitmap download(String url) {
        HttpURLConnection con = null;
        try {
            con = (HttpURLConnection) new URL(url).openConnection();
            con.setConnectTimeout(2500);
            con.setReadTimeout(2500);
            con.setInstanceFollowRedirects(true);
            if (con.getResponseCode() != 200) return null;
            InputStream in = con.getInputStream();
            Bitmap raw = BitmapFactory.decodeStream(in);
            in.close();
            if (raw == null) return null;
            int max = 160;
            float scale = Math.min(1f, (float) max / Math.max(raw.getWidth(), raw.getHeight()));
            Bitmap b = scale < 1f ? Bitmap.createScaledBitmap(raw,
                    Math.max(1, (int) (raw.getWidth() * scale)),
                    Math.max(1, (int) (raw.getHeight() * scale)), true) : raw;
            if (b != raw) raw.recycle();
            return b;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (con != null) con.disconnect();
        }
    }

    private ArtLoader() {}
}
