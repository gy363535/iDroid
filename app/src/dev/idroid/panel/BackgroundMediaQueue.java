// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Serializes background media start/stop reconciliation across service start commands and
 * the external settings switch. A settings disable queued after a start request therefore
 * runs after that request's link creation and can never be overtaken by it.
 */
final class BackgroundMediaQueue {
    private static final ExecutorService QUEUE = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "background-media-lifecycle");
        thread.setDaemon(true);
        return thread;
    });

    private BackgroundMediaQueue() { }

    static void execute(Runnable action) {
        QUEUE.execute(action);
    }
}
