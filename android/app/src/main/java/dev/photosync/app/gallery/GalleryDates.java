package dev.photosync.app.gallery;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.media.MediaMetadataRetriever;
import androidx.exifinterface.media.ExifInterface;

import java.util.*;
import dev.photosync.app.core.MediaDates;

/** Device-local, read-only media dates; separate from sync history and original media. */
final class GalleryDates {
    private GalleryDates() {}
    private static final class Row {
        long added, captured, modified, size, indexed;
        boolean cloud;
    }

    static synchronized void apply(Context context, List<MediaRepo.Media> media) {
        if (media.isEmpty()) return;
        long now = System.currentTimeMillis();
        try (SQLiteDatabase db = context.openOrCreateDatabase("gallery-dates.db", Context.MODE_PRIVATE, null)) {
            db.execSQL("CREATE TABLE IF NOT EXISTS dates (path TEXT PRIMARY KEY, added INTEGER NOT NULL,"
                    + " captured INTEGER NOT NULL, modified INTEGER NOT NULL, size INTEGER NOT NULL,"
                    + " indexed INTEGER NOT NULL, cloud INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE IF NOT EXISTS metadata (name TEXT PRIMARY KEY)");
            db.beginTransaction();
            try {
                boolean initialized;
                try (Cursor c = db.rawQuery("SELECT 1 FROM metadata WHERE name='initialized'", null)) {
                    initialized = c.moveToFirst();
                }
                Map<String, Row> rows = new HashMap<>();
                try (Cursor c = db.rawQuery("SELECT path,added,captured,modified,size,indexed,cloud FROM dates", null)) {
                    while (c.moveToNext()) {
                        Row r = new Row();
                        r.added = c.getLong(1); r.captured = c.getLong(2); r.modified = c.getLong(3);
                        r.size = c.getLong(4); r.indexed = c.getLong(5); r.cloud = c.getInt(6) != 0;
                        rows.put(c.getString(0), r);
                    }
                }
                for (MediaRepo.Media m : media) {
                    String path = m.file.getAbsolutePath();
                    Row r = rows.get(path);
                    long modified = m.cloud() ? m.date : m.file.lastModified(), indexed = m.indexed ? m.date : 0;
                    long added = r != null ? r.added : initialized ? now : (m.added > 0 ? m.added : modified);
                    if (added <= 0 || added > now) added = now;
                    boolean same = r != null && r.modified == modified && r.size == m.size;
                    // Retain a locally extracted capture date after the file becomes online-only.
                    boolean reuse = same && (m.cloud() || (!r.cloud && r.indexed == indexed));
                    long captured = reuse ? r.captured : capture(m, indexed, modified);
                    m.date = captured; m.added = added;
                    if (reuse && r.cloud == m.cloud() && r.indexed == indexed && r.added == added) continue;
                    ContentValues v = new ContentValues();
                    v.put("path", path); v.put("added", added); v.put("captured", captured);
                    v.put("modified", modified); v.put("size", m.size); v.put("indexed", indexed);
                    v.put("cloud", m.cloud() ? 1 : 0);
                    db.insertWithOnConflict("dates", null, v, SQLiteDatabase.CONFLICT_REPLACE);
                }
                db.execSQL("INSERT OR IGNORE INTO metadata(name) VALUES('initialized')");
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        } catch (RuntimeException e) {
            // A gallery metadata failure must never interrupt file synchronization or hide media.
            android.util.Log.w("PhotoSync", "Gallery dates unavailable", e);
            for (MediaRepo.Media m : media) if (m.added <= 0)
                m.added = m.cloud() ? m.date : m.file.lastModified();
        }
    }

    private static long capture(MediaRepo.Media m, long indexed, long modified) {
        long embedded = 0;
        if (!m.cloud()) {
            if (m.video) {
                MediaMetadataRetriever reader = new MediaMetadataRetriever();
                try {
                    reader.setDataSource(m.file.getPath());
                    embedded = MediaDates.video(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE));
                } catch (Exception ignored) {
                } finally {
                    try { reader.release(); } catch (Exception ignored) {}
                }
            } else {
                try {
                    ExifInterface exif = new ExifInterface(m.file.getPath());
                    embedded = MediaDates.exif(exif.getAttribute("DateTimeOriginal"), exif.getAttribute("OffsetTimeOriginal"));
                    if (embedded == 0)
                        embedded = MediaDates.exif(exif.getAttribute("DateTimeDigitized"), exif.getAttribute("OffsetTimeDigitized"));
                } catch (Exception ignored) {}
            }
        }
        return MediaDates.capture(embedded, indexed, MediaDates.filename(m.name), modified);
    }
}
