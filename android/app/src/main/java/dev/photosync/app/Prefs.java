package dev.photosync.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.File;
import java.util.*;

/** All settings in one place. */
public final class Prefs {
    private Prefs() {}

    public static SharedPreferences get(Context c) { return c.getSharedPreferences("photosync", Context.MODE_PRIVATE); }

    public static File storage() { return Environment.getExternalStorageDirectory(); }

    /** Where deleted photos wait (hidden from other gallery apps by .nomedia). */
    public static File trash() {
        File t = new File(storage(), "PhotoSync-Trash");
        if (t.mkdirs()) {
            try { new File(t, ".nomedia").createNewFile(); } catch (Exception ignored) {}
        }
        return t;
    }

    /** Synced folders: name (first part of the sync path) -> folder. Default: DCIM and Pictures. */
    public static LinkedHashMap<String, File> folders(Context c) {
        LinkedHashMap<String, File> m = new LinkedHashMap<>();
        String s = get(c).getString("folders", null);
        if (s == null) {
            m.put("DCIM", new File(storage(), Environment.DIRECTORY_DCIM));
            m.put("Pictures", new File(storage(), Environment.DIRECTORY_PICTURES));
            addSdCard(c, m);
            return m;
        }
        for (String line : s.split("\n")) {
            int i = line.indexOf('\t');
            if (i > 0) m.put(line.substring(0, i), new File(line.substring(i + 1)));
        }
        return m;
    }

    /** A memory card's DCIM and Pictures (the camera can save there), when one is inserted. */
    static void addSdCard(Context c, Map<String, File> m) {
        android.os.storage.StorageManager sm = c.getSystemService(android.os.storage.StorageManager.class);
        int n = 0;
        for (android.os.storage.StorageVolume v : sm.getStorageVolumes()) {
            if (!v.isRemovable() || v.getDirectory() == null) continue;
            String suffix = n++ == 0 ? "" : "-" + n;
            for (String d : new String[]{Environment.DIRECTORY_DCIM, Environment.DIRECTORY_PICTURES}) {
                File f = new File(v.getDirectory(), d);
                if (f.isDirectory()) m.put("SD-" + d + suffix, f);
            }
        }
    }

    public static void setFolders(Context c, Map<String, File> m) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, File> e : m.entrySet()) b.append(e.getKey()).append('\t').append(e.getValue().getPath()).append('\n');
        get(c).edit().putString("folders", b.toString().trim()).apply();
    }

    /** A free name for a new folder, e.g. "Download" or "Download-2". */
    public static String nameFor(Map<String, File> m, File dir) {
        String base = dir.getName().replaceAll("[/\\\\]", "_"), n = base;
        for (int i = 2; m.containsKey(n); i++) n = base + "-" + i;
        return n;
    }

    // --- Google Drive
    public static boolean googleOn(Context c) { return get(c).getBoolean("google_enabled", true); }
    public static String driveFolder(Context c) { return get(c).getString("drive", "PhotoSync"); }

    // --- NAS
    public static boolean nasOn(Context c) { return get(c).getBoolean("nas_enabled", false); }
    /** Name shown for the NAS (e.g. "ZGamer"); defaults to the QuickConnect ID. */
    public static String nasName(Context c) {
        String n = get(c).getString("nas_name", "").trim();
        if (!n.isEmpty()) return n;
        String q = nasQc(c).trim();
        return q.isEmpty() ? "NAS" : Character.toUpperCase(q.charAt(0)) + q.substring(1);
    }

    public static String nasQc(Context c) { return get(c).getString("nas_qc", ""); }
    public static String nasLan(Context c) { return get(c).getString("nas_lan", ""); }
    public static String nasUser(Context c) { return get(c).getString("nas_user", ""); }
    public static String nasPassword(Context c) { return Secrets.decrypt(get(c).getString("nas_pw", "")); }
    public static String nasFolder(Context c) { return get(c).getString("nas_folder", "/photo/PhotoSync"); }
    public static String nasDevice(Context c) { return get(c).getString("nas_did", ""); }

    /** Separate installation ID, never the DSM authentication token. */
    public static synchronized String activityId(Context c) {
        String id = get(c).getString("activity_id", "");
        if (!id.matches("[0-9a-f]{32}")) {
            id = UUID.randomUUID().toString().replace("-", "");
            if (!get(c).edit().putString("activity_id", id).commit()) return "";
        }
        return id;
    }

    public static NasClient nas(Context c, NasClient.Md5Cache cache, String otp) throws NasClient.NasException {
        return nas(c, cache, otp, nasFolder(c));
    }

    public static NasClient nas(Context c, NasClient.Md5Cache cache, String otp, String folder) throws NasClient.NasException {
        NasClient.DEVICE_NAME = android.os.Build.MODEL.replace(' ', '-');
        return new NasClient(nasQc(c), nasLan(c), nasUser(c), nasPassword(c), folder, cache, nasDevice(c), otp).certificateName(get(c).getString("nas_tls_name", ""));
    }

    // ------------------------------------------------------------------ FoneSync: any folders, any files
    /** Folders synced with the NAS's FoneSync folder (documents, downloads... anything). Empty by default. */
    public static LinkedHashMap<String, File> fileFolders(Context c) {
        LinkedHashMap<String, File> m = new LinkedHashMap<>();
        for (String line : get(c).getString("file_folders", "").split("\n")) {
            int i = line.indexOf('\t');
            if (i > 0) m.put(line.substring(0, i), new File(line.substring(i + 1)));
        }
        return m;
    }

    public static void setFileFolders(Context c, Map<String, File> m) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, File> e : m.entrySet()) sb.append(e.getKey()).append('\t').append(e.getValue().getPath()).append('\n');
        get(c).edit().putString("file_folders", sb.toString()).apply();
    }

    public static boolean filesOn(Context c) { return get(c).getBoolean("files_on", false); }

    public static String filesNasFolder(Context c) {
        String f = get(c).getString("files_nas_folder", "/FoneSync").trim();
        return f.isEmpty() ? "/FoneSync" : "/" + f.replaceAll("^/+|/+$", "");
    }

    /** FoneSync also with Google Drive (folder FoneSync there, next to PhotoSync). */
    public static boolean filesDriveOn(Context c) { return get(c).getBoolean("files_drive", false); }

    public static String filesDriveFolder(Context c) {
        String f = get(c).getString("files_drive_folder", "FoneSync").trim().replaceAll("^/+|/+$", "");
        return f.isEmpty() ? "FoneSync" : f;
    }

    public static File filesTrash() { return new File(storage(), "FoneSync-Trash"); }
}
