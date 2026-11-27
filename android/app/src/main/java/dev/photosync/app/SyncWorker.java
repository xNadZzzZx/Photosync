package dev.photosync.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.MediaScannerConnection;
import android.os.Build;
import android.os.Environment;

import androidx.annotation.NonNull;
import androidx.work.*;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import dev.photosync.app.core.LocalFolder;
import dev.photosync.app.core.Sync;

/** Runs one sync. WorkManager starts it every 15 minutes, after reboots too. */
public class SyncWorker extends Worker {
    static final String PERIODIC = "photosync-periodic", NOW = "photosync-now", KEY_DRY = "dry_run";
    static final String CHANNEL = "sync";
    private static final ReentrantLock LOCK = new ReentrantLock();

    public SyncWorker(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }

    // ------------------------------------------------------------------ settings
    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("photosync", Context.MODE_PRIVATE); }

    static String localFolder(Context c) {
        return prefs(c).getString("local", new File(Environment.getExternalStorageDirectory(), "DCIM/Camera").getPath());
    }

    static String driveFolder(Context c) { return prefs(c).getString("drive", "PhotoSync/Camera"); }

    static void schedule(Context c) {
        boolean wifi = prefs(c).getBoolean("wifi_only", true);
        Constraints cons = new Constraints.Builder()
                .setRequiredNetworkType(wifi ? NetworkType.UNMETERED : NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true).build();
        PeriodicWorkRequest r = new PeriodicWorkRequest.Builder(SyncWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(cons).build();
        WorkManager.getInstance(c).enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, r);
        prefs(c).edit().putBoolean("enabled", true).apply();
    }

    static void stop(Context c) {
        WorkManager.getInstance(c).cancelUniqueWork(PERIODIC);
        prefs(c).edit().putBoolean("enabled", false).apply();
    }

    static void runNow(Context c, boolean dryRun) {
        OneTimeWorkRequest r = new OneTimeWorkRequest.Builder(SyncWorker.class)
                .setInputData(new Data.Builder().putBoolean(KEY_DRY, dryRun).build())
                .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build();
        WorkManager.getInstance(c).enqueueUniqueWork(NOW, ExistingWorkPolicy.KEEP, r);
    }

    static void log(Context c, String line) {
        SharedPreferences p = prefs(c);
        String stamp = new SimpleDateFormat("dd.MM HH:mm", Locale.ROOT).format(new Date());
        List<String> lines = new ArrayList<>(Arrays.asList(p.getString("log", "").split("\n")));
        lines.add(stamp + "  " + line);
        while (lines.size() > 80) lines.remove(0);
        p.edit().putString("log", String.join("\n", lines).trim()).apply();
    }

    static void status(Context c, String s) { prefs(c).edit().putString("status", s).apply(); }

    // ------------------------------------------------------------------ work
    @NonNull @Override public Result doWork() {
        Context c = getApplicationContext();
        if (!LOCK.tryLock()) return Result.success();   // a sync is already running
        SqliteState state = null;
        try {
            if (!Environment.isExternalStorageManager()) {
                status(c, "Needs \"All files access\" - open PhotoSync, step 1");
                return Result.success();
            }
            boolean dry = getInputData().getBoolean(KEY_DRY, false);
            try { setForegroundAsync(foregroundInfo(c)).get(); } catch (Exception ignored) { /* runs anyway */ }
            status(c, "Syncing...");

            File root = new File(localFolder(c));
            File trash = new File(Environment.getExternalStorageDirectory(), "PhotoSync-Trash");
            if (trash.mkdirs()) new File(trash, ".nomedia").createNewFile();
            state = new SqliteState(c);
            LocalFolder local = new LocalFolder(root, trash, state, files -> scanMedia(c, files));
            DriveClient drive = new DriveClient(Auth.background(c), driveFolder(c));

            Map<String, Sync.Entry> L = local.scan(), R = drive.listAll();
            Map<String, String> S = state.all();
            List<Sync.Action> actions = Sync.plan(L, R, S, state.md5s());
            List<Sync.Action> work = new ArrayList<>();
            for (Sync.Action a : actions) if (!a.kind.equals("record") && !a.kind.equals("forget")) work.add(a);

            if (dry) {
                log(c, "Preview: " + L.size() + " on phone, " + R.size() + " on Drive, " + work.size() + " changes");
                for (Sync.Action a : work) log(c, "  would " + a);
                status(c, "Preview done - " + work.size() + " changes (see log)");
                return Result.success();
            }
            boolean allow = prefs(c).getBoolean("allow_mass_delete_once", false);
            if (!allow) Sync.checkSafety(actions, Math.max(S.size(), 1), 20, 0.25);
            prefs(c).edit().putBoolean("allow_mass_delete_once", false).apply();

            String device = Build.MODEL.replace(' ', '-');
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new Date());
            Map<String, Integer> counts = Sync.execute(actions, local, drive, state, device, stamp, line -> log(c, line));
            counts.remove("record"); counts.remove("forget");
            String done = new SimpleDateFormat("dd.MM HH:mm", Locale.ROOT).format(new Date());
            status(c, "Last sync " + done + (counts.isEmpty() ? " - up to date" : " - " + counts));
            return Result.success();
        } catch (Sync.MassDeleteException e) {
            status(c, e.getMessage());
            log(c, e.getMessage());
            notifyUser(c, "PhotoSync paused", e.getMessage());
            return Result.success();
        } catch (Exception e) {
            status(c, "Sync failed, will retry: " + e.getMessage());
            log(c, "Sync failed: " + e.getMessage());
            return Result.success();
        } finally {
            if (state != null) state.close();
            LOCK.unlock();
        }
    }

    private static void scanMedia(Context c, List<File> files) {
        String[] paths = new String[files.size()];
        for (int i = 0; i < paths.length; i++) paths[i] = files.get(i).getPath();
        MediaScannerConnection.scanFile(c, paths, null, null);   // updates the Gallery
    }

    static void ensureChannel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Photo sync", NotificationManager.IMPORTANCE_LOW));
    }

    private static ForegroundInfo foregroundInfo(Context c) {
        ensureChannel(c);
        Notification n = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("PhotoSync").setContentText("Syncing photos with Google Drive")
                .setOngoing(true).build();
        return new ForegroundInfo(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    }

    private static void notifyUser(Context c, String title, String text) {
        ensureChannel(c);
        Notification n = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(title).setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text)).build();
        try { c.getSystemService(NotificationManager.class).notify(2, n); } catch (SecurityException ignored) {}
    }
}
