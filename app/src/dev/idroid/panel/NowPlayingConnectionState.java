// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Pure generation checks for the Now Playing socket lifecycle. */
final class NowPlayingConnectionState {
    private NowPlayingConnectionState() { }

    /** A worker may publish only while it is the live, unstopped generation. */
    static boolean isCurrent(boolean running, boolean liveLink, boolean currentGeneration) {
        return running && liveLink && currentGeneration;
    }

    /** A failed/ended connection clears its snapshot only if it was connected and is still current. */
    static boolean shouldClearOnDisconnect(boolean wasConnected, boolean running,
                                           boolean liveLink, boolean currentGeneration) {
        return wasConnected && isCurrent(running, liveLink, currentGeneration);
    }
}
