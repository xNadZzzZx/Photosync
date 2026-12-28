package dev.photosync.app.gallery;

import android.content.Context;
import android.graphics.Color;
import android.util.Log;
import org.json.JSONObject;
import org.json.JSONArray;
import org.json.JSONException;

import java.io.File;
import java.io.IOException;
import java.util.*;

import dev.photosync.app.NasClient;
import dev.photosync.app.Prefs;
import dev.photosync.app.core.LocalFolder;
import dev.photosync.app.core.SafePaths;

/** Per-device appearance records; no photo operations or authentication data. */
public final class SharedAlbumStyles {
    public static final String KEY = "shared_album_styles_v1";
    private static final String LEGACY = "album_style:";
    private static String cachedText, cachedScope;
    private static Map<String, JSONObject> cachedWinners = new HashMap<>();

    private static String scope(Context c) {
        return new JSONArray().put(Prefs.nasQc(c)).put(Prefs.nasLan(c))
                .put(Prefs.nasUser(c)).put(Prefs.nasFolder(c)).toString();
    }

    private static boolean privateName(String p) {
        String n = p.toLowerCase(Locale.ROOT);
        return LocalFolder.skipped(p) || Arrays.asList("locked","photosync-locked","photosync-trash",
                "@eadir","#recycle","#snapshot").contains(n) || p.endsWith(".") || p.endsWith(" ");
    }

    private static String key(String path) {
        SafePaths.relative(path);
        if (path.length() > 1024) throw new IllegalArgumentException("Album path too long");
        for (String p : path.split("/")) if (privateName(p))
            throw new IllegalArgumentException("Private album");
        return path;
    }

    /** Relative sync name, not the physical Android storage path. */
    private static String albumPath(Context c, File dir, boolean check) {
        if (dir == null) return null;
        String p = dir.getAbsolutePath(), best = null;
        int longest = -1;
        for (Map.Entry<String, File> entry : Prefs.folders(c).entrySet()) {
            String base = entry.getValue().getAbsolutePath();
            if (!(p.equals(base) || p.startsWith(base + "/")) || base.length() <= longest) continue;
            try {
                String suffix = p.equals(base) ? "" : p.substring(base.length() + 1);
                String rel = key(entry.getKey() + (suffix.isEmpty() ? "" : "/" + suffix));
                if (check) {
                    File root = entry.getValue().getCanonicalFile();
                    File actual = suffix.isEmpty() ? root : SafePaths.resolve(root, suffix);
                    if (!actual.equals(dir.getCanonicalFile())) continue;
                    if (new File(root, ".nomedia").exists()) continue;
                    File current = root;
                    boolean hidden = false;
                    if (!suffix.isEmpty()) for (String part : suffix.split("/")) {
                        current = new File(current, part);
                        if (new File(current, ".nomedia").exists()) hidden = true;
                    }
                    if (hidden) continue;
                }
                best = rel; longest = base.length();
            } catch (IOException | IllegalArgumentException ignored) {}
        }
        return best;
    }

    private static JSONObject empty(String id) throws JSONException {
        return new JSONObject().put("v",1).put("id",id).put("styles",new JSONObject());
    }

    private static JSONObject style(String color, String emoji, String cover, long rev) throws JSONException {
        if (!color.isEmpty() && !color.matches("#[0-9a-fA-F]{6}"))
            throw new IllegalArgumentException("Invalid colour");
        if (emoji.length() > 64 || emoji.chars().anyMatch(x -> x < 32 || x == 127))
            throw new IllegalArgumentException("Invalid icon text");
        if (!cover.isEmpty()) {
            SafePaths.segment(cover);
            if (privateName(cover) || !MediaRepo.IMAGE.contains(MediaRepo.ext(cover)))
                throw new IllegalArgumentException("Invalid cover image");
        }
        if (rev <= 0 || rev >= 9007199254740991L) throw new IllegalArgumentException("Invalid style revision");
        return new JSONObject().put("color",color.toUpperCase(Locale.ROOT)).put("emoji",emoji)
                .put("cover",cover).put("rev",rev);
    }

