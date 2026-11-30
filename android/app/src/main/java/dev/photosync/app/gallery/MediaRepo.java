package dev.photosync.app.gallery;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.provider.MediaStore;

import java.io.File;
import java.util.*;

import dev.photosync.app.Prefs;

/**
 * Photos and videos in the synced folders. The folders are read straight from storage,
 * so every folder shows up as an album, also ones Android's media index has not caught
 * up with yet (or never will, e.g. with a .nomedia file). Index data (date taken, size,
 * fast thumbnails) is used wherever Android has it.
 */
public final class MediaRepo {
    private MediaRepo() {}

    static final Set<String> IMAGE = new HashSet<>(Arrays.asList(
            "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng", "avif"));
    static final Set<String> VIDEO = new HashSet<>(Arrays.asList(
            "mp4", "mov", "3gp", "mkv", "webm", "avi", "m4v", "3g2"));

    public static final class Media {
        public final long id;
        public final Uri uri;            // content:// when indexed, file:// otherwise
        public final boolean indexed;
        public final File file;
        public final String name;
        public long date, added;       // capture date and first observed import date, ms
        public final long size;
        public final int width, height;
        public final boolean video;
        public final long duration;
        /** Set for online-only photos (on the NAS / Google Drive, not on this device): the kept preview. */
        public File preview;
        public boolean cloud() { return preview != null; }
        Media(long id, Uri uri, boolean indexed, File file, String name, long date, long size,
              int w, int h, boolean video, long duration) {
            this.id = id; this.uri = uri; this.indexed = indexed; this.file = file; this.name = name;
            this.date = date; this.added = date; this.size = size; this.width = w; this.height = h; this.video = video; this.duration = duration;
        }
    }

    public static final class Album {
        public final File dir;
        public final String name;
        public final boolean sdCard;
        public final List<Media> items = new ArrayList<>();
        Album(File dir, boolean sd) { this.dir = dir; this.name = dir.getName(); this.sdCard = sd; }
        public Media cover() { return items.isEmpty() ? null : items.get(0); }
    }

    private static final Set<String> ASKED = new HashSet<>();

    private static final class Row {
        long id, taken, added, size, duration; int w, h; boolean video;
    }

    public static String ext(String name) {
        int d = name.lastIndexOf('.');
        return d < 0 ? "" : name.substring(d + 1).toLowerCase(Locale.ROOT);
    }

    /** All items in the synced folders, newest first. */
    public static List<Media> load(Context c) {
        Map<String, Row> index = index(c);
        List<Media> out = new ArrayList<>();
        List<String> toIndex = new ArrayList<>();
        for (File root : Prefs.folders(c).values()) {
            if (root.equals(Locked.dir())) continue;              // shown only in the Locked album
            walk(root, false, index, out, toIndex);
        }
        addCloud(c, out);
        GalleryDates.apply(c, out);
        synchronized (ASKED) { toIndex.removeAll(ASKED); ASKED.addAll(toIndex); }
        if (!toIndex.isEmpty())     // tell Android about files it has missed (once each); the gallery refreshes when it's done
            MediaScannerConnection.scanFile(c, toIndex.toArray(new String[0]), null, null);
        out.sort((a, b) -> Long.compare(b.date, a.date));
        return out;
    }

    /** Online-only photos appear where they were, shown from their preview. */
    private static void addCloud(Context c, List<Media> out) {
        Map<String, File> roots = Prefs.folders(c);
        dev.photosync.app.Offload off = dev.photosync.app.Offload.get(c);
        for (dev.photosync.app.Offload.Row r : off.all()) {
            int i = r.path.indexOf('/');
            if (i <= 0 || !roots.containsKey(r.path.substring(0, i)) || r.path.startsWith(Locked.KEY + "/")) continue;
            File f = new File(roots.get(r.path.substring(0, i)), r.path.substring(i + 1));
            if (f.exists()) continue;
            File pv = off.preview(r.hash);
            Media m = new Media(-(r.path.hashCode() & 0x7fffffffL) - (1L << 40), Uri.fromFile(pv), false, f, f.getName(),
                    r.mtime, r.size, 0, 0, r.video, 0);
            m.preview = pv;
            out.add(m);
        }
    }

    /** Items in one folder that Android doesn't index (the Locked album), newest first. */
    public static List<Media> loadFolder(File dir) {
        List<Media> out = new ArrayList<>();
        walk(dir, true, new HashMap<>(), out, new ArrayList<>());
        out.sort((a, b) -> Long.compare(b.date, a.date));
        return out;
    }

