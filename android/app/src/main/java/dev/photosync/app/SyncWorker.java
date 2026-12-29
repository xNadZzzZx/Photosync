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
import dev.photosync.app.core.SyncJobs;
import dev.photosync.app.core.PhotoSettling;

import dev.photosync.app.core.LocalFolder;
import dev.photosync.app.core.Sync;
import dev.photosync.app.gallery.Locked;
import dev.photosync.app.gallery.MediaRepo;

/** Runs one sync. WorkManager starts it every 15 minutes, after reboots too. */
public class SyncWorker extends Worker {
    static final String PERIODIC = "photosync-periodic", NOW = "photosync-now", AUTO = "photosync-auto",
            WATCH = "photosync-watch", KEY_DRY = "dry_run";
    static final String CHANNEL = "sync";
    static final String PROMINENT_CHANNEL = "sync-progress-prominent";
    static final String REVIEW_CHANNEL = "sync-review";
    static final String PROGRESS_ACTIVE = "notification_progress_active";
    static final String PROGRESS_DISMISSED = "notification_progress_dismissed";
    private String progressRun = "", progressChannel = CHANNEL;
    private long progressStarted;

    static String progressChannel(Context c) {
        return prefs(c).getBoolean("prominent_sync_notification", false) ? PROMINENT_CHANNEL : CHANNEL;
    }

    private static int reviewId(String name) {
        return 200 + Arrays.asList(DELETE_TARGETS).indexOf(name);
    }
    static final String KEY_DELETE_TARGET = "delete_target", KEY_DELETE_TOKEN = "delete_token",
            KEY_DELETE_TIME = "delete_approved_at";
    public static final String[] DELETE_TARGETS = {"google", "nas", "drivefiles", "nasfiles"};
    private static final long APPROVAL_MAX_AGE = 15 * 60_000L;

    public static String pendingToken(Context c, String name) {
        return prefs(c).getString("delete_pending_token_" + name, "");
    }

    public static String pendingSummary(Context c, String name) {
        return prefs(c).getString("delete_pending_summary_" + name, "");
    }

    public static boolean hasPendingDeletes(Context c) {
        for (String name : DELETE_TARGETS) if (!pendingToken(c, name).isEmpty()) return true;
        return false;
    }

    private static void clearPending(Context c, String name) {
        prefs(c).edit().remove("delete_pending_token_" + name).remove("delete_pending_summary_" + name)
                .remove("allow_mass_delete_once_" + name)
                .remove("delete_notified_token_" + name).apply();  // ignore legacy broad approvals
        c.getSystemService(NotificationManager.class).cancel(reviewId(name));
    }

    private static void rememberPending(Context c, String name, String label, String token,
                                        List<Sync.Action> actions, int tracked) {
        StringBuilder text = new StringBuilder(label).append("\n").append(Sync.deletionSummary(actions, tracked));
        int shown = 0;
        for (Sync.Action a : actions) if (Sync.isDeletion(a) && shown++ < 10)
            text.append("\n").append(a.kind.equals("delete_local") ? "Here: " : "Remote: ").append(a.path);
        if (shown > 10) text.append("\n… and ").append(shown - 10).append(" more");
        prefs(c).edit().putString("delete_pending_token_" + name, token)
                .putString("delete_pending_summary_" + name, text.toString())
                .remove("allow_mass_delete_once_" + name).apply();
    }

    private static String targetScope(Context c, String name, Map<String, File> roots) {
        // Snapshot non-secret settings before connecting. Changing target or local roots invalidates approval.
        List<String> fields = new ArrayList<>();
        fields.add(name);
        boolean files = name.endsWith("files");
        if (name.startsWith("nas")) {
            fields.add(Prefs.nasQc(c)); fields.add(Prefs.nasLan(c)); fields.add(Prefs.nasUser(c));
            fields.add(files ? Prefs.filesNasFolder(c) : Prefs.nasFolder(c));
        } else fields.add(files ? Prefs.filesDriveFolder(c) : Prefs.driveFolder(c));
        for (Map.Entry<String, File> r : new TreeMap<>(roots).entrySet()) {
            fields.add(r.getKey()); fields.add(r.getValue().getAbsolutePath());
        }
        return new org.json.JSONArray(fields).toString();
    }
    private static final String FILES = "files_job", CAMERA = "photosync-camera";
    private static final SyncJobs jobs = new SyncJobs();
    private static final String SETTLE = "photosync-settle";
    private long nextPhotoCheck;
    private boolean fileJob;
    private String key(String name) { return fileJob ? name + "_files" : name; }
    private String library() { return fileJob ? "FoneSync" : "PhotoSync"; }
    private static Data job(Data input, boolean files) {
        return new Data.Builder().putAll(input).putBoolean(FILES, files).build();
    }
    private final MediaHealth media = new MediaHealth();
    private final Set<String> failures = new TreeSet<>();
    private LocalFolder photoInventory, documentInventory;

    public SyncWorker(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }

    // ------------------------------------------------------------------ settings
    public static SharedPreferences prefs(Context c) { return Prefs.get(c); }

    /** The network the settings allow: Wi-Fi only / also mobile data / also mobile data while roaming. */
    static NetworkType allowedNetwork(Context c) {
        boolean mobile = prefs(c).getBoolean("mobile_data", !prefs(c).getBoolean("wifi_only", true));
        boolean roaming = mobile && prefs(c).getBoolean("roaming", false);
        return !mobile ? NetworkType.UNMETERED : roaming ? NetworkType.CONNECTED : NetworkType.NOT_ROAMING;
    }

    public static void schedule(Context c) {
        Constraints cons = new Constraints.Builder()
                .setRequiredNetworkType(allowedNetwork(c))
                .setRequiresBatteryNotLow(true).build();
        for (boolean files : new boolean[]{false,true}) {
            PeriodicWorkRequest r = new PeriodicWorkRequest.Builder(SyncWorker.class, 15, TimeUnit.MINUTES)
                    .setInputData(job(Data.EMPTY, files)).setConstraints(cons).build();
            WorkManager.getInstance(c).enqueueUniquePeriodicWork(files ? PERIODIC+"-files" : PERIODIC,
                    ExistingPeriodicWorkPolicy.UPDATE, r);
        }
        prefs(c).edit().putBoolean("enabled", true).apply();
        watch(c);
    }

