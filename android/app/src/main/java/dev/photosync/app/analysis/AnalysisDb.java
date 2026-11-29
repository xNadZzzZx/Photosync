package dev.photosync.app.analysis;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;

/**
 * What PhotoSync found in the photos, kept only on this device:
 * labels ("Dog", "Beach"…), faces (position + 128-number fingerprint) and people
 * (groups of similar faces, with the name you give them).
 */
public class AnalysisDb extends SQLiteOpenHelper {
    private static AnalysisDb instance;

    public static synchronized AnalysisDb get(Context c) {
        if (instance == null) instance = new AnalysisDb(c.getApplicationContext());
        return instance;
    }

    private AnalysisDb(Context c) { super(c, "analysis.db", null, 4); }

    @Override public void onCreate(SQLiteDatabase d) {
        d.execSQL("CREATE TABLE analyzed (path TEXT PRIMARY KEY, mtime INTEGER)");
        d.execSQL("CREATE TABLE labels (path TEXT, label TEXT, conf REAL)");
        d.execSQL("CREATE INDEX labels_path ON labels(path)");
        d.execSQL("CREATE INDEX labels_label ON labels(label)");
        d.execSQL("CREATE TABLE faces (id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT, l REAL, t REAL, r REAL, b REAL, "
                + "emb BLOB, person INTEGER)");
        d.execSQL("CREATE INDEX faces_path ON faces(path)");
        d.execSQL("CREATE INDEX faces_person ON faces(person)");
        d.execSQL("CREATE TABLE persons (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, centroid BLOB, n INTEGER, "
                + "cover INTEGER, hidden INTEGER DEFAULT 0)");
        createV2(d);
    }

    /** Version 2: places (from the photo's GPS position) and translated labels. */
    private static void createV2(SQLiteDatabase d) {
        d.execSQL("CREATE TABLE IF NOT EXISTS places (path TEXT, place TEXT, norm TEXT, rank INTEGER)");
        d.execSQL("CREATE INDEX IF NOT EXISTS places_path ON places(path)");
        d.execSQL("CREATE TABLE IF NOT EXISTS geo (path TEXT PRIMARY KEY)");
        d.execSQL("CREATE TABLE IF NOT EXISTS geocache (k TEXT PRIMARY KEY, places TEXT)");
        d.execSQL("CREATE TABLE IF NOT EXISTS translations (en TEXT, lang TEXT, tr TEXT, norm TEXT, PRIMARY KEY (en, lang))");
        createV3(d);
        createV4(d);
    }

    /** Version 3: GPS position of each photo (for the map). lat/lon NULL = no position in the photo. */
    private static void createV3(SQLiteDatabase d) {
        d.execSQL("CREATE TABLE IF NOT EXISTS coords (path TEXT PRIMARY KEY, mtime INTEGER, lat REAL, lon REAL)");
    }

    /** Version 4: picture fingerprints for duplicates/blur/darkness, and your own tags and notes. */
    private static void createV4(SQLiteDatabase d) {
        d.execSQL("CREATE TABLE IF NOT EXISTS quality (path TEXT PRIMARY KEY, mtime INTEGER, dhash INTEGER, sharp REAL, "
                + "bright REAL, w INTEGER, h INTEGER, size INTEGER)");
        d.execSQL("CREATE TABLE IF NOT EXISTS tags (path TEXT, tag TEXT, norm TEXT)");
        d.execSQL("CREATE INDEX IF NOT EXISTS tags_path ON tags(path)");
        d.execSQL("CREATE TABLE IF NOT EXISTS notes (path TEXT PRIMARY KEY, note TEXT, norm TEXT)");
    }

    @Override public void onUpgrade(SQLiteDatabase d, int o, int n) {
        if (o < 2) createV2(d);
        if (o < 3) createV3(d);
        if (o < 4) createV4(d);
    }

    // ------------------------------------------------------------------ quality (duplicates, blur, darkness)
    public static final class Quality {
        public String path;
        public long dhash, size;
        public float sharp, bright;
        public int w, h;
    }

