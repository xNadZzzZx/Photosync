package dev.photosync.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** Honor a deliberate progress notification dismissal without stopping a running transfer. */
public final class SyncNotificationReceiver extends BroadcastReceiver {
    static final String ACTION_DISMISS = "dev.photosync.app.DISMISS_SYNC_PROGRESS";

    @Override public void onReceive(Context context, Intent intent) {
        if (!ACTION_DISMISS.equals(intent.getAction())) return;
        String suffix = intent.getBooleanExtra("files", false) ? "_files" : "";
        String run = intent.getStringExtra("run");
        SharedPreferences p = Prefs.get(context);
        if (run != null && !run.isEmpty() && run.equals(p.getString(SyncWorker.PROGRESS_ACTIVE + suffix, "")))
            p.edit().putString(SyncWorker.PROGRESS_DISMISSED + suffix, run).apply();
    }
}