    /** Queues a photo pass when Android reports new media (camera, screenshots, downloads). */
    static void watch(Context c) { watch(c, false); }
    private static void watch(Context c, boolean fired) {
        if (!prefs(c).getBoolean("enabled", false)) return;
        Constraints cons = new Constraints.Builder()
                .addContentUriTrigger(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
                .addContentUriTrigger(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
                .setTriggerContentUpdateDelay(2, TimeUnit.SECONDS)
                .setTriggerContentMaxDelay(10, TimeUnit.SECONDS)
                .build();
        OneTimeWorkRequest r = new OneTimeWorkRequest.Builder(WatchWorker.class).setConstraints(cons).build();
        WorkManager.getInstance(c).enqueueUniqueWork(WATCH, fired ? ExistingWorkPolicy.APPEND_OR_REPLACE : ExistingWorkPolicy.KEEP, r);
    }

    /** Fired by the media watcher: queue a sync (on the allowed network) and keep watching. */
    public static class WatchWorker extends Worker {
        public WatchWorker(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }
        @NonNull @Override public Result doWork() {
            Context c = getApplicationContext();
            if (prefs(c).getBoolean("enabled", false)) {
                watch(c, true);
                queue(c, CAMERA, Data.EMPTY, false, allowedNetwork(c), ExistingWorkPolicy.APPEND_OR_REPLACE);
            }
            return Result.success();
        }
    }

    /** An automatic sync (app opened, new photos): only on the network the settings allow. */
    public static void runAuto(Context c) {
        if (!prefs(c).getBoolean("enabled", false)) return;
        queue(c, AUTO, Data.EMPTY, false, allowedNetwork(c), ExistingWorkPolicy.KEEP);
        if (Prefs.filesOn(c)) queue(c, AUTO, Data.EMPTY, true, allowedNetwork(c), ExistingWorkPolicy.KEEP);
    }

    private static void queue(Context c, String name, Data data, boolean files, NetworkType network,
                              ExistingWorkPolicy policy) {
        OneTimeWorkRequest r = new OneTimeWorkRequest.Builder(SyncWorker.class)
                .setInputData(job(data, files))
                .setConstraints(new Constraints.Builder().setRequiredNetworkType(network).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS).build();
        WorkManager.getInstance(c).enqueueUniqueWork(files ? name+"-files" : name, policy, r);
    }

    /** Called when the gallery opens: sync if the last one was more than 5 minutes ago. */
    public static void onAppOpened(Context c) {
        if (!prefs(c).getBoolean("enabled", false)) return;
        watch(c);                                   // (re)arm the watcher, e.g. after an update
        long last = prefs(c).getLong("last_auto", 0), now = System.currentTimeMillis();
        if (now - last < 5 * 60_000) return;
        prefs(c).edit().putLong("last_auto", now).apply();
        runAuto(c);
    }

    public static void stop(Context c) {
        prefs(c).edit().putBoolean("enabled", false).apply();
        for (String id : new String[]{PERIODIC, PERIODIC+"-files", WATCH, CAMERA, SETTLE, SETTLE+"-next", AUTO, AUTO+"-files",
                "photosync-retry", "photosync-retry_files"}) WorkManager.getInstance(c).cancelUniqueWork(id);
    }

    public static void runNow(Context c, boolean dryRun) {
        enqueueNow(c, new Data.Builder().putBoolean(KEY_DRY, dryRun).build());
    }

    public static void approveDeletion(Context c, String target, String token) {
        if (token.isEmpty() || !token.equals(pendingToken(c, target))) return;
        enqueueNow(c, new Data.Builder().putBoolean(KEY_DRY, false)
                .putString(KEY_DELETE_TARGET, target).putString(KEY_DELETE_TOKEN, token)
                .putLong(KEY_DELETE_TIME, System.currentTimeMillis()).build());
    }

    private static void enqueueNow(Context c, Data input) {
        String target = input.getString(KEY_DELETE_TARGET);
        if (target != null) {
            queue(c, NOW+"-approval-"+target, input, target.endsWith("files"), NetworkType.CONNECTED,
                    ExistingWorkPolicy.KEEP);
            return;
        }
        queue(c, NOW, input, false, NetworkType.CONNECTED, ExistingWorkPolicy.APPEND_OR_REPLACE);
        if (Prefs.filesOn(c)) queue(c, NOW, input, true, NetworkType.CONNECTED, ExistingWorkPolicy.APPEND_OR_REPLACE);
    }

    private boolean approved(Context c, String name, String token) {
        long age = System.currentTimeMillis() - getInputData().getLong(KEY_DELETE_TIME, 0);
        return age >= 0 && age <= APPROVAL_MAX_AGE
                && name.equals(getInputData().getString(KEY_DELETE_TARGET))
                && token.equals(getInputData().getString(KEY_DELETE_TOKEN))
                && token.equals(pendingToken(c, name));
    }

    public static synchronized void log(Context c, String line) {
        SharedPreferences p = prefs(c);
        String stamp = new SimpleDateFormat("dd.MM HH:mm", Locale.ROOT).format(new Date());
        List<String> lines = new ArrayList<>(Arrays.asList(p.getString("log", "").split("\n")));
        lines.add(stamp + "  " + line);
        while (lines.size() > 300) lines.remove(0);
        p.edit().putString("log", String.join("\n", lines).trim()).apply();
    }

    private void status(Context c, String s) { prefs(c).edit().putString(key("status"), s).apply(); }

    public static String display(Context c, boolean files) {
        SharedPreferences p = prefs(c);
        String suffix = files ? "_files" : "";
        String progress = p.getString("progress"+suffix, "");
        return active(c, files) && !progress.isEmpty() ? progress : p.getString("status"+suffix, "Not synced yet");
    }

    public static boolean active(Context c, boolean files) {
        return jobs.active(files);
    }

    // ------------------------------------------------------------------ work
    @NonNull @Override public Result doWork() {
        Context c = getApplicationContext();
        Data input = getInputData();
        String approval = input.getString(KEY_DELETE_TARGET);
        fileJob = input.getBoolean(FILES, approval != null && approval.endsWith("files"));
        if (fileJob && !Prefs.filesOn(c)) return Result.success();
        if (input.getKeyValueMap().containsKey(SETTLE) && !prefs(c).getBoolean("enabled", false))
            return Result.success();
        // Periodic jobs installed by older versions have no library selection.
        if (!input.getKeyValueMap().containsKey(FILES) && approval == null && Prefs.filesOn(c))
            queue(c, AUTO, input, true, allowedNetwork(c), ExistingWorkPolicy.KEEP);
        if (!jobs.start(fileJob)) return Result.retry();
        boolean dry = getInputData().getBoolean(KEY_DRY, false);
        try {
            progress(c, "", 0, 0);
            if (!Environment.isExternalStorageManager()) {
                status(c, "Needs \"All files access\" - open Sync settings");
                if (!dry) {
                    failures.add("File access");
                    healthAlert(c);
                }
                return Result.success();
            }
            migration = prefs(c).getBoolean("migration_mode", false);
            progressRun = UUID.randomUUID().toString();
            progressStarted = System.currentTimeMillis();
            progressChannel = progressChannel(c); // keep a stable channel for this run
            prefs(c).edit().putString(key(PROGRESS_ACTIVE), progressRun).remove(key(PROGRESS_DISMISSED)).apply();
            try { setForegroundAsync(foregroundInfo(c)).get(); } catch (Exception ignored) { /* runs anyway */ }
            status(c, "Syncing...");

            List<String> results = new ArrayList<>();
            boolean anyTarget = false;
            if (!fileJob) {
                LinkedHashMap<String, File> roots = Prefs.folders(c);
                for (Iterator<Map.Entry<String, File>> it = roots.entrySet().iterator(); it.hasNext(); ) {
                    Map.Entry<String, File> r = it.next();
                    boolean standard = r.getKey().equals("DCIM") || r.getKey().equals("Pictures");
                    if (standard && !dry) r.getValue().mkdirs();     // Pictures may not exist yet on a new phone
                    if (!r.getValue().isDirectory()) {
                        // e.g. SD card taken out: skip it, so its photos are left alone everywhere (never "deleted")
                        log(c, "Skipping " + r.getKey() + ": folder not found (" + r.getValue() + ")");
                        failures.add("Missing photo folder");
                        it.remove();
                    }
                }
                if (Prefs.googleOn(c) && prefs(c).getBoolean("signed_in", false)) {
                    anyTarget = true;
                    tried++;
                    results.add(syncTarget(c, "google", "Google Drive", roots, dry));
                }
                if (Prefs.nasOn(c) && !Prefs.nasUser(c).isEmpty()) {
                    anyTarget = true;
                    tried++;
                    results.add(syncTarget(c, "nas", Prefs.nasName(c), roots, dry));
                }
                if (!dry && anyTarget) media.check(c, photoInventory, false);
                if (!dry && !migration && anyTarget && failures.isEmpty() && okRemotes.size() == tried) {
                    String sp = space(c, roots);              // online-only photos: free up space / bring back
                    if (!sp.isEmpty()) results.add(sp);
                }
            } else {
                boolean viaNas = !Prefs.nasUser(c).isEmpty() && prefs(c).getBoolean("files_nas", true);
                boolean viaDrive = Prefs.filesDriveOn(c) && prefs(c).getBoolean("signed_in", false);
                if (Prefs.filesOn(c) && (viaNas || viaDrive)) {             // FoneSync: documents etc.
                    if ((viaNas && Prefs.nasOn(c) && SyncJobs.overlaps(Prefs.nasFolder(c), Prefs.filesNasFolder(c)))
                            || (viaDrive && Prefs.googleOn(c) && SyncJobs.overlaps(Prefs.driveFolder(c), Prefs.filesDriveFolder(c)))) {
                        status(c, "FoneSync paused: choose separate remote folders for photos and files");
                        return Result.success();
                    }
                    if (!dry && viaNas && prefs(c).getBoolean("files_all", true)) addNasFolders(c);   // same folders on every device
                    LinkedHashMap<String, File> fr = Prefs.fileFolders(c);
                    try {
                        for (File file : fr.values()) for (File photo : Prefs.folders(c).values())
                            if (SyncJobs.overlaps(file.getCanonicalPath(), photo.getCanonicalPath())) {
                                status(c, "FoneSync paused: choose separate phone folders for photos and files");
                                return Result.success();
                            }
                    } catch (java.io.IOException e) {
                        status(c, "FoneSync paused: cannot check phone folder paths");
                        return Result.success();
                    }
                    for (Iterator<Map.Entry<String, File>> it = fr.entrySet().iterator(); it.hasNext(); ) {
                        Map.Entry<String, File> r = it.next();
                        if (!r.getValue().isDirectory()) {
                            log(c, "FoneSync: skipping " + r.getKey() + " (folder not found)");
                            failures.add("Missing FoneSync folder");
                            it.remove();
                        }
                    }
                    if (!fr.isEmpty()) {
                        anyTarget = true;
                        if (viaNas) results.add(syncTarget(c, "nasfiles", Prefs.nasName(c) + " · FoneSync", fr, dry));
                        if (viaDrive) results.add(syncTarget(c, "drivefiles", "Google Drive · FoneSync", fr, dry));
                        if (!dry) media.check(c, documentInventory, true);
                        if (!dry && !migration && (!viaNas || okRemotes.containsKey("nasfiles"))
                                && (!viaDrive || okRemotes.containsKey("drivefiles")))
                            purgeTrash(Prefs.filesTrash(), dev.photosync.app.gallery.Actions.keepDays(c));
                    }
                }
            }
            if (nextPhotoCheck != 0 && prefs(c).getBoolean("enabled", false)) schedulePhotoCheck(c);
            String done = new SimpleDateFormat("dd.MM HH:mm", Locale.ROOT).format(new Date());
            if (!dry && (anyTarget || !failures.isEmpty())) {
                results.add(media.summary());
                prefs(c).edit().putString(key("media_details"), media.details()).apply();
                healthAlert(c);
            }
            status(c, anyTarget ? (migration ? "Migration · " : "") + (dry ? "Preview " : "Last sync ") + done + "\n" + String.join("\n", results)
                    : "Nothing to sync with - turn on Google Drive or the NAS");
            return Result.success();
        } finally {
            if (!progressRun.isEmpty() && progressRun.equals(prefs(c).getString(key(PROGRESS_ACTIVE), "")))
                prefs(c).edit().remove(key(PROGRESS_ACTIVE)).remove(key(PROGRESS_DISMISSED)).apply();
            jobs.finish(fileJob);
        }
    }

    /** Syncs every folder with one target; returns a one-line result. Errors never stop the other target. */
    private String syncTarget(Context c, String name, String label, Map<String, File> roots, boolean dry) {
        boolean files = name.endsWith("files");                  // FoneSync: any folders, any files (nasfiles, drivefiles)
        SqliteState state = files ? new SqliteState(c, name, "fonesync.db") : new SqliteState(c, name);
        NasClient nas = null;
        String scope = targetScope(c, name, roots);
        try {
            LocalFolder real = new LocalFolder(roots, files ? Prefs.filesTrash() : Prefs.trash(), state, fs -> scanMedia(c, fs));
            real.migrationMode = migration;
            Offload.Local local = new Offload.Local(real, Offload.get(c), !files);
            Sync.Remote remote;
            progress(c, label + ": looking at the files…", 0, 0);
            if (name.startsWith("nas")) {
                remote = nas = (files ? Prefs.nas(c, state, null, Prefs.filesNasFolder(c)) : Prefs.nas(c, state, null)).connect();
                Diagnostics.route(c, name, nas);
                if (!dry) nas.enableActivity(Prefs.activityId(c), Build.MODEL);
                nas.listProgress = (d, t) -> progress(c, label + ": checking files already there, " + d + " of " + t, d, t);
                String did = nas.deviceId();
                if (did != null && !did.equals(Prefs.nasDevice(c))) prefs(c).edit().putString("nas_did", did).apply();
            } else {
                remote = new DriveClient(Auth.background(c), files ? Prefs.filesDriveFolder(c) : Prefs.driveFolder(c));
            }
            Map<String, Sync.Entry> L = local.scan();
            if (files) documentInventory = real;
            else photoInventory = real;
            if (nas != null) {                          // only files we have or had need a fingerprint first
                Set<String> known = new HashSet<>(L.keySet());
                known.addAll(state.all().keySet());
                nas.known = known;
                nas.migrationMode = migration;
            }
            Map<String, Sync.Entry> R = Sync.within(remote.listAll(), real::covers);   // other PC folders are left alone
            Map<String, String> S = Sync.within(state.all(), real::covers);
            List<Sync.Action> actions = new ArrayList<>();
            for (Sync.Action a : migration ? Sync.migrationPlan(L, R)
                    : Sync.plan(L, R, S, Sync.within(state.md5s(), real::covers))) {
                // an online-only photo can't be uploaded from here (e.g. a newly added target): the PC still has it
                if ((a.kind.equals("upload") || a.kind.equals("conflict")) && local.isCloud(a.path)) continue;
                actions.add(a);
            }
            int planned = actions.size();
            if (!files && !dry) {
                long ready = PhotoSettling.defer(actions, L, System.currentTimeMillis());
                if (ready != 0 && (nextPhotoCheck == 0 || ready < nextPhotoCheck)) nextPhotoCheck = ready;
            }
            int waiting = planned - actions.size();
            if (!migration && nas != null) {            // migration keeps files even when another device deleted them
                boolean fresh = false;
                for (Sync.Action a : actions) if (a.kind.equals("upload") && !S.containsKey(a.path)) { fresh = true; break; }
                if (fresh) actions = Sync.skipDeleted(actions, L, R, S, nas.deletedMd5s());
            }
            if (Sync.deletionCount(actions) > 0 && remote instanceof DriveClient) scope += ((DriveClient) remote).approvalRootId();
            List<Sync.Action> work = new ArrayList<>();
            for (Sync.Action a : actions) if (!a.kind.equals("record") && !a.kind.equals("forget")) work.add(a);
            String token = Sync.deletionToken(actions, L, R, scope);
            Sync.MassDeleteException blocked = null;
            try { Sync.checkSafety(actions, Math.max(S.size(), 1), 20, 0.25); }
            catch (Sync.MassDeleteException e) { blocked = e; }
            boolean allow = !dry && approved(c, name, token);
            // Recompute after the review. Even a smaller but different batch must not inherit approval.
            boolean changedApproval = !dry && name.equals(getInputData().getString(KEY_DELETE_TARGET))
                    && !allow && Sync.deletionCount(actions) > 0;
            if (changedApproval) blocked = new Sync.MassDeleteException("Deletion plan changed or approval expired. Review it again.");
            if (blocked != null && !allow) rememberPending(c, name, label, token, actions, S.size());
            else clearPending(c, name);
            if (dry) {
                log(c, label + " preview: " + L.size() + " on phone, " + R.size() + " there, " + work.size() + " changes");
                for (Sync.Action a : work) log(c, "  " + label + " would " + a);
                String summary = Sync.deletionSummary(actions, S.size());
                log(c, label + ": " + summary + (blocked != null ? " — approval required" : ""));
                return label + ": " + work.size() + " changes; " + summary
                        + (blocked != null ? " — approval required" : "") + " (see log)";
            }
            if (blocked != null && !allow) throw blocked;
            // Do not change any online-only records before the delete guard has passed.
            previewDeferred = 0;
            int online = straightToCloud(c, label, actions, local, remote, nas, R, state, name, L);
            work.clear();
            for (Sync.Action x : actions) if (!x.kind.equals("record") && !x.kind.equals("forget")) work.add(x);
            String device = Build.MODEL.replace(' ', '-');
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new Date());
            long total = 0;
            Map<String, Long> sizes = new HashMap<>();
            for (Sync.Action a : work) {
                long b = 0;
                if ((a.kind.equals("upload") || a.kind.equals("conflict")) && L.containsKey(a.path)) b += L.get(a.path).size;
                if ((a.kind.equals("download") || a.kind.equals("conflict")) && R.containsKey(a.path)) b += R.get(a.path).size;
                sizes.put(a.kind + a.path, b);
                total += b;
            }
            final long totalBytes = total;
            final int n = work.size();
            final long[] done = {0, 0};                 // items, bytes
            Map<String, Integer> counts = Sync.execute(actions, local, remote, state, device, stamp,
                    line -> log(c, label + ": " + (name.startsWith("nas") ? line.replace("(new on Drive)", "(new on NAS)") : line)), a -> {
                        if (a.kind.equals("record") || a.kind.equals("forget")) return;
                        done[0]++;
                        String verb = a.kind.equals("upload") ? "uploading" : a.kind.equals("download") ? "downloading"
                                : a.kind.startsWith("delete") ? "deleting" : a.kind.startsWith("move") ? "moving" : "sorting out";
                        String bytes = totalBytes > 0 ? " · " + size(c, done[1]) + " of " + size(c, totalBytes) : "";
                        progress(c, label + ": " + verb + " " + done[0] + " of " + n + bytes, (int) done[0], n);
                        Long b = sizes.get(a.kind + a.path);
                        done[1] += b == null ? 0 : b;
                    }, direction -> prefs(c).edit().putLong("last_" + direction + "_" + name,
                            System.currentTimeMillis()).apply());
            counts.remove("record"); counts.remove("forget");
            if (nas != null) {
                try { nas.saveIndex(); } catch (Exception e) { log(c, label + ": couldn't save the shared file list (" + e.getMessage() + ")"); }
                if (!dry && !files && !counts.containsKey("errors")) {
                    try { dev.photosync.app.gallery.SharedAlbumStyles.synchronize(c,nas); }
                    catch (Exception e) { log(c,label+": album appearance sync unavailable ("+e.getMessage()+")"); }
                }
            }
            if (online > 0) counts.put("online", online);
            if (!counts.containsKey("errors")) {
                if (waiting == 0) {
                    okRemotes.put(name, remote);
                    if (previewDeferred == 0) prefs(c).edit().putLong("last_ok_" + name, System.currentTimeMillis()).apply();
                }
            } else failures.add(name);
            return label + (nas != null ? " (" + nas.description() + ")" : "")
                    + ": " + describe(counts, label)
                    + (previewDeferred == 0 ? "" : " · " + previewDeferred + " previews pending")
                    + (waiting == 0 ? "" : " · Waiting for " + waiting + " recent file(s) to finish editing"
                    + (prefs(c).getBoolean("enabled", false) ? "" : ". Tap Sync now again after 60 seconds"));
        } catch (Sync.MassDeleteException e) {
            log(c, label + ": " + e.getMessage());
            failures.add(name);
            notifyUser(c, name, "PhotoSync paused (" + label + ")", e.getMessage());
            return label + ": paused - " + e.getMessage();
        } catch (NasClient.NeedOtpException e) {
            failures.add(name);
            return label + ": needs a 2-step code - open Sync settings and tap Connect";
        } catch (Exception e) {
            failures.add(name);
            log(c, label + " sync failed: " + e.getMessage());
            retrySoon(c);
            return label + ": failed, will retry (" + e.getMessage() + ")";
        } finally {
            progress(c, "", 0, 0);
            if (nas != null) {
                if (!dry) try { nas.publishActivity(); } catch (Exception e) { log(c, label + ": device activity unavailable (" + (e instanceof NasClient.NasException ? "NAS error " + ((NasClient.NasException)e).code : e.getClass().getSimpleName()) + ")"); }
                nas.logout();
            }
            state.close();
        }
    }

    private void schedulePhotoCheck(Context c) {
        // Alternate names so a running recheck can queue its own successor after another edit.
        boolean next = !getInputData().getBoolean(SETTLE, false);
        OneTimeWorkRequest check = new OneTimeWorkRequest.Builder(SyncWorker.class)
                .setInputData(job(new Data.Builder().putBoolean(SETTLE, next).build(), false))
                .setInitialDelay(Math.max(0, nextPhotoCheck - System.currentTimeMillis()), TimeUnit.MILLISECONDS)
                .setConstraints(new Constraints.Builder().setRequiredNetworkType(allowedNetwork(c)).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS).build();
        WorkManager.getInstance(c).enqueueUniqueWork(next ? SETTLE+"-next" : SETTLE,
                ExistingWorkPolicy.KEEP, check);
    }

    /** After a network failure, try again in about 3 minutes instead of waiting for the 15-minute run. */
    private void retrySoon(Context c) {
        OneTimeWorkRequest r = new OneTimeWorkRequest.Builder(SyncWorker.class)
                .setInputData(job(Data.EMPTY, fileJob)).setInitialDelay(3, TimeUnit.MINUTES)
                .setConstraints(new Constraints.Builder().setRequiredNetworkType(allowedNetwork(c)).build())
                .build();
        WorkManager.getInstance(c).enqueueUniqueWork(key("photosync-retry"), ExistingWorkPolicy.KEEP, r);
    }

    /** Filter automatic downloads without changing the deletion plan. Missing previews are retried. */
    private int straightToCloud(Context c, String label, List<Sync.Action> actions, Offload.Local local,
                                Sync.Remote remote, NasClient nas, Map<String, Sync.Entry> R,
                                SqliteState state, String name, Map<String, Sync.Entry> L) {
        if (name.endsWith("files")) return 0;
        Offload off = Offload.get(c);
        off.trimCache();
        Set<String> present = new HashSet<>();
        long used = 0;
        for (String p : L.keySet()) if (!local.isCloud(p)) {
            present.add(p);
            used += L.get(p).size;
        }
        prefs(c).edit().putLong("original_bytes", used).apply();
        Map<String, Sync.Entry> candidates = new HashMap<>(L);
        List<Sync.Action> downloads = new ArrayList<>();
        for (Sync.Action a : actions) {
            if (!a.kind.equals("download") || !R.containsKey(a.path)) continue;
            candidates.put(a.path, R.get(a.path));
            downloads.add(a);
        }
        if (downloads.isEmpty()) return 0;
        Set<String> keep = off.selected(candidates, present, local::file);
        long budget = Math.max(0, Offload.limit(c) - used);
        long room = Math.max(0, c.getFilesDir().getUsableSpace() - Offload.floor(c));
        downloads.sort(Comparator.comparingLong((Sync.Action a) -> R.get(a.path).mtimeMs).reversed());
        Set<Sync.Action> held = new HashSet<>();
        for (Sync.Action a : downloads) {
            Sync.Entry entry = R.get(a.path);
            // Existing originals are never replaced with a placeholder during sync.
            if (present.contains(a.path) || a.path.startsWith(Locked.KEY + "/")) {
                room = Math.max(0, room - entry.size);
                continue;
            }
            boolean pinned = off.protectedFile(local.file(a.path));
            if (keep.contains(a.path) && (pinned || entry.size <= budget) && entry.size <= room) {
                budget = Math.max(0, budget - entry.size);
                room -= entry.size;
            } else held.add(a);
        }
        if (held.isEmpty()) return 0;
        actions.removeAll(held);  // fail closed even if metadata lookup or thumbnail decoding fails
        File tmpDir = new File(c.getCacheDir(), "previews-tmp");
        tmpDir.mkdirs();
        int done = 0, index = 0;
        for (Sync.Action a : downloads) {
            if (!held.contains(a)) continue;
            progress(c, label + ": preparing previews, " + (++index) + " of " + held.size(), index, held.size());
            Sync.Entry r = R.get(a.path);
            File tmp = new File(tmpDir, "preview.jpg");
            try {
                if (isStopped()) throw new java.util.concurrent.CancellationException();
                if (!Offload.room(c, 5_000_000)) break;
                String ext = MediaRepo.ext(a.path);
                boolean video = Arrays.asList("mp4","mov","3gp","mkv","webm","avi","m4v").contains(ext);
                if (nas != null) {
                    if (r.md5 == null) {
                        String m = nas.md5Of(r.id, () -> { throw new IOException("NAS checksum unavailable"); });
                        if (!m.matches("[a-f0-9]{32}")) throw new IOException("Invalid NAS checksum");
                        r = new Sync.Entry("md5:" + m, r.size, r.mtimeMs, r.id, m);
                    }
                    try { nas.thumbnail(r.id, tmp); }
                    catch (IOException e) {
                        if (!video) throw e;
                        VideoPoster.create(nas, r, tmp);
                    }
                } else ((DriveClient) remote).thumbnail(r.id, tmp);
                local.assertCurrent(a.path);
                off.addCloud(a.path, r, video, nas != null ? r.id : null, nas == null ? r.id : null, tmp);
                state.set(a.path, r.hash, r.md5);
                done++;
            } catch (java.util.concurrent.CancellationException stopped) {
                throw stopped;
            } catch (Exception e) {
                if (index - done <= 3) log(c, label + ": preview unavailable for " + a.path + " (original left online)");
            } finally { tmp.delete(); }
        }
        state.commit();
        previewDeferred = held.size() - done;
        if (previewDeferred > 0) log(c, label + ": " + previewDeferred + " previews pending. Will retry on next sync.");
        return done;
    }

    private int previewDeferred;

    /** Every folder in FoneSync on the NAS also comes to this device (in internal storage, same name). */
    private void addNasFolders(Context c) {
        NasClient n = null;
        try {
            n = Prefs.nas(c, null, null, Prefs.filesNasFolder(c)).connect();
            LinkedHashMap<String, File> m = Prefs.fileFolders(c);
            Set<String> taken = new HashSet<>(Prefs.folders(c).keySet());
            List<File> used = new ArrayList<>(Prefs.folders(c).values());
            used.addAll(m.values());
            boolean changed = false;
            for (String name : n.topFolders()) {
                if (m.containsKey(name) || taken.contains(name) || name.equalsIgnoreCase("Android")
                        || prefs(c).getStringSet("files_skip", new HashSet<>()).contains(name)) continue;
                File dir = new File(Prefs.storage(), name);
                boolean clash = false;
                for (File u : used) {
                    String a = u.getPath() + "/", b = dir.getPath() + "/";
                    if (a.startsWith(b) || b.startsWith(a)) clash = true;
                }
                if (clash) continue;
                dir.mkdirs();
                if (!dir.isDirectory()) continue;
                m.put(name, dir);
                used.add(dir);
                changed = true;
                log(c, "FoneSync: added " + name + " (it's in FoneSync on the NAS)");
            }
            if (changed) Prefs.setFileFolders(c, m);
        } catch (Exception e) {
            log(c, "FoneSync: couldn't check the NAS folders (" + e.getMessage() + ")");
        } finally {
            if (n != null) n.logout();
        }
    }

    /** FoneSync's own recycle bin (FoneSync-Trash on the phone): emptied after the Recycle bin's keep time. */
    private static void purgeTrash(File dir, int days) {
        if (days <= 0 || !dir.isDirectory()) return;
        long limit = System.currentTimeMillis() - days * 24L * 3600 * 1000;
        File[] dates = dir.listFiles();
        if (dates == null) return;
        for (File d : dates) if (d.lastModified() < limit) deleteTree(d);
    }

    private static void deleteTree(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File x : k) deleteTree(x);
        f.delete();
    }

