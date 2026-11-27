package dev.photosync.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.*;

import dev.photosync.app.core.Sync;

/** Last-synced SHA-256 per path and the hash cache, in SQLite. */
public class SqliteState extends SQLiteOpenHelper implements Sync.StateStore {
    private final SQLiteDatabase db;

    public SqliteState(Context ctx) {
        super(ctx, "photosync-sha256.db", null, 1);
        db = getWritableDatabase();
        db.beginTransaction();
    }

    @Override public void onCreate(SQLiteDatabase d) {
        d.execSQL("CREATE TABLE synced (path TEXT PRIMARY KEY, hash TEXT NOT NULL, md5 TEXT)");
        d.execSQL("CREATE TABLE hashcache (path TEXT PRIMARY KEY, size INTEGER, mtime INTEGER, sha256 TEXT, md5 TEXT)");
    }

    @Override public void onUpgrade(SQLiteDatabase d, int o, int n) {}

    @Override public Map<String, String> all() {
        Map<String, String> m = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT path, hash FROM synced", null)) {
            while (c.moveToNext()) m.put(c.getString(0), c.getString(1));
        }
        return m;
    }

    @Override public Map<String, String> md5s() {
        Map<String, String> m = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT path, md5 FROM synced", null)) {
            while (c.moveToNext()) m.put(c.getString(0), c.getString(1));
        }
        return m;
    }

    @Override public void set(String path, String hash, String md5) {
        ContentValues v = new ContentValues();
        v.put("path", path); v.put("hash", hash); v.put("md5", md5);
        db.insertWithOnConflict("synced", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @Override public void remove(String path) { db.delete("synced", "path = ?", new String[]{path}); }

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