    private static JSONObject validate(JSONObject record, String id) throws JSONException {
        if (!id.matches("[0-9a-f]{32}") || record.getInt("v") != 1 || !id.equals(record.getString("id")))
            throw new IllegalArgumentException("Invalid album appearance record");
        JSONObject rows = record.getJSONObject("styles"), out = empty(id), styles = out.getJSONObject("styles");
        if (rows.length() > 10000) throw new IllegalArgumentException("Too many album appearance entries");
        for (Iterator<String> it = rows.keys(); it.hasNext();) {
            String path = key(it.next());
            JSONObject row = rows.getJSONObject(path);
            Object revision = row.get("rev");
            if (!(revision instanceof Integer || revision instanceof Long))
                throw new IllegalArgumentException("Invalid style revision");
            styles.put(path, style(row.getString("color"), row.getString("emoji"), row.getString("cover"),
                    ((Number)revision).longValue()));
        }
        return out;
    }

    private static JSONObject combine(JSONObject a, JSONObject b) throws JSONException {
        JSONObject out = new JSONObject(a.toString());
        if (b == null) return out;
        JSONObject rows = b.getJSONObject("styles"), dest = out.getJSONObject("styles");
        for (Iterator<String> it = rows.keys(); it.hasNext();) {
            String path = it.next();
            JSONObject old = dest.optJSONObject(path), row = rows.getJSONObject(path);
            if (old == null || row.getLong("rev") > old.getLong("rev")) dest.put(path,row);
        }
        return out;
    }

    private static Map<String, JSONObject> winners(Map<String, JSONObject> records) throws JSONException {
        Map<String, JSONObject> chosen = new HashMap<>();
        Map<String, String> owners = new HashMap<>();
        for (Map.Entry<String, JSONObject> e : records.entrySet()) {
            JSONObject rows = e.getValue().getJSONObject("styles");
            for (Iterator<String> it = rows.keys(); it.hasNext();) {
                String path = it.next();
                JSONObject row = rows.getJSONObject(path), old = chosen.get(path);
                long rev = row.getLong("rev");
                if (old == null || rev > old.getLong("rev")
                        || (rev == old.getLong("rev") && e.getKey().compareTo(owners.get(path)) > 0)) {
                    chosen.put(path,row); owners.put(path,e.getKey());
                }
            }
        }
        return chosen;
    }

    private static class State {
        JSONObject own;
        Map<String, JSONObject> seen = new HashMap<>();
        State(Context c, String text) throws JSONException {
            String id = Prefs.activityId(c);
            if (id.isEmpty()) throw new IllegalArgumentException("Device identity unavailable");
            JSONObject obj = new JSONObject(text);
            own = validate(obj.has("own") ? obj.getJSONObject("own") : empty(id), id);
            JSONObject records = obj.optJSONObject("seen");
            if (records != null && scope(c).equals(obj.optString("scope"))) {
                if (records.length() > 128) throw new IllegalArgumentException("Too many device records");
                for (Iterator<String> it = records.keys(); it.hasNext();) {
                    String k = it.next(); seen.put(k, validate(records.getJSONObject(k),k));
                }
            }
            own = combine(own, seen.get(id));
        }
        Map<String, JSONObject> effective() throws JSONException {
            Map<String, JSONObject> all = new HashMap<>(seen);
            all.put(own.getString("id"),own);
            return winners(all);
        }
        void save(Context c) throws JSONException {
            JSONObject out = new JSONObject().put("scope",scope(c)).put("own",own)
                    .put("seen",new JSONObject(seen));
            Prefs.get(c).edit().putString(KEY,out.toString()).apply();
            cachedText = null;
        }
    }

    /** Null means no shared record; a non-null empty style is an explicit reset. */
    static synchronized AlbumStyle lookup(Context c, File dir) {
        String rel = albumPath(c,dir,false);
        if (rel == null) return null;
        String text = Prefs.get(c).getString(KEY,"{}"), currentScope = scope(c);
        if ("{}".equals(text)) return null;
        try {
            if (!text.equals(cachedText) || !currentScope.equals(cachedScope)) {
                cachedWinners = new State(c,text).effective();
                cachedText = text; cachedScope = currentScope;
            }
            JSONObject row = cachedWinners.get(rel);
            if (row == null) return null;
            AlbumStyle s = new AlbumStyle();
            String color = row.getString("color"), cover = row.getString("cover");
            s.color = color.isEmpty() ? 0 : Color.parseColor(color);
            s.emoji = row.getString("emoji");
            if (!cover.isEmpty()) s.cover = SafePaths.resolve(dir,cover).getPath();
            return s;
        } catch (Exception e) {
            Log.w("PhotoSync","Album appearance cache unavailable",e);
            return null;
        }
    }

