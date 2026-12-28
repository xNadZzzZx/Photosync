package dev.photosync.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.graphics.Bitmap;
import android.media.ThumbnailUtils;
import android.util.Size;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.*;

import dev.photosync.app.core.LocalFolder;
import dev.photosync.app.core.Sync;

/**
 * "Online only" photos: safely stored on the NAS / Google Drive, removed from this device to
 * save space, with a small preview kept here. The sync treats them as still present on the
 * device (so they're never deleted elsewhere); the gallery shows the preview and downloads the
 * full photo when opened. Everything here is this device only.
 */
public final class Offload extends SQLiteOpenHelper {
    private static Offload inst;
    private final Context ctx;

    public static synchronized Offload get(Context c) {
        if (inst == null) inst = new Offload(c.getApplicationContext());
        return inst;
    }

    private Offload(Context c) { super(c, "photosync-offload.db", null, 1); ctx = c; }

    @Override public void onCreate(SQLiteDatabase d) {
        d.execSQL("CREATE TABLE off (path TEXT PRIMARY KEY, hash TEXT, md5 TEXT, size INTEGER, mtime INTEGER, "
                + "video INTEGER, nas_id TEXT, drive_id TEXT)");
    }

    @Override public void onUpgrade(SQLiteDatabase d, int o, int n) {}

    public static final class Row {
        public String path, hash, md5, nasId, driveId;
        public long size, mtime;
        public boolean video;
        public Sync.Entry entry(String id) { return new Sync.Entry(hash, size, mtime, id, md5); }
    }

    // ------------------------------------------------------------------ setting
    /** How much stays on this device: -1 everything (default), -2 only this device's own photos (others
     *  stay in the cloud), N = photos from the last N days, 0 = nothing. */
    public static int keepDays(Context c) { return Prefs.get(c).getInt("device_keep_days", -1); }

    public static final int[] KEEP = {-1, -2, 365, 90, 30, 0};
    public static final String[] KEEP_NAMES = {"Everything (all photos on this device)",
            "Only this device's own photos (others stay in the cloud)", "Last year",
            "Last 3 months", "Last 30 days", "Nothing - view from the cloud"};

    public static String keepName(Context c) {
        int d = keepDays(c);
        for (int i = 0; i < KEEP.length; i++) if (KEEP[i] == d) return KEEP_NAMES[i];
        return "Everything";
    }

