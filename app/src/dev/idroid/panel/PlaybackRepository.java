// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArraySet;

/** Process-wide latest metadata. All callbacks are posted on the Android main looper. */
final class PlaybackRepository {
    interface Listener {
        void onPlaybackState(PlaybackState state);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArraySet<Listener> LISTENERS = new CopyOnWriteArraySet<>();
    private static volatile PlaybackState current = PlaybackState.EMPTY;

    private PlaybackRepository() {}

    static PlaybackState get() {
        return current;
    }

    static void add(Context context, Listener listener) {
        LISTENERS.add(listener);
        listener.onPlaybackState(current);
    }

    static void remove(Listener listener) {
        LISTENERS.remove(listener);
    }

    static void publish(PlaybackState state) {
        if (state == null) return;
        current = state;
        MAIN.post(() -> {
            for (Listener l : LISTENERS) l.onPlaybackState(state);
        });
    }
}
