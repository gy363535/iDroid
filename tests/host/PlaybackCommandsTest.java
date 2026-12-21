// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public final class PlaybackCommandsTest {
    public static void main(String[] args) {
        check(PlaybackCommands.play(true, true) == PlaybackCommands.Transport.NONE,
                "known playing must not send another Play or a toggle");
        check(PlaybackCommands.play(true, false) == PlaybackCommands.Transport.PLAY,
                "known paused must send explicit Play");
        check(PlaybackCommands.play(false, true) == PlaybackCommands.Transport.PLAY,
                "unknown source Play must remain explicit rather than toggle");

        check(PlaybackCommands.pause(true, false) == PlaybackCommands.Transport.NONE,
                "known paused must not send another Pause or a toggle");
        check(PlaybackCommands.pause(true, true) == PlaybackCommands.Transport.PAUSE,
                "known playing must send explicit Pause");
        check(PlaybackCommands.pause(false, false) == PlaybackCommands.Transport.PAUSE,
                "unknown source Pause must remain explicit rather than toggle");

        check(PlaybackCommands.toggle(true, true) == PlaybackCommands.Transport.PAUSE,
                "known playing toggle must send explicit Pause");
        check(PlaybackCommands.toggle(true, false) == PlaybackCommands.Transport.PLAY,
                "known paused toggle must send explicit Play");
        check(PlaybackCommands.toggle(false, true) == PlaybackCommands.Transport.PLAY_PAUSE,
                "unknown source while playing must send generic Play/Pause");
        check(PlaybackCommands.toggle(false, false) == PlaybackCommands.Transport.PLAY_PAUSE,
                "unknown source toggle must send generic Play/Pause");

        check(PlaybackCommands.displayedPlayPauseKey(true, true) == PlaybackCommands.HID_PAUSE,
                "playing widget/notification button must send explicit Pause");
        check(PlaybackCommands.displayedPlayPauseKey(true, false) == PlaybackCommands.HID_PLAY,
                "paused widget/notification button must send explicit Play");
        check(PlaybackCommands.displayedPlayPauseKey(false, true)
                        == PlaybackCommands.HID_PLAY_PAUSE,
                "unknown widget/notification state must send generic Play/Pause");
        check(PlaybackCommands.keyUsage(PlaybackCommands.Transport.NONE) == 0,
                "suppressed transport decision must not send a HID key");

        System.out.println("PlaybackCommandsTest: ok");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