    // ------------------------------------------------------------------ rows
    public synchronized List<Row> all() {
        List<Row> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT path, hash, md5, size, mtime, video, nas_id, drive_id FROM off", null)) {
            while (c.moveToNext()) out.add(row(c));
        }
        return out;
    }

    public synchronized Row row(String path) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT path, hash, md5, size, mtime, video, nas_id, drive_id FROM off WHERE path=?",
                new String[]{path})) {
            return c.moveToFirst() ? row(c) : null;
        }
    }

    private static Row row(Cursor c) {
        Row r = new Row();
        r.path = c.getString(0); r.hash = c.getString(1); r.md5 = c.getString(2); r.size = c.getLong(3);
        r.mtime = c.getLong(4); r.video = c.getInt(5) != 0; r.nasId = c.getString(6); r.driveId = c.getString(7);
        return r;
    }

    public synchronized int count() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM off", null)) { return c.moveToFirst() ? c.getInt(0) : 0; }
    }

    private synchronized void put(Row r) {
        ContentValues v = new ContentValues();
        v.put("path", r.path); v.put("hash", r.hash); v.put("md5", r.md5); v.put("size", r.size); v.put("mtime", r.mtime);
        v.put("video", r.video ? 1 : 0); v.put("nas_id", r.nasId); v.put("drive_id", r.driveId);
        getWritableDatabase().insertWithOnConflict("off", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Forget an online-only photo here (it was deleted, or is back on the device). */
    public synchronized void remove(String path) {
        Row r = row(path);
        getWritableDatabase().delete("off", "path=?", new String[]{path});
        if (r != null) {
            try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM off WHERE hash=?", new String[]{r.hash})) {
                if (!c.moveToFirst()) preview(r.hash).delete();
            }
        }
    }

    public synchronized void rename(String from, String to) {
        ContentValues v = new ContentValues();
        v.put("path", to);
        getWritableDatabase().update("off", v, "path=?", new String[]{from});
    }

    public File preview(String hash) {
        File d = new File(ctx.getFilesDir(), "previews");
        d.mkdirs();
        return new File(d, hash.replaceAll("[^A-Za-z0-9]", "") + ".jpg");
    }

    // ------------------------------------------------------------------ freeing space
    /** Makes a preview, records the photo and removes the file. Only for photos stored on every target. */
    boolean offload(String path, File f, Sync.Entry local, String nasId, String driveId, boolean video) {
        try {
            File pv = preview(local.hash);
            if (!pv.exists()) {
                Bitmap b = video ? ThumbnailUtils.createVideoThumbnail(f, new Size(720, 720), null)
                        : ThumbnailUtils.createImageThumbnail(f, new Size(720, 720), null);
                try (FileOutputStream o = new FileOutputStream(pv)) { b.compress(Bitmap.CompressFormat.JPEG, 82, o); }
            }
            Row r = new Row();
            r.path = path; r.hash = local.hash; r.md5 = local.md5; r.size = f.length(); r.mtime = f.lastModified();
            r.video = video; r.nasId = nasId; r.driveId = driveId;
            put(r);
            if (!f.delete()) { remove(path); return false; }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Adds a photo that only exists in the cloud (never downloaded here), with a preview image file. */
    public void addCloud(String path, Sync.Entry remote, boolean video, String nasId, String driveId, File previewImage) throws IOException {
        File pv = preview(remote.hash);
        if (!pv.exists()) {
            Bitmap b = video ? ThumbnailUtils.createVideoThumbnail(previewImage, new Size(720, 720), null)
                    : ThumbnailUtils.createImageThumbnail(previewImage, new Size(720, 720), null);
            try (FileOutputStream o = new FileOutputStream(pv)) { b.compress(Bitmap.CompressFormat.JPEG, 82, o); }
        }
        Row r = new Row();
        r.path = path; r.hash = remote.hash; r.md5 = remote.md5; r.size = remote.size; r.mtime = remote.mtimeMs;
        r.video = video; r.nasId = nasId; r.driveId = driveId;
        put(r);
    }

    // ------------------------------------------------------------------ getting photos back
    private static NasClient nas;
    private static long nasAt;

    /** Downloads the full photo from the NAS (or Google Drive) into dest. */
    public void fetch(Row r, File dest) throws IOException {
        IOException last = null;
        if (r.nasId != null && Prefs.nasOn(ctx)) {
            try {
                synchronized (Offload.class) {
                    if (nas == null || System.currentTimeMillis() - nasAt > 10 * 60_000) {
                        if (nas != null) nas.logout();
                        NasClient.DEVICE_NAME = android.os.Build.MODEL.replace(' ', '-');
                        nas = Prefs.nas(ctx, null, null).connect();
                        nasAt = System.currentTimeMillis();
                    }
                }
                nas.download(r.entry(r.nasId), dest);
                if (LocalFolder.matchesOriginal(dest, r.entry(r.nasId))) return;
                last = new IOException("NAS copy differs from the original");
            } catch (IOException e) {
                last = e;
                synchronized (Offload.class) { nas = null; }
            }
        }
        if (r.driveId != null && Prefs.googleOn(ctx)) {
            new DriveClient(Auth.background(ctx), Prefs.driveFolder(ctx)).download(r.entry(r.driveId), dest);
            if (LocalFolder.matchesOriginal(dest, r.entry(r.driveId))) return;
            last = new IOException("Drive copy differs from the original");
        }
        throw last != null ? last : new IOException("Not available from the NAS or Google Drive right now");
    }

    /** Full photo for viewing, kept in the cache (Android clears it when space is short). */
    public File cached(Row r) throws IOException {
        File d = new File(ctx.getCacheDir(), "cloud");
        d.mkdirs();
        String name = r.path.substring(r.path.lastIndexOf('/') + 1);
        File f = new File(d, r.hash.replaceAll("[^A-Za-z0-9]", "").substring(0, 16) + "_" + name);
        if (LocalFolder.matchesOriginal(f, r.entry(null))) return f;
        File tmp = new File(d, f.getName() + ".part");
        fetch(r, tmp);
        if (!tmp.renameTo(f)) throw new IOException("Cannot save " + f);
        return f;
    }

    /** Puts the photo back on the device, where it was. */
    public File restore(Row r, File dest) throws IOException {
        dest.getParentFile().mkdirs();
        File tmp = new File(dest.getPath() + LocalFolder.TEMP_SUFFIX);
        File c = new File(new File(ctx.getCacheDir(), "cloud"), r.hash.replaceAll("[^A-Za-z0-9]", "").substring(0, 16)
                + "_" + dest.getName());
        if (LocalFolder.matchesOriginal(c, r.entry(null))) {
            if (!LocalFolder.moveFile(c, tmp)) fetch(r, tmp);
        } else fetch(r, tmp);
        if (r.mtime > 0) tmp.setLastModified(r.mtime);
        if (!tmp.renameTo(dest)) { tmp.delete(); throw new IOException("Cannot write " + dest); }
        remove(r.path);
        return dest;
    }

    // ------------------------------------------------------------------ for the sync
    /** The device folder as the sync sees it: real files plus online-only photos (as if still here). */
    public static final class Local implements Sync.Local {
        private final LocalFolder real;
        private final Offload off;
        private final Map<String, Sync.Entry> cloud = new HashMap<>();

        private final boolean enabled;

        public Local(LocalFolder real, Offload off) { this(real, off, true); }

        /** enabled = false: just the real folder (FoneSync has no online-only files). */
        public Local(LocalFolder real, Offload off, boolean enabled) { this.real = real; this.off = off; this.enabled = enabled; }

        @Override public Map<String, Sync.Entry> scan() throws IOException {
            Map<String, Sync.Entry> m = real.scan();
            cloud.clear();
            if (!enabled) return m;
            for (Row r : off.all()) {
                if (!real.covers(r.path)) continue;
                if (m.containsKey(r.path)) { off.remove(r.path); continue; }   // the file is back
                Sync.Entry e = new Sync.Entry(r.hash, r.size, r.mtime, null, r.md5);
                cloud.put(r.path, e);
                m.put(r.path, e);
            }
            return m;
        }

        @Override public Sync.Entry entry(String path) {
            Sync.Entry e = cloud.get(path);
            return e != null ? e : real.entry(path);
        }

        @Override public void assertCurrent(String path) throws IOException {
            real.assertCurrent(path);
            if (!enabled) return;
            Sync.Entry e = cloud.get(path);
            Row r = off.row(path);
            if (e == null ? r != null && real.entry(path) == null
                    : r == null || !Objects.equals(e.hash, r.hash) || e.size != r.size || e.mtimeMs != r.mtime)
                throw new IOException("Online-only file changed since scan: " + path);
        }

        @Override public File file(String path) { return real.file(path); }

        @Override public File tempFile(String path) throws IOException { return real.tempFile(path); }

        @Override public Sync.Entry finishDownload(File tmp, String path, Sync.Entry remote) throws IOException {
            if (enabled && (cloud.containsKey(path) || off.row(path) != null)) assertCurrent(path);
            Sync.Entry e = real.finishDownload(tmp, path, remote);   // changed elsewhere: the new version comes down
            if (cloud.remove(path) != null) off.remove(path);
            return e;
        }

        @Override public void move(String src, String dst) throws IOException {
            if (entry(dst) != null) throw new IOException("Move destination already exists: " + dst);
            assertCurrent(dst);
            Sync.Entry e = cloud.get(src);
            if (e == null) { real.move(src, dst); return; }
            assertCurrent(src);
            off.rename(src, dst);
            cloud.remove(src);
            cloud.put(dst, e);
        }

        @Override public void trash(String path) throws IOException {
            if (cloud.containsKey(path)) { assertCurrent(path); off.remove(path); cloud.remove(path); return; }   // deleted elsewhere: just forget it
            real.trash(path);
        }

        public boolean isCloud(String path) { return cloud.containsKey(path); }
    }
}
