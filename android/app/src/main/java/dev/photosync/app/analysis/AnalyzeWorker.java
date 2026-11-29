package dev.photosync.app.analysis;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.*;

import java.util.*;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import dev.photosync.app.Prefs;
import dev.photosync.app.gallery.MediaRepo;

/**
 * Goes through the photos in the background, a batch at a time, to find people and
 * things. New photos are picked up hourly; "Scan now" starts it straight away.
 */
public class AnalyzeWorker extends Worker {
    static final String NAME = "analysis", PERIODIC = "analysis-periodic";
    private static final long BATCH_MS = 7 * 60 * 1000;      // stay well inside WorkManager's 10 minutes
    private static final ReentrantLock LOCK = new ReentrantLock();

    public AnalyzeWorker(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }

    public static boolean on(Context c) { return Prefs.get(c).getBoolean("analysis_on", false); }

    public static void setOn(Context c, boolean on) {
        Prefs.get(c).edit().putBoolean("analysis_on", on).apply();
        WorkManager wm = WorkManager.getInstance(c);
        if (!on) { wm.cancelUniqueWork(NAME); wm.cancelUniqueWork(PERIODIC); return; }
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(AnalyzeWorker.class, 1, TimeUnit.HOURS)
                        .setConstraints(new Constraints.Builder().setRequiresBatteryNotLow(true).build()).build());
        scanNow(c);
    }

    public static void scanNow(Context c) {
        WorkManager.getInstance(c).enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP,
                new OneTimeWorkRequest.Builder(AnalyzeWorker.class)
                        .setConstraints(new Constraints.Builder().setRequiresBatteryNotLow(true).build()).build());
    }

    /** "1200 of 3400 photos looked at" etc., for the screens. */
    public static String progress(Context c) { return Prefs.get(c).getString("analysis_progress", ""); }

    private static void progress(Context c, String s) { Prefs.get(c).edit().putString("analysis_progress", s).apply(); }

    @NonNull @Override public Result doWork() {
        Context c = getApplicationContext();
        if (!on(c) || !LOCK.tryLock()) return Result.success();
        long t0 = System.currentTimeMillis();
        try (Analyzer an = new Analyzer(c)) {
            AnalysisDb db = AnalysisDb.get(c);
            List<MediaRepo.Media> photos = new ArrayList<>();
            Set<String> paths = new HashSet<>();
            for (MediaRepo.Media m : MediaRepo.load(c)) if (!m.video && !m.cloud()) { photos.add(m); paths.add(m.file.getPath()); }
            db.prune(paths);
            Set<String> done = db.analyzedKeys();
            List<MediaRepo.Media> todo = new ArrayList<>();
            for (MediaRepo.Media m : photos)
                if (!done.contains(m.file.getPath() + "|" + m.file.lastModified())) todo.add(m);
            int total = photos.size(), finished = total - todo.size(), n = 0;
            for (MediaRepo.Media m : todo) {
                if (isStopped() || !on(c)) break;
                if (System.currentTimeMillis() - t0 > BATCH_MS) break;
                try { an.analyze(m.file); } catch (Exception e) {
                    // unreadable/corrupt file: remember it so it isn't retried every time
                    db.save(m.file.getPath(), m.file.lastModified(), Collections.emptyMap(), Collections.emptyList());
                }
                n++;
                if (n % 10 == 0) progress(c, "Looked at " + (finished + n) + " of " + total + " photos…");
            }
            boolean more = finished + n < total;

            // where photos were taken (needs the internet; positions close together share one lookup)
            boolean placesPending = false;
            if (Places.available() && !isStopped()) {
                Places places = new Places(c);
                Set<String> geoDone = db.geoDoneAll();
                for (MediaRepo.Media m : photos) {
                    if (geoDone.contains(m.file.getPath())) continue;
                    if (isStopped() || System.currentTimeMillis() - t0 > BATCH_MS) { placesPending = true; break; }
                    if (!places.locate(m.file)) { placesPending = false; break; }   // offline: next run
                }
            }
            // translate labels so search works in Polish (and the phone's language)
            if (!isStopped() && System.currentTimeMillis() - t0 < BATCH_MS)
                Translations.fill(db, t0 + BATCH_MS);
            more |= placesPending;

            progress(c, finished + n < total ? "Looked at " + (finished + n) + " of " + total + " photos…"
                    : placesPending ? "Finding where photos were taken…"
                    : "All " + total + " photos looked at" + (an.canRecogniseFaces() ? "" : " (face recognition missing in this build)"));
            if (more && !isStopped() && on(c))       // carry on with the next batch
                WorkManager.getInstance(c).enqueueUniqueWork(NAME, ExistingWorkPolicy.APPEND_OR_REPLACE,
                        new OneTimeWorkRequest.Builder(AnalyzeWorker.class)
                                .setConstraints(new Constraints.Builder().setRequiresBatteryNotLow(true).build()).build());
            return Result.success();
        } finally {
            LOCK.unlock();
        }
    }
}
