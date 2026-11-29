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
import java.util.LinkedHashMap;
import java.util.Map;

/** Sync settings: file access, Google Drive, Synology NAS, folders, controls and the log. */
public class SyncSettingsActivity extends Activity {
    private static final int PICK_FOLDER = 4712;
    private TextView status, log, access, nasResult;
    private EditText drive, nasQc, nasLan, nasUser, nasPw, nasOtp, nasFolder;
    private CheckBox mobile, roaming, google, nasOn;
    private LinearLayout folderList;
    private SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener refresh = (p, k) -> runOnUiThread(this::render);

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        prefs = Prefs.get(this);
        int pad = dp(16);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad, pad, pad * 2);

        TextView title = new TextView(this);
        title.setText("‹  Sync and settings");
        title.setOnClickListener(v -> finish());
        title.setPadding(0, dp(8), 0, dp(8));
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);
        status = text(col, 15);

        section(col, "File access");
        access = text(col, 14);
        button(col, "Allow access to all files", v -> startActivity(new Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName()))));

        section(col, "Folders on this phone");
        text(col, 13).setText("Every folder inside these becomes an album, and is synced as e.g. PhotoSync/DCIM/Camera.");
        folderList = new LinearLayout(this);
        folderList.setOrientation(LinearLayout.VERTICAL);
        col.addView(folderList);
        button(col, "+ Add folder", v -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER));

        section(col, "Google Drive");
        google = check(col, "Sync with Google Drive", Prefs.googleOn(this));
        button(col, "Sign in to Google Drive", v -> Auth.signIn(this, this::signedIn));
        drive = field(col, "Drive folder (same as on the PC)", Prefs.driveFolder(this), false);

        section(col, "Synology NAS");
        nasOn = check(col, "Sync with my NAS", Prefs.nasOn(this));
        nasQc = field(col, "QuickConnect ID (the part before .quickconnect.to)", Prefs.nasQc(this), false);
        nasLan = field(col, "Home address, optional, faster at home (e.g. http://192.168.1.20:5000)", Prefs.nasLan(this), false);
        nasUser = field(col, "NAS user name", Prefs.nasUser(this), false);
        nasPw = field(col, "NAS password" + (prefs.getString("nas_pw", "").isEmpty() ? "" : " (saved - leave empty to keep)"), "", true);
        nasFolder = field(col, "NAS folder (same as on the PC)", Prefs.nasFolder(this), false);
        nasOtp = field(col, "2-step verification code (only if asked)", "", false);
        nasOtp.setInputType(InputType.TYPE_CLASS_NUMBER);
        button(col, "Connect to NAS", v -> connectNas());
        nasResult = text(col, 14);

        section(col, "Background sync");
        text(col, 13).setText("Background sync always uses Wi-Fi. \"Sync now\" uses any connection.");
        mobile = check(col, "Also sync over mobile data", prefs.getBoolean("mobile_data", !prefs.getBoolean("wifi_only", true)));
        roaming = check(col, "Also while roaming abroad (may cost extra)", prefs.getBoolean("roaming", false));
        roaming.setEnabled(mobile.isChecked());
        mobile.setOnCheckedChangeListener((btn, on) -> { roaming.setEnabled(on); if (!on) roaming.setChecked(false); });
        button(col, "Preview next sync (changes nothing)", v -> { save(); SyncWorker.runNow(this, true); });
        button(col, "Save and turn on background sync", v -> {
            save(); SyncWorker.schedule(this); SyncWorker.runNow(this, false);
            toast("Background sync is on (every 15 minutes)");
        });
        button(col, "Sync now", v -> { save(); SyncWorker.runNow(this, false); });
        button(col, "Allow a large delete once", v -> {
            prefs.edit().putBoolean("allow_mass_delete_once_google", true)
                    .putBoolean("allow_mass_delete_once_nas", true).apply();
            SyncWorker.runNow(this, false);
        });
        button(col, "Turn off background sync", v -> { SyncWorker.stop(this); toast("Background sync is off"); });

        section(col, "Sharing");
        CheckBox strip = check(col, "Remove location from photos I share", prefs.getBoolean("strip_location", true));
        strip.setOnCheckedChangeListener((btn, on) -> prefs.edit().putBoolean("strip_location", on).apply());
        text(col, 13).setText("Shared copies of JPEG/PNG/WebP photos are sent without the GPS position. Your own photos keep it.");

        section(col, "People and things");
        text(col, 13).setText("Finds faces (so you can name people), things like dogs, cars or beaches, and the place a photo "
                + "was taken, for search in Polish or English. Runs on this device; only the place names are looked up "
                + "online (by Android, from the photo's position), and the Polish dictionary is downloaded once over Wi-Fi.");
        CheckBox ai = check(col, "Find people, things and places in my photos", dev.photosync.app.analysis.AnalyzeWorker.on(this));
        ai.setOnCheckedChangeListener((btn, on) -> dev.photosync.app.analysis.AnalyzeWorker.setOn(this, on));
        button(col, "Delete all face and search data", v -> new android.app.AlertDialog.Builder(this)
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

        section(col, "Log");
        log = text(col, 12);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);

        ScrollView sv = new ScrollView(this);
        sv.setFitsSystemWindows(true);
        sv.addView(col);
        setContentView(sv);

        if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        SyncWorker.ensureChannel(this);
        renderFolders();
    }

    @Override protected void onResume() {
        super.onResume();
        prefs.registerOnSharedPreferenceChangeListener(refresh);
        render();
    }

    @Override protected void onPause() {
        save();
        prefs.unregisterOnSharedPreferenceChangeListener(refresh);
        super.onPause();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == Auth.REQUEST_CODE)
            signedIn(res == RESULT_OK && Auth.handleResult(this, data), res == RESULT_OK ? "Signed in to Google Drive" : "Sign-in cancelled");
        if (req == PICK_FOLDER && res == RESULT_OK && data != null) addFolder(data.getData());
    }

    // ------------------------------------------------------------------ folders
    private void addFolder(Uri tree) {
        String id = DocumentsContract.getTreeDocumentId(tree);      // "primary:Download/Images" or "1234-5678:DCIM"
        int i = id.indexOf(':');
        String vol = id.substring(0, i), rel = id.substring(i + 1);
        File dir = vol.equals("primary") ? new File(Prefs.storage(), rel) : new File("/storage/" + vol, rel);
        if (rel.isEmpty() && vol.equals("primary")) { toast("Pick a folder, not the whole phone"); return; }
        LinkedHashMap<String, File> m = Prefs.folders(this);
        for (File f : m.values()) {
            String a = f.getPath() + "/", b = dir.getPath() + "/";
            if (a.startsWith(b) || b.startsWith(a)) { toast("That folder is already synced (or inside one that is)"); return; }
        }
        m.put(Prefs.nameFor(m, dir), dir);
        Prefs.setFolders(this, m);
        renderFolders();
    }

    private void renderFolders() {
        folderList.removeAllViews();
        LinkedHashMap<String, File> m = Prefs.folders(this);
        for (Map.Entry<String, File> e : m.entrySet()) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView t = new TextView(this);
            t.setText(e.getKey() + "\n" + e.getValue().getPath().replace(Prefs.storage().getPath(), "Phone"));
            t.setTextSize(14);
            row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            Button rm = new Button(this);
            rm.setText("Remove");
            rm.setAllCaps(false);
            rm.setOnClickListener(v -> {
                if (m.size() == 1) { toast("Keep at least one folder"); return; }
                m.remove(e.getKey());
                Prefs.setFolders(this, m);
                renderFolders();
                toast("Removed from sync. Files stay where they are, on the phone and elsewhere.");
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
                        pw.isEmpty() ? Prefs.nasPassword(this) : pw, Prefs.nasFolder(this), null, Prefs.nasDevice(this), otp);
                n.connect();
                SharedPreferences.Editor e = prefs.edit().putBoolean("nas_enabled", true);
                if (!pw.isEmpty()) e.putString("nas_pw", Secrets.encrypt(pw));
                if (n.deviceId() != null) e.putString("nas_did", n.deviceId());
                e.apply();
                msg = "✓ Connected via " + (n.via().contains("quickconnect") ? "QuickConnect" : "home address")
                        + ". NAS sync is on.";
                n.logout();
            } catch (NasClient.NeedOtpException ex) {
                msg = "Your NAS asks for a 2-step code: type the 6 digits from your authenticator app above and tap Connect again.";
            } catch (Exception ex) {
                msg = "Could not connect: " + ex.getMessage();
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
        access.setText(files ? "✓ File access allowed" : "Needed so PhotoSync can show, add and delete photos");
        String s = prefs.getString("status", "Not synced yet");
        status.setText((prefs.getBoolean("enabled", false) ? "Background sync ON\n" : "Background sync OFF\n") + s
                + (Prefs.googleOn(this) && !prefs.getBoolean("signed_in", false) ? "\nNot signed in to Google Drive yet" : ""));
        log.setText(prefs.getString("log", ""));
    }

    // ------------------------------------------------------------------ tiny UI helpers
    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private TextView text(ViewGroup parent, int sp) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setPadding(0, dp(4), 0, dp(4));
        parent.addView(t);
        return t;
    }

    private void section(ViewGroup parent, String s) {
        TextView t = text(parent, 18);
        t.setText(s);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(22), 0, dp(4));
    }

    private void button(ViewGroup parent, String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        parent.addView(b);
    }

    private CheckBox check(ViewGroup parent, String label, boolean on) {
        CheckBox c = new CheckBox(this);
        c.setText(label);
        c.setChecked(on);
        parent.addView(c);
        return c;
    }

    private EditText field(ViewGroup parent, String label, String value, boolean password) {
        text(parent, 13).setText(label);
        EditText e = new EditText(this);
        e.setInputType(password ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e.setSingleLine(true);
        e.setText(value);
        parent.addView(e);
        return e;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