    private static Map<String, Row> index(Context c) {
        Map<String, Row> m = new HashMap<>();
        String[] cols = {MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DATA,
                MediaStore.MediaColumns.DATE_TAKEN, MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.WIDTH, MediaStore.Files.FileColumns.HEIGHT,
                MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.MediaColumns.DURATION,
                MediaStore.MediaColumns.DATE_ADDED};
        String sel = MediaStore.Files.FileColumns.MEDIA_TYPE + " IN ("
                + MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE + "," + MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")";
        try (Cursor cur = c.getContentResolver().query(MediaStore.Files.getContentUri("external"), cols, sel, null, null)) {
            if (cur == null) return m;
            while (cur.moveToNext()) {
                String path = cur.getString(1);
                if (path == null) continue;
                Row r = new Row();
                r.id = cur.getLong(0); r.taken = cur.getLong(2); r.size = cur.getLong(3);
                r.w = cur.getInt(4); r.h = cur.getInt(5);
                r.video = cur.getInt(6) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
                r.duration = cur.getLong(7);
                r.added = cur.getLong(8) * 1000L;
                m.put(path, r);
            }
        } catch (Exception ignored) { /* index unavailable: the folders are still read */ }
        return m;
    }

    private static void walk(File dir, boolean noMedia, Map<String, Row> index, List<Media> out, List<String> toIndex) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        boolean hidden = noMedia || new File(dir, ".nomedia").exists();
        for (File f : kids) {
            String n = f.getName();
            if (n.startsWith(".")) continue;                       // .thumbnails, .trashed-…, .pending-…
            if (f.isDirectory()) { walk(f, hidden, index, out, toIndex); continue; }
            String e = ext(n);
            boolean video = VIDEO.contains(e);
            if (!video && !IMAGE.contains(e)) continue;
            Row r = index.get(f.getPath());
            if (r != null) {
                Uri uri = ContentUris.withAppendedId(r.video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, r.id);
                Media m = new Media(r.id, uri, true, f, n, r.taken > 0 ? r.taken : f.lastModified(), r.size,
                        r.w, r.h, r.video, r.duration);
                m.added = r.added;
                out.add(m);
            } else {
                out.add(new Media(-(f.getPath().hashCode() & 0x7fffffffL) - 1, Uri.fromFile(f), false, f, n,
                        f.lastModified(), f.length(), 0, 0, video, 0));
                if (!hidden) toIndex.add(f.getPath());
            }
        }
    }

    /** One album per folder. Camera first, then the most recently changed. */
    public static List<Album> albums(Context c, List<Media> all) {
        Set<String> sdRoots = new HashSet<>();
        for (Map.Entry<String, File> r : Prefs.folders(c).entrySet())
            if (r.getKey().startsWith("SD-")) sdRoots.add(r.getValue().getPath() + "/");
        Map<String, Album> m = new LinkedHashMap<>();
        for (Media x : all) {
            File d = x.file.getParentFile();
            m.computeIfAbsent(d.getPath(), k -> {
                boolean sd = false;
                for (String s : sdRoots) if ((k + "/").startsWith(s)) sd = true;
                return new Album(d, sd);
            }).items.add(x);
        }
        List<Album> out = new ArrayList<>(m.values());
        out.sort((a, b) -> {
            boolean ca = a.name.equalsIgnoreCase("Camera"), cb = b.name.equalsIgnoreCase("Camera");
            if (ca != cb) return ca ? -1 : 1;
            return Long.compare(b.cover().date, a.cover().date);
        });
        return out;
    }

    public static List<Media> inDir(List<Media> all, File dir) {
        List<Media> out = new ArrayList<>();
        for (Media x : all) if (dir.equals(x.file.getParentFile())) out.add(x);
        return out;
    }

    /** A Media for a file the index may not know (e.g. one about to be replaced). */
    public static Media fileOnly(File f) {
        String e = ext(f.getName());
        return new Media(-(f.getPath().hashCode() & 0x7fffffffL) - 1, Uri.fromFile(f), false, f, f.getName(),
                f.lastModified(), f.length(), 0, 0, VIDEO.contains(e), 0);
    }

    /** The list currently shown, handed to the full-screen viewer. */
    public static List<Media> viewing = new ArrayList<>();
}
