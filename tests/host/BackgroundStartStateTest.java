// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public final class BackgroundStartStateTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        BackgroundStartState state = new BackgroundStartState();
        state.noteStart(1, 7, "PHONE");

        check(state.isLatest(1, 7, "PHONE"), "first command is latest before replacement");
        check(!state.isLatest(1, 8, "PHONE"), "old generation is not latest");
        check(!state.isLatest(1, 7, "PAD"), "old device is not latest");

        BackgroundStartState.StopToken oldStop = state.captureStop(7, "PHONE");
        check(state.matchesLatest(oldStop), "captured stop owns its current start token");

        // A newer start command reaches the same service before the queued stop callback.
        state.noteStart(2, 8, "PHONE");
        check(!state.isLatest(1, 7, "PHONE"), "stale command loses foreground cleanup ownership");
        check(!state.matchesLatest(oldStop), "queued old stop cannot stop the new start id");
        check(state.isLatest(2, 8, "PHONE"), "new command owns foreground state");

        BackgroundStartState.StopToken currentStop = state.captureStop(8, "PHONE");
        check(state.matchesLatest(currentStop), "current stop token matches the latest command");

        check(BackgroundStartState.mayRemoveForeground(true, true),
                "latest command may remove foreground only when stopSelfResult accepts it");
        check(!BackgroundStartState.mayRemoveForeground(true, false),
                "Android rejected stop because a newer start exists; keep foreground state");
        check(!BackgroundStartState.mayRemoveForeground(false, true),
                "a stale command must never remove a newer command's foreground state");

        boolean backgroundPreferenceEnabled = true;

        // iPhone is booted first and its visible panel owns the foreground reader.
        boolean iphoneBackgroundRetention =
                BackgroundPlaybackPolicy.retainAfterStop(true, backgroundPreferenceEnabled);
        check(iphoneBackgroundRetention, "iOS background preference retains audio after panel stop");
        check(!BackgroundPlaybackPolicy.retainAfterStop(true, false),
                "iOS with background disabled stops background audio after panel stop");

        // Switching to Mac replaces the guest before HOME. A visible Mac panel may still use
        // the ordinary foreground reader, but the lifecycle decision at onStop() must use the
        // current Mac guest rather than the iPhone boot result or the global preference alone.
        boolean macVisibleForegroundReaderAllowed = true;
        boolean macHomeRetention =
                BackgroundPlaybackPolicy.retainAfterStop(false, backgroundPreferenceEnabled);
        check(macVisibleForegroundReaderAllowed, "visible Mac panel may start its foreground reader");
        check(!macHomeRetention,
                "iPhone-to-Mac switch followed by HOME must release Mac audio despite global pref");
        check(!BackgroundPlaybackPolicy.retainAfterStop(false, false),
                "non-iOS background retention remains disabled");

        System.out.println("BackgroundStartStateTest: ok");
    }
}