    public synchronized Map<String, Quality> quality() {
        Map<String, Quality> out = new HashMap<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT path, mtime, dhash, sharp, bright, w, h, size FROM quality", null)) {
            while (c.moveToNext()) {
                Quality q = new Quality();
                q.path = c.getString(0); q.dhash = c.getLong(2); q.sharp = c.getFloat(3); q.bright = c.getFloat(4);
                q.w = c.getInt(5); q.h = c.getInt(6); q.size = c.getLong(7);
                out.put(q.path + "|" + c.getLong(1), q);
            }
        }
        return out;
    }

    public synchronized void saveQuality(String path, long mtime, Quality q) {
        ContentValues v = new ContentValues();
        v.put("path", path); v.put("mtime", mtime); v.put("dhash", q.dhash); v.put("sharp", q.sharp);
        v.put("bright", q.bright); v.put("w", q.w); v.put("h", q.h); v.put("size", q.size);
        getWritableDatabase().insertWithOnConflict("quality", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    // ------------------------------------------------------------------ tags and notes
    public synchronized List<String> tagsOf(String path) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT tag FROM tags WHERE path=? ORDER BY tag", new String[]{path})) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    public synchronized void setTags(String path, Collection<String> tags) {
        SQLiteDatabase d = getWritableDatabase();
        d.delete("tags", "path=?", new String[]{path});
        for (String t : tags) {
            if (t.trim().isEmpty()) continue;
            ContentValues v = new ContentValues();
            v.put("path", path); v.put("tag", t.trim()); v.put("norm", norm(t));
            d.insert("tags", null, v);
        }
    }

    public synchronized void addTag(String path, String tag) {
        Set<String> t = new LinkedHashSet<>(tagsOf(path));
        t.add(tag.trim());
        setTags(path, t);
    }

    public synchronized List<String> allTags() {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT tag, COUNT(*) n FROM tags GROUP BY norm ORDER BY n DESC", null)) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    public synchronized String noteOf(String path) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT note FROM notes WHERE path=?", new String[]{path})) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }

    public synchronized void setNote(String path, String note) {
        SQLiteDatabase d = getWritableDatabase();
        if (note == null || note.trim().isEmpty()) { d.delete("notes", "path=?", new String[]{path}); return; }
        ContentValues v = new ContentValues();
        v.put("path", path); v.put("note", note.trim()); v.put("norm", norm(note));
        d.insertWithOnConflict("notes", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    // ------------------------------------------------------------------ map positions
    /** path -> {lat, lon} (null entry = checked, no position), for files checked at this mtime. */
    public synchronized Map<String, double[]> coords() {
        Map<String, double[]> out = new HashMap<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT path, mtime, lat, lon FROM coords", null)) {
            while (c.moveToNext())
                out.put(c.getString(0) + "|" + c.getLong(1), c.isNull(2) ? null : new double[]{c.getDouble(2), c.getDouble(3)});
        }
        return out;
    }

    public synchronized void saveCoords(String path, long mtime, double[] ll) {
        ContentValues v = new ContentValues();
        v.put("path", path); v.put("mtime", mtime);
        if (ll != null) { v.put("lat", ll[0]); v.put("lon", ll[1]); } else { v.putNull("lat"); v.putNull("lon"); }
        getWritableDatabase().insertWithOnConflict("coords", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Lower case without accents, so "rzeszow" finds "Rzeszów" and "plaza" finds "plaża". */
    public static String norm(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return n.replace('ł', 'l').replace('Ł', 'L').replace('ø', 'o').replace('đ', 'd').toLowerCase(Locale.ROOT).trim();
    }

    // ------------------------------------------------------------------ bookkeeping
    public synchronized boolean isAnalyzed(String path, long mtime) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM analyzed WHERE path=? AND mtime=?",
                new String[]{path, String.valueOf(mtime)})) { return c.moveToFirst(); }
    }

    public synchronized Set<String> analyzedKeys() {
        Set<String> out = new HashSet<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT path, mtime FROM analyzed", null)) {
            while (c.moveToNext()) out.add(c.getString(0) + "|" + c.getLong(1));
        }
        return out;
    }

    /** Photos recorded as looked at but with nothing found (e.g. a scan that failed): look at them again. */
    public synchronized int forgetEmpty() {
        return getWritableDatabase().delete("analyzed",
                "path NOT IN (SELECT path FROM labels) AND path NOT IN (SELECT path FROM faces)", null);
    }

    public synchronized int faceCount() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM faces", null)) { return c.moveToFirst() ? c.getInt(0) : 0; }
    }

    public synchronized int analyzedCount() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM analyzed", null)) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    /** Forget a file (deleted or changed): its labels and faces go too. */
    public synchronized void forget(String path) {
        SQLiteDatabase d = getWritableDatabase();
        d.delete("analyzed", "path=?", new String[]{path});
        d.delete("labels", "path=?", new String[]{path});
        d.delete("faces", "path=?", new String[]{path});
        d.delete("places", "path=?", new String[]{path});
        d.delete("geo", "path=?", new String[]{path});
    }

    /** Files that were renamed or moved keep what was found in them. */
    public synchronized void moved(String from, String to) {
        SQLiteDatabase d = getWritableDatabase();
        ContentValues v = new ContentValues();
        v.put("path", to);
        for (String t : new String[]{"analyzed", "labels", "faces", "places", "geo", "coords", "quality", "tags", "notes"})
            d.update(t, v, "path=?", new String[]{from});
    }

    /** Drop entries for files that no longer exist. */
    public synchronized void prune(Set<String> existing) {
        List<String> gone = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT path FROM analyzed UNION SELECT path FROM geo", null)) {
            while (c.moveToNext()) if (!existing.contains(c.getString(0))) gone.add(c.getString(0));
        }
        for (String p : gone) forget(p);
        if (!gone.isEmpty()) recountPersons();
    }

    // ------------------------------------------------------------------ results of one photo
    public static final class Face {
        public long id;
        public String path;
        public float l, t, r, b;
        public float[] emb;
        public long person;
    }

    public synchronized void save(String path, long mtime, Map<String, Float> labels, List<Face> faces) {
        SQLiteDatabase d = getWritableDatabase();
        d.beginTransaction();
        try {
            d.delete("labels", "path=?", new String[]{path});
            d.delete("faces", "path=?", new String[]{path});
            for (Map.Entry<String, Float> e : labels.entrySet()) {
                ContentValues v = new ContentValues();
                v.put("path", path); v.put("label", e.getKey()); v.put("conf", e.getValue());
                d.insert("labels", null, v);
            }
            for (Face f : faces) {
                ContentValues v = new ContentValues();
                v.put("path", path); v.put("l", f.l); v.put("t", f.t); v.put("r", f.r); v.put("b", f.b);
                v.put("emb", toBytes(f.emb));
                v.put("person", f.person);
                f.id = d.insert("faces", null, v);
            }
            ContentValues v = new ContentValues();
            v.put("path", path); v.put("mtime", mtime);
            d.insertWithOnConflict("analyzed", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            d.setTransactionSuccessful();
        } finally { d.endTransaction(); }
    }

    // ------------------------------------------------------------------ people
    public static final class Person {
        public long id;
        public String name;
        public float[] centroid;
        public int n;
        public long cover;
        public boolean hidden;
        public String label() { return name == null || name.isEmpty() ? "Add name" : name; }
    }

    public synchronized List<Person> persons() {
        List<Person> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id, name, centroid, n, cover, hidden FROM persons ORDER BY (name IS NULL OR name=''), n DESC", null)) {
            while (c.moveToNext()) {
                Person p = new Person();
                p.id = c.getLong(0); p.name = c.getString(1); p.centroid = fromBytes(c.getBlob(2));
                p.n = c.getInt(3); p.cover = c.getLong(4); p.hidden = c.getInt(5) != 0;
                out.add(p);
            }
        }
        return out;
    }

    /** Puts a face with the most similar person, or starts a new person. */
    public synchronized long assign(float[] emb, List<Person> cache, float threshold) {
        Person best = null;
        float bestSim = -1;
        for (Person p : cache) {
            float s = dot(emb, p.centroid);
            if (s > bestSim) { bestSim = s; best = p; }
        }
        SQLiteDatabase d = getWritableDatabase();
        if (best != null && bestSim >= threshold) {
            float[] c = new float[emb.length];
            for (int i = 0; i < c.length; i++) c[i] = best.centroid[i] * best.n + emb[i];
            best.centroid = normalize(c);
            best.n++;
            ContentValues v = new ContentValues();
            v.put("centroid", toBytes(best.centroid)); v.put("n", best.n);
            d.update("persons", v, "id=?", new String[]{String.valueOf(best.id)});
            return best.id;
        }
        Person p = new Person();
        p.centroid = emb.clone();
        p.n = 1;
        ContentValues v = new ContentValues();
        v.put("centroid", toBytes(p.centroid)); v.put("n", 1);
        p.id = d.insert("persons", null, v);
        cache.add(p);
        return p.id;
    }

    public synchronized void setCover(long person, long face) {
        ContentValues v = new ContentValues();
        v.put("cover", face);
        getWritableDatabase().update("persons", v, "id=? AND (cover IS NULL OR cover=0)", new String[]{String.valueOf(person)});
    }

    public synchronized void rename(long person, String name) {
        ContentValues v = new ContentValues();
        v.put("name", name);
        getWritableDatabase().update("persons", v, "id=?", new String[]{String.valueOf(person)});
    }

    public synchronized void setHidden(long person, boolean hidden) {
        ContentValues v = new ContentValues();
        v.put("hidden", hidden ? 1 : 0);
        getWritableDatabase().update("persons", v, "id=?", new String[]{String.valueOf(person)});
    }

    /** "These two are the same person". */
    public synchronized void merge(long from, long into) {
        SQLiteDatabase d = getWritableDatabase();
        ContentValues v = new ContentValues();
        v.put("person", into);
        d.update("faces", v, "person=?", new String[]{String.valueOf(from)});
        d.delete("persons", "id=?", new String[]{String.valueOf(from)});
        recountPersons();
    }

    /** "That's not this person": the face is moved out to a group of its own. */
    public synchronized void removeFace(long faceId) {
        SQLiteDatabase d = getWritableDatabase();
        Face f = face(faceId);
        if (f == null) return;
        ContentValues p = new ContentValues();
        p.put("centroid", toBytes(f.emb)); p.put("n", 1); p.put("cover", faceId);
        long np = d.insert("persons", null, p);
        ContentValues v = new ContentValues();
        v.put("person", np);
        d.update("faces", v, "id=?", new String[]{String.valueOf(faceId)});
        recountPersons();
    }

    public synchronized void recountPersons() {
        SQLiteDatabase d = getWritableDatabase();
        d.execSQL("DELETE FROM persons WHERE id NOT IN (SELECT DISTINCT person FROM faces)");
        for (Person p : persons()) {
            List<Face> fs = facesOf(p.id);
            if (fs.isEmpty()) continue;
            float[] c = new float[fs.get(0).emb.length];
            for (Face f : fs) for (int i = 0; i < c.length; i++) c[i] += f.emb[i];
            ContentValues v = new ContentValues();
            v.put("centroid", toBytes(normalize(c))); v.put("n", fs.size());
            boolean coverOk = false;
            for (Face f : fs) if (f.id == p.cover) coverOk = true;
            if (!coverOk) v.put("cover", fs.get(0).id);
            d.update("persons", v, "id=?", new String[]{String.valueOf(p.id)});
        }
    }

    public synchronized List<Face> facesOf(long person) {
        return faces("person=?", new String[]{String.valueOf(person)});
    }

    public synchronized List<Face> facesIn(String path) {
        return faces("path=?", new String[]{path});
    }

    public synchronized Face face(long id) {
        List<Face> f = faces("id=?", new String[]{String.valueOf(id)});
        return f.isEmpty() ? null : f.get(0);
    }

    private List<Face> faces(String where, String[] args) {
        List<Face> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id, path, l, t, r, b, emb, person FROM faces WHERE " + where, args)) {
            while (c.moveToNext()) {
                Face f = new Face();
                f.id = c.getLong(0); f.path = c.getString(1);
                f.l = c.getFloat(2); f.t = c.getFloat(3); f.r = c.getFloat(4); f.b = c.getFloat(5);
                f.emb = fromBytes(c.getBlob(6)); f.person = c.getLong(7);
                out.add(f);
            }
        }
        return out;
    }

    /** Paths of photos that show this person. */
    public synchronized Set<String> pathsOf(long person) {
        Set<String> out = new HashSet<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT DISTINCT path FROM faces WHERE person=?",
                new String[]{String.valueOf(person)})) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    /** Names of the people in one photo. */
    public synchronized List<String> namesIn(String path) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT DISTINCT p.name FROM faces f JOIN persons p ON p.id = f.person "
                + "WHERE f.path=? AND p.name IS NOT NULL AND p.name != ''", new String[]{path})) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    // ------------------------------------------------------------------ search
    public synchronized List<String> labelsIn(String path) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT label FROM labels WHERE path=? ORDER BY conf DESC",
                new String[]{path})) { while (c.moveToNext()) out.add(c.getString(0)); }
        return out;
    }

    /** Most common labels, for the search suggestions. */
    public synchronized List<String> topLabels(int max) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT label, COUNT(*) n FROM labels GROUP BY label ORDER BY n DESC LIMIT " + max, null)) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    /** Photos matching the query: things (English or translated: "dog", "pies"), people's names, places. */
    public synchronized Set<String> search(String q) {
        Set<String> out = new HashSet<>();
        String nq = norm(q);
        if (nq.isEmpty()) return out;
        String like = "%" + nq + "%";
        SQLiteDatabase d = getReadableDatabase();
        try (Cursor c = d.rawQuery("SELECT DISTINCT path FROM labels WHERE LOWER(label) LIKE ? "
                + "OR label IN (SELECT en FROM translations WHERE norm LIKE ?)", new String[]{like, like})) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        try (Cursor c = d.rawQuery("SELECT DISTINCT path FROM places WHERE norm LIKE ?", new String[]{like})) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        try (Cursor c = d.rawQuery("SELECT path FROM tags WHERE norm LIKE ? UNION SELECT path FROM notes WHERE norm LIKE ?",
                new String[]{like, like})) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        Set<Long> people = new HashSet<>();
        for (Person p : persons()) if (p.name != null && norm(p.name).contains(nq)) people.add(p.id);
        for (long id : people) out.addAll(pathsOf(id));
        return out;
    }

    // ------------------------------------------------------------------ places
    public synchronized boolean geoDone(String path) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM geo WHERE path=?", new String[]{path})) { return c.moveToFirst(); }
    }

    public synchronized Set<String> geoDoneAll() {
        Set<String> out = new HashSet<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT path FROM geo", null)) { while (c.moveToNext()) out.add(c.getString(0)); }
        return out;
    }

    public synchronized void savePlaces(String path, List<String> places) {
        SQLiteDatabase d = getWritableDatabase();
        d.delete("places", "path=?", new String[]{path});
        int rank = 0;
        for (String p : places) {
            ContentValues v = new ContentValues();
            v.put("path", path); v.put("place", p); v.put("norm", norm(p)); v.put("rank", rank++);
            d.insert("places", null, v);
        }
        ContentValues v = new ContentValues();
        v.put("path", path);
        d.insertWithOnConflict("geo", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized String cachedPlaces(String key) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT places FROM geocache WHERE k=?", new String[]{key})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    public synchronized void cachePlaces(String key, String places) {
        ContentValues v = new ContentValues();
        v.put("k", key); v.put("places", places);
        getWritableDatabase().insertWithOnConflict("geocache", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized List<String> placesIn(String path) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT place FROM places WHERE path=? ORDER BY rank", new String[]{path})) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    /** Cities/countries with the most photos, for suggestions. */
    public synchronized List<String> topPlaces(int max) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT place, COUNT(DISTINCT path) n FROM places WHERE rank < 2 "
                + "GROUP BY norm ORDER BY n DESC LIMIT " + max, null)) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    // ------------------------------------------------------------------ translations
    public synchronized List<String> untranslated(String lang) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT DISTINCT label FROM labels WHERE label NOT IN "
                + "(SELECT en FROM translations WHERE lang=?)", new String[]{lang})) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    public synchronized void saveTranslation(String en, String lang, String tr) {
        ContentValues v = new ContentValues();
        v.put("en", en); v.put("lang", lang); v.put("tr", tr); v.put("norm", norm(tr));
        getWritableDatabase().insertWithOnConflict("translations", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Label in the given language if translated, else English. */
    public synchronized String translate(String en, String lang) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT tr FROM translations WHERE en=? AND lang=?", new String[]{en, lang})) {
            return c.moveToFirst() ? c.getString(0) : en;
        }
    }

    public synchronized void clearAll() {
        SQLiteDatabase d = getWritableDatabase();
        for (String t : new String[]{"analyzed", "labels", "faces", "persons", "places", "geo", "geocache", "translations"})
            d.delete(t, null, null);
    }

    // ------------------------------------------------------------------ vectors
    static float dot(float[] a, float[] b) {
        float s = 0;
        for (int i = 0; i < a.length && i < b.length; i++) s += a[i] * b[i];
        return s;
    }

    static float[] normalize(float[] v) {
        double n = 0;
        for (float x : v) n += x * x;
        n = Math.sqrt(n);
        float[] o = new float[v.length];
        for (int i = 0; i < v.length; i++) o[i] = (float) (v[i] / (n == 0 ? 1 : n));
        return o;
    }

    static byte[] toBytes(float[] v) {
        ByteBuffer b = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float x : v) b.putFloat(x);
        return b.array();
    }

    static float[] fromBytes(byte[] a) {
        if (a == null) return new float[0];
        ByteBuffer b = ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN);
        float[] v = new float[a.length / 4];
        for (int i = 0; i < v.length; i++) v[i] = b.getFloat();
        return v;
    }
}
