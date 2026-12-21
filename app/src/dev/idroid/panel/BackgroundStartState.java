// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Latest start command token for {@link BackgroundService} foreground-state cleanup. */
final class BackgroundStartState {
    private int latestStartId = -1;
    private int latestGeneration = -1;
    private String latestDevice = "";

    private static String normalize(String device) {
        return device == null ? "" : device;
    }

    synchronized void noteStart(int startId, int generation, String device) {
        latestStartId = startId;
        latestGeneration = generation;
        latestDevice = normalize(device);
    }

    synchronized boolean isLatest(int startId, int generation, String device) {
        return latestStartId == startId
                && latestGeneration == generation
                && latestDevice.equals(normalize(device));
    }

    /** Only the newest start command may remove foreground state, and only if it stops itself. */
    static boolean mayRemoveForeground(boolean latestCommand, boolean stopSelfResult) {
        return latestCommand && stopSelfResult;
    }
}
