package dev.photosync.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.widget.Toast;
import androidx.core.content.FileProvider;
import dev.photosync.app.core.LogSummary;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

final class Diagnostics {
    static final int EXPORT = 4714;
    private static final String MIME = "application/json";

    static void route(Context c, String key, NasClient nas) {
        String name = key.equals("nasfiles") ? "FoneSync" : key.equals("test") ? "NAS test" : "PhotoSync";
        String message = name + " · Connection via " + nas.description();
        SharedPreferences p = Prefs.get(c);
        boolean changed = !nas.description().equals(p.getString("route_" + key, ""));
        p.edit().putString("route_" + key, nas.description()).putLong("route_ms_" + key, System.currentTimeMillis())
                .putString("last_route_message", "Last connection · " + message).apply();
        if (changed || key.equals("test")) SyncWorker.log(c, message);
    }

    private static byte[] report(Context c) throws Exception {
        SharedPreferences p = Prefs.get(c);
        JSONObject report = new JSONObject().put("schema", 1).put("createdUtc", java.time.Instant.now().toString())
                .put("version", c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName)
                .put("androidApi", android.os.Build.VERSION.SDK_INT)
                .put("homeConfigured", !Prefs.nasLan(c).isEmpty())
                .put("certificateNameConfigured", !p.getString("nas_tls_name", "").isEmpty())
                .put("quickConnectConfigured", !Prefs.nasQc(c).isEmpty())
                .put("migration", p.getBoolean("migration_mode", false))
                .put("timeZone", java.util.TimeZone.getDefault().getID());
        JSONObject destinations = new JSONObject();
        for (String key : new String[]{"test","nas","nasfiles","google","drivefiles"}) {
            JSONObject d = new JSONObject();
            for (String field : new String[]{"last_ok","last_upload","last_download","route_ms"}) {
                long time = p.getLong(field+"_"+key, 0);
                if (time > 0) d.put(field, java.time.Instant.ofEpochMilli(time).toString());
            }
            if (p.contains("route_"+key)) d.put("connection", p.getString("route_"+key,""));
            destinations.put(key, d);
        }
        JSONArray events = new JSONArray();
        for (String line : p.getString("log", "").split("\n")) {
            if (line.isEmpty()) continue;
            LogSummary e = new LogSummary(line);
            events.put(new JSONObject().put("localDayMonthTime", e.stamp).put("scope", e.scope)
                    .put("operation", e.operation).put("error", e.error).put("reason", e.reason).put("route", e.route));
        }
        return report.put("destinations", destinations).put("events", events).toString(2).getBytes(StandardCharsets.UTF_8);
    }

    static void save(Activity a) {
        a.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(MIME).putExtra(Intent.EXTRA_TITLE, "PhotoSync-log.json"), EXPORT);
    }

    static void write(Activity a, Uri uri) { export(a, uri); }
    static void share(Activity a) { export(a, null); }

    private static void export(Activity a, Uri uri) {
        new Thread(() -> {
            try {
                byte[] data = report(a);
                if (uri != null) {
                    try (OutputStream out = a.getContentResolver().openOutputStream(uri, "wt")) { out.write(data); }
                    a.runOnUiThread(() -> Toast.makeText(a, "JSON saved", Toast.LENGTH_SHORT).show());
                } else {
                    File dir = new File(a.getCacheDir(), "share");
                    dir.mkdirs();
                    File file = new File(dir, "PhotoSync-log.json");
                    try (OutputStream out = new FileOutputStream(file)) { out.write(data); }
                    Uri share = FileProvider.getUriForFile(a, a.getPackageName()+".files", file);
                    Intent send = new Intent(Intent.ACTION_SEND).setType(MIME).putExtra(Intent.EXTRA_STREAM, share)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    a.runOnUiThread(() -> { if (!a.isFinishing() && !a.isDestroyed())
                        a.startActivity(Intent.createChooser(send, "Share diagnostic log")); });
                }
            } catch (Exception ex) {
                a.runOnUiThread(() -> Toast.makeText(a, "Could not export JSON", Toast.LENGTH_LONG).show());
            }
        }, "PhotoSync diagnostics").start();
    }
}
