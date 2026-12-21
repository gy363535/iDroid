// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public final class NowPlayingConnectionStateTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        check(NowPlayingConnectionState.isCurrent(true, true, true),
                "live matching generation may publish");
        check(!NowPlayingConnectionState.isCurrent(false, true, true),
                "stopped worker must not publish");
        check(!NowPlayingConnectionState.isCurrent(true, false, true),
                "replaced worker must not publish");
        check(!NowPlayingConnectionState.isCurrent(true, true, false),
                "stale generation must not publish");

        check(NowPlayingConnectionState.shouldClearOnDisconnect(true, true, true, true),
                "EOF from the current connected generation clears stale metadata");
        check(!NowPlayingConnectionState.shouldClearOnDisconnect(false, true, true, true),
                "a failed first connect has no old snapshot to clear");
        check(!NowPlayingConnectionState.shouldClearOnDisconnect(true, false, true, true),
                "stopLive owns the terminal empty state after stop");
        check(!NowPlayingConnectionState.shouldClearOnDisconnect(true, true, false, true),
                "a replaced link must not clear a newer connection snapshot");

        System.out.println("NowPlayingConnectionStateTest: ok");
    }
}
