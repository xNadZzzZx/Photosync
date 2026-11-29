package dev.photosync.app.gallery;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.util.*;

import dev.photosync.app.Prefs;

/**
 * Whether each photo is backed up: read from the sync history (the photo's path is
 * recorded there once it is on Google Drive / the NAS).
 */
public final class SyncStatus {
    private SyncStatus() {}

    public enum State { NONE, PENDING, DONE }

    private static final List<Set<String>> targets = new ArrayList<>();
    private static Map<String, File> roots = new HashMap<>();

    /** Reload (call off the main thread). */
    public static void refresh(Context c) {
        List<Set<String>> fresh = new ArrayList<>();
        List<String> names = new ArrayList<>();
        if (Prefs.googleOn(c) && Prefs.get(c).getBoolean("signed_in", false)) names.add("google");
        if (Prefs.nasOn(c) && !Prefs.nasUser(c).isEmpty()) names.add("nas");
        File dbf = c.getDatabasePath("photosync-v3.db");
        if (!names.isEmpty() && dbf.exists()) {
            try (SQLiteDatabase db = SQLiteDatabase.openDatabase(dbf.getPath(), null, SQLiteDatabase.OPEN_READONLY)) {
                for (String n : names) {
                    Set<String> s = new HashSet<>();
                    try (Cursor cur = db.rawQuery("SELECT path FROM synced_" + n, null)) {
                        while (cur.moveToNext()) s.add(cur.getString(0));
                    } catch (Exception ignored) {}
                    fresh.add(s);
                }
            } catch (Exception ignored) {}
        } else {
            for (String n : names) fresh.add(new HashSet<>());
        }
        Map<String, File> r = Prefs.folders(c);
        synchronized (targets) { targets.clear(); targets.addAll(fresh); roots = r; }
    }

    public static State of(Context c, File f) {
        synchronized (targets) {
            if (targets.isEmpty()) return State.NONE;
            String sp = null;
            for (Map.Entry<String, File> r : roots.entrySet()) {
                String root = r.getValue().getPath() + "/";
                if (f.getPath().startsWith(root)) { sp = r.getKey() + "/" + f.getPath().substring(root.length()); break; }
            }
            if (sp == null) return State.NONE;
            for (Set<String> t : targets) if (!t.contains(sp)) return State.PENDING;
            return State.DONE;
        }
    }
}
