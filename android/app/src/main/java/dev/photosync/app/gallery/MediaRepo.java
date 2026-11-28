package dev.photosync.app.gallery;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;

import java.io.File;
import java.util.*;

import dev.photosync.app.Prefs;

/** Reads photos and videos from Android's media index, limited to the synced folders. */
public final class MediaRepo {
    private MediaRepo() {}

    public static final class Media {
        public final long id;
        public final Uri uri;
        public final File file;
        public final String name;
        public final long date, size;       // date: when taken (or modified), ms
        public final int width, height;
        public final boolean video;
        public final long duration;
        Media(long id, Uri uri, File file, String name, long date, long size, int w, int h, boolean video, long duration) {
            this.id = id; this.uri = uri; this.file = file; this.name = name; this.date = date; this.size = size;
            this.width = w; this.height = h; this.video = video; this.duration = duration;
        }
    }

    public static final class Album {
        public final File dir;
        public final String name;
        public final List<Media> items = new ArrayList<>();
        Album(File dir) { this.dir = dir; this.name = dir.getName(); }
        public Media cover() { return items.isEmpty() ? null : items.get(0); }
    }

    /** All items in the synced folders, newest first. */
    public static List<Media> load(Context c) {
        List<File> roots = new ArrayList<>(Prefs.folders(c).values());
        Uri files = MediaStore.Files.getContentUri("external");
        String[] cols = {MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DATA,
                MediaStore.Files.FileColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_TAKEN,
                MediaStore.Files.FileColumns.DATE_MODIFIED, MediaStore.Files.FileColumns.SIZE,
                MediaStore.Files.FileColumns.WIDTH, MediaStore.Files.FileColumns.HEIGHT,
                MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.MediaColumns.DURATION};
        String sel = MediaStore.Files.FileColumns.MEDIA_TYPE + " IN ("
                + MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE + "," + MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")";
        List<Media> out = new ArrayList<>();
        try (Cursor cur = c.getContentResolver().query(files, cols, sel, null, null)) {
            if (cur == null) return out;
            while (cur.moveToNext()) {
                String path = cur.getString(1);
                if (path == null || !inside(path, roots) || path.contains("/.")) continue;
                File f = new File(path);
                long id = cur.getLong(0);
                boolean video = cur.getInt(8) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO;
                Uri uri = ContentUris.withAppendedId(video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        : MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                long taken = cur.getLong(3), modified = cur.getLong(4) * 1000;
                out.add(new Media(id, uri, f, cur.getString(2) != null ? cur.getString(2) : f.getName(),
                        taken > 0 ? taken : modified, cur.getLong(5), cur.getInt(6), cur.getInt(7), video, cur.getLong(9)));
            }
        }
        out.sort((a, b) -> Long.compare(b.date, a.date));
        return out;
    }

    private static boolean inside(String path, List<File> roots) {
        for (File r : roots) if (path.startsWith(r.getPath() + "/")) return true;
        return false;
    }

    /** One album per folder. Camera first, then the most recently changed. */
    public static List<Album> albums(List<Media> all) {
        Map<String, Album> m = new LinkedHashMap<>();
        for (Media x : all) {
            File d = x.file.getParentFile();
            m.computeIfAbsent(d.getPath(), k -> new Album(d)).items.add(x);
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

    /** The list currently shown, handed to the full-screen viewer. */
    public static List<Media> viewing = new ArrayList<>();
}
