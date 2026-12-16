// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;

/**
 * Paints the now-playing widget card from the album art: extracts a muted "mood" colour from the
 * cover, then draws a large rounded rectangle with a subtle two-tone gradient. This mirrors the
 * way Kugou's iOS widget tints itself to match each track, without any third-party palette lib.
 */
final class WidgetArt {
    private static final int RADIUS_DP = 22;

    /** Extract a lively but soft mood colour from a cover bitmap (falls back to a pleasant default). */
    static int moodColor(Bitmap art) {
        if (art == null) return 0xFF9C5A63;  // default rose, like the reference card
        try {
            Bitmap small = art.getWidth() > 24 || art.getHeight() > 24
                    ? Bitmap.createScaledBitmap(art, 24, 24, false) : art;
            long r = 0, g = 0, b = 0, n = 0;
            for (int y = 4; y < 20; y++) {
                for (int x = 4; x < 20; x++) {
                    int c = small.getPixel(x, y);
                    if (Color.alpha(c) < 128) continue;
                    // Skip near-white and near-black pixels so covers with big flat areas still tint.
                    int cr = Color.red(c), cg = Color.green(c), cb = Color.blue(c);
                    int mx = Math.max(cr, Math.max(cg, cb)), mn = Math.min(cr, Math.min(cg, cb));
                    if (mx > 238 || mn < 16) continue;
                    r += cr; g += cg; b += cb; n++;
                }
            }
            if (small != art) small.recycle();
            if (n == 0) return 0xFF9C5A63;
            float[] hsv = new float[3];
            Color.RGBToHSV((int) (r / n), (int) (g / n), (int) (b / n), hsv);
            // Normalise to a soft, saturated-but-muted card tone.
            hsv[1] = Math.min(0.62f, Math.max(0.34f, hsv[1] * 1.25f));
            hsv[2] = Math.min(0.78f, Math.max(0.52f, hsv[2]));
            return Color.HSVToColor(0xFF000000, hsv);
        } catch (Throwable ignored) {
            return 0xFF9C5A63;
        }
    }

    /** Draw a rounded card with a subtle gradient derived from {@code base}. */
    static Bitmap card(int w, int h, float density, int base) {
        w = Math.max(1, w); h = Math.max(1, h);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        int top = lighten(base, 0.10f);
        int bottom = darken(base, 0.14f);
        p.setShader(new LinearGradient(0, 0, w * 0.35f, h, top, base, Shader.TileMode.CLAMP));
        float radius = RADIUS_DP * density;
        cv.drawRoundRect(new RectF(0, 0, w, h), radius, radius, p);
        // Soft bottom shade for depth / glass feel.
        p.setShader(new LinearGradient(0, h * 0.45f, 0, h, bottom & 0x00FFFFFF, 0x33000000,
                Shader.TileMode.CLAMP));
        cv.drawRoundRect(new RectF(0, 0, w, h), radius, radius, p);
        return out;
    }

    /** Crop a bitmap to a circle (used for the vinyl label). */
    static Bitmap circle(Bitmap src) {
        if (src == null) return null;
        int side = Math.min(src.getWidth(), src.getHeight());
        Bitmap out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new android.graphics.BitmapShader(src, android.graphics.Shader.TileMode.CLAMP,
                android.graphics.Shader.TileMode.CLAMP));
        cv.drawCircle(side / 2f, side / 2f, side / 2f, p);
        Bitmap scaled = Bitmap.createScaledBitmap(out, side, side, false);
        if (scaled != out) out.recycle();
        return scaled;
    }

    private static int lighten(int c, float f) {
        return Color.rgb(lerp(Color.red(c), 255, f), lerp(Color.green(c), 255, f),
                lerp(Color.blue(c), 255, f));
    }
    private static int darken(int c, float f) {
        return Color.rgb(lerp(Color.red(c), 0, f), lerp(Color.green(c), 0, f),
                lerp(Color.blue(c), 0, f));
    }
    private static int lerp(int a, int b, float f) { return Math.round(a + (b - a) * f); }

    private WidgetArt() {}
}
