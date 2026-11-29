package dev.photosync.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.*;

import dev.photosync.app.core.Sync;

/**
 * SQLite store, one instance per sync target ("google", "nas"):
 * - hashcache: SHA-256/MD5 of phone files by size + mtime, shared by all targets
 * - synced_<target>: last-synced hash per path for this target
 * - rcache_<target>: NAS MD5s by size + mtime, so the NAS computes each only once
 */
public class SqliteState extends SQLiteOpenHelper implements Sync.StateStore, NasClient.Md5Cache {
    private final SQLiteDatabase db;
    private final String t, rc;

    public SqliteState(Context ctx, String target) { this(ctx, target, "photosync-v3.db"); }

    /** dbName: FoneSync keeps its own file (its own fingerprint cache, separate from the photos). */
    public SqliteState(Context ctx, String target, String dbName) {
        super(ctx, dbName, null, 1);
        if (!target.matches("[a-z0-9_]+")) throw new IllegalArgumentException(target);
        t = "synced_" + target;
        rc = "rcache_" + target;
        db = getWritableDatabase();
        db.execSQL("CREATE TABLE IF NOT EXISTS " + t + " (path TEXT PRIMARY KEY, hash TEXT NOT NULL, md5 TEXT)");
        db.execSQL("CREATE TABLE IF NOT EXISTS " + rc + " (path TEXT PRIMARY KEY, size INTEGER, mtime INTEGER, md5 TEXT)");
        db.beginTransaction();
    }

    @Override public void onCreate(SQLiteDatabase d) {
        d.execSQL("CREATE TABLE hashcache (path TEXT PRIMARY KEY, size INTEGER, mtime INTEGER, sha256 TEXT, md5 TEXT)");
    }

    @Override public void onUpgrade(SQLiteDatabase d, int o, int n) {}

    private Map<String, String> pairs(String sql) {
        Map<String, String> m = new HashMap<>();
        try (Cursor c = db.rawQuery(sql, null)) {
            while (c.moveToNext()) m.put(c.getString(0), c.getString(1));
        }
        return m;
    }

    @Override public Map<String, String> all() { return pairs("SELECT path, hash FROM " + t); }

    @Override public Map<String, String> md5s() { return pairs("SELECT path, md5 FROM " + t); }

    @Override public void set(String path, String hash, String md5) {
        ContentValues v = new ContentValues();
        v.put("path", path); v.put("hash", hash); v.put("md5", md5);
        db.insertWithOnConflict(t, null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @Override public void remove(String path) { db.delete(t, "path = ?", new String[]{path}); }

    @Override public String[] cachedHash(String path, long size, long mtime) {
        try (Cursor c = db.rawQuery("SELECT sha256, md5 FROM hashcache WHERE path = ? AND size = ? AND mtime = ?",
                new String[]{path, String.valueOf(size), String.valueOf(mtime)})) {
            return c.moveToFirst() ? new String[]{c.getString(0), c.getString(1)} : null;
        }
    }

    @Override public void cacheHash(String path, long size, long mtime, String sha256, String md5) {
        ContentValues v = new ContentValues();
        v.put("path", path); v.put("size", size); v.put("mtime", mtime); v.put("sha256", sha256); v.put("md5", md5);
        db.insertWithOnConflict("hashcache", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @Override public void pruneCache(Set<String> keep) {
        List<String> gone = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT path FROM hashcache", null)) {
            while (c.moveToNext()) if (!keep.contains(c.getString(0))) gone.add(c.getString(0));
        }
        for (String p : gone) db.delete("hashcache", "path = ?", new String[]{p});
    }

    // --- NAS checksum cache
    @Override public String remoteMd5(String path, long size, long mtime) {
        try (Cursor c = db.rawQuery("SELECT md5 FROM " + rc + " WHERE path = ? AND size = ? AND mtime = ?",
                new String[]{path, String.valueOf(size), String.valueOf(mtime)})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    @Override public synchronized void cacheRemoteMd5(String path, long size, long mtime, String md5) {
        ContentValues v = new ContentValues();
        v.put("path", path); v.put("size", size); v.put("mtime", mtime); v.put("md5", md5);
        db.insertWithOnConflict(rc, null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @Override public void forgetRemote(String path) { db.delete(rc, "path = ?", new String[]{path}); }

    @Override public void commit() {
        db.setTransactionSuccessful();
        db.endTransaction();
        db.beginTransaction();
    }

    @Override public synchronized void close() {
        if (db.inTransaction()) { db.setTransactionSuccessful(); db.endTransaction(); }
        super.close();
    }
}
