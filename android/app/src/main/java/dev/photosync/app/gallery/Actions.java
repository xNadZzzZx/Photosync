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

    /** Where the last rename/move put a file (lets the viewer keep showing it). */
    public static File lastDest;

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
        SyncWorker.runAuto(c);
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
                        + "your PC at the next sync. You can restore it " + keepText(a) + ".")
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
            if (m.cloud()) {                 // online only: forget it here; the next sync deletes it on the NAS / Drive
                if (sp != null) { dev.photosync.app.Offload.get(c).remove(sp); n++; }
                continue;
            }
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

    public static final int[] KEEP_DAYS = {30, 60, 90, 180, 365, 0};
    public static final String[] KEEP_NAMES = {"30 days", "60 days", "90 days", "6 months", "1 year", "Until I empty it"};

    /** How long deleted items stay in the Recycle bin (0 = until emptied). This phone only. */
    public static int keepDays(Context c) { return Prefs.get(c).getInt("trash_days", 90); }

    public static String keepText(Context c) {
        int d = keepDays(c);
        return d == 0 ? "until you empty it" : d >= 365 ? "for 1 year" : d == 180 ? "for 6 months" : "for " + d + " days";
    }

    /** Items older than the chosen time are removed for good (like a phone's own recycle bin). */
    public static void purgeOld(Context c) {
        int days = keepDays(c);
        if (days == 0) return;
        long limit = System.currentTimeMillis() - days * 24L * 3600 * 1000;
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
        chooseAlbum(a, items, albums, false, done);
    }

    public static void chooseAlbum(Activity a, List<MediaRepo.Media> items, List<MediaRepo.Album> albums, boolean copy, Done done) {
        List<String> names = new ArrayList<>();
        names.add("+ New album");
        for (MediaRepo.Album al : albums) names.add(al.name + "   (" + syncLabel(a, al.dir) + ")");
        new AlertDialog.Builder(a).setTitle((copy ? "Copy " : "Move ") + items.size() + " to album")
                .setItems(names.toArray(new String[0]), (d, which) -> {
                    if (which == 0) newAlbum(a, items, copy, done);
                    else { if (copy) copy(a, items, albums.get(which - 1).dir); else move(a, items, albums.get(which - 1).dir); done.run(); }
                }).show();
    }

    static String syncLabel(Context c, File dir) {
        String sp = syncPath(c, new File(dir, "x"));
        return sp == null ? dir.getPath() : sp.substring(0, sp.length() - 2);
    }

    private static void newAlbum(Activity a, List<MediaRepo.Media> items, boolean copy, Done done) {
        EditText name = new EditText(a);
        name.setHint("Album name");
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        new AlertDialog.Builder(a).setTitle("New album").setView(name)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Create", (d, w) -> {
                    String n = name.getText().toString().trim().replaceAll("[/\\\\:*?\"<>|]", "_");
                    if (n.isEmpty()) return;
                    Map<String, File> roots = Prefs.folders(a);
                    File base = roots.containsKey("DCIM") ? roots.get("DCIM") : roots.containsKey("Pictures") ? roots.get("Pictures") : roots.values().iterator().next();
                    File dir = new File(base, n);
                    dir.mkdirs();
                    if (copy) copy(a, items, dir); else move(a, items, dir);
                    done.run();
                }).show();
    }

    static void move(Context c, List<MediaRepo.Media> items, File dir) {
        List<File> changed = new ArrayList<>();
        int n = 0;
        for (MediaRepo.Media m : items) {
            if (dir.equals(m.file.getParentFile())) continue;
            File dest = unique(new File(dir, m.file.getName()));
            if (m.cloud()) {                 // online only: moved in the list; the next sync moves it on the NAS / Drive
                String from = syncPath(c, m.file), to = syncPath(c, dest);
                if (from != null && to != null) { dev.photosync.app.Offload.get(c).rename(from, to); n++; Library.moved(c, m.file, dest); }
                continue;
            }
            if (dev.photosync.app.core.LocalFolder.moveFile(m.file, dest)) {
                changed.add(m.file); changed.add(dest); n++;
                lastDest = dest;
                Library.moved(c, m.file, dest);
            }
        }
        scan(c, changed);
        syncSoon(c);
        Toast.makeText(c, n + " moved to " + dir.getName(), Toast.LENGTH_SHORT).show();
    }

    static void copy(Context c, List<MediaRepo.Media> items, File dir) {
        List<File> changed = new ArrayList<>();
        for (MediaRepo.Media m : items) {
            if (m.cloud()) continue;                 // online only: download it first
            File dest = unique(new File(dir, m.file.getName()));
            try (java.io.InputStream in = new java.io.FileInputStream(m.file);
                 java.io.OutputStream out = new java.io.FileOutputStream(dest)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                dest.setLastModified(m.file.lastModified());
                changed.add(dest);
            } catch (java.io.IOException e) { dest.delete(); }
        }
        scan(c, changed);
        syncSoon(c);
        Toast.makeText(c, changed.size() + " copied to " + dir.getName(), Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ rename, rotate, favourites
    public static void rename(Activity a, MediaRepo.Media m, Done done) {
        if (m.cloud()) { Toast.makeText(a, "Download it to the device first (☁ at the top)", Toast.LENGTH_SHORT).show(); return; }
        String n = m.file.getName(), ext = "";
        int dot = n.lastIndexOf('.');
        if (dot > 0) { ext = n.substring(dot); n = n.substring(0, dot); }
        EditText name = new EditText(a);
        name.setText(n);
        name.setSelectAllOnFocus(true);
        String extension = ext;
        new AlertDialog.Builder(a).setTitle("Rename").setView(name)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Rename", (d, w) -> {
                    String nn = name.getText().toString().trim().replaceAll("[/\\\\:*?\"<>|]", "_");
                    if (nn.isEmpty()) return;
                    File dest = new File(m.file.getParentFile(), nn + extension);
                    if (dest.exists()) { Toast.makeText(a, "A file with that name already exists", Toast.LENGTH_SHORT).show(); return; }
                    if (m.file.renameTo(dest)) {
                        lastDest = dest;
                        Library.moved(a, m.file, dest);
                        scan(a, Arrays.asList(m.file, dest));
                        syncSoon(a);
                        done.run();
                    }
                }).show();
    }

    /** Turns a JPEG by changing its orientation tag (the picture itself is not re-compressed). */
    public static boolean rotate(Context c, MediaRepo.Media m, boolean right) {
        String e = MediaRepo.ext(m.file.getName());
        if (!e.equals("jpg") && !e.equals("jpeg") && !e.equals("webp") && !e.equals("png")) {
            Toast.makeText(c, "Rotating works for JPEG, PNG and WebP pictures", Toast.LENGTH_SHORT).show();
            return false;
        }
        try {
            androidx.exifinterface.media.ExifInterface x = new androidx.exifinterface.media.ExifInterface(m.file);
            if (right) x.rotate(90); else x.rotate(-90);
            long mt = m.file.lastModified();
            x.saveAttributes();
            m.file.setLastModified(Math.max(mt, System.currentTimeMillis()));
            scan(c, Collections.singletonList(m.file));
            syncSoon(c);
            return true;
        } catch (Exception ex) {
            Toast.makeText(c, "Could not rotate: " + ex.getMessage(), Toast.LENGTH_SHORT).show();
            return false;
        }
    }

    public static void favourite(Context c, List<MediaRepo.Media> items, boolean on) {
        List<File> files = new ArrayList<>();
        for (MediaRepo.Media m : items) files.add(m.file);
        Library.setFav(c, files, on);
        Toast.makeText(c, on ? "Added to Favourites" : "Removed from Favourites", Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ open in other apps
    public static void edit(Activity a, MediaRepo.Media m) {
        Intent i = new Intent(Intent.ACTION_EDIT).setDataAndType(shareUri(a, m), m.video ? "video/*" : "image/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try { a.startActivity(Intent.createChooser(i, "Edit with")); }
        catch (Exception e) { Toast.makeText(a, "No editor app found", Toast.LENGTH_SHORT).show(); }
    }

    public static void openWith(Activity a, MediaRepo.Media m) {
        Intent i = new Intent(Intent.ACTION_VIEW).setDataAndType(shareUri(a, m), m.video ? "video/*" : "image/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { a.startActivity(Intent.createChooser(i, "Open with")); } catch (Exception ignored) {}
    }

    /** Wallpaper, contact photo, etc. */
    public static void setAs(Activity a, MediaRepo.Media m) {
        Intent i = new Intent(Intent.ACTION_ATTACH_DATA).setDataAndType(shareUri(a, m), "image/*")
                .putExtra("mimeType", "image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { a.startActivity(Intent.createChooser(i, "Set as")); } catch (Exception ignored) {}
    }

    // ------------------------------------------------------------------ albums
    public static void renameAlbum(Activity a, MediaRepo.Album al, Done done) {
        EditText name = new EditText(a);
        name.setText(al.name);
        name.setSelectAllOnFocus(true);
        new AlertDialog.Builder(a).setTitle("Rename album").setView(name)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Rename", (d, w) -> {
                    String n = name.getText().toString().trim().replaceAll("[/\\\\:*?\"<>|]", "_");
                    if (n.isEmpty() || n.equals(al.name)) return;
                    File dest = new File(al.dir.getParentFile(), n);
                    if (dest.exists()) { Toast.makeText(a, "An album with that name already exists", Toast.LENGTH_SHORT).show(); return; }
                    if (al.dir.renameTo(dest)) {
                        Library.movedDir(a, al.dir, dest);
                        List<File> changed = new ArrayList<>();
                        for (MediaRepo.Media m : al.items) {
                            changed.add(m.file);
                            changed.add(new File(dest, m.file.getName()));
                        }
                        scan(a, changed);
                        syncSoon(a);
                        done.run();
                    } else Toast.makeText(a, "Could not rename the album", Toast.LENGTH_SHORT).show();
                }).show();
    }

    public static void deleteAlbum(Activity a, MediaRepo.Album al, Done done) {
        confirmDelete(a, al.items, done);
    }

    // ------------------------------------------------------------------ share
    /** A shareable content:// address (files Android hasn't indexed go through our FileProvider). */
    static Uri shareUri(Context c, MediaRepo.Media m) {
        return m.indexed ? m.uri : androidx.core.content.FileProvider.getUriForFile(c, c.getPackageName() + ".files", m.file);
    }

    public static boolean stripLocation(Context c) { return Prefs.get(c).getBoolean("strip_location", true); }

    /**
     * What gets shared: when "remove location" is on, a copy of the photo without the GPS
     * position (the original keeps it). Videos and HEIC are shared as they are.
     */
    static Uri shareable(Context c, MediaRepo.Media m) {
        String e = MediaRepo.ext(m.file.getName());
        if (m.video || !stripLocation(c) || !(e.equals("jpg") || e.equals("jpeg") || e.equals("png") || e.equals("webp")))
            return shareUri(c, m);
        try {
            File dir = new File(c.getCacheDir(), "share");
            dir.mkdirs();
            File copy = new File(dir, m.file.getName());
            try (java.io.InputStream in = new java.io.FileInputStream(m.file); java.io.OutputStream out = new java.io.FileOutputStream(copy)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            androidx.exifinterface.media.ExifInterface x = new androidx.exifinterface.media.ExifInterface(copy);
            for (String t : new String[]{"GPSLatitude", "GPSLatitudeRef", "GPSLongitude", "GPSLongitudeRef", "GPSAltitude",
                    "GPSAltitudeRef", "GPSTimeStamp", "GPSDateStamp", "GPSProcessingMethod", "GPSImgDirection",
                    "GPSImgDirectionRef", "GPSSpeed", "GPSSpeedRef", "GPSDestBearing", "GPSDestBearingRef",
                    "GPSHPositioningError", "GPSAreaInformation", "GPSMapDatum", "GPSTrack", "GPSTrackRef"})
                x.setAttribute(t, null);
            x.saveAttributes();
            return androidx.core.content.FileProvider.getUriForFile(c, c.getPackageName() + ".files", copy);
        } catch (Exception ex) {
            return shareUri(c, m);
        }
    }

    /** Online-only photos are downloaded (to the cache) first, then whatever needs a real file runs. */
    public static void withFiles(Activity a, List<MediaRepo.Media> items, java.util.function.Consumer<List<MediaRepo.Media>> then) {
        boolean any = false;
        for (MediaRepo.Media m : items) if (m.cloud()) any = true;
        if (!any) { then.accept(items); return; }
        Toast.makeText(a, "Getting it from the cloud…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            List<MediaRepo.Media> out = new ArrayList<>();
            String err = null;
            for (MediaRepo.Media m : items) {
                if (!m.cloud()) { out.add(m); continue; }
                try {
                    dev.photosync.app.Offload off = dev.photosync.app.Offload.get(a);
                    dev.photosync.app.Offload.Row r = off.row(syncPath(a, m.file));
                    if (r == null) continue;
                    File f = off.cached(r);
                    out.add(new MediaRepo.Media(m.id, Uri.fromFile(f), false, f, m.name, m.date, m.size, m.width, m.height, m.video, m.duration));
                } catch (Exception e) { err = e.getMessage(); }
            }
            String e = err;
            a.runOnUiThread(() -> {
                if (e != null) Toast.makeText(a, "Couldn't get it from the cloud: " + e, Toast.LENGTH_LONG).show();
                if (!out.isEmpty()) then.accept(out);
            });
        }).start();
    }

    public static void share(Activity a, List<MediaRepo.Media> list) {
        boolean cloud = false;
        for (MediaRepo.Media m : list) if (m.cloud()) cloud = true;
        if (cloud) { withFiles(a, list, got -> share(a, got)); return; }
        List<MediaRepo.Media> items = list;
        Intent i;
        boolean keptLocation = false;
        for (MediaRepo.Media m : items) if (stripLocation(a) && (m.video || MediaRepo.ext(m.file.getName()).startsWith("hei"))) keptLocation = true;
        if (keptLocation) Toast.makeText(a, "Videos and HEIC photos are shared with their location", Toast.LENGTH_SHORT).show();
        if (items.size() == 1) {
            i = new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, shareable(a, items.get(0)))
                    .setType(items.get(0).video ? "video/*" : "image/*");
        } else {
            ArrayList<Uri> uris = new ArrayList<>();
            boolean video = false, image = false;
            for (MediaRepo.Media m : items) { uris.add(shareable(a, m)); if (m.video) video = true; else image = true; }
            i = new Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    .setType(video && image ? "*/*" : video ? "video/*" : "image/*");
        }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        a.startActivity(Intent.createChooser(i, "Share"));
    }
}
