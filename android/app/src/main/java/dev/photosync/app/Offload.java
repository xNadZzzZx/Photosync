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
import dev.photosync.app.core.StoragePlan;
import dev.photosync.app.core.ViewingCache;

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

    final ViewingCache cache;
    private Offload(Context c) {
        super(c, "photosync-offload.db", null, 1);
        ctx = c;
        cache = new ViewingCache(new File(c.getCacheDir(), "cloud"));
    }

    static boolean cleanup(Context c) {
        android.content.SharedPreferences p = Prefs.get(c);
        // Upgrading must not silently authorize removal of existing originals.
        return p.getBoolean("storage_cleanup", p.getInt("device_keep_days", -1) >= 0);
    }

    static long limit(Context c) {
        int gb = Prefs.get(c).getInt("original_gb", 20);
        return gb == 0 ? Long.MAX_VALUE : gb * StoragePlan.GB;
    }

    static long cacheLimit(Context c) { return Prefs.get(c).getInt("cache_gb", 10) * StoragePlan.GB; }
    static long floor(Context c) { return Prefs.get(c).getInt("reserve_gb", 15) * StoragePlan.GB; }
    static boolean room(Context c, long bytes) {
        return StoragePlan.fits(c.getFilesDir().getUsableSpace(), floor(c), bytes);
    }
    void trimCache() { cache.reserve(0, cacheLimit(ctx), floor(ctx)); }

    public boolean pinned(File file) {
        return Prefs.get(ctx).getBoolean("offline_pin:" + file.getAbsolutePath(), false);
    }
    public void pin(File file, boolean on) {
        String key = "offline_pin:" + file.getAbsolutePath();
        if (on) Prefs.get(ctx).edit().putBoolean(key,true).apply();
        else Prefs.get(ctx).edit().remove(key).apply();
    }
    boolean protectedFile(File file) {
        android.content.SharedPreferences prefs = Prefs.get(ctx);
        return pinned(file) || (prefs.getBoolean("pin_favs", false)
                && prefs.getStringSet("favs", Collections.emptySet()).contains(file.getPath()));
    }

    Set<String> selected(Map<String,Sync.Entry> all, Set<String> present,
                         java.util.function.Function<String,File> file) {
        Set<String> pins = new HashSet<>();
        for (String path : all.keySet()) {
            if (path.startsWith(dev.photosync.app.gallery.Locked.KEY + "/") || protectedFile(file.apply(path)))
                pins.add(path);
        }
        return StoragePlan.select(all, present, pins, keepDays(ctx), System.currentTimeMillis(), limit(ctx));
    }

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
    /** How much stays on this device: -1 everything, -2 only this device's own photos (others
     *  stay in the cloud), N = photos from the last N days, 0 = nothing. */
    public static int keepDays(Context c) { return Prefs.get(c).getInt("device_keep_days", 30); }

    public static final int[] KEEP = {-1, -2, 365, 90, 60, 30, 14, 7, 0};
    public static final String[] KEEP_NAMES = {"All dates (subject to size limit)",
            "Only this device's own photos (others stay in the cloud)", "Last year",
            "Last 90 days", "Last 60 days", "Last 30 days", "Last 14 days", "Last 7 days", "Online only except pins"};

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
        if (getWritableDatabase().insertWithOnConflict("off", null, v, SQLiteDatabase.CONFLICT_REPLACE) < 0)
            throw new android.database.SQLException("Could not save online-only record");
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

    // A partial thumbnail or failed database write must never authorize removal.
    private void savePreview(File input, boolean video, String hash) throws IOException {
        File pv = preview(hash);
        if (pv.length() > 0) {
            android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(pv.getPath(), options);
            if (options.outWidth > 0 && options.outHeight > 0) return;
        }
        File tmp = File.createTempFile("preview", ".part", pv.getParentFile());
        try {
            Bitmap b = video ? ThumbnailUtils.createVideoThumbnail(input, new Size(720, 720), null)
                    : ThumbnailUtils.createImageThumbnail(input, new Size(720, 720), null);
            try (FileOutputStream o = new FileOutputStream(tmp)) {
                if (b == null || !b.compress(Bitmap.CompressFormat.JPEG, 82, o))
                    throw new IOException("Cannot generate preview");
                o.getFD().sync();
            }
            if (tmp.length() == 0 || !tmp.renameTo(pv)) throw new IOException("Cannot save preview");
        } finally { tmp.delete(); }
    }

    // ------------------------------------------------------------------ freeing space
    /** Makes a preview, records the photo and removes the file. Only for photos stored on every target. */
    synchronized boolean offload(String path, File f, Sync.Entry local, String nasId, String driveId, boolean video) {
        try {
            if (protectedFile(f)) return false;
            savePreview(f, video, local.hash);
            if (!LocalFolder.matchesOriginal(f, local) || f.lastModified() != local.mtimeMs) return false;
            Row r = new Row();
            r.path = path; r.hash = local.hash; r.md5 = local.md5; r.size = f.length(); r.mtime = f.lastModified();
            r.video = video; r.nasId = nasId; r.driveId = driveId;
            put(r);
            if (protectedFile(f) || f.length() != local.size || f.lastModified() != local.mtimeMs || !f.delete()) {
                remove(path);
                return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Adds a photo that only exists in the cloud (never downloaded here), with a preview image file. */
    public synchronized void addCloud(String path, Sync.Entry remote, boolean video, String nasId, String driveId, File previewImage) throws IOException {
        savePreview(previewImage, false, remote.hash);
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
    private final Object transfers = new Object();
    public File cached(Row r) throws IOException {
        synchronized (transfers) { return cachedFile(r); }
    }

    private File cachedFile(Row r) throws IOException {
        File d = cache.directory;
        String name = r.path.substring(r.path.lastIndexOf('/') + 1);
        File f = new File(d, r.hash.replaceAll("[^A-Za-z0-9]", "") + "_" + name);
        if (LocalFolder.matchesOriginal(f, r.entry(null))) {
            cache.touch(f);
            return f;
        }
        if (!cache.reserve(r.size, cacheLimit(ctx), floor(ctx)))
            throw new IOException("Not enough viewing cache or phone storage");
        File tmp = new File(d, f.getName() + ".part");
        try {
            fetch(r, tmp);
            if (!tmp.renameTo(f)) throw new IOException("Cannot save " + f);
            return f;
        } finally {
            tmp.delete();
            cache.finish(r.size, f);
        }
    }

    /** Puts the photo back on the device, where it was. */
    public File restore(Row r, File dest) throws IOException {
        synchronized (transfers) { return restoreFile(r, dest); }
    }

    private File restoreFile(Row r, File dest) throws IOException {
        Row latest = row(r.path);
        if (latest == null || !r.hash.equals(latest.hash) || dest.exists())
            throw new IOException("Photo changed. Refresh and retry.");
        dest.getParentFile().mkdirs();
        File tmp = File.createTempFile(".photosync-", ".tmp", dest.getParentFile());
        File c = new File(cache.directory, r.hash.replaceAll("[^A-Za-z0-9]", "") + "_" + dest.getName());
        try {
            if (LocalFolder.matchesOriginal(c, r.entry(null))) {
                if (!c.renameTo(tmp)) {
                    if (!room(ctx, r.size)) throw new IOException("Keeping free space on device");
                    java.nio.file.Files.copy(c.toPath(), tmp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } else cache.touch(c);
            } else {
                if (!room(ctx, r.size)) throw new IOException("Keeping free space on device");
                fetch(r, tmp);
            }
            if (r.mtime > 0) tmp.setLastModified(r.mtime);
            synchronized (this) {
                Row current = row(r.path);
                if (current == null || !current.hash.equals(r.hash)) throw new IOException("Online copy changed");
                java.nio.file.Files.move(tmp.toPath(), dest.toPath());
                remove(r.path);
            }
            return dest;
        } finally { tmp.delete(); }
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

        @Override public void checkDownload(long size) throws IOException {
            if (!room(off.ctx, size)) throw new IOException("Download paused to keep free space on phone");
        }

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
