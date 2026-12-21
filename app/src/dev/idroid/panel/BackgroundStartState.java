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
        final int requestedGeneration;
        final String device;
        final boolean terminal;

        private StopToken(int startId, int generation, int requestedGeneration,
                          String device, boolean terminal) {
            this.startId = startId;
            this.generation = generation;
            this.requestedGeneration = requestedGeneration;
            this.device = device;
            this.terminal = terminal;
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

    synchronized StopToken captureStop(int requestedGeneration, String device) {
        // requestedGeneration is the boot that asked for cleanup. It can be newer than the
        // last successful service start when a replacement boot fails before starting service.
        return captureStop(requestedGeneration, device, false);
    }

    synchronized StopToken captureTerminalStop(int requestedGeneration, String device) {
        // Kernel.restart()/switchTo() intentionally advance Kernel.generation before their
        // asynchronous service stop reaches the serial queue/main thread. Mark these explicit
        // terminal calls so expected generation advance is not mistaken for a stale watcher.
        return captureStop(requestedGeneration, device, true);
    }

    private synchronized StopToken captureStop(int requestedGeneration, String device,
                                               boolean terminal) {
        // A normal stop follows a successful start. If Android has not delivered that start
        // id yet, stopSelfResult(-1) is rejected and the service remains available.
        return new StopToken(latestStartId, latestGeneration, requestedGeneration,
                normalize(device), terminal);
    }

    synchronized boolean matchesLatest(StopToken token) {
        return token != null
                && token.startId == latestStartId
                && token.generation == latestGeneration
                && token.device.equals(latestDevice);
    }

    /**
     * Whether a queued stop may remove foreground state.
     *
     * @param guestAlive current Kernel guest state. Explicit shutdown sets controls detached and
     *                  therefore reports false before its stop callback is processed.
     * @param currentGeneration current Kernel generation. Terminal shutdown may have advanced it.
     */
    synchronized boolean canStop(StopToken token, boolean guestAlive, int currentGeneration) {
        if (!matchesLatest(token) || guestAlive) return false;
        if (token.terminal) return true;
        // A failed replacement boot advances the current generation but never gets a new
        // service start. Its cleanup request is still current and may remove the old service.
        return token.requestedGeneration == currentGeneration
                || token.generation == currentGeneration;
    }

    /** Only the newest start command may remove foreground state, and only if it stops itself. */
    static boolean mayRemoveForeground(boolean latestCommand, boolean stopSelfResult) {
        return latestCommand && stopSelfResult;
    }
}
