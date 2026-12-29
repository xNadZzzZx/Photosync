package dev.photosync.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;

import java.io.File;
import dev.photosync.app.gallery.Ui;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Sync settings: file access, Google Drive, Synology NAS, folders, controls and the log. */
public class SyncSettingsActivity extends Activity {
    private static final int PICK_FOLDER = 4712, PICK_FILE_FOLDER = 4713;
    private LinearLayout fileFolderList;
    private EditText filesNas;
    private TextView status, log, access, nasResult;
    private EditText drive, nasQc, nasLan, nasTls, nasUser, nasPw, nasOtp, nasFolder, nasName;
    private CompoundButton mobile, roaming, google, nasOn;
    private LinearLayout folderList;
    private SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener refresh = (p, k) -> runOnUiThread(() -> {
        if ("last_route_message".equals(k) && nasResult != null)
            nasResult.setText(p.getString("last_route_message", ""));
        render();
    });

    private final java.util.List<Runnable> summaries = new java.util.ArrayList<>();
    private TextView statusIcon, fileStatus;
    private android.widget.ProgressBar photoBar, fileBar;

    private void reviewDeletes() { DeletionReview.show(this, false); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        Ui.window(this);
        prefs = Prefs.get(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(4), dp(16), dp(32));
        col.setBackgroundColor(Ui.bg(this));

        TextView title = Ui.label(this, "‹  Sync and settings", 24, Ui.text(this), true);
        title.setPadding(dp(4), dp(12), 0, dp(12));
        title.setOnClickListener(v -> finish());
        col.addView(title);

        // ---- status card: the one thing you need to know, and the two buttons you use most
        LinearLayout top = cardBox(col);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        statusIcon = Ui.label(this, "", 22, Ui.WHITE, true);
        statusIcon.setGravity(Gravity.CENTER);
        row.addView(statusIcon, new LinearLayout.LayoutParams(dp(44), dp(44)));
        status = Ui.label(this, "", 14, Ui.text(this), false);
        status.setPadding(dp(14), 0, 0, 0);
        status.setLineSpacing(0, 1.15f);
        LinearLayout indicators = new LinearLayout(this);
        indicators.setOrientation(LinearLayout.VERTICAL);
        indicators.addView(status);
        photoBar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        indicators.addView(photoBar);
        fileStatus = Ui.label(this, "", 14, Ui.text(this), false);
        fileStatus.setPadding(status.getPaddingLeft(), dp(10), 0, 0);
        indicators.addView(fileStatus);
        fileBar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        indicators.addView(fileBar);
        row.addView(indicators, new LinearLayout.LayoutParams(0, -2, 1));
        top.addView(row);
        LinearLayout btns = new LinearLayout(this);
        btns.setPadding(0, dp(14), 0, 0);
        addBtn(btns, Ui.button(this, "⟳  Sync now", true, v -> { save(); SyncWorker.runNow(this, false); toast("Syncing…"); }));
        addBtn(btns, Ui.button(this, "Preview", false, v -> { save(); SyncWorker.runNow(this, true); toast("Preview: see the log at the bottom"); }));
        top.addView(btns);
        top.addView(Ui.button(this, "Review pending deletions", false, v -> reviewDeletes()));

        // ---- File access (only nags when it's missing)
        LinearLayout c = section(col, "📂", "File access", () -> android.os.Environment.isExternalStorageManager()
                ? "✓ Allowed" : "Needed - tap to allow");
        access = small(c, "");
        c.addView(Ui.button(this, "Allow access to all files", true, v -> startActivity(new Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())))), wrap());

        // ---- Folders
        c = section(col, "🗂", "Folders on this phone", () -> Prefs.folders(this).size() + " folders: "
                + String.join(", ", Prefs.folders(this).keySet()));
        small(c, "Every folder inside these becomes an album, and is synced as e.g. PhotoSync/DCIM/Camera.");
        folderList = new LinearLayout(this);
        folderList.setOrientation(LinearLayout.VERTICAL);
        c.addView(folderList);
        c.addView(Ui.button(this, "+ Add folder", false, v -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER)), wrap());

        // ---- FoneSync: any folders, any files, with the NAS
        c = section(col, "📄", "FoneSync - folders with any files", () -> {
            if (!Prefs.filesOn(this)) return "Off";
            LinkedHashMap<String, File> f = Prefs.fileFolders(this);
            List<String> to = new ArrayList<>();
            if (prefs.getBoolean("files_nas", true)) to.add(Prefs.nasName(this));
            if (Prefs.filesDriveOn(this)) to.add("Google Drive");
            return f.isEmpty() ? "On · no folders yet" : "On · " + String.join(", ", f.keySet()) + " ↔ " + String.join(" + ", to);
        });
        small(c, "Keeps whole folders (Download, Documents... any files, not just photos) the same on this phone, "
                + "your NAS and the PC, checked by fingerprint like the photos. On the NAS each folder goes into the "
                + "FoneSync shared folder, e.g. FoneSync/Download. Uses the NAS settings below; make the shared folder "
                + "in DSM first and give your NAS user read/write.");
        CompoundButton filesOnSw = toggle(c, "FoneSync on", Prefs.filesOn(this));
        filesOnSw.setOnCheckedChangeListener((btn, on) -> {
            prefs.edit().putBoolean("files_on", on).apply();
            refreshSummaries();
            if (on && !Prefs.fileFolders(this).isEmpty()) SyncWorker.runNow(this, false);
        });
        CompoundButton fNas = toggle(c, "With the NAS", prefs.getBoolean("files_nas", true));
        fNas.setOnCheckedChangeListener((btn, on) -> { prefs.edit().putBoolean("files_nas", on).apply(); refreshSummaries(); });
        filesNas = field(c, "NAS shared folder", Prefs.filesNasFolder(this), false);
        CompoundButton fAll = toggle(c, "Same folders on every device (add each folder that's in FoneSync on the NAS)",
                prefs.getBoolean("files_all", true));
        fAll.setOnCheckedChangeListener((btn, on) -> prefs.edit().putBoolean("files_all", on).apply());
        CompoundButton fDrive = toggle(c, "With Google Drive too (folder \"" + Prefs.filesDriveFolder(this) + "\")", Prefs.filesDriveOn(this));
        fDrive.setOnCheckedChangeListener((btn, on) -> {
            prefs.edit().putBoolean("files_drive", on).apply();
            refreshSummaries();
            if (on && !prefs.getBoolean("signed_in", false)) toast("Sign in to Google Drive in its card below first");
        });
        small(c, "Proton Drive: the phone can't connect to Proton directly yet. Turn on FoneSync on the PC or the NAS "
                + "with Proton, and these folders reach Proton from there.");
        fileFolderList = new LinearLayout(this);
        fileFolderList.setOrientation(LinearLayout.VERTICAL);
        c.addView(fileFolderList);
        c.addView(Ui.button(this, "+ Add folders", false, v -> pickFileFolders()), wrap());

        // ---- Google Drive
        c = section(col, "☁", "Google Drive", () -> !Prefs.googleOn(this) ? "Off"
                : prefs.getBoolean("signed_in", false) ? "On · folder " + Prefs.driveFolder(this) : "On · not signed in yet");
        google = toggle(c, "Sync with Google Drive", Prefs.googleOn(this));
        drive = field(c, "Drive folder (same as on the PC)", Prefs.driveFolder(this), false);
        c.addView(Ui.button(this, "Sign in to Google Drive", false, v -> Auth.signIn(this, this::signedIn)), wrap());

        // ---- NAS
        c = section(col, "🗄", "Synology NAS", () -> !Prefs.nasOn(this) ? "Off"
                : "On · " + Prefs.nasName(this) + " · " + Prefs.nasFolder(this));
        nasOn = toggle(c, "Sync with my NAS", Prefs.nasOn(this));
        nasName = field(c, "Name to show (e.g. ZGamer)", prefs.getString("nas_name", ""), false);
        nasName.setHint(Prefs.nasName(this));
        nasQc = field(c, "QuickConnect ID (the part before .quickconnect.to)", Prefs.nasQc(this), false);
        nasLan = field(c, "Home address · IP or HTTPS URL (e.g. 192.168.1.20:5001)", Prefs.nasLan(this), false);
        nasTls = field(c, "Home HTTPS certificate name (optional)", prefs.getString("nas_tls_name", ""), false);
        small(c, "A bare IP uses HTTPS port 5001. If your certificate uses a different name, enter that trusted DNS name above, without https:// or a port. QuickConnect is tried if the home connection fails.");
        nasUser = field(c, "User name", Prefs.nasUser(this), false);
        nasPw = field(c, "Password" + (prefs.getString("nas_pw", "").isEmpty() ? "" : " (saved - leave empty to keep)"), "", true);
        nasFolder = field(c, "NAS folder (same as on the PC)", Prefs.nasFolder(this), false);
        nasOtp = field(c, "2-step code (only if asked)", "", false);
        nasOtp.setInputType(InputType.TYPE_CLASS_NUMBER);
        c.addView(Ui.button(this, "Connect to NAS", true, v -> connectNas()), wrap());
        nasResult = small(c, prefs.getString("last_route_message", ""));

        // ---- On this device (online-only photos)
        c = section(col, "📱", "On this device", () -> {
            int n = Offload.get(this).count();
            return Offload.keepName(this).replace(" (all photos on this device)", "")
                    + (n > 0 ? " · " + n + " online only" : "");
        });
        small(c, "Newest originals stay here within both limits. Older items use previews. Tap a photo for full quality or play a NAS video to stream it. Delete still removes a synced item everywhere.");
        TextView usage = small(c, "Measuring storage…");
        storageUsage(usage);
        c.addView(Ui.button(this, "Refresh storage", false, v -> storageUsage(usage)), wrap());
        TextView keep = Ui.button(this, "Keep: " + Offload.keepName(this), false, null);
        keep.setOnClickListener(v -> {
            int cur = 0;
            for (int i = 0; i < Offload.KEEP.length; i++) if (Offload.KEEP[i] == Offload.keepDays(this)) cur = i;
            new android.app.AlertDialog.Builder(this).setTitle("Keep on this device")
                    .setSingleChoiceItems(Offload.KEEP_NAMES, cur, (d, w) -> {
                        prefs.edit().putBoolean("storage_cleanup", Offload.cleanup(this))
                                .putInt("device_keep_days", Offload.KEEP[w]).apply();
                        keep.setText("Keep: " + Offload.KEEP_NAMES[w]);
                        d.dismiss();
                        refreshSummaries();
                        toast("Applies at the next sync");
                    }).show();
        });
        c.addView(keep, wrap());
        storageChoice(c, "Recent originals", "original_gb", 20, new int[]{5,10,15,20,30,40,60,100,0});
        String[] qualities = dev.photosync.app.core.StreamQuality.LABELS;
        int selectedQuality = prefs.getInt("stream_quality", 0);
        android.widget.TextView quality = Ui.button(this, "NAS video quality · " + qualities[selectedQuality], false, null);
        quality.setOnClickListener(v -> new android.app.AlertDialog.Builder(this).setTitle("NAS video quality")
                .setSingleChoiceItems(qualities, prefs.getInt("stream_quality", 0), (dialog, i) -> {
                    prefs.edit().putInt("stream_quality", i).apply();
                    quality.setText("NAS video quality · " + qualities[i]);
                    dialog.dismiss();
                }).show());
        c.addView(quality, wrap());
        small(c, "Auto chooses at playback start. Home Wi-Fi uses Original, other Wi-Fi up to 1080p, metered networks up to 720p and slow connections 480p. Smaller versions require the NAS converter. Keep on device always downloads the original.");
        storageChoice(c, "Viewing cache", "cache_gb", 10, new int[]{1,2,5,10,15,20,30});
        storageChoice(c, "Keep free", "reserve_gb", 15, new int[]{2,5,10,15,20,30,40});
        CompoundButton favourites = toggle(c, "Keep favourites offline", prefs.getBoolean("pin_favs", false));
        favourites.setOnCheckedChangeListener((btn, on) -> prefs.edit().putBoolean("pin_favs", on).apply());
        CompoundButton cleanup = toggle(c, "Free space after verified sync", Offload.cleanup(this));
        cleanup.setOnCheckedChangeListener((btn, on) -> prefs.edit().putBoolean("storage_cleanup", on).apply());
        small(c, "Turn on Free space to replace verified local originals with previews. Pins, locked files and unsynced items may exceed the original limit. The reserve pauses downloads. Migration never removes local originals. Changes apply at the next sync.");
        c.addView(Ui.button(this, "Use 30 days · 20 GB originals · 10 GB cache · 15 GB free", false, v ->
                new android.app.AlertDialog.Builder(this).setTitle("Apply storage settings?")
                        .setMessage("After sync, verified older originals and those above 20 GB can leave this device. Their previews stay here. NAS verification does not check the separate Proton transfer.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Apply", (dialog, which) -> {
                            prefs.edit().putInt("device_keep_days",30).putInt("original_gb",20)
                                    .putInt("cache_gb",10).putInt("reserve_gb",15)
                                    .putBoolean("storage_cleanup",true).apply();
                            recreate();
                        }).show()), wrap());

        c = section(col, "📥", "Migration", () -> prefs.getBoolean("migration_mode", false) ? "On · keeping both copies" : "Off");
        CompoundButton migration = toggle(c, "Merge libraries without syncing deletions", prefs.getBoolean("migration_mode", false));
        small(c, "Applies to PhotoSync and FoneSync on this device from the next pass. Photo downloads respect storage limits. Different versions are kept. Existing originals stay here during migration. Turn off after all devices finish importing.");
        migration.setOnCheckedChangeListener((btn, on) -> {
            prefs.edit().putBoolean("migration_mode", on).apply();
            refreshSummaries();
        });

        // ---- When to sync
        c = section(col, "⏱", "When to sync", () -> (prefs.getBoolean("enabled", false) ? "Automatic" : "Automatic sync is off")
                + " · " + (prefs.getBoolean("roaming", false) ? "Wi-Fi, mobile data and roaming"
                : prefs.getBoolean("mobile_data", false) ? "Wi-Fi and mobile data" : "Wi-Fi only"));
        small(c, "PhotoSync waits 60 seconds after the last edit before uploading, including with Sync now. Automatic sync checks new photos, app opens and every 15 minutes. Sync now uses any connection.");
        mobile = toggle(c, "Also over mobile data", prefs.getBoolean("mobile_data", !prefs.getBoolean("wifi_only", true)));
        roaming = toggle(c, "Also while roaming abroad (may cost extra)", prefs.getBoolean("roaming", false));
        roaming.setEnabled(mobile.isChecked());
        mobile.setOnCheckedChangeListener((btn, on) -> { roaming.setEnabled(on); if (!on) roaming.setChecked(false); save(); });
        roaming.setOnCheckedChangeListener((btn, on) -> save());
        CompoundButton auto = toggle(c, "Sync automatically", prefs.getBoolean("enabled", false));
        auto.setOnCheckedChangeListener((btn, on) -> {
            save();
            if (on) { SyncWorker.schedule(this); SyncWorker.runNow(this, false); toast("Automatic sync is on"); }
            else { SyncWorker.stop(this); toast("Automatic sync is off"); }
        });

        // ---- Notifications
        c = section(col, "🔔", "Notifications", () -> prefs.getBoolean("prominent_sync_notification", false)
                ? "Prominent sync progress" : "Standard sync progress");
        small(c, "Keep synchronization progress easy to find while a task is running. "
                + "Android controls the final notification order. Your existing sound and notification permissions are respected.");
        CompoundButton prominent = toggle(c, "Prominent sync notification", prefs.getBoolean("prominent_sync_notification", false));
        prominent.setOnCheckedChangeListener((btn, on) -> {
            prefs.edit().putBoolean("prominent_sync_notification", on).apply();
            refreshSummaries();
        });
        c.addView(Ui.button(this, "Android progress notification settings", false, v -> {
            SyncWorker.ensureChannel(this);
            startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                    .putExtra(Settings.EXTRA_CHANNEL_ID, SyncWorker.progressChannel(this)));
        }), wrap());
        c.addView(Ui.button(this, "Deletion alert settings", false, v -> {
            SyncWorker.ensureChannel(this);
            startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                    .putExtra(Settings.EXTRA_CHANNEL_ID, SyncWorker.REVIEW_CHANNEL));
        }), wrap());

        // ---- Sharing
        c = section(col, "📤", "Sharing", () -> prefs.getBoolean("strip_location", true) ? "Location removed from shared photos" : "Location kept");
        CompoundButton strip = toggle(c, "Remove location from photos I share", prefs.getBoolean("strip_location", true));
        strip.setOnCheckedChangeListener((btn, on) -> { prefs.edit().putBoolean("strip_location", on).apply(); refreshSummaries(); });
        small(c, "Shared copies are sent without the GPS position. Your own photos keep it.");

        // ---- People and things
        c = section(col, "👤", "People, things and places", () -> {
            if (!dev.photosync.app.analysis.AnalyzeWorker.on(this)) return "Off - turn on to find faces";
            String p = dev.photosync.app.analysis.AnalyzeWorker.progress(this);
            return "On · " + (p.isEmpty() ? "starting…" : p.split("\n")[0]);
        });
        small(c, "Finds faces (so you can name people), things like dogs or beaches, and where a photo was taken, for search in "
                + "Polish or English. Runs on this device; only place names are looked up online.");
        CompoundButton ai = toggle(c, "Find people, things and places", dev.photosync.app.analysis.AnalyzeWorker.on(this));
        ai.setOnCheckedChangeListener((btn, on) -> { dev.photosync.app.analysis.AnalyzeWorker.setOn(this, on); refreshSummaries(); });
        c.addView(Ui.button(this, "Look through new photos now", false, v -> {
            if (!dev.photosync.app.analysis.AnalyzeWorker.on(this)) { toast("Turn it on first"); return; }
            dev.photosync.app.analysis.AnalyzeWorker.scanNow(this);
            toast("Looking through your photos…");
        }), wrap());
        TextView del = Ui.button(this, "Delete all face and search data", false, v -> new android.app.AlertDialog.Builder(this)
                .setMessage("Delete everything PhotoSync found (faces, names, things)? Your photos are not touched.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (d, w) -> {
                    dev.photosync.app.analysis.AnalyzeWorker.setOn(this, false);
                    ai.setChecked(false);
                    dev.photosync.app.analysis.AnalysisDb.get(this).clearAll();
                    java.io.File[] f = new java.io.File(getFilesDir(), "faces").listFiles();
                    if (f != null) for (java.io.File x : f) x.delete();
                    toast("Deleted");
                }).show());
        del.setTextColor(0xFFE5484D);
        c.addView(del, wrap());

        // ---- Advanced
        c = section(col, "🛠", "Advanced", () -> "Large deletes, log");
        small(c, "Large deletions pause sync. Review the planned deletions and approve only the intended PhotoSync or FoneSync target. A changed plan requires another approval.");
        c.addView(Ui.button(this, "Review / allow deletes once", false, v -> reviewDeletes()), wrap());
        small(c, "JSON diagnostics include recent operations, errors, connection routes and sync times. Names, file paths, addresses and sign-in details are omitted.");
        c.addView(Ui.button(this, "Share log as JSON", false, v -> Diagnostics.share(this)), wrap());
        c.addView(Ui.button(this, "Save JSON file", false, v -> Diagnostics.save(this)), wrap());
        TextView logTitle = Ui.label(this, "Log (newest at the bottom)", 13, Ui.sub(this), true);
        logTitle.setPadding(0, dp(16), 0, dp(6));
        c.addView(logTitle);
        log = Ui.label(this, "", 11, Ui.sub(this), false);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        log.setPadding(dp(10), dp(10), dp(10), dp(10));
        log.setBackground(Ui.pill(Ui.dark(this) ? 0xFF0C0C0C : 0xFFF2F2F2, dp(10)));
        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.addView(log);
        c.addView(hs);

        ScrollView sv = new ScrollView(this);
        sv.setFitsSystemWindows(true);
        sv.setBackgroundColor(Ui.bg(this));
        sv.addView(col);
        setContentView(sv);

        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        SyncWorker.ensureChannel(this);
        renderFolders();
        renderFileFolders();
    }

    @Override protected void onResume() {
        super.onResume();
        prefs.registerOnSharedPreferenceChangeListener(refresh);
        render();
        if (getIntent().getBooleanExtra("review_deletes", false)) {
            getIntent().removeExtra("review_deletes");
            reviewDeletes();
        }
    }

    @Override protected void onPause() {
        save();
        prefs.unregisterOnSharedPreferenceChangeListener(refresh);
        super.onPause();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == Diagnostics.EXPORT) {
            if (res == RESULT_OK && data != null && data.getData() != null) Diagnostics.write(this, data.getData());
            return;
        }
        if (req == Auth.REQUEST_CODE)
            signedIn(res == RESULT_OK && Auth.handleResult(this, data), res == RESULT_OK ? "Signed in to Google Drive" : "Sign-in cancelled");
        if (req == PICK_FOLDER && res == RESULT_OK && data != null) addFolder(data.getData());
        if (req == PICK_FILE_FOLDER && res == RESULT_OK && data != null) addFileFolder(data.getData());
    }

    // ------------------------------------------------------------------ folders
    private static File treeDir(Uri tree) {
        String id = DocumentsContract.getTreeDocumentId(tree);
        int i = id.indexOf(':');
        String vol = id.substring(0, i), rel = id.substring(i + 1);
        if (rel.isEmpty() && vol.equals("primary")) return null;
        return vol.equals("primary") ? new File(Prefs.storage(), rel) : new File("/storage/" + vol, rel);
    }

    private boolean overlaps(File dir) {
        List<File> all = new ArrayList<>(Prefs.folders(this).values());
        all.addAll(Prefs.fileFolders(this).values());
        for (File f : all) {
            String a = f.getPath() + "/", b = dir.getPath() + "/";
            if (a.startsWith(b) || b.startsWith(a)) return true;
        }
        return false;
    }

    /** Our own folder list (Android's picker refuses Download; PhotoSync has file access anyway). */
    private void pickFileFolders() {
        File[] top = Prefs.storage().listFiles();
        List<File> dirs = new ArrayList<>();
        if (top != null) for (File f : top) {
            String n = f.getName();
            if (!f.isDirectory() || n.startsWith(".") || n.equals("Android") || n.startsWith("PhotoSync-")
                    || n.equals("FoneSync-Trash") || overlaps(f)) continue;
            dirs.add(f);
        }
        java.util.Collections.sort(dirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        String[] names = new String[dirs.size()];
        boolean[] on = new boolean[dirs.size()];
        for (int i = 0; i < names.length; i++) {
            String[] k = dirs.get(i).list();
            names[i] = dirs.get(i).getName() + "   (" + (k == null ? 0 : k.length) + ")";
        }
        new android.app.AlertDialog.Builder(this).setTitle("Folders to keep the same everywhere")
                .setMultiChoiceItems(names, on, (d, w, checked) -> on[w] = checked)
                .setNeutralButton("Other folder…", (d, w) -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FILE_FOLDER))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Add", (d, w) -> {
                    for (int i = 0; i < on.length; i++) if (on[i]) addFileDir(dirs.get(i), false);
                    renderFileFolders();
                    refreshSummaries();
                    if (Prefs.filesOn(this)) SyncWorker.runNow(this, false);
                    else toast("Turn on \"FoneSync on\" to start syncing");
                }).show();
    }

    private void addFileDir(File dir, boolean single) {
        if (overlaps(dir)) { if (single) toast("That folder is already synced (photos or FoneSync), or inside one that is"); return; }
        LinkedHashMap<String, File> m = Prefs.fileFolders(this);
        String name = Prefs.nameFor(m, dir);
        m.put(name, dir);
        Prefs.setFileFolders(this, m);
        java.util.Set<String> skip = new java.util.HashSet<>(prefs.getStringSet("files_skip", new java.util.HashSet<>()));
        if (skip.remove(name)) prefs.edit().putStringSet("files_skip", skip).apply();
    }

    private void addFileFolder(Uri tree) {
        File dir = treeDir(tree);
        if (dir == null) { toast("Pick a folder, not the whole phone"); return; }
        if (overlaps(dir)) { toast("That folder is already synced (photos or FoneSync), or inside one that is"); return; }
        LinkedHashMap<String, File> m = Prefs.fileFolders(this);
        m.put(Prefs.nameFor(m, dir), dir);
        Prefs.setFileFolders(this, m);
        renderFileFolders();
        refreshSummaries();
        if (Prefs.filesOn(this)) SyncWorker.runNow(this, false);
    }

    private void renderFileFolders() {
        fileFolderList.removeAllViews();
        LinkedHashMap<String, File> m = Prefs.fileFolders(this);
        for (Map.Entry<String, File> e : m.entrySet()) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(6), 0, dp(6));
            LinearLayout t = new LinearLayout(this);
            t.setOrientation(LinearLayout.VERTICAL);
            t.addView(Ui.label(this, e.getKey() + "  ↔  " + Prefs.filesNasFolder(this) + "/" + e.getKey(), 15, Ui.text(this), true));
            t.addView(Ui.label(this, "on this device: " + e.getValue().getPath().replace(Prefs.storage().getPath() + "/", "")
                    .replace(Prefs.storage().getPath(), ""), 12, Ui.sub(this), false));
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView rm = Ui.button(this, "Remove", false, null);
            rm.setOnClickListener(v -> {
                m.remove(e.getKey());
                Prefs.setFileFolders(this, m);
                java.util.Set<String> skip = new java.util.HashSet<>(prefs.getStringSet("files_skip", new java.util.HashSet<>()));
                skip.add(e.getKey());                                // removed here: don't add it back from the NAS
                prefs.edit().putStringSet("files_skip", skip).apply();
                renderFileFolders();
                refreshSummaries();
                toast("Removed from FoneSync. Files stay where they are, on the phone and on the NAS.");
            });
            row.addView(rm);
            fileFolderList.addView(row);
        }
    }

    private void addFolder(Uri tree) {
        String id = DocumentsContract.getTreeDocumentId(tree);      // "primary:Download/Images" or "1234-5678:DCIM"
        int i = id.indexOf(':');
        String vol = id.substring(0, i), rel = id.substring(i + 1);
        File dir = vol.equals("primary") ? new File(Prefs.storage(), rel) : new File("/storage/" + vol, rel);
        if (rel.isEmpty() && vol.equals("primary")) { toast("Pick a folder, not the whole phone"); return; }
        LinkedHashMap<String, File> m = Prefs.folders(this);
        if (overlaps(dir)) { toast("That folder is already synced (photos or FoneSync), or inside one that is"); return; }
        m.put(Prefs.nameFor(m, dir), dir);
        Prefs.setFolders(this, m);
        renderFolders();
        refreshSummaries();
    }

    private void renderFolders() {
        folderList.removeAllViews();
        LinkedHashMap<String, File> m = Prefs.folders(this);
        for (Map.Entry<String, File> e : m.entrySet()) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(6), 0, dp(6));
            LinearLayout t = new LinearLayout(this);
            t.setOrientation(LinearLayout.VERTICAL);
            t.addView(Ui.label(this, e.getKey(), 15, Ui.text(this), true));
            t.addView(Ui.label(this, e.getValue().getPath().replace(Prefs.storage().getPath(), "Phone"), 12, Ui.sub(this), false));
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            TextView rm = Ui.button(this, "Remove", false, null);
            rm.setOnClickListener(v -> {
                if (m.size() == 1) { toast("Keep at least one folder"); return; }
                m.remove(e.getKey());
                Prefs.setFolders(this, m);
                renderFolders();
                toast("Removed from sync. Files stay where they are, on the phone and elsewhere.");
                refreshSummaries();
            });
            row.addView(rm);
            folderList.addView(row);
        }
    }

    // ------------------------------------------------------------------ NAS
    private void connectNas() {
        save();
        String pw = nasPw.getText().toString();
        String otp = nasOtp.getText().toString().trim();
        nasResult.setText("Connecting...");
        new Thread(() -> {
            String msg;
            try {
                NasClient.DEVICE_NAME = Build.MODEL.replace(' ', '-');
                NasClient n = new NasClient(Prefs.nasQc(this), Prefs.nasLan(this), Prefs.nasUser(this),
                        pw.isEmpty() ? Prefs.nasPassword(this) : pw, Prefs.nasFolder(this), null, Prefs.nasDevice(this), otp).certificateName(prefs.getString("nas_tls_name", ""));
                n.connect();
                SharedPreferences.Editor e = prefs.edit().putBoolean("nas_enabled", true);
                if (!pw.isEmpty()) e.putString("nas_pw", Secrets.encrypt(pw));
                if (n.deviceId() != null) e.putString("nas_did", n.deviceId());
                e.apply();
                Diagnostics.route(this, "test", n);
                msg = "✓ Connected via " + n.description() + ". NAS sync is on.";
                n.logout();
            } catch (NasClient.NeedOtpException ex) {
                msg = "Your NAS asks for a 2-step code: type the 6 digits from your authenticator app above and tap Connect again.";
            } catch (Exception ex) {
                msg = "Could not connect: " + ex.getMessage();
                SyncWorker.log(this, msg);
            }
            String m = msg;
            runOnUiThread(() -> {
                nasResult.setText(m);
                nasPw.setText("");
                nasOtp.setText("");
                nasOn.setChecked(Prefs.nasOn(this));
            });
        }).start();
    }

    // ------------------------------------------------------------------ common
    private void signedIn(boolean ok, String msg) {
        prefs.edit().putBoolean("signed_in", ok).apply();
        toast(msg);
    }

    private void save() {
        prefs.edit()
                .putBoolean("google_enabled", google.isChecked())
                .putString("drive", drive.getText().toString().trim().replaceAll("^/+|/+$", ""))
                .putBoolean("nas_enabled", nasOn.isChecked())
                .putString("nas_qc", nasQc.getText().toString().trim())
                .putString("nas_name", nasName.getText().toString().trim())
                .putString("files_nas_folder", filesNas.getText().toString().trim())
                .putString("nas_tls_name", nasTls.getText().toString().trim())
                .putString("nas_lan", nasLan.getText().toString().trim())
                .putString("nas_user", nasUser.getText().toString().trim())
                .putString("nas_folder", "/" + nasFolder.getText().toString().trim().replaceAll("^/+|/+$", ""))
                .putBoolean("mobile_data", mobile.isChecked())
                .putBoolean("roaming", mobile.isChecked() && roaming.isChecked())
                .putBoolean("wifi_only", !mobile.isChecked()).apply();
        if (prefs.getBoolean("enabled", false)) SyncWorker.schedule(this);
    }

    private void render() {
        boolean files = android.os.Environment.isExternalStorageManager();
        access.setText(files ? "✓ PhotoSync can show, add and delete photos." : "Needed so PhotoSync can show, add and delete photos.");
        String st = SyncWorker.display(this, false);
        boolean showFiles = Prefs.filesOn(this);
        String docs = showFiles ? SyncWorker.display(this, true) : "";
        boolean bad = !files || prefs.getBoolean("health_warning", false)
                || (showFiles && prefs.getBoolean("health_warning_files", false))
                || (st + docs).toLowerCase(java.util.Locale.ROOT).matches("(?s).*(failed|paused|needs).*");
        boolean busy = updateBar(photoBar, false);
        if (updateBar(fileBar, true)) busy = true;
        statusIcon.setText(bad ? "!" : busy ? "⟳" : "✓");
        statusIcon.setBackground(Ui.pill(bad ? 0xFFE5484D : busy ? Ui.ACCENT : Ui.SYNC_GREEN, dp(999)));
        status.setText((files ? "PhotoSync · " + st : "Allow file access below first")
                + (prefs.getBoolean("enabled", false) ? "" : "\nAutomatic sync is off")
                + (Prefs.googleOn(this) && !prefs.getBoolean("signed_in", false) ? "\nNot signed in to Google Drive yet" : ""));
        fileStatus.setVisibility(showFiles ? View.VISIBLE : View.GONE);
        fileStatus.setText("FoneSync · " + docs);
        String l = prefs.getString("log", "");
        String[] lines = l.split("\n");
        if (lines.length > 150) l = "… (older lines hidden)\n" + String.join("\n", java.util.Arrays.copyOfRange(lines, lines.length - 150, lines.length));
        StringBuilder health = new StringBuilder();
        String[] keys = {"nas", "google", "nasfiles", "drivefiles"};
        String[] names = {"PhotoSync NAS", "PhotoSync Drive", "FoneSync NAS", "FoneSync Drive"};
        for (int i = 0; i < keys.length; i++) {
            long last = prefs.getLong("last_ok_" + keys[i], 0);
            if (last > 0) health.append(names[i]).append(" · Last successful sync ")
                    .append(java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(last))).append("\n");
            for (String direction : new String[]{"upload", "download"}) {
                long time = prefs.getLong("last_" + direction + "_" + keys[i], 0);
                if (time > 0) health.append(names[i]).append(" · Last successful ").append(direction)
                        .append(" ").append(java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(time))).append("\n");
            }
        }
        if (showFiles) health.append(prefs.getString("media_details_files", "")).append("\n");
        String details = prefs.getString("media_details", "");
        if (!details.isEmpty()) health.append(details).append("\n");
        log.setText(health.append(l).toString());
        refreshSummaries();
    }

    private void storageChoice(LinearLayout group, String title, String key, int fallback, int[] choices) {
        TextView button = Ui.button(this, "", false, null);
        String[] names = new String[choices.length];
        for (int i = 0; i < choices.length; i++) names[i] = choices[i] == 0 ? "Unlimited" : choices[i] + " GB";
        Runnable update = () -> {
            int value = prefs.getInt(key, fallback);
            button.setText(title + " · " + (value == 0 ? "Unlimited" : value + " GB"));
        };
        update.run();
        button.setOnClickListener(v -> {
            int current = 0;
            for (int i = 0; i < choices.length; i++) if (choices[i] == prefs.getInt(key, fallback)) current = i;
            new android.app.AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(names, current, (d, i) -> {
                prefs.edit().putInt(key, choices[i]).apply();
                update.run();
                d.dismiss();
                if (!key.equals("original_gb")) new Thread(() -> Offload.get(this).trimCache()).start();
            }).show();
        });
        group.addView(button, wrap());
    }

    private String storageSize(long bytes) {
        return android.text.format.Formatter.formatFileSize(this, bytes);
    }

    private void storageUsage(TextView view) {
        new Thread(() -> {
            Offload off = Offload.get(this);
            long previews = 0;
            File[] files = new File(getFilesDir(), "previews").listFiles();
            if (files != null) for (File f : files) previews += f.length();
            long online = 0;
            List<Offload.Row> rows = off.all();
            for (Offload.Row r : rows) online += r.size;
            long local = prefs.getLong("original_bytes", -1);
            String summary = "Originals at last scan · " + (local < 0 ? "Awaiting sync" : storageSize(local))
                    + "\nOnline only · " + rows.size() + " items (" + storageSize(online) + ")"
                    + "\nPreviews · " + storageSize(previews)
                    + "\nViewing cache · " + storageSize(off.cache.usage())
                    + "\nPhone free · " + storageSize(getFilesDir().getUsableSpace());
            runOnUiThread(() -> view.setText(summary));
        }, "PhotoSync storage usage").start();
    }

    private boolean updateBar(android.widget.ProgressBar bar, boolean files) {
        String suffix = files ? "_files" : "";
        android.content.SharedPreferences p = Prefs.get(this);
        boolean live = (!files || Prefs.filesOn(this)) && SyncWorker.active(this, files)
                && !p.getString("progress" + suffix, "").isEmpty();
        bar.setVisibility(live ? View.VISIBLE : View.GONE);
        if (live) {
            int total = p.getInt("progress_total" + suffix, 0);
            bar.setIndeterminate(total <= 0);
            if (total > 0) {
                bar.setMax(total);
                bar.setProgress(p.getInt("progress_count" + suffix, 0));
            }
        }
        return live;
    }

    private void refreshSummaries() { for (Runnable r : summaries) r.run(); }

    // ------------------------------------------------------------------ tiny UI helpers
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    interface Summary { String get(); }

    private LinearLayout cardBox(ViewGroup parent) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        c.setBackground(Ui.pill(Ui.card(this), dp(18)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(6), 0, dp(6));
        parent.addView(c, lp);
        return c;
    }

    /** A card with an icon, title and a one-line summary; tap to open the settings inside. */
    private LinearLayout section(ViewGroup parent, String icon, String name, Summary summary) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.pill(Ui.card(this), dp(18)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(0, dp(6), 0, dp(6));
        parent.addView(card, lp);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(14), dp(12), dp(16), dp(12));
        head.setBackground(Ui.pressable(this, 0, dp(18)));
        TextView ic = Ui.label(this, icon, 18, Ui.text(this), false);
        ic.setGravity(Gravity.CENTER);
        ic.setBackground(Ui.pill(Ui.tint(this), dp(12)));
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(40), dp(40));
        ip.setMargins(0, 0, dp(14), 0);
        head.addView(ic, ip);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(Ui.label(this, name, 16, Ui.text(this), true));
        TextView sum = Ui.label(this, "", 13, Ui.sub(this), false);
        sum.setSingleLine(true);
        sum.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(sum);
        head.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));
        TextView chev = Ui.label(this, "›", 22, Ui.sub(this), false);
        head.addView(chev);
        card.addView(head);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), 0, dp(16), dp(16));
        body.setVisibility(View.GONE);
        card.addView(body);
        head.setOnClickListener(v -> {
            boolean open = body.getVisibility() != View.VISIBLE;
            body.setVisibility(open ? View.VISIBLE : View.GONE);
            chev.setRotation(open ? 90 : 0);
            if (!open) { save(); refreshSummaries(); }
        });
        summaries.add(() -> {
            String t = summary.get();
            sum.setText(t);
            sum.setTextColor(t.contains("Needed") || t.contains("not signed") ? 0xFFE5484D : Ui.sub(this));
        });
        return body;
    }

    private LinearLayout.LayoutParams wrap() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(0, dp(10), 0, 0);
        return lp;
    }

    private void addBtn(LinearLayout row, TextView b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.setMargins(row.getChildCount() == 0 ? 0 : dp(10), 0, 0, 0);
        row.addView(b, lp);
    }

    private TextView small(ViewGroup parent, String s) {
        TextView t = Ui.label(this, s, 13, Ui.sub(this), false);
        t.setPadding(0, dp(6), 0, dp(4));
        t.setLineSpacing(0, 1.1f);
        parent.addView(t);
        return t;
    }

    private CompoundButton toggle(ViewGroup parent, String label, boolean on) {
        Switch sw = new Switch(this);
        sw.setText(label);
        sw.setTextSize(15);
        sw.setTextColor(Ui.text(this));
        sw.setChecked(on);
        sw.setPadding(0, dp(10), 0, dp(10));
        parent.addView(sw, new LinearLayout.LayoutParams(-1, -2));
        return sw;
    }

    private EditText field(ViewGroup parent, String label, String value, boolean password) {
        TextView l = Ui.label(this, label, 12, Ui.sub(this), false);
        l.setPadding(dp(2), dp(10), 0, dp(4));
        parent.addView(l);
        EditText e = new EditText(this);
        e.setInputType(password ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e.setSingleLine(true);
        e.setText(value);
        e.setTextSize(15);
        e.setTextColor(Ui.text(this));
        e.setHintTextColor(Ui.sub(this));
        e.setPadding(dp(12), dp(10), dp(12), dp(10));
        e.setBackground(Ui.pill(Ui.dark(this) ? 0xFF222222 : 0xFFF0F0F0, dp(10)));
        parent.addView(e, new LinearLayout.LayoutParams(-1, -2));
        return e;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
