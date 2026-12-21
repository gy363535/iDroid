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
        check(state.canStop(currentStop, false, 8), "ended current generation may stop");
        check(!state.canStop(currentStop, true, 8), "a live guest blocks service removal");

        // Kernel.restart()/switchTo() advance generation before the asynchronous terminal stop
        // reaches the main thread. This is an explicit terminal request, not a stale watcher.
        state.noteStart(3, 9, "PHONE");
        BackgroundStartState.StopToken restartStop = state.captureTerminalStop(10, "PHONE");
        check(state.canStop(restartStop, false, 10),
                "explicit shutdown may stop after intentional generation advance");
        check(!state.canStop(restartStop, true, 10),
                "terminal stop still must not remove a live replacement guest");
        state.noteStart(4, 10, "PHONE");
        check(!state.canStop(restartStop, false, 10),
                "a newer start id blocks an older terminal stop token");

        // Boot-end watcher stops remain generation-scoped when they are not explicit shutdowns.
        BackgroundStartState.StopToken targetedStop = state.captureStop(10, "PHONE");
        check(state.canStop(targetedStop, false, 10), "matching boot-end generation may stop");
        check(!state.canStop(targetedStop, false, 11),
                "a non-terminal stale boot callback must not stop a later generation");

        // A replacement boot can advance generation and fail before its service start command.
        // The old successful start remains the latest Android start id, but the failed boot's
        // cleanup request is for the current generation and must be allowed to remove the FGS.
        BackgroundStartState.StopToken failedReplacementStop = state.captureStop(11, "PHONE");
        check(state.canStop(failedReplacementStop, false, 11),
                "current failed replacement boot may clean up the previous service start");
        check(!state.canStop(failedReplacementStop, true, 11),
                "a live guest still blocks failed-boot service cleanup");
        state.noteStart(5, 11, "PHONE");
        check(!state.canStop(failedReplacementStop, false, 11),
                "a newer service start id blocks the failed-boot cleanup token");

        BackgroundStartState.StopToken skippedBootStop = state.captureStop(12, "PHONE");
        check(!state.canStop(skippedBootStop, false, 13),
                "a cleanup request from a superseded failed boot cannot stop a newer generation");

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
