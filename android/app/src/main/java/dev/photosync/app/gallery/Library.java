package dev.photosync.app.gallery;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.util.*;

import dev.photosync.app.Prefs;

/** Favourites, hidden albums and album sorting (kept on this phone). */
public final class Library {
    private Library() {}

    private static SharedPreferences p(Context c) { return Prefs.get(c); }

    private static Set<String> set(Context c, String key) { return new HashSet<>(p(c).getStringSet(key, new HashSet<>())); }

    private static void put(Context c, String key, Set<String> s) { p(c).edit().putStringSet(key, s).apply(); }

    // --- favourites (by file path)
    public static boolean isFav(Context c, File f) { return set(c, "favs").contains(f.getPath()); }

    public static void setFav(Context c, Collection<File> files, boolean on) {
        Set<String> s = set(c, "favs");
        for (File f : files) { if (on) s.add(f.getPath()); else s.remove(f.getPath()); }
        put(c, "favs", s);
    }

    /** Keeps favourites and hidden albums pointing at the right place after a move or rename. */
    public static void moved(Context c, File from, File to) {
        dev.photosync.app.analysis.AnalysisDb.get(c).moved(from.getPath(), to.getPath());
        Set<String> s = set(c, "favs");
        if (s.remove(from.getPath())) { s.add(to.getPath()); put(c, "favs", s); }
    }

    public static void movedDir(Context c, File from, File to) {
        String a = from.getPath() + "/";
        File[] kids = to.listFiles();
        if (kids != null) for (File k : kids)
            dev.photosync.app.analysis.AnalysisDb.get(c).moved(a + k.getName(), k.getPath());
        Set<String> favs = set(c, "favs"), out = new HashSet<>();
        for (String f : favs) out.add(f.startsWith(a) ? to.getPath() + "/" + f.substring(a.length()) : f);
        put(c, "favs", out);
        Set<String> hidden = set(c, "hidden_albums");
        if (hidden.remove(from.getPath())) { hidden.add(to.getPath()); put(c, "hidden_albums", hidden); }
    }

    public static List<MediaRepo.Media> favourites(Context c, List<MediaRepo.Media> all) {
        Set<String> s = set(c, "favs");
        List<MediaRepo.Media> out = new ArrayList<>();
        for (MediaRepo.Media m : all) if (s.contains(m.file.getPath())) out.add(m);
        return out;
    }

    // --- hidden albums (by folder path): not shown in Pictures, Videos, Recent or Albums
    public static boolean isHidden(Context c, File dir) { return set(c, "hidden_albums").contains(dir.getPath()); }

    public static void setHidden(Context c, File dir, boolean hidden) {
        Set<String> s = set(c, "hidden_albums");
        if (hidden) s.add(dir.getPath()); else s.remove(dir.getPath());
        put(c, "hidden_albums", s);
    }

    public static List<MediaRepo.Media> visible(Context c, List<MediaRepo.Media> all) {
        Set<String> h = set(c, "hidden_albums");
        if (h.isEmpty()) return all;
        List<MediaRepo.Media> out = new ArrayList<>();
        for (MediaRepo.Media m : all) if (!h.contains(m.file.getParent())) out.add(m);
        return out;
    }

    // --- album order
    public static final String[] SORTS = {"Most recent", "Name", "Most items"};

    public static int sort(Context c) { return p(c).getInt("album_sort", 0); }

    public static void setSort(Context c, int s) { p(c).edit().putInt("album_sort", s).apply(); }

    public static List<MediaRepo.Album> sorted(Context c, List<MediaRepo.Album> albums) {
        List<MediaRepo.Album> out = new ArrayList<>(albums);
        int s = sort(c);
        if (s == 1) out.sort((a, b) -> a.name.compareToIgnoreCase(b.name));
        else if (s == 2) out.sort((a, b) -> Integer.compare(b.items.size(), a.items.size()));
        return out;                         // 0: as loaded (Camera first, then most recent)
    }
}
