package dev.photosync.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;

/** One simple screen: permissions, sign-in, folders, sync controls and the log. */
public class MainActivity extends Activity {
    private TextView status, log, access;
    private EditText local, drive;
    private CheckBox wifi;
    private SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener refresh = (p, k) -> runOnUiThread(this::render);

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = SyncWorker.prefs(this);
        int pad = dp(16);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("PhotoSync");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);
        status = text(col, 15);

        section(col, "1. Allow file access");
        access = text(col, 14);
        button(col, "Allow access to all files", v -> startActivity(new Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName()))));

        section(col, "2. Google Drive");
        button(col, "Sign in to Google Drive", v -> Auth.signIn(this, this::signedIn));

        section(col, "3. Folders");
        local = field(col, "Phone folder", SyncWorker.localFolder(this));
        drive = field(col, "Google Drive folder (same as on the PC)", SyncWorker.driveFolder(this));
        wifi = new CheckBox(this);
        wifi.setText("Only sync on Wi-Fi");
        wifi.setChecked(prefs.getBoolean("wifi_only", true));
        col.addView(wifi);
        button(col, "Preview first sync (changes nothing)", v -> { save(); SyncWorker.runNow(this, true); });
        button(col, "Save and turn on background sync", v -> {
            save(); SyncWorker.schedule(this); SyncWorker.runNow(this, false);
            toast("Background sync is on (every 15 minutes)");
        });

        section(col, "Controls");
        button(col, "Sync now", v -> SyncWorker.runNow(this, false));
        button(col, "Allow a large delete once", v -> {
            prefs.edit().putBoolean("allow_mass_delete_once", true).apply();
            SyncWorker.runNow(this, false);
        });
        button(col, "Turn off background sync", v -> { SyncWorker.stop(this); toast("Background sync is off"); });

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
    }

    @Override protected void onResume() {
        super.onResume();
        prefs.registerOnSharedPreferenceChangeListener(refresh);
        render();
    }

    @Override protected void onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(refresh);
        super.onPause();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == Auth.REQUEST_CODE)
            signedIn(res == RESULT_OK && Auth.handleResult(this, data), res == RESULT_OK ? "Signed in to Google Drive" : "Sign-in cancelled");
    }

    private void signedIn(boolean ok, String msg) {
        prefs.edit().putBoolean("signed_in", ok).apply();
        toast(msg);
    }

    private void save() {
        prefs.edit().putString("local", local.getText().toString().trim())
                .putString("drive", drive.getText().toString().trim().replaceAll("^/+|/+$", ""))
                .putBoolean("wifi_only", wifi.isChecked()).apply();
        if (prefs.getBoolean("enabled", false)) SyncWorker.schedule(this);
    }

    private void render() {
        boolean files = Environment.isExternalStorageManager();
        access.setText(files ? "✓ File access allowed" : "Needed so the app can add and delete photos in DCIM");
        String s = prefs.getString("status", "Not synced yet");
        status.setText((prefs.getBoolean("enabled", false) ? "Background sync ON\n" : "Background sync OFF\n") + s
                + (prefs.getBoolean("signed_in", false) ? "" : "\nNot signed in to Google Drive yet"));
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
        t.setPadding(0, dp(20), 0, dp(4));
    }

    private void button(ViewGroup parent, String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        parent.addView(b);
    }

    private EditText field(ViewGroup parent, String label, String value) {
        text(parent, 13).setText(label);
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e.setSingleLine(true);
        e.setText(value);
        parent.addView(e);
        return e;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
