// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;

/**
 * Live play position for the lyric widget.
 *
 * The guest Kugou app rewrites userCurrentPlayList.plist only on discrete events (track change,
 * seek, pause) and stamps currentProgress at that instant. During playback the file is frozen,
 * so reading its progress alone would freeze the lyrics. The file's mtime is the wall clock that
 * the stamped progress belongs to, which gives a stateless, restart-proof clock:
 *
 *     position = snapshotProgress + (now - snapshotWall)
 *
 * Being stateless is the whole point: Android routinely kills and restarts the widget process.
 * An in-memory anchor is lost on restart, so the old code re-anchored from a stale snapshot and
 * made the lyrics jump backwards/forwards ("sometimes fast, sometimes slow"). Deriving the
 * position purely from the file's own timestamp means any process, at any time, computes the
 * same value. Track changes, seeks and pauses rewrite the plist with a fresh stamp and are
 * picked up automatically on the next poll.
 */
final class PlaybackClock {
    static long progress(Context c, KugouNowPlaying.Track t) {
        long now = System.currentTimeMillis();
        long snap = t.progressMs;
        long elapsed = now - t.snapshotWall;

        // If the device clock jumped or the file timestamp is in the future, fall back to the
        // raw snapshot instead of producing a negative or wildly inflated position.
        if (t.snapshotWall <= 0 || elapsed < 0) return clamp(snap, t.durationMs);

        long advanced = snap + elapsed;
        return clamp(advanced, t.durationMs);
    }

    private static long clamp(long v, long durationMs) {
        if (v < 0) v = 0;
        if (durationMs > 0 && v > durationMs) v = durationMs;
        return v;
    }

    private PlaybackClock() {}
}