    private static JSONObject value(File dir, AlbumStyle s, long rev) throws JSONException {
        if (s == null) return style("","","",rev);
        String color = s.color == 0 ? "" : String.format(Locale.ROOT,"#%06X",s.color & 0xFFFFFF);
        String cover = "";
        if (!s.cover.isEmpty()) {
            File f = new File(s.cover);
            try {
                if (f.getParentFile()!=null && dir.getCanonicalFile().equals(f.getParentFile().getCanonicalFile())) cover = f.getName();
            } catch (IOException ignored) {}
        }
        return style(color,s.emoji,cover,rev);
    }

    static synchronized void edit(Context c, File dir, AlbumStyle appearance) throws JSONException {
        String rel = albumPath(c,dir,true);
        if (rel == null) return; // local-only private/unconfigured album
        State state = new State(c,Prefs.get(c).getString(KEY,"{}"));
        JSONObject old = state.effective().get(rel);
        long rev = Math.max(System.currentTimeMillis(),old == null ? 1 : old.getLong("rev")+1);
        state.own.getJSONObject("styles").put(rel,value(dir,appearance,rev));
        state.own = validate(state.own,state.own.getString("id"));
        state.save(c);
    }

    /** Existing Android styles are seeded once when no shared style exists. */
    private static void seedLegacy(Context c, State state) throws JSONException {
        Map<String, JSONObject> existing = state.effective();
        JSONObject rows = state.own.getJSONObject("styles");
        for (Map.Entry<String, ?> e : Prefs.get(c).getAll().entrySet()) {
            if (!e.getKey().startsWith(LEGACY) || !(e.getValue() instanceof String)) continue;
            File dir = new File(e.getKey().substring(LEGACY.length()));
            if (!dir.isDirectory()) continue;
            String rel = albumPath(c,dir,true);
            if (rel == null || existing.containsKey(rel)) continue;
            String[] p = ((String)e.getValue()).split("\\t",-1);
            AlbumStyle s = new AlbumStyle();
            try { s.color = (int)Long.parseLong(p[0]); } catch (Exception ignored) {}
            if (p.length > 1) s.emoji = p[1];
            if (p.length > 2) s.cover = p[2];
            if (!s.empty()) try {
                JSONObject row = value(dir,s,System.currentTimeMillis());
                rows.put(rel,row); existing.put(rel,row);
            } catch (IllegalArgumentException ignored) {}
        }
    }

    public static void synchronize(Context c, NasClient nas) throws Exception {
        String expectedScope = scope(c);
        Map<String,JSONObject> remote = nas.readAlbumStyleRecords();
        for (Map.Entry<String, JSONObject> e : remote.entrySet()) e.setValue(validate(e.getValue(),e.getKey()));
        JSONObject publish;
        boolean changed;
        synchronized (SharedAlbumStyles.class) {
            if (!expectedScope.equals(scope(c))) return;
            State state = new State(c,Prefs.get(c).getString(KEY,"{}"));
            String id = state.own.getString("id");
            state.own = combine(state.own,remote.get(id));
            state.seen = remote;
            seedLegacy(c,state);
            state.own = validate(state.own,id);
            JSONObject previous = remote.get(id);
            // JSONObject key order is not a semantic comparison; compare rows.
            changed = previous == null ? state.own.getJSONObject("styles").length() > 0
                    : !sameRows(state.own.getJSONObject("styles"),previous.getJSONObject("styles"));
            publish = state.own;
            state.save(c); // preserve concurrent UI edits in the next pass
        }
        if (changed) nas.writeAlbumStyleRecord(publish);
    }

    private static boolean sameRows(JSONObject a, JSONObject b) throws JSONException {
        if (a.length() != b.length()) return false;
        for (Iterator<String> it=a.keys(); it.hasNext();) {
            String path=it.next();
            JSONObject x=a.getJSONObject(path), y=b.optJSONObject(path);
            if (y==null || x.getLong("rev")!=y.getLong("rev")) return false;
            for (String field : new String[]{"color","emoji","cover"})
                if (!x.getString(field).equals(y.getString(field))) return false;
        }
        return true;
    }
}
