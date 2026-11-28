package dev.photosync.app.gallery;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.text.InputType;
import android.widget.EditText;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.*;

import dev.photosync.app.Prefs;
import dev.photosync.app.SyncWorker;

/**
 * Delete, restore, move and share. Deleted items go to PhotoSync-Trash/<date>/<sync path>,
 * the same recycle bin the sync uses, so a delete here also removes the photo on
 * Google Drive, the NAS and the PC (into their own recycle bins) at the next sync.
 */
public final class Actions {
    private Actions() {}

    public interface Done { void run(); }

    /** "DCIM/Camera/IMG_1.jpg" for a file inside a synced folder, or null. */
    static String syncPath(Context c, File f) {
        for (Map.Entry<String, File> r : Prefs.folders(c).entrySet()) {
            String root = r.getValue().getPath() + "/";
            if (f.getPath().startsWith(root)) return r.getKey() + "/" + f.getPath().substring(root.length());
        }
        return null;
    }

    static File fromSyncPath(Context c, String p) {
        int i = p.indexOf('/');
        File root = i > 0 ? Prefs.folders(c).get(p.substring(0, i)) : null;
        return root == null ? new File(Prefs.storage(), p) : new File(root, p.substring(i + 1));
    }

    private static void scan(Context c, List<File> files) {
        String[] paths = new String[files.size()];
        for (int i = 0; i < paths.length; i++) paths[i] = files.get(i).getPath();
        MediaScannerConnection.scanFile(c, paths, null, null);
    }

    private static void syncSoon(Context c) {
        if (Prefs.get(c).getBoolean("enabled", false)) SyncWorker.runNow(c, false);
    }

    private static File unique(File f) {
        if (!f.exists()) return f;
        String n = f.getName(), stem = n, ext = "";
        int dot = n.lastIndexOf('.');
        if (dot > 0) { stem = n.substring(0, dot); ext = n.substring(dot); }
        for (int i = 1; ; i++) {
            File g = new File(f.getParentFile(), stem + " (" + i + ")" + ext);
            if (!g.exists()) return g;
        }
    }

    // ------------------------------------------------------------------ delete
    public static void confirmDelete(Activity a, List<MediaRepo.Media> items, Done done) {
        String what = items.size() == 1 ? (items.get(0).video ? "this video" : "this picture") : items.size() + " items";
        new AlertDialog.Builder(a)
                .setMessage("Move " + what + " to the Recycle bin? It is also removed from Google Drive, the NAS and "
                        + "your PC at the next sync. You can restore it for 30 days.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Move to Recycle bin", (d, w) -> {
                    int n = delete(a, items);
                    Toast.makeText(a, n + " moved to the Recycle bin", Toast.LENGTH_SHORT).show();
                    done.run();
                }).show();
    }