    private final Map<String, Sync.Remote> okRemotes = new LinkedHashMap<>();
    private int tried;
    private boolean migration;

    /**
     * "Keep on this device": photos older than the chosen time that are safely on every target become
     * online-only (preview kept, file removed); online-only photos inside the time come back.
     */
    private String space(Context c, Map<String, File> roots) {
        Offload off = Offload.get(c);
        boolean cleanup = Offload.cleanup(c);
        String first = okRemotes.keySet().iterator().next();
        SqliteState hashes = new SqliteState(c, first);
        int back = 0, freed = 0, failed = 0;
        NasClient verifier = null;
        long freedBytes = 0;
        List<File> changed = new ArrayList<>();
        try {
            LocalFolder lf = new LocalFolder(roots, Prefs.trash(), hashes, files -> {});
            // Keep online rows in the budget. Reclaim space before considering any restores.
            Map<String, Map<String, String>> synced = new HashMap<>();
            for (String t : okRemotes.keySet()) {
                SqliteState st = new SqliteState(c, t);
                try { synced.put(t, st.all()); } finally { st.close(); }
            }
            Map<String, Sync.Entry> L = lf.scan();
            long used = 0;
            for (Sync.Entry e : L.values()) used += e.size;
            Map<String, Sync.Entry> inventory = new HashMap<>(L);
            List<Offload.Row> cloud = off.all();
            for (Offload.Row r : cloud) if (lf.covers(r.path)) inventory.putIfAbsent(r.path, r.entry(null));
            Set<String> keep = off.selected(inventory, L.keySet(), lf::file);
            List<String> todo = new ArrayList<>();
            for (Map.Entry<String, Sync.Entry> e : L.entrySet()) {
                String p = e.getKey();
                if (p.startsWith(Locked.KEY + "/")) continue;                    // the Locked album stays here
                if (!cleanup || off.protectedFile(lf.file(p))) continue;
                if (Offload.keepDays(c) == -2) continue;
                boolean everywhere = true;
                for (Map.Entry<String, Sync.Remote> t : okRemotes.entrySet())
                    if (!e.getValue().hash.equals(synced.get(t.getKey()).get(p)) || t.getValue().entry(p) == null) everywhere = false;
                if (everywhere && media.canOffload(p, e.getValue())) todo.add(p);
            }
            todo.sort(Comparator.comparingLong(p -> L.get(p).mtimeMs));
            for (int i = 0; i < todo.size(); i++) {
                String p = todo.get(i);
                if (isStopped() || !Offload.cleanup(c) || prefs(c).getBoolean("migration_mode", false)) break;
                if (keep.contains(p) && used <= Offload.limit(c) && Offload.room(c, 0)) continue;
                progress(c, "Freeing up space, " + (i + 1) + " of " + todo.size(), i + 1, todo.size());
                File f = lf.file(p);
                long size = f.length();
                Sync.Remote nr = okRemotes.get("nas"), gr = okRemotes.get("google");
                if (nr != null) {
                    if (verifier == null) verifier = Prefs.nas(c, null, null).connect();
                    try {
                        verifier.verifyBeforeOffload(f, L.get(p), nr.entry(p));
                    } catch (IOException ex) {
                        failed++;
                        log(c, "Kept " + p + ": " + ex.getMessage());
                        continue;
                    }
                }
                String ext = MediaRepo.ext(f.getName());
                boolean video = ext.equals("mp4") || ext.equals("mov") || ext.equals("3gp") || ext.equals("mkv")
                        || ext.equals("webm") || ext.equals("avi") || ext.equals("m4v");
                if (off.offload(p, f, L.get(p), nr == null ? null : nr.entry(p).id, gr == null ? null : gr.entry(p).id, video)) {
                    freed++; freedBytes += size; used -= size; changed.add(f);
                } else failed++;
            }
            cloud.sort(Comparator.comparingLong((Offload.Row r) -> r.mtime).reversed());
            for (Offload.Row r : cloud) {
                if (isStopped()) break;
                if (!keep.contains(r.path) || !lf.covers(r.path) || L.containsKey(r.path)) continue;
                File dest = lf.file(r.path);
                boolean pinned = off.protectedFile(dest);
                if (!Offload.room(c, r.size) || (!pinned && r.size > Offload.limit(c) - used)) continue;
                progress(c, "Bringing photos back to this device: " + (back + 1), 0, 0);
                try { changed.add(off.restore(r, dest)); used += r.size; back++; }
                catch (IOException e) { failed++; log(c, "Could not bring back " + r.path + ": " + e.getMessage()); }
            }
            prefs(c).edit().putLong("original_bytes", used).apply();
        } catch (IOException e) {
            failed++;
            log(c, "Keep on this device: " + e.getMessage());
        } finally {
            if (verifier != null) verifier.logout();
            hashes.close();
            progress(c, "", 0, 0);
            if (!changed.isEmpty()) scanMedia(c, changed);
        }
        if (failed > 0) failures.add("Storage");
        if (freed + back + failed == 0) return "";
        List<String> parts = new ArrayList<>();
        if (freed > 0) parts.add(freed + " made online-only (" + size(c, freedBytes) + " freed)");
        if (back > 0) parts.add(back + " brought back");
        if (failed > 0) parts.add(failed + " not yet (see log)");
        return "On this device: " + String.join(", ", parts);
    }

