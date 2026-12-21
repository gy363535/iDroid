// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Pure transport-command decisions for the Android MediaSession and widget paths. */
final class PlaybackCommands {
    enum Transport { NONE, PLAY, PAUSE, PLAY_PAUSE, NEXT, PREVIOUS }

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

    /**
     * A generic play/pause toggle: physical PLAY_PAUSE/headset keys and the system play/pause
     * button generated from session state. Known players get the explicit command matching
     * their state; an unknown source (a third-party app) can only be toggled.
     */
    static Transport toggle(boolean known, boolean playing) {
        if (!known) return Transport.PLAY_PAUSE;
        return playing ? Transport.PAUSE : Transport.PLAY;
    }
}
