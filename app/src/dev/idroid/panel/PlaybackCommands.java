// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Pure transport-command decisions for the Android MediaSession and widget paths. */
final class PlaybackCommands {
    enum Transport { NONE, PLAY, PAUSE, PLAY_PAUSE, NEXT, PREVIOUS }

    // Consumer-page HID usages used by PanelLink's control records. Kept here so host tests
    // can verify the command selected by a visible widget/notification state.
    static final int HID_PLAY = 0xB0;
    static final int HID_PAUSE = 0xB1;
    static final int HID_NEXT = 0xB5;
    static final int HID_PREVIOUS = 0xB6;
    static final int HID_PLAY_PAUSE = 0xCD;

    private PlaybackCommands() { }

    /** HID usage for a transport decision; 0 means no key should be sent. */
    static int keyUsage(Transport transport) {
        if (transport == null) return 0;
        switch (transport) {
            case PLAY: return HID_PLAY;
            case PAUSE: return HID_PAUSE;
            case PLAY_PAUSE: return HID_PLAY_PAUSE;
            case NEXT: return HID_NEXT;
            case PREVIOUS: return HID_PREVIOUS;
            default: return 0;
        }
    }

    /** Command for a visible play/pause button whose icon follows {@code playing}. */
    static int displayedPlayPauseKey(boolean known, boolean playing) {
        return keyUsage(toggle(known, playing));
    }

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
     * Command for a system MediaSession PLAY callback. Android 13 can derive the primary button
     * from PlaybackState even when our metadata source is unknown; in that case an explicit Play
     * is unsafe because the third-party player may already be playing, so use the generic toggle.
     * Physical media keys keep their separate explicit mapping.
     */
    static Transport systemPlay(boolean known, boolean playing) {
        return known ? play(true, playing) : toggle(false, playing);
    }

    /** System PAUSE is an explicit request and must never restart an already-paused player. */
    static Transport systemPause(boolean known, boolean playing) {
        return pause(known, playing);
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
