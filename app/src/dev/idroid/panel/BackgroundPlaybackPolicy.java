// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Pure policy for retaining guest audio after the Android panel leaves the foreground. */
final class BackgroundPlaybackPolicy {
    private BackgroundPlaybackPolicy() { }

    static boolean retainAfterStop(boolean iosGuest, boolean backgroundPreferenceEnabled) {
        // Background media channels are an iPhone/iPad feature. A visible Mac panel still uses
        // the ordinary foreground reader, but HOME must not retain it merely because the
        // global iOS preference was enabled before switching guests.
        return iosGuest && backgroundPreferenceEnabled;
    }
}