    static int delete(Context c, List<MediaRepo.Media> items) {
        String day = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new Date());
        File bin = new File(Prefs.trash(), day);
        List<File> changed = new ArrayList<>();
        int n = 0;
        for (MediaRepo.Media m : items) {
            String sp = syncPath(c, m.file);
            File dest = unique(new File(bin, sp != null ? sp : "Other/" + m.file.getName()));
            dest.getParentFile().mkdirs();
            if (dev.photosync.app.core.LocalFolder.moveFile(m.file, dest)) { changed.add(m.file); n++; }
        }
        scan(c, changed);
        syncSoon(c);
        return n;
    }

    // ------------------------------------------------------------------ recycle bin
    public static final class Trashed {
        public final File file;
        public final String syncPath;
        public final long deletedDay;
        Trashed(File f, String p, long d) { file = f; syncPath = p; deletedDay = d; }
    }

    public static List<Trashed> trashed() {
        List<Trashed> out = new ArrayList<>();
        File[] days = Prefs.trash().listFiles();
        if (days == null) return out;
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        for (File d : days) {
            if (!d.isDirectory()) continue;
            long when;
            try { when = fmt.parse(d.getName()).getTime(); } catch (Exception e) { when = d.lastModified(); }
            walk(d, d.getPath().length() + 1, when, out);
        }
        out.sort((a, b) -> Long.compare(b.file.lastModified(), a.file.lastModified()));
        return out;
    }

    private static void walk(File dir, int cut, long when, List<Trashed> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) walk(f, cut, when, out);
            else if (!f.getName().startsWith(".")) out.add(new Trashed(f, f.getPath().substring(cut), when));
        }
    }

    public static int restore(Context c, List<Trashed> items) {
        List<File> changed = new ArrayList<>();
        for (Trashed t : items) {
            File dest = unique(fromSyncPath(c, t.syncPath));
            dest.getParentFile().mkdirs();
            if (dev.photosync.app.core.LocalFolder.moveFile(t.file, dest)) changed.add(dest);
        }
        scan(c, changed);
        syncSoon(c);
        return changed.size();
    }

    public static void deleteForever(List<Trashed> items) {
        for (Trashed t : items) t.file.delete();
        pruneEmpty(Prefs.trash());
    }

    /** Items older than 30 days are removed for good (like a phone's own recycle bin). */
    public static void purgeOld() {
        long limit = System.currentTimeMillis() - 30L * 24 * 3600 * 1000;
        List<Trashed> old = new ArrayList<>();
        for (Trashed t : trashed()) if (t.deletedDay < limit) old.add(t);
        deleteForever(old);
    }

    private static boolean pruneEmpty(File dir) {
        File[] kids = dir.listFiles();
        boolean empty = true;
        if (kids != null) for (File k : kids) {
            if (k.isDirectory() && pruneEmpty(k)) k.delete();
            else if (!k.getName().equals(".nomedia")) empty = false;
        }
        return empty;
    }

    // ------------------------------------------------------------------ move / new album
    public static void chooseAlbum(Activity a, List<MediaRepo.Media> items, List<MediaRepo.Album> albums, Done done) {
        List<String> names = new ArrayList<>();
        names.add("+ New album");
        for (MediaRepo.Album al : albums) names.add(al.name + "   (" + syncLabel(a, al.dir) + ")");
        new AlertDialog.Builder(a).setTitle("Move " + items.size() + " to album")
                .setItems(names.toArray(new String[0]), (d, which) -> {
                    if (which == 0) newAlbum(a, items, done);
                    else { move(a, items, albums.get(which - 1).dir); done.run(); }
                }).show();
    }

    static String syncLabel(Context c, File dir) {
        String sp = syncPath(c, new File(dir, "x"));
        return sp == null ? dir.getPath() : sp.substring(0, sp.length() - 2);
    }

    private static void newAlbum(Activity a, List<MediaRepo.Media> items, Done done) {
        EditText name = new EditText(a);
        name.setHint("Album name");
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        new AlertDialog.Builder(a).setTitle("New album").setView(name)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Create", (d, w) -> {
                    String n = name.getText().toString().trim().replaceAll("[/\\\\:*?\"<>|]", "_");
                    if (n.isEmpty()) return;
                    Map<String, File> roots = Prefs.folders(a);
                    File base = roots.containsKey("Pictures") ? roots.get("Pictures") : roots.values().iterator().next();
                    File dir = new File(base, n);
                    dir.mkdirs();
                    move(a, items, dir);
                    done.run();
                }).show();
    }

    static void move(Context c, List<MediaRepo.Media> items, File dir) {
        List<File> changed = new ArrayList<>();
        int n = 0;
        for (MediaRepo.Media m : items) {
            if (dir.equals(m.file.getParentFile())) continue;
            File dest = unique(new File(dir, m.file.getName()));
            if (dev.photosync.app.core.LocalFolder.moveFile(m.file, dest)) { changed.add(m.file); changed.add(dest); n++; }
        }
        scan(c, changed);
        syncSoon(c);
        Toast.makeText(c, n + " moved to " + dir.getName(), Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ share
    /** A shareable content:// address (files Android hasn't indexed go through our FileProvider). */
    static Uri shareUri(Context c, MediaRepo.Media m) {
        return m.indexed ? m.uri : androidx.core.content.FileProvider.getUriForFile(c, c.getPackageName() + ".files", m.file);
    }

    public static void share(Activity a, List<MediaRepo.Media> items) {
        Intent i;
        if (items.size() == 1) {
            i = new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, shareUri(a, items.get(0)))
                    .setType(items.get(0).video ? "video/*" : "image/*");
        } else {
            ArrayList<Uri> uris = new ArrayList<>();
            boolean video = false, image = false;
            for (MediaRepo.Media m : items) { uris.add(shareUri(a, m)); if (m.video) video = true; else image = true; }
            i = new Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    .setType(video && image ? "*/*" : video ? "video/*" : "image/*");
        }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        a.startActivity(Intent.createChooser(i, "Share"));
    }
}