    private static void scanMedia(Context c, List<File> files) {
        String[] paths = new String[files.size()];
        for (int i = 0; i < paths.length; i++) paths[i] = files.get(i).getPath();
        MediaScannerConnection.scanFile(c, paths, null, null);   // updates the Gallery
    }

    public static void ensureChannel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Photo sync", NotificationManager.IMPORTANCE_LOW));
        // Explicit opt-in; don't change the user's existing channel settings.
        NotificationChannel prominent = new NotificationChannel(PROMINENT_CHANNEL, "Prominent sync progress", NotificationManager.IMPORTANCE_DEFAULT);
        prominent.setDescription("Live progress while photos or files synchronize; Android determines notification ordering.");
        prominent.setSound(null, null);
        prominent.enableVibration(false);
        prominent.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        nm.createNotificationChannel(prominent);
        nm.createNotificationChannel(new NotificationChannel(REVIEW_CHANNEL, "Deletion approval required", NotificationManager.IMPORTANCE_HIGH));
    }

    /** {upload=3, delete_remote=9} -> "3 uploaded, 9 deleted on the NAS (in its Recycle Bin)" */
    static String describe(Map<String, Integer> counts, String where) {
        if (counts.isEmpty()) return "✓ up to date";
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            int n = e.getValue();
            switch (e.getKey()) {
                case "upload": out.add(n + " uploaded"); break;
                case "download": out.add(n + " downloaded"); break;
                case "delete_remote": out.add(n + " deleted on " + where + " (in its Recycle Bin)"); break;
                case "delete_local": out.add(n + " deleted here (in Recycle bin)"); break;
                case "move_local": case "move_remote": out.add(n + " moved"); break;
                case "conflict": out.add(n + " changed in two places (both kept)"); break;
                case "online": out.add(n + " added online-only (not downloaded)"); break;
                case "errors": out.add(n + (n == 1 ? " problem" : " problems") + " (see log)"); break;
                default: out.add(n + " " + e.getKey());
            }
        }
        return String.join(", ", out);
    }

    private static String size(Context c, long b) { return android.text.format.Formatter.formatShortFileSize(c, b); }

    private long lastProgress;

    /** Live "uploading 3 of 40 · 12 MB of 300 MB" for the gallery and the notification (twice a second at most). */
    private void progress(Context c, String text, int done, int total) {
        long now = System.currentTimeMillis();
        if (!text.isEmpty() && done > 0 && done < total && now - lastProgress < 500) return;
        lastProgress = now;
        prefs(c).edit().putString(key("progress"), text).putLong(key("progress_at"), now)
                .putInt(key("progress_count"), done).putInt(key("progress_total"), total).apply();
        // A deliberate swipe must not be undone by the next progress tick.
        // On Android versions that don't allow dismissing an ongoing foreground
        // service notification, it remains until WorkManager completes the run.
        if (text.isEmpty() || progressRun.isEmpty()
                || progressRun.equals(prefs(c).getString(key(PROGRESS_DISMISSED), ""))) return;
        try { setForegroundAsync(buildProgress(c, text, done, total)); }
        catch (Exception ignored) {}
    }

    private ForegroundInfo foregroundInfo(Context c) {
        ensureChannel(c);
        return buildProgress(c, fileJob ? "Checking files…" : "Checking photos…", 0, 0);
    }

    private void healthAlert(Context c) {
        try {
            postHealthAlert(c);
        } catch (RuntimeException ignored) {
            log(c, "Unable to display sync notification");
        }
    }

    private void postHealthAlert(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        SharedPreferences p = prefs(c);
        boolean warning = !failures.isEmpty() || media.problems > 0 || media.incomplete;
        p.edit().putBoolean(key("health_warning"), warning).apply();
        if (!warning) {
            p.edit().remove(key("health_alert")).apply();
            nm.cancel(fileJob ? 12 : 2);
            return;
        }
        String key = failures.toString() + "/" + media.problems + "/" + media.incomplete;
        long now = System.currentTimeMillis();
        long elapsed = now - p.getLong(key("health_alert_at"), 0);
        if (key.equals(p.getString(key("health_alert"), "")) && elapsed >= 0 && elapsed < 86400000L) return;
        String text = (failures.isEmpty() ? "" : "Sync needs attention. ") +
                (media.problems > 0 ? media.problems + " media files need review. " : "") +
                (media.incomplete ? "Media check incomplete. " : "") + "Open sync settings for details.";
        nm.createNotificationChannel(new NotificationChannel("sync_health", "Sync and media alerts",
                NotificationManager.IMPORTANCE_DEFAULT));
        android.app.PendingIntent open = android.app.PendingIntent.getActivity(c, 2,
                new android.content.Intent(c, SyncSettingsActivity.class), android.app.PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(c, "sync_health")
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(library()).setContentText(text).setContentIntent(open).setAutoCancel(true)
                .setStyle(new Notification.BigTextStyle().bigText(text)).build();
        try {
            if (nm.areNotificationsEnabled()) {
                nm.notify(fileJob ? 12 : 2, n);
                p.edit().putString(key("health_alert"), key).putLong(key("health_alert_at"), now).apply();
            }
        } catch (SecurityException ignored) {}
    }

    private ForegroundInfo buildProgress(Context c, String text, int done, int total) {
        android.content.Intent openIntent = new android.content.Intent(c, SyncSettingsActivity.class);
        android.app.PendingIntent open = android.app.PendingIntent.getActivity(c, 202, openIntent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
        android.content.Intent dismissIntent = new android.content.Intent(c, SyncNotificationReceiver.class)
                .setAction(SyncNotificationReceiver.ACTION_DISMISS)
                .setData(android.net.Uri.parse("photosync://sync-progress/" + progressRun))
                .putExtra("run", progressRun).putExtra("files", fileJob);
        android.app.PendingIntent dismiss = android.app.PendingIntent.getBroadcast(c, 203, dismissIntent,
                android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder nb = new Notification.Builder(c, progressChannel)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(library()).setContentText(text)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(open).setDeleteIntent(dismiss)
                .setWhen(progressStarted).setShowWhen(true)
                .setOnlyAlertOnce(true).setOngoing(true);
        if (Build.VERSION.SDK_INT >= 31)
            nb.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (total > 0) nb.setProgress(total, Math.min(done, total), false);
        else nb.setProgress(0, 0, true);
        return new ForegroundInfo(fileJob ? 11 : 1, nb.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
    }

    private static void notifyUser(Context c, String name, String title, String text) {
        ensureChannel(c);
        String token = pendingToken(c, name), key = "delete_notified_token_" + name;
        // The same paused plan is seen every scheduled run. Post it only once;
        // if the user swipes it away, the in-app banner still provides review.
        if (token.isEmpty() || token.equals(prefs(c).getString(key, ""))) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(REVIEW_CHANNEL).getImportance() == NotificationManager.IMPORTANCE_NONE) return;
        android.content.Intent intent = new android.content.Intent(c, SyncSettingsActivity.class)
                .putExtra("review_deletes", true);
        android.app.PendingIntent open = android.app.PendingIntent.getActivity(c, reviewId(name), intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(c, REVIEW_CHANNEL)
                .setContentIntent(open).setAutoCancel(false).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_ERROR).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(title).setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null, "Review deletions", open).build()).build();
        try {
            nm.notify(reviewId(name), n);
            prefs(c).edit().putString(key, token).apply();

        } catch (SecurityException ignored) {}
    }
}
