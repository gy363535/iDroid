// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Latest start/stop command tokens for {@link BackgroundService} foreground-state cleanup. */
final class BackgroundStartState {
    private int latestStartId = -1;
    private int latestGeneration = -1;
    private String latestDevice = "";

    /** Immutable ownership token captured when an ordinary stop is requested. */
    static final class StopToken {
        final int startId;
        final int generation;
        final String device;

        private StopToken(int startId, int generation, String device) {
            this.startId = startId;
            this.generation = generation;
            this.device = device;
        }
    }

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

    synchronized StopToken captureStop(int generation, String device) {
        // A normal stop follows a successful start. If Android has not delivered that start
        // id yet, stopSelfResult(-1) is rejected and the service remains available.
        return new StopToken(latestStartId, generation, normalize(device));
    }

    synchronized boolean matchesLatest(StopToken token) {
        return token != null && isLatest(token.startId, token.generation, token.device);
    }

    /** Only the newest start command may remove foreground state, and only if it stops itself. */
    static boolean mayRemoveForeground(boolean latestCommand, boolean stopSelfResult) {
        return latestCommand && stopSelfResult;
    }
}
