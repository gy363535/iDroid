// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Widget and notification transport actions. All work is off the main thread in MediaCommander. */
public final class MediaActionReceiver extends BroadcastReceiver {
    static final String ACTION_MEDIA_KEY = "dev.idroid.panel.action.MEDIA_KEY";
    static final String EXTRA_USAGE = "usage";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_MEDIA_KEY.equals(intent.getAction())) return;
        int usage = intent.getIntExtra(EXTRA_USAGE, 0);
        if (usage != 0) MediaCommander.key(context, usage);
    }
}
