// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Pure transport-command decisions for the Android MediaSession and widget paths. */
final class PlaybackCommands {
    enum Transport { NONE, PLAY, PAUSE, NEXT, PREVIOUS }

    private PlaybackCommands() { }

    /**
     * An explicit play request is idempotent. A known-playing system player must not receive a
     * toggle; an unknown source still receives Play rather than Play/Pause.
     */
    static Transport play(boolean known, boolean playing) {
        return (!known || !playing) ? Transport.PLAY : Transport.NONE;
    }

    /** Pause is likewise suppressed only when the known player is already paused. */
    static Transport pause(boolean known, boolean playing) {
        return (!known || playing) ? Transport.PAUSE : Transport.NONE;
    }
}
