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

        // A newer start command reaches the same service before command 1's background check.
        state.noteStart(2, 8, "PHONE");
        check(!state.isLatest(1, 7, "PHONE"), "stale command loses foreground cleanup ownership");
        check(state.isLatest(2, 8, "PHONE"), "new command owns foreground state");

        check(BackgroundStartState.mayRemoveForeground(true, true),
                "latest command may remove foreground only when stopSelfResult accepts it");
        check(!BackgroundStartState.mayRemoveForeground(true, false),
                "Android rejected stop because a newer start exists; keep foreground state");
        check(!BackgroundStartState.mayRemoveForeground(false, true),
                "a stale command must never remove a newer command's foreground state");

        System.out.println("BackgroundStartStateTest: ok");
    }
}
